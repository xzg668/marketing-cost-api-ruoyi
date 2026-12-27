package com.sanhua.marketingcost.integration.oa;

import com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationHandler.Scope;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;

/** 按 OA 通知保存的完整办理范围核实核算节点。不能仅凭单据状态或通知时间放行。 */
public final class OaCostingNotice {
  private OaCostingNotice() {}

  private record Receipt(long messageId, String hash, OaWorkflowNotification notice) {}

  public static boolean matchesCurrentScope(JdbcTemplate jdbc, OaMessageCodec codec, long formId,
      long workflowId, long applied, String documentId) {
    var receipt = latest(jdbc, codec, workflowId, applied, documentId);
    if (receipt == null) return false;
    var current = currentRows(jdbc, formId, receipt.messageId());
    var verified = verifiedScope(jdbc, codec, formId, receipt, current);
    return verified != null && verified.equals(scope(current, "current_sent_id", null));
  }

  /** 另一款重提时，原通知仍可证明未退产品的同一笔提交。新提交不得借用原通知。 */
  public static Set<Long> approvedSubmissions(JdbcTemplate jdbc, OaMessageCodec codec, long formId,
      long workflowId, long applied, String documentId) {
    var receipt = latest(jdbc, codec, workflowId, applied, documentId);
    if (receipt == null) return Set.of();
    var current = currentRows(jdbc, formId, receipt.messageId());
    var verified = verifiedScope(jdbc, codec, formId, receipt, current);
    if (verified != null) return Set.copyOf(verified.submissionIds());

    // 另一款重提会改变整单范围。按消息序列找回当时的分派和提交，仍须核对原通知指纹。
    var previous = jdbc.queryForList("""
        SELECT r.id, s.id AS latest_submission_id, IF(s.sent_at<=m.processed_at,s.id,NULL) AS sent_id
        FROM lp_quote_tech_oa_recipient r JOIN lp_quote_tech_task t ON t.id=r.task_id
        JOIN lp_oa_integration_message m ON m.id=?
        LEFT JOIN lp_quote_tech_submission s ON s.id=(
          SELECT v.id FROM lp_quote_tech_submission v
          WHERE v.recipient_id=r.id AND v.task_id=t.id AND v.outbound_message_id < m.id
          ORDER BY v.submission_round DESC LIMIT 1)
        WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1 AND r.outbound_message_id < m.id
        ORDER BY t.id,r.id
        """, receipt.messageId(), formId);
    verified = verifiedScope(jdbc, codec, formId, receipt, previous);
    return verified == null ? Set.of() : Set.copyOf(verified.submissionIds());
  }

  private static Scope verifiedScope(JdbcTemplate jdbc, OaMessageCodec codec, long formId, Receipt receipt,
      List<Map<String,Object>> rows) {
    Scope sent = scope(rows, "sent_id", null);
    if (matches(jdbc, codec, formId, receipt, sent)) return sent;
    // 旧版指纹包含尚在发送中的提交。只保留通知落库前已送达的产品，不能追认后来才送达的提交。
    Scope legacy = scope(rows, "latest_submission_id", null);
    return !legacy.equals(sent) && matches(jdbc, codec, formId, receipt, legacy) ? sent : null;
  }

  static Scope currentScope(JdbcTemplate jdbc, long formId, Long resultId) {
    return scope(currentRows(jdbc, formId, null), "sent_id", resultId);
  }

  private static List<Map<String,Object>> currentRows(JdbcTemplate jdbc, long formId, Long messageId) {
    return jdbc.queryForList("""
        SELECT r.id,r.latest_submission_id, IF(s.sent_at IS NULL,NULL,s.id) AS current_sent_id,
          IF(s.sent_at IS NOT NULL AND (m.id IS NULL OR s.sent_at<=m.processed_at),s.id,NULL) AS sent_id
        FROM lp_quote_tech_oa_recipient r JOIN lp_quote_tech_task t ON t.id=r.task_id
        LEFT JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id AND s.recipient_id=r.id AND s.task_id=t.id
        LEFT JOIN lp_oa_integration_message m ON m.id=?
        WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1 ORDER BY t.id,r.id
        """, messageId, formId);
  }

  private static Scope scope(List<Map<String,Object>> rows, String submissionColumn, Long resultId) {
    var people = new ArrayList<Long>();
    var submissions = new ArrayList<Long>();
    for (var row : rows) {
      people.add(((Number)row.get("id")).longValue());
      if (row.get(submissionColumn) instanceof Number id) submissions.add(id.longValue());
    }
    return new Scope(List.copyOf(people), List.copyOf(submissions), resultId, false);
  }

  private static Receipt latest(JdbcTemplate jdbc, OaMessageCodec codec, long workflowId, long applied, String documentId) {
    var notices = jdbc.query("""
        SELECT m.id,n.semantic_hash,m.raw_payload FROM lp_oa_workflow_notification n
        JOIN lp_oa_integration_message m ON m.id=n.message_id
        WHERE n.flow_id=? AND n.sequence_no<=? AND m.direction='INBOUND' AND m.interface_type='WORKFLOW_EVENT'
          AND m.status='PROCESSED' AND JSON_UNQUOTE(JSON_EXTRACT(m.raw_payload,'$.eventType'))='COSTING'
        ORDER BY n.sequence_no DESC LIMIT 1
        """, (rs,n) -> new Receipt(rs.getLong(1), rs.getString(2),
            OaWorkflowNotification.parse(codec.readQuotation(rs.getString(3)))), workflowId, applied);
    if (notices.isEmpty()) return null;
    var receipt = notices.getFirst();
    return documentId.equals(receipt.notice().requestId()) ? receipt : null;
  }

  private static boolean matches(JdbcTemplate jdbc, OaMessageCodec codec, long formId, Receipt receipt, Scope scope) {
    var results = new ArrayList<Long>();
    results.add(null);
    results.addAll(jdbc.queryForList("SELECT id FROM lp_quote_final_submission WHERE oa_form_id=?", Long.class, formId));
    return results.stream().anyMatch(result -> codec.canonicalHash(Map.of("notice", receipt.notice(), "scope",
        new Scope(scope.recipientIds(), scope.submissionIds(), result, false))).equals(receipt.hash()));
  }
}
