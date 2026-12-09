package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent.ApprovedDirect;
import com.sanhua.marketingcost.entity.QuoteTechSalaryItem;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyAcceptance;
import java.util.Collection;
import java.util.HashMap;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Find the latest approved salary declaration for each reference. Drafts never publish a rate. */
@Repository
public class ApprovedReferenceWages {
  private final NamedParameterJdbcTemplate db;
  private final TechnicalDataVersionContentCodec content;
  private final OaMessageCodec json;

  public ApprovedReferenceWages(org.springframework.jdbc.core.JdbcTemplate db, TechnicalDataVersionContentCodec content, OaMessageCodec json) {
    this.db = new NamedParameterJdbcTemplate(db);
    this.content = content;
    this.json = json;
  }

  private record Candidate(String code, long version, long form, Long workflow, Long applied, String document,
      boolean signed, String snapshot, String source, java.math.BigDecimal amount) {}

  public Map<String,ApprovedDirect> find(Collection<String> codes, int year, String unit) {
    if (codes.isEmpty()) return Map.of();
    var candidates = db.query("""
      SELECT m.reference_source_id code,v.id version_id,t.oa_form_id,w.id workflow_id,w.applied_version,
          d.external_document_id,s.submission_status='APPROVED' signed_decision,i.source_snapshot_json,i.source_reference_id,i.amount
      FROM lp_quote_tech_module m
      JOIN lp_quote_tech_product p ON p.id=m.product_id AND p.active_flag=1 AND p.effective_version_id IS NOT NULL
      JOIN lp_quote_tech_task t ON t.id=p.task_id AND t.active_flag=1 AND t.business_unit_type=:unit
      JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id AND v.product_id=p.id
      JOIN lp_quote_tech_salary_item i ON i.version_id=v.id AND i.labor_type='DIRECT'
      JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.active_flag=1 AND r.assignee_user_id=m.assignee_user_id
      JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id AND s.recipient_id=r.id
        AND s.task_id=t.id AND s.product_id=p.id AND s.technical_version_id=v.id AND s.content_fingerprint=v.content_fingerprint
        AND s.submission_round=r.submission_round AND s.assignee_user_id=m.assignee_user_id
        AND JSON_CONTAINS(s.module_types_json,JSON_QUOTE('SALARY'))
      LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id AND f.accounting_month=t.accounting_month
      LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=f.oa_form_id AND d.source_system=f.source_system
        AND d.environment=f.environment AND d.external_document_id=f.external_document_id
      LEFT JOIN lp_oa_workflow_state w ON w.source_system=d.source_system AND w.environment=d.environment
        AND w.workflow_request_id=d.external_document_id AND w.form_version=d.source_version
      LEFT JOIN lp_oa_integration_message notice ON notice.id=(
        SELECT n.message_id FROM lp_oa_workflow_notification n JOIN lp_oa_integration_message z ON z.id=n.message_id
        WHERE n.flow_id=w.id AND n.sequence_no<=w.applied_version AND z.direction='INBOUND' AND z.interface_type='WORKFLOW_EVENT'
          AND z.status='PROCESSED' AND JSON_UNQUOTE(JSON_EXTRACT(z.raw_payload,'$.eventType'))='COSTING'
        ORDER BY n.sequence_no DESC LIMIT 1)
      WHERE m.module_type='SALARY' AND m.reference_source_id IN (:codes) AND m.entry_mode='REFERENCE'
        AND p.accounting_month BETWEEN :first AND :last AND t.accounting_month=p.accounting_month
        AND m.module_status IN ('APPROVED','SUBMITTED') AND v.version_status IN ('APPROVED','SUBMITTED')
        AND p.product_status IN ('APPROVED','SUBMITTED') AND t.task_status IN ('APPROVED','SUBMITTED')
        AND r.todo_status IN ('SUBMITTED','DONE') AND JSON_EXTRACT(i.source_snapshot_json,'$.directAdjustment.mode') IS NOT NULL
        AND ((s.submission_status='APPROVED' AND s.decided_at IS NOT NULL)
          OR (s.submission_status='SENT' AND s.sent_at IS NOT NULL AND s.source_form_version=d.source_version
            AND w.sync_error IS NULL AND w.state IN ('COSTING','RECOSTING','COMPLETED') AND notice.id IS NOT NULL))
      ORDER BY COALESCE(s.decided_at,notice.processed_at) DESC,s.id DESC
      """,Map.of("codes",codes,"unit",unit,"first",year+"-01","last",year+"-12"),
        (rs,n)->new Candidate(rs.getString("code"),rs.getLong("version_id"),rs.getLong("oa_form_id"),
            rs.getObject("workflow_id",Long.class),rs.getObject("applied_version",Long.class),rs.getString("external_document_id"),
            rs.getBoolean("signed_decision"),rs.getString("source_snapshot_json"),rs.getString("source_reference_id"),rs.getBigDecimal("amount")));
    var result = new HashMap<String,ApprovedDirect>();
    for (var c : candidates) {
      if (result.containsKey(c.code())) continue;
      if (!c.signed() && !ElectronicDrawingSupplyAcceptance.matchesCostingNotice(db.getJdbcTemplate(),json,c.form(),
          c.workflow(),c.applied(),c.document())) continue;
      var item = new QuoteTechSalaryItem();
      item.setSourceReferenceId(c.source());
      item.setSourceSnapshotJson(c.snapshot());
      var e = content.salaryEvidence(item);
      if (e==null || !"DIRECT".equals(e.laborType()) || e.directAdjustment()==null || e.reference()==null || e.cmsItem()==null
          || !c.code().equals(e.reference().materialNo()) || !unit.equals(e.reference().businessUnitType())
          || year!=e.reference().costYear() || e.adoptedAmount().compareTo(c.amount())!=0)
        throw new IllegalStateException("已审批参考工资与保存的直接工资不一致");
      result.put(c.code(),new ApprovedDirect(c.version(),e.cmsItem().sourcePeriod(),e.sourceAmount(),e.directAdjustment()));
    }
    return result;
  }
}
