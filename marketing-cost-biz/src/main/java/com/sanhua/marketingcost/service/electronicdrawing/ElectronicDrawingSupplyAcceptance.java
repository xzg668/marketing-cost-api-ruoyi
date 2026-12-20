package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotification;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationHandler.Scope;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** Checks the frozen declaration and the original COSTING notice for this submission round. */
@Service
public class ElectronicDrawingSupplyAcceptance {
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;

  private final QuotePricingPeriod period;

  public ElectronicDrawingSupplyAcceptance(JdbcTemplate jdbc, OaMessageCodec codec, QuotePricingPeriod period) {
    this.jdbc = jdbc;
    this.codec = codec;
    this.period = period;
  }

  private record Decision(String state, Long formId, Long workflowId, Long applied, String documentId, Long declaredVersionId) {}

  public String status(Long itemId, String month, Long sourceId) {
    if (sourceId == null) return null;
    var decision = declaration(itemId, month, sourceId);
    if (decision == null) return null;
    if ("EDITING".equals(decision.state()) && decision.declaredVersionId() != null
        && sourceId > decision.declaredVersionId()
        && copiesKeepSupplies(itemId, month, sourceId, decision.declaredVersionId())) {
      var original = declaration(itemId, month, decision.declaredVersionId());
      if (original != null) decision = original;
    }
    if (!"CHECK_NOTICE".equals(decision.state())) return decision.state();
    return matchesCostingNotice(jdbc,codec,decision.formId(),decision.workflowId(),decision.applied(),decision.documentId()) ? "ACCEPTED" : "WAIT_APPROVAL";
  }

  private Decision declaration(Long itemId, String month, Long sourceId) {
    var decisions = jdbc.query("""
        SELECT CASE
          WHEN m.id IS NULL OR v.id IS NULL OR e.id IS NULL OR e.content_fingerprint IS NULL
            OR v.content_fingerprint IS NULL OR m.module_status NOT IN ('SUBMITTED','APPROVED')
            OR e.version_status NOT IN ('SUBMITTED','APPROVED') OR v.version_status NOT IN ('SUBMITTED','APPROVED')
            OR t.id IS NULL OR t.task_status NOT IN ('SUBMITTED','APPROVED','RETURN_PENDING')
            OR p.product_status NOT IN ('SUBMITTED','APPROVED')
            OR COALESCE(JSON_LENGTH(JSON_EXTRACT(e.manufacturing_json,'$.supplies')),0)=0
            OR NOT (v.manufacturing_json <=> e.manufacturing_json)
            OR EXISTS (
              SELECT 1 FROM JSON_TABLE(e.manufacturing_json,'$.supplies[*]' COLUMNS(
                node_id BIGINT PATH '$.sourceNodeId',mode VARCHAR(20) PATH '$.mode',
                item_no VARCHAR(128) PATH '$.itemNo',drawing_no VARCHAR(128) PATH '$.drawingNo',
                catalog_matched BOOL PATH '$.catalogMatched' DEFAULT 'false' ON EMPTY)) supplied
              LEFT JOIN lp_electronic_drawing_source_node actual ON actual.id=supplied.node_id
                AND actual.supplement_version_id=n.supplement_version_id
              WHERE actual.id IS NULL OR NOT (BINARY actual.match_status <=> BINARY CONCAT('TECH_',supplied.mode))
                OR NOT (BINARY actual.technical_item_no <=> BINARY COALESCE(supplied.item_no,supplied.drawing_no))
                OR NOT (BINARY actual.drawing_code <=> BINARY supplied.drawing_no)
                OR NOT ((actual.resolved_material_code IS NOT NULL) <=> supplied.catalog_matched))
            OR NOT (BINARY JSON_UNQUOTE(JSON_EXTRACT(e.manufacturing_json,'$.evidence.drawingSourceVersionId'))
                    <=> BINARY CAST(n.supplement_version_id AS CHAR)) THEN 'EDITING'
          WHEN (%s) OR t.source_system='QUOTE_ADMIN_DIRECT' AND t.task_status='SUBMITTED' AND t.assignee_user_id>0
            AND m.assignee_user_id=t.assignee_user_id AND t.oa_flow_id IS NULL AND t.oa_dispatch_message_id IS NULL
            AND COALESCE(t.oa_assignment_version,0)=0 AND t.external_task_id IS NULL AND t.external_task_status IS NULL
            AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_oa_recipient other WHERE other.task_id=t.id AND other.active_flag=1)
            THEN 'ACCEPTED'
          WHEN s.submission_status IN ('SENT','APPROVED') AND s.sent_at IS NOT NULL
            AND s.technical_version_id=v.id AND s.content_fingerprint=v.content_fingerprint
            AND s.submission_round=r.submission_round AND s.assignee_user_id=m.assignee_user_id
            AND JSON_CONTAINS(s.module_types_json,JSON_QUOTE('MANUFACTURING'))
            AND r.todo_status IN ('SUBMITTED','DONE','RETURN_PENDING') AND s.source_form_version=d.source_version
            AND w.sync_error IS NULL AND w.form_version=d.source_version AND w.state IN ('COSTING','RECOSTING','COMPLETED') THEN 'CHECK_NOTICE'
          ELSE 'WAIT_APPROVAL' END state,t.oa_form_id,w.id,w.applied_version,d.external_document_id,
          CAST(JSON_UNQUOTE(JSON_EXTRACT(e.manufacturing_json,'$.evidence.drawingSourceVersionId')) AS UNSIGNED)
        FROM (SELECT DISTINCT supplement_version_id FROM lp_electronic_drawing_source_node WHERE supplement_version_id=?
          AND match_status IN ('TECH_PURCHASE','TECH_MANUFACTURE','TECH_OUTSOURCE')) n
        LEFT JOIN lp_quote_tech_product p ON p.oa_form_item_id=? AND p.accounting_month=? AND p.active_flag=1
        LEFT JOIN lp_quote_tech_task t ON t.id=p.task_id AND t.active_flag=1
          AND t.oa_form_item_id=p.oa_form_item_id AND t.accounting_month=p.accounting_month
        LEFT JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.module_type='MANUFACTURING' AND m.required_flag=1
        LEFT JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id AND v.product_id=p.id
        LEFT JOIN lp_quote_tech_data_version e ON e.id=p.effective_version_id AND e.product_id=p.id
        LEFT JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.assignee_user_id=m.assignee_user_id AND r.active_flag=1
        LEFT JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id AND s.task_id=t.id AND s.product_id=p.id AND s.recipient_id=r.id
        LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id AND f.accounting_month=t.accounting_month
        LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=f.oa_form_id AND d.source_system=f.source_system
          AND d.environment=f.environment AND d.external_document_id=f.external_document_id
        LEFT JOIN lp_oa_workflow_state w ON w.source_system=d.source_system AND w.environment=d.environment
          AND w.workflow_request_id=d.external_document_id
        """.formatted(TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL),
        (rs,i) -> new Decision(rs.getString(1),rs.getObject(2,Long.class),rs.getObject(3,Long.class),
        rs.getObject(4,Long.class),rs.getString(5),rs.getObject(6,Long.class)), sourceId, itemId, month);
    if (decisions.isEmpty()) return null;
    if (decisions.size()!=1) throw new IllegalStateException("本产品的图库补录来源不唯一");
    return decisions.getFirst();
  }

  private record Copy(long parent, String original, String revised) {}

  // 限本单、本产品、本月逐版核对。仅其他分支自动匹配件的用量有变时，继续核对实际计价路径。
  private boolean copiesKeepSupplies(Long itemId, String month, long current, long declared) {
    while (current > declared) {
      var previous = jdbc.query("""
          SELECT parent.id, parent.composition_fingerprint, child.composition_fingerprint
          FROM lp_quote_bom_supplement_version child
          JOIN lp_quote_bom_supplement_version parent ON parent.id=child.reused_from_version_id AND parent.id<child.id
          WHERE child.id=? AND child.oa_form_item_id=? AND child.period_month=?
            AND parent.oa_form_item_id=child.oa_form_item_id AND parent.period_month=child.period_month
            AND child.preparation_id=parent.preparation_id AND BINARY child.material_org_code=BINARY parent.material_org_code
            AND BINARY child.quote_product_code=BINARY parent.quote_product_code
            AND BINARY child.electronic_drawing_no=BINARY parent.electronic_drawing_no
            AND child.version_status='APPROVED' AND parent.version_status='APPROVED'
            AND child.active_flag=1 AND parent.active_flag=1
            AND child.drawing_result_id IS NOT NULL AND parent.drawing_result_id IS NOT NULL
            AND child.drawing_result_id<>parent.drawing_result_id
            AND child.composition_fingerprint IS NOT NULL AND parent.composition_fingerprint IS NOT NULL
            AND (SELECT COUNT(*) FROM lp_electronic_drawing_source_node WHERE supplement_version_id=parent.id)
                =(SELECT COUNT(DISTINCT corrected_from_source_node_id) FROM lp_electronic_drawing_source_node WHERE supplement_version_id=child.id)
            AND NOT EXISTS (
              SELECT 1 FROM lp_electronic_drawing_source_node b
              LEFT JOIN lp_electronic_drawing_source_node a ON a.id=b.corrected_from_source_node_id
              WHERE b.supplement_version_id=child.id AND (a.id IS NULL OR a.supplement_version_id<>parent.id OR NOT (
                (b.qty <=> a.qty OR child.composition_fingerprint<>parent.composition_fingerprint)
                AND (b.source_row_no,BINARY b.source_sequence,BINARY b.parent_source_sequence,BINARY b.drawing_code,
                 BINARY b.source_name,BINARY b.quantity_unit,BINARY b.material,BINARY b.importance_class,
                 BINARY b.hsf_risk_class,b.reference_weight,BINARY b.reference_weight_unit,BINARY b.source_remark,
                 BINARY b.match_status,BINARY b.technical_item_no,BINARY b.resolved_material_code)
                <=> (a.source_row_no,BINARY a.source_sequence,BINARY a.parent_source_sequence,BINARY a.drawing_code,
                 BINARY a.source_name,BINARY a.quantity_unit,BINARY a.material,BINARY a.importance_class,
                 BINARY a.hsf_risk_class,a.reference_weight,BINARY a.reference_weight_unit,BINARY a.source_remark,
                 BINARY a.match_status,BINARY a.technical_item_no,BINARY a.resolved_material_code))))
            AND (SELECT COUNT(*) FROM lp_electronic_drawing_source_node WHERE supplement_version_id=child.id)
                =(SELECT COUNT(*) FROM lp_electronic_drawing_source_node WHERE supplement_version_id=parent.id)
          """, (rs, i) -> new Copy(rs.getLong(1), rs.getString(2), rs.getString(3)), current, itemId, month);
      if (previous.isEmpty()) return false;
      var copy = previous.getFirst();
      if (!copy.original().equals(copy.revised()) && !independentQuantityChange(current, copy)) return false;
      current = copy.parent();
    }
    return current == declared;
  }

  private boolean independentQuantityChange(long current, Copy copy) {
    var rows = jdbc.query("""
        SELECT dst.path, b.match_status, a.qty, b.qty,
               src.qty_per_top=dst.qty_per_top AND src.qty_per_parent=dst.qty_per_parent
        FROM lp_electronic_drawing_source_node b
        JOIN lp_electronic_drawing_source_node a ON a.id=b.corrected_from_source_node_id
        LEFT JOIN lp_quote_bom_supplement_detail src ON src.supplement_version_id=a.supplement_version_id
          AND src.source_electronic_node_id=a.id AND src.node_source_type='E_DRAWING'
        LEFT JOIN lp_quote_bom_supplement_detail dst ON dst.supplement_version_id=b.supplement_version_id
          AND dst.source_electronic_node_id=b.id AND dst.node_source_type='E_DRAWING' AND BINARY dst.path=BINARY src.path
        WHERE b.supplement_version_id=? AND (NOT (b.qty <=> a.qty)
          OR b.match_status IN ('TECH_PURCHASE','TECH_MANUFACTURE','TECH_OUTSOURCE'))
        """, (rs, i) -> new DrawingQuantityChange.Line(rs.getString(1), rs.getString(2),
            rs.getBigDecimal(3), rs.getBigDecimal(4), rs.getBoolean(5)), current);
    return DrawingQuantityChange.keepsSupplies(copy.original(), copy.revised(), rows);
  }

  public static boolean matchesCostingNotice(JdbcTemplate jdbc, OaMessageCodec codec, long formId, long workflowId,
      long applied, String documentId) {
    // Completion can follow an accepted costing transition. The completion notice itself
    // does not approve technical inputs. Only a real COSTING notice for this round counts.
    var notices = jdbc.queryForList("""
        SELECT n.semantic_hash,m.raw_payload FROM lp_oa_workflow_notification n
        JOIN lp_oa_integration_message m ON m.id=n.message_id
        WHERE n.flow_id=? AND n.sequence_no<=? AND m.direction='INBOUND' AND m.interface_type='WORKFLOW_EVENT'
          AND m.status='PROCESSED' AND JSON_UNQUOTE(JSON_EXTRACT(m.raw_payload,'$.eventType'))='COSTING'
        ORDER BY n.sequence_no DESC LIMIT 1
        """, workflowId, applied);
    if (notices.isEmpty()) return false;
    var row = notices.getFirst();
    var notice = OaWorkflowNotification.parse(codec.readQuotation((String)row.get("raw_payload")));
    if (!documentId.equals(notice.requestId())) return false;
    var people = new ArrayList<Long>();
    var submissions = new ArrayList<Long>();
    jdbc.query("""
        SELECT r.id,r.latest_submission_id FROM lp_quote_tech_oa_recipient r JOIN lp_quote_tech_task t ON t.id=r.task_id
        WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1 ORDER BY t.id,r.id
        """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> {
          people.add(rs.getLong(1));
          var id = rs.getObject(2,Long.class);
          if (id != null) submissions.add(id);
        }, formId);
    var results = new ArrayList<Long>();
    results.add(null);
    results.addAll(jdbc.queryForList("SELECT id FROM lp_quote_final_submission WHERE oa_form_id=?", Long.class, formId));
    return results.stream().anyMatch(result -> codec.canonicalHash(Map.of("notice",notice,"scope",
        new Scope(people,submissions,result,false))).equals(row.get("semantic_hash")));
  }

  public void requireForPublication(long formId, Long itemId) {
    var rows = jdbc.queryForList("""
        SELECT p.oa_form_item_id,p.cost_period_month,p.electronic_source_version_id,f.business_unit_type
        FROM lp_quote_bom_preparation_record p JOIN oa_form f ON f.id=p.oa_form_id
        WHERE p.oa_form_id=? AND (? IS NULL OR p.oa_form_item_id=?) AND p.active_flag=1
          AND EXISTS (SELECT 1 FROM lp_electronic_drawing_source_node n WHERE n.supplement_version_id=p.electronic_source_version_id
                       AND n.match_status IN ('TECH_PURCHASE','TECH_MANUFACTURE','TECH_OUTSOURCE'))
        """,formId,itemId,itemId);
    if (rows.isEmpty()) return;
    String activeMonth = period.currentMonth((String)rows.getFirst().get("business_unit_type"));
    for (var row : rows) {
      if (!activeMonth.equals(row.get("cost_period_month"))) continue;
      var state=status(((Number)row.get("oa_form_item_id")).longValue(),(String)row.get("cost_period_month"),
          ((Number)row.get("electronic_source_version_id")).longValue());
      if (!"ACCEPTED".equals(state)) throw new IllegalArgumentException("WAIT_APPROVAL".equals(state)
          ? "图库用料待领导审批，本轮资料尚不能用于核算" : "图库用料尚未提交生效，不能核算");
    }
  }
}
