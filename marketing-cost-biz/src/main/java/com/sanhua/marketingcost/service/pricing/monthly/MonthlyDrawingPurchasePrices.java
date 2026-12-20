package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Problem;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.*;
import java.util.*;
import java.util.function.Function;

/** Reuse actual material/model prices, retaining their original monthly identity and supplier decisions. */
final class MonthlyDrawingPurchasePrices {
  private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

  private enum Lookup { MATERIAL_NUMBER, SPECIFICATION, DECLARATION }
  private MonthlyDrawingPurchasePrices() {}

  static boolean hasPurchases(Collection<Item> items) {
    return items.stream().anyMatch(MonthlyDrawingPurchasePrices::isPurchase);
  }

  static boolean isPurchase(Item item) {
    return number(item)!=null;
  }

  static Batch read(Collection<Item> items, Function<Collection<Item>, Batch> reader) {
    var pending = new LinkedHashSet<>(items);
    var values = new LinkedHashMap<Item,Bound>();
    var issues = new LinkedHashMap<Item,Problem>();
    var candidates = new LinkedHashMap<MonthlyPriceRequest,Candidate>();
    // Ordinary material number, then the explicitly entered model, then the drawing-specific supplement.
    for (var stage : Lookup.values()) {
      if (pending.isEmpty()) break;
      var probes = new LinkedHashMap<Item,Item>();
      for (var item : pending) {
        String number = number(item);
        if (stage==Lookup.DECLARATION) probes.put(item,item);
        else if (number!=null && (stage==Lookup.SPECIFICATION || number.length()<=64 && !ElectronicDrawingSupplyMode.isPriceCode(number))) {
          probes.put(item,new Item(stage==Lookup.MATERIAL_NUMBER ? number : "",item.organization(),item.unit(),stage==Lookup.MATERIAL_NUMBER ? null : number,
              item.taxBasis(),item.supplier(),item.conditions(),item.basisQuantity(),item.purpose()));
        }
      }
      if (probes.isEmpty()) continue;
      var batch = reader.apply(new LinkedHashSet<>(probes.values()));
      for (var entry : probes.entrySet()) {
        var bound = batch.values().get(entry.getValue());
        var issue = batch.problems().get(entry.getValue());
        if (bound!=null && (stage==Lookup.DECLARATION || !ElectronicDrawingSupplyMode.isPriceCode(bound.request().materialCode())
            && usableInquiry(bound, entry.getKey().unit(), stage))) {
          addCandidate(bound.request(),batch.candidates(),candidates);
          values.put(entry.getKey(),bound);
          pending.remove(entry.getKey());
        } else if (issue!=null && (stage==Lookup.DECLARATION || issue.reason()!=Failure.MISSING)) {
          issues.put(entry.getKey(),issue);
          pending.remove(entry.getKey());
        }
      }
    }
    return new Batch(values,issues,candidates);
  }

  static void addCandidate(MonthlyPriceRequest request, Map<MonthlyPriceRequest,Candidate> found,
      Map<MonthlyPriceRequest,Candidate> used) {
    var candidate=Objects.requireNonNull(found.get(request));
    var previous=used.putIfAbsent(request,candidate);
    if (previous==null) candidate.selection().fact().dependencies().forEach(child -> addCandidate(child,found,used));
    else if (!previous.equals(candidate)) throw new MonthlyPriceProblem(Failure.REPLAN_REQUIRED,"图库采购价格依据已变化，请重新检查");
  }

  private static boolean usableInquiry(Bound bound, String unit, Lookup stage) {
    try {
      var source = JSON.readTree(bound.candidate().selection().fact().evidence().json());
      if (!"INQUIRY".equals(source.path("sourceKind").asText())) return true;
      var rule = source.path("source").path("selected").path("original").path("rule");
      // 型号抄入料号栏后，图库仍在按规格查找这一步采用原型号，不能改挂成实际料号月价。
      if (stage == Lookup.MATERIAL_NUMBER && rule.path("materialCode").asText("").isBlank()) return false;
      return MonthlyInquiryPriceSource.compatibleUnit(unit, rule.path("unit").asText(null));
    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
      throw new MonthlyPriceProblem(Failure.EVIDENCE_UNAVAILABLE,"图库采购历史价格依据无法读取");
    }
  }

  private static String number(Item item) {
    return item.purpose()==Purpose.MATERIAL
        ? ElectronicDrawingSupplyMode.purchaseNumber(item.materialCode(),item.specification()) : null;
  }
}
