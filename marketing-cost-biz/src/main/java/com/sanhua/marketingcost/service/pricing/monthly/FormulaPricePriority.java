package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.enums.MaterialPriceSourceType;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import java.util.*;

/** Automatic material prices only. A different organization wins only within the same price type's search. */
enum FormulaPricePriority {
  PROTECTED, LOCAL_LINKED, OTHER_LINKED, LOCAL_RANGE, OTHER_RANGE, ORDINARY;

  static FormulaPricePriority of(MaterialPriceSourceType type, boolean local) {
    return switch (type) {
      case LINKED -> local ? LOCAL_LINKED : OTHER_LINKED;
      case RANGE -> local ? LOCAL_RANGE : OTHER_RANGE;
      default -> ORDINARY;
    };
  }

  static FormulaPricePriority of(MonthlyPriceRequest request, SourceEvidence evidence, MonthlyPriceDocumentCodec codec) {
    var document = codec.decode(codec.wrap(evidence.json()), JsonNode.class);
    String kind = document.path("sourceKind").asText();
    if (document.has("specialPricePolicy") || "SCRAP_PRICE".equals(kind) || "HOUSEHOLD_INQUIRY".equals(kind))
      return PROTECTED;
    var type = switch (kind) {
      case "LINKED", "LINKED_LEGACY" -> MaterialPriceSourceType.LINKED;
      case "RANGE_FACTOR", "RANGE_LEGACY_FACTOR", "RANGE_QTY" -> MaterialPriceSourceType.RANGE;
      default -> null;
    };
    if (type == null) return ORDINARY;
    var selected = document.path("source").path("RANGE_LEGACY_FACTOR".equals(kind) ? "selectedRule" : "selected");
    String org = selected.path("orgCode").asText("");
    return of(type,org.isBlank() || org.equals(request.priceOrgCode()));
  }

  static boolean eligible(MonthlyPriceRequest request) {
    String scope = request.conditions().materialShapeScope();
    return !request.materialCode().isBlank() && request.family().confirmedPackageItemId() == null
        && !MaterialShapePriceScope.isProcessingFee(scope) && MaterialShapePriceScope.pinnedSource(scope) == null;
  }

  static MonthlyMaterialPrices.Lookup forQuotation(Collection<MonthlyPriceRequest> requests,
      MonthlyMaterialPrices.Lookup lookup, MonthlyPriceCandidateResolver sources, MonthlyPriceDocumentCodec codec) {
    var saved = lookup.values();
    var groups = new HashMap<String,Map<String,List<MonthlyPriceRequest>>>();
    for (var request : requests) if (saved.containsKey(request) && eligible(request))
      groups.computeIfAbsent(request.family().businessUnitType(), ignored -> new HashMap<>())
          .computeIfAbsent(request.materialCode(), ignored -> new ArrayList<>()).add(request);
    var review = new HashSet<MonthlyPriceRequest>();
    var ranks = new HashMap<MonthlyPriceRequest,FormulaPricePriority>();
    java.util.function.Function<MonthlyPriceRequest,FormulaPricePriority> rankOf =
        r -> ranks.computeIfAbsent(r, key -> of(key, saved.get(key).fact().evidence(), codec));
    groups.forEach((unit, codes) -> {
      for (var row : sources.formulaSources(unit,codes.keySet())) {
        for (var request : codes.getOrDefault(row.materialCode(),List.of())) {
          var rank = rankOf.apply(request);
          boolean local = row.orgCode()==null || row.orgCode().equals(request.priceOrgCode());
          if (of(MaterialPriceSourceType.valueOf(row.priceType()),local).compareTo(rank)<0) review.add(request);
        }
      }
    });
    // A formula can be tax-exclusive while the previously adopted purchase is tax-inclusive.
    // Only compare paired variants requested together. A single explicit tax basis stays exact.
    var requested = new HashSet<>(requests);
    var superseded = new HashSet<MonthlyPriceRequest>();
    for (var request : requested) {
      if (request.family().taxBasis() != TaxBasis.INCLUDED || !saved.containsKey(request) || !eligible(request)) continue;
      var other = taxGroup(request);
      if (!requested.contains(other) || !saved.containsKey(other)) continue;
      var included = rankOf.apply(request);
      var excluded = rankOf.apply(other);
      if (included == excluded || included == PROTECTED || excluded == PROTECTED) continue;
      superseded.add(included.compareTo(excluded) < 0 ? other : request);
    }
    if (superseded.isEmpty())
      return review.isEmpty() ? lookup : new MonthlyMaterialPrices.Lookup(saved, lookup.missing(), review);
    var winners = new LinkedHashMap<>(saved);
    superseded.forEach(winners::remove);
    review.removeAll(superseded);
    return new MonthlyMaterialPrices.Lookup(winners, lookup.missing(), review);
  }

  static MonthlyPriceRequest taxGroup(MonthlyPriceRequest request) {
    return withTax(request, TaxBasis.EXCLUDED);
  }

  static MonthlyPriceRequest withTax(MonthlyPriceRequest request, TaxBasis tax) {
    var family = request.family();
    if (family.taxBasis() == tax) return request;
    return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(family.month(),family.businessUnitType(),
        family.materialCode(),family.specification(),family.unit(),family.currency(),tax,
        family.requestedSupplierCode(),family.specificationOnly(),family.confirmedPackageItemId()),request.priceOrgCode(),
        request.conditions(),request.priceBasisQuantity(),request.annualUsagePieces(),request.drawingUse());
  }

  /** Keep the old fact readable by ID. Only an explicitly upgraded, strictly higher tier can overlap it. */
  private String revision() {
    return MonthlyPriceDocumentCodec.sha256("MATERIAL_FORMULA_PRIORITY_V1|" + name());
  }

  Selection upgrade(MonthlyPriceRequest request, Selection selected) {
    var fragments = selected.applicability().fragments().stream().filter(part -> part.organizations().contains(request.priceOrgCode()))
        .map(part -> new MonthlyPriceCoverage(Set.of(request.priceOrgCode()),part.quantities(),part.conditions(),part.annualUsage()))
        .toList();
    return new Selection(null,new MonthlyPriceApplicability(fragments,revision()),selected.fact());
  }

  boolean replaces(FormulaPricePriority saved, MonthlyPriceApplicability proposed) {
    return this != PROTECTED && compareTo(saved) < 0 && revision().equals(proposed.specialPolicyRevision());
  }
}
