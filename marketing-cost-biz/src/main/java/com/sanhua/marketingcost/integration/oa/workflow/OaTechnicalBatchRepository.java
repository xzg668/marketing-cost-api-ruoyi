package com.sanhua.marketingcost.integration.oa.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 原生 I02/I03/I05 的业务批次及分步回执；与产品快照通过既有消息编号关联。 */
@Repository
public class OaTechnicalBatchRepository {

  public record Batch(
    String id,
    String operation,
    long formId,
    long actorId,
    String requestKey,
    String inputFingerprint,
    String status,
    ObjectNode request,
    OaWorkflowResult result,
    String returnStep,
    int returnAttempt,
    ObjectNode rejectRequest,
    OaWorkflowResult peopleResult
  ) {}

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  private final OaMessageCodec codec;

  public OaTechnicalBatchRepository(JdbcTemplate jdbc, ObjectMapper json, OaMessageCodec codec) {
    this.jdbc = jdbc;
    this.json = json;
    this.codec = codec;
  }

  public Batch find(String id, boolean lock) {
    var rows = jdbc.query(
      "SELECT * FROM lp_oa_technical_batch WHERE id=?" + (lock ? " FOR UPDATE" : ""),
      (row, index) ->
        new Batch(
          row.getString("id"),
          row.getString("operation"),
          row.getLong("oa_form_id"),
          row.getLong("actor_user_id"),
          row.getString("request_key"),
          row.getString("input_fingerprint"),
          row.getString("status"),
          (ObjectNode) codec.read(row.getString("request_json")),
          workflowResult(row.getString("result_json")),
          row.getString("return_step"),
          row.getInt("return_attempt"),
          row.getString("reject_request_json") == null ? null : (ObjectNode) codec.read(row.getString("reject_request_json")),
          workflowResult(row.getString("people_result_json"))
        ),
      id
    );
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public record DispatchReceipt(long formId, String businessUnit, String status, OaWorkflowResult result) {}

  /** 原发起人按请求号查已落库的 I02 回执。查结果不锁批次，也不触发发送。 */
  public DispatchReceipt dispatchReceipt(long actorId, String requestKey) {
    var rows = jdbc.query("""
        SELECT b.oa_form_id, f.business_unit_type, b.status, b.result_json
        FROM lp_oa_technical_batch b JOIN oa_form f ON f.id=b.oa_form_id AND f.deleted=0
        WHERE b.operation='I02' AND b.actor_user_id=? AND b.request_key=?
        """, (row, index) -> new DispatchReceipt(row.getLong("oa_form_id"), row.getString("business_unit_type"),
            row.getString("status"), workflowResult(row.getString("result_json"))), actorId, requestKey);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private OaWorkflowResult workflowResult(String value) {
    return value == null ? null : json.convertValue(codec.read(value), OaWorkflowResult.class);
  }

  public Batch findRequest(String operation, long actorId, String key) {
    var ids = jdbc.queryForList(
      "SELECT id FROM lp_oa_technical_batch WHERE operation=? AND actor_user_id=? AND request_key=?",
      String.class,
      operation,
      actorId,
      key
    );
    return ids.isEmpty() ? null : find(ids.getFirst(), true);
  }

  public void insert(String id, String operation, long formId, long actorId, String key, String fingerprint) {
    jdbc.update(
      """
      INSERT INTO lp_oa_technical_batch(id,operation,oa_form_id,actor_user_id,request_key,input_fingerprint,request_json)
      VALUES(?,?,?,?,?,?,'{}')
      """,
      id,
      operation,
      formId,
      actorId,
      key,
      fingerprint
    );
  }

  public void prepared(String id, ObjectNode request) {
    requireOne(
      jdbc.update(
        "UPDATE lp_oa_technical_batch SET request_json=? WHERE id=? AND status='PREPARED'",
        codec.write(request),
        id
      )
    );
  }

  public boolean startSending(String id) {
    return (
      jdbc.update(
        "UPDATE lp_oa_technical_batch SET status='SENDING',updated_at=NOW(3) WHERE id=? AND status='PREPARED'",
        id
      ) == 1
    );
  }

  public void prepareReturn(String id, ObjectNode peopleRequest, ObjectNode rejectRequest) {
    requireOne(jdbc.update("""
        UPDATE lp_oa_technical_batch SET request_json=?,reject_request_json=?,return_step='PEOPLE'
        WHERE id=? AND operation='I05' AND status='PREPARED' AND return_step IS NULL
        """, codec.write(peopleRequest), codec.write(rejectRequest), id));
  }

  public boolean startReturnStep(Batch batch) {
    return jdbc.update("""
        UPDATE lp_oa_technical_batch SET status='SENDING',return_attempt=return_attempt+1,result_json=NULL,updated_at=NOW(3)
        WHERE id=? AND operation='I05' AND status=? AND return_step=? AND return_attempt=?
        """, batch.id(), batch.status(), batch.returnStep(), batch.returnAttempt()) == 1;
  }

  public void reviseReturnRemark(Batch batch, ObjectNode request) {
    requireOne(jdbc.update("""
        UPDATE lp_oa_technical_batch SET request_json=?,people_result_json=NULL,result_json=NULL,
          status='PREPARED',return_step='PEOPLE',updated_at=NOW(3)
        WHERE id=? AND operation='I05' AND status IN ('RETURN_FAILED','REJECT_READY')
          AND return_step='REJECT' AND return_attempt=?
        """, codec.write(request), batch.id(), batch.returnAttempt()));
  }

  public void receiveReturnStep(Batch sending, OaWorkflowResult result) {
    boolean people = "PEOPLE".equals(sending.returnStep());
    boolean success = result.status() == OaWorkflowResult.Status.SUCCESS;
    String state = success ? (people ? "REJECT_READY" : "OA_ACCEPTED")
        : !people && (result.status() == OaWorkflowResult.Status.REJECTED || result.status() == OaWorkflowResult.Status.NOT_SENT)
            ? "RETURN_FAILED" : result.status().name();
    requireOne(jdbc.update("""
        UPDATE lp_oa_technical_batch SET status=?,return_step=?,result_json=?,
          people_result_json=IF(?=1,CAST(? AS JSON),people_result_json),updated_at=NOW(3)
        WHERE id=? AND operation='I05' AND status='SENDING' AND return_step=? AND return_attempt=?
        """, state, people && success ? "REJECT" : sending.returnStep(),
        people && success ? null : codec.write(result), people ? 1 : 0, codec.write(result),
        sending.id(), sending.returnStep(), sending.returnAttempt()));
  }

  /** 第一阶段的人工核实作为独立凭据保存，保留原始未知回执。 */
  public void confirmPeopleManually(Batch batch, OaWorkflowResult confirmed) {
    requireOne(jdbc.update("""
        UPDATE lp_oa_technical_batch SET status='REJECT_READY',return_step='REJECT',
          result_json=NULL,people_result_json=?,updated_at=NOW(3)
        WHERE id=? AND operation='I05' AND status='UNKNOWN' AND return_step='PEOPLE' AND return_attempt=?
        """, codec.write(confirmed), batch.id(), batch.returnAttempt()));
  }

  public void received(String id, OaWorkflowResult result) {
    // I02 保留既有节点确认规则；I03 的节点通知不再确认提交成功。
    if ("SUCCESS".equals(find(id, true).status())) return;
    requireOne(
      jdbc.update(
        """
        UPDATE lp_oa_technical_batch SET status=?,result_json=?,updated_at=NOW(3) WHERE id=? AND status='SENDING'
        """,
        result.status() == OaWorkflowResult.Status.SUCCESS ? "OA_ACCEPTED" : result.status().name(),
        codec.write(result),
        id
      )
    );
  }

  public void completed(String id) {
    requireOne(
      jdbc.update(
        "UPDATE lp_oa_technical_batch SET status='SUCCESS',updated_at=NOW(3) WHERE id=? AND status='OA_ACCEPTED'",
        id
      )
    );
  }

  /** OA先到达技术节点时确认正在发送的I02；未发送及明确失败批次不得由回调激活。 */
  public void confirmDispatchNotification(Batch batch, String requestId) {
    if (!"I02".equals(batch.operation()) || !requestId.equals(batch.request().path("requestId").asText())
        || !java.util.Set.of("SENDING", "UNKNOWN", "OA_ACCEPTED").contains(batch.status())) {
      throw new IllegalStateException("本次分派尚未发送、已失败或原流程不匹配，不能由技术节点通知确认");
    }
    var result = new OaWorkflowResult("OA-I02-NOTIFY:" + batch.id(), OaWorkflowResult.Status.SUCCESS,
        null, "0", "OA技术节点通知已确认分派", requestId, null, 0);
    requireOne(jdbc.update("""
        UPDATE lp_oa_technical_batch SET status='OA_ACCEPTED',result_json=?,updated_at=NOW(3)
        WHERE id=? AND operation='I02' AND status IN ('SENDING','UNKNOWN','OA_ACCEPTED')
        """, codec.write(result), batch.id()));
  }

  public void linkMessage(String batchId, long messageId) {
    requireOne(
      jdbc.update(
        "UPDATE lp_oa_integration_message SET technical_batch_id=? WHERE id=? AND technical_batch_id IS NULL",
        batchId,
        messageId
      )
    );
  }

  public List<Long> messageIds(String batchId) {
    return jdbc.queryForList(
      "SELECT id FROM lp_oa_integration_message WHERE technical_batch_id=? AND direction='OUTBOUND' ORDER BY id",
      Long.class,
      batchId
    );
  }

  public void finishMessages(Batch batch) {
    var result = batch.result();
    String status =
      result.status() == OaWorkflowResult.Status.SUCCESS
        ? "PROCESSED"
        : result.status() == OaWorkflowResult.Status.REJECTED
          ? "REJECTED"
          : "FAILED";
    jdbc.update(
      """
      UPDATE lp_oa_integration_message SET status=?,attempt_count=1,result_json=?,error_stage='DELIVERY',
        error_code=?,error_message=?,processed_at=NOW(3) WHERE technical_batch_id=? AND direction='OUTBOUND' AND status='RECEIVED'
      """,
      status,
      codec.write(result),
      result.errorCode(),
      result.message(),
      batch.id()
    );
  }

  private void requireOne(int count) {
    if (count != 1) throw new IllegalStateException("OA批次状态已变化，请刷新核实原请求");
  }
}
