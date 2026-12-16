package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGapPageResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation;
import com.sanhua.marketingcost.service.pricing.*;
import com.sanhua.marketingcost.service.scrap.*;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.Test;

class ManufacturingPriceLinkageTest {
  private final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  private final MonthlyPriceDocumentCodec codec = new MonthlyPriceDocumentCodec(json);
  private final ManufacturingPriceLinkage guard = new ManufacturingPriceLinkage(codec);
  private final CustomerMaterialPrices high = customer(120000);

  @Test void onlyTheActualPairWithHigherCustomerCopperAndIncreasingRecoveryBlocks() {
    for (var kind : List.of("ODS_ORDER", "ODS_TIER", "PURCHASE_FIXED", "TECH_FIXED", "INVOICE", "SETTLE_FIXED", "RANGE_QTY")) {
      var row = row(kind);
      assertThat(guard.missing(row, high)).as(kind).isTrue();
      assertThat(guard.missing(row, customer(90000))).isFalse();
      assertThat(guard.missing(row, customer(80000))).isFalse();
      assertThat(guard.missing(row, CustomerMaterialPrices.copperAndZinc(null, null))).isFalse();
    }
    var row = row("ODS_ORDER");
    row.setScrapInputSnapshotJson(price("SCRAP", scrap(2L), 1L, 10, 10));
    assertThat(guard.missing(row, high)).isFalse();
    row.setScrapInputSnapshotJson(price("SCRAP", scrap(1L), 1L, 10, 15));
    assertThat(guard.missing(row, high)).as("unselected Cu candidate").isFalse();
  }

  @Test void alreadyLinkedOrMovingInputsAndExcludedRecoveryAreLeftAlone() {
    for (var kind : List.of("LINKED", "RANGE_FACTOR", "RANGE_LEGACY_FACTOR", "SETTLE_LINKED", "LINKED_LEGACY"))
      assertThat(guard.missing(row(kind), high)).as(kind).isFalse();
    var row = row("PURCHASE_FIXED");
    row.setRawInputSnapshotJson(price("STRIP", Map.of("sourceKind", "PURCHASE_FIXED"), 2L, 10, 12));
    assertThat(guard.missing(row, high)).isFalse();
    row = row("PURCHASE_FIXED");
    row.setNetWeightG(row.getGrossWeightG());
    assertThat(guard.missing(row, high)).isFalse();
    row.setNetWeightG(BigDecimal.TEN);
    assertThat(guard.missing(row, high)).isFalse();
    row.setNetWeightG(BigDecimal.ONE);
    row.setNoScrapConfirmed(true);
    assertThat(guard.missing(row, high)).isFalse();
    row.setNoScrapConfirmed(false);
    row.setRecoveredScrapWeightG(BigDecimal.ZERO);
    assertThat(guard.missing(row, high)).isFalse();
  }

  @Test void savedSuccessfulPreparationIsRecheckedOnlyWhenTheSamePairWasUsed() {
    var item = new PricePrepareItem();
    item.setResultRefType("MAKE_PART_PRICE");
    item.setQuantity(BigDecimal.ONE);
    for (var kind : List.of("ODS_ORDER", "LINKED")) {
      item.setInputSnapshotJson(codec.unwrap(codec.encode(Map.of(
          "calculatorVersion", "MAKE_PART_V1", "rows", List.of(row(kind))))));
      assertThat(guard.affectsSavedPreparation(item, high)).isEqualTo(kind.equals("ODS_ORDER"));
      assertThat(guard.affectsSavedPreparation(item, customer(90000))).isFalse();
    }
  }

  @Test void summaryIdentifiesEachRawMaterialOnceAndKeepsOtherGaps() {
    var response = new QuotePricePrepareWorkbenchResponse();
    var strip = gap("STRIP", "铜带");
    response.setGaps(new PricePrepareGapPageResponse(2, List.of(strip, gap("STRIP", "铜带"))));
    assertThat(PricePrepareGapPresentation.summary(response, "")).isEqualTo(
        "铜带（STRIP）未采用联动价。请财务补录联动价格表后重新核算。");
    assertThat(strip.getDisplayAction()).isEqualTo("补录联动价格表");
    assertThat(PricePrepareGapPresentation.blockingCode(response)).isEqualTo("PRICE_MISSING");
    var other = new PricePrepareGap();
    other.setGapType("MISSING_PRICE");
    other.setGapMaterialCode("OTHER");
    response.setGaps(new PricePrepareGapPageResponse(3, List.of(strip, gap("WIRE", "导线"), other)));
    assertThat(PricePrepareGapPresentation.summary(response, "")).contains("铜带（STRIP）、导线（WIRE）", "OTHER");
  }

  private PricePrepareGap gap(String code, String name) {
    var gap = new PricePrepareGap();
    gap.setGapMaterialCode(code);
    gap.setMaterialName(name);
    gap.setGapType("MISSING_PRICE");
    gap.setReasonCode(ManufacturingPriceLinkage.REQUIRED);
    gap.setMessage(name + "（" + code + "）" + ManufacturingPriceLinkage.INSTRUCTION);
    return gap;
  }

  private static CustomerMaterialPrices customer(int copper) {
    return CustomerMaterialPrices.copperAndZinc(BigDecimal.valueOf(copper), null);
  }

  private MakePartPriceCalcRow row(String kind) {
    var row = new MakePartPriceCalcRow();
    row.setChildMaterialNo("STRIP");
    row.setChildMaterialName("铜带");
    row.setGrossWeightG(new BigDecimal("2.2"));
    row.setNetWeightG(new BigDecimal("1.6"));
    row.setRawInputSnapshotJson(price("STRIP", Map.of("sourceKind", kind), null, 20, 20));
    row.setScrapInputSnapshotJson(price("SCRAP", scrap(2L), 1L, 10, 15));
    return row;
  }

  private String price(String code, Object source, Long id, int before, int after) {
    var request = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.of(2026, 12),
        "COMMERCIAL", code, null, "KG", "CNY", TaxBasis.EXCLUDED, null), "210", NonCuConditions.empty(), BigDecimal.ONE);
    var fact = MonthlyAdoptionPlan.PriceFact.normal(BigDecimal.valueOf(before),
        MonthlyAdoptionPlan.SourceEvidence.ofJson(codec.unwrap(codec.encode(source))), Set.of());
    var selected = new MonthlyAdoptionPlan.Selection(id, new MonthlyPriceCoverage(
        Set.of("210"), QuantityInterval.all(), ConditionDomain.any()), fact);
    return codec.encode(MonthlyPreparationPrice.read(new QuotationPriceSession.Value(
        request, selected, BigDecimal.valueOf(before), BigDecimal.valueOf(after))));
  }

  private MonthlyScrapPriceSource.Snapshot scrap(long selected) {
    var scope = new FactorPriceScope("COMMERCIAL", "210", "2026-12", "DEFAULT", FactorPriceScope.Condition.GENERAL);
    var value = new FactorPriceSnapshot.FactorValue(1L, 2L, "铜", "Cu", new BigDecimal("90"), "元/千克", true, List.of());
    var finance = new FactorPriceSnapshot(scope, 1L, 1, "test", "sha", "hash",
        Map.of(PriceFactorContext.COPPER, value), List.of("DEFAULT"), "test", null, null);
    var factors = new PriceFactorContext("SCRAP", new PriceMonthSelection("2026-12", "2026-12"), finance, null);
    var candidates = new ArrayList<MonthlyScrapPriceSource.Calculation>();
    for (long id = 1; id <= 2; id++) {
      var rule = new ScrapPriceRule("SCRAP", "边料", "", "KG", null, null, "LINKED", null,
          "[X]", "[X]", Map.of("X", id == 2 ? PriceFactorContext.COPPER : "AVG|A00"));
      var input = new ScrapPriceCalculator.Input(rule, Map.of(), factors, "hash", "{}");
      var source = new ScrapPrice();
      source.setId(id);
      candidates.add(new MonthlyScrapPriceSource.Calculation(source, input, BigDecimal.TEN));
    }
    var source = new MonthlyScrapPriceSource.Source(candidates.get((int) selected - 1).original(), candidates, List.of(), "SINGLE");
    return new MonthlyScrapPriceSource.Snapshot(1, "SCRAP_PRICE", "2026-12", source, null);
  }
}
