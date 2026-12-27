package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.service.MakePartPriceCalculator;
import com.sanhua.marketingcost.service.MakePartProcessTypePolicy;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.Test;

class MonthlyPreparationFinanceProjectionTest {
  final ObjectMapper json = new ObjectMapper().findAndRegisterModules();
  final MonthlyPriceDocumentCodec codec = new MonthlyPriceDocumentCodec(json);
  final MonthlyPreparationEvidence evidence = new MonthlyPreparationEvidence(codec);
  final MonthlyPreparationFinanceProjection projection = new MonthlyPreparationFinanceProjection(json, codec);

  @Test void onlyUnsavedTrialRowsMayUseAMonthlySelectionWithoutAnAdoptedId() {
    var row = direct(false);
    assertThatThrownBy(() -> projection.preview(row)).isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("尚未保存");
    var captured = codec.decode(row.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    var selection = new Selection(null, captured.selection().applicability(), captured.selection().fact());
    var request = captured.request();
    var uses = inputs("P/NORMAL", Map.of(request, selection), List.of(new Use("P/NORMAL", request, d("2.5"))));
    row.setInputSnapshotJson(codec.encode(MonthlyPreparationPrice.of(
        new QuotationPriceSession.Value(request, selection, d("10"), d("12")), "P/NORMAL", d("2.5")).withInputs(uses)));
    row.setId(null);
    row.setMonthlyPriceId(null);
    row.setResultRefId(null);
    row.setMonthlyPricingType(null);
    assertThat(projection.preview(row).getAmount()).isEqualByComparingTo("25");
    assertThat(row.getAmount()).isEqualByComparingTo("30");
    assertThatThrownBy(() -> projection.project(row)).isInstanceOf(IllegalArgumentException.class);
    row.setMonthlyPricingType(selection.fact().type().name());
    assertThatThrownBy(() -> projection.project(row)).hasMessageContaining("已采用月价");
    row.setMonthlyPriceId(999L);
    assertThatThrownBy(() -> projection.preview(row)).hasMessageContaining("月价引用");
  }

  @Test void compactMonthlyScrapStillIdentifiesItsSavedScrapSource() {
    var row = direct(false);
    var original = codec.decode(row.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    var price = new Selection(original.selection().monthlyPriceId(), original.selection().applicability(),
        PriceFact.normal(d("10"), SourceEvidence.ofJson("{\"sourceKind\":\"SCRAP_PRICE\",\"original\":\"" + "废料原依据".repeat(300) + "\"}"), Set.of()));
    String input = codec.encode(MonthlyPreparationPrice.of(new QuotationPriceSession.Value(original.request(), price, d("10"), d("12")), "P/NORMAL", d("2.5")));
    assertThat(com.sanhua.marketingcost.service.scrap.ScrapPriceCalculationEvidence.isScrap(input)).isTrue();
    assertThat(com.sanhua.marketingcost.service.scrap.ScrapPriceCalculationEvidence.isScrap(codec.compact(input))).isTrue();
    assertThat(com.sanhua.marketingcost.service.scrap.ScrapPriceCalculationEvidence.isScrap(codec.compact(row.getInputSnapshotJson()))).isFalse();
  }

  @Test void repriceDirectLinkExposesTheAdoptedPriceToSqlAndReadsOldCompressedEvidence() throws Exception {
    for (var row : List.of(direct(false), direct(true))) {
      var original = row.getInputSnapshotJson();
      var inputs = evidence.read(row);
      var expected = projection.project(row);
      var packed = codec.compact(original);
      assertThat(packed.length()).isLessThan(original.length());
      row.setInputSnapshotJson(packed);
      assertThat(evidence.read(row)).isEqualTo(inputs);
      var financial = projection.project(row);
      assertThat(financial.getAmount()).isEqualByComparingTo(expected.getAmount());
      assertThat(codec.unwrap(financial.getInputSnapshotJson())).isEqualTo(codec.unwrap(original));
      assertThat(financial.getInputSnapshotJson().length()).isLessThan(original.length());

      // V413 reads document directly, without going through the Java decoder.
      var stored = evidence.compact(row);
      assertThat(financial.getInputSnapshotJson()).isEqualTo(stored);
      assertThat(row.getInputSnapshotJson()).isEqualTo(packed);
      assertThat(codec.unwrap(stored)).isEqualTo(codec.unwrap(original));
      var document = json.readTree(stored).path("document").textValue();
      var price = json.readTree(document);
      assertThat(price.at("/selection/monthlyPriceId").asLong()).isEqualTo(1L);
      assertThat(price.at("/request/family/materialCode").asText()).isEqualTo(row.getMaterialCode());
      assertThat(price.at("/request/priceOrgCode").asText()).isEqualTo("210");
    }
  }

  @Test void repriceLinkMustMatchTheOriginalIncludingDrawingIdentity() throws Exception {
    var row = direct(false);
    var original = (ObjectNode) json.readTree(codec.unwrap(row.getInputSnapshotJson()));
    ((ObjectNode) original.path("request")).putObject("drawingUse")
        .put("bomMaterialCode","2018501131201").put("bomSpecification","基座").put("drawingNumber","图-001");
    original.put("memo", "重复源数据".repeat(20000));
    String exact = json.writeValueAsString(original);
    row.setInputSnapshotJson(codec.wrap(exact));
    var stored = evidence.compact(row);
    assertThat(stored.length()).isLessThan(exact.length());
    assertThat(codec.unwrap(stored)).isEqualTo(exact);
    var envelope = (ObjectNode) json.readTree(stored);
    var visible = (ObjectNode) json.readTree(envelope.path("document").textValue());
    assertThat(visible.at("/request/drawingUse")).isEqualTo(original.at("/request/drawingUse"));
    ((ObjectNode) visible.at("/request/drawingUse")).put("drawingNumber","另一张图");
    envelope.put("document",json.writeValueAsString(visible));
    assertThatThrownBy(() -> codec.unwrap(envelope.toString())).isInstanceOf(IllegalArgumentException.class);
  }

  @Test void compactPreparationsRetainBothScenariosAndEveryOwnAggregateCoordinate() throws Exception {
    for (var source : List.of(direct(false), direct(true), make(), pack())) {
      String original = source.getInputSnapshotJson();
      var expected = projection.project(source);
      var inputs = evidence.read(source);
      source.setInputSnapshotJson(evidence.compact(source));
      assertThat(source.getInputSnapshotJson().length()).isLessThan(original.length());
      assertThat(evidence.compact(source)).isEqualTo(source.getInputSnapshotJson());
      assertThat(evidence.read(source)).isEqualTo(inputs);
      var actual = projection.project(source);
      assertThat(actual.getUnitPrice()).isEqualByComparingTo(expected.getUnitPrice());
      assertThat(actual.getAmount()).isEqualByComparingTo(expected.getAmount());
      assertThat(expand(json.readTree(actual.getInputSnapshotJson())))
          .isEqualTo(expand(json.readTree(expected.getInputSnapshotJson())));
      if (source.getResultRefType().startsWith("PACKAGE"))
        assertThat(new PackageCalculationEvidence(json).validatePair(source, actual, null, null)).isTrue();
    }
  }

  private com.fasterxml.jackson.databind.JsonNode expand(com.fasterxml.jackson.databind.JsonNode node) throws Exception {
    if (node.isObject() && node.has("schemaVersion") && node.has("document"))
      return expand(json.readTree(codec.unwrap(node.toString())));
    if (node instanceof ObjectNode object) {
      var result = object.deepCopy();
      for (var field : java.util.List.copyOf(new java.util.ArrayList<>(result.properties()))) {
        var value = field.getValue();
        if (java.util.Set.of("monthlyInputs", "rawInputSnapshotJson", "scrapInputSnapshotJson").contains(field.getKey()) && value.isTextual())
          result.set(field.getKey(), expand(json.readTree(value.textValue())));
        else result.set(field.getKey(), expand(value));
      }
      return result;
    }
    if (node.isArray()) { var result = json.createArrayNode(); for (var item : node) result.add(expand(item)); return result; }
    return node;
  }

  @Test void directFeeExcludesSeparatelyPricedDescendantButRetainsItsFormulaDependencies() {
    var source = direct(false);
    var original = codec.decode(source.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    var child = request("CHILD", "210"); var dependency = request("DEPENDENCY", "210");
    var fact = PriceFact.normal(d("10"), original.selection().fact().evidence(), Set.of(dependency));
    var feePrice = new Selection(original.selection().monthlyPriceId(), original.selection().applicability(), fact);
    var plan = new MonthlyAdoptionPlan(Map.of(original.request(), feePrice,
        child, selected(2L, false, "3"), dependency, selected(3L, false, "1")),
        List.of(new Use("P/NORMAL", original.request(), d("2.5")),
            new Use("P/NORMAL/CHILD", child, d("7.5"))), Set.of());
    source.setInputSnapshotJson(codec.encode(MonthlyPreparationPrice.of(
        new QuotationPriceSession.Value(original.request(), feePrice, d("10"), d("12")), "P/NORMAL", d("2.5"))));
    var captured = evidence.capture(source, plan, "P/NORMAL");
    source.setInputSnapshotJson(evidence.attach(source, captured));
    assertThat(captured.uses()).containsExactly(plan.uses().getFirst());
    assertThat(captured.plan().selections()).containsOnlyKeys(original.request(), dependency);
    assertThat(projection.project(source).getAmount()).isEqualByComparingTo("25");
    assertThat(evidence.capture(source, plan, "P/NORMAL/CHILD").uses()).containsExactly(plan.uses().get(1));
    assertThat(plan.uses()).hasSize(2);
    // Other recorded monthly uses do not prevent this row using its locked price.
    source.setInputSnapshotJson(evidence.attach(source, MonthlyPreparationInputs.capture(plan, "P/NORMAL")));
    assertThat(projection.project(source).getAmount()).isEqualByComparingTo("25");
  }

  @Test void ordinaryProjectionUsesOnlySavedP0AndRetainsTheCompleteAdoptedEvidence() {
    var source = direct(false); String original = source.getInputSnapshotJson();
    var finance = projection.project(source);
    assertThat(finance).isNotSameAs(source);
    assertThat(finance.getUnitPrice()).isEqualByComparingTo("10");
    assertThat(finance.getAmount()).isEqualByComparingTo("25");
    assertThat(finance.getInputSnapshotJson()).isEqualTo(original);
    assertThat(finance.getMonthlyPriceId()).isEqualTo(source.getMonthlyPriceId());
    assertThat(finance.getResultRefId()).isEqualTo(source.getResultRefId());
    assertThat(evidence.read(finance)).isEqualTo(evidence.read(source));
    assertThat(source.getAmount()).isEqualByComparingTo("30");
    assertThat(source.getUnitPrice()).isEqualByComparingTo("12");
    assertThat(source.getInputSnapshotJson()).isEqualTo(original);
  }

  @Test void boardProjectionUsesTheQuotationP0AndRevalidatesItBeforeCostSave() {
    var request = request("BOARD", "220");
    var ruleCalculation = Map.of("context", Map.of("financial", Map.of("scope",
        Map.of("priceOrgCode", "220", "businessUnitType", "COMMERCIAL"))),
        "factorBindings", Map.of("copper", Map.of("canonicalKey", "AVG|1#CU")));
    var source = Map.of("sourceKind", "LINKED",
        "source", Map.of("calculationJson", codec.unwrap(codec.encode(ruleCalculation))));
    var fact = PriceFact.normal(d("10"), SourceEvidence.ofJson(codec.unwrap(codec.encode(source))), Set.of());
    var selected = new Selection(1L, new MonthlyPriceCoverage(Set.of("220"), QuantityInterval.all(),
        ConditionDomain.any()), fact);
    var captured = inputs("P/BOARD", Map.of(request, selected), List.of(new Use("P/BOARD", request, d("2.5"))));
    var oa = item("BOARD", MonthlyPreparationPrice.KIND, "2.5", "15");
    oa.setPriceOrgCode("220");
    oa.setMonthlyPriceId(1L);
    oa.setMonthlyPricingType("NORMAL");
    oa.setInputSnapshotJson(codec.encode(MonthlyPreparationPrice.of(
        new QuotationPriceSession.Value(request, selected, d("11"), d("15")), "P/BOARD", d("2.5"))
        .withInputs(captured)));
    var finance = projection.project(oa);
    assertThat(finance.getUnitPrice()).isEqualByComparingTo("11");
    assertThat(finance.getAmount()).isEqualByComparingTo("27.5");
    var validation = new MonthlyPreparationValidation(json, codec);
    var pair = new MonthlyPriceScenarios.Pair(1L, fact.evidence().sha256(), d("11"), d("15"), "{}");
    validation.validate(finance, true, captured.plan(), Map.of(1L, pair), "P/BOARD");
    validation.validate(oa, false, captured.plan(), Map.of(1L, pair), "P/BOARD");
    var changed = new MonthlyPriceScenarios.Pair(1L, fact.evidence().sha256(), d("12"), d("15"), "{}");
    assertThatThrownBy(() -> validation.validate(finance, true, captured.plan(), Map.of(1L, changed), "P/BOARD"))
        .hasMessageContaining("准备 P0");
    assertThat(selected.fact().price()).isEqualByComparingTo("10");
  }

  @Test void manufacturingCaptureExcludesSeparatelyPricedDescendantFee() {
    var source = make();
    var original = evidence.read(source);
    var fee = request("SEPARATE_PROCESS_FEE", "210");
    var selections = new LinkedHashMap<>(original.plan().selections());
    selections.put(fee, selected(4L, false, "3"));
    var uses = new ArrayList<>(original.uses());
    uses.add(new Use("P/MAKE/SEPARATE_PROCESS_FEE", fee, d("2.5")));
    uses.add(new Use("P/MAKE/SEPARATELY_PRICED_RAW", original.uses().getFirst().request(), d("11")));
    var plan = new MonthlyAdoptionPlan(selections, uses, Set.of());

    source.setInputSnapshotJson(evidence.attach(source, evidence.capture(source, plan, "P/MAKE")));

    assertThatCode(() -> projection.project(source)).doesNotThrowAnyException();
    assertThat(evidence.read(source).uses()).containsExactlyElementsOf(original.uses());
    assertThat(evidence.read(source).plan().selections()).doesNotContainKey(fee);
    assertThat(plan.uses()).hasSize(4);
  }

  @Test void sameLockedPriceSupportsDifferentProductBomQuantities() {
    var first = direct(false); var second = direct(false);
    first.setTopProductCode("FIRST_PRODUCT");
    var captured = codec.decode(first.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    second.setTopProductCode("OTHER_PRODUCT");
    second.setQuantity(d("7.5")); second.setAmount(d("90"));
    second.setInputSnapshotJson(codec.encode(MonthlyPreparationPrice.of(new QuotationPriceSession.Value(
        captured.request(), captured.selection(), captured.financialPrice(), captured.customerPrice()),
        captured.path(), second.getQuantity()).withInputs(captured.monthlyInputs())));
    var validation = new MonthlyPreparationValidation(json, codec);
    var scenarios = Map.of(1L, new MonthlyPriceScenarios.Pair(1L,
        captured.selection().fact().evidence().sha256(), d("10"), d("12"), "{}"));
    for (var source : List.of(first, second)) {
      var finance = projection.project(source);
      assertThat(finance.getMonthlyPriceId()).isEqualTo(1L);
      assertThat(finance.getUnitPrice()).isEqualByComparingTo("10");
      assertThat(finance.getAmount()).isEqualByComparingTo(source.getQuantity().multiply(d("10")));
      validation.validate(source, false, captured.monthlyInputs().plan(), scenarios, "P/NORMAL");
      validation.validate(finance, true, captured.monthlyInputs().plan(), scenarios, "P/NORMAL");
    }
  }

  @Test void savedUseQuantitiesDoNotLockManufacturingOrPackagingBomConsumption() {
    for (var source : List.of(make(), pack())) {
      var inputs = evidence.read(source);
      var uses = inputs.uses().stream().map(use -> new Use(use.path(), use.request(), d("99"))).toList();
      source.setInputSnapshotJson(evidence.attach(source, new MonthlyPreparationInputs(1, inputs.rootPath(),
          inputs.prices(), uses, inputs.suppressedPaths())));
      var finance = projection.project(source);
      assertThat(finance.getAmount()).isEqualByComparingTo(source.getMaterialCode().equals("MAKE") ? "97.5" : "42");
      var scenarios = new HashMap<Long, MonthlyPriceScenarios.Pair>();
      for (var entry : inputs.prices()) {
        long id = entry.selection().monthlyPriceId();
        var p0 = entry.selection().fact().price();
        var p1 = source.getMaterialCode().equals("MAKE") ? p0.multiply(d("1.2")) : d("8");
        scenarios.put(id, new MonthlyPriceScenarios.Pair(id, entry.selection().fact().evidence().sha256(), p0, p1, "{}"));
      }
      var validation = new MonthlyPreparationValidation(json, codec);
      var plan = inputs.plan();
      if (source.getResultRefType().startsWith("PACKAGE")) {
        var pack = new PackageCalculationEvidence(json);
        var excluded = pack.household(pack.trace(source).path("components").get(1));
        var selected = new LinkedHashMap<>(plan.selections());
        selected.put(excluded.request(), selected(5L, true, "20"));
        var allUses = new ArrayList<>(plan.uses()); allUses.add(excluded);
        plan = new MonthlyAdoptionPlan(selected, allUses, Set.of());
      }
      validation.validate(source, false, plan, scenarios, inputs.rootPath());
      validation.validate(finance, true, plan, scenarios, inputs.rootPath());
    }
  }

  @Test void savedAmountsUseOriginalPricesDespiteDatabaseUnitPriceRounding() {
    // Real quotation 1145900000048: 201850159 uses 2.015 of 1.637168141592920354.
    // DECIMAL(20,8) stores amount 3.29889381, while rounded unit price * quantity is 3.29889380.
    for (String quantity : List.of("2.015", "-2.015", "1000000")) {
      var source = roundedDirect(quantity);
      var finance = projection.project(source);
      assertThat(finance.getAmount()).isEqualByComparingTo(d("10").multiply(d(quantity)));
      assertThat(source.getUnitPrice()).isEqualByComparingTo("1.63716814");
      assertThat(source.getAmount()).isEqualByComparingTo(
          d("1.637168141592920354").multiply(d(quantity)).setScale(8, java.math.RoundingMode.HALF_UP));
    }
  }

  @Test void savedAmountStillMustMatchTheOriginalCalculationEvidence() {
    var source = roundedDirect("2.015");
    source.setAmount(d("3.30889381"));
    assertThatThrownBy(() -> projection.project(source)).hasMessageContaining("金额");
  }

  @Test void costValidationAlsoUsesOriginalPricesAfterPreparationIsSaved() {
    var validation = new MonthlyPreparationValidation(json, codec);
    for (String quantity : List.of("2.015", "-2.015", "1000000")) {
      var customer = roundedDirect(quantity);
      var captured = codec.decode(customer.getInputSnapshotJson(), MonthlyPreparationPrice.class);
      var plan = evidence.read(customer).plan();
      var scenarios = Map.of(1L, new MonthlyPriceScenarios.Pair(1L,
          captured.selection().fact().evidence().sha256(), captured.financialPrice(),
          captured.customerPrice(), "{}"));
      validation.validate(customer, false, plan, scenarios, "P/NORMAL");
      var finance = projection.project(customer);
      validation.validate(finance, true, plan, scenarios, "P/NORMAL");
      customer.setAmount(customer.getAmount().add(d("0.01")));
      assertThatThrownBy(() -> validation.validate(customer, false, plan, scenarios, "P/NORMAL"))
          .hasMessageContaining("金额");
    }
  }

  PricePrepareItem roundedDirect(String quantity) {
    var source = direct(false);
    var original = codec.decode(source.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    var uses = inputs("P/NORMAL", Map.of(original.request(), original.selection()),
        List.of(new Use("P/NORMAL", original.request(), d(quantity).abs())));
    source.setQuantity(d(quantity));
    source.setUnitPrice(d("1.63716814"));
    source.setAmount(d("1.637168141592920354").multiply(d(quantity))
        .setScale(8, java.math.RoundingMode.HALF_UP));
    source.setInputSnapshotJson(codec.encode(MonthlyPreparationPrice.of(
        new QuotationPriceSession.Value(original.request(), original.selection(), d("10"),
            d("1.637168141592920354")), "P/NORMAL", d(quantity)).withInputs(uses)));
    return source;
  }

  @Test void householdProjectionPreservesTheIndependentPriceAndQuantityWithoutAddingFees() {
    var source = direct(true); var finance = projection.project(source);
    assertThat(finance.getUnitPrice()).isEqualByComparingTo("20.9853");
    assertThat(finance.getAmount()).isEqualByComparingTo("15.738975");
    assertThat(finance.getMonthlyPricingType()).isEqualTo("HOUSEHOLD_INQUIRY");
    assertThat(finance.getInputSnapshotJson()).isEqualTo(source.getInputSnapshotJson());
  }

  @Test void workingUnitConversionPreservesTheAdoptedSourceUnitAndExactActualQuantity() {
    var source = direct(false); var captured = codec.decode(source.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    var inputs = inputs("P/NORMAL", Map.of(captured.request(), captured.selection()),
        List.of(new Use("P/NORMAL", captured.request(), d(".0025"))));
    source.setUnitPrice(d(".012")); source.setAmount(d(".03"));
    source.setInputSnapshotJson(codec.encode(captured.withUnitPriceMultiplier(d(".001")).withInputs(inputs)));
    var finance = projection.project(source);
    assertThat(finance.getUnitPrice()).isEqualByComparingTo(".01");
    assertThat(finance.getAmount()).isEqualByComparingTo(".025");
    assertThat(evidence.read(finance).uses().getFirst().cumulativeQuantity()).isEqualByComparingTo(".0025");
    assertThat(codec.decode(finance.getInputSnapshotJson(), MonthlyPreparationPrice.class).financialPrice())
        .isEqualByComparingTo("10");
  }

  @Test void makeProjectionReusesSavedWeightsRawScrapAndSharedOrganizationApplicability() throws Exception {
    var source = make(); String original = source.getInputSnapshotJson();
    var finance = projection.project(source);
    assertThat(finance.getUnitPrice()).isEqualByComparingTo("39");
    assertThat(finance.getAmount()).isEqualByComparingTo("97.5");
    var row = new MakePartCalculationEvidence(json).rows(finance).getFirst();
    assertThat(row.getGrossWeightG()).isEqualByComparingTo("400");
    assertThat(row.getNetWeightG()).isEqualByComparingTo("300");
    assertThat(row.getRawUnitPrice()).isEqualByComparingTo("100");
    assertThat(row.getScrapUnitPrice()).isEqualByComparingTo("10");
    assertThat(row.getPriceScenarioType()).isEqualTo(QuotePriceScenarioType.FINANCE_QUOTE_BASE.name());
    assertThat(row.getSourceCostingRowId()).isEqualTo(9L);
    assertThat(codec.decode(row.getScrapInputSnapshotJson(), MonthlyPreparationPrice.class).request().priceOrgCode())
        .isEqualTo("210");
    assertThat(finance.getPriceOrgCode()).isEqualTo("220");
    assertThat(evidence.read(finance)).isEqualTo(evidence.read(source));
    assertThat(json.readTree(finance.getInputSnapshotJson()).path("components").get(0).path("unitPrice").decimalValue())
        .isEqualByComparingTo("100");
    assertThat(source.getInputSnapshotJson()).isEqualTo(original);
    assertThat(source.getUnitPrice()).isEqualByComparingTo("46.8");
  }

  @Test void packProjectionUsesPackageBaseOnceAndKeepsHouseholdExcluded() throws Exception {
    var source = pack(); var original = json.readTree(source.getInputSnapshotJson());
    var finance = projection.project(source); var projected = json.readTree(finance.getInputSnapshotJson());
    assertThat(finance.getUnitPrice()).isEqualByComparingTo("16.8");
    assertThat(finance.getAmount()).isEqualByComparingTo("42");
    var normal = projected.path("components").get(0);
    assertThat(normal.path("unitPrice").decimalValue()).isEqualByComparingTo("7");
    assertThat(normal.path("amount").decimalValue()).isEqualByComparingTo("84");
    assertThat(normal.path("inputs")).isEqualTo(original.path("components").get(0).path("inputs"));
    assertThat(projected.path("components").get(1)).isEqualTo(original.path("components").get(1));
    assertThat(projected.path("components").get(1).hasNonNull("amount")).isFalse();
    assertThat(projected.path("sourceRawHierarchyId")).isEqualTo(original.path("sourceRawHierarchyId"));
    assertThat(evidence.read(finance)).isEqualTo(evidence.read(source));
    assertThat(evidence.read(finance).uses()).hasSize(1);
    assertThat(new PackageCalculationEvidence(json).validatePair(source, finance, null, null)).isTrue();
    assertThat(source.getUnitPrice()).isEqualByComparingTo("19.2");
  }

  @Test void blankMakeWithConfirmedNoScrapRetainsPiecePricingAndDoesNotInventScrapUse() {
    var source = make(); var make = new MakePartCalculationEvidence(json); var row = make.rows(source).getFirst();
    row.setItemProcessType(MakePartProcessTypePolicy.PROCESS_TYPE_BLANK); row.setNoScrapConfirmed(true);
    row.setScrapCode(null); row.setScrapUnitPrice(BigDecimal.ZERO); row.setScrapInputSnapshotJson(null);
    var raw = codec.decode(row.getRawInputSnapshotJson(), MonthlyPreparationPrice.class);
    var inputs = inputs("P/MAKE", Map.of(raw.request(), raw.selection()),
        List.of(new Use("P/MAKE/make-0/raw", raw.request(), d("2.5"))));
    source.setUnitPrice(d("120")); source.setAmount(d("300"));
    source.setInputSnapshotJson(make.withRows(source.getInputSnapshotJson(), new MakePartPriceCalculator().calculate(List.of(row))));
    source.setInputSnapshotJson(evidence.attach(source, inputs));
    var finance = projection.project(source);
    assertThat(finance.getUnitPrice()).isEqualByComparingTo("100");
    assertThat(finance.getAmount()).isEqualByComparingTo("250");
    assertThat(make.rows(finance).getFirst().getScrapUnitPrice()).isZero();
    assertThat(evidence.read(finance).uses()).hasSize(1);
  }

  @Test void rejectsInconsistentSavedReferencesAndP0BeforeProducingFinance() throws Exception {
    var wrongId = direct(false); wrongId.setMonthlyPriceId(999L);
    assertThatThrownBy(() -> projection.project(wrongId)).hasMessageContaining("引用");
    var wrongType = direct(false); wrongType.setMonthlyPricingType("HOUSEHOLD_INQUIRY");
    assertThatThrownBy(() -> projection.project(wrongType)).hasMessageContaining("引用");
    var wrongP1 = direct(false); wrongP1.setUnitPrice(d("13")); wrongP1.setAmount(d("32.5"));
    assertThatThrownBy(() -> projection.project(wrongP1)).hasMessageContaining("P1");
    var wrongP0 = direct(false);
    var captured = codec.decode(wrongP0.getInputSnapshotJson(), MonthlyPreparationPrice.class);
    wrongP0.setInputSnapshotJson(codec.encode(new MonthlyPreparationPrice(captured.snapshotSchema(), captured.sourceKind(),
        captured.request(), captured.selection(), d("11"), captured.customerPrice(), captured.unitPriceMultiplier(),
        captured.path(), captured.quantity(), captured.monthlyInputs())));
    assertThatThrownBy(() -> projection.project(wrongP0)).hasMessageContaining("P0");
  }

  @Test void rejectsForgedHouseholdExclusionPathAndMissingSourceEvidence() throws Exception {
    var source = pack(); var tree = json.readTree(source.getInputSnapshotJson());
    ((ObjectNode) tree.path("components").get(1).path("householdUse")).put("path", "OTHER/HH");
    source.setInputSnapshotJson(tree.toString());
    assertThatThrownBy(() -> projection.project(source)).hasMessageContaining("排除路径");
    var missing = direct(false); missing.setInputSnapshotJson(null);
    assertThatThrownBy(() -> projection.project(missing)).hasMessageContaining("月价");
  }

  @Test void zeroUseIsCopiedWithoutInventingAPriceOrMonthlyAdoption() {
    var source = item("ZERO", "MONTHLY_PRICE", "0", "0"); source.setUnitPrice(null);
    var finance = projection.project(source);
    assertThat(finance.getUnitPrice()).isNull(); assertThat(finance.getAmount()).isZero();
    assertThat(finance.getInputSnapshotJson()).isNull();
  }

  PricePrepareItem direct(boolean household) {
    String code = household ? "HH" : "NORMAL", quantity = household ? ".75" : "2.5";
    String p0 = household ? "20.9853" : "10", p1 = household ? p0 : "12";
    var request = request(code, "210"); var selected = selected(1L, household, p0);
    var inputs = inputs("P/" + code, Map.of(request, selected), List.of(new Use("P/" + code, request, d(quantity))));
    var source = item(code, "MONTHLY_PRICE", quantity, p1);
    source.setMonthlyPriceId(1L); source.setMonthlyPricingType(selected.fact().type().name()); source.setResultRefId(1L);
    source.setInputSnapshotJson(codec.encode(MonthlyPreparationPrice.of(
        new QuotationPriceSession.Value(request, selected, d(p0), d(p1)), "P/" + code, d(quantity)).withInputs(inputs)));
    return source;
  }

  PricePrepareItem make() {
    var raw = request("RAW", "220"); var scrap = request("SCRAP", "210");
    var rawPrice = selected(2L, false, "100"); var scrapPrice = selected(3L, false, "10");
    var inputs = inputs("P/MAKE", Map.of(raw, rawPrice, scrap, scrapPrice),
        List.of(new Use("P/MAKE/make-0/raw", raw, d("1")), new Use("P/MAKE/make-0/scrap", scrap, d(".25"))));
    var row = new MakePartPriceCalcRow(); row.setId(50L); row.setCalcBatchId("MPP12-MAKE-60"); row.setSourceCostingRowId(9L);
    row.setParentMaterialNo("MAKE"); row.setBusinessUnitType("COMMERCIAL"); row.setPricingMonth("2026-10");
    row.setChildMaterialNo("RAW"); row.setItemProcessType(MakePartProcessTypePolicy.PROCESS_TYPE_RAW);
    row.setGrossWeightG(d("400")); row.setNetWeightG(d("300")); row.setRawUnitPrice(d("120"));
    row.setScrapCode("SCRAP"); row.setScrapUnitPrice(d("12")); row.setNoScrapConfirmed(false);
    row.setRawInputSnapshotJson(input(raw, rawPrice, "100", "120"));
    row.setScrapInputSnapshotJson(input(scrap, scrapPrice, "10", "12"));
    var parent = new BomCostingRow(); parent.setId(9L); parent.setMaterialCode("MAKE"); parent.setPriceOrgCode("220");
    parent.setBusinessUnitType("COMMERCIAL"); parent.setPeriodMonth("2026-10");
    var source = item("MAKE", "MAKE_PART_PRICE", "2.5", "46.8"); source.setPriceOrgCode("220");
    source.setInputSnapshotJson(new MakePartCalculationEvidence(json).capture(parent, new MakePartPriceCalculator().calculate(List.of(row))));
    source.setInputSnapshotJson(evidence.attach(source, inputs)); return source;
  }

  PricePrepareItem pack() {
    var raw = request("RAW", "210"); var selected = selected(4L, false, "7");
    var inputs = inputs("P/PACK", Map.of(raw, selected), List.of(new Use("P/PACK/pack-1", raw, d("6"))));
    var parent = new PackageComponentPrice(); parent.setPackageMaterialCode("PACK"); parent.setBusinessUnitType("COMMERCIAL");
    parent.setPriceOrgCode("210"); parent.setPeriodMonth("2026-10"); parent.setPackageParentBaseQty(d("5"));
    parent.setSourceRawHierarchyId(100L); parent.setSourcePath("/P/PACK/");
    var ordinary = new PackageComponentPriceDetail(); ordinary.setSourceHierarchyId(101L); ordinary.setSourcePath("/P/PACK/RAW/");
    ordinary.setChildMaterialCode("RAW"); ordinary.setPriceSource("MONTHLY_PRICE"); ordinary.setPriceType("NORMAL");
    ordinary.setQtyPerParent(d("12")); ordinary.setChildParentBaseQty(d("3")); ordinary.setChildUnitPrice(d("8"));
    ordinary.setChildAmount(d("96")); ordinary.setInputSnapshotJson(input(raw, selected, "7", "8"));
    var household = new PackageComponentPriceDetail(); household.setSourceHierarchyId(102L); household.setSourcePath("/P/PACK/HH/");
    household.setChildMaterialCode("HH"); household.setPriceSource(PackageComponentPriceDetail.HOUSEHOLD_EXCLUDED);
    household.setQtyPerParent(d("3")); household.setChildParentBaseQty(d("2"));
    household.setHouseholdUse(new Use("P/PACK/HH", request("HH", "210"), d(".75")));
    var source = item("PACK", "PACKAGE_PRICE", "2.5", "19.2");
    source.setInputSnapshotJson(new PackageCalculationEvidence(json).capture(parent, List.of(ordinary, household)));
    source.setInputSnapshotJson(evidence.attach(source, inputs)); return source;
  }

  PricePrepareItem item(String code, String type, String quantity, String price) {
    var item = new PricePrepareItem(); item.setId(900L); item.setPrepareNo("OA_PREPARE"); item.setMaterialCode(code);
    item.setBusinessUnitType("COMMERCIAL"); item.setPriceOrgCode("210"); item.setPeriodMonth("2026-10");
    item.setStatus("READY"); item.setResultRefType(type); item.setQuantity(d(quantity)); item.setUnitPrice(d(price));
    item.setAmount(d(quantity).multiply(d(price))); item.setSettlementKey("P/" + code); return item;
  }
  MonthlyPreparationInputs inputs(String path, Map<MonthlyPriceRequest, Selection> selected, List<Use> uses) {
    return MonthlyPreparationInputs.capture(new MonthlyAdoptionPlan(selected, uses, Set.of()), path);
  }
  String input(MonthlyPriceRequest request, Selection selected, String p0, String p1) {
    return codec.encode(MonthlyPreparationPrice.read(new QuotationPriceSession.Value(request, selected, d(p0), d(p1))));
  }
  Selection selected(long id, boolean household, String price) {
    var source = SourceEvidence.ofJson("{\"source\":\"saved-projection-test\"}");
    var fact = household ? PriceFact.household(d(price), d(".085"), source) : PriceFact.normal(d(price), source, Set.of());
    return new Selection(id, new MonthlyPriceCoverage(Set.of("210", "220"), QuantityInterval.all(), ConditionDomain.any()), fact);
  }
  MonthlyPriceRequest request(String code, String org) {
    return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.of(2026, 10), "COMMERCIAL", code,
        null, "件", "CNY", TaxBasis.EXCLUDED, null), org, NonCuConditions.empty(), BigDecimal.ONE);
  }
  static BigDecimal d(String value) { return new BigDecimal(value); }
}
