package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.priceprepare.MakePartPricePrepareResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePreparePlanItem;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.service.MakePartPriceCalculator;
import com.sanhua.marketingcost.service.MakePartPriceGenerationService;
import com.sanhua.marketingcost.service.MakePartPricePrepareStrategy;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

@Service
public class MakePartPricePrepareStrategyImpl implements MakePartPricePrepareStrategy {

  static final String STATUS_READY = "READY";
  static final String STATUS_MISSING_STRUCTURE = "MISSING_STRUCTURE";
  static final String STATUS_MISSING_PRICE = "MISSING_PRICE";
  static final String STATUS_FAILED = "FAILED";
  static final String GAP_TYPE_MISSING_STRUCTURE = "MISSING_STRUCTURE";
  static final String GAP_TYPE_MISSING_PRICE = "MISSING_PRICE";
  static final String STATUS_OK = MakePartPriceCalculator.STATUS_OK;
  static final String STATUS_MISSING_BOM = "MISSING_BOM";

  private final MakePartPriceGenerationService generationService;
  private final MakePartCalculationEvidence evidence;
  private final MonthlyPriceDocumentCodec monthlyCodec;

  public MakePartPricePrepareStrategyImpl(
      MakePartPriceGenerationService generationService, com.fasterxml.jackson.databind.ObjectMapper json) {
    this.generationService = generationService;
    this.evidence = new MakePartCalculationEvidence(json);
    this.monthlyCodec = new MonthlyPriceDocumentCodec(json);
  }

  @Override
  public MakePartPricePrepareResult prepare(
      String oaNo,
      String businessUnitType,
      String periodMonth,
      PricePreparePlanItem planItem) {
    return prepare(oaNo, businessUnitType, periodMonth, null, planItem);
  }

  @Override
  public MakePartPricePrepareResult prepare(
      String oaNo,
      String businessUnitType,
      String periodMonth,
      LocalDateTime priceAsOfTime,
      PricePreparePlanItem planItem) {
    return prepare(
        oaNo, businessUnitType, periodMonth, priceAsOfTime, null, planItem);
  }

  @Override
  public MakePartPricePrepareResult prepare(
      String oaNo,
      String businessUnitType,
      String periodMonth,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext,
      PricePreparePlanItem planItem) {
    return execute(
        oaNo,
        businessUnitType,
        periodMonth,
        priceAsOfTime,
        scenarioContext,
        planItem,
        true);
  }

  @Override
  public MakePartPricePrepareResult calculate(
      String oaNo,
      String businessUnitType,
      String periodMonth,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext,
      PricePreparePlanItem planItem) {
    return execute(
        oaNo,
        businessUnitType,
        periodMonth,
        priceAsOfTime,
        scenarioContext,
        planItem,
        false);
  }

  private MakePartPricePrepareResult execute(
      String oaNo,
      String businessUnitType,
      String periodMonth,
      LocalDateTime priceAsOfTime,
      PricePrepareScenarioContext scenarioContext,
      PricePreparePlanItem planItem,
      boolean persist) {
    String parentMaterialNo = planItem == null ? null : trimToNull(planItem.getMaterialCode());
    String normalizedOaNo = trimToNull(oaNo);
    String normalizedBusinessUnitType = trimToNull(businessUnitType);
    String normalizedPeriod = trimToNull(periodMonth);
    if (parentMaterialNo == null) {
      return MakePartPricePrepareResult.notReady(
          STATUS_FAILED,
          "自制件价格准备缺料号，无法检查生成结果",
          List.of(new MakePartPricePrepareResult.Gap(
              GAP_TYPE_MISSING_STRUCTURE, "", "lp_bom_costing_row", "自制件价格准备缺料号")));
    }
    if (normalizedOaNo == null || normalizedBusinessUnitType == null || normalizedPeriod == null) {
      return MakePartPricePrepareResult.notReady(
          STATUS_FAILED,
          "自制件价格准备缺 OA、业务单元或期间上下文",
          List.of(new MakePartPricePrepareResult.Gap(
              GAP_TYPE_MISSING_STRUCTURE,
              parentMaterialNo,
              "PricePrepareService",
              "自制件价格准备缺 OA、业务单元或期间上下文")));
    }

    var parent = planItem.getBomRow();
    if (parent == null || !normalizedOaNo.equals(parent.getOaNo())
        || !normalizedBusinessUnitType.equals(parent.getBusinessUnitType())
        || !normalizedPeriod.equals(parent.getPeriodMonth()) || !parentMaterialNo.equals(parent.getMaterialCode())) {
      throw new IllegalArgumentException("制造件计划行与本报价、月份或业务单元不一致");
    }
    if (scenarioContext == null) scenarioContext = PricePrepareScenarioContext.oaLocked(
        parent.getOaFormItemId(), parent.getPriceOrgCode());
    var rows = generationService.calculateForBomRow(parent, priceAsOfTime, scenarioContext, persist);
    var ready = rows.stream().filter(row -> STATUS_OK.equals(row.getStatus())
        && Boolean.TRUE.equals(row.getPriceComplete()) && row.getParentTotalCostPrice() != null).findFirst();
    if (ready.isPresent() && rows.stream().allMatch(row -> STATUS_OK.equals(row.getStatus()))) {
      var session = scenarioContext.monthlyPrices().get();
      if (session != null && parent.getQtyPerTop() != null && parent.getQtyPerTop().signum() > 0) {
        var linkage = new ManufacturingPriceLinkage(monthlyCodec);
        var missing = new java.util.LinkedHashMap<String, MakePartPricePrepareResult.Gap>();
        for (var row : rows) {
          if (!linkage.missing(row, session.customerPrices())) continue;
          String code = row.getChildMaterialNo();
          String name = trimToNull(row.getChildMaterialName());
          String label = name == null ? code : name + "（" + code + "）";
          var gap = new MakePartPricePrepareResult.Gap(GAP_TYPE_MISSING_PRICE, code, name,
              "lp_price_linked_item", label + ManufacturingPriceLinkage.INSTRUCTION);
          gap.setReasonCode(ManufacturingPriceLinkage.REQUIRED);
          missing.putIfAbsent(code, gap);
        }
        if (!missing.isEmpty()) return MakePartPricePrepareResult.notReady(
            STATUS_MISSING_PRICE, missing.firstEntry().getValue().getMessage(), List.copyOf(missing.values()));
      }
      recordBaseUses(parent, rows, scenarioContext);
      var result = readyResult(ready.get(), planItem, "本报价制造节点价格计算完成");
      result.setInputSnapshotJson(evidence.capture(parent, rows));
      return result;
    }
    var gaps = buildGaps(parentMaterialNo, parent.getPath(), rows);
    return MakePartPricePrepareResult.notReady(hasOnlyStructureGaps(gaps) ? STATUS_MISSING_STRUCTURE : STATUS_MISSING_PRICE,
        "本报价制造节点尚有未解决输入", gaps);
  }

  private void recordBaseUses(com.sanhua.marketingcost.entity.BomCostingRow parent,
      List<MakePartPriceCalcRow> rows, PricePrepareScenarioContext scenario) {
    var session = java.util.Objects.requireNonNull(scenario.monthlyPrices().get(), "制造件缺少月价输入会话");
    var parentQuantity = java.util.Objects.requireNonNull(parent.getQtyPerTop(), "制造件缺少实际用量");
    String parentPath = MonthlyBomPricingScope.pathKey(parent.getPath());
    for (int index = 0; index < rows.size(); index++) {
      var row = rows.get(index);
      String path = parentPath + "/make-" + index;
      BigDecimal rawQuantity = com.sanhua.marketingcost.service.MakePartConsumption.rawQuantity(row);
      consumeBase(session, scenario, row.getRawInputSnapshotJson(), row.getRawUnitPrice(),
          path + "/raw", rawQuantity.multiply(parentQuantity));
      if (!Boolean.TRUE.equals(row.getNoScrapConfirmed())) {
        BigDecimal scrapQuantity = com.sanhua.marketingcost.service.MakePartConsumption.scrapQuantityKg(row);
        consumeBase(session, scenario, row.getScrapInputSnapshotJson(), row.getScrapUnitPrice(),
            path + "/scrap", scrapQuantity.multiply(parentQuantity));
      }
    }
  }

  private void consumeBase(QuotationPriceSession session, PricePrepareScenarioContext scenario,
      String encoded, BigDecimal calculatedPrice, String path, BigDecimal quantity) {
    var captured = monthlyCodec.decode(encoded, MonthlyPreparationPrice.class);
    var expected = scenario.scenarioType() == com.sanhua.marketingcost.enums.QuotePriceScenarioType.FINANCE_QUOTE_BASE
        ? captured.financialPrice() : captured.customerPrice();
    if (calculatedPrice == null || expected.multiply(captured.unitPriceMultiplier()).compareTo(calculatedPrice) != 0)
      throw new IllegalArgumentException("制造件基础价格与捕获月价不一致");
    if (quantity.signum() != 0) session.consume(path, captured.value(), quantity.abs().multiply(captured.unitPriceMultiplier()));
  }

  private MakePartPricePrepareResult readyResult(
      MakePartPriceCalcRow row, PricePreparePlanItem planItem, String message) {
    BigDecimal amount = quantity(planItem) == null
        ? null
        : row.getParentTotalCostPrice().multiply(quantity(planItem));
    return MakePartPricePrepareResult.ready(
        row.getParentTotalCostPrice(),
        amount,
        row.getId(),
        message);
  }

  private List<MakePartPricePrepareResult.Gap> buildGaps(
      String parentMaterialNo, String parentPath, List<MakePartPriceCalcRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return List.of(new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_STRUCTURE,
          parentMaterialNo,
          "lp_make_part_price_calc_row",
          "缺制造件价格生成结果"));
    }
    List<MakePartPricePrepareResult.Gap> gaps = new ArrayList<>();
    Set<String> dedupe = new LinkedHashSet<>();
    for (MakePartPriceCalcRow row : rows) {
      if (row == null || STATUS_OK.equals(row.getStatus())) {
        continue;
      }
      MakePartPricePrepareResult.Gap gap = gapFromRow(parentMaterialNo, parentPath, row);
      String key = gap.getGapType() + "|" + gap.getGapMaterialCode() + "|" + gap.getReasonCode() + "|" + gap.getSourceTable();
      if (dedupe.add(key)) {
        gaps.add(gap);
      }
    }
    if (gaps.isEmpty()) {
      gaps.add(new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_STRUCTURE,
          parentMaterialNo,
          "lp_make_part_price_calc_row",
          "制造件价格生成结果未完成或缺父件汇总价"));
    }
    return gaps;
  }

  private MakePartPricePrepareResult.Gap gapFromRow(
      String parentMaterialNo, String parentPath, MakePartPriceCalcRow row) {
    String status = trimToNull(row.getStatus());
    String message = com.sanhua.marketingcost.service.costing.FinanceCostingMessages.manufacturingGap(row);
    if ("RAW_PRICE_ERROR".equals(status) || "SCRAP_PRICE_ERROR".equals(status)) {
      boolean raw = "RAW_PRICE_ERROR".equals(status);
      var gap = new MakePartPricePrepareResult.Gap("PRICE_SOURCE_ERROR",
          raw ? row.getChildMaterialNo() : row.getScrapCode(),
          raw ? row.getChildMaterialName() : row.getScrapName(), "lp_make_part_price_calc_row", message);
      gap.setReasonCode(status);
      return gap;
    }
    if (STATUS_MISSING_BOM.equals(status)) {
      return new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_STRUCTURE,
          parentMaterialNo,
          row.getParentMaterialName(),
          "lp_bom_u9_source",
          message);
    }
    if (MakePartPriceCalculator.STATUS_MISSING_WEIGHT.equals(status)) {
      String hierarchy = TechnicalBomPreparationSource.hierarchyFromPath(parentPath);
      return new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_STRUCTURE,
          firstText(row.getChildMaterialNo(), parentMaterialNo),
          row.getChildMaterialName(),
          "MakePartWeightService",
          hierarchy == null ? message : "BOM " + hierarchy + " " + message);
    }
    if (MakePartPriceCalculator.STATUS_MISSING_SCRAP_MAPPING.equals(status)) {
      return new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_STRUCTURE,
          firstText(row.getChildMaterialNo(), parentMaterialNo),
          row.getChildMaterialName(),
          "lp_material_scrap_ref",
          message);
    }
    if (MakePartPriceCalculator.STATUS_MISSING_RAW_PRICE.equals(status)) {
      var gap = new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_PRICE,
          firstText(row.getChildMaterialNo(), parentMaterialNo),
          row.getChildMaterialName(),
          "lp_make_part_price_gap_item",
          message);
      gap.setReasonCode(MakePartPriceCalculator.STATUS_MISSING_RAW_PRICE);
      return gap;
    }
    if (MakePartPriceCalculator.STATUS_MISSING_SCRAP_PRICE.equals(status)) {
      var gap = new MakePartPricePrepareResult.Gap(
          GAP_TYPE_MISSING_PRICE,
          firstText(row.getScrapCode(), parentMaterialNo),
          row.getScrapName(),
          "lp_make_part_price_gap_item",
          message);
      gap.setReasonCode(MakePartPriceCalculator.STATUS_MISSING_SCRAP_PRICE);
      return gap;
    }
    return new MakePartPricePrepareResult.Gap(
        GAP_TYPE_MISSING_STRUCTURE,
        parentMaterialNo,
        row.getParentMaterialName(),
        "lp_make_part_price_calc_row",
        message);
  }

  private boolean hasOnlyStructureGaps(List<MakePartPricePrepareResult.Gap> gaps) {
    if (gaps == null || gaps.isEmpty()) {
      return true;
    }
    for (MakePartPricePrepareResult.Gap gap : gaps) {
      if (gap != null && GAP_TYPE_MISSING_PRICE.equals(gap.getGapType())) {
        return false;
      }
    }
    return true;
  }

  private BigDecimal quantity(PricePreparePlanItem planItem) {
    return planItem == null || planItem.getBomRow() == null ? null : planItem.getBomRow().getQtyPerTop();
  }

  private String firstText(String... values) {
    if (values == null) {
      return null;
    }
    for (String value : values) {
      String trimmed = trimToNull(value);
      if (trimmed != null) {
        return trimmed;
      }
    }
    return null;
  }

  private String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }
}
