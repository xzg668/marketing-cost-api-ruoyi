package com.sanhua.marketingcost.service.reprice;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.QuoteDataOrganization;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteBomStatus;
import com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper.LegacyProcessingFeeRow;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Snapshot;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.AdoptedPrice;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.Result;
import com.sanhua.marketingcost.service.ingest.QuoteBomContext;
import com.sanhua.marketingcost.service.pricing.SupplierPriceScope;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext.ProcessingFeePreference;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.PriceFact;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Selection;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.SourceEvidence;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Use;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MonthlyRepriceSupplierStrategiesTest {
  private final ObjectMapper json = new ObjectMapper();

  @Test void adoptsHistoricalStrategyForOnlyTheActualPriceOrganizationMaterialAndType() {
    var original = snapshot(501, List.of(
        fixedPrice(183L, "722000045", "220", "FALLBACK_HIGH"),
        fixedPrice(184L, "201504210", "210", "SINGLE"),
        fixedPrice(185L, "741220012", "210", "PACKAGE_AUTO_HIGH"),
        fixedPrice(null, "332062309", "210", "FALLBACK_HIGH")));

    assertThat(MonthlyRepriceSupplierStrategies.inherited(calculation(), original, List.of(), json).highestPriceScopes())
        .containsExactly(new SupplierPriceScope("COMMERCIAL", "SOURCE-OA", 12L, "2026-12",
            LocalDate.of(2026, 12, 1), "220", "722000045", "FIXED"));
  }

  @Test void sourceCannotBeSubstitutedWithAnotherSavedVersion() {
    var original = snapshot(502, List.of(fixedPrice(183L, "722000045", "210", "FALLBACK_HIGH")));
    assertThatThrownBy(() -> MonthlyRepriceSupplierStrategies.inherited(calculation(), original, List.of(), json))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("原成本");
    assertThat(MonthlyRepriceSupplierStrategies.inherited(calculation(), null, List.of(), json).highestPriceScopes()).isEmpty();
  }

  @Test void legacyFeeRequiresTheSavedUseAndTheExactArchivedFeeRow() {
    var price = feeCandidate(request(YearMonth.of(2026, 11), "201305439", "210", null, TaxBasis.EXCLUDED, false), false, false);
    var original = snapshot(501, List.of(price), List.of(new Use("/PRODUCT/OUTSOURCE/", price.request(), BigDecimal.ONE)));
    var rows = List.of(new LegacyProcessingFeeRow(501, "210", "201305439", "PRODUCT/OUTSOURCE"));

    var inherited = MonthlyRepriceSupplierStrategies.inherited(calculation(), original, rows, json);
    assertThat(review(inherited).repriceProcessingFeeSource(targetFeeRequest())).isEqualTo(new ProcessingFeePreference(501, "FIXED"));
    for (var wrong : List.of(new LegacyProcessingFeeRow(501, "210", "201305439", "/PRODUCT/OTHER/"),
        new LegacyProcessingFeeRow(501, "220", "201305439", "/PRODUCT/OUTSOURCE/"),
        new LegacyProcessingFeeRow(501, "210", "201305438", "/PRODUCT/OUTSOURCE/"),
        new LegacyProcessingFeeRow(502, "210", "201305439", "/PRODUCT/OUTSOURCE/"))) {
      assertThat(MonthlyRepriceSupplierStrategies.inherited(calculation(), original, List.of(wrong), json).processingFees()).isEmpty();
    }
  }

  @Test void currentLookupKeepsTheFeePurposeAndExactPricingFamily() {
    var price = feeCandidate(request(YearMonth.of(2026, 11), "201305439", "210", null, TaxBasis.EXCLUDED, false), false, true);
    var inherited = MonthlyRepriceSupplierStrategies.inherited(calculation(), snapshot(501, List.of(price)), List.of(), json);
    var review = review(inherited).forOrganization("210");
    var month = YearMonth.of(2026, 12);

    assertThat(review.repriceProcessingFeeSource(targetFeeRequest())).isEqualTo(new ProcessingFeePreference(501, "FIXED"));
    for (var other : List.of(request(month, "201305439", "210", null, TaxBasis.EXCLUDED, false),
        request(month, "201305439", "220", null, TaxBasis.EXCLUDED, true),
        request(month, "201305439", "210", "DIFFERENT", TaxBasis.EXCLUDED, true),
        request(month, "201305439", "210", null, TaxBasis.INCLUDED, true),
        request(month, "201305438", "210", null, TaxBasis.EXCLUDED, true))) {
      assertThat(review.repriceProcessingFeeSource(other)).isNull();
    }
  }

  @Test void priorExpiredFixedPricePreservesLegacyPricingWithoutOverridingExplicitFeeApproval() {
    var month = YearMonth.of(2026, 11);
    var request = request(month, "201305439", "210", null, TaxBasis.EXCLUDED, false);
    var rows = List.of(new LegacyProcessingFeeRow(501, "210", "201305439", "PRODUCT/OUTSOURCE"));
    for (boolean explicit : List.of(false, true)) {
      var price = feeCandidate(request, false, explicit, "2026-10-31");
      var original = snapshot(501, List.of(price), List.of(new Use("/PRODUCT/OUTSOURCE/", request, BigDecimal.ONE)));
      var inherited = MonthlyRepriceSupplierStrategies.inherited(calculation(), original, rows, json);
      assertThat(review(inherited).repriceProcessingFeeSource(targetFeeRequest()))
          .isEqualTo(new ProcessingFeePreference(501, "FIXED", !explicit));
    }
  }

  @Test void incompatibleFixedAndOrderChoicesForOneFeeCannotAuthorizeEither() {
    var request = request(YearMonth.of(2026, 11), "201305439", "210", null, TaxBasis.EXCLUDED, true);
    var fixed = feeCandidate(request, false, false);
    var order = feeCandidate(request, true, false);
    var conflicting = MonthlyRepriceSupplierStrategies.inherited(calculation(), snapshot(501, List.of(fixed, order)), List.of(), json);
    assertThat(review(conflicting).repriceProcessingFeeSource(targetFeeRequest())).isNull();
    var orderOnly = MonthlyRepriceSupplierStrategies.inherited(calculation(), snapshot(501, List.of(order)), List.of(), json);
    assertThat(review(orderOnly).repriceProcessingFeeSource(targetFeeRequest())).isEqualTo(new ProcessingFeePreference(501, "ORDER"));
  }

  private SupplierPriceReviewContext review(MonthlyRepriceSupplierStrategies.Inherited inherited) {
    return new SupplierPriceReviewContext(12L).withRepriceProcessingFeeSources(inherited.processingFees());
  }

  private MonthlyPriceRequest targetFeeRequest() {
    return request(YearMonth.of(2026, 12), "201305439", "210", null, TaxBasis.EXCLUDED, true);
  }

  private MonthlyRepriceCalculation calculation() {
    var form = new OaForm();
    form.setOaNo("SOURCE-OA");
    form.setBusinessUnitType("COMMERCIAL");
    var item = new OaFormItem();
    item.setId(12L);
    var bom = new QuoteBomStatus();
    bom.setSyncRecordId(15L);
    bom.setCostPeriodMonth("2026-12");
    var context = new QuoteBomContext("2026-12", "PRODUCT", null, "", new QuoteDataOrganization("210", "COMMERCIAL"));
    return new MonthlyRepriceCalculation("MRP1130-test", "a".repeat(64),
        new MonthlyRepriceBomService.Input(form, item, context), bom, LocalDateTime.of(2026, 12, 1, 0, 0),
        null, 501, Set.of());
  }

  private Snapshot snapshot(long versionId, List<AdoptedPrice> prices) {
    return snapshot(versionId, prices, List.of());
  }

  private Snapshot snapshot(long versionId, List<AdoptedPrice> prices, List<Use> uses) {
    var result = new Result("v", "v", null, null, prices, uses, Set.of(), List.of(), List.of(),
        null, null, null, null, null, null, null, null);
    return new Snapshot(1, "COMMERCIAL", versionId, "source-cost", "SOURCE-OA", 12L, "PRODUCT",
        "2026-11", result, List.of(), Map.of());
  }

  private AdoptedPrice fixedPrice(Long id, String material, String sourceOrg, String rule) {
    var request = request(YearMonth.of(2026, 11), material, "210", null, TaxBasis.EXCLUDED, false);
    var evidence = SourceEvidence.ofJson("""
        {"sourceKind":"PURCHASE_FIXED","source":{"selectionRule":"%s","selected":{"orgCode":"%s","materialCode":"%s"}}}
        """.formatted(rule, sourceOrg, material));
    var selection = new Selection(id, new MonthlyPriceCoverage(Set.of("210"), QuantityInterval.all(), ConditionDomain.any()),
        PriceFact.normal(new BigDecimal("0.089700"), evidence, Set.of()));
    return new AdoptedPrice(request, selection);
  }

  private MonthlyPriceRequest request(YearMonth month, String material, String org, String specification, TaxBasis tax, boolean fee) {
    var family = new MonthlyPriceFamilyKey(month, "COMMERCIAL", material, specification, "只", "CNY", tax, null);
    var conditions = fee ? NonCuConditions.empty().withMaterialShapeScope(MaterialShapePriceScope.processingFeeScope(null))
        : NonCuConditions.empty();
    return new MonthlyPriceRequest(family, org, conditions, BigDecimal.ONE);
  }

  private AdoptedPrice feeCandidate(MonthlyPriceRequest request, boolean order, boolean stamped) {
    return feeCandidate(request, order, stamped, null);
  }

  private AdoptedPrice feeCandidate(MonthlyPriceRequest request, boolean order, boolean stamped, String effectiveTo) {
    var selected = json.createObjectNode().put("materialCode", request.materialCode());
    if (order) selected.put("companyName", "浙江三花商用制冷有限公司");
    else selected.put("orgCode", request.priceOrgCode()).put("sourceSystem", "SRM");
    if (effectiveTo != null) selected.put("effectiveTo", effectiveTo);
    var documents = json.createObjectNode().put("sourceKind", order ? "ODS_ORDER" : "PURCHASE_FIXED");
    documents.putObject("source").set("selected", selected);
    if (stamped) documents.putObject("specialPricePolicy").put("usage", "OUTSOURCE_PROCESS_FEE");
    var coverage = new MonthlyPriceCoverage(Set.of("210"), QuantityInterval.all(), ConditionDomain.exact(request.conditions()));
    var selection = new Selection(order ? 618L : 617L, coverage,
        PriceFact.normal(new BigDecimal("0.089700"), SourceEvidence.ofJson(documents.toString()), Set.of()));
    return new AdoptedPrice(request, selection);
  }
}
