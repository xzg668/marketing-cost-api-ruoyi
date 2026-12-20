package com.sanhua.marketingcost.service.jjb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.BoardFactor;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Snapshot;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Stored;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost;
import com.sanhua.marketingcost.service.pricing.*;
import com.sanhua.marketingcost.service.pricing.FactorPriceScope.Condition;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceScenarios.Pair;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.Test;

class JjbMaterialBasePricesTest {
  final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  static BigDecimal d(String s) { return new BigDecimal(s); }
  PriceFactorContext context(String copper) {
    var base = factors("90", "20.831", "52.623", "54.897");
    var band = new FactorPriceSnapshot.CuBand("CU_100000", d("100000"), factors(copper, "23.146", "58.470", "60.996"));
    var snapshot = new FactorPriceSnapshot(new FactorPriceScope("COMMERCIAL", "210", "2026-11", "CU_90000", FactorPriceScope.Condition.GENERAL),
        1L, 1, "finance.xls", "sha", "content", base, List.of("CU_90000", "CU_100000"), "finance", null, null, List.of(band));
    return new PriceFactorContext("PART", new PriceMonthSelection("2026-11", "2026-11"), snapshot, null)
        .withCustomerMaterials(CustomerMaterialPrices.copperAndZinc(d("105000"), d("999999")));
  }
  Map<String, FactorPriceSnapshot.FactorValue> factors(String cu, String zn, String brass, String h65) {
    var result = new LinkedHashMap<String, FactorPriceSnapshot.FactorValue>();
    String[] keys = {PriceFactorContext.COPPER, PriceFactorContext.ZINC, "AVG|美国柜装黄铜", "AVG|H65黄铜边料"};
    String[] amounts = {cu, zn, brass, h65};
    for (int i=0; i<keys.length; i++) result.put(keys[i], new FactorPriceSnapshot.FactorValue(1L, 2L,
        keys[i], keys[i], d(amounts[i]), "CNY/KG", true, List.of()));
    return result;
  }
  Pair pair(PriceFactorContext context) throws Exception {
    return new Pair(1L, "source", d("1"), d("2"), json.writeValueAsString(Map.of(
        "customerMaterialPrices", context.customerMaterialPrices(), "customerFactorContexts", List.of(context))));
  }

  @Test void savedCustomerSteelWinsEvenWhenTheLinkedFormulaRetainsOnlyFinancialInputs() throws Exception {
    var customer = new CustomerMaterialPrices(d("120000"), null, null, null, d("21800"), d("32900"), "固定");
    var saved = new Pair(3409L, "source", d("20.123894"), d("20.123894"), json.writeValueAsString(Map.of(
        "customerMaterialPrices", customer, "customerFactorContexts", List.of(board304()))));
    var header = new LinkedHashMap<>(Map.of("sus304Price", "99000", "sus316lPrice", "88000"));
    new JjbMaterialBasePrices(json, savedBoard("COMMERCIAL", "220", null))
        .apply(header, List.of(saved), new ArrayList<>());
    assertThat(header).containsEntry("sus304Price", "21800.000000").containsEntry("sus316lPrice", "32900.000000");
    verifyNoInteractions(archive);
  }

  private PriceFactorContext board304() {
    var scope = new FactorPriceScope("COMMERCIAL", "220", "2026-12", "BOARD", FactorPriceScope.Condition.NON_TENDER);
    var steel = new FactorPriceSnapshot.FactorValue(15L, 209L, "不锈钢", "304/2B/1219", d("20"), "CNY/KG", true, List.of());
    var financial = new FactorPriceSnapshot(scope, 86L, 1, "板换财务基价_2026-12.xlsx", "sha", "content",
        Map.of("AVG|304/2B/1219", steel), List.of("BOARD"), "finance", null, null);
    return new PriceFactorContext("301240385", new PriceMonthSelection("2026-12", "2026-12"), financial, null);
  }

  private final FactorUploadBatchMapper archive = mock(FactorUploadBatchMapper.class);
  private final LocalDateTime costedAt = LocalDateTime.of(2026, 12, 18, 13, 9, 17);

  private JjbBoardBasePrices savedBoard(String unit, String organization, BoardTerms terms) {
    var family = new MonthlyPriceFamilyKey(YearMonth.of(2026, 12), unit, "PART", null, "只", "CNY", TaxBasis.EXCLUDED, null);
    var request = new MonthlyPriceRequest(family, organization, new NonCuConditions(terms), BigDecimal.ONE);
    var result = new MonthlyProductCost.Result("monthly", "fee", null, null,
        List.of(new MonthlyProductCost.AdoptedPrice(request, null)), List.of(), Set.of(), List.of(), List.of(),
        null, null, null, null, null, null, null, null);
    var snapshot = new Snapshot(1, unit, 1L, "run", "oa", 1L, "product", "2026-12", result, List.of(), Map.of());
    var version = new QuoteCostRunVersion();
    version.setTrialFinishedAt(costedAt);
    return JjbBoardBasePrices.forVersion(new Stored(version, snapshot, List.of(), List.of()), archive);
  }

  @Test void otherOrganizationsAndVersionsWithoutMonthlyEvidenceDoNotReadBoardPrices() {
    assertThat(savedBoard("COMMERCIAL", "210", null)).isNull();
    assertThat(savedBoard("HOUSEHOLD", "220", null)).isNull();
    assertThat(JjbBoardBasePrices.forVersion(new Stored(new QuoteCostRunVersion(), null, List.of(), List.of()), archive))
        .isNull();
    verifyNoInteractions(archive);
  }

  @Test void board017CompletesUnused316FromExactlyTheSaved304Publication() throws Exception {
    var input = board304().withCustomerMaterials(CustomerMaterialPrices.copperAndZinc(d("120000"), null));
    when(archive.archivedBoardFactors("2026-12", Condition.NON_TENDER, 86L, costedAt)).thenReturn(List.of(
        new BoardFactor("AVG|304/2B2.0*1219*C", d("21"), "CNY/KG"),
        new BoardFactor("AVG|316L/2B", d("32.50"), "CNY/KG"),
        new BoardFactor("AVG|316L/2B1.0*1219*C", d("32500"), "CNY/TON"),
        new BoardFactor("AVG|1#CU", d("90"), "CNY/KG")));
    var header = new LinkedHashMap<>(Map.of("sus316lPrice", "99000"));
    var warnings = new ArrayList<String>();
    var board = savedBoard("COMMERCIAL", "220", null);
    new JjbMaterialBasePrices(json, board).apply(header, List.of(pair(input), pair(input)), warnings);
    assertThat(header).containsEntry("sus304Price", "20000.000000").containsEntry("sus316lPrice", "32500.000000")
        .containsEntry("copperPrice", "120000.000000");
    assertThat(warnings).isEmpty();
    verify(archive).archivedBoardFactors("2026-12", Condition.NON_TENDER, 86L, costedAt);
  }

  @Test void fixedPriceOnlyBoardUsesTheTenderColumnAtTheTimeOfCosting() throws Exception {
    var customer = new CustomerMaterialPrices(d("90000"), null, null, null, null, d("32888"), "固定");
    var fixed = new Pair(1L, "fixed", d("1"), d("1"),
        json.writeValueAsString(Map.of("customerMaterialPrices", customer)));
    when(archive.archivedBoardFactors("2026-12", Condition.TENDER, null, costedAt)).thenReturn(List.of(
        new BoardFactor("AVG|304/2B", d("15"), "CNY/KG"),
        new BoardFactor("AVG|316L/2B", d("32.5"), "CNY/KG")));
    var header = new LinkedHashMap<String, String>();
    var board = savedBoard("COMMERCIAL", "220", new BoardTerms(null, null, true));
    new JjbMaterialBasePrices(json, board).apply(header, List.of(fixed), new ArrayList<>());
    assertThat(header).containsEntry("sus304Price", "15000.000000").containsEntry("sus316lPrice", "32888.000000");
  }

  @Test void boardUsingOnlyCommercialMetalsStillPinsBothGradesToItsOwnSavedPublication() throws Exception {
    var saved = new Pair(3409L, "source", d("1"), d("1"), json.writeValueAsString(Map.of(
        "customerMaterialPrices", CustomerMaterialPrices.copperAndZinc(d("120000"), null),
        "boardLinkedFactorBasis", Map.of("board", board304()))));
    when(archive.archivedBoardFactors("2026-12", Condition.NON_TENDER, 86L, costedAt)).thenReturn(List.of(
        new BoardFactor("AVG|304/2B", d("20"), "CNY/KG"),
        new BoardFactor("AVG|316L/2B", d("32.5"), "CNY/KG")));
    var header = new LinkedHashMap<String, String>();
    new JjbMaterialBasePrices(json, savedBoard("COMMERCIAL", "220", null))
        .apply(header, List.of(saved), new ArrayList<>());
    assertThat(header).containsEntry("sus304Price", "20000.000000").containsEntry("sus316lPrice", "32500.000000")
        .containsEntry("copperPrice", "120000.000000");
  }

  @Test void differentSavedBoardBatchesDoNotFallBackToALaterPublication() throws Exception {
    var p = board304().withCustomerMaterials(CustomerMaterialPrices.copperAndZinc(d("120000"), null));
    var second = Map.of("scope", p.financial().scope(), "batchId", 87L);
    var extra = new Pair(3421L, "source", d("1"), d("1"), json.writeValueAsString(Map.of(
        "boardLinkedFactorBasis", Map.of("board", Map.of("financial", second)))));
    var warnings = new ArrayList<String>();
    var header = new LinkedHashMap<String, String>();
    new JjbMaterialBasePrices(json, savedBoard("COMMERCIAL", "220", null))
        .apply(header, List.of(pair(p), extra), warnings);
    assertThat(header).containsEntry("sus304Price", "20000.000000").doesNotContainKey("sus316lPrice");
    assertThat(warnings).singleElement().asString().contains("多个板换");
    verifyNoInteractions(archive);
  }

  @Test void conflictingUnreferencedSpecificationsLeaveJustThatGradeBlank() throws Exception {
    var input = board304().withCustomerMaterials(CustomerMaterialPrices.copperAndZinc(d("120000"), null));
    when(archive.archivedBoardFactors("2026-12", Condition.NON_TENDER, 86L, costedAt)).thenReturn(List.of(
        new BoardFactor("AVG|316L/2B", d("32.5"), "CNY/KG"),
        new BoardFactor("AVG|316L/2B1.0*1219*C", d("33"), "CNY/KG")));
    var header = new LinkedHashMap<String, String>();
    var warnings = new ArrayList<String>();
    var board = savedBoard("COMMERCIAL", "220", null);
    new JjbMaterialBasePrices(json, board).apply(header, List.of(pair(input)), warnings);
    assertThat(header).containsEntry("sus304Price", "20000.000000").doesNotContainKey("sus316lPrice");
    assertThat(warnings).singleElement().asString().contains("316L", "规格");
  }
  @Test void headerUsesCapturedBandAndKeepsOriginalCustomerCopperSeparate() throws Exception {
    var header = new LinkedHashMap<>(Map.of("copperPrice", "999000", "zincPrice", "999999", "customerCuPrice", "999"));
    var warnings = new ArrayList<String>();
    new JjbMaterialBasePrices(json).apply(header, List.of(pair(context("100"))), warnings);
    assertThat(header).containsEntry("copperPrice", "100000.000000").containsEntry("customerCuPrice", "105.000000")
        .containsEntry("zincPrice", "23146.000000").containsEntry("brassPrice", "58.470000")
        .containsEntry("brassScrapPrice", "60.996000").doesNotContainKeys("sus304Price", "silverPrice");
    assertThat(warnings).isEmpty();
  }
  @Test void conflictingSavedPublicationsAreNotPresentedAsOneFalseHeaderPrice() throws Exception {
    var header = new LinkedHashMap<String, String>(); var warnings = new ArrayList<String>();
    new JjbMaterialBasePrices(json).apply(header, List.of(pair(context("100")), pair(context("101"))), warnings);
    assertThat(header).doesNotContainKey("copperPrice").containsEntry("brassPrice", "58.470000");
    assertThat(warnings).hasSize(1).first().asString().contains("多份不同基价");
  }
  @Test void fixedAndLinkedSalesHeadersUseCustomerCopperBandWithoutChangingFormulaInputs() throws Exception {
    for (String mode : List.of("固定", "销售价格固定", "联动", "销售价格联动")) {
      var form = new com.sanhua.marketingcost.entity.OaForm();
      form.setCopperPrice(d("105000")); form.setZincPrice(d("24000")); form.setPriceLinkMode(mode);
      var input = context("100").withCustomerMaterials(CustomerMaterialPrices.fromQuotation(form));
      var before = json.writeValueAsString(input);
      var header = new LinkedHashMap<String, String>();
      new JjbMaterialBasePrices(json).apply(header, List.of(pair(input)), new ArrayList<>());
      boolean fixed = mode.endsWith("固定");
      assertThat(header).containsEntry("priceLinkMode", mode).containsEntry("customerCuPrice", "105.000000")
          .containsEntry("copperPrice", "100000.000000")
          .containsEntry("zincPrice", "23146.000000")
          .containsEntry("brassPrice", "58.470000");
      assertThat(input.requiredPrice(PriceFactorContext.COPPER, FactorPriceUnit.CNY_KG, true))
          .isEqualByComparingTo(fixed ? "100" : "105");
      assertThat(input.requiredPrice(PriceFactorContext.ZINC, FactorPriceUnit.CNY_KG, true))
          .isEqualByComparingTo(fixed ? "23.146" : "24");
      assertThat(json.writeValueAsString(input)).isEqualTo(before);
    }
  }
  @Test void oldContextUsesCustomerBandForHeaderButKeepsSavedFormulaSemantics() throws Exception {
    var tree = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(context("100"));
    tree.remove("substitutionVersion");
    var old = json.treeToValue(tree, PriceFactorContext.class);
    var header = new LinkedHashMap<String, String>();
    new JjbMaterialBasePrices(json).apply(header, List.of(pair(old)), new ArrayList<>());
    assertThat(header).containsEntry("copperPrice", "100000.000000").containsEntry("zincPrice", "23146.000000")
        .containsEntry("brassPrice", "58.470000");
    assertThat(old.requiredPrice(PriceFactorContext.COPPER, FactorPriceUnit.CNY_KG, true)).isEqualByComparingTo("105");
    assertThat(old.requiredPrice(PriceFactorContext.ZINC, FactorPriceUnit.CNY_KG, true)).isEqualByComparingTo("999.999");
  }
  @Test void fixedSalesWithCustomerCu120Shows120BandInHeaderWhileSavedCalculationStaysAt90() throws Exception {
    var original = context("100");
    var high = new FactorPriceSnapshot.CuBand("CU_120000", d("120000"),
        factors("120", "27.7747505548238", "70.1643721920502", "73.1956047128448"));
    var financial = original.financial().withCuBands(List.of(high));
    // The original V6 fixed-sale calculation saved the OA fields but no selected band.
    var prices = new CustomerMaterialPrices(d("120000"), d("24000"), null, null, null, null, "固定");
    var input = new PriceFactorContext("PART", original.months(), financial, null, null, null, prices, null,
        "MONTHLY_MATERIAL_CU_BANDS_V6");
    var saved = pair(input);
    var header = new LinkedHashMap<String, String>();
    new JjbMaterialBasePrices(json).apply(header, List.of(saved), new ArrayList<>());
    assertThat(header).containsEntry("copperPrice", "120000.000000")
        .containsEntry("customerCuPrice", "120.000000").containsEntry("zincPrice", "27774.750555")
        .containsEntry("brassPrice", "70.164372").containsEntry("brassScrapPrice", "73.195605");
    assertThat(input.requiredPrice(PriceFactorContext.COPPER, FactorPriceUnit.CNY_KG, true)).isEqualByComparingTo("90");
    assertThat(saved.financialPrice()).isEqualByComparingTo("1");
    assertThat(saved.customerPrice()).isEqualByComparingTo("2");
  }
  @Test void missingSelectedBandFactorStaysBlankInsteadOfLeakingBaselineOrDemandZinc() throws Exception {
    var original = context("100");
    var band = original.financial().cuBands().getFirst().retain(Set.of(PriceFactorContext.COPPER));
    var input = new PriceFactorContext("PART", original.months(), original.financial().withCuBands(List.of(band)), null)
        .withCustomerMaterials(original.customerMaterialPrices());
    var header = new LinkedHashMap<>(Map.of("zincPrice", "999999", "brassPrice", "52.623", "brassScrapPrice", "54.897"));
    new JjbMaterialBasePrices(json).apply(header, List.of(pair(input)), new ArrayList<>());
    assertThat(header).containsEntry("copperPrice", "100000.000000")
        .doesNotContainKeys("zincPrice", "brassPrice", "brassScrapPrice");
  }
  @Test void noCustomerCopperKeepsAvailableFinancialHeader() throws Exception {
    var input = context("100").withCustomerMaterials(new CustomerMaterialPrices(null, null, null, null, null, null, "固定"));
    var header = new LinkedHashMap<String, String>();
    new JjbMaterialBasePrices(json).apply(header, List.of(pair(input)), new ArrayList<>());
    assertThat(header).containsEntry("copperPrice", "90000.000000").containsEntry("zincPrice", "20831.000000")
        .containsEntry("brassPrice", "52.623000").doesNotContainKey("customerCuPrice");
  }
}
