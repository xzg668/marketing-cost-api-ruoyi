package com.sanhua.marketingcost.integration.oa;

import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 通知序号、去重范围及报价员办理信息由本地业务记录确定，不再要求 OA 提供待办列表。 */
@Repository
public class OaWorkflowNotificationRepository {
  public record Flow(long id, long appliedVersion, String state) {}
  public record Document(long id, long sourceVersion, String businessUnit) {}
  public record Quoter(long userId, String employeeNo) {}
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;

  public OaWorkflowNotificationRepository(JdbcTemplate jdbc, OaMessageCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }
  public void lockForm(long formId) {
    jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, formId);
  }

  boolean hasDispatch(long formId) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I02')
        """, Boolean.class, formId));
  }

  /** 同步回执先到时，只认最近一次再次发起的明细。已有后续提交、退回时由对应节点处理。 */
  List<Long> latestRedispatchRecipients(long formId) {
    return jdbc.queryForList("""
        SELECT r.id FROM (
          SELECT b.id,b.operation,b.status,b.oa_form_id FROM lp_oa_technical_batch b
          JOIN lp_oa_integration_message m ON m.technical_batch_id=b.id AND m.direction='OUTBOUND'
          WHERE b.oa_form_id=? ORDER BY m.id DESC LIMIT 1
        ) latest
        JOIN lp_oa_integration_message sent ON sent.technical_batch_id=latest.id AND sent.interface_type='TASK_DISPATCH'
        JOIN lp_quote_tech_oa_recipient r ON r.outbound_message_id=sent.id
        JOIN lp_quote_tech_task t ON t.id=r.task_id AND t.oa_form_id=latest.oa_form_id AND t.active_flag=1
        WHERE latest.operation='I02' AND latest.status='SUCCESS'
          AND EXISTS (SELECT 1 FROM lp_oa_technical_batch prior WHERE prior.oa_form_id=latest.oa_form_id
            AND prior.operation='I02' AND prior.status='SUCCESS' AND prior.id<>latest.id)
          AND r.active_flag=1 AND r.todo_status='OPEN' AND r.latest_submission_id IS NULL AND r.return_message_id IS NULL
        ORDER BY sent.id
        """, Long.class, formId);
  }

  /** 同一次分派的重发只回读原回执。按流程和实际接收人的通知序号核对，不能仅凭流程号去重。 */
  String dispatchReply(Flow flow, long formId, String payloadHash) {
    var replies = jdbc.queryForList("""
        SELECT m.result_json FROM lp_oa_workflow_notification n
        JOIN lp_oa_integration_message m ON m.id=n.message_id
        WHERE n.flow_id=? AND m.status='PROCESSED' AND m.payload_hash=?
          AND EXISTS (SELECT 1 FROM lp_quote_tech_task t
            JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id
            JOIN lp_oa_integration_message sent ON sent.id=r.outbound_message_id
            WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1
              AND sent.interface_type='TASK_DISPATCH' AND r.return_message_id IS NULL
              AND r.callback_sequence=n.sequence_no)
        ORDER BY n.sequence_no DESC LIMIT 1
        """, String.class, flow.id(), payloadHash, formId);
    return replies.isEmpty() ? null : replies.getFirst();
  }
  public Flow lock(OaPeer peer, String requestId) {
    jdbc.update("""
        INSERT INTO lp_oa_workflow_state(source_system,environment,workflow_request_id,active_work_items_json)
        VALUES(?,?,?,JSON_ARRAY()) ON DUPLICATE KEY UPDATE id=id
        """, peer.sourceSystem(), peer.environment(), requestId);
    return jdbc.queryForObject("""
        SELECT id,applied_version,state FROM lp_oa_workflow_state
        WHERE source_system=? AND environment=? AND workflow_request_id=? FOR UPDATE
        """, (r, n) -> new Flow(r.getLong("id"), r.getLong("applied_version"), r.getString("state")),
        peer.sourceSystem(), peer.environment(), requestId);
  }
  public Document document(OaPeer peer, String requestId) {
    var rows = jdbc.query("""
        SELECT f.id,d.source_version,f.business_unit_type
        FROM lp_oa_quote_document d JOIN oa_form f ON f.id=d.oa_form_id AND f.deleted=0
        WHERE d.source_system=? AND d.environment=? AND d.external_document_id=?
        """, (r, n) -> new Document(r.getLong("id"), r.getLong("source_version"), r.getString("business_unit_type")),
        peer.sourceSystem(), peer.environment(), requestId);
    return rows.isEmpty() ? null : rows.getFirst();
  }
  public void associate(Flow flow, long messageId, String scopeHash) {
    jdbc.update("INSERT INTO lp_oa_workflow_notification(flow_id,sequence_no,message_id,semantic_hash) VALUES(?,?,?,?)",
        flow.id(), flow.appliedVersion() + 1, messageId, scopeHash);
  }
  public void complete(long messageId, String reply) {
    jdbc.update("""
        UPDATE lp_oa_integration_message SET status='PROCESSED',result_json=?,error_code=NULL,
          error_message=NULL,processed_at=NOW(3) WHERE id=?
        """, reply, messageId);
  }

  /** I05 的提前通知先保存接收回执，业务应用等待 rejectRequest 明确成功。 */
  public void acknowledgePendingReturn(long messageId, String reply) {
    jdbc.update("UPDATE lp_oa_integration_message SET result_json=? WHERE id=? AND status IN ('WAITING_HANDLER','REJECTED')",
        reply, messageId);
  }

  public List<Long> pendingSubmissionNotifications(String batchId) {
    return jdbc.queryForList("""
        SELECT id FROM lp_oa_integration_message WHERE technical_batch_id=?
          AND direction='INBOUND' AND interface_type='WORKFLOW_EVENT' AND status='WAITING_HANDLER' ORDER BY id
        """, Long.class, batchId);
  }

  public void rejectSubmissionNotification(long id) {
    jdbc.update("""
        UPDATE lp_oa_integration_message SET status='REJECTED',error_code='OA_SUBMISSION_FAILED',
          error_message='提交未成功，节点通知不作为退回依据' WHERE id=? AND status='WAITING_HANDLER'
        """, id);
  }

  public boolean lockCurrentSubmission(String batchId) {
    jdbc.queryForList("""
        SELECT t.id FROM lp_quote_tech_task t JOIN lp_quote_tech_submission s ON s.task_id=t.id
          JOIN lp_oa_integration_message m ON m.id=s.outbound_message_id
        WHERE m.technical_batch_id=? ORDER BY t.id FOR UPDATE
        """, Long.class, batchId);
    return !Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_quote_tech_submission s
          JOIN lp_oa_integration_message m ON m.id=s.outbound_message_id
          JOIN lp_quote_tech_oa_recipient r ON r.id=s.recipient_id
          JOIN lp_quote_tech_task t ON t.id=s.task_id
        WHERE m.technical_batch_id=? AND (t.active_flag<>1 OR r.active_flag<>1 OR r.latest_submission_id<>s.id))
        """, Boolean.class, batchId));
  }

  public boolean noPreviousHandling(long formId) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT NOT EXISTS(SELECT 1 FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I02' AND status='SUCCESS')
           AND NOT EXISTS(SELECT 1 FROM lp_oa_technical_flow WHERE oa_form_id=? AND finance_user_id IS NOT NULL)
        """, Boolean.class, formId, formId));
  }

  /** 首次状态通知沿用需求接入时的报价员入口。人员办理轮次从实际流转时开始。 */
  public void initialCosting(Flow flow, Document document, String reason) {
    jdbc.update("""
        UPDATE lp_oa_workflow_state SET state='COSTING',form_version=?,observed_form_version=?,reason=?
        WHERE id=? AND applied_version=0
        """, document.sourceVersion(), document.sourceVersion(), reason, flow.id());
  }

  /** 技术审批后的报价员取实际 I02 操作人；成本退回取原成本提交人。 */
  public Quoter quoter(long formId, Long resultOperator) {
    List<Long> ids = resultOperator == null
        ? jdbc.queryForList("SELECT actor_user_id FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I02' AND status='SUCCESS' ORDER BY created_at DESC,id DESC LIMIT 1", Long.class, formId)
        : List.of(resultOperator);
    if (ids.isEmpty()) {
      // 已办理历史单可能早于原生 I02；沿用其已经记录的报价员身份，不能猜管理员。
      ids = jdbc.queryForList("SELECT DISTINCT finance_user_id FROM lp_oa_technical_flow WHERE oa_form_id=? AND finance_user_id IS NOT NULL", Long.class, formId);
    }
    if (ids.size() != 1) throw conflict("QUOTER_NOT_FOUND", "本单缺少明确的报价员分派或成本提交记录");
    var users = jdbc.query("SELECT user_id,employee_no FROM sys_user WHERE user_id=? AND status='0' AND del_flag='0' AND employee_no IS NOT NULL AND employee_no<>''",
        (r, n) -> new Quoter(r.getLong("user_id"), r.getString("employee_no")), ids.getFirst());
    if (users.isEmpty()) throw conflict("QUOTER_NOT_FOUND", "原报价员账号不存在、已停用或未维护工号");
    return users.getFirst();
  }

  public void applied(Flow flow, Document document, String state, String reason, Quoter quoter) {
    // LOCAL 前缀表示报价系统的办理轮次，用于校验退回回执和当前办理人。
    Object items = quoter == null ? List.of() : List.of(Map.of(
        "workItemId", "LOCAL-" + flow.id() + "-" + (flow.appliedVersion() + 1),
        "nodeRole", "COSTING",
        "employeeNo", quoter.employeeNo()));
    jdbc.update("""
        UPDATE lp_oa_workflow_state SET applied_version=?,form_version=?,observed_form_version=?,state=?,
          active_work_items_json=?,reason=?,sync_error=NULL WHERE id=?
        """, flow.appliedVersion() + 1, document.sourceVersion(), document.sourceVersion(), state,
        codec.write(items), reason, flow.id());
  }
  private static OaIntegrationException conflict(String code, String message) {
    return OaIntegrationException.conflict(code, message);
  }
}
