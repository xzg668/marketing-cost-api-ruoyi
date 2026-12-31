package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModules.Scope;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 本单办理中的版本与跨单可用版本分开查询。历史占用记录不能代表资料已生效。 */
@Repository
public class TechnicalDataSharedModuleRepository {
  public record Owner(long moduleId, long productId, long taskId, long quoteItemId,
      String materialNo, String moduleType, String taskStatus, String moduleStatus,
      Long assigneeId, String assigneeName, Long versionId, String versionStatus,
      String businessUnit, String organization, String accountingMonth) {}

  private static final String OWNER_COLUMNS = """
      SELECT m.id,m.product_id,p.task_id,p.oa_form_item_id,p.material_no,m.module_type,
        t.task_status,m.module_status,m.assignee_user_id,m.assignee_name,m.current_version_id,
        v.version_status,t.business_unit_type,t.applicable_org_code,p.accounting_month
      """;
  private static final String OWNER_FROM = """
      FROM lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
      JOIN lp_quote_tech_task t ON t.id=p.task_id
      LEFT JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id
      """;
  private static final String OWNER_SELECT = OWNER_COLUMNS + OWNER_FROM;
  private final JdbcTemplate jdbc;

  public TechnicalDataSharedModuleRepository(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public Owner module(long productId, String type) {
    return one(jdbc.query(OWNER_SELECT + " WHERE p.id=? AND m.module_type=?", this::owner, productId, type));
  }

  private static final String REQUESTED_FEES = """
        WHERE p.oa_form_item_id=? AND p.accounting_month=? AND p.active_flag=1 AND t.active_flag=1
          AND m.module_type='PROFILE' AND m.requirement_reason_code=?
        """;

  public Owner requestedFees(long quoteItemId, String month) {
    return one(jdbc.query(OWNER_SELECT + REQUESTED_FEES, this::owner, quoteItemId, month,
        TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES));
  }

  public Owner effectiveRequestedFees(long quoteItemId, String month) {
    return one(jdbc.query(OWNER_SELECT + REQUESTED_FEES + """
        AND t.task_status IN ('SUBMITTED','APPROVED','RETURN_PENDING')
        AND p.product_status IN ('SUBMITTED','APPROVED') AND p.effective_version_id IS NOT NULL
        AND m.module_status IN ('SUBMITTED','APPROVED') AND v.version_status IN ('SUBMITTED','APPROVED')
        """, this::owner, quoteItemId, month, TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES));
  }

  private static final String ACTIVE_MODULE = """
      WHERE p.content_schema_version=2 AND p.active_flag=1 AND t.active_flag=1
        AND t.task_status<>'CANCELLED' AND m.module_type=?
        AND COALESCE(m.requirement_reason_code,'') NOT IN ('JJB_PRODUCT_FEES_REQUESTED','PLATE_VACUUM_ONLY','CMS_AUXILIARY_WITH_POWER')
      """;

  public List<Owner> working(Scope scope, String type) {
    return jdbc.query(OWNER_SELECT + ACTIVE_MODULE + """
        AND p.oa_form_item_id=? AND p.accounting_month=?
        AND BINARY COALESCE(TRIM(p.material_no),'')=BINARY ?
        AND (m.assignee_user_id IS NOT NULL OR m.current_version_id IS NOT NULL)
        """, this::owner, type, scope.itemId(), scope.month(), scope.material());
  }

  /** 先按本月包装子件缩小范围。读取价格前仍须校验原提交版本、审批和资料确认。 */
  public List<Owner> packagePrices(String businessUnit, String organization, String month, List<String> codes) {
    if (codes.isEmpty()) return List.of();
    var params = new java.util.ArrayList<Object>(List.of("PACKAGE", businessUnit, organization, month));
    // 历史占位料号也参与候选筛选，ApprovedPackagePrices 仍逐行核对真实图号、规格和单位。
    var candidates = new java.util.ArrayList<>(codes);
    candidates.add("/"); candidates.add("／");
    params.addAll(candidates);
    return jdbc.query(OWNER_SELECT + """
        JOIN lp_quote_tech_data_version ev ON ev.id=p.effective_version_id AND ev.product_id=p.id
        LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id
        """ + ACTIVE_MODULE + """
        AND t.business_unit_type=? AND t.applicable_org_code=? AND p.accounting_month=?
        AND t.task_status IN ('SUBMITTED','APPROVED') AND p.product_status IN ('SUBMITTED','APPROVED')
        AND m.module_status IN ('SUBMITTED','APPROVED') AND v.product_id=p.id
        AND v.version_status IN ('SUBMITTED','APPROVED') AND ev.version_status IN ('SUBMITTED','APPROVED')
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_module pending
          WHERE pending.product_id=p.id AND pending.required_flag=1 AND pending.module_status NOT IN ('SUBMITTED','APPROVED'))
        AND EXISTS (SELECT 1 FROM lp_quote_tech_package_item pi WHERE pi.version_id=ev.id
          AND pi.source_snapshot_json LIKE '%"confirmedUnitPrice"%'
          AND pi.component_material_no IN (""" + String.join(",", java.util.Collections.nCopies(candidates.size(), "?")) + """
        ))
        ORDER BY COALESCE(f.finance_confirmed_at,t.submitted_at,p.effective_at) DESC, m.id DESC
        """, this::owner, params.toArray());
  }

  public record FurnaceRecord(Owner owner, String model, String evidence) {}

  /** 明确选否也参加最新记录的选择，避免旧工艺在下次报价时重新出现。 */
  public List<FurnaceRecord> furnaces(String organization, Long quoteItemId) {
    String productFilter = quoteItemId == null ? "" : """
        JOIN oa_form_item i ON i.id=? AND i.deleted=0 AND (
          (NULLIF(TRIM(i.material_no),'') IS NOT NULL AND BINARY TRIM(p.material_no)=BINARY TRIM(i.material_no))
          OR (NULLIF(TRIM(i.material_no),'') IS NULL AND BINARY TRIM(p.source_model)=BINARY NULLIF(TRIM(i.sunl_model),'')))
        """;
    var params = new java.util.ArrayList<Object>();
    if (quoteItemId != null) params.add(quoteItemId);
    params.add("AUXILIARY");
    params.add(organization);
    return jdbc.query(OWNER_COLUMNS + ",p.source_model,a.source_snapshot_json " + OWNER_FROM + productFilter + """
        JOIN lp_quote_tech_data_version ev ON ev.id=p.effective_version_id AND ev.product_id=p.id
        JOIN lp_quote_tech_aux_item a ON a.version_id=ev.id AND a.line_no=1
        LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id
        """ + ACTIVE_MODULE + """
        AND t.business_unit_type='COMMERCIAL' AND t.applicable_org_code=?
        AND t.task_status IN ('SUBMITTED','APPROVED') AND p.product_status IN ('SUBMITTED','APPROVED')
        AND m.module_status IN ('SUBMITTED','APPROVED') AND v.product_id=p.id
        AND v.version_status IN ('SUBMITTED','APPROVED') AND ev.version_status IN ('SUBMITTED','APPROVED')
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_module pending
          WHERE pending.product_id=p.id AND pending.required_flag=1 AND pending.module_status NOT IN ('SUBMITTED','APPROVED'))
        AND (JSON_TYPE(JSON_EXTRACT(a.source_snapshot_json,'$.furnace'))='OBJECT'
          OR JSON_EXTRACT(a.source_snapshot_json,'$.noFurnace')=TRUE)
        ORDER BY COALESCE(f.finance_confirmed_at,t.submitted_at,p.effective_at) DESC,ev.id DESC
        """, (row, index) -> new FurnaceRecord(owner(row,index), row.getString("source_model"),
            row.getString("source_snapshot_json")), params.toArray());
  }

  public List<Owner> submitted(Scope scope, String type) {
    return jdbc.query(OWNER_SELECT + """
        JOIN lp_quote_tech_data_version ev ON ev.id=p.effective_version_id AND ev.product_id=p.id
        LEFT JOIN lp_oa_technical_flow f ON f.id=t.oa_flow_id AND f.oa_form_id=t.oa_form_id
        """ + ACTIVE_MODULE + """
        AND NOT (m.module_type='NET_LOSS' AND COALESCE(m.reference_source_type,'')=?)
        AND BINARY TRIM(p.material_no)=BINARY ? AND t.business_unit_type=? AND t.applicable_org_code=?
        AND t.task_status IN ('SUBMITTED','APPROVED') AND p.product_status IN ('SUBMITTED','APPROVED')
        AND m.module_status IN ('SUBMITTED','APPROVED') AND v.product_id=p.id
        AND v.version_status IN ('SUBMITTED','APPROVED') AND ev.version_status IN ('SUBMITTED','APPROVED')
        AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_module pending
          WHERE pending.product_id=p.id AND pending.required_flag=1 AND pending.module_status NOT IN ('SUBMITTED','APPROVED'))
        ORDER BY COALESCE(f.finance_confirmed_at, t.submitted_at, p.effective_at), m.id
        """, this::owner, type, TechnicalDataNetLossRules.PUBLIC_SOURCE, scope.material(), scope.businessUnit(), scope.organization());
  }

  private Owner one(List<Owner> values) { return values.isEmpty() ? null : values.getFirst(); }

  private Owner owner(java.sql.ResultSet row, int index) throws java.sql.SQLException {
    return new Owner(row.getLong("id"), row.getLong("product_id"), row.getLong("task_id"),
        row.getLong("oa_form_item_id"), row.getString("material_no"), row.getString("module_type"),
        row.getString("task_status"), row.getString("module_status"), row.getObject("assignee_user_id", Long.class),
        row.getString("assignee_name"), row.getObject("current_version_id", Long.class), row.getString("version_status"),
        row.getString("business_unit_type"), row.getString("applicable_org_code"), row.getString("accounting_month"));
  }
}
