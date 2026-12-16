package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Context;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Problem;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.Batch;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.Item;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.Purpose;
import java.util.*;
import java.util.function.Function;

/** Keep the BOM input unchanged and bind it to the real source request for adoption and tracing. */
final class ElectronicDrawingPriceFallback {
  private ElectronicDrawingPriceFallback() {}

  static Batch resolve(Context context, Batch direct, BomSpecificationPriceIdentity identities,
      Map<Item, String> shapeScopes, Function<Collection<Item>, Batch> readSources) {
    var missing = new LinkedHashMap<String, Set<String>>();
    direct.problems().forEach((item, problem) -> {
      if (problem.reason() == Failure.MISSING && item.materialCode() != null && !item.materialCode().isBlank()
          && (item.purpose() == Purpose.MATERIAL || item.purpose() == Purpose.OUTSOURCE_PROCESS_FEE))
        missing.computeIfAbsent(item.organization(), key -> new LinkedHashSet<>()).add(item.materialCode());
    });
    var drawings = new HashMap<String, Map<String, Set<String>>>();
    missing.forEach((org, codes) -> drawings.put(org, identities.drawingNumbers(context, org, codes)));
    var issues = new LinkedHashMap<>(direct.problems());
    var probes = new LinkedHashMap<Item, List<Item>>();
    direct.problems().forEach((item, problem) -> {
      if (item.materialCode() == null || item.materialCode().isBlank() || problem.reason() != Failure.MISSING || item.purpose() != Purpose.MATERIAL && item.purpose() != Purpose.OUTSOURCE_PROCESS_FEE) return;
      var numbers = drawings.getOrDefault(item.organization(), Map.of()).get(item.materialCode());
      if (numbers == null || numbers.isEmpty()) return;
      if (numbers.size() > 1) {
        issues.put(item, new Problem(Failure.INVALID_INPUT, "此图库料号对应多个图号：" + String.join("、", numbers)));
        return;
      }
      String drawing = numbers.iterator().next();
      var conditions = item.conditions();
      if (shapeScopes.containsKey(item)) conditions = conditions.withMaterialShapeScope(shapeScopes.get(item));
      var alternatives = new ArrayList<Item>();
      for (var code : identities.drawingPriceCodes(context, item.organization(), drawing, item.unit())) {
        // Whole purchases have their own exact lookup. A fee can never supply a material price.
        if (com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.isPriceCode(code)
            && (item.purpose() == Purpose.MATERIAL || code.startsWith("DRAW-P"))) continue;
        var probe = new Item(code, item.organization(), item.unit(), drawing, item.taxBasis(),
            item.supplier(), conditions, item.basisQuantity(), item.purpose());
        if (!probe.equals(item)) alternatives.add(probe);
      }
      if (!alternatives.isEmpty()) probes.put(item, alternatives);
    });
    var values = new LinkedHashMap<>(direct.values());
    var candidates = new LinkedHashMap<>(direct.candidates());
    if (!probes.isEmpty()) {
      var all = new LinkedHashSet<Item>();
      probes.values().forEach(all::addAll);
      var priced = readSources.apply(all);
      probes.forEach((item, alternatives) -> {
        var matches = new LinkedHashMap<MonthlyPriceRequest, MonthlyQuotationPrices.Bound>();
        for (var probe : alternatives) {
          var issue = priced.problems().get(probe);
          if (issue != null && issue.reason() != Failure.MISSING) {
            issues.put(item, issue);
            return;
          }
          var match = priced.values().get(probe);
          if (match != null && (item.purpose() != Purpose.OUTSOURCE_PROCESS_FEE
              || match.candidate().selection().fact().type() != MonthlyAdoptionPlan.PricingType.HOUSEHOLD_INQUIRY))
            matches.put(match.request(), match);
        }
        if (matches.size() > 1) {
          var codes = new TreeSet<String>();
          matches.keySet().forEach(request -> codes.add(request.materialCode()));
          issues.put(item, new Problem(Failure.INVALID_INPUT, "图号 " + alternatives.getFirst().specification()
              + " 对应多个可用价格料号，请核对：" + String.join("、", codes)));
        } else if (matches.size() == 1) {
          var match = matches.values().iterator().next();
          var request = match.request().forDrawing(item.materialCode(), item.specification(), alternatives.getFirst().specification());
          match.candidate().selection().fact().dependencies().forEach(dependency ->
              MonthlyDrawingPurchasePrices.addCandidate(dependency, priced.candidates(), candidates));
          candidates.put(request, match.candidate());
          values.put(item, new MonthlyQuotationPrices.Bound(request, match.candidate()));
          issues.remove(item);
        }
      });
    }
    return DrawingPurchasePriceFallback.resolve(context, new Batch(values, issues, candidates),
        identities, drawings, shapeScopes, readSources);
  }
}
