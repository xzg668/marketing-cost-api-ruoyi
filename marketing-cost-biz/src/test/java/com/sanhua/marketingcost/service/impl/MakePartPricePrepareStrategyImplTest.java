package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.dto.priceprepare.PricePreparePlanItem;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.service.MakePartPriceGenerationService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class MakePartPricePrepareStrategyImplTest {
  final MakePartPriceGenerationService generation = mock(MakePartPriceGenerationService.class);
  final MakePartPricePrepareStrategyImpl service = new MakePartPricePrepareStrategyImpl(generation,
      new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());

  @Test void readyRowsWithoutCapturedMonthlyInputsCannotBePublished() {
    var item = item(); var ready = row("OK", "RAW", "SCRAP");
    ready.setPriceComplete(true); ready.setParentTotalCostPrice(new BigDecimal(".965"));
    when(generation.calculateForBomRow(eq(item.getBomRow()), isNull(), any(), eq(true))).thenReturn(List.of(ready));
    assertThatThrownBy(() -> service.prepare("OA", "COMMERCIAL", "2026-09", item))
        .hasMessageContaining("月价输入会话");
  }

  @Test void readonlyAndFinanceScenarioReachSameNodeWithExactContext() {
    var item = item(); var ready = row("MISSING_RAW_PRICE", "RAW", "SCRAP");
    ready.setPriceComplete(true); ready.setParentTotalCostPrice(BigDecimal.ONE);
    var time = LocalDateTime.of(2026,9,17,10,0);
    var context = new PricePrepareScenarioContext(QuotePriceScenarioType.FINANCE_QUOTE_BASE, "GROUP", "PPR", Map.of("Cu",new BigDecimal("90")));
    when(generation.calculateForBomRow(item.getBomRow(), time, context, false)).thenReturn(List.of(ready));
    assertThat(service.calculate("OA", "COMMERCIAL", "2026-09", time, context, item).getStatus()).isEqualTo("MISSING_PRICE");
    verify(generation).calculateForBomRow(item.getBomRow(), time, context, false);
  }

  @ParameterizedTest
  @CsvSource({"MISSING_RAW_PRICE,MISSING_PRICE,RAW", "MISSING_SCRAP_PRICE,MISSING_PRICE,SCRAP", "MISSING_WEIGHT,MISSING_STRUCTURE,RAW", "MISSING_SCRAP_MAPPING,MISSING_STRUCTURE,RAW", "MISSING_BOM,MISSING_STRUCTURE,MAKE"})
  void identifiesActualMissingMaterial(String upstream, String status, String code) {
    var item = item();
    when(generation.calculateForBomRow(any(), any(), any(), eq(true))).thenReturn(List.of(row(upstream,"RAW","SCRAP")));
    var result = service.prepare("OA", "COMMERCIAL", "2026-09", item);
    assertThat(result.getStatus()).isEqualTo(status);
    assertThat(result.getGaps()).hasSize(1);
    assertThat(result.getGaps().getFirst().getGapMaterialCode()).isEqualTo(code);
    if (upstream.equals("MISSING_RAW_PRICE") || upstream.equals("MISSING_SCRAP_PRICE")) {
      assertThat(result.getGaps().getFirst().getReasonCode()).isEqualTo(upstream);
    }
  }

  @ParameterizedTest @CsvSource({"RAW_PRICE_ERROR,RAW", "SCRAP_PRICE_ERROR,SCRAP"})
  void unavailableExistingSourceDoesNotBecomeARepeatPriceRequest(String upstream, String code) {
    when(generation.calculateForBomRow(any(), any(), any(), eq(false)))
        .thenReturn(List.of(row(upstream, "RAW", "SCRAP")));
    var result = service.calculate("OA", "COMMERCIAL", "2026-09", null, null, item());
    assertThat(result.getGaps()).hasSize(1);
    assertThat(result.getGaps().getFirst().getGapType()).isEqualTo("PRICE_SOURCE_ERROR");
    assertThat(result.getGaps().getFirst().getGapMaterialCode()).isEqualTo(code);
    assertThat(result.getGaps().getFirst().getReasonCode()).isEqualTo(upstream);
  }

  @Test void partialChildSuccessCannotHideOtherChildFailure() {
    var good = row("OK", "RAW", "SCRAP"); good.setPriceComplete(true); good.setParentTotalCostPrice(BigDecimal.ONE);
    when(generation.calculateForBomRow(any(), any(), any(), anyBoolean()))
        .thenReturn(List.of(good,row("MISSING_RAW_PRICE","RAW2","SCRAP")));
    assertThat(service.prepare("OA","COMMERCIAL","2026-09",item()).getStatus()).isEqualTo("MISSING_PRICE");
  }

  @Test void financialGapListsOnlyTheMissingPriceAndKeepsNormalWeightTraceOut() {
    var row = row("MISSING_RAW_PRICE", "301210119", "301990444");
    row.setGrossWeightG(new BigDecimal("0.701")); row.setNetWeightG(new BigDecimal("0.4"));
    row.setRemark("副产品反算失败(parent_material_no=201560042)；单子料：净重取 parent 理论净重；当前料号没有技术补录办理来源；缺原材料价格(child_material_no=301210119)");
    when(generation.calculateForBomRow(any(), any(), any(), anyBoolean())).thenReturn(List.of(row));
    var gap = service.calculate("OA", "COMMERCIAL", "2026-09", null, null, item()).getGaps().getFirst();
    assertThat(gap.getGapMaterialCode()).isEqualTo("301210119");
    assertThat(gap.getMessage()).contains("301210119", "价格")
        .doesNotContain("副产品", "技术补录", "parent", "child_material_no", "缺少净重", "缺少毛重");
  }

  @Test void weightGapTellsTechnicianWhichPartAndWhatTheQuoterShouldCheck() {
    var plan = item();
    plan.getBomRow().setPath("/TOP/UP@TB_1/MAKE@TB_1_2/");
    var row = row("MISSING_WEIGHT", "BLANK", "SCRAP");
    row.setParentMaterialName("封盖");
    row.setChildMaterialName("封盖毛坯");
    row.setItemProcessType("毛坯加工");
    row.setStockUnit("只");
    row.setNetWeightG(new BigDecimal("2"));
    when(generation.calculateForBomRow(any(), any(), any(), anyBoolean())).thenReturn(List.of(row));

    var gap = service.calculate("OA", "COMMERCIAL", "2026-09", null, null, plan).getGaps().getFirst();

    assertThat(gap.getGapMaterialCode()).isEqualTo("BLANK");
    assertThat(gap.getMessage()).contains("1.2", "封盖", "MAKE", "封盖毛坯", "BLANK", "毛重", "核算员", "副产品")
        .doesNotContain("请补齐重量资料", "缺少净重", "@TB_", "TOP/");
  }

  @Test void rejectsDifferentQuoteMonthBeforeCalculation() {
    var item = item(); item.getBomRow().setPeriodMonth("2026-10");
    assertThatThrownBy(() -> service.prepare("OA","COMMERCIAL","2026-09",item)).hasMessageContaining("不一致");
    verifyNoInteractions(generation);
  }

  @Test void parentPreparationKeepsIndependentRawAndScrapEvidenceWithExactAmounts() throws Exception {
    var item = item();
    var ready = row("OK", "RAW", "SCRAP");
    ready.setPriceComplete(true); ready.setParentTotalCostPrice(BigDecimal.ONE);
    ready.setRawUnitPrice(new BigDecimal("123.123456789012"));
    ready.setScrapUnitPrice(new BigDecimal("9.987654321098"));
    ready.setRawInputSnapshotJson("{\"pricePriority\":{\"revision\":\"raw-v\"},\"factor\":90.123456789012}");
    ready.setScrapInputSnapshotJson("{\"pricePriority\":{\"revision\":\"scrap-v\"}}");
    var json = new com.fasterxml.jackson.databind.ObjectMapper()
        .enable(com.fasterxml.jackson.databind.DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS);
    var snapshot = json.readTree(new MakePartCalculationEvidence(json).capture(item.getBomRow(), List.of(ready)));
    assertThat(snapshot.path("calculatorVersion").asText()).isEqualTo("MAKE_PART_V1");
    assertThat(snapshot.path("rows")).hasSize(1);
    assertThat(snapshot.at("/rows/0/rawUnitPrice").decimalValue()).isEqualByComparingTo("123.123456789012");
    assertThat(snapshot.at("/components/0/inputs/pricePriority/revision").asText()).isEqualTo("raw-v");
    assertThat(snapshot.at("/components/1/inputs/pricePriority/revision").asText()).isEqualTo("scrap-v");
    assertThat(snapshot.at("/components/0/unitPrice").decimalValue()).isEqualByComparingTo("123.123456789012");
    assertThat(snapshot.at("/components/0/inputs/factor").decimalValue()).isEqualByComparingTo("90.123456789012");
    assertThat(ready.getRawInputSnapshotJson()).contains("raw-v");
  }

  private PricePreparePlanItem item() {
    var row = new BomCostingRow(); row.setId(1L); row.setOaFormItemId(2L); row.setOaNo("OA");
    row.setPriceOrgCode("210"); row.setPath("/P/MAKE/");
    row.setPeriodMonth("2026-09"); row.setBusinessUnitType("COMMERCIAL"); row.setMaterialCode("MAKE"); row.setQtyPerTop(new BigDecimal("2"));
    var item = new PricePreparePlanItem(); item.setBomRow(row); item.setBomRowId(1L); item.setMaterialCode("MAKE"); return item;
  }

  private MakePartPriceCalcRow row(String status,String raw,String scrap) {
    var row = new MakePartPriceCalcRow(); row.setStatus(status); row.setParentMaterialNo("MAKE"); row.setChildMaterialNo(raw); row.setScrapCode(scrap); return row;
  }
}
