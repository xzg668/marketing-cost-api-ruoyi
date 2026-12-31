package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput;
import com.sanhua.marketingcost.service.costing.CmsCostInputRevision;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import com.sanhua.marketingcost.dto.CostRunFeeQuery;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.service.CostInputRevisionService;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService;
import com.sanhua.marketingcost.service.NetLossRateQuery;
import com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class CostInputRevisionServiceImpl implements CostInputRevisionService {

  static final List<String> SOURCE_TABLES =
      List.of(
          "lp_department_fund_rate",
          "lp_quality_loss_rate",
          "lp_manufacture_rate",
          "lp_three_expense_rate",
          "lp_other_expense_rate",
          "lp_product_property",
          "lp_product_property_rule",
          // Whole-quote preparation must rebuild pricing rows when a settlement fee rule changes.
          "lp_bom_settlement_rule",
          "lp_bom_byproduct_cost_rule",
          "lp_cost_business_rule");

  static final String SOURCE_CHECKSUM_SQL = "CHECKSUM TABLE " + SOURCE_TABLES.stream()
      .map(table -> "`" + table + "`").collect(java.util.stream.Collectors.joining(","));

  // Keep the corrected policy in the revision after rebuilding removes the old
  // fee row. Products without an affected occurrence retain their exact revision.
  static final String PROCESS_FEE_SHAPE_SCOPE_SQL =
      "SELECT 1 FROM lp_quote_costing_workspace w JOIN lp_quote_effective_bom_node n"
          + " ON n.build_batch_id=w.current_bom_build_batch_id WHERE w.oa_form_item_id=? AND w.period_month=?"
          + " AND n.material_name LIKE '%烧结基座%' AND n.material_name NOT LIKE '%毛坯%'"
          + " AND n.effective_material_shape IN ('MANUFACTURE','PURCHASE') LIMIT 1";

  static final String OUTSOURCE_FEE_SCOPE_SQL =
      "SELECT 1 FROM lp_quote_costing_workspace w JOIN lp_quote_effective_bom_node n"
          + " ON n.build_batch_id=w.current_bom_build_batch_id"
          + " WHERE w.oa_form_item_id=? AND w.period_month=? AND (n.effective_material_shape='OUTSOURCE'"
          + " OR EXISTS (SELECT 1 FROM lp_bom_raw_hierarchy h WHERE h.id=n.source_hierarchy_id"
          + " AND h.source_category IN ('委外加工件','委外加工','委外件','委外','OUTSOURCE'))) LIMIT 1";

  static final String OUTSOURCE_FEE_PRICE_REVISIONS_SQL = """
      SELECT DISTINCT p.id,p.rule_version,p.rule_enabled,p.price_type
      FROM lp_quote_costing_workspace w
      JOIN lp_bom_costing_row b ON b.oa_form_item_id=w.oa_form_item_id
          AND CONVERT(b.build_batch_id USING utf8mb4) COLLATE utf8mb4_bin
              = CONVERT(w.current_bom_build_batch_id USING utf8mb4) COLLATE utf8mb4_bin
          AND CONVERT(b.period_month USING utf8mb4) COLLATE utf8mb4_bin
              = CONVERT(w.period_month USING utf8mb4) COLLATE utf8mb4_bin
      JOIN lp_material_price_type p ON CONVERT(p.business_unit_type USING utf8mb4) COLLATE utf8mb4_bin
              = CONVERT(w.business_unit_type USING utf8mb4) COLLATE utf8mb4_bin
          AND CONVERT(p.material_code USING utf8mb4) COLLATE utf8mb4_bin
              = CONVERT(b.material_code USING utf8mb4) COLLATE utf8mb4_bin
          AND CONVERT(p.price_org_code USING utf8mb4) COLLATE utf8mb4_bin IN
              (CONVERT(b.price_org_code USING utf8mb4) COLLATE utf8mb4_bin,'ALL')
      WHERE w.oa_form_item_id=? AND w.period_month=? AND b.settlement_row_type='OUTSOURCED_PROCESS_FEE'
          AND p.special_rule=2 AND p.price_usage='OUTSOURCE_PROCESS_FEE'
      ORDER BY p.id
      """;

  // Explicit purchase selections present in this product's current BOM need a
  // one-time rebuild under the corrected processing-layer recovery rule. Keep
  // the marker after the old recovery disappears so later retries reuse it.
  static final String PURCHASE_LAYER_SCRAP_SCOPE_SQL =
      "SELECT 1 FROM lp_quote_costing_workspace w JOIN lp_quote_effective_bom_node n"
          + " ON n.build_batch_id=w.current_bom_build_batch_id WHERE w.oa_form_item_id=? AND w.period_month=?"
          + " AND n.shape_resolution_source='QUOTATION_SELECTION'"
          + " AND n.effective_material_shape='PURCHASE' LIMIT 1";

  // 仅本期正在使用的完整补录 BOM 上卷件需要按新口径再算。排除旧批次和普通 U9。
  static final String TECHNICAL_ROLLUP_SCOPE_SQL = """
      SELECT 1 FROM lp_quote_costing_workspace w
      JOIN lp_bom_costing_row b ON b.oa_form_item_id=w.oa_form_item_id
          AND CONVERT(b.build_batch_id USING utf8mb4) COLLATE utf8mb4_bin
              = CONVERT(w.current_bom_build_batch_id USING utf8mb4) COLLATE utf8mb4_bin
      WHERE w.oa_form_item_id=? AND w.period_month=? AND b.settlement_row_type='SPECIAL_ROLLUP_PARENT'
          AND b.bom_version LIKE 'TB-%' LIMIT 1
      """;

  // 旧计价树按批次冻结。重建以后仍可识别同一来源曾经重复计价，连续核算的输入修订保持稳定。
  static final String DRAWING_PURCHASE_SCOPE_SQL = """
      SELECT 1 FROM lp_quote_costing_workspace w
      JOIN lp_quote_effective_bom_node root ON root.build_batch_id=w.current_bom_build_batch_id
        AND root.node_level=0 AND root.source_bom_type='E_DRAWING'
      JOIN lp_quote_effective_bom_node upper_row ON upper_row.top_product_code=root.top_product_code
        AND upper_row.cost_period_month=root.cost_period_month AND upper_row.price_org_code=root.price_org_code
        AND upper_row.source_bom_batch_id=root.source_bom_batch_id AND upper_row.source_bom_type='E_DRAWING'
        AND upper_row.effective_material_shape='PURCHASE' AND upper_row.node_key LIKE 'SOURCE:E_DRAWING|%'
      JOIN lp_quote_effective_bom_node lower_row ON lower_row.build_batch_id=upper_row.build_batch_id
        AND lower_row.material_code=upper_row.material_code AND lower_row.price_org_code=upper_row.price_org_code
        AND lower_row.qty_per_top=upper_row.qty_per_top AND lower_row.node_level>upper_row.node_level
        AND lower_row.source_bom_type='E_DRAWING' AND lower_row.effective_material_shape='PURCHASE'
      JOIN lp_quote_effective_bom_node make_node ON make_node.build_batch_id=lower_row.build_batch_id
        AND make_node.effective_material_shape='MANUFACTURE' AND make_node.node_level>=upper_row.node_level
        AND make_node.node_level<lower_row.node_level
        AND LEFT(lower_row.node_path,CHAR_LENGTH(make_node.node_path))=make_node.node_path
      JOIN lp_quote_effective_bom_node parent ON parent.build_batch_id=upper_row.build_batch_id
        AND parent.node_key=upper_row.parent_node_key
        AND LEFT(make_node.node_path,CHAR_LENGTH(parent.node_path))=parent.node_path
      WHERE w.oa_form_item_id=? AND w.period_month=? AND upper_row.qty_per_top>0
        AND upper_row.material_code<>''
      LIMIT 1
      """;

  static final String DRAWING_REMOVALS_SQL = """
      SELECT id FROM lp_business_change_log WHERE biz_domain='QUOTE_BOM' AND biz_type='DRAWING_PURCHASE_REMOVAL'
        AND biz_id=? AND oa_no=? AND SUBSTRING_INDEX(before_value,'|',1)=? ORDER BY id
      """;

  static final String DRAWING_DRAFT_REMOVAL_SCOPE_SQL = """
      SELECT 1 FROM lp_business_change_log WHERE biz_domain='QUOTE_BOM' AND biz_type='DRAWING_PURCHASE_REMOVAL'
        AND biz_id=? AND oa_no=? AND before_value LIKE CONCAT(?, '|', ?, '|ED!_DRAFT:%') ESCAPE '!'
      LIMIT 1
      """;

  static final String DRAWING_MANUFACTURE_SCOPE_SQL = """
      SELECT 1 FROM lp_quote_costing_workspace w
      JOIN lp_quote_effective_bom_node root ON root.build_batch_id=w.current_bom_build_batch_id
        AND root.node_level=0 AND root.source_bom_type='E_DRAWING'
      JOIN lp_quote_effective_bom_node upper_row ON upper_row.top_product_code=root.top_product_code
        AND upper_row.cost_period_month=root.cost_period_month AND upper_row.price_org_code=root.price_org_code
        AND upper_row.source_bom_batch_id=root.source_bom_batch_id AND upper_row.source_bom_type='E_DRAWING'
        AND upper_row.effective_material_shape='MANUFACTURE' AND upper_row.node_key LIKE 'SOURCE:E_DRAWING|%'
      JOIN lp_quote_effective_bom_node assembly ON assembly.build_batch_id=upper_row.build_batch_id
        AND assembly.parent_node_key=upper_row.parent_node_key AND assembly.effective_material_shape='MANUFACTURE'
        AND assembly.node_key<>upper_row.node_key AND assembly.source_bom_type='E_DRAWING'
      JOIN lp_quote_effective_bom_node lower_row ON lower_row.build_batch_id=assembly.build_batch_id
        AND lower_row.parent_node_key=assembly.node_key AND lower_row.node_key LIKE 'SOURCE:U9_EXPANDED|%'
        AND lower_row.material_code=upper_row.material_code AND lower_row.price_org_code=upper_row.price_org_code
        AND lower_row.qty_per_top=upper_row.qty_per_top AND lower_row.effective_material_shape='MANUFACTURE'
        AND lower_row.source_bom_type='E_DRAWING'
      WHERE w.oa_form_item_id=? AND w.period_month=? AND upper_row.qty_per_top>0
      LIMIT 1
      """;

  // 这些表按料号定价。其他产品的补价不应使本产品的成本版本失效。
  private static final List<String> MATERIAL_PRICE_TABLES =
      List.of(
          "lp_price_fixed_item",
          "lp_price_linked_item",
          "lp_price_range_item",
          "lp_price_range_factor_rule");
  // 历史业务表与 JSON_TABLE 可能使用不同字符集/排序规则；业务编码统一按精确值去重。
  static final String MATERIAL_CODES_SQL =
      """
      WITH prepared AS (
        SELECT material_code,input_snapshot_json,price_org_code FROM lp_price_prepare_item
        WHERE oa_form_item_id=? AND period_month=? AND current_flag=1
      ), nodes AS (
        SELECT n.material_code,n.price_org_code FROM lp_quote_costing_workspace w
        JOIN lp_quote_effective_bom_node n ON n.build_batch_id=w.current_bom_build_batch_id
        WHERE w.oa_form_item_id=? AND w.period_month=?
      )
      SELECT CONVERT(material_code USING utf8mb4) COLLATE utf8mb4_bin AS material_code
        FROM prepared WHERE material_code IS NOT NULL
      UNION SELECT CONVERT(material_code USING utf8mb4) COLLATE utf8mb4_bin
        FROM nodes WHERE material_code IS NOT NULL
      UNION SELECT CONVERT(c.material_code USING utf8mb4) COLLATE utf8mb4_bin
        FROM prepared p JOIN JSON_TABLE(CAST(p.input_snapshot_json AS JSON),
        '$.components[*]' COLUMNS (material_code VARCHAR(64) PATH '$.materialCode')) c
        WHERE c.material_code IS NOT NULL
      ORDER BY material_code
      """;

  static final String PRIORITY_SCOPES_SQL = """
      WITH prepared AS (
        SELECT material_code,price_org_code,input_snapshot_json FROM lp_price_prepare_item
        WHERE oa_form_item_id=? AND period_month=? AND current_flag=1
      ), nodes AS (
        SELECT n.material_code,n.price_org_code FROM lp_quote_costing_workspace w
        JOIN lp_quote_effective_bom_node n ON n.build_batch_id=w.current_bom_build_batch_id
        WHERE w.oa_form_item_id=? AND w.period_month=?
      )
      SELECT CONVERT(material_code USING utf8mb4) COLLATE utf8mb4_bin AS material_code,
        CONVERT(price_org_code USING utf8mb4) COLLATE utf8mb4_bin AS price_org_code
        FROM prepared WHERE price_org_code IS NOT NULL
      UNION SELECT CONVERT(material_code USING utf8mb4) COLLATE utf8mb4_bin,
        CONVERT(price_org_code USING utf8mb4) COLLATE utf8mb4_bin
        FROM nodes WHERE price_org_code IS NOT NULL
      UNION SELECT CONVERT(c.material_code USING utf8mb4) COLLATE utf8mb4_bin,
        CONVERT(c.price_org_code USING utf8mb4) COLLATE utf8mb4_bin FROM prepared p
        JOIN JSON_TABLE(CAST(p.input_snapshot_json AS JSON),'$.components[*].inputs.pricePriority.scope' COLUMNS (
          material_code VARCHAR(64) PATH '$.materialCode',price_org_code VARCHAR(32) PATH '$.priceOrgCode')) c
        WHERE c.material_code IS NOT NULL AND c.price_org_code IS NOT NULL
      """;

  @Autowired
  private com.sanhua.marketingcost.mapper.FinanceDirectWageMapper financeWages;

  private final JdbcTemplate jdbcTemplate;
  static final String ALTERNATIVE_SELECTION_SQL = "SELECT price_org_code,alternative_group_key,standard_material_code,"
      + "selected_material_code,selection_version,selection_status FROM lp_quote_bom_alternative_selection"
      + " WHERE business_unit_type=? AND oa_no=? AND oa_form_item_id=? AND period_month=? AND current_slot=1"
      + " AND (selection_source<>'AUTO_STANDARD' OR selected_material_code<>standard_material_code)"
      + " ORDER BY price_org_code,alternative_group_key,id";
  private final EffectiveTechnicalDataQueryService effectiveTechnicalDataQueryService;
  private final QuotationMonthlyPriceInputs monthlyInputs;
  @Autowired(required=false)
  private com.sanhua.marketingcost.service.QuotationMaterialShapeInputs materialShapes;
  @Autowired
  private QuoteItemOemStore quoteItemOem;
  @Autowired
  private PlateVacuumPower vacuumPower;
  @Autowired
  private PlateVacuumPower.CmsCoverage cmsCoverage;
  @Autowired(required=false)
  private NetLossRateQuery netLossRates;
  @Autowired
  private MaterialMasterRawMapper propertyMaterials;
  @Autowired
  private CostRunCacheLookupService propertyLookup;

  @Autowired
  public CostInputRevisionServiceImpl(
      JdbcTemplate jdbcTemplate,
      ObjectProvider<EffectiveTechnicalDataQueryService> technicalDataProvider,
      QuotationMonthlyPriceInputs monthlyInputs) {
    this.jdbcTemplate = jdbcTemplate;
    this.effectiveTechnicalDataQueryService = technicalDataProvider.getIfAvailable();
    this.monthlyInputs = java.util.Objects.requireNonNull(monthlyInputs);
  }

  public CostInputRevisionServiceImpl(JdbcTemplate jdbcTemplate, QuotationMonthlyPriceInputs monthlyInputs) {
    this.jdbcTemplate = jdbcTemplate;
    this.effectiveTechnicalDataQueryService = null;
    this.monthlyInputs = java.util.Objects.requireNonNull(monthlyInputs);
  }

  @Override
  public String currentRevision(OaForm form, OaFormItem item) {
    return currentRevision(form, item, form == null ? null : form.getAccountingPeriodMonth());
  }

  @Override
  public String currentRevision(OaForm form, OaFormItem item, String pricingMonth) {
    return pricedRevision(form, item, pricingMonth, null);
  }

  @Override
  public String pricedRevision(OaForm form, OaFormItem item, String pricingMonth, String prepareNo) {
    if (form == null || item == null) {
      throw new IllegalArgumentException("报价表头和产品行不能为空");
    }
    return scopedRevision(
        sourceRevision(),
        form,
        item,
        effectiveTechnicalData(item, pricingMonth),
        pricingMonth, prepareNo);
  }

  @Override
  public Map<Long, String> currentRevisions(OaForm form, List<OaFormItem> items) {
    return currentRevisions(form, items, form == null ? null : form.getAccountingPeriodMonth());
  }

  @Override
  public Map<Long, String> currentRevisions(
      OaForm form, List<OaFormItem> items, String pricingMonth) {
    String sourceRevision = sourceRevision();
    Map<Long, String> revisions = new LinkedHashMap<>();
    if (items != null) {
      for (OaFormItem item : items) {
        if (item != null && item.getId() != null) {
          try {
            revisions.put(
                item.getId(),
                scopedRevision(
                    sourceRevision,
                    form,
                    item,
                    effectiveTechnicalData(item, pricingMonth),
                    pricingMonth, null));
          } catch (EffectiveTechnicalDataException missing) {
            // 不复用该产品的旧成功；worker 逐品执行时记录明确的技术资料缺口。
          }
        }
      }
    }
    return revisions;
  }

  private List<Map<String,Object>> packageRevision(OaForm form, OaFormItem item, String productCode,
      EffectiveTechnicalDataInput input) {
    // 先核算的裸品已经按本款冻结版本计价。整批随后公开同一版本，不能让本款再生成一版成本。
    if (input.materialItems().stream().anyMatch(line -> "PACKAGE".equals(line.moduleType()))) {
      var ownPackage = jdbcTemplate.queryForList("""
          SELECT v.id AS effective_version_id,v.content_fingerprint
          FROM lp_quote_tech_data_version v JOIN lp_quote_tech_product p ON p.id=v.product_id
          WHERE v.id=? AND p.oa_form_item_id=? AND EXISTS (
            SELECT 1 FROM lp_quote_bom_preparation_record b
            WHERE b.oa_form_item_id=p.oa_form_item_id AND b.active_flag=1 AND b.product_type='BARE')
          """, input.sourceVersionId("PACKAGE"), item.getId());
      if (!ownPackage.isEmpty()) return ownPackage;
    }
    return jdbcTemplate.queryForList(
        "SELECT effective_version_id,content_fingerprint FROM lp_quote_bare_package_accepted WHERE material_code=? AND business_unit_type=? AND price_org_code=? ORDER BY product_id",
        productCode, form.getBusinessUnitType(), MaterialOrganization.quoteDataForQuoteProduct(
            form.getProcessCode(), form.getOaNo(), item.getBusinessUnitType(), item.getProductName(), item.getSunlModel(), productCode).priceOrgCode());
  }

  /** 同料号可合并结算，按每条实际来源核对版本与明细，不能只数部品或检查金额是否大于零。 */
  private boolean packageRowsMatch(EffectiveTechnicalDataInput input, long itemId, String month, String prepareNo) {
    var expected = input.materialItems().stream().filter(line -> "PACKAGE".equals(line.moduleType()))
        .map(EffectiveTechnicalDataInput.MaterialLine::sourceSegment).sorted().toList();
    if (expected.isEmpty()) return true;
    var used = jdbcTemplate.queryForList("""
        SELECT SUBSTRING_INDEX(TRIM(TRAILING '/' FROM s.source_path), '/', -1)
        FROM lp_bom_costing_row r JOIN lp_bom_costing_row_source_ref s ON s.costing_row_id=r.id
        WHERE r.oa_form_item_id=? AND r.period_month=? AND s.source_part_type='TECH_PACKAGE'
          AND (? IS NULL OR EXISTS (
            SELECT 1 FROM lp_price_prepare_item p WHERE p.prepare_no=? AND p.bom_row_id=r.id))
        """, String.class, itemId, month, prepareNo, prepareNo);
    return expected.equals(used.stream().sorted().toList());
  }

  private String sourceRevision() {
    StringBuilder canonical = new StringBuilder(1024);
    var checksums = new LinkedHashMap<String, Object>();
    for (var row : jdbcTemplate.queryForList(SOURCE_CHECKSUM_SQL)) {
      String name = String.valueOf(valueIgnoreCase(row, "Table"));
      checksums.put(name.substring(name.lastIndexOf('.') + 1), valueIgnoreCase(row, "Checksum"));
    }
    for (String table : SOURCE_TABLES) {
      Object checksum = checksums.get(table);
      if (checksum == null) throw new IllegalStateException("公共核算资料校验失败：" + table);
      append(canonical, table, checksum);
    }
    return sha256(canonical.toString());
  }

  private String scopedRevision(
      String sourceRevision,
      OaForm form,
      OaFormItem item,
      EffectiveTechnicalDataInput technical,
      String pricingMonth, String prepareNo) {
    var oem = quoteItemOem == null ? null : quoteItemOem.forItem(item.getId());
    boolean direct = oem != null && quoteItemOem.directPurchase(form, item, oem);
    if (!direct) {
      item = com.sanhua.marketingcost.service.quotebom.AdoptedModelProduct.forRevision(jdbcTemplate, form, item, pricingMonth);
    }
    StringBuilder canonical = new StringBuilder(1024);
    append(
        canonical,
        "pricingCalculator",
        com.sanhua.marketingcost.service.pricing.OriginalPriceCalculationVersion.CURRENT);
    append(canonical, "productFeePolicy",
        com.sanhua.marketingcost.service.costing.ProductFeeContract.POLICY_VERSION);
    // Missing department rates used to be stored as zero. Keep those versions as
    // history, but require a new calculation under the mandatory-fee/OA fallback rule.
    append(canonical, "departmentFeePolicy", "U9_OR_OA_REQUIRED_V1");
    // 已存旧版本保持原金额；下次整单核算必须使用包含独立包装料的材料费。
    append(canonical, "materialAggregationPolicy", "PACKAGE_COMPONENT_AND_INDEPENDENT_MATERIAL_V2");
    append(canonical, "surfaceTreatmentPolicy", "EXCLUDE_SINTERED_BASE_SUBTREE_V1");
    append(canonical, "supplierSelectionPolicy", "MAIN_SUPPLIER_BEFORE_PRICE_SOURCE_V1");
    append(canonical, "orderPriceVersionPolicy", "SOURCE_APPROVAL_DATE_THEN_HIGHEST_V1");
    append(canonical, "makePartWeightPolicy", "U9_BOM_WEIGHT_SINGLE_OR_CMS_MATCH_V6");
    append(canonical, "blankQuoteGrossWeightPolicy", "SELECTED_QUOTE_EXPLICIT_NET_WEIGHT_V2");
    append(canonical, "productPropertyPolicy", "U9_FINISHED_TO_BARE_ANNUAL_PROPERTY_V1");
    appendProductRevisions(canonical, form, item, oem != null && oem.enabled());
    // 仅本型号、本年度的有效输入改变时重新核算，不把整张表放入全局校验。
    if (pricingMonth != null && vacuumPower != null) {
      var query = vacuumPower.forQuote(form, item, pricingMonth);
      if (query != null) {
        // 旧版曾把两笔费用同时计入。仅有 CMS 电费的产品切换指纹，并排除未采用的真空炉参数。
        if (cmsCoverage.usesCmsElectricity(item.getId(), pricingMonth))
          append(canonical, "plateVacuumPower", "CMS_" + PlateVacuumPower.CMS_ELECTRICITY);
        else append(canonical, "plateVacuumPower", vacuumPower.inspect(query));
      }
    }
    if (!direct) appendBomNetLossRevision(canonical, form, item, pricingMonth);
    append(canonical, "materialDifferencePolicy",
        com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices.fromQuotation(form).quotationVersion());
    append(canonical, "sources", sourceRevision);
    String productCode = com.sanhua.marketingcost.util.QuoteProductIdentityUtils.resolveCostingCode(item);
    if (!direct && pricingMonth != null && productCode != null) {
      int year = java.time.YearMonth.parse(pricingMonth).getYear();
      String unit = org.springframework.util.StringUtils.hasText(item.getBusinessUnitType())
          ? item.getBusinessUnitType() : form.getBusinessUnitType();
      // 选择工资成品不替换整行，避免把参考成品的其他费率带入本单。
      String wageCode = productCode;
      if (ProductPropertyCoefficients.isModelOnly(productCode, item.getSunlModel())) {
        var org = MaterialOrganization.quoteDataForQuoteProduct(form.getProcessCode(),form.getOaNo(),
            item.getBusinessUnitType(),item.getProductName(),item.getSunlModel(),null);
        var cms = new com.sanhua.marketingcost.service.costing.CmsProductLookup(jdbcTemplate)
            .inspect(item.getId(), pricingMonth, org.materialOrganizationCode(), productCode, item.getSunlModel());
        if (cms.selected() != null) {
          wageCode = cms.selected();
          append(canonical, "cmsProduct", wageCode);
        }
      }
      String auxiliaryCode = technical != null && technical.auxiliaryProductCode() != null
          ? technical.auxiliaryProductCode() : wageCode;
      append(canonical, "cms", CmsCostInputRevision.read(
          jdbcTemplate, unit, year, pricingMonth, wageCode, auxiliaryCode));
      var correction = financeWages == null ? null : financeWages.latestCorrection(wageCode, year, unit);
      if (correction != null && correction.active()) {
        append(canonical, "financeDirectWageOverride", List.of(correction.id(), correction.revision()));
      } else {
        var manual = jdbcTemplate.queryForList("""
            SELECT w.id,w.revision FROM lp_finance_direct_wage w WHERE w.product_code=? AND w.cost_year=?
            AND NOT EXISTS (SELECT 1 FROM cms_cost_source_effective e WHERE e.parent_code=w.product_code
              AND e.cost_year=w.cost_year AND e.source_type='SALARY_DIRECT' AND e.business_unit_type=?)
            """, wageCode, year, unit);
        if (!manual.isEmpty()) append(canonical, "financeDirectWage", manual);
      }
    }
    if (oem != null && oem.enabled()) {
      // 专用费率只影响已选 OEM 的压缩机，不将旧料号表加入全局校验。
      var compressor = quoteItemOem.compressorRate(form, item, productCode);
      if (compressor == null) {
        append(canonical, "oemSalesRatePolicy", "THREE_EXPENSE_ONLY_V1");
      } else {
        append(canonical, "oemSalesRatePolicy", "COMPRESSOR_DIRECT_V2");
        append(canonical, "compressorRateId", compressor.id());
        append(canonical, "compressorRateRevision", compressor.revision());
        append(canonical, "compressorRate", compressor.rate().toPlainString());
      }
      if (!direct) append(canonical, "oemAuxiliaryRequired", oem.auxiliaryRequired());
      // 默认计费沿用原修订，只有实际免收的报价行需要重新核算。
      if (oem.excludesToolingOverhaul()) append(canonical, "oemToolingOverhaulIncluded", false);
    }
    if (!jdbcTemplate.queryForList(PROCESS_FEE_SHAPE_SCOPE_SQL, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "processingFeeShapePolicy", "ACTUAL_OUTSOURCE_ONLY_V1");
    }
    if (!jdbcTemplate.queryForList(OUTSOURCE_FEE_SCOPE_SQL, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "outsourceProcessingFeePolicy", "EACH_EFFECTIVE_OUTSOURCE_OCCURRENCE_V1");
      var feeSources = jdbcTemplate.queryForList(OUTSOURCE_FEE_PRICE_REVISIONS_SQL, item.getId(), pricingMonth);
      if (!feeSources.isEmpty()) append(canonical, "outsourceProcessingFeeSources", feeSources);
    }
    if (!jdbcTemplate.queryForList(PURCHASE_LAYER_SCRAP_SCOPE_SQL, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "purchaseLayerScrapPolicy", "SOLE_QUOTATION_PURCHASE_NO_PROCESSING_RECOVERY_V1");
    }
    if (!jdbcTemplate.queryForList(TECHNICAL_ROLLUP_SCOPE_SQL, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "technicalRollupPolicy", "SELECTED_INPUTS_BY_PATH_AND_SOURCE_VERSION_V1");
    }
    if (!jdbcTemplate.queryForList("""
        SELECT 1 FROM lp_bom_costing_row b
        JOIN lp_bom_costing_row_source_ref s ON s.costing_row_id=b.id
        JOIN lp_bom_raw_hierarchy h ON h.id=s.source_raw_hierarchy_id
        WHERE b.oa_form_item_id=? AND b.period_month=? AND b.unit='卷'
          AND h.source_line_key LIKE 'E_DRAWING|%' LIMIT 1
        """, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "drawingReelUsagePolicy", "U9_DIRECT_PARENT_ISSUE_PER_BASE_V1");
    }
    if (!jdbcTemplate.queryForList(DRAWING_PURCHASE_SCOPE_SQL, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "drawingPurchaseWithinManufacture", "FINANCE_REMOVES_SELECTED_OCCURRENCE_V1");
    }
    var drawingRemovals = jdbcTemplate.queryForList(DRAWING_REMOVALS_SQL, item.getId(), form.getOaNo(), pricingMonth);
    if (!drawingRemovals.isEmpty()) {
      append(canonical, "drawingPurchaseRemovalsSameCompositionV2", drawingRemovals);
      String priceOrg = MaterialOrganization.quoteDataForQuoteProduct(form.getProcessCode(), form.getOaNo(),
          item.getBusinessUnitType(), item.getProductName(), item.getSunlModel(), productCode).priceOrgCode();
      if (!jdbcTemplate.queryForList(DRAWING_DRAFT_REMOVAL_SCOPE_SQL, item.getId(), form.getOaNo(),
          pricingMonth, priceOrg).isEmpty()) {
        // 旧程序发布图库时可能遗漏草稿删除。下次核算不能沿用当时的准备价和成功结果。
        append(canonical, "drawingPurchaseRemovalDraftPublication", "V1");
      }
    }
    if (!jdbcTemplate.queryForList(DRAWING_MANUFACTURE_SCOPE_SQL, item.getId(), pricingMonth).isEmpty()) {
      append(canonical, "drawingManufactureWithinAssembly", "MATCH_FULL_BRANCH_V1");
    }
    var partCostRules = jdbcTemplate.queryForList(
        "SELECT id,revision,product_code,part_code,part_model,shape,manufacture_rate FROM lp_product_part_cost_rule"
            + " WHERE business_unit_type=? AND product_code=? ORDER BY id",
        item.getBusinessUnitType(), productCode);
    // Products without configuration keep their existing saved-cost revision and reuse behavior.
    if (!partCostRules.isEmpty()) append(canonical, "productPartCostRules", partCostRules);
    String shapeRevision=materialShapes==null ? null : materialShapes.revision(item,pricingMonth);
    if(shapeRevision!=null) append(canonical,"quotationMaterialShapes",shapeRevision);
    // A saved branch switch must invalidate same-day prepared prices as well as costs.
    // Automatic standard defaults do not change existing unaffected product revisions.
    var alternatives = jdbcTemplate.queryForList(ALTERNATIVE_SELECTION_SQL,
        item.getBusinessUnitType(), form.getOaNo(), item.getId(), pricingMonth);
    if (!alternatives.isEmpty()) append(canonical, "quotationBomAlternatives", alternatives);
    var monthly = monthlyInputs.read(form, item, pricingMonth);
    append(canonical, "monthlyPrices", monthly.evidence());
    append(canonical, "materialPrices", materialPriceRevision(item, pricingMonth, monthly));
    append(canonical, "pricePriorityPolicy", "MONTH_ORG_V1");
    append(canonical, "pricePriority", priorityRevision(item, pricingMonth, monthly));
    append(canonical, "householdScope", householdRevision(item.getBusinessUnitType(), monthly.householdObservers()));
    if (technical != null) {
      if (!direct && !packageRowsMatch(technical, item.getId(), pricingMonth, prepareNo)) {
        // 预检可以先看裸品树，但不能复用漏行的旧成功，也不能据这批价格生成正式成本。
        if (prepareNo != null) return null;
        append(canonical, "incompleteTechnicalPackaging", true);
      }
      var acceptedPackaging = packageRevision(form, item, productCode, technical);
      if (!acceptedPackaging.isEmpty()) append(canonical, "acceptedBarePackaging", acceptedPackaging);
    }
    append(canonical, "effectiveTechnicalData", EffectiveTechnicalDataQueryService.nonPriceFingerprint(technical));
    // 下游退回要求真正生成新成本；只纳入本报价、本月的退回记录，不改旧成功版本。
    Long returned =
        jdbcTemplate.queryForObject(
            "SELECT MAX(id) FROM lp_quote_final_submission WHERE oa_form_id=? AND"
                + " accounting_month=? AND returned_at IS NOT NULL",
            Long.class,
            form.getId(),
            pricingMonth);
    append(canonical, "returnedQuotationSubmission", returned);
    appendForm(canonical, form);
    appendItem(canonical, item);
    return sha256(canonical.toString());
  }

  // 与核算一致，先裸品、后成品，只有两个料号都缺行时才读取同型号记录。
  static final String PROPERTY_FALLBACK_SQL = """
      WITH by_code AS (
        SELECT 0 AS priority, business_division, product_name, product_model, product_code, product_attr
          FROM lp_product_property WHERE business_unit_type=? AND property_year=? AND product_code=?
        UNION ALL
        SELECT 1, business_division, product_name, product_model, product_code, product_attr
          FROM lp_product_property WHERE business_unit_type=? AND property_year=? AND product_code=?
      )
      SELECT * FROM by_code WHERE priority=(SELECT MIN(priority) FROM by_code)
      UNION ALL
      SELECT 2, business_division, product_name, product_model, product_code, product_attr FROM lp_product_property
        WHERE business_unit_type=? AND property_year=? AND product_model=? AND NOT EXISTS (SELECT 1 FROM by_code)
      """;

  private void appendManufactureModel(StringBuilder canonical, String code, String model, String org, String division) {
    if (code != null && !propertyMaterials.selectByLatestBatchAndCodes(List.of(code), null, org).isEmpty()) return;
    var query = ManufactureRateProduct.query(code, model, org, division, null);
    var product = ManufactureRateProduct.resolve(code, null, division, query,
        key -> ManufactureRateProduct.read(List.of(key), propertyMaterials).getFirst());
    if (product.byModel()) {
      var row = product.master();
      append(canonical, "manufactureModel", java.util.Arrays.asList(org, product.code(), row.getMaterialModel(),
          row.getProductionDivision(), row.getMaterialName(), row.getProductionCategory()));
    }
  }

  private void appendProductRevisions(StringBuilder canonical, OaForm form, OaFormItem item, boolean oem) {
    // 仅已选 OEM 的行切换核算规则，下一次核算不复用按旧分类保存的成本。
    if (oem) {
      append(canonical, "oemPropertyPolicy", "ALWAYS_STANDARD_ONE_V2");
      return;
    }
    String model = StringUtils.hasText(item.getSunlModel()) ? item.getSunlModel().trim() : null;
    boolean modelOnly = !com.sanhua.marketingcost.util.QuoteProductIdentityUtils.hasFormalMaterialNo(item) && model != null;
    if (modelOnly) append(canonical, "productPropertyModelPolicy", "ANNUAL_MODEL_COEFFICIENT_V1");
    String product = !modelOnly && StringUtils.hasText(item.getMaterialNo()) ? item.getMaterialNo().trim() : null;
    String unit = StringUtils.hasText(item.getBusinessUnitType()) ? item.getBusinessUnitType() : form.getBusinessUnitType();
    String org;
    try {
      org = MaterialOrganization.quoteDataForQuoteProduct(form.getProcessCode(), form.getOaNo(),
          item.getBusinessUnitType(), item.getProductName(), model, product).materialOrganizationCode();
    } catch (IllegalArgumentException missingOrganization) {
      // 缺失组织时交由核算入口校验。
      return;
    }
    if (propertyMaterials != null && StringUtils.hasText(form.getSourceBusinessDivision())) {
      appendManufactureModel(canonical, product, model, org, form.getSourceBusinessDivision());
    }
    boolean plate = ProductPropertyCoefficients.isPlateOrganization(org);
    if (!plate && propertyMaterials != null && StringUtils.hasText(unit) && (product != null || model != null)) {
      if (!plate && product != null && !StringUtils.hasText(item.getProductName())) {
        var names = propertyMaterials.selectActiveNamesForQuoteOrganization(product).stream()
            .filter(StringUtils::hasText).map(String::trim).distinct().toList();
        plate = names.size() == 1 && MaterialOrganization.isPlateProduct(names.getFirst(), model, product);
        if (plate) org = MaterialOrganization.PLATE.getCode();
      }
      if (plate) {
        append(canonical, "plateProductPropertyPolicy", "PLATE_STANDARD_ONE_V2");
        return;
      }
      String first = product == null ? null : ProductPropertyCoefficients.lookupCodes(
          product, propertyMaterials.selectActiveBareCode(product, org)).getFirst();
      int year = java.time.Year.now(CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
      var matches = jdbcTemplate.queryForList(PROPERTY_FALLBACK_SQL, unit, year, first, unit, year, product, unit, year, model);
      if (product != null && !matches.isEmpty() && ((Number) valueIgnoreCase(matches.getFirst(), "priority")).intValue() > 0) {
        append(canonical, "productPropertyFallback", List.of("BARE_FINISHED_MODEL_V1", year, first));
      }
      plate = !matches.isEmpty() && matches.stream().allMatch(row -> ProductPropertyCoefficients.isPlate(
          (String) valueIgnoreCase(row, "business_division"), (String) valueIgnoreCase(row, "product_name"),
          (String) valueIgnoreCase(row, "product_model"), (String) valueIgnoreCase(row, "product_code")));
      if (!plate) {
        var scope = new CostRunFeeQuery.PropertyContext(item.getId(), unit, model);
        var rows = propertyLookup == null ? List.<CostRunFeeQuery.PropertyFacts>of()
            : propertyLookup.readPropertyFacts(List.of(scope));
        var facts = rows.isEmpty() ? null : rows.getFirst();
        if (facts != null && facts.specialAttribute() != null) {
          append(canonical, "specialModelProperty", List.of(year, facts.specialId(), facts.specialAttribute()));
          return;
        }
        var query = new CostRunFeeQuery.U9PropertyModel(model, org);
        String attr = product == null ? null : propertyMaterials.selectActiveProductAttr(product, org);
        var current = ProductPropertyCoefficients.matchU9(attr, model,
            () -> propertyMaterials.selectModelAttributes(List.of(query)));
        if (current.attribute() != null || current.conflicting()) {
          append(canonical, "currentU9Property", List.of(year, org, current.byModel(),
              current.conflicting() ? "CONFLICT" : current.rawValue()));
        } else if (matches.isEmpty()) {
          append(canonical, "missingProductProperty", "CHECK_SUPPLEMENT_V1");
        }
        if (facts != null && facts.annualVolume() != null && !"标准品".equals(current.attribute())) {
          append(canonical, "quotePropertyUsage", List.of(year, facts.annualVolume(),
              java.util.Objects.toString(facts.annualUnit(), "")));
        }
      }
    }
    if (plate) append(canonical, "plateProductPropertyPolicy", "PLATE_STANDARD_ONE_V2");
  }

  private void appendBomNetLossRevision(StringBuilder canonical, OaForm form, OaFormItem item, String month) {
    if (netLossRates == null || !StringUtils.hasText(month)
        || (!StringUtils.hasText(item.getMaterialNo()) && !StringUtils.hasText(item.getSunlModel()))) return;
    String unit = StringUtils.hasText(item.getBusinessUnitType()) ? item.getBusinessUnitType() : form.getBusinessUnitType();
    if (!StringUtils.hasText(unit)) return;
    String organization;
    try {
      organization = MaterialOrganization.quoteDataForQuoteProduct(form.getProcessCode(), form.getOaNo(),
          item.getBusinessUnitType(), item.getProductName(), item.getSunlModel(), item.getMaterialNo()).materialOrganizationCode();
    } catch (IllegalArgumentException missingOrganization) {
      // The costing entry point owns the quote organization validation.
      return;
    }
    var source = netLossRates.lookup(item.getMaterialNo(), item.getSunlModel(), organization, YearMonth.parse(month.trim()).getYear(), unit);
    if (NetLossRateQuery.MODEL_SOURCE_AVAILABLE.equals(source.reasonCode())) {
      append(canonical, "netLossModel", List.of(source.model(), source.configurationId(), source.rate()));
    } else if (NetLossRateQuery.BOM_SOURCE_AVAILABLE.equals(source.reasonCode())) {
      append(canonical, "netLossBomBare", List.of(source.bareMaterialNo(), source.configurationId(), source.rate()));
    }
  }

  private String priorityRevision(OaFormItem item, String month, QuotationMonthlyPriceInputs.Scope monthly) {
    if (monthly.preparationKnown() && monthly.unadoptedMaterials().isEmpty()) return "ADOPTED";
    var scopes = jdbcTemplate.queryForList(PRIORITY_SCOPES_SQL, item.getId(), month, item.getId(), month);
    if (monthly.preparationKnown()) scopes = scopes.stream().filter(scope ->
        monthly.unadoptedMaterials().contains(String.valueOf(valueIgnoreCase(scope, "material_code")))).toList();
    String sql = "SELECT price_org_code,material_code,price_type,manual_priority,priority_updated_by,"
        + "priority_updated_at FROM lp_material_price_type WHERE business_unit_type=? AND period=?"
        + " AND priority_updated_at IS NOT NULL";
    var parameters = new ArrayList<Object>();
    parameters.add(item.getBusinessUnitType());
    parameters.add(month);
    if (monthly.preparationKnown()) {
      var materials = new TreeSet<>(monthly.unadoptedMaterials());
      sql += " AND material_code IN (" + String.join(",", Collections.nCopies(materials.size(), "?")) + ")";
      parameters.addAll(materials);
    }
    if (!scopes.isEmpty()) {
      sql += " AND (" + String.join(" OR ", Collections.nCopies(scopes.size(), "(material_code=? AND price_org_code=?)")) + ")";
      for (var scope : scopes) {
        parameters.add(valueIgnoreCase(scope, "material_code"));
        parameters.add(valueIgnoreCase(scope, "price_org_code"));
      }
    }
    sql += " ORDER BY price_org_code,material_code,price_type";
    StringBuilder canonical = new StringBuilder();
    append(canonical, "selectionPolicy", "CURRENT_PERIOD_FIRST_LATEST_FALLBACK_V2");
    for (var row : jdbcTemplate.queryForList(sql, parameters.toArray())) {
      for (String column : new TreeSet<>(row.keySet())) appendPriceValue(canonical, column, row.get(column));
    }
    return sha256(canonical.toString());
  }

  private String materialPriceRevision(OaFormItem item, String pricingMonth, QuotationMonthlyPriceInputs.Scope monthly) {
    if (monthly.preparationKnown() && monthly.unadoptedMaterials().isEmpty()) return "ADOPTED";
    List<String> materials = monthly.preparationKnown() ? new ArrayList<>(monthly.unadoptedMaterials()) :
        jdbcTemplate.queryForList(
            MATERIAL_CODES_SQL,
            String.class,
            item.getId(),
            pricingMonth,
            item.getId(),
            pricingMonth);
    if (materials.isEmpty()) {
      // 尚未建立本产品价格准备时无法确定涉及的料号，保守地检查整张价格表。
      StringBuilder global = new StringBuilder();
      for (String table : MATERIAL_PRICE_TABLES) {
        List<Map<String, Object>> rows =
            jdbcTemplate.queryForList("CHECKSUM TABLE `" + table + "`");
        append(global, table, rows.isEmpty() ? null : valueIgnoreCase(rows.get(0), "Checksum"));
      }
      append(
          global,
          "financeFactors",
          financePublicationRevision(item.getBusinessUnitType(), pricingMonth, null));
      append(global, "settlementPrices", settlementRevision(item.getBusinessUnitType(), pricingMonth, List.of()));
      append(global, "unadoptedSources", additionalPriceRevision(item.getBusinessUnitType(), List.of()));
      append(global, "unadoptedDependencies", unadoptedDependencies(item.getBusinessUnitType(), pricingMonth, List.of()));
      return sha256(global.toString());
    }

    StringBuilder canonical = new StringBuilder();
    List<String> distinctMaterials = new ArrayList<>(new TreeSet<>(materials));
    append(canonical, "settlementPrices", settlementRevision(item.getBusinessUnitType(), pricingMonth, distinctMaterials));
    java.util.Set<String> originalOrganizations = new TreeSet<>();
    distinctMaterials.forEach(material -> append(canonical, "material", material));
    append(canonical, "unadoptedSources", additionalPriceRevision(item.getBusinessUnitType(), distinctMaterials));
    append(canonical, "unadoptedDependencies", unadoptedDependencies(item.getBusinessUnitType(), pricingMonth, distinctMaterials));
    String placeholders = String.join(",", Collections.nCopies(distinctMaterials.size(), "?"));
    for (String table : MATERIAL_PRICE_TABLES) {
      append(canonical, "table", table);
      List<Map<String, Object>> rows =
          jdbcTemplate.queryForList(
              "SELECT * FROM `"
                  + table
                  + "` WHERE material_code IN ("
                  + placeholders
                  + ") ORDER BY id",
              distinctMaterials.toArray());
      for (int rowIndex = 0; rowIndex < rows.size(); rowIndex++) {
        Map<String, Object> row = rows.get(rowIndex);
        if ((("lp_price_linked_item".equals(table)
                    && "ORIGINAL_V1".equals(valueIgnoreCase(row, "expression_version")))
                || ("lp_price_range_factor_rule".equals(table)
                    && valueIgnoreCase(row, "source_upload_batch_id") != null))
            && "PUBLISHED".equals(valueIgnoreCase(row, "rule_status"))
            && pricingMonth != null
            && valueIgnoreCase(row, "pricing_month") != null
            && valueIgnoreCase(row, "pricing_month").toString().compareTo(pricingMonth) <= 0
            && java.util.Objects.equals(
                item.getBusinessUnitType(), valueIgnoreCase(row, "business_unit_type"))) {
          Object org = valueIgnoreCase(row, "org_code");
          if (org != null) originalOrganizations.add(org.toString());
        }
        for (String column : new TreeSet<>(row.keySet())) {
          appendPriceValue(canonical, column, row.get(column));
        }
        append(canonical, "rowEnd", rowIndex);
      }
    }
    if (!originalOrganizations.isEmpty()) {
      append(
          canonical,
          "originalMonths",
          originalMonthRevision(item.getBusinessUnitType(), pricingMonth, originalOrganizations));
      append(
          canonical,
          "financeFactors",
          financePublicationRevision(
              item.getBusinessUnitType(), pricingMonth, originalOrganizations));
    }
    return sha256(canonical.toString());
  }

  /** These mutable sources matter only until a material's applicable monthly fact has been adopted. */
  private String unadoptedDependencies(String unit, String month, List<String> materials) {
    var inputs = new UnadoptedPriceSourceRevision(jdbcTemplate);
    var canonical = new StringBuilder();
    append(canonical,"odsSources",inputs.ods(unit,materials));
    append(canonical,"invoiceSources",inputs.invoices(unit,materials));
    var technical = new TreeSet<String>();
    var legacyRuleIds = new TreeSet<Long>();
    var financialOrganizations = new TreeSet<String>();
    boolean legacyRange = false;
    for (String table : List.of("lp_price_fixed_item", "lp_price_linked_item", "lp_price_range_factor_rule")) {
      var parameters = new ArrayList<Object>(); parameters.add(unit);
      String columns = switch (table) {
        case "lp_price_fixed_item" -> "id,material_code,pricing_month,source_kind";
        case "lp_price_linked_item" -> "id,material_code,pricing_month,org_code,expression_version";
        default -> "id,material_code,pricing_month,org_code,source_upload_batch_id";
      };
      // Only dependency identities are needed here; sorting full source JSON can exhaust MySQL's sort buffer.
      String sql = "SELECT " + columns + " FROM " + table + " WHERE business_unit_type=?";
      if (!materials.isEmpty()) {
        sql += " AND material_code IN (" + String.join(",", Collections.nCopies(materials.size(), "?")) + ")";
        parameters.addAll(materials);
      }
      for (var row : jdbcTemplate.queryForList(sql, parameters.toArray())) {
        var sourceMonth = valueIgnoreCase(row, "pricing_month");
        if (sourceMonth != null && month != null && sourceMonth.toString().compareTo(month) > 0) continue;
        var code = valueIgnoreCase(row, "material_code");
        if (table.equals("lp_price_fixed_item")) {
          if (code != null && "TECH_SUPPLEMENTAL".equals(valueIgnoreCase(row, "source_kind"))) technical.add(code.toString());
          continue;
        }
        var organization = valueIgnoreCase(row, "org_code");
        // Undated legacy range rules are legitimately shared across the existing two price organizations.
        if (organization == null) financialOrganizations.addAll(List.of("210", "220"));
        else financialOrganizations.add(organization.toString());
        if (table.equals("lp_price_linked_item") && !"ORIGINAL_V1".equals(valueIgnoreCase(row, "expression_version"))) {
          var id = valueIgnoreCase(row, "id"); if (id != null) legacyRuleIds.add(Long.valueOf(id.toString()));
        }
        if (table.equals("lp_price_range_factor_rule") && valueIgnoreCase(row, "source_upload_batch_id") == null) legacyRange = true;
      }
    }
    if (!technical.isEmpty()) append(canonical, "technicalApprovals", inputs.technical(unit, technical));
    if (!legacyRuleIds.isEmpty() || legacyRange) append(canonical, "legacyInputs", inputs.legacyFormula(unit, month, legacyRuleIds));
    var scrapCodes = new TreeSet<String>(materials);
    // Both ordinary legacy formulas and MAKE use these material-to-scrap dependencies.
    var dependencies = inputs.scrapDependencies(unit, month, materials);
    append(canonical, "scrapMappings", dependencies.revision());
    scrapCodes.addAll(dependencies.materialCodes());
    // No BOM/preparation scope means all inquiry sources must remain observable;
    // unrelated scrap mappings must not accidentally narrow this initial discovery.
    append(canonical,"inquirySources",inputs.inquiries(unit,month,materials.isEmpty()?List.of():scrapCodes));
    if (!dependencies.materialCodes().isEmpty()) append(canonical, "scrapSources", additionalPriceRevision(unit, new ArrayList<>(dependencies.materialCodes())));
    var parameters = new ArrayList<Object>(); parameters.add(unit);
    String sql = "SELECT id FROM lp_scrap_price WHERE business_unit_type=? AND price_type='LINKED' AND voided=0";
    if (!scrapCodes.isEmpty()) {
      sql += " AND material_code IN (" + String.join(",", Collections.nCopies(scrapCodes.size(), "?")) + ")";
      parameters.addAll(scrapCodes);
    }
    if (!jdbcTemplate.queryForList(sql + " LIMIT 1", parameters.toArray()).isEmpty()) financialOrganizations.add("210");
    if (!financialOrganizations.isEmpty()) append(canonical, "financialInputs", financePublicationRevision(unit, month, financialOrganizations));
    return sha256(canonical.toString());
  }

  private String additionalPriceRevision(String businessUnit, List<String> materials) {
    StringBuilder canonical = new StringBuilder();
    for (String table : List.of("lp_supplier_supply_ratio", "lp_scrap_price", "lp_finance_effective_price")) {
      String sql = "SELECT * FROM `" + table + "` WHERE business_unit_type=?";
      boolean scrap = "lp_scrap_price".equals(table);
      if (scrap) sql += " AND voided=0";
      var parameters = new ArrayList<Object>();
      parameters.add(businessUnit);
      if (!materials.isEmpty()) {
        sql += " AND material_code IN (" + String.join(",", Collections.nCopies(materials.size(), "?")) + ")";
        parameters.addAll(materials);
      }
      sql += " ORDER BY id";
      append(canonical, "table", table);
      for (var row : jdbcTemplate.queryForList(sql, parameters.toArray())) {
        for (String column : new TreeSet<>(row.keySet())) {
          if (scrap && "voided".equalsIgnoreCase(column)) continue;
          appendPriceValue(canonical, column, row.get(column));
        }
      }
    }
    append(canonical, "household", householdRevision(businessUnit, new TreeSet<>(materials), materials.isEmpty()));
    return sha256(canonical.toString());
  }

  private String householdRevision(String businessUnit, java.util.Set<String> materials) {
    return householdRevision(businessUnit, materials, false);
  }

  private String householdRevision(String businessUnit, java.util.Set<String> materials, boolean all) {
    if (materials.isEmpty() && !all) return "NO_UNPRICED_STRUCTURE";
    String sql = "SELECT id,material_code,revision_no,pricing_fingerprint,record_fingerprint FROM lp_household_inquiry_price"
        + " WHERE business_unit_type=? AND current_flag=1 AND row_voided=0 AND EXISTS "
        + "(SELECT 1 FROM lp_household_inquiry_import_batch b WHERE b.id=lp_household_inquiry_price.import_batch_id AND b.status='PUBLISHED')";
    var parameters = new ArrayList<Object>();
    parameters.add(businessUnit);
    if (!all) {
      sql += " AND material_code IN (" + String.join(",", Collections.nCopies(materials.size(), "?")) + ")";
      parameters.addAll(new TreeSet<>(materials));
    }
    sql += " ORDER BY material_code,id";
    StringBuilder canonical = new StringBuilder();
    for (var row : jdbcTemplate.queryForList(sql, parameters.toArray())) {
      for (String column : new TreeSet<>(row.keySet())) appendPriceValue(canonical, column, row.get(column));
    }
    return sha256(canonical.toString());
  }

  /** 与结算选月规则一致：只跟踪该业务单元、核算月可用的最新原稿及实际需要的成组基价。 */
  private String settlementRevision(String businessUnit, String month, List<String> materials) {
    if (month == null || month.isBlank()) return "NO_PRICING_MONTH";
    var parameters = new ArrayList<Object>(java.util.Arrays.asList(businessUnit, month));
    String filter = "business_unit_type=? AND price_month<=? AND active=1";
    if (!materials.isEmpty()) {
      filter += " AND material_code IN (" + String.join(",", Collections.nCopies(materials.size(), "?")) + ")";
      parameters.addAll(materials);
    }
    var rows = jdbcTemplate.queryForList(
        "SELECT ranked.* FROM (SELECT p.*,ROW_NUMBER() OVER (PARTITION BY material_code,price_type "
            + "ORDER BY price_month DESC,revision_no DESC) AS ranking FROM lp_settlement_price p WHERE "
            + filter + ") ranked WHERE ranking=1 AND voided_at IS NULL ORDER BY material_code,price_type", parameters.toArray());
    StringBuilder canonical = new StringBuilder();
    boolean requiresBase = false;
    for (var row : rows) {
      for (String column : new TreeSet<>(row.keySet())) {
        if (Set.of("import_batch_token", "voided_by", "voided_at").contains(column.toLowerCase(java.util.Locale.ROOT))) continue;
        appendPriceValue(canonical, column, row.get(column));
      }
      Object confirmed = valueIgnoreCase(row, "weights_confirmed");
      requiresBase |= "SETTLE_LINKED".equals(valueIgnoreCase(row, "price_type"))
          && (Boolean.TRUE.equals(confirmed) || "1".equals(String.valueOf(confirmed)))
          && valueIgnoreCase(row, "copper_weight_g") != null
          && valueIgnoreCase(row, "zinc_weight_g") != null;
    }
    if (requiresBase) {
      append(canonical, "settlementCommercialFinance", financePublicationRevision(businessUnit, month, java.util.Set.of("210")));
    }
    return sha256(canonical.toString());
  }

  /** 新月只导入其他料号，也会改变本料号的选月边界，必须使旧成功失效。 */
  private String originalMonthRevision(
      String businessUnit, String month, java.util.Set<String> organizations) {
    StringBuilder canonical = new StringBuilder();
    for (String org : new TreeSet<>(organizations)) {
      String selected =
          jdbcTemplate.queryForObject(
              """
SELECT MAX(pricing_month) FROM (
  SELECT pricing_month FROM lp_price_linked_item FORCE INDEX (idx_linked_scope_month)
  WHERE business_unit_type=? AND COALESCE(org_code,'')=? AND pricing_month<=?
    AND source_kind='PUBLIC' AND deleted=0 AND rule_status IN ('LEGACY','PUBLISHED')
  UNION ALL
  SELECT pricing_month FROM lp_price_range_factor_rule FORCE INDEX (idx_range_scope_month)
  WHERE business_unit_type=? AND COALESCE(org_code,'')=? AND pricing_month<=?
    AND rule_status IN ('LEGACY','PUBLISHED')
) available_months
""",
              String.class,
              businessUnit,
              org,
              month,
              businessUnit,
              org,
              month);
      append(canonical, org, selected);
    }
    return sha256(canonical.toString());
  }

  /** 原稿依赖不可变财务发布；发布新基价后，正常入口不能复用旧财务输入的成功成本。 */
  String financePublicationRevision(
      String businessUnit, String month, java.util.Set<String> organizations) {
    if (month == null || month.isBlank()) return "NO_PRICING_MONTH";
    String sql =
        "SELECT"
            + " b.id,b.price_org_code,b.price_month,b.publication_revision,b.default_scheme_code,b.content_hash"
            + " FROM lp_factor_upload_batch b WHERE b.business_unit_type=? AND b.price_month<=? AND"
            + " b.import_type='FINANCE_BASE' AND b.status='PUBLISHED' AND b.publication_revision IS"
            + " NOT NULL AND b.published_at IS NOT NULL AND NOT EXISTS (SELECT 1 FROM"
            + " lp_factor_upload_batch n WHERE n.business_unit_type=b.business_unit_type AND"
            + " n.price_org_code=b.price_org_code AND n.price_month<=? AND"
            + " n.import_type='FINANCE_BASE' AND n.status='PUBLISHED' AND n.publication_revision IS"
            + " NOT NULL AND n.published_at IS NOT NULL AND (n.price_month>b.price_month OR"
            + " (n.price_month=b.price_month AND n.publication_revision>b.publication_revision)))";
    List<Object> parameters = new ArrayList<>(java.util.Arrays.asList(businessUnit, month, month));
    if (organizations != null && !organizations.isEmpty()) {
      var ordered = new TreeSet<>(organizations);
      sql +=
          " AND b.price_org_code IN ("
              + String.join(",", Collections.nCopies(ordered.size(), "?"))
              + ")";
      parameters.addAll(ordered);
    }
    sql += " ORDER BY b.price_org_code,b.id";
    StringBuilder canonical = new StringBuilder();
    for (var row : jdbcTemplate.queryForList(sql, parameters.toArray())) {
      for (String column : new TreeSet<>(row.keySet()))
        appendPriceValue(canonical, column, row.get(column));
      // 不能只信发布行ID/摘要：同一因素行的更正、税价单位或身份变更都影响实际计算。
      var factorRows =
          jdbcTemplate.queryForList(
              """
              SELECT p.*, f.canonical_factor_key FROM lp_factor_monthly_price p
              JOIN lp_factor_identity f ON f.id=p.factor_identity_id
              WHERE p.source_upload_batch_id=? AND p.status='PUBLISHED'
                AND p.published_at IS NOT NULL ORDER BY p.id
              """,
              valueIgnoreCase(row, "id"));
      for (var factor : factorRows) {
        for (String column : new TreeSet<>(factor.keySet()))
          appendPriceValue(canonical, column, factor.get(column));
        append(canonical, "factorEnd", valueIgnoreCase(factor, "id"));
      }
    }
    return sha256(canonical.toString());
  }

  private void appendPriceValue(StringBuilder target, String column, Object value) {
    String text = value == null ? "" : value.toString();
    target
        .append(column)
        .append('=')
        .append(value == null ? 'N' : 'V')
        .append(text.length())
        .append(':')
        .append(text)
        .append('\u001f');
  }

  private EffectiveTechnicalDataInput effectiveTechnicalData(OaFormItem item, String pricingMonth) {
    if (effectiveTechnicalDataQueryService == null
        || item == null
        || item.getId() == null
        || pricingMonth == null
        || pricingMonth.isBlank()) {
      return null;
    }
    return effectiveTechnicalDataQueryService.resolve(
        item.getId(), pricingMonth.trim());
  }

  private Object valueIgnoreCase(Map<String, Object> row, String key) {
    for (Map.Entry<String, Object> entry : row.entrySet()) {
      if (key.equalsIgnoreCase(entry.getKey())) {
        return entry.getValue();
      }
    }
    return null;
  }

  private void appendForm(StringBuilder value, OaForm form) {
    append(value, "form.id", form.getId());
    append(value, "form.oaNo", form.getOaNo());
    append(value, "form.applyDate", form.getApplyDate());
    append(value, "form.customer", form.getCustomer());
    append(value, "form.quoteScenario", form.getQuoteScenario());
    append(value, "form.expenseProductCategory", form.getExpenseProductCategory());
    append(value, "form.sourceCompany", form.getSourceCompany());
    append(value, "form.sourceBusinessDivision", form.getSourceBusinessDivision());
    append(value, "form.applicantDept", form.getApplicantDept());
    append(value, "form.applicantOffice", form.getApplicantOffice());
    append(value, "form.applicantUnit", form.getApplicantUnit());
    append(value, "form.productAttr", form.getProductAttr());
    append(value, "form.priceLinkMode", form.getPriceLinkMode());
    append(value, "form.overseasSalesMode", form.getOverseasSalesMode());
    append(value, "form.tradeTerms", form.getTradeTerms());
    append(value, "form.exchangeRate", form.getExchangeRate());
    append(value, "form.copperPrice", form.getCopperPrice());
    append(value, "form.zincPrice", form.getZincPrice());
    append(value, "form.aluminumPrice", form.getAluminumPrice());
    append(value, "form.steelPrice", form.getSteelPrice());
    append(value, "form.silverPrice", form.getSilverPrice());
    append(value, "form.goldPrice", form.getGoldPrice());
    append(value, "form.sus304Price", form.getSus304Price());
    append(value, "form.sus316lPrice", form.getSus316lPrice());
    append(value, "form.boardTender", Boolean.TRUE.equals(form.getBoardTender()));
    append(value, "form.otherMaterial", form.getOtherMaterial());
    append(value, "form.baseShipping", form.getBaseShipping());
    append(value, "form.businessUnitType", form.getBusinessUnitType());
    append(value, "form.accountingPeriodMonth", form.getAccountingPeriodMonth());
  }

  private void appendItem(StringBuilder value, OaFormItem item) {
    append(value, "item.id", item.getId());
    append(value, "item.externalLineId", item.getExternalLineId());
    append(value, "item.productName", item.getProductName());
    append(value, "item.customerDrawing", item.getCustomerDrawing());
    append(value, "item.customerCode", item.getCustomerCode());
    append(value, "item.materialNo", item.getMaterialNo());
    append(value, "item.sunlModel", item.getSunlModel());
    append(value, "item.spec", item.getSpec());
    append(value, "item.productAttr", item.getProductAttr());
    append(value, "item.businessType", item.getBusinessType());
    append(value, "item.firstQuoteFlag", item.getFirstQuoteFlag());
    append(value, "item.certificationRequired", item.getCertificationRequired());
    append(value, "item.originCountry", item.getOriginCountry());
    append(value, "item.packageType", item.getPackageType());
    append(value, "item.packageMethod", item.getPackageMethod());
    append(value, "item.packageComponentCode", item.getPackageComponentCode());
    append(value, "item.packageQty", item.getPackageQty());
    append(value, "item.shippingFee", item.getShippingFee());
    append(value, "item.supportQty", item.getSupportQty());
    append(value, "item.annualVolume", item.getAnnualVolume());
    append(value, "item.projectNo", item.getProjectNo());
    append(value, "item.productStatus", item.getProductStatus());
    append(value, "item.scrapRate", item.getScrapRate());
    append(value, "item.unitLaborCost", item.getUnitLaborCost());
    append(value, "item.validMonth", item.getValidMonth());
    append(value, "item.sus304WeightG", item.getSus304WeightG());
    append(value, "item.sus316WeightG", item.getSus316WeightG());
    append(value, "item.copperWeightG", item.getCopperWeightG());
    append(value, "item.validDate", item.getValidDate());
    append(value, "item.businessUnitType", item.getBusinessUnitType());
  }

  private void append(StringBuilder target, String name, Object value) {
    target.append(name).append('=').append(value == null ? "" : value).append('\u001f');
  }

  private String sha256(String value) {
    try {
      return java.util.HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("当前 JDK 不支持 SHA-256", exception);
    }
  }
}
