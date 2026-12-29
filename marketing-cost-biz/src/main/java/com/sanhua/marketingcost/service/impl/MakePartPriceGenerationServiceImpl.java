package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.dto.MakePartPriceGenerateResponse;
import com.sanhua.marketingcost.dto.MakePartProcessTypeResult;
import com.sanhua.marketingcost.dto.MakePartWeightResult;
import com.sanhua.marketingcost.dto.priceprepare.NoScrapConfirmResponse;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.BomCostingRowSubRef;
import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.entity.MakePartPriceGapItem;
import com.sanhua.marketingcost.entity.MaterialScrapRef;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.mapper.BomCostingRowSubRefMapper;
import com.sanhua.marketingcost.mapper.MakePartPriceCalcRowMapper;
import com.sanhua.marketingcost.mapper.MakePartPriceGapItemMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.MakePartNoScrapConfirmationService;
import com.sanhua.marketingcost.service.MakePartPriceCalculator;
import com.sanhua.marketingcost.service.MakePartPriceGenerationService;
import com.sanhua.marketingcost.service.MakePartProcessTypePolicy;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import com.sanhua.marketingcost.service.MakePartSourceDataService;
import com.sanhua.marketingcost.service.MakePartWeightService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs;
import com.sanhua.marketingcost.service.scrap.ScrapPriceCalculationEvidence;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPreparationPrice;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class MakePartPriceGenerationServiceImpl implements MakePartPriceGenerationService {
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private com.sanhua.marketingcost.service.pricing.MaterialPriceSourceService publicPriceSources;
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private com.sanhua.marketingcost.mapper.BomCostingRowMapper makeSourceRows;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.ArchivedQuoteWeights archivedQuoteWeights;

  private static final String STATUS_OK = MakePartPriceCalculator.STATUS_OK;
  private static final String STATUS_MISSING_BOM = "MISSING_BOM";
  private static final String PROCESS_TYPE_UNKNOWN = "UNKNOWN";
  private static final String ROW_TYPE_SPECIAL_ROLLUP_PARENT = "SPECIAL_ROLLUP_PARENT";

  private final MakePartSourceDataService sourceDataService;
  private final BomCostingRowSubRefMapper bomCostingRowSubRefMapper;
  private final MakePartProcessTypePolicy processTypePolicy;
  private final MakePartWeightService weightService;
  private final MakePartScrapMappingService scrapMappingService;
  private final MakePartMaterialPriceResolveService priceResolveService;
  private final MakePartPriceCalculator calculator;
  private final MakePartNoScrapConfirmationService noScrapConfirmationService;
  private final MakePartPriceCalcRowMapper calcRowMapper;
  private final MakePartPriceGapItemMapper gapItemMapper;
  private final MonthlyPriceDocumentCodec monthlyCodec;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs
      manufacturingInputs;

  public MakePartPriceGenerationServiceImpl(
      MakePartSourceDataService sourceDataService,
      BomCostingRowSubRefMapper bomCostingRowSubRefMapper,
      MakePartProcessTypePolicy processTypePolicy,
      MakePartWeightService weightService,
      MakePartScrapMappingService scrapMappingService,
      MakePartMaterialPriceResolveService priceResolveService,
      MakePartPriceCalculator calculator,
      MakePartNoScrapConfirmationService noScrapConfirmationService,
      MakePartPriceCalcRowMapper calcRowMapper,
      MakePartPriceGapItemMapper gapItemMapper,
      com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs
          manufacturingInputs,
      MonthlyPriceDocumentCodec monthlyCodec) {
    this.sourceDataService = sourceDataService;
    this.bomCostingRowSubRefMapper = bomCostingRowSubRefMapper;
    this.processTypePolicy = processTypePolicy;
    this.weightService = weightService;
    this.scrapMappingService = scrapMappingService;
    this.priceResolveService = priceResolveService;
    this.calculator = calculator;
    this.noScrapConfirmationService = noScrapConfirmationService;
    this.calcRowMapper = calcRowMapper;
    this.gapItemMapper = gapItemMapper;
    this.manufacturingInputs = manufacturingInputs;
    this.monthlyCodec = monthlyCodec;
  }

  @Override
  public List<MakePartPriceCalcRow> calculateForBomRow(
      BomCostingRow parent,
      LocalDateTime requestedTime,
      PricePrepareScenarioContext scenarioContext,
      boolean persist) {
    if (parent == null || parent.getOaFormItemId() == null
        || (parent.getId() == null && (persist || parent.getCurrentSubRefs() == null))) {
      throw new IllegalArgumentException("制造件计算必须提供本报价结算节点");
    }
    String month = pricingPeriod(parent.getPeriodMonth());
    var time = priceAsOfTime(month, requestedTime);
    var plan =
        buildGenerationPlan(
            List.of(parent),
            parent.getBusinessUnitType(),
            month,
            time.toLocalDate(),
            time,
            scenarioContext);
    var rows =
        calculator.calculate(
            buildRowsForParent(
                newCalcBatchId(),
                parent,
                parent.getBusinessUnitType(),
                month,
                time.toLocalDate(),
                time,
                plan));
    if (persist) {
      upsertRows(rows);
      upsertGapItems(buildGapItems(rows, LocalDateTime.now()));
    }
    return rows;
  }

  @Override
  public MakePartPriceGenerateResponse generateByOa(
      String oaNo, String businessUnitType, String period) {
    return generateByOa(oaNo, businessUnitType, period, null);
  }

  @Override
  public MakePartPriceGenerateResponse generateByOa(
      String oaNo, String businessUnitType, String period, LocalDateTime priceAsOfTime) {
    return generate(trim(oaNo), trim(businessUnitType), trim(period), priceAsOfTime, null, null);
  }

  @Override
  public MakePartPriceGenerateResponse generateByOa(
      String oaNo,
      String businessUnitType,
      String period,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext) {
    return generate(
        trim(oaNo), trim(businessUnitType), trim(period), priceAsOfTime, null, scenarioContext);
  }

  @Override
  public MakePartPriceGenerateResponse generateByOaMaterial(
      String oaNo,
      String parentMaterialNo,
      String businessUnitType,
      String period,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext) {
    return generate(
        trim(oaNo),
        trim(businessUnitType),
        trim(period),
        priceAsOfTime,
        trim(parentMaterialNo),
        scenarioContext);
  }

  @Override
  public MakePartPriceGenerateResponse generateByMaterial(
      String parentMaterialNo, String businessUnitType, String period) {
    return generateByMaterial(parentMaterialNo, businessUnitType, period, null);
  }

  @Override
  public MakePartPriceGenerateResponse generateByMaterial(
      String parentMaterialNo,
      String businessUnitType,
      String period,
      LocalDateTime priceAsOfTime) {
    return generate(
        null, trim(businessUnitType), trim(period), priceAsOfTime, trim(parentMaterialNo), null);
  }

  @Override
  public MakePartPriceGenerateResponse generateAllLatest(String businessUnitType, String period) {
    return generateAllLatest(businessUnitType, period, null);
  }

  @Override
  public MakePartPriceGenerateResponse generateAllLatest(
      String businessUnitType, String period, LocalDateTime priceAsOfTime) {
    return generate(null, trim(businessUnitType), trim(period), priceAsOfTime, null, null);
  }

  @Override
  public String findLatestBatchId(String oaNo, String businessUnitType, String parentMaterialNo) {
    return calcRowMapper.selectLatestBatchId(
        trim(oaNo), trim(businessUnitType), trim(parentMaterialNo));
  }

  @Override
  public List<MakePartPriceCalcRow> previewStructureByOa(
      String oaNo, String businessUnitType, String period) {
    String normalizedOaNo = trim(oaNo);
    String normalizedBusinessUnit = trim(businessUnitType);
    String pricingPeriod = pricingPeriod(period);
    var parents = scopedManufacturedParents(normalizedOaNo, normalizedBusinessUnit, pricingPeriod, null);
    var rows = previewStructureForRows(parents, normalizedBusinessUnit, pricingPeriod);
    return parents.stream().flatMap(parent -> rows.get(parent).stream()).toList();
  }

  @Override
  public Map<BomCostingRow, List<MakePartPriceCalcRow>> previewStructureForRows(
      List<BomCostingRow> parents, String businessUnitType, String period) {
    String normalizedBusinessUnit = trim(businessUnitType);
    String pricingPeriod = pricingPeriod(period);
    LocalDate quoteDate = priceAsOfTime(pricingPeriod, null).toLocalDate();
    var rollupChildrenByRowId = loadSpecialRollupChildren(parents);
    var read = new TechnicalManufacturingInputs.Read();
    var result = new java.util.IdentityHashMap<BomCostingRow, List<MakePartPriceCalcRow>>();
    for (BomCostingRow parent : parents) {
      if (result.containsKey(parent)) continue;
      var previewRows = new ArrayList<MakePartPriceCalcRow>();
      result.put(parent, previewRows);
      var children = childrenForParent(parent, quoteDate, rollupChildrenByRowId, null, read);
      for (BomU9Source child : children == null ? List.<BomU9Source>of() : children) {
        String childCode = trim(child.getChildMaterialNo());
        List<MaterialScrapRef> scraps =
            scrapMappingService.listMappings(childCode, normalizedBusinessUnit, pricingPeriod);
        if (scraps == null || scraps.isEmpty()) {
          MakePartPriceCalcRow row = previewStructureRow(parent, child, normalizedBusinessUnit);
          NoScrapConfirmResponse noScrap =
              noScrapConfirmationService.findEffective(
                  childCode, pricingPeriod, normalizedBusinessUnit);
          if (noScrap != null) {
            row.setNoScrapConfirmed(true);
            row.setNoScrapConfirmationId(noScrap.getId());
            row.setScrapName("人工确认无废料");
            row.setRemark(noScrapRemark(noScrap));
          }
          previewRows.add(row);
          continue;
        }
        for (MaterialScrapRef scrap : scraps) {
          MakePartPriceCalcRow row = previewStructureRow(parent, child, normalizedBusinessUnit);
          row.setScrapCode(trim(scrap.getScrapCode()));
          row.setScrapName(trim(scrap.getScrapName()));
          row.setNoScrapConfirmed(false);
          previewRows.add(row);
        }
      }
    }
    return result;
  }

  @Override
  public List<MakePartPriceCalcRow> calculateRowsByOa(
      String oaNo,
      String businessUnitType,
      String period,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext) {
    return calculateRows(
            trim(oaNo),
            trim(businessUnitType),
            trim(period),
            priceAsOfTime,
            null,
            scenarioContext)
        .rows();
  }

  @Override
  public List<MakePartPriceCalcRow> calculateRowsByOaMaterial(
      String oaNo,
      String parentMaterialNo,
      String businessUnitType,
      String period,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext) {
    return calculateRows(
            trim(oaNo),
            trim(businessUnitType),
            trim(period),
            priceAsOfTime,
            trim(parentMaterialNo),
            scenarioContext)
        .rows();
  }

  private MakePartPriceCalcRow previewStructureRow(
      BomCostingRow parent, BomU9Source child, String businessUnitType) {
    MakePartPriceCalcRow row = baseRow("PREVIEW", parent, businessUnitType);
    row.setChildMaterialNo(trim(child.getChildMaterialNo()));
    row.setChildMaterialName(trim(child.getChildMaterialName()));
    row.setChildMaterialSpec(trim(child.getChildMaterialSpec()));
    row.setQtyPerParent(child.getQtyPerParent());
    row.setScrapCode("");
    row.setNoScrapConfirmed(false);
    return row;
  }

  private MakePartPriceGenerateResponse generate(
      String oaNo,
      String businessUnitType,
      String period,
      LocalDateTime requestedPriceAsOfTime,
      String parentMaterialNo,
      PricePrepareScenarioContext scenarioContext) {
    MakePartCalculation calculation =
        calculateRows(
            oaNo,
            businessUnitType,
            period,
            requestedPriceAsOfTime,
            parentMaterialNo,
            scenarioContext);
    upsertRows(calculation.rows());
    publishCalculatedRows(calculation.rows());
    upsertGapItems(buildGapItems(calculation.rows(), LocalDateTime.now()));
    return summarize(calculation.calcBatchId(), calculation.parentCount(), calculation.rows());
  }

  private MakePartCalculation calculateRows(
      String oaNo,
      String businessUnitType,
      String period,
      LocalDateTime requestedPriceAsOfTime,
      String parentMaterialNo,
      PricePrepareScenarioContext scenarioContext) {
    String calcBatchId = newCalcBatchId();
    String pricingPeriod = pricingPeriod(period);
    LocalDateTime priceAsOfTime = priceAsOfTime(pricingPeriod, requestedPriceAsOfTime);
    LocalDate quoteDate = priceAsOfTime.toLocalDate();
    List<BomCostingRow> parents =
        scopedManufacturedParents(oaNo, businessUnitType, pricingPeriod, parentMaterialNo);
    MakePartGenerationPlan plan =
        buildGenerationPlan(
            parents,
            businessUnitType,
            pricingPeriod,
            quoteDate,
            priceAsOfTime,
            scenarioContext);
    List<MakePartPriceCalcRow> rows = new ArrayList<>();
    for (BomCostingRow parent : parents) {
      rows.addAll(
          buildRowsForParent(
              calcBatchId,
              parent,
              businessUnitType,
              pricingPeriod,
              quoteDate,
              priceAsOfTime,
              plan));
    }
    List<MakePartPriceCalcRow> calculatedRows = calculator.calculate(rows);
    return new MakePartCalculation(calcBatchId, parents.size(), calculatedRows);
  }

  private List<BomCostingRow> scopedManufacturedParents(
      String oaNo, String businessUnitType, String pricingPeriod, String parentMaterialNo) {
    List<BomCostingRow> sourceParents =
        sourceDataService.listManufacturedParents(oaNo, businessUnitType, null);
    if (sourceParents == null || sourceParents.isEmpty()) {
      return List.of();
    }
    boolean quotePeriodScoped = StringUtils.hasText(oaNo) && StringUtils.hasText(pricingPeriod);
    Map<ParentIdentity, BomCostingRow> currentParents = new LinkedHashMap<>();
    for (BomCostingRow parent : sourceParents) {
      String parentCode = parent == null ? null : trim(parent.getMaterialCode());
      if (parentCode == null) {
        continue;
      }
      if (parentMaterialNo != null && !parentMaterialNo.equals(parentCode)) {
        continue;
      }
      if (quotePeriodScoped && !pricingPeriod.equals(trim(parent.getPeriodMonth()))) {
        continue;
      }
      currentParents.putIfAbsent(
          new ParentIdentity(
              parent.getOaNo(),
              parent.getOaFormItemId(),
              parent.getPeriodMonth(),
              parent.getPath(),
              parentCode),
          parent);
    }
    return new ArrayList<>(currentParents.values());
  }

  private void upsertRows(List<MakePartPriceCalcRow> rows) {
    var financialRows = new com.sanhua.marketingcost.service.MakePartFinancialPrices(monthlyCodec).project(rows);
    for (int index = 0; index < financialRows.size(); index++) {
      MakePartPriceCalcRow row = financialRows.get(index);
      // 缺数据也必须落异常行，不能静默跳过，否则页面无法定位缺 BOM、缺价或缺废料映射。
      Long existingId = findExistingRowId(row);
      if (existingId == null) {
        calcRowMapper.insert(row);
      } else {
        row.setId(existingId);
        calcRowMapper.updateById(row);
      }
      // The caller still needs the original quotation-scenario amounts and this saved reference.
      rows.get(index).setId(row.getId());
    }
  }

  private void publishCalculatedRows(List<MakePartPriceCalcRow> rows) {
    if(publicPriceSources!=null) {
      var parents=rows.stream().filter(r -> "OK".equals(r.getStatus()) && r.getParentTotalCostPrice()!=null
          && r.getSourceCostingRowId()!=null).map(MakePartPriceCalcRow::getSourceCostingRowId).distinct().toList();
      for(var id:parents) {
        var parent=makeSourceRows.selectById(id);
        if(parent!=null) publicPriceSources.includeCalculatedMake(parent.getBusinessUnitType(),parent.getPeriodMonth(),parent.getPriceOrgCode(),parent.getMaterialCode());
      }
    }
  }

  private Long findExistingRowId(MakePartPriceCalcRow row) {
    if (row == null || !StringUtils.hasText(row.getParentMaterialNo())) {
      return null;
    }
    // 月度调价必须按取价时点保留快照；普通生成使用期间月末哨兵值，仍保持重复生成覆盖当前结果。
    var query =
        Wrappers.lambdaQuery(MakePartPriceCalcRow.class)
            .eq(MakePartPriceCalcRow::getOaNo, blankIfNull(row.getOaNo()))
            .eq(MakePartPriceCalcRow::getPricingMonth, blankIfNull(row.getPricingMonth()))
            .eq(MakePartPriceCalcRow::getPriceAsOfTime, row.getPriceAsOfTime())
            .eq(MakePartPriceCalcRow::getPriceScenarioType, row.getPriceScenarioType())
            .eq(MakePartPriceCalcRow::getParentMaterialNo, trim(row.getParentMaterialNo()))
            .orderByDesc(MakePartPriceCalcRow::getId)
            .last("LIMIT 1");
    eqOrBlank(query, MakePartPriceCalcRow::getBusinessUnitType, row.getBusinessUnitType());
    eqOrBlank(query, MakePartPriceCalcRow::getChildMaterialNo, row.getChildMaterialNo());
    eqOrBlank(query, MakePartPriceCalcRow::getScrapCode, row.getScrapCode());
    if (row.getSourceCostingRowId() == null)
      query.isNull(MakePartPriceCalcRow::getSourceCostingRowId);
    else query.eq(MakePartPriceCalcRow::getSourceCostingRowId, row.getSourceCostingRowId());
    List<MakePartPriceCalcRow> existingRows = calcRowMapper.selectList(query);
    if (existingRows == null || existingRows.isEmpty()) {
      return null;
    }
    return existingRows.get(0).getId();
  }

  private void upsertGapItems(List<MakePartPriceGapItem> gapItems) {
    for (MakePartPriceGapItem gapItem : gapItems) {
      Long existingId = findExistingGapId(gapItem);
      if (existingId == null) {
        gapItemMapper.insert(gapItem);
      } else {
        gapItem.setId(existingId);
        gapItemMapper.updateById(gapItem);
      }
    }
  }

  private Long findExistingGapId(MakePartPriceGapItem gapItem) {
    if (gapItem == null
        || !StringUtils.hasText(gapItem.getParentMaterialNo())
        || !StringUtils.hasText(gapItem.getMissingPriceRole())
        || !StringUtils.hasText(gapItem.getMissingMaterialNo())) {
      return null;
    }
    var query =
        Wrappers.lambdaQuery(MakePartPriceGapItem.class)
            .eq(MakePartPriceGapItem::getCalcBatchId, gapItem.getCalcBatchId())
            .eq(MakePartPriceGapItem::getOaNo, blankIfNull(gapItem.getOaNo()))
            .eq(MakePartPriceGapItem::getParentMaterialNo, trim(gapItem.getParentMaterialNo()))
            .eq(MakePartPriceGapItem::getMissingPriceRole, trim(gapItem.getMissingPriceRole()))
            .eq(
                MakePartPriceGapItem::getMissingMaterialNo,
                blankIfNull(gapItem.getMissingMaterialNo()))
            .orderByDesc(MakePartPriceGapItem::getId)
            .last("LIMIT 1");
    eqOrBlankGap(query, MakePartPriceGapItem::getChildMaterialNo, gapItem.getChildMaterialNo());
    List<MakePartPriceGapItem> existingRows = gapItemMapper.selectList(query);
    if (existingRows == null || existingRows.isEmpty()) {
      return null;
    }
    return existingRows.get(0).getId();
  }

  private void eqOrBlank(
      com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<MakePartPriceCalcRow> query,
      com.baomidou.mybatisplus.core.toolkit.support.SFunction<MakePartPriceCalcRow, ?> column,
      String value) {
    String trimmed = trim(value);
    if (trimmed == null) {
      query.and(q -> q.isNull(column).or().eq(column, ""));
    } else {
      query.eq(column, trimmed);
    }
  }

  private void eqOrBlankGap(
      com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<MakePartPriceGapItem> query,
      com.baomidou.mybatisplus.core.toolkit.support.SFunction<MakePartPriceGapItem, ?> column,
      String value) {
    String trimmed = trim(value);
    if (trimmed == null) {
      query.and(q -> q.isNull(column).or().eq(column, ""));
    } else {
      query.eq(column, trimmed);
    }
  }

  private List<MakePartPriceCalcRow> buildRowsForParent(
      String calcBatchId,
      BomCostingRow parent,
      String businessUnitType,
      String period,
      LocalDate quoteDate,
      LocalDateTime priceAsOfTime,
      MakePartGenerationPlan plan) {
    String parentCode = trim(parent.getMaterialCode());
    List<BomU9Source> children = plan.children(parent);
    if (children.isEmpty()) {
      MakePartPriceCalcRow missingBom = baseRow(calcBatchId, parent, businessUnitType);
      missingBom.setPricingMonth(period);
      missingBom.setPriceAsOfTime(priceAsOfTime);
      missingBom.setPriceScenarioType(scenarioType(plan.scenarioContext).name());
      missingBom.setItemProcessType(PROCESS_TYPE_UNKNOWN);
      missingBom.setStatus(STATUS_MISSING_BOM);
      missingBom.setRemark("缺 U9 直接子项(parent_material_no=" + parentCode + ")");
      return List.of(missingBom);
    }
    List<MakePartPriceCalcRow> rows = new ArrayList<>();
    boolean requireChildNetWeight = children.size() > 1;
    for (BomU9Source child : children) {
      rows.addAll(
          buildRowsForChild(
              calcBatchId,
              parent,
              child,
              businessUnitType,
              period,
              quoteDate,
              priceAsOfTime,
              requireChildNetWeight,
              plan));
    }
    return rows;
  }

  private List<MakePartPriceCalcRow> buildRowsForChild(
      String calcBatchId,
      BomCostingRow parent,
      BomU9Source child,
      String businessUnitType,
      String period,
      LocalDate quoteDate,
      LocalDateTime priceAsOfTime,
      boolean requireChildNetWeight,
      MakePartGenerationPlan plan) {
    var preview = plan.scenarioContext == null ? null : plan.scenarioContext.technicalInput();
    var technical = manufacturingInputs.forUsage(parent, child.getChildMaterialNo(), preview, plan.read);
    if (technical != null) {
      child = technicalChild(parent, technical.material());
    } else {
      technical = preview == null ? manufacturingInputs.forParentInPlan(parent, plan.read)
          : manufacturingInputs.forParent(parent, preview);
    }
    MakePartProcessTypeResult processType = processTypePolicy.resolve(child.getStockUnit());
    MakePartWeightResult weight;
    if (technical != null
        && technical.material().rawMaterialNo().equals(child.getChildMaterialNo())) {
      String selectedType = technical.material().evidence().processType();
      if (selectedType != null) processType = MakePartProcessTypeResult.of(selectedType, STATUS_OK, "技术补录加工方式");
      var input =
          com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingRules
              .calculationInput(technical.material());
      weight =
          MakePartWeightResult.of(
              parent.getMaterialCode(),
              child.getChildMaterialNo(),
              processType.getItemProcessType(),
              input.grossWeightG(),
              input.netWeightG(),
              STATUS_OK,
              "技术制造输入 version="
                  + technical.versionId()
                  + ", node="
                  + technical.material().parentSourceNodeId()
                  + ", net_length_mm="
                  + input.netLengthMm()
                  + ", purchasing_unit="
                  + input.purchasingUnit());
      var change = technical.material().evidence().netWeightChange();
      if (change != null) weight.setOriginalNetWeightG(change.beforeG());
    } else {
      weight = null;
    }
    // 公共生成和工作台生成都以父结算节点的组织取子件价格。
    PricePrepareScenarioContext parentScenario =
        plan.scenarioContext == null
            ? new PricePrepareScenarioContext(
                QuotePriceScenarioType.FINANCE_QUOTE_BASE,
                "MAKE_FINANCE_BASE",
                "MAKE_FINANCE_BASE",
                Map.of(),
                new com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext(
                    parent.getOaFormItemId()))
            : plan.scenarioContext;
    parentScenario = parentScenario.forOrganization(parent.getPriceOrgCode());
    var savedEvidence = technical != null && technical.material().rawMaterialNo().equals(child.getChildMaterialNo())
        ? technical.material().evidence() : null;
    MakePartMaterialPriceResolveResult rawPrice = savedEvidence != null && savedEvidence.manualRaw()
        ? priceResolveService.calculateDrawingUnitPrice(child.getChildMaterialNo(), technical.material().unit(),
            savedEvidence.rawMaterialSpec(), period, priceAsOfTime, parent.getOaNo(), businessUnitType, parentScenario,
            MakePartMaterialPriceResolveService.Purpose.MATERIAL)
        : resolveMaterialPrice(
            child.getChildMaterialNo(),
            period,
            quoteDate,
            priceAsOfTime,
            parent.getOaNo(),
            businessUnitType,
            parentScenario,
            MakePartMaterialPriceResolveService.Purpose.MATERIAL);
    if (weight == null) {
      var quotedWeight = MakePartProcessTypePolicy.PROCESS_TYPE_BLANK.equals(processType.getItemProcessType())
          ? com.sanhua.marketingcost.service.MakePartQuotedWeight.read(rawPrice, monthlyCodec, archivedQuoteWeights) : null;
      weight = quotedWeight == null
          ? weightService.resolveWeights(parent.getMaterialCode(), child, processType.getItemProcessType(),
              period, quoteDate, businessUnitType, requireChildNetWeight)
          : weightService.resolveWeights(parent.getMaterialCode(), child, processType.getItemProcessType(),
              period, quoteDate, businessUnitType, requireChildNetWeight, quotedWeight);
    }
    List<MaterialScrapRef> scraps = plan.scraps(child.getChildMaterialNo());
    boolean savedNoScrap = savedEvidence != null && (savedEvidence.manualScrap() || technical.originalMaterialNo() != null)
        && "NO_SCRAP_CONFIRMED".equals(savedEvidence.scrapStatus());
    if (savedEvidence != null && (savedEvidence.manualScrap() || technical.originalMaterialNo() != null)) {
      scraps = savedEvidence.scrapMappings().stream().map(mapping -> {
        var ref = new MaterialScrapRef();
        ref.setScrapCode(mapping.materialNo()); ref.setScrapName(mapping.name()); ref.setScrapUnit(mapping.unit());
        return ref;
      }).toList();
    }
    if (scraps.isEmpty()) {
      MakePartPriceCalcRow row =
          childBaseRow(
              calcBatchId,
              parent,
              child,
              businessUnitType,
              processType,
              weight,
              rawPrice,
              plan,
              technical);
      NoScrapConfirmResponse noScrapConfirmation =
          noScrapConfirmationService.findEffective(
              child.getChildMaterialNo(), period, businessUnitType);
      if (savedNoScrap || noScrapConfirmation != null) {
        row.setScrapCode("");
        row.setScrapName("人工确认无废料");
        row.setScrapPriceType("人工确认无废料");
        row.setScrapUnitPrice(BigDecimal.ZERO);
        row.setNoScrapConfirmed(true);
        row.setNoScrapConfirmationId(savedNoScrap ? null : noScrapConfirmation.getId());
        String weightStatus = weight.getStatus();
        if (com.sanhua.marketingcost.service.MakePartConsumption.nonWeightRaw(row)
            && row.getQtyPerParent() != null && row.getQtyPerParent().signum() >= 0) {
          row.setRecoveredScrapWeightG(BigDecimal.ZERO);
          weightStatus = STATUS_OK;
        }
        if (MakePartProcessTypePolicy.PROCESS_TYPE_BLANK.equals(processType.getItemProcessType())
            && MakePartPriceCalculator.STATUS_MISSING_WEIGHT.equals(weightStatus)
            && row.getGrossWeightG() == null && row.getNetWeightG() != null
            && row.getNetWeightG().signum() >= 0 && child.getQtyPerParent() != null
            && child.getQtyPerParent().signum() >= 0) {
          // 原有人工确认提供明确0废料重；件数毛坯仍可按本件净重加0反算。
          row.setGrossWeightG(row.getNetWeightG());
          weightStatus = STATUS_OK;
          row.setRemark(appendRemark(row.getRemark(), "人工确认无废料：毛重按本件净重加0g废料重反算"));
        }
        row.setStatus(firstNonOk(processType.getStatus(), weightStatus, priceSourceError(rawPrice, "RAW")));
        row.setRemark(appendRemark(row.getRemark(), savedNoScrap ? "本单技术补录确认无废料" : noScrapRemark(noScrapConfirmation)));
        return List.of(row);
      }
      String weightStatus = weight.isBlockedByMissingScrapMapping()
          ? MakePartPriceCalculator.STATUS_MISSING_SCRAP_MAPPING : weight.getStatus();
      row.setStatus(firstNonOk(processType.getStatus(), weightStatus, priceSourceError(rawPrice, "RAW")));
      if (!StringUtils.hasText(row.getStatus())) {
        row.setStatus(MakePartPriceCalculator.STATUS_MISSING_SCRAP_MAPPING);
      }
      row.setRemark(
          appendRemark(
              row.getRemark(), "缺废料映射(child_material_no=" + child.getChildMaterialNo() + ")"));
      return List.of(row);
    }
    List<MakePartPriceCalcRow> rows = new ArrayList<>();
    for (MaterialScrapRef scrap : scraps) {
      boolean declaredScrap = savedEvidence != null && technical.usesDeclaredScrapPrice();
      MakePartMaterialPriceResolveResult scrapPrice = declaredScrap
          ? priceResolveService.calculateDrawingUnitPrice(scrap.getScrapCode(), "KG",
              com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.scrapPriceSpecification(scrap.getScrapCode()),
              period, priceAsOfTime, parent.getOaNo(), businessUnitType, parentScenario, MakePartMaterialPriceResolveService.Purpose.SCRAP)
          : resolveMaterialPrice(
              scrap.getScrapCode(),
              period,
              quoteDate,
              priceAsOfTime,
              parent.getOaNo(),
              businessUnitType,
              parentScenario,
                MakePartMaterialPriceResolveService.Purpose.SCRAP);
      MakePartPriceCalcRow row =
          childBaseRow(
              calcBatchId,
              parent,
              child,
              businessUnitType,
              processType,
              weight,
              rawPrice,
              plan,
              technical);
      row.setScrapCode(trim(scrap.getScrapCode()));
      row.setScrapName(trim(scrap.getScrapName()));
      row.setScrapPriceType(scrapPrice == null ? null : scrapPrice.getPriceType());
      row.setScrapUnitPrice(scrapPrice == null ? null : scrapPrice.getUnitPrice());
      if (scrapPrice != null && scrapPrice.getEvidence() != null) {
        row.setScrapSourcePriceRecordId(scrapPrice.getEvidence().sourcePriceRecordId());
        row.setScrapSourcePriceBatchNo(scrapPrice.getEvidence().sourceBatchNo());
        row.setScrapInputSnapshotJson(scrapPrice.getEvidence().inputSnapshotJson());
      }
      if (technical != null
          && !ScrapPriceCalculationEvidence.isScrap(row.getScrapInputSnapshotJson())) {
        var converted = pricePerKg(row.getScrapUnitPrice(), row.getScrapInputSnapshotJson(), declaredScrap ? "KG" : scrap.getScrapUnit());
        row.setScrapUnitPrice(converted.price());
        row.setScrapInputSnapshotJson(converted.evidence());
      }
      row.setNoScrapConfirmed(false);
      row.setNoScrapConfirmationId(null);
      row.setStatus(firstNonOk(processType.getStatus(), weight.getStatus(),
          priceSourceError(rawPrice, "RAW"), priceSourceError(scrapPrice, "SCRAP")));
      row.setRemark(appendRemark(row.getRemark(), priceRemark("废料", scrapPrice)));
      rows.add(row);
    }
    return rows;
  }

  private String noScrapRemark(NoScrapConfirmResponse confirmation) {
    if (confirmation == null) {
      return null;
    }
    return "人工确认无废料，废料抵扣按0处理"
        + "(confirmation_id="
        + confirmation.getId()
        + ", confirmed_by="
        + blankIfNull(confirmation.getConfirmedBy())
        + ", confirmed_at="
        + (confirmation.getConfirmedAt() == null ? "" : confirmation.getConfirmedAt())
        + ")";
  }

  private MakePartPriceCalcRow childBaseRow(
      String calcBatchId,
      BomCostingRow parent,
      BomU9Source child,
      String businessUnitType,
      MakePartProcessTypeResult processType,
      MakePartWeightResult weight,
      MakePartMaterialPriceResolveResult rawPrice,
      MakePartGenerationPlan plan,
      com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.Input technical) {
    MakePartPriceCalcRow row = baseRow(calcBatchId, parent, businessUnitType);
    row.setPricingMonth(plan.period);
    row.setPriceAsOfTime(plan.priceAsOfTime);
    row.setPriceScenarioType(scenarioType(plan.scenarioContext).name());
    row.setItemProcessType(processType.getItemProcessType());
    row.setChildMaterialNo(trim(child.getChildMaterialNo()));
    row.setChildMaterialName(trim(child.getChildMaterialName()));
    row.setChildMaterialSpec(trim(child.getChildMaterialSpec()));
    row.setStockUnit(trim(child.getStockUnit()));
    row.setQtyPerParent(child.getQtyPerParent());
    row.setGrossWeightG(weight.getGrossWeightG());
    row.setNetWeightG(weight.getNetWeightG());
    row.setOriginalNetWeightG(weight.getOriginalNetWeightG());
    row.setRecoveredScrapWeightG(weight.getRecoveredScrapWeightG());
    row.setRawPriceType(rawPrice == null ? null : rawPrice.getPriceType());
    row.setRawUnitPrice(rawPrice == null ? null : rawPrice.getUnitPrice());
    if (rawPrice != null && rawPrice.getEvidence() != null) {
      row.setRawSourcePriceRecordId(rawPrice.getEvidence().sourcePriceRecordId());
      row.setRawSourcePriceBatchNo(rawPrice.getEvidence().sourceBatchNo());
      row.setRawInputSnapshotJson(rawPrice.getEvidence().inputSnapshotJson());
    }
    if (technical != null) {
      row.setDrawingNo(technical.material().evidence().parentDrawingNo());
      boolean blank = MakePartProcessTypePolicy.PROCESS_TYPE_BLANK.equals(technical.material().evidence().processType());
      if (!blank && !ScrapPriceCalculationEvidence.isScrap(row.getRawInputSnapshotJson())) {
        var converted = pricePerKg(row.getRawUnitPrice(), row.getRawInputSnapshotJson(), technical.material().unit());
        row.setRawUnitPrice(converted.price());
        row.setRawInputSnapshotJson(converted.evidence());
      }
      row.setStockUnit(blank ? technical.material().unit() : "kg");
      row.setQtyPerParent(blank ? BigDecimal.ONE : technical.material().grossWeightKg());
    }
    row.setOutsourceFee(BigDecimal.ZERO);
    row.setRemark(appendRemark(processType.getRemark(), weight.getRemark()));
    row.setRemark(appendRemark(row.getRemark(), priceRemark("原材料", rawPrice)));
    return row;
  }

  private record ConvertedPrice(BigDecimal price, String evidence) {}

  private ConvertedPrice pricePerKg(BigDecimal price, String encoded, String purchasingUnit) {
    MonthlyPreparationPrice input = StringUtils.hasText(encoded)
        ? monthlyCodec.decode(encoded, MonthlyPreparationPrice.class) : null;
    String unit = input == null ? purchasingUnit : input.request().family().unit();
    BigDecimal converted = com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingUnits.pricePerKg(price, unit);
    if (input != null) {
      BigDecimal multiplier = com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingUnits.pricePerKg(BigDecimal.ONE, unit);
      encoded = monthlyCodec.encode(input.withUnitPriceMultiplier(multiplier));
    }
    return new ConvertedPrice(converted, encoded);
  }

  private List<MakePartPriceGapItem> buildGapItems(
      List<MakePartPriceCalcRow> rows, LocalDateTime generatedAt) {
    if (rows == null || rows.isEmpty()) {
      return List.of();
    }
    List<MakePartPriceGapItem> gapItems = new ArrayList<>();
    for (MakePartPriceCalcRow row : rows) {
      if (row == null || !StringUtils.hasText(row.getChildMaterialNo())) {
        continue;
      }
      // 已有价格被退出供货、来源异常等规则挡住时，先处理来源，不能发起重复补价。
      if ("RAW_PRICE_ERROR".equals(row.getStatus()) || "SCRAP_PRICE_ERROR".equals(row.getStatus())) {
        continue;
      }
      // 缺价清单只沉淀后续 OA 补价输入：原材料价和废料价分开拆行，不在这里调用 OA。
      if (row.getRawUnitPrice() == null) {
        gapItems.add(
            gapItem(
                row,
                "RAW",
                row.getChildMaterialNo(),
                row.getChildMaterialName(),
                row.getRawPriceType(),
                "原材料价缺失(child_material_no=" + row.getChildMaterialNo() + ")",
                generatedAt));
      }
      if (StringUtils.hasText(row.getScrapCode()) && row.getScrapUnitPrice() == null) {
        gapItems.add(
            gapItem(
                row,
                "SCRAP",
                row.getScrapCode(),
                row.getScrapName(),
                row.getScrapPriceType(),
                "废料价缺失(scrap_code=" + row.getScrapCode() + ")",
                generatedAt));
      }
    }
    return gapItems;
  }

  private MakePartPriceGapItem gapItem(
      MakePartPriceCalcRow row,
      String missingPriceRole,
      String missingMaterialNo,
      String missingMaterialName,
      String priceType,
      String reason,
      LocalDateTime generatedAt) {
    MakePartPriceGapItem item = new MakePartPriceGapItem();
    item.setCalcBatchId(row.getCalcBatchId());
    item.setPricingMonth(row.getPricingMonth());
    item.setGeneratedAt(generatedAt);
    item.setOaNo(row.getOaNo());
    item.setBusinessUnitType(row.getBusinessUnitType());
    item.setParentMaterialNo(row.getParentMaterialNo());
    item.setParentMaterialName(row.getParentMaterialName());
    item.setChildMaterialNo(blankIfNull(row.getChildMaterialNo()));
    item.setChildMaterialName(row.getChildMaterialName());
    item.setChildMaterialSpec(row.getChildMaterialSpec());
    item.setScrapCode(blankIfNull(row.getScrapCode()));
    item.setScrapName(row.getScrapName());
    item.setMissingPriceRole(missingPriceRole);
    item.setMissingMaterialNo(blankIfNull(missingMaterialNo));
    item.setMissingMaterialName(trim(missingMaterialName));
    item.setPriceType(trim(priceType));
    item.setReason(reason);
    item.setOaPushStatus("NOT_PUSHED");
    return item;
  }

  private MakePartPriceCalcRow baseRow(
      String calcBatchId, BomCostingRow parent, String businessUnitType) {
    MakePartPriceCalcRow row = new MakePartPriceCalcRow();
    row.setCalcBatchId(calcBatchId);
    row.setSourceCostingRowId(parent.getId());
    row.setOaNo(blankIfNull(parent.getOaNo()));
    row.setBusinessUnitType(businessUnitType);
    row.setPriceScenarioType(QuotePriceScenarioType.OA_LOCKED.name());
    row.setParentMaterialNo(trim(parent.getMaterialCode()));
    row.setParentMaterialName(trim(parent.getMaterialName()));
    row.setDrawingNo(trim(parent.getMaterialSpec()));
    row.setChildMaterialNo("");
    row.setScrapCode("");
    row.setOutsourceFee(BigDecimal.ZERO);
    return row;
  }

  private MakePartGenerationPlan buildGenerationPlan(
      List<BomCostingRow> parents,
      String businessUnitType,
      String period,
      LocalDate quoteDate,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext) {
    MakePartGenerationPlan plan = new MakePartGenerationPlan(scenarioContext);
    plan.period = period;
    plan.priceAsOfTime = priceAsOfTime;
    if (parents == null || parents.isEmpty()) {
      return plan;
    }
    Map<Long, List<BomCostingRowSubRef>> rollupChildrenByRowId = loadSpecialRollupChildren(parents);
    for (BomCostingRow parent : parents) {
      List<BomU9Source> children = childrenForParent(parent, quoteDate, rollupChildrenByRowId,
          scenarioContext==null?null:scenarioContext.technicalInput(), plan.read);
      plan.childrenByParent.put(parent, children);
      for (BomU9Source child : children) {
        String childCode = trim(child.getChildMaterialNo());
        List<MaterialScrapRef> scraps =
            scrapMappingService.listMappings(childCode, businessUnitType, period);
        plan.scrapsByChild.put(childCode, scraps == null ? List.of() : scraps);
      }
    }
    return plan;
  }

  /** U9 和完整补录 BOM 共用第三步的结算范围。独立计价的兄弟件不能再次计入父件。 */
  private List<BomU9Source> childrenForParent(BomCostingRow parent,LocalDate quoteDate,
      Map<Long,List<BomCostingRowSubRef>> rollupChildrenByRowId,
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomCalculationInput input,
      TechnicalManufacturingInputs.Read read) {
    String parentCode = parent == null ? null : trim(parent.getMaterialCode());
    if (parentCode == null) {
      return List.of();
    }
    var completeChildren = input == null ? manufacturingInputs.completeBomChildrenInPlan(parent, read)
        : manufacturingInputs.completeBomChildren(parent, input);
    if (completeChildren != null) {
      return settlementChildren(parent, completeChildren, rollupChildrenByRowId);
    }
    // DRAWING: 是图库节点的内部核算身份，不能作为 U9 料号查询。
    List<BomU9Source> u9Children =
        parentCode.startsWith("DRAWING:") || parentCode.startsWith("DRAWING#")
            ? List.of()
            : sourceDataService.listDedupedChildren(
                parentCode, quoteDate, parent.getPriceOrgCode());
    List<BomU9Source> normalizedChildren = u9Children == null ? List.of() : u9Children;
    if (normalizedChildren.isEmpty()) {
      var materialInput = input==null?manufacturingInputs.forParentInPlan(parent, read):manufacturingInputs.forParent(parent,input);
      if (materialInput != null) {
        return List.of(technicalChild(parent, materialInput.material()));
      }
    }
    return settlementChildren(parent, normalizedChildren, rollupChildrenByRowId);
  }

  private static BomU9Source technicalChild(BomCostingRow parent,
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial material) {
    var child = new BomU9Source();
    child.setParentMaterialNo(parent.getMaterialCode());
    child.setChildMaterialNo(material.rawMaterialNo());
    child.setChildMaterialName(material.evidence().rawMaterialName());
    child.setChildMaterialSpec(material.evidence().rawMaterialSpec());
    child.setStockUnit(material.unit());
    child.setQtyPerParent(material.quantityPerParent());
    child.setPriceOrgCode(parent.getPriceOrgCode());
    return child;
  }

  private List<BomU9Source> settlementChildren(BomCostingRow parent, List<BomU9Source> children,
      Map<Long, List<BomCostingRowSubRef>> rollupChildrenByRowId) {
    if (!isSpecialRollupParent(parent)) return children;

    List<BomCostingRowSubRef> refs = parent.getCurrentSubRefs() != null
        ? parent.getCurrentSubRefs() : parent.getId() == null
            ? List.of()
            : rollupChildrenByRowId.getOrDefault(parent.getId(), List.of());
    if (refs.isEmpty() || children.isEmpty()) {
      return List.of();
    }

    Map<String, RollupChildSnapshot> snapshotsByCode = new LinkedHashMap<>();
    for (BomCostingRowSubRef ref : refs) {
      String childCode = ref == null ? null : trim(ref.getSubMaterialCode());
      if (childCode != null) {
        snapshotsByCode.computeIfAbsent(childCode, RollupChildSnapshot::new).accept(ref);
      }
    }
    if (snapshotsByCode.isEmpty()) {
      return List.of();
    }

    Map<String, BomU9Source> childrenByCode = new LinkedHashMap<>();
    for (BomU9Source child : children) {
      String childCode = child == null ? null : trim(child.getChildMaterialNo());
      if (childCode != null) {
        childrenByCode.putIfAbsent(childCode, child);
      }
    }

    List<BomU9Source> selected = new ArrayList<>();
    for (RollupChildSnapshot snapshot : snapshotsByCode.values()) {
      BomU9Source child = childrenByCode.get(snapshot.materialCode);
      if (child == null) {
        continue;
      }
      BigDecimal normalizedQtyPerParent =
          snapshot.resolveQtyPerParent(parent.getQtyPerTop(), child.getQtyPerParent());
      if (normalizedQtyPerParent != null) {
        child.setQtyPerParent(normalizedQtyPerParent);
      }
      if (!StringUtils.hasText(child.getChildMaterialName())
          && StringUtils.hasText(snapshot.materialName)) {
        child.setChildMaterialName(snapshot.materialName);
      }
      selected.add(child);
    }
    return selected;
  }

  private Map<Long, List<BomCostingRowSubRef>> loadSpecialRollupChildren(
      List<BomCostingRow> parents) {
    List<Long> rowIds =
        (parents == null ? List.<BomCostingRow>of() : parents)
            .stream()
                .filter(this::isSpecialRollupParent)
                .filter(parent -> parent.getCurrentSubRefs() == null)
                .map(BomCostingRow::getId)
                .filter(java.util.Objects::nonNull)
                .distinct()
                .toList();
    if (rowIds.isEmpty()) {
      return Map.of();
    }
    List<BomCostingRowSubRef> refs = bomCostingRowSubRefMapper.selectSpecialRollupChildren(rowIds);
    if (refs == null || refs.isEmpty()) {
      return Map.of();
    }
    Map<Long, List<BomCostingRowSubRef>> result = new LinkedHashMap<>();
    for (BomCostingRowSubRef ref : refs) {
      if (ref != null && ref.getCostingRowId() != null) {
        result.computeIfAbsent(ref.getCostingRowId(), ignored -> new ArrayList<>()).add(ref);
      }
    }
    return result;
  }

  private boolean isSpecialRollupParent(BomCostingRow parent) {
    return parent != null
        && ROW_TYPE_SPECIAL_ROLLUP_PARENT.equals(trim(parent.getSettlementRowType()));
  }

  private MakePartMaterialPriceResolveResult resolveMaterialPrice(
      String materialCode,
      String period,
      LocalDate quoteDate,
      LocalDateTime priceAsOfTime,
      String oaNo,
      String businessUnitType,
      PricePrepareScenarioContext scenarioContext,
      MakePartMaterialPriceResolveService.Purpose purpose) {
    return priceResolveService.calculateMaterialUnitPrice(
        materialCode, period, quoteDate, priceAsOfTime, oaNo, businessUnitType, scenarioContext, purpose);
  }

  private QuotePriceScenarioType scenarioType(PricePrepareScenarioContext scenarioContext) {
    return scenarioContext == null || scenarioContext.scenarioType() == null
        ? QuotePriceScenarioType.FINANCE_QUOTE_BASE
        : scenarioContext.scenarioType();
  }

  private MakePartPriceGenerateResponse summarize(
      String calcBatchId, int parentCount, List<MakePartPriceCalcRow> rows) {
    Map<String, Integer> statusSummary = new LinkedHashMap<>();
    for (MakePartPriceCalcRow row : rows) {
      String status = StringUtils.hasText(row.getStatus()) ? row.getStatus() : "UNKNOWN";
      statusSummary.merge(status, 1, Integer::sum);
    }
    int okCount = statusSummary.getOrDefault(STATUS_OK, 0);
    int errorCount = rows.size() - okCount;
    MakePartPriceGenerateResponse response =
        new MakePartPriceGenerateResponse(
            calcBatchId, parentCount, rows.size(), okCount, 0, errorCount);
    response.setTotalCount(rows.size());
    response.setStatusSummary(statusSummary);
    return response;
  }

  private String priceSourceError(MakePartMaterialPriceResolveResult price, String role) {
    return price == null || (!STATUS_OK.equals(price.getStatus()) && !"MISSING_PRICE".equals(price.getStatus()))
        ? role + "_PRICE_ERROR" : null;
  }

  private String firstNonOk(String... statuses) {
    for (String status : statuses) {
      if (StringUtils.hasText(status) && !STATUS_OK.equals(status)) {
        return status;
      }
    }
    return null;
  }

  private String priceRemark(String label, MakePartMaterialPriceResolveResult price) {
    if (price == null) {
      return label + "价格结果为空";
    }
    if (STATUS_OK.equals(price.getStatus())) {
      return price.getRemark();
    }
    return label
        + "取价异常(status="
        + price.getStatus()
        + ", material_code="
        + price.getMaterialCode()
        + "): "
        + price.getRemark();
  }

  private LocalDate quoteDate(String period) {
    if (StringUtils.hasText(period)) {
      try {
        return YearMonth.parse(period.trim()).atEndOfMonth();
      } catch (DateTimeParseException ignored) {
        return LocalDate.now();
      }
    }
    return LocalDate.now();
  }

  private LocalDateTime priceAsOfTime(String period, LocalDateTime requestedPriceAsOfTime) {
    if (requestedPriceAsOfTime != null) {
      return requestedPriceAsOfTime;
    }
    // 历史兼容入口未传取价时点时仍使用期间月末；报价价格准备会显式传入批次锁定时点。
    return quoteDate(period).atTime(LocalTime.of(23, 59, 59));
  }

  private String pricingPeriod(String period) {
    return StringUtils.hasText(period) ? period.trim() : YearMonth.now().toString();
  }

  private String newCalcBatchId() {
    // 每次生成保留独立批次，便于追溯当时公式、价格来源和异常数据。
    return "MPPG-" + UUID.randomUUID();
  }

  private String appendRemark(String first, String second) {
    if (!StringUtils.hasText(first)) {
      return StringUtils.hasText(second) ? second : null;
    }
    if (!StringUtils.hasText(second)) {
      return first;
    }
    return first + "；" + second;
  }

  private String trim(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }

  private String blankIfNull(String value) {
    String trimmed = trim(value);
    return trimmed == null ? "" : trimmed;
  }

  private record ParentIdentity(
      String oaNo, Long itemId, String month, String path, String materialCode) {}

  private static class MakePartGenerationPlan {
    private String period;
    private LocalDateTime priceAsOfTime;
    private final PricePrepareScenarioContext scenarioContext;
    private final TechnicalManufacturingInputs.Read read;

    private MakePartGenerationPlan(PricePrepareScenarioContext scenario) {
      scenarioContext = scenario;
      read = scenario == null ? new TechnicalManufacturingInputs.Read() : scenario.manufacturingRead();
    }
    private final Map<BomCostingRow, List<BomU9Source>> childrenByParent = new LinkedHashMap<>();
    private final Map<String, List<MaterialScrapRef>> scrapsByChild = new LinkedHashMap<>();

    private List<BomU9Source> children(BomCostingRow parent) {
      return childrenByParent.getOrDefault(parent, List.of());
    }

    private List<MaterialScrapRef> scraps(String childCode) {
      return scrapsByChild.getOrDefault(childCode, List.of());
    }
  }

  private static final class RollupChildSnapshot {
    private final String materialCode;
    private String materialName;
    private BigDecimal firstQtyPerParent;
    private BigDecimal totalQtyPerTop;

    private RollupChildSnapshot(String materialCode) {
      this.materialCode = materialCode;
    }

    private void accept(BomCostingRowSubRef ref) {
      if (ref == null) {
        return;
      }
      if (!StringUtils.hasText(materialName) && StringUtils.hasText(ref.getSubMaterialName())) {
        materialName = ref.getSubMaterialName().trim();
      }
      if (firstQtyPerParent == null && ref.getSubQtyPerParent() != null) {
        firstQtyPerParent = ref.getSubQtyPerParent();
      }
      if (ref.getSubQtyPerTop() != null) {
        totalQtyPerTop =
            totalQtyPerTop == null
                ? ref.getSubQtyPerTop()
                : totalQtyPerTop.add(ref.getSubQtyPerTop());
      }
    }

    private BigDecimal resolveQtyPerParent(BigDecimal parentQtyPerTop, BigDecimal u9QtyPerParent) {
      BigDecimal fallback = firstQtyPerParent == null ? u9QtyPerParent : firstQtyPerParent;
      return RollupQuantityNormalizer.perParent(totalQtyPerTop, parentQtyPerTop, fallback);
    }
  }

  private record MakePartCalculation(
      String calcBatchId, int parentCount, List<MakePartPriceCalcRow> rows) {}
}
