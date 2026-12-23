package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyAcceptance;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 资料送达、领导审批通过、报价员最终采用分属不同步骤。复用图库的本轮 OA 通知核对。 */
@Component
public class TechnicalModuleAcceptance {
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;

  public TechnicalModuleAcceptance(JdbcTemplate jdbc, OaMessageCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  private record Approval(boolean signed, Long workflow, Long applied, String document) {}

  private record Submission(long item, Approval decision) {}

  /**
   * 上传或参考 BOM 要整份审批，独立补录的直接工资和板换真空炉也要核对本轮。
   * 普通模块保留原有报价员提前核对能力。图库用料单独核实图纸版本及办理范围。
   */
  public Set<Long> awaitingApproval(long formId, Long itemId) {
    var submitted = jdbc.query("""
        SELECT DISTINCT t.oa_form_item_id,
               s.submission_status='APPROVED' AND s.decided_at IS NOT NULL signed_decision,
               w.id, w.applied_version, d.external_document_id
        FROM lp_quote_tech_task t
        JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
        JOIN lp_quote_tech_data_version e ON e.id=p.effective_version_id AND e.product_id=p.id
        JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.active_flag=1
          AND r.todo_status IN ('SUBMITTED','DONE','RETURN_PENDING')
        JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id AND s.task_id=t.id
          AND s.recipient_id=r.id AND s.submission_round=r.submission_round
          AND s.product_id=p.id AND s.submission_status IN ('SENT','APPROVED')
          AND (e.technical_bom_json IS NOT NULL OR EXISTS (
            SELECT 1 FROM lp_quote_tech_module m
            WHERE m.product_id=p.id AND m.required_flag=1
              AND (m.module_type='SALARY' OR (m.module_type IN ('AUXILIARY','SOLDER')
                AND m.requirement_reason_code IN ('PLATE_VACUUM_ONLY','PLATE_VACUUM_AND_AUXILIARY','PLATE_VACUUM_KEEP_AUXILIARY',
                  'PLATE_VACUUM_AND_SOLDER','PLATE_VACUUM_KEEP_SOLDER')))
              AND m.current_version_id=s.technical_version_id AND m.assignee_user_id=r.assignee_user_id))
        LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id
        LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=f.oa_form_id AND d.source_system=f.source_system
          AND d.environment=f.environment AND d.external_document_id=f.external_document_id
        LEFT JOIN lp_oa_workflow_state w ON w.source_system=d.source_system AND w.environment=d.environment
          AND w.workflow_request_id=d.external_document_id AND w.form_version=d.source_version
          AND s.source_form_version=d.source_version AND s.sent_at IS NOT NULL AND w.sync_error IS NULL
          AND w.state IN ('COSTING','RECOSTING','COMPLETED')
        WHERE t.oa_form_id=? AND (? IS NULL OR t.oa_form_item_id=?) AND t.active_flag=1
          AND t.oa_flow_id IS NOT NULL AND t.task_status IN ('SUBMITTED','APPROVED','RETURN_PENDING')
        """, (rs, n) -> new Submission(rs.getLong(1), new Approval(rs.getBoolean(2),
            rs.getObject(3,Long.class), rs.getObject(4,Long.class), rs.getString(5))),
        formId, itemId, itemId);
    var checked = new HashMap<Approval, Boolean>();
    var pending = new LinkedHashSet<Long>();
    for (var row : submitted) {
      if (!checked.computeIfAbsent(row.decision(), decision -> approved(formId, decision))) {
        pending.add(row.item());
      }
    }
    return Set.copyOf(pending);
  }

  private boolean approved(long formId, Approval decision) {
    return decision.signed() || decision.workflow() != null && decision.applied() != null
        && ElectronicDrawingSupplyAcceptance.matchesCostingNotice(jdbc, codec, formId,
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
