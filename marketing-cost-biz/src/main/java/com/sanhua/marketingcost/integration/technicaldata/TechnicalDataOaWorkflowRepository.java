package com.sanhua.marketingcost.integration.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaIntegrationException;
import com.sanhua.marketingcost.integration.oa.OaPeer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 只保存业务身份与流程进度；发送原文及每次处理记录在共用接口消息表中。 */
@Repository
public class TechnicalDataOaWorkflowRepository {
  public record Flow(long id, String sourceSystem, String environment, long oaFormId,
      String accountingMonth, String documentId, String externalFlowId, long financeSequence,
      boolean financeReady, Long financeUserId, String confirmedFingerprint) {}

  private final JdbcTemplate jdbc;
  public TechnicalDataOaWorkflowRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  // OA 的 requestId 在同一来源和环境只登记一次。各月保留独立的资料确认状态，
  // 本月已有分派确认时，才可沿用同一原单已绑定的 OA 流程号。
  private static final String FLOW = """
      SELECT f.*, COALESCE(f.external_flow_id, (
        SELECT bound.external_flow_id FROM lp_oa_technical_flow bound
        WHERE bound.source_system=f.source_system AND bound.environment=f.environment
          AND bound.external_flow_id=f.external_document_id AND bound.oa_form_id=f.oa_form_id
          AND bound.external_document_id=f.external_document_id
          AND EXISTS (SELECT 1 FROM lp_quote_tech_task t
            JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.dispatch_status='CONFIRMED'
            WHERE t.oa_flow_id=f.id AND t.oa_form_id=f.oa_form_id)
      )) AS bound_flow_id FROM lp_oa_technical_flow f
      """;

  public Flow bindFlow(QuoteTechTask task, OaPeer peer) {
    var bindings = jdbc.queryForList("SELECT source_system,environment,external_document_id FROM lp_oa_quote_document WHERE oa_form_id=?", task.getOaFormId());
    // 手工/PDF 导入的需求也可在 MOCK 中办理，使用明确的本地业务身份，真实 OA 适配不得猜编号。
    String documentId = "QUOTE-" + task.getOaFormId();
    if (!bindings.isEmpty()) {
      var binding = bindings.getFirst();
      if (!peer.sourceSystem().equals(binding.get("source_system")) || !peer.environment().equals(binding.get("environment"))) {
        throw OaIntegrationException.conflict("OA_DOCUMENT_PEER_CONFLICT", "需求来源与当前 OA 审批通道不一致");
      }
      documentId = binding.get("external_document_id").toString();
    }
    jdbc.update("""
        INSERT INTO lp_oa_technical_flow(source_system,environment,oa_form_id,accounting_month,external_document_id)
        VALUES(?,?,?,?,?) ON DUPLICATE KEY UPDATE id=id
        """, peer.sourceSystem(), peer.environment(), task.getOaFormId(), task.getAccountingMonth(), documentId);
    var flow = jdbc.query(FLOW + "WHERE f.oa_form_id=? AND f.accounting_month=? FOR UPDATE",
        this::flow, task.getOaFormId(), task.getAccountingMonth()).getFirst();
    if (!flow.sourceSystem().equals(peer.sourceSystem()) || !flow.environment().equals(peer.environment())
        || !flow.documentId().equals(documentId)) throw OaIntegrationException.conflict("OA_FLOW_SCOPE_CONFLICT", "该产品月份已关联其他 OA 来源");
    return flow;
  }

  public Flow lockFlow(long id) {
    var rows = jdbc.query(FLOW + "WHERE f.id=? FOR UPDATE", this::flow, id);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public Flow findFlow(long id) {
    var rows = jdbc.query(FLOW + "WHERE f.id=?", this::flow, id);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  public void bindDispatch(QuoteTechTask task, Flow flow, int assignmentVersion, long messageId) {
    reserveDispatch(task, flow, assignmentVersion, messageId);
    invalidateFinance(flow.id());
  }

  /** 退回追加先占用产品行。两步回执确认后再更新原技术流程的资料确认状态。 */
  public void reserveDispatch(QuoteTechTask task, Flow flow, int assignmentVersion, long messageId) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_task SET oa_flow_id=?,oa_environment=?,oa_assignment_version=?,oa_dispatch_message_id=?,
          external_system=?,external_task_status='SYNC_PENDING',external_last_error=NULL,
          task_version=task_version+1,updated_at=NOW(3)
        WHERE id=? AND task_version=? AND active_flag=1
        """, flow.id(), flow.environment(), assignmentVersion, messageId, flow.sourceSystem(), task.getId(), task.getTaskVersion()) != 1) {
      throw OaIntegrationException.conflict("OA_DISPATCH_CONFLICT", "分派时任务版本已变化");
    }
  }

  public void bindExternalFlow(QuoteTechTask task, String externalFlowId) {
    var flow = lockFlow(task.getOaFlowId());
    if (flow.externalFlowId() != null && !Objects.equals(flow.externalFlowId(), externalFlowId)) {
      throw OaIntegrationException.conflict("OA_FLOW_ID_CONFLICT", "同一单据月份收到不同 OA 流程身份");
    }
    if (flow.externalFlowId() == null) {
      jdbc.update("UPDATE lp_oa_technical_flow SET external_flow_id=?,updated_at=NOW(3) WHERE id=?", externalFlowId, flow.id());
    }

  }

  public boolean dispatchUnconfirmed(long taskId, boolean rejected, String error) {
    // 追加分派失败只撤销本次尝试。已生效的分派与原提交仍可办理。
    if (rejected && jdbc.update("""
        UPDATE lp_quote_tech_task t JOIN lp_quote_tech_oa_recipient active
          ON active.id=(SELECT r.id FROM lp_quote_tech_oa_recipient r
             WHERE r.task_id=t.id AND r.active_flag=1 AND r.dispatch_status='CONFIRMED'
               AND r.action='ASSIGN' AND r.assignment_version<t.oa_assignment_version
             ORDER BY (r.assignee_user_id=t.assignee_user_id) DESC,r.assignee_user_id LIMIT 1)
        SET t.external_task_status='PUBLISHED',t.external_last_error=?,
          t.assignee_user_id=active.assignee_user_id,t.assignee_name=active.assignee_name,
          t.external_retry_count=t.external_retry_count+1,t.external_last_sync_at=NOW(3),
          t.task_version=t.task_version+1,t.updated_at=NOW(3)
        WHERE t.id=? AND t.active_flag=1
        """, error,taskId) == 1) return true;
    jdbc.update("""
        UPDATE lp_quote_tech_task SET external_task_status=?,external_last_error=?,
          task_status=CASE WHEN ? THEN 'UNASSIGNED' ELSE task_status END,
          assignee_user_id=CASE WHEN ? THEN NULL ELSE assignee_user_id END,
          assignee_name=CASE WHEN ? THEN NULL ELSE assignee_name END,
          external_retry_count=external_retry_count+1,external_last_sync_at=NOW(3),task_version=task_version+1,updated_at=NOW(3)
        WHERE id=?
        """, rejected ? "SYNC_FAILED" : "UNKNOWN", error, rejected, rejected, rejected, taskId);
    return false;
  }

  public void invalidateFinance(Long flowId) {
    if (flowId == null) return;
    jdbc.update("""
        UPDATE lp_oa_technical_flow SET finance_ready=0,finance_confirmed_fingerprint=NULL,
          finance_confirmed_by=NULL,finance_confirmed_at=NULL,updated_at=NOW(3) WHERE id=?
        """, flowId);
  }

  public void linkSubmission(long submissionId, long messageId) {
    if (jdbc.update("UPDATE lp_quote_tech_submission SET outbound_message_id=?,row_version=row_version+1 WHERE id=? AND outbound_message_id IS NULL AND submission_status='PREPARED'",
        messageId, submissionId) != 1) throw OaIntegrationException.conflict("OA_SUBMISSION_MESSAGE_CONFLICT", "提交已绑定发送报文");
  }

  public void markSending(long submissionId) {
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='SENDING',row_version=row_version+1 WHERE id=? AND submission_status='PREPARED'", submissionId);
  }

  public void markUnknown(long submissionId) {
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='UNKNOWN',row_version=row_version+1 WHERE id=? AND submission_status='SENDING'", submissionId);
  }

  public void acceptSubmission(long submissionId, String externalFlowId) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_submission SET submission_status='SENT',sent_at=NOW(3),external_flow_id=?,
          external_submission_id=CAST(id AS CHAR),row_version=row_version+1
        WHERE id=? AND submission_status IN ('SENDING','UNKNOWN')
        """, externalFlowId, submissionId) != 1) throw OaIntegrationException.conflict("OA_SUBMISSION_STATE_CONFLICT", "提交状态已变化");
  }

  public void rejectSubmission(long submissionId) {
    if (jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='FAILED',row_version=row_version+1 WHERE id=? AND submission_status IN ('SENDING','UNKNOWN')", submissionId) != 1) {
      throw OaIntegrationException.conflict("OA_SUBMISSION_STATE_CONFLICT", "提交状态已变化");
    }
  }

  public void decision(long submissionId, String decision, long messageId) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_submission SET submission_status=?,decision_message_id=?,decided_at=NOW(3),row_version=row_version+1
        WHERE id=? AND submission_status='SENT'
        """, decision, messageId, submissionId) != 1) throw OaIntegrationException.conflict("OA_DECISION_CONFLICT", "提交已存在审批结论");
  }

  public void acceptSequence(long taskId, long sequence, String eventId) {
    jdbc.update("UPDATE lp_quote_tech_task SET external_callback_seq=GREATEST(COALESCE(external_callback_seq,0),?),external_last_event_id=?,updated_at=NOW(3) WHERE id=?", sequence, eventId, taskId);
  }

  /** 派发状态决定哪些产品需要提交。流程就绪不等于报价员已采用，更不代替 OA 审批。 */
  public record SubmissionReadiness(Map<Long, Boolean> products) {
    public boolean ready(Long itemId) {
      if (itemId != null) return Boolean.TRUE.equals(products.get(itemId));
      return !products.isEmpty() && !products.containsValue(false);
    }
  }

  public SubmissionReadiness submissionReadiness(long flowId) {
    // 首次派发被明确拒收后会留下空任务。回执未定、已有接收人或提交的任务仍须核对版本。
    var items = jdbc.query("""
        SELECT t.oa_form_item_id, COUNT(*) = COUNT(CASE
          WHEN t.task_status IN ('SUBMITTED','APPROVED','RETURN_PENDING')
            AND t.external_task_status='PUBLISHED' AND p.effective_version_id IS NOT NULL THEN 1 END)
        FROM lp_quote_tech_task t
        LEFT JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
        WHERE t.oa_flow_id=? AND t.active_flag=1
          AND NOT (t.task_status='UNASSIGNED' AND t.assignee_user_id IS NULL
            AND (t.external_task_status <=> 'SYNC_FAILED')
            AND EXISTS (SELECT 1 FROM lp_quote_tech_oa_recipient r WHERE r.task_id=t.id
              GROUP BY r.task_id
              HAVING COUNT(*) = COUNT(CASE WHEN r.dispatch_status='REJECTED'
                AND r.active_flag=0 AND r.latest_submission_id IS NULL THEN 1 END)))
        GROUP BY t.oa_form_item_id
        """, (rs, i) -> Map.entry(rs.getLong(1), rs.getBoolean(2)), flowId);
    return new SubmissionReadiness(items.stream().collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, Map.Entry::getValue)));
  }

  public boolean refreshFinance(long flowId) {
    return refreshSubmissions(flowId).ready(null);
  }

  public SubmissionReadiness refreshSubmissions(long flowId) {
    var submissions = submissionReadiness(flowId);
    // 相同的就绪状态保留原审批时间。该行也是技术报价核算输入版本的一部分。
    int value = submissions.ready(null) ? 1 : 0;
    jdbc.update("UPDATE lp_oa_technical_flow SET finance_ready=?,updated_at=NOW(3) WHERE id=? AND NOT (finance_ready <=> ?)",
        value, flowId, value);
    return submissions;
  }

  public List<String> businessUnits(long flowId) {
    return jdbc.queryForList("SELECT DISTINCT business_unit_type FROM lp_quote_tech_task WHERE oa_flow_id=?", String.class, flowId);
  }

  /** 保持已有整单指纹的顺序与编码。单品另绑定产品、分工及有效版本。 */
  public record SubmittedVersion(long itemId, long taskId, int assignment, Long effectiveVersion, String basis) {}

  public List<SubmittedVersion> submittedVersions(long flowId) {
    return jdbc.query("""
        SELECT t.oa_form_item_id,t.id task_id,t.oa_assignment_version,p.effective_version_id,
               r.id,s.id submission_id,s.technical_version_id,s.content_fingerprint
        FROM lp_quote_tech_task t JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.active_flag=1
        JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id
        LEFT JOIN lp_quote_tech_product p ON p.id=s.product_id AND p.task_id=t.id AND p.active_flag=1
        WHERE t.oa_flow_id=? AND t.active_flag=1 AND r.todo_status IN ('SUBMITTED','DONE','RETURN_PENDING') AND s.submission_status IN ('SENT','APPROVED')
        ORDER BY t.id,r.id
        """, (rs, i) -> new SubmittedVersion(rs.getLong("oa_form_item_id"), rs.getLong("task_id"),
            rs.getInt("oa_assignment_version"), rs.getObject("effective_version_id", Long.class),
            rs.getLong("id") + ":" + rs.getLong("submission_id") + ":"
                + rs.getLong("technical_version_id") + ":" + rs.getString("content_fingerprint")), flowId);
  }

  public String submissionBasis(long flowId) {
    return submissionBasis(submittedVersions(flowId));
  }

  public static String submissionBasis(List<SubmittedVersion> versions) {
    return versions.stream().map(SubmittedVersion::basis).toList().toString();
  }

  public void confirmFinance(long flowId, String fingerprint, long userId) {
    if (jdbc.update("""
        UPDATE lp_oa_technical_flow SET finance_confirmed_fingerprint=?,finance_confirmed_by=?,finance_confirmed_at=NOW(3),updated_at=NOW(3)
        WHERE id=? AND finance_ready=1
        """, fingerprint, userId, flowId) != 1) throw OaIntegrationException.conflict("FINANCE_NOT_READY", "技术资料尚未全部提交");
  }

  private Flow flow(ResultSet row, int index) throws SQLException {
    return new Flow(row.getLong("id"), row.getString("source_system"), row.getString("environment"),
        row.getLong("oa_form_id"), row.getString("accounting_month"), row.getString("external_document_id"),
        row.getString("bound_flow_id"), row.getLong("finance_sequence"), row.getBoolean("finance_ready"), row.getObject("finance_user_id", Long.class),
        row.getString("finance_confirmed_fingerprint"));
  }
}
