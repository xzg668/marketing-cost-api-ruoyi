package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCharge;
import com.sanhua.marketingcost.service.costing.CostRunManufacturingSources;
import com.sanhua.marketingcost.service.costing.SinteredBaseSurfaceCosts;
import com.sanhua.marketingcost.service.costing.OaCostingDivision;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.dto.CostRunCostItemDto;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.CostRunFeeQuery;
import com.sanhua.marketingcost.service.costing.CostRunPreparedInputs;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.service.costing.ProductPropertyResolver;
import com.sanhua.marketingcost.service.costing.OemCompressorRates;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import com.sanhua.marketingcost.service.costing.ResolvedOrdinaryCost;
import com.sanhua.marketingcost.service.costing.CmsCostCompositions;
import com.sanhua.marketingcost.service.costing.CmsCompositionReader;
import com.sanhua.marketingcost.dto.CostAmountComposition;
import com.sanhua.marketingcost.dto.CostRunPartItemDto;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.CostRunCostItem;
import com.sanhua.marketingcost.entity.CostRunPartItem;
import com.sanhua.marketingcost.entity.DepartmentFundRate;
import com.sanhua.marketingcost.entity.ManufactureRate;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.MaterialMaster;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.OtherExpenseRate;
import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.entity.ThreeExpenseDimensionMapping;
import com.sanhua.marketingcost.entity.ThreeExpenseRate;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.CostRunCostItemMapper;
import com.sanhua.marketingcost.mapper.CostRunPartItemMapper;
import com.sanhua.marketingcost.mapper.DepartmentFundRateMapper;
import com.sanhua.marketingcost.mapper.ManufactureRateMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.OtherExpenseRateMapper;
import com.sanhua.marketingcost.mapper.QualityLossRateMapper;
import com.sanhua.marketingcost.mapper.ThreeExpenseRateMapper;
import com.sanhua.marketingcost.enums.CostItemCategory;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.CostRunCostItemService;
import com.sanhua.marketingcost.service.CostBusinessRuleProvider;
import com.sanhua.marketingcost.support.ManufactureRateMatchSupport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.format.DateTimeFormatter;
import java.time.Year;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.util.StringUtils;

@Service
public class CostRunCostItemServiceImpl implements CostRunCostItemService {
  private static final Logger log = LoggerFactory.getLogger(CostRunCostItemServiceImpl.class);
  private static final int AMOUNT_SCALE = 6;

  private static final String COMPRESSOR_EXEMPT = "OEM 压缩机按整机取价，本项不计";
  private static final String DIRECT_LABOR = "DIRECT_LABOR";
  private static final String INDIRECT_LABOR = "INDIRECT_LABOR";
  private static final String CMS_SOURCE_EFFECTIVE = "CMS_EFFECTIVE";
  private static final String CMS_SOURCE_TYPE_SALARY_DIRECT = "SALARY_DIRECT";
  private static final String CMS_SOURCE_TYPE_SALARY_INDIRECT = "SALARY_INDIRECT";
  private static final String MATERIAL = "MATERIAL";
  private static final String LOSS = "LOSS";
  private static final String MANUFACTURE = "MANUFACTURE";
  private static final String MANUFACTURE_COST = "MANUFACTURE_COST";
  /** Task #9：调整后制造成本 = 制造成本 × 产品属性系数；作为三项费用计提基数 */
  private static final String ADJUSTED_MANUFACTURE_COST = "ADJUSTED_MANUFACTURE_COST";
  private static final String MGMT_EXP = "MGMT_EXP";
  private static final String SALES_EXP = "SALES_EXP";
  private static final String FIN_EXP = "FIN_EXP";
  private static final String TOTAL = "TOTAL";
  private static final String OVERHAUL = "OVERHAUL";
  private static final String TOOLING_REPAIR = "TOOLING_REPAIR";
  private static final String WATER_POWER = "WATER_POWER";
  private static final String DEPT_OTHER = "DEPT_OTHER";
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.costing.CmsProductLookup cmsProducts;
  private static final String AUX_PREFIX = "AUX_";
  private static final String AUX_AMOUNT_MODE_DIRECT = "DIRECT";
  private static final BigDecimal DEFAULT_CMS_AUX_UPLIFT_RATE = new BigDecimal("1.05");
  private static final String EXCLUDED_AUX_SUBJECT_PACKAGING = "包装辅料";
  private static final String OTHER_EXP_PREFIX = "OTHER_EXP_";
  /** T11：包装费固定 cost_code，区别于 lp_other_expense_rate 的 OTHER_EXP_<id> 系列 */
  private static final String OTHER_EXP_PACKAGE = "OTHER_EXP_PACKAGE";
  /** T11：lp_material_master.cost_element 表示包装材料的固定文本（U9 同步上来的中文枚举值） */
  private static final String COST_ELEMENT_PACKAGE = "主要材料-包装材料";
  /** 制造费用率匹配层级：料号。 */
  private static final String MANUFACTURE_MATCH_LEVEL_MATERIAL_CODE = "MATERIAL_CODE";
  /** 制造费用率匹配层级：产品型号。 */
  private static final String MANUFACTURE_MATCH_LEVEL_MATERIAL_MODEL = "MATERIAL_MODEL";
  /** 制造费用率匹配层级：事业部 + 产品名称。 */
  private static final String MANUFACTURE_MATCH_LEVEL_DIVISION_PRODUCT_NAME = "DIVISION_PRODUCT_NAME";
  /** 制造费用率匹配层级：事业部。 */
  private static final String MANUFACTURE_MATCH_LEVEL_DIVISION = "DIVISION";
  private static final String MANUFACTURE_MATCH_LEVEL_DIVISION_CATEGORY_PREFIX =
      ManufactureRateMatchSupport.MATCH_LEVEL_DIVISION_CATEGORY_PREFIX;
  private static final String MANUFACTURE_MATCH_KEY_SEPARATOR = "::";
  private static final List<String> DEPARTMENT_SUBJECT_OVERHAUL = List.of("大修费用", "大修费");
  private static final List<String> DEPARTMENT_SUBJECT_TOOLING =
      List.of("工装零星费用", "工装零星修理费", "零星工装费用", "零星工装费");
  private static final List<String> DEPARTMENT_SUBJECT_WATER = List.of("水电费用", "水电费", "水电");
  private static final List<String> DEPARTMENT_SUBJECT_OTHER = List.of("其他费用");
  private static final String THREE_EXPENSE_DIM_COMPANY = "COMPANY";
  private static final String THREE_EXPENSE_DIM_DIVISION = "PRODUCTION_DIVISION";
  private static final String THREE_EXPENSE_DIM_DEPARTMENT = "DEPARTMENT";
  private static final String THREE_EXPENSE_DIM_OFFICE = "OFFICE";
  private static final String THREE_EXPENSE_SOURCE_SYSTEM_OA = "OA";
  private static final String THREE_EXPENSE_PLATE_SPECIAL_DEPARTMENT =
      "板换科技（仅原锦直销产品）";
  private static final DateTimeFormatter ACCOUNTING_MONTH_FORMATTER =
      DateTimeFormatter.ofPattern("yyyy-MM");

  // ==================== T24：见机表汇总行（BOM_BUCKET）相关常量 ====================
  /** T24：焊料桶 cost_code，对应 Excel 见机表 r44 "焊料" 1 行汇总 */
  private static final String BUCKET_WELD = "BOM_BUCKET_WELD";
  /** T24：焊料桶判定字段 — lp_material_master.cost_element 的固定文本（U9 同步上来）*/
  private static final String COST_ELEMENT_WELD = "主要材料-焊料";
  /** T24：包装桶 cost_code，对应 Excel 见机表 r45 "包装" 1 行汇总 */
  private static final String BUCKET_PACKAGE = "BOM_BUCKET_PACKAGE";
  /** T24：包装桶判定字段 — 找 BOM 父件 lp_material_master_raw.main_category_name='包装组件'（虚拟件） */
  private static final String MAIN_CATEGORY_PACKAGE = "包装组件";
  /**
   * T24：包装算法系数（硬编码，业务方后续确认来源）。
   *
   * <p>包装组件父件金额已经由包装价格服务按子件价和 U9 母件底数折算完成；见机表只叠加 5%。
   * <b>TODO</b> 业务方拍板后改为从 lp_product_property / 配置表读取（v1-business-followup #T24）。
   */
  private static final BigDecimal DEFAULT_PACKAGE_COEFFICIENT = new BigDecimal("1.05");
  private final CostRunCostItemMapper costRunCostItemMapper;
  private final OaFormMapper oaFormMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final CmsCostSourceEffectiveMapper cmsCostSourceEffectiveMapper;
  private final DepartmentFundRateMapper departmentFundRateMapper;
  private final AuxCostItemMapper auxCostItemMapper;
  private final CostRunPartItemMapper costRunPartItemMapper;
  private final com.sanhua.marketingcost.service.NetLossRateQuery netLossRates;
  private final ManufactureRateMapper manufactureRateMapper;
  private final ThreeExpenseRateMapper threeExpenseRateMapper;
  private final OtherExpenseRateMapper otherExpenseRateMapper;
  /** T11：用主档 cost_element 区分包装材料部品 → OTHER_EXP_PACKAGE */
  private final MaterialMasterMapper materialMasterMapper;
  /** T24：包装组件父件查 raw 主档（虚拟件 9830000026238 不在同步表 lp_material_master 里）*/
  private final MaterialMasterRawMapper materialMasterRawMapper;
  /** T24：包装算法需要 BOM 父子关系（找虚拟父件 main_category=包装组件 → 子件 part_code 集合）*/
  private final BomRawHierarchyMapper bomRawHierarchyMapper;
  /** T19：试算路径专用 cached lookup（5 个 rate + ProductProperty），避免重复 SQL */
  private final CostRunCacheLookupService cacheLookup;
  private final CostBusinessRuleProvider businessRuleProvider;
  @Autowired private com.sanhua.marketingcost.mapper.FinanceDirectWageMapper financeWages;
  @Autowired private CmsCompositionReader cmsCompositionReader;
  @Autowired(required=false) private com.sanhua.marketingcost.service.QuotationMaterialShapeInputs quoteShapeInputs;
  @Autowired(required=false) private com.sanhua.marketingcost.service.costing.CmsShapeCostAdjustment cmsShapeAdjustment;
  @Autowired private QuoteItemOemStore quoteItemOem;
  @Autowired private PlateVacuumPower vacuumPower;

  @Autowired
  public CostRunCostItemServiceImpl(
      CostRunCostItemMapper costRunCostItemMapper,
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      CmsCostSourceEffectiveMapper cmsCostSourceEffectiveMapper,
      DepartmentFundRateMapper departmentFundRateMapper,
      AuxCostItemMapper auxCostItemMapper,
      CostRunPartItemMapper costRunPartItemMapper,
      QualityLossRateMapper qualityLossRateMapper,
      ManufactureRateMapper manufactureRateMapper,
      ThreeExpenseRateMapper threeExpenseRateMapper,
      OtherExpenseRateMapper otherExpenseRateMapper,
      MaterialMasterMapper materialMasterMapper,
      MaterialMasterRawMapper materialMasterRawMapper,
      BomRawHierarchyMapper bomRawHierarchyMapper,
      CostRunCacheLookupService cacheLookup,
      CostBusinessRuleProvider businessRuleProvider) {
    this.costRunCostItemMapper = costRunCostItemMapper;
    this.oaFormMapper = oaFormMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.cmsCostSourceEffectiveMapper = cmsCostSourceEffectiveMapper;
    this.departmentFundRateMapper = departmentFundRateMapper;
    this.auxCostItemMapper = auxCostItemMapper;
    this.costRunPartItemMapper = costRunPartItemMapper;
    this.netLossRates = new com.sanhua.marketingcost.service.NetLossRateQuery(
        materialMasterRawMapper, qualityLossRateMapper, bomRawHierarchyMapper);
    this.manufactureRateMapper = manufactureRateMapper;
    this.threeExpenseRateMapper = threeExpenseRateMapper;
    this.otherExpenseRateMapper = otherExpenseRateMapper;
    this.materialMasterMapper = materialMasterMapper;
    this.materialMasterRawMapper = materialMasterRawMapper;
    this.bomRawHierarchyMapper = bomRawHierarchyMapper;
    this.cacheLookup = cacheLookup;
    this.businessRuleProvider = businessRuleProvider;
  }

  public CostRunCostItemServiceImpl(
      CostRunCostItemMapper costRunCostItemMapper,
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      CmsCostSourceEffectiveMapper cmsCostSourceEffectiveMapper,
      DepartmentFundRateMapper departmentFundRateMapper,
      AuxCostItemMapper auxCostItemMapper,
      CostRunPartItemMapper costRunPartItemMapper,
      QualityLossRateMapper qualityLossRateMapper,
      ManufactureRateMapper manufactureRateMapper,
      ThreeExpenseRateMapper threeExpenseRateMapper,
      OtherExpenseRateMapper otherExpenseRateMapper,
      MaterialMasterMapper materialMasterMapper,
      MaterialMasterRawMapper materialMasterRawMapper,
      BomRawHierarchyMapper bomRawHierarchyMapper,
      CostRunCacheLookupService cacheLookup) {
    this(
        costRunCostItemMapper,
        oaFormMapper,
        oaFormItemMapper,
        cmsCostSourceEffectiveMapper,
        departmentFundRateMapper,
        auxCostItemMapper,
        costRunPartItemMapper,
        qualityLossRateMapper,
        manufactureRateMapper,
        threeExpenseRateMapper,
        otherExpenseRateMapper,
        materialMasterMapper,
        materialMasterRawMapper,
        bomRawHierarchyMapper,
        cacheLookup,
        (ruleCode, pricingMonth, businessUnitType, fallbackValue) -> fallbackValue);
  }

  @Override
  public List<CostRunCostItemDto> listStoredByOaNo(String oaNo, String productCode) {
    // T24：单参签名 = 兼容旧调用，默认只返 EXPENSE（传统费用项），不暴露 BOM_BUCKET 行
    return listStoredByOaNo(oaNo, productCode, CostItemCategory.EXPENSE);
  }

  @Override
  public List<CostRunCostItemDto> listStoredByCostRunNo(String costRunNo) {
    return listStoredByCostRunNo(costRunNo, CostItemCategory.EXPENSE);
  }

  @Override
  public List<CostRunCostItemDto> listStoredByOaNo(
      String oaNo, String productCode, String category) {
    if (!StringUtils.hasText(oaNo) || !StringUtils.hasText(productCode)) {
      return Collections.emptyList();
    }
    String oaNoValue = oaNo.trim();
    String productCodeValue = productCode.trim();
    // T24：传 null/空字符串 = 拉全量（EXPENSE + BOM_BUCKET）；明确传一个值就按值过滤
    String catFilter = StringUtils.hasText(category) ? category.trim() : null;
    List<CostRunCostItem> stored =
        costRunCostItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunCostItem.class)
                .eq(CostRunCostItem::getOaNo, oaNoValue)
                .eq(CostRunCostItem::getProductCode, productCodeValue)
                .eq(catFilter != null, CostRunCostItem::getCategory, catFilter)
                .orderByAsc(CostRunCostItem::getLineNo));
    return toDtos(stored);
  }

  @Override
  public List<CostRunCostItemDto> listStoredByCostRunNo(String costRunNo, String category) {
    if (!StringUtils.hasText(costRunNo)) {
      return Collections.emptyList();
    }
    String catFilter = StringUtils.hasText(category) ? category.trim() : null;
    List<CostRunCostItem> stored =
        costRunCostItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunCostItem.class)
                .eq(CostRunCostItem::getCostRunNo, costRunNo.trim())
                .eq(catFilter != null, CostRunCostItem::getCategory, catFilter)
                .orderByAsc(CostRunCostItem::getLineNo));
    return toDtos(stored);
  }

  private List<CostRunCostItemDto> toDtos(List<CostRunCostItem> stored) {
    if (stored.isEmpty()) {
      return Collections.emptyList();
    }
    List<CostRunCostItemDto> items = new ArrayList<>();
    for (CostRunCostItem item : stored) {
      CostRunCostItemDto dto = new CostRunCostItemDto();
      dto.setId(item.getId());
      dto.setCostCode(item.getCostCode());
      dto.setCostName(item.getCostName());
      dto.setBaseAmount(item.getBaseAmount());
      dto.setRate(item.getRate());
      dto.setAmount(item.getAmount());
      dto.setSourceTable(item.getSourceTable());
      dto.setSourceId(item.getSourceId());
      // T10：把落库的缺率说明回传给前端
      dto.setRemark(item.getRemark());
      // T24：把 category 也回传，前端/对账脚本可识别行类别
      dto.setCategory(item.getCategory());
      dto.setSourceTable(item.getSourceTable());
      dto.setSourceId(item.getSourceId());
      items.add(dto);
    }
    return items;
  }

  @Override
  public List<CostRunCostItemDto> listByMaterialCodes(
      String oaNo, String productCode, Set<String> materialCodes,
      java.util.function.IntConsumer progress) {
    return listByMaterialCodes(oaNo, productCode, materialCodes, null, true, progress);
  }

  @Override
  public List<CostRunCostItemDto> listByMaterialCodes(
      String oaNo,
      String productCode,
      Set<String> materialCodes,
      List<CostRunPartItemDto> currentPartItems,
      boolean persistDailyResult,
      java.util.function.IntConsumer progress) {
    return listByMaterialCodes(
        oaNo, productCode, materialCodes, null, currentPartItems, persistDailyResult, progress);
  }

  @Override
  public List<CostRunCostItemDto> listByMaterialCodes(
      String oaNo,
      String productCode,
      Set<String> materialCodes,
      CostRunContext context,
      List<CostRunPartItemDto> currentPartItems,
      boolean persistDailyResult,
      java.util.function.IntConsumer progress) {
    if (!StringUtils.hasText(oaNo)
        || !StringUtils.hasText(productCode)
        || materialCodes == null
        || materialCodes.isEmpty()) {
      progress.accept(100);
      return Collections.emptyList();
    }
    // Resolve all sources, then execute the original ordinary cost calculation.
    progress.accept(0);
    if (context != null && context.getPreparedInputs() != null) {
      context.getPreparedInputs().requireFor(context, materialCodes);
    }
    // Household contributions are calculated after ordinary fees from their saved P/H.
    // Keep them out of every ordinary material/package bucket and fee base.
    List<CostRunPartItemDto> ordinaryPartItems = currentPartItems == null ? null
        : currentPartItems.stream().filter(item -> item == null
            || item.getSeparateCostRule() == null && !"HOUSEHOLD_INQUIRY".equals(item.getMonthlyPricingType())).toList();
    var resolved = resolveItems(oaNo.trim(), productCode.trim(), materialCodes,
        resolveCostSourceContext(oaNo.trim(), productCode.trim(), context, currentPartItems), ordinaryPartItems);
    var result = resolved.bind(ResolvedOrdinaryCost.calculate(resolved.inputs()));
    if (persistDailyResult) saveCostRunItems(oaNo.trim(), productCode.trim(), result,
        result.stream().map(CostRunCostItemDto::getCostCode).toList());
    progress.accept(100);
    return result;
  }

  @Override
  public ResolvedOrdinaryCost resolve(CostRunContext context, List<CostRunPartItemDto> currentPartItems) {
    Objects.requireNonNull(context);
    var materialCodes = Set.of(context.getProductCode().trim());
    if (context.getPreparedInputs() != null) context.getPreparedInputs().requireFor(context, materialCodes);
    var ordinary = currentPartItems.stream().filter(item -> item == null
        || item.getSeparateCostRule() == null && !"HOUSEHOLD_INQUIRY".equals(item.getMonthlyPricingType())).toList();
    return resolveItems(context.getOaNo().trim(), context.getProductCode().trim(), materialCodes,
        resolveCostSourceContext(context.getOaNo().trim(), context.getProductCode().trim(), context, currentPartItems), ordinary);
  }

  @Override
  public void requireQuoteOemRate(OaForm form, OaFormItem item, String productCode, String periodMonth) {
    if (quoteItemOem == null || !quoteItemOem.forItem(item.getId()).enabled()) return;
    if (quoteItemOem.compressorRate(form, item, productCode) != null) return;
    var context = new CostRunContext();
    context.setPricingMonth(periodMonth);
    var sources = resolveCostSourceContext(form, List.of(item), productCode, context, null);
    QuoteItemOem.requireSalesRate(findThreeExpenseRate(sources).rate(), productCode);
  }

  record InputDimensions(int year, String unit, String organization, String model,
      String sourceDivision, String accountingMonth, ThreeExpenseMatchContext threeExpense,
      CostRunFeeQuery.CompressorOemSelection oemSelection, OemCompressorRates.Rate compressorRate,
      boolean excludesToolingOverhaul) {
    boolean needsPropertyLookup() {
      return oemSelection == null && !ProductPropertyCoefficients.isPlateOrganization(organization);
    }
  }

  InputDimensions inputDimensions(CostRunContext context) {
    var selected = Objects.requireNonNull(context.getQuotationInput(), "批量准备缺少选定OA资料");
    selected.requireFor(context, context.getOaNo(), context.getProductCode());
    String organization = requiredMaterialOrganizationCode(context.getMaterialOrganizationCode());
    var resolved = resolveCostSourceContext(selected.form(), List.of(selected.item()),
        context.getProductCode(), context, organization);
    context.setCmsProductCode(resolved.cmsProduct);
    return new InputDimensions(resolved.costYear, resolved.businessUnitType, organization,
        resolved.productModel, resolved.sourceBusinessDivision, resolved.accountingPeriodMonth,
        resolved.threeExpenseMatchContext, resolved.oemSelection, resolved.compressorRate,
        resolved.oemOption.excludesToolingOverhaul());
  }

  List<CostRunFeeQuery.Department> departmentRequests(String productCode, InputDimensions scope,
      CostRunPreparedInputs.Catalog sources) {
    var raw = preparedMaterial(productCode, scope.organization(), sources);
    String division = trimToNull(raw == null ? scope.sourceDivision() : raw.getProductionDivision());
    if (division == null) return List.of();
    var subjects = scope.excludesToolingOverhaul()
        ? List.of(DEPARTMENT_SUBJECT_WATER, DEPARTMENT_SUBJECT_OTHER)
        : List.of(DEPARTMENT_SUBJECT_OVERHAUL, DEPARTMENT_SUBJECT_TOOLING, DEPARTMENT_SUBJECT_WATER, DEPARTMENT_SUBJECT_OTHER);
    return subjects.stream().flatMap(List::stream).distinct()
        .map(subject -> new CostRunFeeQuery.Department(scope.year(), division, subject, scope.unit())).toList();
  }

  List<CostRunFeeQuery.Manufacture> manufactureRequests(String productCode, Set<String> materialCodes,
      InputDimensions scope, CostRunPreparedInputs.Catalog sources) {
    var requests = new ArrayList<CostRunFeeQuery.Manufacture>();
    requests.add(new CostRunFeeQuery.Manufacture(scope.year(), MANUFACTURE_MATCH_LEVEL_MATERIAL_CODE,
        productCode.trim(), scope.unit()));
    if (scope.oemSelection() != null) return List.of();
    var original = preparedMaterial(productCode, scope.organization(), sources);
    var query = ManufactureRateProduct.query(productCode, scope.model(), scope.organization(), scope.sourceDivision(), original);
    var product = ManufactureRateProduct.resolve(productCode, original, scope.sourceDivision(), query,
        key -> sources.require(key, MaterialMasterRaw.class));
    if (product.byModel()) requests.add(new CostRunFeeQuery.Manufacture(scope.year(),
        MANUFACTURE_MATCH_LEVEL_MATERIAL_CODE, product.code(), scope.unit()));
    for (String code : normalizeCostMaterialCodes(materialCodes, productCode)) {
      var raw = code.equals(productCode) ? product.master() : preparedMaterial(code, scope.organization(), sources);
      if (raw == null) continue;
      String division = trimToNull(raw.getProductionDivision());
      String model = trimToNull(raw.getMaterialModel());
      String name = trimToNull(raw.getMaterialName());
      if (division != null && model != null) requests.add(new CostRunFeeQuery.Manufacture(scope.year(),
          MANUFACTURE_MATCH_LEVEL_MATERIAL_MODEL, ManufactureRateMatchSupport.divisionModelKey(division, model), scope.unit()));
      if (division != null && name != null) requests.add(new CostRunFeeQuery.Manufacture(scope.year(),
          MANUFACTURE_MATCH_LEVEL_DIVISION_PRODUCT_NAME, buildManufactureDivisionProductKey(division, name), scope.unit()));
    }
    var finished = product.master();
    String division = trimToNull(finished == null ? scope.sourceDivision() : finished.getProductionDivision());
    String category = finished == null ? null : ManufactureRateMatchSupport.categoryPrefix(trimToNull(finished.getProductionCategory()));
    if (division != null && category != null) requests.add(new CostRunFeeQuery.Manufacture(scope.year(),
        MANUFACTURE_MATCH_LEVEL_DIVISION_CATEGORY_PREFIX, ManufactureRateMatchSupport.divisionCategoryKey(division, category), scope.unit()));
    if (division != null) requests.add(new CostRunFeeQuery.Manufacture(scope.year(),
        MANUFACTURE_MATCH_LEVEL_DIVISION, division, scope.unit()));
    return List.copyOf(requests);
  }

  private MaterialMasterRaw preparedMaterial(String code, String organization, CostRunPreparedInputs.Catalog sources) {
    var rows = sources.require(new CostRunFeeQuery.Material(code.trim(), organization), MaterialMasterRaw.class);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private ResolvedOrdinaryCost resolveItems(
      String oaNoValue,
      String productCodeValue,
      Set<String> materialCodes,
      CostSourceContext costSourceContext,
      List<CostRunPartItemDto> currentPartItems) {
    EffectiveTechnicalDataInput technicalData =
        costSourceContext == null ? null : costSourceContext.effectiveTechnicalData;
    boolean compressor = costSourceContext.compressorPurchase;
    // 直接、辅助工资分别取数。财务确认的生效工资优先，技术补录只填仍然空缺的科目。
    String laborProduct = firstText(costSourceContext.cmsProduct,productCodeValue);
    var salaryCodes = CostRunManufacturingSources.selectedCodes(materialCodes,productCodeValue,laborProduct);
    LaborCostResult laborResult = compressor ? new LaborCostResult()
        : buildLaborCostResult(laborProduct, salaryCodes, costSourceContext);
    if (compressor) {
      laborResult.directRemark = laborResult.indirectRemark = COMPRESSOR_EXEMPT;
    }
    if (financeWages != null && costSourceContext.costYear != null
        && laborResult.missingDirectCodes.contains(laborProduct)) {
      var wage = financeWages.find(laborProduct, costSourceContext.costYear);
      if (wage != null) {
        laborResult.financeWage = wage;
        laborResult.directTotal = laborResult.directTotal.add(wage.amountYuan());
        laborResult.missingDirectCodes.remove(laborProduct);
        laborResult.directRemark = "财务补录：" + wage.note();
        if (!laborResult.missingDirectCodes.isEmpty()) laborResult.directRemark += "；"
            + missingEffectiveRemark(costSourceContext.costYear, "直接人工工资", laborResult.missingDirectCodes);
      }
    }
    if (technicalData != null && technicalData.salaryRequired()
        && laborResult.missingDirectCodes.contains(laborProduct)) {
      applyTechnicalWages(technicalData, laborProduct, laborResult);
    }
    BigDecimal directTotal = laborResult.directTotal;
    BigDecimal indirectTotal = laborResult.indirectTotal;

    DepartmentFeeResult feeResult = compressor ? DepartmentFeeResult.exempt()
        : calculateDepartmentFees(productCodeValue, directTotal.add(indirectTotal), costSourceContext);

    // 2) 再算辅料
    var oemOption = costSourceContext.oemOption;
    boolean excludeAuxiliary = compressor || (oemOption.enabled() && !oemOption.auxiliaryRequired());
    List<CostRunCostItemDto> auxItems = excludeAuxiliary ? List.of()
        : technicalData != null && technicalData.auxiliaryRequired()
        ? buildTechnicalAuxItems(technicalData)
        : buildAuxItems(CostRunManufacturingSources.selectedCodes(materialCodes, productCodeValue,
            technicalData != null && technicalData.auxiliaryProductCode() != null
                ? technicalData.auxiliaryProductCode() : costSourceContext.cmsProduct), costSourceContext);
    BigDecimal auxTotal = BigDecimal.ZERO;
    for (CostRunCostItemDto auxItem : auxItems) {
      if (auxItem.getAmount() != null) {
        auxTotal = auxTotal.add(auxItem.getAmount());
      }
    }

    List<CostRunCostItemDto> otherExpenseItems = new ArrayList<>();
    if (!compressor) {
      otherExpenseItems.addAll(buildOtherExpenseItems(productCodeValue, costSourceContext));
      appendTechnicalProductFees(otherExpenseItems, technicalData);
    }
    BigDecimal otherExpenseTotal = BigDecimal.ZERO;
    for (CostRunCostItemDto otherItem : otherExpenseItems) {
      if (otherItem.getAmount() != null) {
        otherExpenseTotal = otherExpenseTotal.add(otherItem.getAmount());
      }
    }

    // 3) 最后汇总材料费(部品+辅料+部门经费+见机表包装)
    //    水电费属于部门经费，按财务确认口径计入材料费，并继续参与净损失、制造费用和三项费用计算。
    //    包装组件已在部品取价阶段按子件汇总价 / 母件底数折算成父件金额；
    //    见机表只需对该包装父件金额乘 1.05。
    PartTotalSplit partSplit = splitPartAmount(oaNoValue, productCodeValue, currentPartItems);
    BigDecimal partTotal = compressor ? partSplit.nonPackageTotal().add(partSplit.packageTotal()) : partSplit.nonPackageTotal();
    boolean useTechnicalPackage = !compressor && technicalData != null && technicalData.packageRequired();
    BigDecimal rawPackageAmount = compressor ? BigDecimal.ZERO : useTechnicalPackage
        ? technicalData.packageTotalAmount()
        : partSplit.packageTotal();
    var packageCalculation = compressor ? new PackageBucket(BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO)
        : useTechnicalPackage ? null
        : packageBucket(oaNoValue, productCodeValue, currentPartItems, costSourceContext);
    BigDecimal packageBucketAmount = useTechnicalPackage
        ? technicalData.packageTotalAmount() : packageCalculation.amount();
    BigDecimal packageAmount = useTechnicalPackage
        ? nullToZero(technicalData.packageTotalAmount())
        : packageBucketAmount.signum() > 0 ? packageBucketAmount : rawPackageAmount;
    // 包装进 materialTotal；优先用包装组件父件新口径，取不到包装组件数据时退回原始包装件金额。
    // 运费属于报价商务信息，不进入成本核算；这里只累计正式配置的其他费用。
    BigDecimal deptTotal =
        amountOrZero(feeResult.overhaul.amount())
            .add(amountOrZero(feeResult.tooling.amount()))
            .add(amountOrZero(feeResult.water.amount()))
            .add(amountOrZero(feeResult.other.amount()));
    // 先选定实际辅料。CMS 电费已经包含上浮，命中时不读取真空炉型号或年度电价。
    var query = costSourceContext.vacuumQuery;
    var power = query == null || auxItems.stream().anyMatch(item ->
        (AUX_PREFIX + PlateVacuumPower.CMS_ELECTRICITY).equals(item.getCostCode()))
        ? null : vacuumPower.inspect(query).requireCharge();
    BigDecimal materialTotal =
        partTotal
            .add(power == null ? BigDecimal.ZERO : power.amount())
            .add(auxTotal)
            .add(deptTotal)
            .add(packageAmount)
            .setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    // T10：把 5 处 rate 缺失原因带回，组装 buildItem 时塞 remark
    RateLookup lossLookup = compressor ? new RateLookup(BigDecimal.ZERO, COMPRESSOR_EXEMPT)
        : findLossRate(productCodeValue, costSourceContext, technicalData);
    BigDecimal lossRate = lossLookup.rate();
    String lossRemark = lossLookup.remark();
    boolean oem = oemOption.enabled();
    RateLookup manufactureLookup = oem ? new RateLookup(BigDecimal.ZERO, null)
        : findManufactureRate(productCodeValue, materialCodes, costSourceContext);
    BigDecimal manufactureRate = manufactureLookup.rate();
    String manufactureRemark = manufactureLookup.remark();
    if (manufactureRate != null && manufactureRate.compareTo(BigDecimal.ONE) >= 0) {
      manufactureRemark = "lp_manufacture_rate.fee_rate=" + manufactureRate + " 不在 (0,1) 范围";
    }
    ProductCoefficientLookup coefficientLookup =
        lookupProductCoefficient(productCodeValue, costSourceContext);
    BigDecimal coefficient = coefficientLookup.coefficient();
    String adjustedManufactureRemark = joinRemarks(manufactureRemark, coefficientLookup.remark());
    var compressorRate = costSourceContext.compressorRate;
    ThreeExpenseLookup threeExpLookup = compressorRate == null
        ? findThreeExpenseRate(costSourceContext) : new ThreeExpenseLookup(null, null);
    ThreeExpenseRate threeExpenseRate = threeExpLookup.rate();
    String threeExpRemark = threeExpLookup.remark();
    BigDecimal mgmtRate = oem ? BigDecimal.ZERO : threeExpenseRate == null ? null : threeExpenseRate.getManagementExpenseRate();
    BigDecimal financeRate = oem ? BigDecimal.ZERO : threeExpenseRate == null ? null : threeExpenseRate.getFinanceExpenseRate();
    // Derived amounts are computed only after all actual input values have been resolved.
    List<CostRunCostItemDto> items = new ArrayList<>();
    items.add(buildItem(MATERIAL, "材料费", null, null, materialTotal));
    items.addAll(auxItems);
    if (power != null) items.add(vacuumItem(power));
    items.add(buildItem(
        DIRECT_LABOR, "直接人工工资", null, null, directTotal, laborResult.directRemark,
        laborResult.financeWage == null ? laborResult.sourceTable : laborResult.financeWage.sourceTable(),
        laborResult.financeWage == null ? laborResult.sourceId : Long.valueOf(laborResult.financeWage.id())));
    items.add(buildItem(
        INDIRECT_LABOR, "辅助人工工资", null, null, indirectTotal, laborResult.indirectRemark,
        laborResult.indirectSourceTable, laborResult.indirectSourceId));
    items.add(buildItem(LOSS, "净损失率", null, lossRate, null, lossRemark));
    // T10：MANUFACTURE / MANUFACTURE_COST / ADJUSTED_MANUFACTURE_COST 共享同一份 remark
    items.add(buildItem(
        MANUFACTURE, "制造费用", null, manufactureRate, null, manufactureRemark));
    items.add(buildItem(MANUFACTURE_COST, "制造成本", null, null, null, manufactureRemark));
    // Task #9：调整后制造成本（baseAmount=制造成本，rate=系数）；T10 沿用同一 remark
    items.add(buildItem(
        ADJUSTED_MANUFACTURE_COST,
        "调整后制造成本",
        null,
        coefficient,
        null,
        adjustedManufactureRemark,
        oem ? QuoteItemOem.SOURCE_TABLE : coefficientLookup.sourceTable(),
        oem ? costSourceContext.propertyItemId : coefficientLookup.technicalVersionId()));
    items.add(buildItem(
        MGMT_EXP, "管理费用", null, mgmtRate, null, threeExpRemark));
    items.add(salesExpense(oem, compressorRate, threeExpLookup, productCodeValue));
    items.add(buildItem(
        FIN_EXP, "财务费用", null, financeRate, null, threeExpRemark));
    items.addAll(otherExpenseItems);
    // T11：包装费仅用于展示其归集结果，金额已进入材料费，不重复累加总成本。
    var packageItem = buildItem(
        OTHER_EXP_PACKAGE,
        "包装费",
        rawPackageAmount,
        null,
        packageAmount,
        compressor ? COMPRESSOR_EXEMPT : useTechnicalPackage ? technicalSourceRemark(technicalData, "PACKAGE") : null,
        useTechnicalPackage ? "lp_quote_tech_data_version" : null,
        useTechnicalPackage ? technicalData.sourceVersionId("PACKAGE") : null);
    var packageParameters = new LinkedHashMap<String,String>();
    packageParameters.put("kind", "PACKAGE_FEE_PARAMETERS");
    packageParameters.put("baseAmount", CmsCostCompositions.number(rawPackageAmount));
    packageParameters.put("coefficient", CmsCostCompositions.number(!useTechnicalPackage && packageBucketAmount.signum() > 0
        ? packageCalculation.coefficient() : BigDecimal.ONE));
    packageParameters.put("mode", useTechnicalPackage ? "TECHNICAL" : packageBucketAmount.signum() > 0 ? "COMPONENT" : "DIRECT");
    packageParameters.put("amountYuan", CmsCostCompositions.number(packageAmount));
    packageItem.setComposition(new CostAmountComposition("SAVED", "包装费用按本次保存的包装结构及系数计算，已计入材料费。",
        CmsCostCompositions.number(rawPackageAmount), "0", null, List.of(), List.of(packageParameters)));
    items.add(packageItem);
    items.add(buildItem(TOTAL, "不含税总成本", null, null, null));
    items.add(buildDepartmentItem(OVERHAUL, "大修费", feeResult.overhaul));
    items.add(buildDepartmentItem(TOOLING_REPAIR, "工装零星修理费", feeResult.tooling));
    items.add(buildDepartmentItem(WATER_POWER, "水电费", feeResult.water));
    items.add(buildDepartmentItem(DEPT_OTHER, "其他费用", feeResult.other));

    // T24：见机表原材料汇总（不参与总成本累加；category=BOM_BUCKET 与上面 EXPENSE 行严格隔离）
    //   - 焊料 BUCKET_WELD: Σ(part 子件 cost_element=主要材料-焊料)
    //   - 包装 BUCKET_PACKAGE: Σ(包装组件父件 amount) × 1.05
    List<CostRunCostItemDto> bucketItems = compressor ? List.of()
        : buildBucketItems(
            oaNoValue, productCodeValue, currentPartItems, costSourceContext, technicalData);
    items.addAll(bucketItems);
    for (var item : items) {
      if (DIRECT_LABOR.equals(item.getCostCode()) && !laborResult.directSources.isEmpty())
        item.setComposition(CmsCostCompositions.labor(laborResult.directSources));
      if (DIRECT_LABOR.equals(item.getCostCode()) && laborResult.financeWage != null) {
        var manual = laborResult.financeWage.evidence();
        var cms = item.getComposition();
        if (cms == null) item.setComposition(manual);
        else {
          var rows = new ArrayList<>(cms.rows());
          rows.addAll(manual.rows());
          item.setComposition(new CostAmountComposition("SAVED", cms.formula() + manual.formula(),
              new BigDecimal(cms.sourceAmount()).add(laborResult.financeWage.amountYuan()).toPlainString(),
              cms.excludedAmount(), laborResult.directRemark, cms.sources(), rows));
        }
      }
      if (INDIRECT_LABOR.equals(item.getCostCode()) && !laborResult.indirectSources.isEmpty())
        item.setComposition(CmsCostCompositions.labor(laborResult.indirectSources));
      if (Set.of(OVERHAUL, TOOLING_REPAIR, WATER_POWER, DEPT_OTHER).contains(item.getCostCode())
          && item.getComposition() != null
          && !QuoteItemOem.isSavedExclusion(item.getCostCode(), item.getSourceTable())) {
        var evidence = item.getComposition();
        var laborSources = new ArrayList<>(laborResult.directSources); laborSources.addAll(laborResult.indirectSources);
        var parameters = new ArrayList<Map<String,String>>();
        for (var savedRow : evidence.rows()) {
          var parameter = new LinkedHashMap<>(savedRow);
          parameter.put("directLabor", CmsCostCompositions.number(directTotal));
          parameter.put("indirectLabor", CmsCostCompositions.number(indirectTotal));
          parameter.put("baseAmount", CmsCostCompositions.number(item.getBaseAmount()));
          parameter.put("rate", CmsCostCompositions.number(item.getRate()));
          parameters.add(parameter);
        }
        if (laborResult.financeWage != null) parameters.add(laborResult.financeWage.detail());
        item.setComposition(new CostAmountComposition(evidence.origin(), evidence.formula(), evidence.sourceAmount(),
            evidence.excludedAmount(), evidence.note(), CmsCostCompositions.labor(laborSources).sources(), parameters));
      }
    }
    if (cmsCompositionReader != null) cmsCompositionReader.completeCurrent(items, costSourceContext.businessUnitType);
    return new ResolvedOrdinaryCost(items, otherExpenseTotal, feeResult.hasRequiredAmounts());
  }

  /**
   * T24：构建见机表原材料汇总行（BOM_BUCKET）。
   *
   * <p>本期范围：焊料 + 包装两类。其他 cost_element 桶后续迭代再加。
   *
   * <p>设计文档：docs/cost-bucket-aggregation-20260501-design.md
   */
  private List<CostRunCostItemDto> buildBucketItems(
      String oaNoValue,
      String productCodeValue,
      List<CostRunPartItemDto> currentPartItems,
      CostSourceContext costSourceContext,
      EffectiveTechnicalDataInput technicalData) {
    List<CostRunCostItemDto> result = new ArrayList<>();

    // 焊料：从 part_item join material_master 按 cost_element 聚合
    BigDecimal weldSum =
        sumPartByCostElement(oaNoValue, productCodeValue, COST_ELEMENT_WELD, currentPartItems);
    if (weldSum != null && weldSum.signum() > 0) {
      result.add(buildBucketItem(BUCKET_WELD, "焊料", weldSum));
    }

    boolean useTechnicalPackage = technicalData != null && technicalData.packageRequired();
    BigDecimal pkgAmount = useTechnicalPackage
        ? nullToZero(technicalData.packageTotalAmount())
        : calculatePackageBucketAmount(
            oaNoValue, productCodeValue, currentPartItems, costSourceContext);
    if (pkgAmount != null && pkgAmount.signum() > 0) {
      CostRunCostItemDto packageBucket = buildBucketItem(BUCKET_PACKAGE, "包装", pkgAmount);
      if (useTechnicalPackage) {
        packageBucket.setSourceTable("lp_quote_tech_data_version");
        packageBucket.setSourceId(technicalData.sourceVersionId("PACKAGE"));
        packageBucket.setRemark(technicalSourceRemark(technicalData, "PACKAGE"));
      }
      result.add(packageBucket);
    }

    return result;
  }

  /** 见机表包装金额 = 包装组件父件金额 × 1.05，用于材料费和 BOM_BUCKET_PACKAGE。 */
  BigDecimal calculatePackageBucketAmount(String oaNoValue, String productCodeValue) {
    return calculatePackageBucketAmount(oaNoValue, productCodeValue, null, null);
  }

  private BigDecimal calculatePackageBucketAmount(
      String oaNoValue,
      String productCodeValue,
      List<CostRunPartItemDto> currentPartItems,
      CostSourceContext costSourceContext) {
    return packageBucket(oaNoValue, productCodeValue, currentPartItems, costSourceContext).amount();
  }

  private record PackageBucket(BigDecimal base, BigDecimal coefficient, BigDecimal amount) {}
  private PackageBucket packageBucket(String oaNoValue, String productCodeValue,
      List<CostRunPartItemDto> currentPartItems, CostSourceContext costSourceContext) {
    BigDecimal packageParentAmount =
        sumPackageComponentParentAmount(oaNoValue, productCodeValue, currentPartItems);
    if (packageParentAmount == null || packageParentAmount.signum() <= 0) {
      return new PackageBucket(packageParentAmount, BigDecimal.ONE, BigDecimal.ZERO);
    }
    var coefficient = ruleDecimal(
            CostBusinessRuleProvider.PACKAGE_COMPONENT_COEFFICIENT,
            costSourceContext,
            DEFAULT_PACKAGE_COEFFICIENT);
    return new PackageBucket(packageParentAmount, coefficient,
        packageParentAmount.multiply(coefficient).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));
  }

  /**
   * 按包装组件父件聚合 part_item.amount。
   *
   * <p>包装父件自身的 unit_price 已由 PackageComponentPriceService 按子件价、子件用量和
   * U9 母件底数折算完成；这里不再展开子件，也不再硬编码 /12。
   */
  BigDecimal sumPackageComponentParentAmount(String oaNo, String productCode) {
    return sumPackageComponentParentAmount(oaNo, productCode, null);
  }

  private BigDecimal sumPackageComponentParentAmount(
      String oaNo, String productCode, List<CostRunPartItemDto> currentPartItems) {
    if (!StringUtils.hasText(oaNo) || !StringUtils.hasText(productCode)) {
      return BigDecimal.ZERO;
    }
    if (currentPartItems != null) {
      return sumPackageComponentParentAmount(currentPartItems);
    }
    List<CostRunPartItem> parts =
        costRunPartItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunPartItem.class)
                .eq(CostRunPartItem::getOaNo, oaNo)
                .eq(CostRunPartItem::getProductCode, productCode));
    if (parts == null || parts.isEmpty()) {
      return BigDecimal.ZERO;
    }
    Set<String> packageParentKeys = lookupPackageComponentParentKeysForEntities(parts);
    BigDecimal sum = BigDecimal.ZERO;
    for (CostRunPartItem p : parts) {
      String code = p.getPartCode() == null ? null : p.getPartCode().trim();
      if (("PACKAGE".equals(p.getTechnicalModuleType()) || code != null
          && packageParentKeys.contains(scopedMaterialKey(requiredMaterialOrganizationCode(p), code)))
          && p.getAmount() != null) {
        sum = sum.add(p.getAmount());
      }
    }
    return sum.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
  }

  /**
   * T24：按子件 cost_element 聚合 part_item.amount。
   *
   * <p>实现：先从 lp_cost_run_part_item 取该 OA 该产品的所有 part_code + amount，
   * 再批量查 lp_material_master 取每个 part_code 的 cost_element，
   * 命中 targetCostElement 的累加 amount。
   *
   * <p>主档查不到的 part_code 不计入（保守：缺主档不归桶）。
   *
   * <p>包私有以便单测覆盖。
   */
  BigDecimal sumPartByCostElement(String oaNo, String productCode, String targetCostElement) {
    return sumPartByCostElement(oaNo, productCode, targetCostElement, null);
  }

  private BigDecimal sumPartByCostElement(
      String oaNo,
      String productCode,
      String targetCostElement,
      List<CostRunPartItemDto> currentPartItems) {
    if (currentPartItems != null) {
      return sumPartByCostElement(currentPartItems, targetCostElement);
    }
    List<CostRunPartItem> parts =
        costRunPartItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunPartItem.class)
                .eq(CostRunPartItem::getOaNo, oaNo)
                .eq(CostRunPartItem::getProductCode, productCode));
    if (parts == null || parts.isEmpty()) {
      return BigDecimal.ZERO;
    }
    Set<String> partCodes = new LinkedHashSet<>();
    for (CostRunPartItem p : parts) {
      if (StringUtils.hasText(p.getPartCode())) {
        partCodes.add(p.getPartCode().trim());
      }
    }
    if (partCodes.isEmpty()) {
      return BigDecimal.ZERO;
    }
    List<MaterialMaster> masters =
        materialMasterMapper.selectList(
            Wrappers.lambdaQuery(MaterialMaster.class)
                .in(MaterialMaster::getMaterialCode, partCodes)
                .eq(MaterialMaster::getCostElement, targetCostElement));
    if (masters == null) masters = List.of();
    Set<String> targetCodes = new LinkedHashSet<>();
    for (MaterialMaster m : masters) {
      if (StringUtils.hasText(m.getMaterialCode())) {
        targetCodes.add(m.getMaterialCode());
      }
    }
    BigDecimal sum = BigDecimal.ZERO;
    for (CostRunPartItem p : parts) {
      String code = p.getPartCode() == null ? null : p.getPartCode().trim();
      if ((COST_ELEMENT_WELD.equals(targetCostElement) && "SOLDER".equals(p.getTechnicalModuleType())
          || code != null && targetCodes.contains(code)) && p.getAmount() != null) {
        sum = sum.add(p.getAmount());
      }
    }
    return sum.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
  }

  private BigDecimal sumPackageComponentParentAmount(List<CostRunPartItemDto> currentPartItems) {
    if (currentPartItems == null || currentPartItems.isEmpty()) {
      return BigDecimal.ZERO;
    }
    Set<String> packageParentKeys = lookupPackageComponentParentKeysForDtos(currentPartItems);
    BigDecimal sum = BigDecimal.ZERO;
    for (CostRunPartItemDto item : currentPartItems) {
      String code = item.getPartCode() == null ? null : item.getPartCode().trim();
      if (("PACKAGE".equals(item.getTechnicalModuleType()) || code != null
          && packageParentKeys.contains(scopedMaterialKey(requiredMaterialOrganizationCode(item), code)))
          && item.getAmount() != null) {
        sum = sum.add(item.getAmount());
      }
    }
    return sum.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
  }

  private BigDecimal sumPartByCostElement(
      List<CostRunPartItemDto> currentPartItems, String targetCostElement) {
    if (currentPartItems == null || currentPartItems.isEmpty()) {
      return BigDecimal.ZERO;
    }
    Set<String> partCodes = collectPartCodes(currentPartItems);
    if (partCodes.isEmpty()) {
      return BigDecimal.ZERO;
    }
    List<MaterialMaster> masters =
        materialMasterMapper.selectList(
            Wrappers.lambdaQuery(MaterialMaster.class)
                .in(MaterialMaster::getMaterialCode, partCodes)
                .eq(MaterialMaster::getCostElement, targetCostElement));
    if (masters == null) masters = List.of();
    Set<String> targetCodes = new LinkedHashSet<>();
    for (MaterialMaster master : masters) {
      if (StringUtils.hasText(master.getMaterialCode())) {
        targetCodes.add(master.getMaterialCode().trim());
      }
    }
    BigDecimal sum = BigDecimal.ZERO;
    for (CostRunPartItemDto item : currentPartItems) {
      String code = item.getPartCode() == null ? null : item.getPartCode().trim();
      if ((COST_ELEMENT_WELD.equals(targetCostElement) && "SOLDER".equals(item.getTechnicalModuleType())
          || code != null && targetCodes.contains(code)) && item.getAmount() != null) {
        sum = sum.add(item.getAmount());
      }
    }
    return sum.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
  }

  private Set<String> collectPartCodes(List<CostRunPartItemDto> currentPartItems) {
    Set<String> partCodes = new LinkedHashSet<>();
    if (currentPartItems == null) {
      return partCodes;
    }
    for (CostRunPartItemDto item : currentPartItems) {
      if (item != null && StringUtils.hasText(item.getPartCode())) {
        partCodes.add(item.getPartCode().trim());
      }
    }
    return partCodes;
  }

  private CostRunCostItemDto vacuumItem(PlateVacuumCharge power) {
    var evidence = PlateVacuumPower.composition(power);
    String name = power.entry().model() + "真空炉用电";
    // 费用名称列最多 120 字，完整型号始终随本次核算的用电参数保存。
    var item = buildItem(PlateVacuumPower.CODE, name.length() <= 120 ? name : "真空炉用电",
        power.amount(), null, power.amount(), evidence.note(), PlateVacuumPower.SOURCE, power.entry().id());
    item.setComposition(evidence);
    return item;
  }

  /** T24：构造一行 BOM_BUCKET 汇总 DTO（rate/baseAmount 留空，只填金额 + category 标记） */
  private CostRunCostItemDto buildBucketItem(String code, String name, BigDecimal amount) {
    CostRunCostItemDto dto = new CostRunCostItemDto();
    dto.setCostCode(code);
    dto.setCostName(name);
    dto.setAmount(amount);
    dto.setCategory(CostItemCategory.BOM_BUCKET);
    return dto;
  }

  private List<CostRunCostItemDto> loadStoredItems(String oaNo, String productCode) {
    List<CostRunCostItem> stored =
        costRunCostItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunCostItem.class)
                .eq(CostRunCostItem::getOaNo, oaNo)
                .eq(StringUtils.hasText(productCode), CostRunCostItem::getProductCode, productCode)
                .in(
                    CostRunCostItem::getCostCode,
                    MATERIAL,
                    DIRECT_LABOR,
                    INDIRECT_LABOR,
                    LOSS,
                    MANUFACTURE,
                    MANUFACTURE_COST,
                    MGMT_EXP,
                    SALES_EXP,
                    FIN_EXP,
                    TOTAL,
                    OVERHAUL,
                    TOOLING_REPAIR,
                    WATER_POWER,
                    DEPT_OTHER,
                    // T11：固定包装归集项；OTHER_EXP_<id> 系列因前缀不固定不放白名单
                    OTHER_EXP_PACKAGE));
    if (stored.isEmpty()) {
      return Collections.emptyList();
    }
    List<CostRunCostItemDto> items = new ArrayList<>();
    for (CostRunCostItem item : stored) {
      CostRunCostItemDto dto = new CostRunCostItemDto();
      dto.setCostCode(item.getCostCode());
      dto.setCostName(item.getCostName());
      dto.setBaseAmount(item.getBaseAmount());
      dto.setRate(item.getRate());
      dto.setAmount(item.getAmount());
      // T10：把落库的缺率说明回传给前端
      dto.setRemark(item.getRemark());
      items.add(dto);
    }
    return items;
  }

  private CostRunCostItemDto salesExpense(boolean oem, OemCompressorRates.Rate compressor,
      ThreeExpenseLookup expenses, String productCode) {
    if (compressor != null) {
      String note = QuoteItemOem.RATE_NOTE + "压缩机专用费率" + (compressor.id() == null ? "（默认）" : "");
      return buildItem(SALES_EXP, "销售费用", null, compressor.rate(), null, note,
          OemCompressorRates.SOURCE_TABLE, compressor.id());
    }
    var rule = expenses.rate();
    if (oem) {
      var rate = QuoteItemOem.requireSalesRate(rule, productCode);
      return buildItem(SALES_EXP, "销售费用", null, rate, null, QuoteItemOem.RATE_NOTE, "lp_three_expense_rate", rule.getId());
    }
    return buildItem(SALES_EXP, "销售费用", null, rule == null ? null : rule.getSalesExpenseRate(), null, expenses.remark());
  }

  private CostSourceContext resolveCostSourceContext(
      String oaNo,
      String productCode,
      CostRunContext context,
      List<CostRunPartItemDto> currentPartItems) {
    var resolved=resolveBaseCostSourceContext(oaNo,productCode,context,currentPartItems);
    resolved.surfaceBom = SinteredBaseSurfaceCosts.BomScope.from(context);
    if(context!=null && quoteShapeInputs!=null) {
      resolved.shapeChanges=quoteShapeInputs.cmsExclusions(context);
      context.setCmsShapeExclusions(resolved.shapeChanges);
    }
    return resolved;
  }

  private CostSourceContext resolveBaseCostSourceContext(
      String oaNo,String productCode,CostRunContext context,List<CostRunPartItemDto> currentPartItems) {
    var selected = context == null ? null : context.getQuotationInput();
    if (selected != null) selected.requireFor(context, oaNo, productCode);
    String materialOrganizationCode =
        resolveCostSourceMaterialOrganizationCode(context, currentPartItems, oaNo, productCode);
    if (selected != null) {
      var resolved = resolveCostSourceContext(selected.form(), List.of(selected.item()), productCode,
          context, materialOrganizationCode);
      resolved.prepared = context.getPreparedInputs();
      return resolved;
    }
    if (!StringUtils.hasText(oaNo)) {
      return new CostSourceContext(
          resolveCostYear(context), "", materialOrganizationCode, resolveAuxPricingMonth(context),
          context == null ? null : context.getEffectiveTechnicalData());
    }
    OaForm form =
        oaFormMapper.selectOne(
            Wrappers.lambdaQuery(OaForm.class)
                .eq(OaForm::getOaNo, oaNo)
                .last("LIMIT 1"));
    if (form == null) {
      return new CostSourceContext(
          resolveCostYear(context), "", materialOrganizationCode, resolveAuxPricingMonth(context),
          context == null ? null : context.getEffectiveTechnicalData());
    }
    var itemId = context == null ? null : context.getOaFormItemId();
    var query = Wrappers.lambdaQuery(OaFormItem.class).eq(OaFormItem::getOaFormId, form.getId());
    if (itemId != null) {
      // 无料号产品的核算标识不在 OA 料号栏。按本单当前行读取原型号，保留完整的型号匹配规则。
      query.eq(OaFormItem::getId, itemId);
    } else {
      query.eq(StringUtils.hasText(productCode), OaFormItem::getMaterialNo, productCode);
    }
    var rows = oaFormItemMapper.selectList(query);
    // 仅有型号的报价可选择 BOM 料号。该料号只用于核算，查满炉数仍按本单原行。
    var source = itemId != null && rows.size() == 1 ? rows.getFirst() : null;
    if (itemId != null) {
      rows = rows.stream().filter(row -> productCode.equals(QuoteProductIdentityUtils.resolveCostingCode(row))).toList();
    }
    var resolved = resolveCostSourceContext(form, rows, productCode, context, materialOrganizationCode);
    if (context != null && CostRunContext.SCENE_QUOTE.equals(context.getScene())) {
      PlateVacuumPower.Query power = null;
      if (PlateVacuumPower.applies(materialOrganizationCode)) {
        power = new PlateVacuumPower.Query(source == null ? resolved.productModel : source.getSunlModel(), resolved.costYear);
      } else if (source != null && !StringUtils.hasText(source.getProductName()) && vacuumPower != null) {
        power = vacuumPower.forQuote(form, source, context.getPricingMonth());
      }
      resolved.vacuumQuery = power;
    }
    return resolved;
  }

  private CostSourceContext resolveCostSourceContext(
      OaForm form,
      List<OaFormItem> formItems,
      String productCode,
      CostRunContext context,
      String materialOrganizationCode) {
    // 成本核算年度按核算执行时间取，不按 OA 申请日期取。
    Integer costYear = resolveCostYear(context);
    String businessUnitType = null;
    String productName = null;
    String productModel = null;
    if (formItems != null) {
      for (OaFormItem item : formItems) {
        if (item == null) {
          continue;
        }
        if (StringUtils.hasText(productCode)
            && StringUtils.hasText(item.getMaterialNo())
            && !productCode.trim().equals(item.getMaterialNo().trim())) {
          continue;
        }
        if (businessUnitType == null) {
          businessUnitType = trimToNull(item.getBusinessUnitType());
        }
        if (productName == null) {
          productName = trimToNull(item.getProductName());
        }
        if (productModel == null) productModel = trimToNull(item.getSunlModel());
        if (businessUnitType != null && productName != null && productModel != null) {
          break;
        }
      }
    }
    if (businessUnitType == null && form != null) {
      businessUnitType = trimToNull(form.getBusinessUnitType());
    }
    String accountingPeriodMonth = null;
    String sourceSystem = null;
    String sourceCompany = null;
    String sourceBusinessDivision = null;
    String applicantDept = null;
    String applicantOffice = null;
    String expenseProductCategory = null;
    ThreeExpenseMatchContext threeExpenseMatchContext = buildThreeExpenseMatchContext(form, costYear);
    if (form != null) {
      accountingPeriodMonth = trimToNull(form.getAccountingPeriodMonth());
      if (accountingPeriodMonth == null && form.getApplyDate() != null) {
        accountingPeriodMonth = ACCOUNTING_MONTH_FORMATTER.format(form.getApplyDate());
      }
      sourceSystem = trimToNull(form.getSourceSystem());
      sourceCompany = trimToNull(form.getSourceCompany());
      sourceBusinessDivision = trimToNull(form.getSourceBusinessDivision());
      applicantDept = trimToNull(form.getApplicantDept());
      applicantOffice = trimToNull(form.getApplicantOffice());
      expenseProductCategory = trimToNull(form.getExpenseProductCategory());
    }
    var resolved = new CostSourceContext(
        costYear,
        normalizeBusinessUnit(businessUnitType),
        materialOrganizationCode,
        accountingPeriodMonth,
        sourceSystem,
        sourceCompany,
        sourceBusinessDivision,
        applicantDept,
        applicantOffice,
        expenseProductCategory,
        threeExpenseMatchContext,
        productModel,
        resolveAuxPricingMonth(context),
        context == null ? null : context.getEffectiveTechnicalData());
    if (context != null) {
      if (quoteItemOem != null && context.getOaFormItemId() != null) {
        resolved.oemOption = quoteItemOem.forItem(context.getOaFormItemId());
        if (resolved.oemOption.enabled()) {
          if (formItems == null || formItems.size() != 1) throw new IllegalStateException("无法确认 OEM 费用率对应的报价行");
          resolved.oemSelection = new CostRunFeeQuery.CompressorOemSelection(context.getOaFormItemId(), resolved.businessUnitType);
          resolved.compressorRate = context.getPreparedInputs() == null
              ? quoteItemOem.compressorRate(form, formItems.getFirst(), productCode)
              : context.getPreparedInputs().fees().one(resolved.oemSelection, OemCompressorRates.Rate.class);
          resolved.compressorPurchase = CostRunContext.SCENE_QUOTE.equals(context.getScene())
              && quoteItemOem.usesCompressorPurchase(context.getOaFormItemId(), context.getPricingMonth(), productCode);
        }
      }
      if (context.getPreparedInputs() != null) resolved.cmsProduct = context.getCmsProductCode();
      else if (!resolved.compressorPurchase && materialOrganizationCode != null
          && ProductPropertyCoefficients.isModelOnly(productCode,productModel) && cmsProducts != null)
        resolved.cmsProduct = cmsProducts.inspect(context.getOaFormItemId(),context.getPricingMonth(),
            materialOrganizationCode, productCode,productModel).requireResolved();
      resolved.propertyItemId = context.getOaFormItemId();
      resolved.requireProductProperty = CostRunContext.SCENE_QUOTE.equals(context.getScene());
    }
    return resolved;
  }

  ThreeExpenseMatchContext buildThreeExpenseMatchContext(OaForm form) {
    return buildThreeExpenseMatchContext(form, currentCostYear());
  }

  ThreeExpenseMatchContext buildThreeExpenseMatchContext(OaForm form, Integer costYear) {
    // 三项费用按成本核算当天年份取，不按 OA 申请日期。
    Integer periodYear = costYear == null ? currentCostYear() : costYear;
    if (form == null) {
      return new ThreeExpenseMatchContext(
          periodYear, null, null, null, null, null, null, null, null, null, "OA 表头为空");
    }
    String oaNo = trimToNull(form.getOaNo());
    String processCode = trimToNull(form.getProcessCode());
    String businessUnitType = normalizeBusinessUnit(form.getBusinessUnitType());
    String productCategory = resolveThreeExpenseProductCategory(
        processCode,
        oaNo,
        form.getApplicantUnit(),
        form.getExpenseProductCategory(),
        businessUnitType);
    // 不同 OA 单据字段名不同：FI-SC-020/FI-SC-006 取“事业部”，FI-SC-005 取“产品事业部”，家用取“所属事业部”；入库后统一落在 sourceBusinessDivision。
    String sourceDivision = trimToNull(OaCostingDivision.resolve(form, oaFormMapper));
    String productLine = resolveThreeExpenseProductLine(processCode, sourceDivision);
    String sourceDepartment = trimToNull(form.getApplicantDept());
    String sourceOffice = normalizeOfficeForThreeExpense(form.getApplicantOffice());
    String commercialOverseasFlag = null;
    String homeApplianceSalesModeFlag = null;
    String matchedDepartment = null;
    String specialApplicantDepartment = resolveThreeExpenseSpecialApplicantDepartment(
        productCategory, productLine, sourceDivision, sourceDepartment);
    String departmentMatchBase = StringUtils.hasText(sourceOffice) ? sourceOffice : sourceDepartment;
    if (StringUtils.hasText(departmentMatchBase) && StringUtils.hasText(productCategory)) {
      boolean flag = yesFlag(form.getOverseasSalesMode());
      if ("商用直销产品".equals(productCategory)) {
        commercialOverseasFlag = flag ? "是" : "否";
        matchedDepartment = departmentMatchBase + (flag ? "-海外" : "-直销");
      } else {
        homeApplianceSalesModeFlag = flag ? "是" : "否";
        matchedDepartment = departmentMatchBase + (flag ? "-代销" : "-直销");
      }
    }
    String missingReason = null;
    if (!StringUtils.hasText(productCategory)) {
      missingReason = "缺少流程编号或业务单元，无法推导产品口径";
    } else if (!StringUtils.hasText(productLine)) {
      missingReason = "缺少事业部字段，无法推导产线";
    } else if (!StringUtils.hasText(departmentMatchBase)) {
      missingReason = "缺少申请部门或申请处室，无法拼接匹配部门";
    }
    return new ThreeExpenseMatchContext(
        periodYear,
        oaNo,
        productCategory,
        productLine,
        sourceDepartment,
        sourceOffice,
        commercialOverseasFlag,
        homeApplianceSalesModeFlag,
        matchedDepartment,
        specialApplicantDepartment,
        missingReason);
  }

  private String resolveThreeExpenseProductCategory(
      String processCode,
      String oaNo,
      String applicantUnit,
      String configuredProductCategory,
      String businessUnitType) {
    String process = StringUtils.hasText(processCode) ? processCode : oaNo;
    if (StringUtils.hasText(process)) {
      String normalizedProcess = process.trim().toUpperCase();
      if (normalizedProcess.startsWith("FI-SC")) {
        return "商用直销产品";
      }
      if (normalizedProcess.startsWith("FI-SR")) {
        return "家代商代销产品";
      }
    }
    if ("商用直销产品".equals(configuredProductCategory)
        || "家代商代销产品".equals(configuredProductCategory)) {
      return configuredProductCategory;
    }
    if (StringUtils.hasText(applicantUnit)) {
      String unit = applicantUnit.trim();
      if (unit.contains("商用制冷")) {
        return "商用直销产品";
      }
      if (unit.contains("家用制冷")) {
        return "家代商代销产品";
      }
    }
    if ("HOUSEHOLD".equals(businessUnitType)) {
      return "家代商代销产品";
    }
    if ("COMMERCIAL".equals(businessUnitType)) {
      return "商用直销产品";
    }
    return null;
  }

  private String resolveThreeExpenseSpecialApplicantDepartment(
      String productCategory,
      String productLine,
      String sourceDivision,
      String sourceDepartment) {
    if ("商用直销产品".equals(productCategory)
        && "国内产线".equals(productLine)
        && StringUtils.hasText(sourceDivision)
        && sourceDivision.contains("板换事业部")
        && sourceDivision.contains("直销产品")
        && StringUtils.hasText(sourceDepartment)
        && sourceDepartment.contains("板换科技")) {
      return THREE_EXPENSE_PLATE_SPECIAL_DEPARTMENT;
    }
    return null;
  }

  private String resolveThreeExpenseProductLine(String process, String division) {
    if (!StringUtils.hasText(division)) {
      return OaCostingDivision.domesticWhenMissing(process) ? "国内产线" : null;
    }
    String text = division.trim();
    if (text.contains("越南")) {
      return "越南事业部";
    }
    if (text.contains("墨西哥")) {
      return "墨西哥产线";
    }
    return "国内产线";
  }

  private String normalizeOfficeForThreeExpense(String office) {
    String value = trimToNull(office);
    return "/".equals(value) ? "" : value;
  }

  private String normalizeDepartmentForThreeExpense(String department) {
    String value = trimToNull(department);
    if (value == null) {
      return null;
    }
    return value.replaceFirst("[（(](直销|海外|代销)[）)]$", "-$1");
  }

  private boolean yesFlag(String value) {
    if (!StringUtils.hasText(value)) {
      return false;
    }
    String text = value.trim();
    return "是".equals(text)
        || "Y".equalsIgnoreCase(text)
        || "YES".equalsIgnoreCase(text)
        || "TRUE".equalsIgnoreCase(text)
        || "1".equals(text);
  }

  int currentCostYear() {
    return Year.now().getValue();
  }

  private String resolveAuxPricingMonth(CostRunContext context) {
    return context != null && StringUtils.hasText(context.getPricingMonth())
        ? java.time.YearMonth.parse(context.getPricingMonth().trim()).toString()
        : java.time.YearMonth.now(CostPricingPeriodUtils.BUSINESS_ZONE).toString();
  }

  private Integer resolveCostYear(CostRunContext context) {
    if (context != null && StringUtils.hasText(context.getPricingMonth())) {
      String pricingMonth = context.getPricingMonth().trim();
      if (pricingMonth.length() >= 4) {
        try {
          return Integer.parseInt(pricingMonth.substring(0, 4));
        } catch (NumberFormatException ignored) {
          // malformed legacy context falls back to runtime year
        }
      }
    }
    return currentCostYear();
  }

  private DepartmentFeeResult calculateDepartmentFees(
      String finishedProductCode, BigDecimal laborTotal, CostSourceContext costSourceContext) {
    if (laborTotal == null) {
      var missing = new DepartmentSubjectAmount(null, null, null, "无人工数据，无法计算部门经费");
      return new DepartmentFeeResult(missing, missing, missing, missing);
    }

    String businessUnitType =
        costSourceContext == null ? "" : normalizeBusinessUnit(costSourceContext.businessUnitType);
    Integer rateYear =
        costSourceContext == null || costSourceContext.costYear == null
            ? null
            : costSourceContext.costYear;

    // 免收时不依赖这两个科目的费率，水电和其他部门经费仍使用原工资基数。
    boolean excluded = costSourceContext != null && costSourceContext.oemOption.excludesToolingOverhaul();
    var overhaul = excluded ? DepartmentSubjectAmount.excludedByOem(costSourceContext.propertyItemId)
        : calculateDepartmentSubjectAmount(finishedProductCode, rateYear, businessUnitType,
            costSourceContext, DEPARTMENT_SUBJECT_OVERHAUL, laborTotal);
    var tooling = excluded ? overhaul
        : calculateDepartmentSubjectAmount(finishedProductCode, rateYear, businessUnitType,
            costSourceContext, DEPARTMENT_SUBJECT_TOOLING, laborTotal);
    DepartmentSubjectAmount water =
        calculateDepartmentSubjectAmount(
            finishedProductCode,
            rateYear,
            businessUnitType,
            costSourceContext,
            DEPARTMENT_SUBJECT_WATER,
            laborTotal);
    DepartmentSubjectAmount other =
        calculateDepartmentSubjectAmount(
            finishedProductCode,
            rateYear,
            businessUnitType,
            costSourceContext,
            DEPARTMENT_SUBJECT_OTHER,
            laborTotal);

    return new DepartmentFeeResult(overhaul, tooling, water, other);
  }

  private CostRunCostItemDto buildDepartmentItem(
      String code, String name, DepartmentSubjectAmount subject) {
    var item = buildItem(code, name, subject.baseAmount(), subject.rate(), subject.amount(), subject.remark());
    if (subject.excludedItemId() != null) {
      item.setSourceTable(QuoteItemOem.SOURCE_TABLE);
      item.setSourceId(subject.excludedItemId());
    }
    item.setComposition(subject.composition());
    return item;
  }

  private DepartmentSubjectAmount calculateDepartmentSubjectAmount(
      String finishedProductCode,
      Integer rateYear,
      String businessUnitType,
      CostSourceContext costSourceContext,
      List<String> expenseSubjects,
      BigDecimal laborTotal) {
    DepartmentFundLookup lookup =
        findDepartmentFundRate(
            finishedProductCode, rateYear, businessUnitType, costSourceContext, expenseSubjects);
    DepartmentFundRate rate = lookup.rate();
    if (rate == null) {
      return new DepartmentSubjectAmount(null, null, null, lookup.remark());
    }
    BigDecimal manhourRate = rate.getManhourRate();
    if (!isPositive(manhourRate)) {
      return new DepartmentSubjectAmount(
          null,
          null,
          null,
          "lp_department_fund_rate.manhour_rate 非正数, id=" + rate.getId());
    }
    BigDecimal quoteRatio = rate.getQuoteRatio();
    if (quoteRatio == null) {
      return new DepartmentSubjectAmount(
          null,
          null,
          null,
          "lp_department_fund_rate.quote_ratio 为空, id=" + rate.getId());
    }
    BigDecimal effectiveRate = resolveDepartmentEffectiveRate(rate);
    var department = com.sanhua.marketingcost.service.costing.OrdinaryCostAmounts.department(
        laborTotal, manhourRate, effectiveRate);
    return new DepartmentSubjectAmount(
        department.basis(), effectiveRate, department.amount(), lookup.remark(),
        CmsCostCompositions.department(rate, laborTotal), null);
  }

  static BigDecimal resolveDepartmentEffectiveRate(DepartmentFundRate rate) {
    if (rate == null || rate.getQuoteRatio() == null) {
      return null;
    }
    String calculationMode = rate.getRateCalculationMode();
    if (calculationMode != null
        && DepartmentFundRate.RATE_CALCULATION_MODE_FINAL_QUOTE.equalsIgnoreCase(
            calculationMode.trim())) {
      return rate.getQuoteRatio();
    }
    BigDecimal upliftRatio =
        rate.getUpliftRatio() == null ? BigDecimal.ONE : rate.getUpliftRatio();
    return rate.getQuoteRatio().multiply(upliftRatio);
  }

  private DepartmentFundLookup findDepartmentFundRate(
      String finishedProductCode,
      Integer rateYear,
      String businessUnitType,
      CostSourceContext costSourceContext,
      List<String> expenseSubjects) {
    String code = trimToNull(finishedProductCode);
    if (rateYear == null) {
      return new DepartmentFundLookup(null, "部门经费率未命中：报价时间为空，无法确定年度");
    }
    if (code == null) {
      return new DepartmentFundLookup(null, "部门经费率未命中：报价单产品料号为空");
    }
    MaterialMasterRaw raw = lookupMaterialByCode(code, costSourceContext);
    String productionDivision = trimToNull(raw == null
        ? (costSourceContext == null ? null : costSourceContext.sourceBusinessDivision)
        : raw.getProductionDivision());
    String divisionSource = raw == null ? "OA事业部" : "主档事业部";
    if (productionDivision == null) {
      return new DepartmentFundLookup(
          null, "部门经费率未命中：报价料号 " + code + (raw == null
              ? " 未找到 U9 主档且OA事业部为空" : " 主档 production_division 为空")
              + "，费用科目 " + String.join("/", expenseSubjects));
    }
    for (String subject : expenseSubjects) {
      DepartmentFundRate rate =
          findDepartmentFundRateBySubject(productionDivision, subject, rateYear, businessUnitType, costSourceContext);
      if (rate != null) {
        return new DepartmentFundLookup(rate, raw == null
            ? "成品料号 " + code + " 未找到 U9 主档，按OA事业部 " + productionDivision + " 匹配部门经费"
            : null);
      }
    }
    return new DepartmentFundLookup(
        null,
        "部门经费率未命中：报价料号 "
            + code
            + " " + divisionSource + " "
            + productionDivision
            + "，"
            + rateYear
            + " 年费用科目 "
            + String.join("/", expenseSubjects)
            + " 无配置");
  }

  private DepartmentFundRate findDepartmentFundRateBySubject(
      String businessDivision, String expenseSubject, Integer rateYear, String businessUnitType,
      CostSourceContext context) {
    if (!StringUtils.hasText(businessDivision)
        || !StringUtils.hasText(expenseSubject)
        || rateYear == null) {
      return null;
    }
    if (context != null && context.prepared != null) return context.prepared.fees().one(
        new CostRunFeeQuery.Department(rateYear, businessDivision.trim(), expenseSubject.trim(), businessUnitType),
        DepartmentFundRate.class);
    var query =
        Wrappers.lambdaQuery(DepartmentFundRate.class)
            .eq(DepartmentFundRate::getRateYear, rateYear)
            .eq(DepartmentFundRate::getBusinessDivision, businessDivision.trim())
            .eq(DepartmentFundRate::getExpenseSubject, expenseSubject.trim())
            .eq(
                StringUtils.hasText(businessUnitType),
                DepartmentFundRate::getBusinessUnitType,
                businessUnitType.trim())
            .orderByDesc(DepartmentFundRate::getId)
            .last("LIMIT 1");
    return departmentFundRateMapper.selectOne(query);
  }

  /** 与补录共用公共取率，金额仍由本服务按原有计算基数计算。 */
  private RateLookup findLossRate(String productCode, CostSourceContext context, EffectiveTechnicalDataInput technicalData) {
    if (context == null || !StringUtils.hasText(context.businessUnitType)) return new RateLookup(null, "净损失率缺少业务单元，无法匹配配置");
    var source = context.prepared != null ? context.prepared.netLoss()
        : netLossRates.lookup(productCode, context == null ? null : context.productModel,
        requiredCostSourceMaterialOrganizationCode(context),
        context == null || context.costYear == null ? Year.now().getValue() : context.costYear,
        context == null ? "" : normalizeBusinessUnit(context.businessUnitType));
    var selected = com.sanhua.marketingcost.service.NetLossRateQuery.select(source,
        technicalData == null ? null : technicalData.netLossRate());
    if (!"AVAILABLE".equals(selected.status()) && !"MISSING".equals(selected.status())) {
      throw new IllegalStateException(selected.message());
    }
    String remark = "TECH_SUPPLEMENTAL".equals(selected.sourceType())
        ? "公共净损失率缺失，采用已审批补录版本 " + technicalData.sourceVersionId("NET_LOSS")
        : com.sanhua.marketingcost.service.NetLossRateQuery.BOM_SOURCE_AVAILABLE.equals(source.reasonCode())
            || com.sanhua.marketingcost.service.NetLossRateQuery.MODEL_SOURCE_AVAILABLE.equals(source.reasonCode())
            ? source.message()
            : "AVAILABLE".equals(selected.status()) ? null : selected.message();
    return new RateLookup(selected.rate(), remark);
  }

  private MaterialMasterRaw lookupMaterialByCode(String materialCode, CostSourceContext costSourceContext) {
    if (!StringUtils.hasText(materialCode)) {
      return null;
    }
    List<MaterialMasterRaw> rows =
        selectRawRows(List.of(materialCode.trim()), costSourceContext);
    if (rows == null || rows.isEmpty()) {
      return null;
    }
    return rows.get(0);
  }

  private List<MaterialMasterRaw> selectRawRows(
      List<String> materialCodes, CostSourceContext costSourceContext) {
    String organization = requiredCostSourceMaterialOrganizationCode(costSourceContext);
    if (costSourceContext.prepared != null) {
      var rows = new LinkedHashMap<Long, MaterialMasterRaw>();
      for (String code : materialCodes) {
        for (var row : costSourceContext.prepared.fees().require(
            new CostRunFeeQuery.Material(code, organization), MaterialMasterRaw.class)) rows.put(row.getId(), row);
      }
      return List.copyOf(rows.values());
    }
    return materialMasterRawMapper.selectByLatestBatchAndCodes(materialCodes, null, organization);
  }

  /** 制造费用率：成品料号优先，再按 U9 型号、名称、大类及事业部匹配；成品主档不存在时用 OA 事业部。 */
  private RateLookup findManufactureRate(
      String finishedProductCode, Set<String> costMaterialCodes, CostSourceContext costSourceContext) {
    String finishedCode = trimToNull(finishedProductCode);
    Integer rateYear =
        costSourceContext == null || costSourceContext.costYear == null
            ? Year.now().getValue()
            : costSourceContext.costYear;
    String businessUnitType =
        costSourceContext == null ? "" : normalizeBusinessUnit(costSourceContext.businessUnitType);
    List<String> missReasons = new ArrayList<>();

    if (finishedCode != null) {
      ManufactureRate codeRate =
          findManufactureRateByMatch(
              MANUFACTURE_MATCH_LEVEL_MATERIAL_CODE, finishedCode, rateYear, businessUnitType, costSourceContext);
      RateLookup codeLookup = toManufactureLookup(codeRate);
      if (codeLookup != null) {
        return codeLookup;
      }
      missReasons.add("成品料号 " + finishedCode + " 无料号级配置");
    } else {
      missReasons.add("成品料号为空，无法做料号级和事业部级匹配");
    }

    var original = lookupMaterialByCode(finishedCode, costSourceContext);
    var query = ManufactureRateProduct.query(finishedCode, costSourceContext.productModel,
        costSourceContext.materialOrganizationCode, costSourceContext.sourceBusinessDivision, original);
    var product = ManufactureRateProduct.resolve(finishedCode, original, costSourceContext.sourceBusinessDivision,
        query, key -> costSourceContext.prepared == null
            ? ManufactureRateProduct.read(List.of(key), materialMasterRawMapper).getFirst()
            : costSourceContext.prepared.fees().require(key, MaterialMasterRaw.class));
    var result = matchManufactureMaster(product, costMaterialCodes, costSourceContext, rateYear, businessUnitType, missReasons);
    return product.byModel() ? new RateLookup(result.rate(), joinRemarks(product.source(), result.remark())) : result;
  }

  private RateLookup matchManufactureMaster(ManufactureRateProduct product, Set<String> costMaterialCodes,
      CostSourceContext costSourceContext, Integer rateYear, String businessUnitType, List<String> missReasons) {
    String finishedCode = product.code();
    if (product.byModel()) {
      var byCode = toManufactureLookup(findManufactureRateByMatch(MANUFACTURE_MATCH_LEVEL_MATERIAL_CODE,
          finishedCode, rateYear, businessUnitType, costSourceContext));
      if (byCode != null) return byCode;
    }
    for (String costCodeValue : normalizeCostMaterialCodes(costMaterialCodes, product.quotedCode())) {
      MaterialMasterRaw raw = costCodeValue.equals(product.quotedCode())
          ? product.master() : lookupMaterialByCode(costCodeValue, costSourceContext);
      if (raw == null) {
        missReasons.add("成本料号 " + costCodeValue + " 未找到 U9 主档");
        continue;
      }
      String materialModel = trimToNull(raw.getMaterialModel());
      String division = trimToNull(raw.getProductionDivision());
      if (materialModel != null && division != null) {
        String modelMatchKey =
            ManufactureRateMatchSupport.divisionModelKey(division, materialModel);
        ManufactureRate modelRate =
            findManufactureRateByMatch(
                MANUFACTURE_MATCH_LEVEL_MATERIAL_MODEL,
                modelMatchKey,
                rateYear,
                businessUnitType, costSourceContext);
        RateLookup modelLookup = toManufactureLookup(modelRate);
        if (modelLookup != null) {
          return modelLookup;
        }
        missReasons.add(
            "成本料号 "
                + costCodeValue
                + " 主档事业部/型号 "
                + division
                + "/"
                + materialModel
                + " 无型号级配置");
      } else if (materialModel == null) {
        missReasons.add("成本料号 " + costCodeValue + " 主档 material_model 为空");
      } else {
        missReasons.add("成本料号 " + costCodeValue + " 主档 production_division 为空，无法做型号级匹配");
      }

      String materialName = trimToNull(raw.getMaterialName());
      if (materialName != null && division != null) {
        String matchKey = buildManufactureDivisionProductKey(division, materialName);
        ManufactureRate nameRate =
            findManufactureRateByMatch(
                MANUFACTURE_MATCH_LEVEL_DIVISION_PRODUCT_NAME, matchKey, rateYear, businessUnitType, costSourceContext);
        RateLookup nameLookup = toManufactureLookup(nameRate);
        if (nameLookup != null) {
          return nameLookup;
        }
        missReasons.add(
            "成本料号 " + costCodeValue + " 主档名称/事业部 " + materialName + "/" + division
                + " 无产品名称+事业部配置");
      } else {
        missReasons.add("成本料号 " + costCodeValue + " 主档 material_name 或 production_division 为空");
      }
    }

    if (finishedCode != null) {
      MaterialMasterRaw finishedRaw = product.master();
      String finishedDivision =
          trimToNull(finishedRaw == null ? null : finishedRaw.getProductionDivision());
      String finishedCategory =
          trimToNull(finishedRaw == null ? null : finishedRaw.getProductionCategory());
      String categoryPrefix =
          ManufactureRateMatchSupport.categoryPrefix(finishedCategory);
      if (finishedDivision != null && categoryPrefix != null) {
        String categoryMatchKey =
            ManufactureRateMatchSupport.divisionCategoryKey(
                finishedDivision, categoryPrefix);
        ManufactureRate categoryRate =
            findManufactureRateByMatch(
                MANUFACTURE_MATCH_LEVEL_DIVISION_CATEGORY_PREFIX,
                categoryMatchKey,
                rateYear,
                businessUnitType, costSourceContext);
        RateLookup categoryLookup = toManufactureLookup(categoryRate);
        if (categoryLookup != null) {
          return categoryLookup;
        }
        missReasons.add(
            "成品料号 "
                + finishedCode
                + " 主档事业部/生产分类 "
                + finishedDivision
                + "/"
                + finishedCategory
                + " 无产品大类前缀配置");
      } else if (finishedDivision != null) {
        missReasons.add(
            "成品料号 " + finishedCode + " 主档 production_category 为空或没有字母前缀");
      }
      if (finishedDivision != null) {
        ManufactureRate divisionRate =
            findManufactureRateByMatch(
                MANUFACTURE_MATCH_LEVEL_DIVISION, finishedDivision, rateYear, businessUnitType, costSourceContext);
        RateLookup divisionLookup = toManufactureLookup(divisionRate);
        if (divisionLookup != null) {
          return divisionLookup;
        }
        missReasons.add("成品料号 " + finishedCode + " 主档事业部 " + finishedDivision + " 无事业部级配置");
      } else {
        missReasons.add("成品料号 " + finishedCode + " 未找到 U9 主档事业部");
      }
      if (finishedRaw == null) {
        String oaDivision = trimToNull(
            costSourceContext == null ? null : costSourceContext.sourceBusinessDivision);
        if (oaDivision == null) {
          missReasons.add("OA事业部为空，无法在成品料品档案缺失时匹配事业部费率");
        } else {
          RateLookup oaLookup = toManufactureLookup(findManufactureRateByMatch(
              MANUFACTURE_MATCH_LEVEL_DIVISION, oaDivision, rateYear, businessUnitType, costSourceContext));
          if (oaLookup != null) {
            String source = "成品料号 " + finishedCode + " 未找到 U9 主档，按OA事业部 "
                + oaDivision + " 匹配制造费用率";
            return new RateLookup(oaLookup.rate(), oaLookup.remark() == null
                ? source : source + "；" + oaLookup.remark());
          }
          missReasons.add("OA事业部 " + oaDivision + " 无事业部级配置");
        }
      }
    }

    return new RateLookup(
        null,
        "制造费用率未命中：rateYear="
            + rateYear
            + "，businessUnitType="
            + (StringUtils.hasText(businessUnitType) ? businessUnitType : "空")
            + "；"
            + String.join("；", missReasons));
  }

  private List<String> normalizeCostMaterialCodes(Set<String> costMaterialCodes, String fallbackCode) {
    LinkedHashSet<String> codes = new LinkedHashSet<>();
    if (costMaterialCodes != null) {
      for (String code : costMaterialCodes) {
        String value = trimToNull(code);
        if (value != null) {
          codes.add(value);
        }
      }
    }
    if (codes.isEmpty() && StringUtils.hasText(fallbackCode)) {
      codes.add(fallbackCode.trim());
    }
    return new ArrayList<>(codes);
  }

  private ManufactureRate findManufactureRateByMatch(
      String matchLevel, String matchKey, Integer rateYear, String businessUnitType,
      CostSourceContext context) {
    if (!StringUtils.hasText(matchLevel) || !StringUtils.hasText(matchKey) || rateYear == null) {
      return null;
    }
    if (context != null && context.prepared != null) return context.prepared.fees().one(
        new CostRunFeeQuery.Manufacture(rateYear, matchLevel.trim(), matchKey.trim(), businessUnitType),
        ManufactureRate.class);
    var query =
        Wrappers.lambdaQuery(ManufactureRate.class)
            .eq(ManufactureRate::getRateYear, rateYear)
            .eq(ManufactureRate::getMatchLevel, matchLevel.trim())
            .eq(ManufactureRate::getMatchKey, matchKey.trim())
            .eq(
                StringUtils.hasText(businessUnitType),
                ManufactureRate::getBusinessUnitType,
                businessUnitType.trim())
            .orderByDesc(ManufactureRate::getId)
            .last("LIMIT 1");
    return manufactureRateMapper.selectOne(query);
  }

  private RateLookup toManufactureLookup(ManufactureRate rate) {
    if (rate == null) {
      return null;
    }
    if (rate.getFeeRate() == null) {
      return new RateLookup(null, "lp_manufacture_rate.fee_rate 为空 (id=" + rate.getId() + ")");
    }
    return new RateLookup(rate.getFeeRate(), null);
  }

  private String buildManufactureDivisionProductKey(String division, String productName) {
    return division + MANUFACTURE_MATCH_KEY_SEPARATOR + productName;
  }

  /**
   * T10：查三项费用率，包成 (rate, remark)；MGMT/SALES/FIN 三项共用同一 remark。
   * 缺率时 rate=null；命中正常时 remark=null。
   */
  private ThreeExpenseLookup findThreeExpenseRate(CostSourceContext context) {
    if (context == null) {
      return new ThreeExpenseLookup(null, "三项费用未命中：报价单核算维度上下文为空");
    }
    ThreeExpenseMatchContext match = context.threeExpenseMatchContext;
    if (match == null) {
      return new ThreeExpenseLookup(null, "三项费用未命中：三项费用匹配上下文为空");
    }
    if (StringUtils.hasText(match.missingReason)) {
      return new ThreeExpenseLookup(null, "三项费用未命中：" + match.missingReason);
    }
    String businessUnitType =
        StringUtils.hasText(context.businessUnitType)
            ? context.businessUnitType
            : ("家代商代销产品".equals(match.productCategory) ? "HOUSEHOLD" : "COMMERCIAL");
    if (!StringUtils.hasText(businessUnitType)) {
      return new ThreeExpenseLookup(null, "三项费用未命中：businessUnitType 缺失");
    }
    ThreeExpenseRate matched;
    if (context.prepared != null) {
      matched = context.prepared.fees().one(match.selection(businessUnitType), ThreeExpenseRate.class);
    } else {
      List<ThreeExpenseRate> candidates = threeExpenseRateMapper.selectList(
            Wrappers.lambdaQuery(ThreeExpenseRate.class)
                .eq(ThreeExpenseRate::getBusinessUnitType, businessUnitType)
                .eq(ThreeExpenseRate::getPeriodYear, match.periodYear)
                .eq(ThreeExpenseRate::getProductCategory, match.productCategory)
                .eq(ThreeExpenseRate::getProductLine, match.productLine)
                .orderByDesc(ThreeExpenseRate::getId));
      matched = candidates == null ? null : matchThreeExpenseRateCandidate(match, candidates);
    }
    if (matched != null) {
      return new ThreeExpenseLookup(matched, null);
    }
    return new ThreeExpenseLookup(null, threeExpenseMissRemark(match));
  }

  ThreeExpenseRate matchThreeExpenseRateCandidate(
      ThreeExpenseMatchContext match, List<ThreeExpenseRate> candidates) {
    // 板换原锦直销是财务配置中的独立特殊行，优先级高于通用营销处室。
    if (StringUtils.hasText(match.specialApplicantDepartment)) {
      for (ThreeExpenseRate candidate : candidates) {
        if (!StringUtils.hasText(normalizeOfficeForThreeExpense(candidate.getApplicantOffice()))
            && match.specialApplicantDepartment.equals(
                normalizeDepartmentForThreeExpense(candidate.getApplicantDepartment()))) {
          return candidate;
        }
      }
    }
    // 处室有具体值时按处室+销售模式精确匹配，避免同一事务所的直销/代销配置串行。
    if (StringUtils.hasText(match.sourceOffice)) {
      ThreeExpenseRate officeMatched =
          matchThreeExpenseOfficeCandidate(match, candidates, match.sourceOffice);
      if (officeMatched != null) {
        return officeMatched;
      }
    }
    // 旧 FI-SR 单据把“事务所”落在申请部门、申请处室为空；仅对“某某事务所”兼容，
    // 并继续校验直销/代销，优先于历史“泰国事务所-直销”这类旧部门配置。
    String legacyOffice = resolveLegacyThreeExpenseOffice(match);
    if (StringUtils.hasText(legacyOffice)) {
      ThreeExpenseRate officeMatched =
          matchThreeExpenseOfficeCandidate(match, candidates, legacyOffice);
      if (officeMatched != null) {
        return officeMatched;
      }
    }
    for (ThreeExpenseRate candidate : candidates) {
      if (!StringUtils.hasText(normalizeOfficeForThreeExpense(candidate.getApplicantOffice()))
          && StringUtils.hasText(match.matchedDepartment)
          && match.matchedDepartment.equals(
              normalizeDepartmentForThreeExpense(candidate.getApplicantDepartment()))) {
        return candidate;
      }
    }
    // 营业一部～五部、家电营业部等公共费率没有模式后缀；后缀行不存在时才兜底。
    String departmentMatchBase = StringUtils.hasText(match.sourceOffice)
        ? match.sourceOffice
        : match.sourceDepartment;
    if (StringUtils.hasText(departmentMatchBase)) {
      for (ThreeExpenseRate candidate : candidates) {
        if (!StringUtils.hasText(normalizeOfficeForThreeExpense(candidate.getApplicantOffice()))
            && departmentMatchBase.equals(
                normalizeDepartmentForThreeExpense(candidate.getApplicantDepartment()))) {
          return candidate;
        }
      }
    }
    return null;
  }

  private ThreeExpenseRate matchThreeExpenseOfficeCandidate(
      ThreeExpenseMatchContext match,
      List<ThreeExpenseRate> candidates,
      String sourceOffice) {
    String expectedModeSuffix = expectedThreeExpenseModeSuffix(match);
    ThreeExpenseRate modeNeutralCandidate = null;
    for (ThreeExpenseRate candidate : candidates) {
      String candidateOffice = normalizeOfficeForThreeExpense(candidate.getApplicantOffice());
      if (!StringUtils.hasText(candidateOffice) || !sourceOffice.equals(candidateOffice)) {
        continue;
      }
      String candidateDepartment =
          normalizeDepartmentForThreeExpense(candidate.getApplicantDepartment());
      if (!StringUtils.hasText(expectedModeSuffix)
          || (StringUtils.hasText(candidateDepartment)
              && candidateDepartment.endsWith(expectedModeSuffix))) {
        return candidate;
      }
      if (!hasThreeExpenseModeSuffix(candidateDepartment) && modeNeutralCandidate == null) {
        modeNeutralCandidate = candidate;
      }
    }
    return modeNeutralCandidate;
  }

  private String resolveLegacyThreeExpenseOffice(ThreeExpenseMatchContext match) {
    if (match == null
        || !"家代商代销产品".equals(match.productCategory)
        || StringUtils.hasText(match.sourceOffice)
        || !StringUtils.hasText(match.sourceDepartment)) {
      return null;
    }
    String department = match.sourceDepartment.trim();
    return department.endsWith("事务所") ? department : null;
  }

  private String expectedThreeExpenseModeSuffix(ThreeExpenseMatchContext match) {
    if (match == null) {
      return null;
    }
    if ("商用直销产品".equals(match.productCategory)) {
      return "是".equals(match.commercialOverseasFlag) ? "-海外" : "-直销";
    }
    if ("家代商代销产品".equals(match.productCategory)) {
      return "是".equals(match.homeApplianceSalesModeFlag) ? "-代销" : "-直销";
    }
    return null;
  }

  private boolean hasThreeExpenseModeSuffix(String department) {
    return StringUtils.hasText(department)
        && (department.endsWith("-直销")
            || department.endsWith("-代销")
            || department.endsWith("-海外"));
  }

  private String threeExpenseMissRemark(ThreeExpenseMatchContext match) {
    // 未命中 remark 保留完整上下文，便于排查是年度、标题维度、处室还是部门后缀导致未命中。
    return "三项费用未命中：periodYear="
        + match.periodYear
        + "，oaNo="
        + valueOrEmpty(match.oaNo)
        + "，productCategory="
        + valueOrEmpty(match.productCategory)
        + "，productLine="
        + valueOrEmpty(match.productLine)
        + "，sourceDepartment="
        + valueOrEmpty(match.sourceDepartment)
        + "，sourceOffice="
        + valueOrEmpty(match.sourceOffice)
        + "，commercialOverseasFlag="
        + valueOrEmpty(match.commercialOverseasFlag)
        + "，homeApplianceSalesModeFlag="
        + valueOrEmpty(match.homeApplianceSalesModeFlag)
        + "，matchedDepartment="
        + valueOrEmpty(match.matchedDepartment)
        + "，specialApplicantDepartment="
        + valueOrEmpty(match.specialApplicantDepartment);
  }

  private String firstMissingDimension(CostSourceContext context) {
    if (!StringUtils.hasText(context.businessUnitType)) {
      return "businessUnitType";
    }
    if (!StringUtils.hasText(context.accountingPeriodMonth)) {
      return "accountingPeriodMonth";
    }
    if (!StringUtils.hasText(context.sourceCompany)) {
      return "sourceCompany";
    }
    if (!StringUtils.hasText(context.sourceBusinessDivision)) {
      return "sourceBusinessDivision";
    }
    if (!StringUtils.hasText(context.applicantDept)) {
      return "applicantDept";
    }
    if (!StringUtils.hasText(context.applicantOffice)) {
      return "applicantOffice";
    }
    return null;
  }

  private DimensionLookup resolveThreeExpenseDimension(
      CostSourceContext context, String dimensionType, String sourceValue, String label) {
    String sourceSystem =
        StringUtils.hasText(context.sourceSystem) ? context.sourceSystem : THREE_EXPENSE_SOURCE_SYSTEM_OA;
    ThreeExpenseDimensionMapping mapping =
        cacheLookup.findThreeExpenseDimensionMapping(
            context.businessUnitType, dimensionType, sourceSystem, sourceValue);
    if (mapping == null || !StringUtils.hasText(mapping.getStandardValue())) {
      return new DimensionLookup(
          null,
          "三项费用未命中："
              + dimensionType
              + " 未配置映射，sourceValue="
              + sourceValue
              + "，sourceSystem="
              + sourceSystem
              + "，businessUnitType="
              + context.businessUnitType);
    }
    return new DimensionLookup(mapping.getStandardValue().trim(), null);
  }

  /** T10：单事业部 → rate 元组；多事业部场景 rate=null+remark 由调用侧组装。 */
  private record RateLookup(BigDecimal rate, String remark) {}

  /** T10：三项费用率元组，命中时 rate 为整行 ThreeExpenseRate，缺时 null+remark。 */
  private record ThreeExpenseLookup(ThreeExpenseRate rate, String remark) {}

  private record DimensionLookup(String standardValue, String missingRemark) {}

  private void saveCostRunItems(
      String oaNo, String productCode, List<CostRunCostItemDto> items, List<String> costCodes) {
    if (!StringUtils.hasText(oaNo)
        || !StringUtils.hasText(productCode)
        || items == null) {
      return;
    }
    costRunCostItemMapper.delete(
        Wrappers.lambdaQuery(CostRunCostItem.class)
            .eq(CostRunCostItem::getOaNo, oaNo)
            .eq(CostRunCostItem::getProductCode, productCode));
    if (items.isEmpty()) {
      return;
    }
    List<CostRunCostItem> entities = new ArrayList<>(items.size());
    int lineNo = 1;
    for (CostRunCostItemDto item : items) {
      CostRunCostItem entity = new CostRunCostItem();
      entity.setOaNo(oaNo);
      entity.setProductCode(productCode);
      entity.setLineNo(lineNo++);
      entity.setCostCode(item.getCostCode());
      entity.setCostName(item.getCostName());
      entity.setBaseAmount(item.getBaseAmount());
      entity.setRate(item.getRate());
      entity.setAmount(item.getAmount());
      entity.setSourceTable(item.getSourceTable());
      entity.setSourceId(item.getSourceId());
      // T10：把缺率说明落库，便于复算 / 对账时直接看历史
      entity.setRemark(item.getRemark());
      // T24：未显式标 category 时默认 EXPENSE（传统费用项），buildBucketItems 写入时会主动标 BOM_BUCKET
      entity.setCategory(
          StringUtils.hasText(item.getCategory()) ? item.getCategory() : CostItemCategory.EXPENSE);
      entities.add(entity);
    }
    batchInsert(entities);
  }

  private void batchInsert(List<CostRunCostItem> entities) {
    if (entities.isEmpty()) {
      return;
    }
    for (CostRunCostItem entity : entities) {
      costRunCostItemMapper.insert(entity);
    }
  }

  private void appendTechnicalProductFees(
      List<CostRunCostItemDto> items, EffectiveTechnicalDataInput technicalData) {
    var fees = technicalData == null ? null : technicalData.productFees();
    if (fees == null) return;
    if (!"CNY".equals(fees.currency())) {
      throw new IllegalArgumentException("产品单件费用必须以人民币元/件计入成本");
    }
    for (var code : com.sanhua.marketingcost.dto.costing.ProductFeeCode.values()) {
      BigDecimal amount = switch (code) {
        case MOULD -> fees.unitMouldFee();
        case CERTIFICATION -> fees.unitCertificationFee();
        case DEPRECIATION -> fees.unitDepreciationFee();
        case TOOLING -> fees.unitToolingFee();
      };
      var state = com.sanhua.marketingcost.service.costing.ProductFeeContract.state(
          amount, fees.encodingVersion());
      if (amount == null) continue;
      String feeModule = technicalData.productFeeSourceModule();
      Long versionId = technicalData.sourceVersionId(feeModule);
      String source = technicalSourceRemark(technicalData, feeModule);
      items.add(buildItem(code.costCode(), code.displayName(), null, null,
          amount.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP),
          source + "；" + com.sanhua.marketingcost.service.costing.ProductFeeContract.POLICY_VERSION
              + "；" + state + "；单件金额直接计入，不按数量或属性系数分摊",
          "lp_quote_tech_data_version", versionId));
    }
  }

  private List<CostRunCostItemDto> buildOtherExpenseItems(String productCode, CostSourceContext context) {
    if (!StringUtils.hasText(productCode)) {
      return Collections.emptyList();
    }
    // T19：走 cached lookup
    List<OtherExpenseRate> rates = context != null && context.prepared != null
        ? context.prepared.fees().require(new CostRunFeeQuery.OtherExpense(productCode.trim()), OtherExpenseRate.class)
        : cacheLookup.findOtherExpenseRates(productCode);
    if (rates == null || rates.isEmpty()) {
      return Collections.emptyList();
    }
    List<CostRunCostItemDto> items = new ArrayList<>();
    int fallbackIndex = 1;
    for (OtherExpenseRate rate : rates) {
      String expenseType = trimToNull(rate.getExpenseType());
      if (isFreightExpenseType(expenseType)
          || Set.of("模具费", "认证费", "折旧费", "工装费", "工装夹具费").contains(
              expenseType == null ? "" : expenseType)) {
        continue;
      }
      String codeSuffix =
          rate.getId() == null ? ("TMP" + fallbackIndex++) : String.valueOf(rate.getId());
      String code = OTHER_EXP_PREFIX + codeSuffix;
      // T10：行级 expense_amount 为空 → 仍出条目但带 remark，让前端能区分"该料号无此项"vs"配置缺金额"
      String otherRemark =
          rate.getExpenseAmount() == null
              ? "lp_other_expense_rate.expense_amount 为空 (id=" + rate.getId() + ")"
              : null;
      items.add(
          buildItem(
              code,
              expenseType == null ? "其他费用" : expenseType,
              null,
              null,
              rate.getExpenseAmount(),
              otherRemark));
    }
    return items;
  }

  private boolean isFreightExpenseType(String expenseType) {
    return expenseType != null
        && (expenseType.contains("运费")
            || expenseType.contains("运输费")
            || "freight".equalsIgnoreCase(expenseType));
  }

  List<CostRunCostItemDto> buildAuxItems(
      Set<String> materialCodes, String pricingMonth, String businessUnitType) {
    return buildAuxItems(materialCodes, new CostSourceContext(java.time.YearMonth.parse(pricingMonth).getYear(),
        normalizeBusinessUnit(businessUnitType), null, pricingMonth, null));
  }

  private List<CostRunCostItemDto> buildAuxItems(
      Set<String> materialCodes, CostSourceContext costSourceContext) {
    if (materialCodes == null || materialCodes.isEmpty()) {
      return Collections.emptyList();
    }
    if (costSourceContext == null || costSourceContext.costYear == null) {
      return Collections.emptyList();
    }
    List<AuxCostItemDto> auxSubjects = new ArrayList<>();
    List<AuxCostItemDto> cmsItems = costSourceContext.prepared != null
        ? costSourceContext.prepared.auxiliary() : auxCostItemMapper.selectEffectiveAuxCostItems(
            costSourceContext.costYear, materialCodes, costSourceContext.businessUnitType, costSourceContext.pricingMonth);
    if (cmsItems != null) {
      SinteredBaseSurfaceCosts.apply(cmsItems, costSourceContext.businessUnitType,
          auxCostItemMapper, cmsCompositionReader, costSourceContext.surfaceBom);
      for (AuxCostItemDto cmsItem : cmsItems) {
        if(cmsShapeAdjustment!=null && !costSourceContext.shapeChanges.isEmpty())
          cmsItem=cmsShapeAdjustment.auxiliary(cmsItem,costSourceContext.businessUnitType,costSourceContext.shapeChanges);
        if (isExcludedAuxSubject(cmsItem)) {
          continue;
        }
        auxSubjects.add(cmsItem);
      }
    }
    if (auxSubjects.isEmpty()) {
      return Collections.emptyList();
    }
    auxSubjects.sort(
        Comparator.comparing(
                (AuxCostItemDto subject) ->
                    subject.getDisplayOrder() == null ? Integer.MAX_VALUE : subject.getDisplayOrder())
            .thenComparing(
                subject -> {
                  String code = trimToNull(subject.getAuxSubjectCode());
                  return code == null ? "" : code;
                }));
    List<CostRunCostItemDto> items = new ArrayList<>();
    for (AuxCostItemDto subject : auxSubjects) {
      String code = trimToNull(subject.getAuxSubjectCode());
      String name = trimToNull(subject.getAuxSubjectName());
      BigDecimal unitPrice = subject.getUnitPrice();
      BigDecimal floatRate = subject.getFloatRate();
      if (code == null || name == null) {
        continue;
      }
      String amountCalcMode = trimToNull(subject.getAmountCalcMode());
      BigDecimal rateForDisplay = floatRate;
      BigDecimal amount = BigDecimal.ZERO;
      if (AUX_AMOUNT_MODE_DIRECT.equalsIgnoreCase(amountCalcMode)) {
        BigDecimal baseAmount =
            unitPrice == null ? BigDecimal.ZERO : unitPrice.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
        if (isCmsEffectiveAuxSubject(subject)) {
          BigDecimal upliftRate = ruleDecimal(
              CostBusinessRuleProvider.CMS_AUX_UPLIFT_RATE,
              costSourceContext,
              DEFAULT_CMS_AUX_UPLIFT_RATE);
          amount = baseAmount.multiply(upliftRate).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
          rateForDisplay = upliftRate;
        } else {
          amount = baseAmount;
          rateForDisplay = null;
        }
      } else if (unitPrice != null && floatRate != null) {
        amount = unitPrice.multiply(floatRate).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
      }
      var item=buildItem(AUX_PREFIX + code, name, unitPrice, rateForDisplay, amount);
      if(subject.getExclusionEvidence()!=null)item.setRemark(subject.getExclusionEvidence());
      if (isCmsEffectiveAuxSubject(subject)) item.setComposition(CmsCostCompositions.auxiliary(subject));
      items.add(item);
    }
    return items;
  }

  private List<CostRunCostItemDto> buildTechnicalAuxItems(
      EffectiveTechnicalDataInput technicalData) {
    Map<String, List<EffectiveTechnicalDataInput.AuxiliaryLine>> bySubject = new LinkedHashMap<>();
    for (var line : technicalData.auxiliaryItems()) {
      String subject = trimToNull(line.subjectCode());
      // 旧有效版本允许逐明细无科目；新上传资料在生效读边界必须完成财务归类。
      String key = subject == null ? "LINE_" + line.lineNo() : subject;
      bySubject.computeIfAbsent(key, ignored -> new ArrayList<>()).add(line);
    }
    List<CostRunCostItemDto> items = new ArrayList<>();
    for (var entry : bySubject.entrySet()) {
      var lines = entry.getValue();
      var first = lines.getFirst();
      BigDecimal amount = lines.stream().map(EffectiveTechnicalDataInput.AuxiliaryLine::amount)
          .reduce(BigDecimal.ZERO, BigDecimal::add).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
      String evidence = lines.stream().map(line -> line.id() + "=" + line.amount()).collect(java.util.stream.Collectors.joining(","));
      items.add(buildItem("AUX_TECH_" + entry.getKey(),
          firstText(first.subjectName(), first.name(), "技术辅料"), amount, null, amount,
          technicalSourceRemark(technicalData, "AUXILIARY") + "；按科目编码汇总=" + entry.getKey() + "；审批明细金额=" + evidence,
          lines.size() == 1 ? "lp_quote_tech_aux_item" : "lp_quote_tech_data_version",
          lines.size() == 1 ? first.id() : technicalData.sourceVersionId("AUXILIARY")));
    }
    // 炉焊属于技术补录辅料。公共辅料已覆盖时不走本分支，历史快照也不能重复计费。
    if (technicalData.furnace() != null) items.add(furnaceFee(technicalData));
    return items;
  }

  private CostRunCostItemDto furnaceFee(EffectiveTechnicalDataInput technical) {
    var furnace = technical.furnace();
    var amount = new BigDecimal(furnace.total()).setScale(AMOUNT_SCALE, RoundingMode.HALF_UP);
    String module = technical.moduleSources().stream().anyMatch(source -> "FURNACE".equals(source.moduleType()))
        ? "FURNACE" : "AUXILIARY";
    var fee = buildItem(FurnaceCostSheet.COST_CODE, FurnaceCostSheet.COST_NAME, amount, null, amount,
        technicalSourceRemark(technical, module) + "；" + furnace.note(),
        "lp_quote_tech_data_version", technical.sourceVersionId(module));
    fee.setComposition(furnace.composition());
    return fee;
  }

  private BigDecimal ruleDecimal(
      String ruleCode, CostSourceContext context, BigDecimal fallbackValue) {
    if (context != null && context.prepared != null) {
      String unit = StringUtils.hasText(context.businessUnitType) ? context.businessUnitType.trim() : "*";
      var configured = context.prepared.fees().one(new CostRunFeeQuery.Rule(ruleCode.trim(),
          context.prepared.ruleMonth(), unit), com.sanhua.marketingcost.service.costing.CostRunFeeSources.RuleFact.class);
      return configured == null || configured.decimalValue() == null ? fallbackValue : configured.decimalValue();
    }
    return businessRuleProvider.decimalValue(
        ruleCode,
        context == null ? null : context.accountingPeriodMonth,
        context == null ? null : context.businessUnitType,
        fallbackValue);
  }

  private LaborCostResult buildLaborCostResult(
      String productCode, Set<String> materialCodes, CostSourceContext costSourceContext) {
    LaborCostResult result = new LaborCostResult();
    Map<String, CmsCostSourceEffective> effectiveByTypeAndParent =
        loadSalaryEffectiveSources(materialCodes, costSourceContext);

    var correction = financeWages == null || costSourceContext.costYear == null ? null
        : financeWages.latestCorrection(productCode, costSourceContext.costYear, costSourceContext.businessUnitType);
    for (String materialCode : materialCodes) {
      CmsCostSourceEffective directEffective =
          effectiveByTypeAndParent.get(effectiveKey(CMS_SOURCE_TYPE_SALARY_DIRECT, materialCode));
      CmsCostSourceEffective indirectEffective =
          effectiveByTypeAndParent.get(effectiveKey(CMS_SOURCE_TYPE_SALARY_INDIRECT, materialCode));
      boolean corrected = productCode.equals(materialCode) && correction != null && correction.active()
          && (directEffective == null || correction.cmsAmount().compareTo(directEffective.getAmountYuan()) == 0);
      if(cmsShapeAdjustment!=null && !costSourceContext.shapeChanges.isEmpty()) {
        if(!corrected && directEffective!=null) directEffective=cmsShapeAdjustment.salary(directEffective,costSourceContext.businessUnitType,costSourceContext.shapeChanges);
        if(indirectEffective!=null) indirectEffective=cmsShapeAdjustment.salary(indirectEffective,costSourceContext.businessUnitType,costSourceContext.shapeChanges);
      }

      if (corrected) {
        result.financeWage = correction;
        result.directTotal = result.directTotal.add(correction.amountYuan());
        result.directRemark = correction.label() + "：" + correction.note();
      } else if (directEffective != null) {
        result.directSources.add(directEffective);
        BigDecimal amount = nullToZero(directEffective.getAmountYuan());
        result.directTotal = result.directTotal.add(amount);
      } else {
        result.missingDirectCodes.add(materialCode);
      }

      if (indirectEffective != null) {
        result.indirectSources.add(indirectEffective);
        BigDecimal amount = nullToZero(indirectEffective.getAmountYuan());
        result.indirectTotal = result.indirectTotal.add(amount);
      } else {
        result.missingIndirectCodes.add(materialCode);
      }
    }

    if (!result.missingDirectCodes.isEmpty()) {
      result.directRemark = (result.financeWage == null ? "" : result.directRemark + "；")
          + missingEffectiveRemark(costSourceContext.costYear, "直接人工工资", result.missingDirectCodes);
    }
    if (!result.missingIndirectCodes.isEmpty()) {
      result.indirectRemark =
          missingEffectiveRemark(costSourceContext.costYear, "辅助员工工资", result.missingIndirectCodes);
    }
    return result;
  }

  private void applyTechnicalWages(EffectiveTechnicalDataInput input, String product, LaborCostResult result) {
    BigDecimal direct = null;
    BigDecimal indirect = null;
    for (var line : input.salaryItems()) {
      String type = trimToNull(line.laborType());
      if (type == null || line.amount() == null || line.amount().signum() < 0)
        throw new IllegalStateException("技术工资缺少人工类型或金额异常，versionId=" + input.versionId());
      if ("DIRECT".equalsIgnoreCase(type) || type.contains("直接")) {
        direct = nullToZero(direct).add(line.amount());
      } else if ("INDIRECT".equalsIgnoreCase(type) || type.contains("辅助") || type.contains("间接")) {
        indirect = nullToZero(indirect).add(line.amount());
      } else {
        throw new IllegalStateException("技术工资人工类型不受支持：" + type + "，versionId=" + input.versionId());
      }
    }
    if (direct == null) throw new IllegalStateException("技术补录缺少直接人工工资，请核实工资明细");
    result.directTotal = result.directTotal.add(direct.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));
    result.missingDirectCodes.remove(product);
    result.directRemark = technicalSourceRemark(input, "SALARY");
    result.sourceTable = "lp_quote_tech_data_version";
    result.sourceId = input.sourceVersionId("SALARY");
    if (indirect != null && result.missingIndirectCodes.remove(product)) {
      result.indirectTotal = result.indirectTotal.add(indirect.setScale(AMOUNT_SCALE, RoundingMode.HALF_UP));
      result.indirectRemark = result.directRemark;
      result.indirectSourceTable = result.sourceTable;
      result.indirectSourceId = result.sourceId;
    }
  }

  private String technicalSourceRemark(
      EffectiveTechnicalDataInput technicalData, String module) {
    return "技术资料批准来源（versionId=" + technicalData.sourceVersionId(module) + "，module=" + module + "）";
  }

  private Map<String, CmsCostSourceEffective> loadSalaryEffectiveSources(
      Set<String> materialCodes,
      CostSourceContext costSourceContext) {
    if (costSourceContext == null
        || costSourceContext.costYear == null
        || materialCodes == null
        || materialCodes.isEmpty()) {
      return Collections.emptyMap();
    }
    List<CmsCostSourceEffective> rows = costSourceContext.prepared != null
        ? costSourceContext.prepared.salary() : cmsCostSourceEffectiveMapper.selectSalarySources(
            costSourceContext.costYear, costSourceContext.businessUnitType, materialCodes);
    if (rows == null || rows.isEmpty()) {
      return Collections.emptyMap();
    }
    Map<String, CmsCostSourceEffective> result = new HashMap<>();
    for (CmsCostSourceEffective row : rows) {
      String sourceType = trimToNull(row.getSourceType());
      String parentCode = trimToNull(row.getParentCode());
      if (sourceType != null && parentCode != null) {
        result.put(effectiveKey(sourceType, parentCode), row);
      }
    }
    return result;
  }

  private String missingEffectiveRemark(
      Integer costYear, String costName, List<String> materialCodes) {
    String yearText = costYear == null ? "当前成本年度" : costYear + " 年";
    return "未找到 "
        + yearText
        + " "
        + materialCodes
        + " 的 CMS 公共生效"
        + costName
        + "，请检查 CMS 已审批数据或刷新公共生效来源";
  }

  private String effectiveKey(String sourceType, String parentCode) {
    return sourceType + "|" + parentCode;
  }

  /**
   * T11：拆 part 金额为 (非包装件总额, 包装件总额)。
   *
   * <p>判定方式：按 part_code 反查 lp_material_master.cost_element，等于
   * {@link #COST_ELEMENT_PACKAGE} 的归到 packageTotal，其余归 nonPackageTotal。
   * 主档查不到的部品默认归非包装（保守 — 缺主档不当包装）。
   *
   * <p>调用侧用 nonPackageTotal 算 materialTotal，packageTotal 单独成 OTHER_EXP_PACKAGE 项，
   * 避免双计入 totalAmount。
   */
  /** 包私有以便单测覆盖；非包外调用面 */
  PartTotalSplit splitPartAmount(String oaNo, String productCode) {
    return splitPartAmount(oaNo, productCode, null);
  }

  private PartTotalSplit splitPartAmount(
      String oaNo, String productCode, List<CostRunPartItemDto> currentPartItems) {
    if (!StringUtils.hasText(oaNo) || !StringUtils.hasText(productCode)) {
      return new PartTotalSplit(BigDecimal.ZERO, BigDecimal.ZERO);
    }
    if (currentPartItems != null) {
      return splitPartAmount(currentPartItems);
    }
    List<CostRunPartItem> items =
        costRunPartItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunPartItem.class)
                .eq(CostRunPartItem::getOaNo, oaNo)
                .eq(CostRunPartItem::getProductCode, productCode));
    if (items == null || items.isEmpty()) {
      return new PartTotalSplit(BigDecimal.ZERO, BigDecimal.ZERO);
    }
    Set<String> partCodes = new LinkedHashSet<>();
    for (CostRunPartItem item : items) {
      if (StringUtils.hasText(item.getPartCode())) {
        partCodes.add(item.getPartCode().trim());
      }
    }
    Set<String> packageCodes = new LinkedHashSet<>(lookupPackageCodes(partCodes));
    // 有包装组件时仅替换组件自身；组件外的独立包装材料仍按普通部品计入，避免被汇总覆盖。
    Set<String> packageComponentParentKeys = lookupPackageComponentParentKeysForEntities(items);
    BigDecimal pkg = BigDecimal.ZERO;
    BigDecimal nonPkg = BigDecimal.ZERO;
    for (CostRunPartItem item : items) {
      if (item.getAmount() == null) {
        continue;
      }
      String code = item.getPartCode() == null ? null : item.getPartCode().trim();
      if ("PACKAGE".equals(item.getTechnicalModuleType()) || code != null
          && (packageComponentParentKeys.isEmpty() && packageCodes.contains(code)
              || packageComponentParentKeys.contains(
                  scopedMaterialKey(requiredMaterialOrganizationCode(item), code)))) {
        pkg = pkg.add(item.getAmount());
      } else {
        nonPkg = nonPkg.add(item.getAmount());
      }
    }
    return new PartTotalSplit(nonPkg, pkg);
  }

  private PartTotalSplit splitPartAmount(List<CostRunPartItemDto> currentPartItems) {
    if (currentPartItems == null || currentPartItems.isEmpty()) {
      return new PartTotalSplit(BigDecimal.ZERO, BigDecimal.ZERO);
    }
    Set<String> partCodes = collectPartCodes(currentPartItems);
    Set<String> packageCodes = new LinkedHashSet<>(lookupPackageCodes(partCodes));
    Set<String> packageComponentParentKeys = lookupPackageComponentParentKeysForDtos(currentPartItems);
    BigDecimal pkg = BigDecimal.ZERO;
    BigDecimal nonPkg = BigDecimal.ZERO;
    for (CostRunPartItemDto item : currentPartItems) {
      if (item == null || item.getAmount() == null) {
        continue;
      }
      String code = item.getPartCode() == null ? null : item.getPartCode().trim();
      if ("PACKAGE".equals(item.getTechnicalModuleType()) || code != null
          && (packageComponentParentKeys.isEmpty() && packageCodes.contains(code)
              || packageComponentParentKeys.contains(
                  scopedMaterialKey(requiredMaterialOrganizationCode(item), code)))) {
        pkg = pkg.add(item.getAmount());
      } else {
        nonPkg = nonPkg.add(item.getAmount());
      }
    }
    return new PartTotalSplit(nonPkg, pkg);
  }

  /** T11：从主档批量查 cost_element='主要材料-包装材料' 的 material_code 集合。 */
  private Set<String> lookupPackageCodes(Set<String> partCodes) {
    if (partCodes == null || partCodes.isEmpty()) {
      return Collections.emptySet();
    }
    List<MaterialMaster> rows =
        materialMasterMapper.selectList(
            Wrappers.lambdaQuery(MaterialMaster.class)
                .in(MaterialMaster::getMaterialCode, partCodes)
                .eq(MaterialMaster::getCostElement, COST_ELEMENT_PACKAGE));
    if (rows == null || rows.isEmpty()) {
      return Collections.emptySet();
    }
    Set<String> result = new LinkedHashSet<>();
    for (MaterialMaster m : rows) {
      if (m.getMaterialCode() != null) {
        result.add(m.getMaterialCode());
      }
    }
    return result;
  }

  /** 从 raw 主档按组织识别包装组件父件料号；父件通常是虚拟件，不一定在同步主档。 */
  private Set<String> lookupPackageComponentParentKeysForEntities(List<CostRunPartItem> items) {
    if (items == null || items.isEmpty()) {
      return Collections.emptySet();
    }
    Map<String, Set<String>> codesByOrganization = new LinkedHashMap<>();
    for (CostRunPartItem item : items) {
      if (item != null && StringUtils.hasText(item.getPartCode())) {
        codesByOrganization
            .computeIfAbsent(requiredMaterialOrganizationCode(item), ignored -> new LinkedHashSet<>())
            .add(item.getPartCode().trim());
      }
    }
    return lookupPackageComponentParentKeys(codesByOrganization);
  }

  private Set<String> lookupPackageComponentParentKeysForDtos(List<CostRunPartItemDto> items) {
    if (items == null || items.isEmpty()) {
      return Collections.emptySet();
    }
    Map<String, Set<String>> codesByOrganization = new LinkedHashMap<>();
    for (CostRunPartItemDto item : items) {
      if (item != null && StringUtils.hasText(item.getPartCode())) {
        codesByOrganization
            .computeIfAbsent(requiredMaterialOrganizationCode(item), ignored -> new LinkedHashSet<>())
            .add(item.getPartCode().trim());
      }
    }
    return lookupPackageComponentParentKeys(codesByOrganization);
  }

  private Set<String> lookupPackageComponentParentKeys(Map<String, Set<String>> codesByOrganization) {
    if (codesByOrganization == null || codesByOrganization.isEmpty()) {
      return Collections.emptySet();
    }
    Set<String> result = new LinkedHashSet<>();
    for (Map.Entry<String, Set<String>> entry : codesByOrganization.entrySet()) {
      String organizationCode = requiredMaterialOrganizationCode(entry.getKey());
      List<MaterialMasterRaw> rows =
          materialMasterRawMapper.selectPackageComponentParentsByCodes(
              MAIN_CATEGORY_PACKAGE, entry.getValue(), organizationCode);
      if (rows == null || rows.isEmpty()) {
        continue;
      }
      Set<String> partCodes = entry.getValue();
      for (MaterialMasterRaw row : rows) {
        String code = row.getMaterialCode() == null ? null : row.getMaterialCode().trim();
        if (code != null && partCodes.contains(code)) {
          result.add(scopedMaterialKey(organizationCode, code));
        }
      }
    }
    return result;
  }

  private String requiredMaterialOrganizationCode(CostRunPartItem item) {
    String value = item == null ? null : item.getMaterialOrganizationCode();
    return requiredMaterialOrganizationCode(value);
  }

  private String requiredMaterialOrganizationCode(CostRunPartItemDto item) {
    String value = item == null ? null : item.getMaterialOrganizationCode();
    return requiredMaterialOrganizationCode(value);
  }

  private String requiredMaterialOrganizationCode(String organizationCode) {
    if (!StringUtils.hasText(organizationCode)) {
      throw new IllegalStateException("成本费用包装聚合缺少上游 materialOrganizationCode");
    }
    return MaterialOrganization.fromCode(organizationCode.trim()).getCode();
  }

  private String scopedMaterialKey(String organizationCode, String materialCode) {
    return requiredMaterialOrganizationCode(organizationCode)
        + "|"
        + (materialCode == null ? "" : materialCode.trim());
  }

  /** T11：part 金额拆分元组（非包装/包装），用于材料费 vs 包装费分流；包私有以便单测断言字段 */
  record PartTotalSplit(BigDecimal nonPackageTotal, BigDecimal packageTotal) {}

  private CostRunCostItemDto buildItem(
      String code, String name, BigDecimal baseAmount, BigDecimal rate, BigDecimal amount) {
    return buildItem(code, name, baseAmount, rate, amount, null);
  }

  /** T10：6 参重载，remark 非空时表示该费用项有"缺率/异常"说明，前端可展示告警。 */
  private CostRunCostItemDto buildItem(
      String code,
      String name,
      BigDecimal baseAmount,
      BigDecimal rate,
      BigDecimal amount,
      String remark) {
    CostRunCostItemDto dto = new CostRunCostItemDto();
    dto.setCostCode(code);
    dto.setCostName(name);
    dto.setBaseAmount(baseAmount);
    dto.setRate(rate);
    dto.setAmount(amount);
    dto.setRemark(remark);
    return dto;
  }

  private CostRunCostItemDto buildItem(
      String code,
      String name,
      BigDecimal baseAmount,
      BigDecimal rate,
      BigDecimal amount,
      String remark,
      String sourceTable,
      Long sourceId) {
    CostRunCostItemDto dto = buildItem(code, name, baseAmount, rate, amount, remark);
    dto.setSourceTable(sourceTable);
    dto.setSourceId(sourceId);
    return dto;
  }

  private BigDecimal nullToZero(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  private String trimToNull(String value) {
    if (!StringUtils.hasText(value)) {
      return null;
    }
    return value.trim();
  }

  private String firstText(String... values) {
    if (values != null) {
      for (String value : values) {
        if (StringUtils.hasText(value)) {
          return value.trim();
        }
      }
    }
    return null;
  }

  private String resolveCostSourceMaterialOrganizationCode(
      CostRunContext context,
      List<CostRunPartItemDto> currentPartItems,
      String oaNo,
      String productCode) {
    String fromContext =
        context == null ? null : trimToNull(context.getMaterialOrganizationCode());
    if (fromContext != null) {
      return requiredMaterialOrganizationCode(fromContext);
    }
    String fromCurrentRows = singleMaterialOrganizationCode(currentPartItems);
    if (fromCurrentRows != null) {
      return fromCurrentRows;
    }
    String fromStoredRows = singleStoredMaterialOrganizationCode(oaNo, productCode);
    if (fromStoredRows != null) {
      return fromStoredRows;
    }
    throw new IllegalStateException("成本费用计算缺少上游 materialOrganizationCode");
  }

  private String singleMaterialOrganizationCode(List<CostRunPartItemDto> rows) {
    if (rows == null || rows.isEmpty()) {
      return null;
    }
    Set<String> organizations = new LinkedHashSet<>();
    for (CostRunPartItemDto row : rows) {
      if (row == null) {
        continue;
      }
      String organization = trimToNull(row.getMaterialOrganizationCode());
      if (organization != null) {
        organizations.add(requiredMaterialOrganizationCode(organization));
      }
    }
    return singleOrganizationOrNull(organizations);
  }

  private String singleStoredMaterialOrganizationCode(String oaNo, String productCode) {
    if (!StringUtils.hasText(oaNo) || !StringUtils.hasText(productCode)) {
      return null;
    }
    List<CostRunPartItem> rows =
        costRunPartItemMapper.selectList(
            Wrappers.lambdaQuery(CostRunPartItem.class)
                .eq(CostRunPartItem::getOaNo, oaNo)
                .eq(CostRunPartItem::getProductCode, productCode));
    if (rows == null || rows.isEmpty()) {
      return null;
    }
    Set<String> organizations = new LinkedHashSet<>();
    for (CostRunPartItem row : rows) {
      if (row == null) {
        continue;
      }
      String organization = trimToNull(row.getMaterialOrganizationCode());
      if (organization != null) {
        organizations.add(requiredMaterialOrganizationCode(organization));
      }
    }
    return singleOrganizationOrNull(organizations);
  }

  private String singleOrganizationOrNull(Set<String> organizations) {
    if (organizations == null || organizations.isEmpty()) {
      return null;
    }
    if (organizations.size() > 1) {
      throw new IllegalStateException("成本费用计算存在多个上游 materialOrganizationCode");
    }
    return organizations.iterator().next();
  }

  private String requiredCostSourceMaterialOrganizationCode(CostSourceContext costSourceContext) {
    String organization =
        costSourceContext == null ? null : trimToNull(costSourceContext.materialOrganizationCode);
    if (organization == null) {
      throw new IllegalStateException("成本费用计算缺少上游 materialOrganizationCode");
    }
    return requiredMaterialOrganizationCode(organization);
  }

  private String valueOrEmpty(String value) {
    String trimmed = trimToNull(value);
    return trimmed == null ? "" : trimmed;
  }

  private String normalizeBusinessUnit(String businessUnitType) {
    String value = trimToNull(businessUnitType);
    return value == null ? "" : value;
  }

  private String joinRemarks(String first, String second) {
    if (!StringUtils.hasText(first)) {
      return trimToNull(second);
    }
    if (!StringUtils.hasText(second)) {
      return trimToNull(first);
    }
    return first.trim() + "；" + second.trim();
  }

  private String joinRemarks(String... remarks) {
    String result = null;
    if (remarks == null) {
      return null;
    }
    for (String remark : remarks) {
      result = joinRemarks(result, remark);
    }
    return result;
  }

  private BigDecimal amountOrZero(BigDecimal amount) {
    return amount == null ? BigDecimal.ZERO : amount;
  }

  private boolean isExcludedAuxSubject(AuxCostItemDto subject) {
    return EXCLUDED_AUX_SUBJECT_PACKAGING.equals(
        trimToNull(subject == null ? null : subject.getAuxSubjectName()));
  }

  private boolean isCmsEffectiveAuxSubject(AuxCostItemDto subject) {
    return subject != null && CMS_SOURCE_EFFECTIVE.equalsIgnoreCase(trimToNull(subject.getSource()));
  }

  private boolean isPositive(BigDecimal value) {
    return value != null && value.compareTo(BigDecimal.ZERO) > 0;
  }

  private BigDecimal multiplyRate(BigDecimal rate, BigDecimal upliftRate) {
    if (rate == null) {
      return null;
    }
    if (upliftRate == null) {
      return rate;
    }
    return rate.multiply(upliftRate);
  }

  ProductCoefficientLookup lookupProductCoefficient(
      String productCode, CostSourceContext costSourceContext) {
    // 产品属性按核算当天的业务年度取值，与报价申请日期和核算月无关。
    Integer propertyYear = Year.now(CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    String businessUnitType = costSourceContext == null ? "" : costSourceContext.businessUnitType;
    String organizationCode = costSourceContext == null ? null : costSourceContext.materialOrganizationCode;
    var technical = costSourceContext == null ? null : costSourceContext.effectiveTechnicalData;
    var prepared = costSourceContext == null ? null : costSourceContext.prepared;
    if (prepared != null) propertyYear = prepared.propertyYear();
    return lookupProductCoefficient(productCode, organizationCode, propertyYear, businessUnitType, technical,
        prepared, costSourceContext == null ? null : trimToNull(costSourceContext.productModel),
        costSourceContext == null ? null : costSourceContext.propertyItemId,
        costSourceContext != null && costSourceContext.requireProductProperty,
        costSourceContext == null ? QuoteItemOem.ORDINARY : costSourceContext.oemOption);
  }

  ProductCoefficientLookup lookupProductCoefficient(
      String productCode,
      String organizationCode,
      Integer propertyYear,
      String businessUnitType,
      EffectiveTechnicalDataInput technical) {
    return lookupProductCoefficient(productCode, organizationCode, propertyYear, businessUnitType, technical, null, null, null, false, QuoteItemOem.ORDINARY);
  }

  private ProductCoefficientLookup lookupProductCoefficient(String productCode, String organizationCode,
      Integer propertyYear, String businessUnitType, EffectiveTechnicalDataInput technical,
      CostRunPreparedInputs prepared, String model, Long itemId, boolean requireProductProperty, QuoteItemOem oem) {
    String org = ProductPropertyCoefficients.isPlateOrganization(organizationCode) ? MaterialOrganization.PLATE.getCode()
        : StringUtils.hasText(organizationCode) ? MaterialOrganization.fromCode(organizationCode).getCode() : null;
    var result = new ProductPropertyResolver(cacheLookup, materialMasterRawMapper, prepared, propertyYear, businessUnitType)
        .resolve(productCode, model, org, itemId, oem);
    if (!result.classified() && technical != null && StringUtils.hasText(technical.productProperty())
        && (ProductPropertyCoefficients.usesSupplementalClassification(null, technical)
            || ProductPropertyCoefficients.MISSING_MESSAGE.equals(result.problem()))) {
      return supplementalCoefficient(technical, propertyYear, businessUnitType, prepared);
    }
    if (result.problem() != null) {
      if (requireProductProperty || ProductPropertyCoefficients.isModelOnly(productCode, model)
          || !ProductPropertyCoefficients.MISSING_MESSAGE.equals(result.problem())) {
        throw new IllegalArgumentException(result.problem());
      }
      return coefficientFromProperty(productCode, propertyYear, businessUnitType, null);
    }
    if (result.coefficient() == null) {
      throw new IllegalArgumentException("产品属性缺少本年度规则：" + result.remark() + "；业务单元=" + businessUnitType);
    }
    return new ProductCoefficientLookup(result.coefficient(), result.remark(), null);
  }

  ProductCoefficientLookup lookupProductCoefficient(
      String productCode, Integer propertyYear, String businessUnitType) {
    if (!StringUtils.hasText(productCode)) {
      return new ProductCoefficientLookup(BigDecimal.ONE, "产品料号为空，产品属性系数回落=1", null);
    }
    String code = productCode.trim();
    ProductProperty property = cacheLookup.findProductProperty(code, propertyYear, businessUnitType);
    return coefficientFromProperty(code, propertyYear, businessUnitType, property);
  }

  private BigDecimal propertyCoefficient(String attribute, Integer year, String unit, CostRunPreparedInputs prepared) {
    if (prepared == null) return cacheLookup.findProductPropertyCoefficient(attribute, year, unit);
    if (!StringUtils.hasText(attribute) || year == null || !StringUtils.hasText(unit)) return null;
    var rule = prepared.fees().one(new CostRunFeeQuery.PropertyRule(year, attribute, unit),
        com.sanhua.marketingcost.entity.ProductPropertyRule.class);
    return ProductPropertyCoefficients.from(rule, attribute, year);
  }

  private static String usageRemark(ProductProperty property) {
    return "；原属性=非标品；预计年用量（万只）="
        + property.getEstimatedAnnualUsageWan().stripTrailingZeros().toPlainString();
  }

  private ProductCoefficientLookup supplementalCoefficient(EffectiveTechnicalDataInput technical, Integer year,
      String unit, CostRunPreparedInputs prepared) {
    var coefficient = propertyCoefficient(technical.productProperty(), year, unit, prepared);
    if (coefficient == null) throw new IllegalArgumentException("缺少本年度产品属性规则：" + technical.productProperty());
    return new ProductCoefficientLookup(coefficient, technicalSourceRemark(technical, "PROFILE")
        + "；属性=" + technical.productProperty() + "；采用本年度公共属性规则", technical.sourceVersionId("PROFILE"));
  }

  private ProductCoefficientLookup plateCoefficient(Integer year, String source) {
    return new ProductCoefficientLookup(BigDecimal.ONE, joinRemarks(source, "属性=标准品",
        "规则年度=" + year, "板换产品统一按系数 1.0 核算"), null);
  }

  private ProductCoefficientLookup coefficientFromProperty(
      String productCode, Integer propertyYear, String businessUnitType, ProductProperty property) {
    if (ProductPropertyCoefficients.isPlate(property)) {
      return plateCoefficient(propertyYear, "产品属性来源=lp_product_property");
    }
    if (ProductPropertyCoefficients.qualifiesAsStandardByUsage(property)) {
      return new ProductCoefficientLookup(BigDecimal.ONE,
          "产品属性来源=lp_product_property；属性=标准品；规则年度=" + propertyYear
              + usageRemark(property), null);
    }
    if (property == null || property.getCoefficient() == null) {
      String remark =
          "产品属性系数未命中，回落=1：productCode="
              + productCode
              + "，propertyYear="
              + propertyYear
              + "，businessUnitType="
              + (StringUtils.hasText(businessUnitType) ? businessUnitType : "空");
      log.debug(remark);
      return new ProductCoefficientLookup(BigDecimal.ONE, remark, null);
    }
    return new ProductCoefficientLookup(property.getCoefficient(), StringUtils.hasText(property.getProductAttr())
        ? "产品属性来源=lp_product_property；属性=" + property.getProductAttr() + "；规则年度=" + propertyYear : null, null);
  }

  record ProductCoefficientLookup(BigDecimal coefficient, String remark, Long technicalVersionId) {
    String sourceTable() {
      return technicalVersionId == null ? null : "lp_quote_tech_data_version";
    }
  }

  private record DepartmentFundLookup(DepartmentFundRate rate, String remark) {}

  private record DepartmentSubjectAmount(
      BigDecimal baseAmount, BigDecimal rate, BigDecimal amount, String remark,
      CostAmountComposition composition, Long excludedItemId) {
    DepartmentSubjectAmount(BigDecimal base, BigDecimal rate, BigDecimal amount, String remark) {
      this(base, rate, amount, remark, null, null);
    }

    static DepartmentSubjectAmount excludedByOem(Long itemId) {
      var evidence = new CostAmountComposition("SAVED", "若本行选择不含工装大修费，本项不按部门费率计取。", "0", "0",
          "", List.of(), List.of(Map.of(
              "sourceTable", QuoteItemOem.SOURCE_TABLE, "sourceId", itemId.toString(),
              "toolingOverhaulIncluded", "否")));
      return new DepartmentSubjectAmount(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
          QuoteItemOem.EXCLUSION_NOTE, evidence, itemId);
    }
  }

  private static class LaborCostResult {
    private BigDecimal directTotal = BigDecimal.ZERO;
    private BigDecimal indirectTotal = BigDecimal.ZERO;
    private final List<String> missingDirectCodes = new ArrayList<>();
    private final List<String> missingIndirectCodes = new ArrayList<>();
    private final List<CmsCostSourceEffective> directSources = new ArrayList<>();
    private final List<CmsCostSourceEffective> indirectSources = new ArrayList<>();
    private com.sanhua.marketingcost.mapper.FinanceDirectWageMapper.ManualWage financeWage;
    private String directRemark;
    private String indirectRemark;
    private String sourceTable;
    private Long sourceId;
    private String indirectSourceTable;
    private Long indirectSourceId;
  }

  private static class CostSourceContext {
    private QuoteItemOem oemOption = QuoteItemOem.ORDINARY;
    private PlateVacuumPower.Query vacuumQuery;
    private CostRunFeeQuery.CompressorOemSelection oemSelection;
    private OemCompressorRates.Rate compressorRate;
    private boolean compressorPurchase;
    private SinteredBaseSurfaceCosts.BomScope surfaceBom;
    private java.util.Map<String,BigDecimal> shapeChanges=java.util.Map.of();
    private com.sanhua.marketingcost.service.costing.CostRunPreparedInputs prepared;
    private boolean requireProductProperty;
    private String cmsProduct;
    private Long propertyItemId;
    private final Integer costYear;
    private final String pricingMonth;
    private final String productModel;
    private final String businessUnitType;
    private final String materialOrganizationCode;
    private final String accountingPeriodMonth;
    private final String sourceSystem;
    private final String sourceCompany;
    private final String sourceBusinessDivision;
    private final String applicantDept;
    private final String applicantOffice;
    private final String expenseProductCategory;
    private final ThreeExpenseMatchContext threeExpenseMatchContext;
    private final EffectiveTechnicalDataInput effectiveTechnicalData;

    private CostSourceContext(
        Integer costYear,
        String businessUnitType,
        String materialOrganizationCode,
        String pricingMonth,
        EffectiveTechnicalDataInput effectiveTechnicalData) {
      this(
          costYear,
          businessUnitType,
          materialOrganizationCode,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          null,
          pricingMonth,
          effectiveTechnicalData);
    }

    private CostSourceContext(
        Integer costYear,
        String businessUnitType,
        String materialOrganizationCode,
        String accountingPeriodMonth,
        String sourceSystem,
        String sourceCompany,
        String sourceBusinessDivision,
        String applicantDept,
        String applicantOffice,
        String expenseProductCategory,
        ThreeExpenseMatchContext threeExpenseMatchContext,
        String productModel,
        String pricingMonth,
        EffectiveTechnicalDataInput effectiveTechnicalData) {
      this.productModel = productModel;
      this.costYear = costYear;
      this.pricingMonth = pricingMonth;
      this.businessUnitType = businessUnitType == null ? "" : businessUnitType;
      this.materialOrganizationCode =
          StringUtils.hasText(materialOrganizationCode)
              ? MaterialOrganization.fromCode(materialOrganizationCode.trim()).getCode()
              : null;
      this.accountingPeriodMonth = accountingPeriodMonth;
      this.sourceSystem = sourceSystem;
      this.sourceCompany = sourceCompany;
      this.sourceBusinessDivision = sourceBusinessDivision;
      this.applicantDept = applicantDept;
      this.applicantOffice = applicantOffice;
      this.expenseProductCategory = expenseProductCategory;
      this.threeExpenseMatchContext = threeExpenseMatchContext;
      this.effectiveTechnicalData = effectiveTechnicalData;
    }
  }

  static class ThreeExpenseMatchContext {
    CostRunFeeQuery.ThreeExpenseSelection selection(String unit) {
      return new CostRunFeeQuery.ThreeExpenseSelection(
          new CostRunFeeQuery.ThreeExpense(periodYear, productCategory, productLine, unit),
          sourceDepartment, sourceOffice, commercialOverseasFlag, homeApplianceSalesModeFlag,
          matchedDepartment, specialApplicantDepartment);
    }
    final Integer periodYear;
    final String oaNo;
    final String productCategory;
    final String productLine;
    final String sourceDepartment;
    final String sourceOffice;
    final String commercialOverseasFlag;
    final String homeApplianceSalesModeFlag;
    final String matchedDepartment;
    final String specialApplicantDepartment;
    final String missingReason;

    private ThreeExpenseMatchContext(
        Integer periodYear,
        String oaNo,
        String productCategory,
        String productLine,
        String sourceDepartment,
        String sourceOffice,
        String commercialOverseasFlag,
        String homeApplianceSalesModeFlag,
        String matchedDepartment,
        String specialApplicantDepartment,
        String missingReason) {
      this.periodYear = periodYear;
      this.oaNo = oaNo;
      this.productCategory = productCategory;
      this.productLine = productLine;
      this.sourceDepartment = sourceDepartment;
      this.sourceOffice = sourceOffice;
      this.commercialOverseasFlag = commercialOverseasFlag;
      this.homeApplianceSalesModeFlag = homeApplianceSalesModeFlag;
      this.matchedDepartment = matchedDepartment;
      this.specialApplicantDepartment = specialApplicantDepartment;
      this.missingReason = missingReason;
    }
  }

  private record DepartmentFeeResult(
      DepartmentSubjectAmount overhaul, DepartmentSubjectAmount tooling,
      DepartmentSubjectAmount water, DepartmentSubjectAmount other) {
    static DepartmentFeeResult exempt() {
      var exempt = new DepartmentSubjectAmount(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, COMPRESSOR_EXEMPT);
      return new DepartmentFeeResult(exempt, exempt, exempt, exempt);
    }

    boolean hasRequiredAmounts() {
      return overhaul.amount() != null && tooling.amount() != null && water.amount() != null;
    }
  }
}
