package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.BomCostingRow;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/**
 * lp_bom_costing_row 访问层。
 *
 * <p>报价产品核算入口按 {@code oa_no + oa_form_item_id + top_product_code + period_month}
 * 隔离快照；旧正式拍平入口没有产品行上下文时 {@code oa_form_item_id} 可为空。
 */
@Mapper
public interface BomCostingRowMapper extends BaseMapper<BomCostingRow> {
  record DrawingPurchase(Long sourceNodeId, String declaredCode, String materialCode, String unit) {}

  /** 检查当前计价批次的每个图库采购位置，不能因一处还原就忽略同图号的其他用料。 */
  @Select("""
      SELECT CAST(SUBSTRING_INDEX(SUBSTRING_INDEX(TRIM(TRAILING '/' FROM h.path),'/',-1),'ED:',-1)
                  AS UNSIGNED) AS sourceNodeId, h.material_code AS declaredCode, b.material_code AS materialCode, b.unit AS unit
      FROM lp_quote_costing_workspace w
      JOIN lp_bom_costing_row b ON b.oa_form_item_id=w.oa_form_item_id
        AND BINARY b.build_batch_id=BINARY w.current_bom_build_batch_id
      JOIN lp_bom_costing_row_source_ref r ON r.costing_row_id=b.id
      JOIN lp_bom_raw_hierarchy h ON h.id=r.source_raw_hierarchy_id
      WHERE w.oa_form_item_id=#{itemId} AND w.period_month=#{month}
        AND b.oa_no=#{oaNo} AND b.period_month=#{month} AND b.price_org_code=#{org}
        AND h.source_line_key LIKE 'E_DRAWING|%' AND h.path REGEXP '/ED:[0-9]+/$' AND h.material_code LIKE 'DRAW-P%'
        AND b.is_costing_row=1
      """)
  List<DrawingPurchase> currentDrawingPurchases(@Param("oaNo") String oaNo, @Param("itemId") Long itemId,
      @Param("month") String month, @Param("org") String org);

  /**
   * 批量 upsert 拍平后的结算行。
   *
   * @param rows 一批结算行；上层自控每批 ≤ 500 行
   * @return MySQL 协议受影响行数（INSERT=1，UPDATE 命中=2）
   */
  @Insert(
      "<script>"
          + "INSERT INTO lp_bom_costing_row ("
          + "  oa_no, oa_form_item_id, top_product_code, parent_code, material_code, level, path,"
          + "  qty_per_parent, qty_per_top, is_costing_row, subtree_cost_required,"
          + "  raw_hierarchy_node_id, matched_settlement_rule_id, settlement_row_type,"
          + "  material_name, material_spec, unit, material_attribute, shape_attr, source_category, cost_element_code,"
          + "  bom_purpose, bom_version, u9_is_cost_flag, effective_from, effective_to,"
          + "  build_batch_id, built_at, price_org_code, material_organization_code,"
          + "  period_month, as_of_date, raw_version_effective_from,"
          + "  manual_modified, business_unit_type"
          + ") VALUES "
          + "<foreach collection='rows' item='e' separator=','>"
          + "  (#{e.oaNo}, #{e.oaFormItemId}, #{e.topProductCode}, #{e.parentCode}, #{e.materialCode}, #{e.level}, #{e.path},"
          + "   #{e.qtyPerParent}, #{e.qtyPerTop}, #{e.isCostingRow}, #{e.subtreeCostRequired},"
          + "   #{e.rawHierarchyNodeId}, #{e.matchedSettlementRuleId}, #{e.settlementRowType},"
          + "   #{e.materialName}, #{e.materialSpec}, #{e.unit}, #{e.materialAttribute}, #{e.shapeAttr}, #{e.sourceCategory}, #{e.costElementCode},"
          + "   #{e.bomPurpose}, #{e.bomVersion}, #{e.u9IsCostFlag}, #{e.effectiveFrom}, #{e.effectiveTo},"
          + "   #{e.buildBatchId}, #{e.builtAt}, #{e.priceOrgCode}, #{e.materialOrganizationCode},"
          + "   #{e.periodMonth}, #{e.asOfDate}, #{e.rawVersionEffectiveFrom},"
          + "   COALESCE(#{e.manualModified}, 0), #{e.businessUnitType})"
          + "</foreach>"
          + " ON DUPLICATE KEY UPDATE"
          + "  oa_form_item_id = VALUES(oa_form_item_id),"
          + "  parent_code = VALUES(parent_code),"
          + "  level = VALUES(level),"
          + "  path = VALUES(path),"
          + "  qty_per_parent = VALUES(qty_per_parent),"
          + "  qty_per_top = VALUES(qty_per_top),"
          + "  is_costing_row = VALUES(is_costing_row),"
          + "  subtree_cost_required = VALUES(subtree_cost_required),"
          + "  raw_hierarchy_node_id = VALUES(raw_hierarchy_node_id),"
          + "  matched_settlement_rule_id = VALUES(matched_settlement_rule_id),"
          + "  settlement_row_type = VALUES(settlement_row_type),"
          + "  material_name = VALUES(material_name),"
          + "  material_spec = VALUES(material_spec),"
          + "  unit = VALUES(unit),"
          + "  material_attribute = VALUES(material_attribute),"
          + "  shape_attr = VALUES(shape_attr),"
          + "  source_category = VALUES(source_category),"
          + "  cost_element_code = VALUES(cost_element_code),"
          + "  bom_purpose = VALUES(bom_purpose),"
          + "  bom_version = VALUES(bom_version),"
          + "  u9_is_cost_flag = VALUES(u9_is_cost_flag),"
          + "  effective_from = VALUES(effective_from),"
          + "  effective_to = VALUES(effective_to),"
          + "  build_batch_id = VALUES(build_batch_id),"
          + "  built_at = VALUES(built_at),"
          + "  price_org_code = VALUES(price_org_code),"
          + "  material_organization_code = VALUES(material_organization_code),"
          + "  period_month = VALUES(period_month),"
          + "  business_unit_type = VALUES(business_unit_type),"
          + "  manual_modified = VALUES(manual_modified)"
          + "</script>")
  int batchUpsert(@Param("rows") List<BomCostingRow> rows);

  @Select("SELECT r.*, EXISTS(SELECT 1 FROM lp_bom_costing_row_source_ref sr WHERE sr.costing_row_id=r.id AND sr.source_part_type='TECH_PACKAGE') AS supplemental_packaging FROM lp_bom_costing_row r WHERE oa_no=#{oaNo} AND oa_form_item_id=#{item} "
      + "AND top_product_code=#{product} AND period_month=#{month} AND calculation_scope=#{scope} ORDER BY path,id")
  List<BomCostingRow> selectCalculationRows(@Param("oaNo") String oaNo, @Param("item") Long item,
      @Param("product") String product, @Param("month") String month, @Param("scope") String scope);

  /** T15：拿 OA 涉及的去重料号清单（主档同步入口用），不限 asOfDate / version。 */
  @Select("SELECT DISTINCT material_code FROM lp_bom_costing_row WHERE calculation_scope='' AND oa_no=#{oaNo}")
  List<String> selectDistinctMaterialCodesByOaNo(@Param("oaNo") String oaNo);

  /** 每个产品只同步自己的当前月份料号，整单不能在每个产品上重新同步全单。 */
  @Select(
      "SELECT DISTINCT material_code, material_organization_code "
          + "FROM lp_bom_costing_row "
          + "WHERE calculation_scope='' AND oa_no=#{oaNo} "
          + "AND oa_form_item_id=#{itemId} AND period_month=#{periodMonth}")
  List<BomCostingRow> selectDistinctMaterialCodesWithOrgByProduct(
      @Param("oaNo") String oaNo,
      @Param("itemId") Long itemId,
      @Param("periodMonth") String periodMonth);

  /**
   * BOM 可用性检查只需要快照头信息，显式列出字段，避免旧库缺少新结算规则字段时
   * MyBatis-Plus 默认 SELECT 全实体列导致检查失败。
   */
  @Select(
      "SELECT bom_purpose, bom_version, effective_from, effective_to, "
          + "build_batch_id, period_month, price_org_code "
          + "FROM lp_bom_costing_row "
          + "WHERE calculation_scope='' AND (#{oaNo} IS NULL OR oa_no=#{oaNo}) "
          + "AND top_product_code=#{topProductCode} "
          + "AND price_org_code=#{priceOrgCode} "
          + "AND (#{periodMonth} IS NULL OR period_month=#{periodMonth}) "
          + "ORDER BY built_at DESC, id DESC "
          + "LIMIT 1")
  BomCostingRow selectAvailabilitySnapshot(
      @Param("oaNo") String oaNo,
      @Param("topProductCode") String topProductCode,
      @Param("periodMonth") String periodMonth,
      @Param("priceOrgCode") String priceOrgCode);

  @Select(
      "SELECT period_month "
          + "FROM lp_bom_costing_row "
          + "WHERE calculation_scope='' AND oa_no=#{oaNo} "
          + "AND oa_form_item_id=#{oaFormItemId} "
          + "AND top_product_code=#{topProductCode} "
          + "ORDER BY built_at DESC, id DESC "
          + "LIMIT 1")
  String selectLatestQuoteCostingPeriod(
      @Param("oaNo") String oaNo,
      @Param("oaFormItemId") Long oaFormItemId,
      @Param("topProductCode") String topProductCode);

  @Select(
      "SELECT r.*, EXISTS(SELECT 1 FROM lp_bom_costing_row_source_ref sr WHERE sr.costing_row_id=r.id AND sr.source_part_type='TECH_PACKAGE') AS supplemental_packaging "
          + "FROM lp_bom_costing_row r "
          + "WHERE calculation_scope='' AND oa_no=#{oaNo} "
          + "AND oa_form_item_id=#{oaFormItemId} "
          + "AND top_product_code=#{topProductCode} "
          + "AND period_month=#{periodMonth} "
          + "AND NOT EXISTS (SELECT 1 FROM lp_quote_effective_bom_node n "
          + "JOIN lp_quote_bom_monthly_snapshot s ON s.id=n.origin_monthly_snapshot_id "
          + "WHERE n.build_batch_id=CAST(r.build_batch_id AS BINARY) AND s.bom_source IN ('TECH_REFERENCE','TECH_UPLOAD') "
          + "AND s.sync_status != 'SUCCESS') "
          + "ORDER BY path ASC, id ASC")
  List<BomCostingRow> selectQuoteCostingSnapshot(
      @Param("oaNo") String oaNo,
      @Param("oaFormItemId") Long oaFormItemId,
      @Param("topProductCode") String topProductCode,
      @Param("periodMonth") String periodMonth);
  @Select("SELECT EXISTS(SELECT 1 FROM lp_quote_effective_bom_node n "
      + "JOIN lp_quote_bom_monthly_snapshot s ON s.id=n.origin_monthly_snapshot_id "
      + "WHERE n.build_batch_id=#{batch} AND s.bom_source IN ('TECH_REFERENCE','TECH_UPLOAD') "
      + "AND s.sync_status != 'SUCCESS')")
  boolean hasUnsubmittedTechnicalBatch(@Param("batch") String batch);

  /** 图库重新组树或直接更正已有自制件用料时，上一批结算行不能代表尚未提交的修订。 */
  @Select("""
      SELECT EXISTS (
        SELECT 1 FROM lp_quote_bom_preparation_record p
        JOIN lp_quote_bom_supplement_version v
          ON v.id = p.electronic_source_version_id AND v.preparation_id = p.id
          AND v.oa_form_item_id = p.oa_form_item_id AND v.period_month = p.cost_period_month
        WHERE p.oa_form_item_id = #{itemId} AND p.cost_period_month = #{month}
          AND p.active_flag = 1 AND v.active_flag = 1 AND p.preparation_status = 'NEED_TECH'
          AND p.electronic_workflow_stage = 'E_DRAWING_COMPOSED'
          AND v.version_status = 'DRAFT' AND v.reused_from_version_id IS NOT NULL)
      OR EXISTS (
        SELECT 1 FROM lp_quote_tech_product product
        JOIN lp_quote_tech_task task ON task.id = product.task_id AND task.active_flag = 1
        JOIN lp_quote_tech_module m ON m.product_id = product.id AND m.module_type = 'MANUFACTURING'
        WHERE product.oa_form_item_id = #{itemId} AND product.accounting_month = #{month}
          AND product.active_flag = 1 AND task.task_status <> 'CANCELLED'
          AND m.requirement_reason_code = 'MANUFACTURING_USAGE_CORRECTION'
          AND m.current_version_id IS NOT NULL
          AND (product.effective_version_id IS NULL OR m.module_status NOT IN ('SUBMITTED','APPROVED')))
      """)
  boolean hasPendingDrawingRevision(@Param("itemId") Long itemId, @Param("month") String month);

}
