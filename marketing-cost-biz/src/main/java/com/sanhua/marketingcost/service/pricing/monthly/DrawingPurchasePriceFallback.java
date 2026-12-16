package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.PricingType;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Selection;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.*;
import java.util.*;
import java.util.function.Function;

/** 料号确实缺价时，按图号、型号或完整规格查已经声明的整件采购价。 */
final class DrawingPurchasePriceFallback {
  private DrawingPurchasePriceFallback() {}
  private static final ObjectMapper JSON = new ObjectMapper();

  static Batch resolve(Context context, Batch direct, BomSpecificationPriceIdentity identities,
      Map<String, Map<String, Set<String>>> drawings, Map<Item, String> scopes,
      Function<Collection<Item>, Batch> readSources) {
    var pending = new LinkedHashSet<Item>();
    var codes = new LinkedHashMap<String, Set<String>>();
    direct.problems().forEach((item, problem) -> {
      if (problem.reason() != Failure.MISSING || item.purpose() != Purpose.MATERIAL
          || ElectronicDrawingSupplyMode.isPriceCode(item.materialCode())) return;
      if (item.materialCode() != null && !item.materialCode().isBlank())
        codes.computeIfAbsent(item.organization(), ignored -> new LinkedHashSet<>()).add(item.materialCode());
      pending.add(item);
    });
    if (pending.isEmpty()) return direct;
    var catalog = new HashMap<String, Map<String, BomSpecificationPriceIdentity.PurchaseTerms>>();
    codes.forEach((org, group) -> catalog.put(org, identities.purchaseTerms(context, org, group)));
    var values = new LinkedHashMap<>(direct.values());
    var issues = new LinkedHashMap<>(direct.problems());
    var candidates = new LinkedHashMap<>(direct.candidates());
    var tried = new HashMap<Item, Set<String>>();
    // A confirmed drawing, the active U9 drawing, then the model and full specifications.
    for (var step : Step.values()) {
      if (pending.isEmpty()) break;
      var probes = new LinkedHashMap<Item, List<Item>>();
      var batch = new LinkedHashSet<Item>();
      for (var item : pending) {
        String code = Objects.toString(item.materialCode(), "").trim();
        var terms = catalog.getOrDefault(item.organization(), Map.of()).get(code);
        if (terms != null && terms.designated()) continue;
        var numbers = new LinkedHashSet<String>();
        switch (step) {
          case CONFIRMED -> numbers.addAll(drawings.getOrDefault(item.organization(), Map.of()).getOrDefault(code, Set.of()));
          case DRAWING -> { if (terms != null) numbers.add(terms.drawing()); }
          case MODEL_OR_SPEC -> {
            if (terms != null) { numbers.add(terms.model()); numbers.add(terms.specification()); }
            numbers.add(item.specification());
          }
        }
        for (String number : numbers) {
          if (number == null || number.isBlank()) continue;
          number = number.strip();
          if (number.equals("-") || number.equals("/") || ElectronicDrawingSupplyMode.isPriceCode(number)) continue;
          String priceCode = ElectronicDrawingSupplyMode.costingCode("PURCHASE", number);
          String spec = ElectronicDrawingSupplyMode.priceSpecification("PURCHASE", number);
          if (spec.length() > 512 || !tried.computeIfAbsent(item, key -> new HashSet<>()).add(priceCode)) continue;
          var conditions = item.conditions();
          if (scopes.containsKey(item)) conditions = conditions.withMaterialShapeScope(scopes.get(item));
          var probe = new Item(priceCode, item.organization(), item.unit(), spec, item.taxBasis(),
              item.supplier(), conditions, item.basisQuantity(), Purpose.MATERIAL);
          probes.computeIfAbsent(item, ignored -> new ArrayList<>()).add(probe);
          batch.add(probe);
        }
      }
      if (batch.isEmpty()) continue;
      // Read the exact price code. Do not run the opposite real-material lookup recursively.
      var priced = readSources.apply(batch);
      probes.forEach((item, alternatives) -> {
        var matches = new LinkedHashMap<String, Bound>();
        for (var probe : alternatives) {
          var problem = priced.problems().get(probe);
          if (problem != null && problem.reason() != Failure.MISSING) {
            pending.remove(item);
            issues.put(item, problem);
            return;
          }
          var bound = priced.values().get(probe);
          if (bound != null && usable(bound, probe)) matches.put(probe.materialCode(), bound);
        }
        if (matches.isEmpty()) return;
        pending.remove(item);
        if (matches.size() > 1) {
          issues.put(item, new Problem(Failure.INVALID_INPUT, "型号和规格匹配到不同整件采购价，请核对：" + String.join("、", matches.keySet())));
          return;
        }
        var source = matches.values().iterator().next();
        var request = consumer(item, source.request());
        var selection = source.candidate().selection();
        // Adopt for the actual BOM material. Keep the original price row, approval and calculation
        // evidence intact. A source monthly ID must never be attached to another material's BOM row.
        var candidate = new Candidate(new Selection(null, selection.applicability(), selection.fact()), null);
        selection.fact().dependencies().forEach(child ->
            MonthlyDrawingPurchasePrices.addCandidate(child, priced.candidates(), candidates));
        candidates.put(request, candidate);
        values.put(item, new Bound(request, candidate));
        issues.remove(item);
      });
    }
    return new Batch(values, issues, candidates);
  }

  private static boolean usable(Bound bound, Item probe) {
    var selected = bound.candidate().selection();
    if (!probe.materialCode().equals(bound.request().materialCode()) || selected.fact().type() != PricingType.NORMAL
        || selected.applicability().specialPolicyRevision() != null) return false;
    try {
      var evidence = JSON.readTree(selected.fact().evidence().json());
      var row = evidence.path("source").path("selected");
      String sourceUnit = row.path("unit").asText(evidence.path("unit").asText(null));
      return !evidence.has("specialPricePolicy") && MonthlyInquiryPriceSource.compatibleUnit(probe.unit(), sourceUnit);
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      throw new MonthlyPriceProblem(Failure.EVIDENCE_UNAVAILABLE, "整件采购价的来源依据无法读取");
    }
  }

  private static MonthlyPriceRequest consumer(Item item, MonthlyPriceRequest source) {
    var family = source.family();
    boolean onlySpec = item.materialCode() == null || item.materialCode().isBlank();
    return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(family.month(), family.businessUnitType(),
        onlySpec ? family.materialCode() : item.materialCode(), item.specification(), family.unit(), family.currency(),
        family.taxBasis(), family.requestedSupplierCode(), onlySpec), source.priceOrgCode(), source.conditions(),
        source.priceBasisQuantity(), source.annualUsagePieces());
  }

  private enum Step { CONFIRMED, DRAWING, MODEL_OR_SPEC }
}
