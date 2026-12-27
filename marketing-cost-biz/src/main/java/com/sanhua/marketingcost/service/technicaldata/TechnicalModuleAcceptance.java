package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.oa.OaCostingNotice;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 资料送达、领导审批通过、报价员最终采用分属不同步骤。按产品核对本轮 OA 通知。 */
@Component
public class TechnicalModuleAcceptance {
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;

  public TechnicalModuleAcceptance(JdbcTemplate jdbc, OaMessageCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  private record Approval(boolean signed, Long workflow, Long applied, String document) {}

  private record Workflow(long id, long applied, String document) {}
  private record Submission(long item, long id, Workflow workflow) {}

  /** 所有经 OA 提交的技术资料均须等本轮到达核算员。管理员本地直提不经过 OA。 */
  public Set<Long> awaitingApproval(long formId, Long itemId) {
    var submitted = jdbc.query("""
        SELECT t.oa_form_item_id, s.id, w.id, w.applied_version, d.external_document_id
        FROM lp_quote_tech_task t
        JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.active_flag=1
          AND r.todo_status IN ('SUBMITTED','DONE','RETURN_PENDING')
        LEFT JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id AND s.task_id=t.id
          AND s.assignee_user_id=r.assignee_user_id
          AND s.recipient_id=r.id AND s.submission_round=r.submission_round
          AND s.submission_status IN ('SENT','APPROVED')
        LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id
        LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=f.oa_form_id AND d.source_system=f.source_system
          AND d.environment=f.environment AND d.external_document_id=f.external_document_id
        LEFT JOIN lp_oa_workflow_state w ON w.source_system=d.source_system AND w.environment=d.environment
          AND w.workflow_request_id=d.external_document_id AND w.form_version=d.source_version
          AND s.source_form_version=d.source_version AND s.sent_at IS NOT NULL AND w.sync_error IS NULL
          AND w.state IN ('COSTING','RECOSTING','COMPLETED','TECHNICAL')
        WHERE t.oa_form_id=? AND (? IS NULL OR t.oa_form_item_id=?) AND t.active_flag=1
          AND t.oa_flow_id IS NOT NULL AND t.task_status IN ('SUBMITTED','APPROVED','RETURN_PENDING')
          AND NOT (%s)
        """.formatted(TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL),
        (rs, n) -> new Submission(rs.getLong(1), rs.getLong(2), rs.getObject(3) == null ? null :
            new Workflow(rs.getLong(3), rs.getLong(4), rs.getString(5))), formId, itemId, itemId);
    var checked = new HashMap<Workflow, Set<Long>>();
    var pending = new LinkedHashSet<Long>();
    for (var row : submitted) {
      if (row.workflow() == null || !checked.computeIfAbsent(row.workflow(), w ->
          OaCostingNotice.approvedSubmissions(jdbc, codec, formId, w.id(), w.applied(), w.document())).contains(row.id())) {
        pending.add(row.item());
      }
    }
    return Set.copyOf(pending);
  }

  private boolean approved(long formId, Approval decision) {
    return decision.signed() || decision.workflow() != null && decision.applied() != null
        && OaCostingNotice.matchesCurrentScope(jdbc, codec, formId,
            decision.workflow(), decision.applied(), decision.document());
  }

  boolean accepted(QuoteTechTask task, Long moduleId, Long versionId) {
    if (TechnicalDataAdminDirectSave.isPublished(task)) return true;
    if (task.getOaFlowId() == null || moduleId == null || versionId == null) return false;
    // OA 流程可以早于本次补录。核对任务和产品的办理月，流程按原单、当前提交及审批回执核对。
    var decisions = jdbc.query("""
        SELECT s.submission_status='APPROVED' AND s.decided_at IS NOT NULL AS signed_decision,
               w.id, w.applied_version, d.external_document_id
        FROM lp_quote_tech_module m
        JOIN lp_quote_tech_product p ON p.id=m.product_id AND p.task_id=? AND p.active_flag=1
        JOIN lp_quote_tech_task t ON t.id=p.task_id AND t.active_flag=1
            AND t.oa_form_item_id=p.oa_form_item_id AND t.accounting_month=p.accounting_month
        JOIN lp_quote_tech_data_version v ON v.product_id=p.id AND v.id=m.current_version_id
        JOIN lp_quote_tech_data_version e ON e.product_id=p.id AND e.id=p.effective_version_id
        JOIN lp_quote_tech_oa_recipient r ON r.task_id=p.task_id AND r.active_flag=1
            AND r.assignee_user_id=m.assignee_user_id AND r.todo_status IN ('SUBMITTED','DONE')
        JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id AND s.task_id=p.task_id
            AND s.recipient_id=r.id AND s.product_id=p.id AND s.assignee_user_id=m.assignee_user_id
            AND s.technical_version_id=v.id AND s.content_fingerprint=v.content_fingerprint
            AND s.submission_round=r.submission_round AND JSON_CONTAINS(s.module_types_json,JSON_QUOTE(m.module_type))
        JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id
            AND f.id=? AND f.oa_form_id=?
        LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=f.oa_form_id AND d.source_system=f.source_system
            AND d.environment=f.environment AND d.external_document_id=f.external_document_id
        LEFT JOIN lp_oa_workflow_state w ON w.source_system=d.source_system AND w.environment=d.environment
            AND w.workflow_request_id=d.external_document_id AND w.form_version=d.source_version
        WHERE m.id=? AND m.current_version_id=? AND m.module_status IN ('SUBMITTED','APPROVED')
          AND v.version_status IN ('SUBMITTED','APPROVED') AND e.version_status IN ('SUBMITTED','APPROVED')
          AND (m.module_type<>'DRAWING_BOM' OR (v.technical_bom_json <=> e.technical_bom_json))
          AND ((s.submission_status='APPROVED' AND s.decided_at IS NOT NULL)
            OR (s.submission_status='SENT' AND s.sent_at IS NOT NULL AND s.source_form_version=d.source_version
                AND w.sync_error IS NULL AND w.state IN ('COSTING','RECOSTING','COMPLETED')))
        """, (rs, n) -> new Approval(rs.getBoolean(1),rs.getObject(2,Long.class),
            rs.getObject(3,Long.class), rs.getString(4)),
        task.getId(), task.getOaFlowId(), task.getOaFormId(), moduleId, versionId);
    return decisions.size() == 1 && approved(task.getOaFormId(), decisions.getFirst());
  }
}
