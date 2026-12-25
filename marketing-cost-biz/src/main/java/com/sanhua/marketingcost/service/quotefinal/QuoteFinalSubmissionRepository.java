package com.sanhua.marketingcost.service.quotefinal;

import com.sanhua.marketingcost.integration.oa.OaPeer;
import com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 成本提交快照与 OA 报文共用既有业务表、消息表；不再保存模拟 OA 的分步待办。 */
@Repository
public class QuoteFinalSubmissionRepository {
  public record Submission(long id, long formId, String oaNo, String month, int round,
      OaPeer peer, String documentId, String businessUnit, String status, Long messageId,
      String fingerprint, String snapshotJson, long operatorId, String operatorExternalId,
      long returnSequence, String returnReason, String error, Long sourceVersion) {}
  private final JdbcTemplate jdbc;

  public QuoteFinalSubmissionRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public void lockForm(long id) {
    jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, id);
  }
  public Submission latest(long formId) {
    return one("SELECT * FROM lp_quote_final_submission WHERE oa_form_id=? ORDER BY id DESC LIMIT 1", formId);
  }
  /** 再次提交被明确拒绝时保留失败记录，原成功轮次仍可接收审批、退回通知。 */
  public Submission current(long formId) {
    var latest = latest(formId);
    if (latest == null || !Set.of("NOT_SENT", "REJECTED").contains(latest.status())) return latest;
    if (Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_oa_integration_message
          WHERE id=? AND raw_payload->'$.payload.resubmitOf' IS NOT NULL)
        """, Boolean.class, latest.messageId()))) {
      return one(com.sanhua.marketingcost.service.QuoteSubmittedProducts.LATEST_EFFECTIVE, formId);
    }
    return latest;
  }

  private static final String ACCEPTED_LINES = """
      FROM lp_quote_final_submission s
      JOIN JSON_TABLE(s.cost_snapshot_json, '$[*]' COLUMNS(
        item_id BIGINT PATH '$.itemId', row_index INT PATH '$.sourceRowIndex')) item
      WHERE s.oa_form_id=? AND s.id<=? AND s.status IN ('PARTIAL','SUBMITTED')
        AND s.source_form_version=? AND s.external_document_id=?
        AND s.id>COALESCE((SELECT MAX(id) FROM lp_quote_final_submission
          WHERE oa_form_id=s.oa_form_id AND status='RETURNED' AND id<=?),0)
      """;

  /** 只沿用原行的办理归属，不把上月金额并入本月的已交行。 */
  public List<Long> previousItems(Submission accepted, String period) {
    return jdbc.queryForList("SELECT DISTINCT item.item_id " + ACCEPTED_LINES
        + " AND s.accounting_month<? ORDER BY item.item_id", Long.class, accepted.formId(), accepted.id(),
        accepted.sourceVersion(), accepted.documentId(), accepted.id(), period);
  }

  /** 累计快照不是办理人清单，必须核对本人实际发出的原行号和产品行。 */
  public Set<Long> submittedItems(Submission accepted, long userId, String employeeNo, boolean includePrevious) {
    return Set.copyOf(jdbc.queryForList("SELECT DISTINCT item.item_id " + ACCEPTED_LINES + """
        AND s.operator_user_id=? AND s.operator_external_id=?
        AND (s.accounting_month=? OR (? AND s.accounting_month<?))
        AND EXISTS (SELECT 1 FROM oa_form_item i WHERE i.oa_form_id=s.oa_form_id
          AND i.id=item.item_id AND i.seq=item.row_index AND i.deleted=0)
        AND EXISTS (SELECT 1 FROM lp_oa_integration_message m
          JOIN JSON_TABLE(m.raw_payload, '$.payload.request.formData.dataDetails[*]'
            COLUMNS (row_index INT PATH '$.dataIndex')) sent
          WHERE m.id=s.outbound_message_id AND sent.row_index=item.row_index)
        """, Long.class, accepted.formId(), accepted.id(), accepted.sourceVersion(), accepted.documentId(),
        accepted.id(), userId, employeeNo, accepted.month(), includePrevious, accepted.month()));
  }

  /** 跨月首次转交时，原来已经提交的事业部也需要重新办理。 */
  public List<String> previousSenders(Submission accepted) {
    return jdbc.queryForList("SELECT DISTINCT s.operator_external_id " + ACCEPTED_LINES, String.class,
        accepted.formId(), accepted.id(), accepted.sourceVersion(), accepted.documentId(), accepted.id());
  }

  /** 后续人员发送失败不撤销前一位已经成功的办理。退回或新一轮则终止原进度。 */
  public Submission partial(Submission latest) {
    if (latest == null) return null;
    if (Set.of("NOT_SENT", "REJECTED").contains(latest.status())) {
      latest = one(com.sanhua.marketingcost.service.QuoteSubmittedProducts.LATEST_EFFECTIVE, latest.formId());
    }
    return latest != null && "PARTIAL".equals(latest.status()) ? latest : null;
  }
  /** 按本轮实际提交账号判重。人员配置调整、他人后交或明确拒绝都不改变之前的成功。 */
  public boolean alreadySubmitted(Submission partial, long userId) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_quote_final_submission s
          WHERE s.oa_form_id=? AND s.id<=? AND s.operator_user_id=? AND s.status='PARTIAL'
            AND s.id>COALESCE((SELECT MAX(id) FROM lp_quote_final_submission
              WHERE oa_form_id=s.oa_form_id AND status='RETURNED' AND id<=?),0))
        """, Boolean.class, partial.formId(), partial.id(), userId, partial.id()));
  }
  /** 家用没有下一批人员字段。以发送时冻结的剩余数量处理同步回执和先到的节点通知。 */
  public boolean hasRemainingProducts(Submission submission) {
    if ("PARTIAL".equals(submission.status())) return true;
    Integer remaining = jdbc.queryForObject("""
        SELECT raw_payload->>'$.payload.remainingProducts' FROM lp_oa_integration_message WHERE id=?
        """, Integer.class, submission.messageId());
    return remaining != null ? remaining > 0 : !recipients(submission).isEmpty();
  }
  /** 以后端实际写给 OA 的核算员工号为准，不采信前端自报人员。 */
  public List<String> recipients(Submission sent) {
    return jdbc.queryForList("""
        SELECT p.employee FROM lp_oa_integration_message m
        JOIN JSON_TABLE(m.raw_payload, '$.payload.request.formData.dataDetails[*]' COLUMNS (
          field_key VARCHAR(64) PATH '$.dataKey', NESTED PATH '$.dataOptions[*]' COLUMNS (
            employee VARCHAR(64) PATH '$.optionId'))) p
        WHERE m.id=? AND p.field_key='cbhsy' AND p.employee IS NOT NULL
        """, String.class, sent.messageId());
  }
  public Submission lock(long id) {
    return one("SELECT * FROM lp_quote_final_submission WHERE id=? FOR UPDATE", id);
  }
  public Submission find(long id) {
    return one("SELECT * FROM lp_quote_final_submission WHERE id=?", id);
  }
  public Submission byRequest(String requestId) {
    return one("""
        SELECT s.* FROM lp_quote_final_submission s JOIN lp_oa_integration_message m ON m.id=s.outbound_message_id
        WHERE m.direction='OUTBOUND' AND m.interface_type='QUOTE_COST_SUBMIT' AND m.request_id=?
        """, requestId);
  }
  /** 商用单头只保存核算事业部，转交取当前原文的完整多选名单。 */
  public List<String> selectedDivisions(long formId) {
    return jdbc.queryForList("""
        SELECT p.division_name FROM lp_oa_quote_document d
        JOIN lp_oa_integration_message m ON m.id=d.latest_message_id
        JOIN JSON_TABLE(m.raw_payload, '$.mainData.sybdx[*]' COLUMNS (
          division_name VARCHAR(1000) PATH '$')) p
        WHERE d.oa_form_id=? AND m.direction='INBOUND' AND m.interface_type='QUOTE_REQUEST'
        """, String.class, formId);
  }
  public Map<Long, String> sourceRows(long formId) {
    return jdbc.queryForList("SELECT oa_form_item_id,field_value FROM lp_oa_form_item_extra_field WHERE oa_form_id=? AND field_code='OA_ROW_ID'", formId)
        .stream().collect(Collectors.toMap(r -> ((Number)r.get("oa_form_item_id")).longValue(), r -> r.get("field_value").toString()));
  }
  public long sourceVersion(long formId) {
    return jdbc.queryForObject("SELECT source_version FROM lp_oa_quote_document WHERE oa_form_id=?", Long.class, formId);
  }
  public boolean linked(long formId) {
    return jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_quote_document WHERE oa_form_id=?", Integer.class, formId) == 1;
  }
  public Submission create(long formId, String oaNo, String month, OaPeer peer, String document,
      String businessUnit, String fingerprint, String snapshot, long operatorId, String employeeNo,
      long messageId) {
    jdbc.update("""
        INSERT INTO lp_quote_final_submission(oa_form_id,oa_no,accounting_month,submission_round,
          source_system,environment,external_document_id,business_unit_type,content_fingerprint,
          cost_snapshot_json,operator_user_id,operator_external_id,outbound_message_id,source_form_version)
        SELECT ?,?,?,COALESCE(MAX(submission_round),0)+1,?,?,?,?,?,?,?,?,?,?
        FROM lp_quote_final_submission WHERE oa_form_id=? AND accounting_month=?
        """, formId, oaNo, month, peer.sourceSystem(), peer.environment(), document, businessUnit,
        fingerprint, snapshot, operatorId, employeeNo, messageId, sourceVersion(formId), formId, month);
    jdbc.update("UPDATE lp_oa_integration_message SET status='PROCESSING',attempt_count=1 WHERE id=? AND status='RECEIVED'", messageId);
    return latest(formId);
  }
  public void received(Submission submission, OaWorkflowResult result, String resultJson) {
    // I08 可能先到达，迟到的同步回执仅补日志，不能覆盖 RETURNED / COMPLETED。
    String next = switch (result.status()) {
      case SUCCESS -> hasRemainingProducts(submission) ? "PARTIAL" : "SUBMITTED";
      case REJECTED -> "REJECTED";
      case NOT_SENT -> "NOT_SENT";
      case UNKNOWN -> "UNKNOWN";
    };
    jdbc.update("""
        UPDATE lp_quote_final_submission SET status=?,error_message=?,submitted_at=IF(? IN ('SUBMITTED','PARTIAL'),NOW(3),submitted_at)
        WHERE id=? AND status IN ('PENDING','UNKNOWN')
        """, next, result.status() == OaWorkflowResult.Status.SUCCESS ? null : result.message(), next, submission.id());
    jdbc.update("""
        UPDATE lp_oa_integration_message SET status=?,result_json=?,error_code=?,error_message=?,processed_at=NOW(3)
        WHERE id=? AND status<>'PROCESSED'
        """, switch (result.status()) {
          case SUCCESS -> "PROCESSED";
          case UNKNOWN -> "WAITING_HANDLER";
          case NOT_SENT, REJECTED -> "REJECTED";
        },
        resultJson, result.errorCode(), result.message(), submission.messageId());
  }
  public void state(long id, String status, String error) {
    jdbc.update("UPDATE lp_quote_final_submission SET status=?,error_message=?,submitted_at=IF(? IN ('SUBMITTED','PARTIAL'),NOW(3),submitted_at) WHERE id=?", status, error, status, id);
  }
  public void returned(long id, long sequence, String reason) {
    jdbc.update("UPDATE lp_quote_final_submission SET status='RETURNED',error_message=NULL,return_sequence=?,return_reason=?,returned_at=NOW(3) WHERE id=?", sequence, reason, id);
  }
  private Submission one(String sql, Object... args) {
    var results = jdbc.query(sql, this::read, args);
    return results.isEmpty() ? null : results.getFirst();
  }
  private Submission read(ResultSet r, int n) throws SQLException {
    String unit = r.getString("business_unit_type");
    return new Submission(r.getLong("id"), r.getLong("oa_form_id"), r.getString("oa_no"), r.getString("accounting_month"),
        r.getInt("submission_round"), new OaPeer(r.getString("source_system"), r.getString("environment"), Set.of(unit)),
        r.getString("external_document_id"), unit, r.getString("status"), r.getObject("outbound_message_id", Long.class),
        r.getString("content_fingerprint"), r.getString("cost_snapshot_json"), r.getLong("operator_user_id"), r.getString("operator_external_id"),
        r.getLong("return_sequence"), r.getString("return_reason"), r.getString("error_message"), r.getObject("source_form_version", Long.class));
  }
}
