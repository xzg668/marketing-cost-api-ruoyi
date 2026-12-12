package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.entity.SupplierSupplyRatio;
import com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceScope;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.SupplierRatioPricePolicy;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Context;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/** Collects applicable quotes before any individual SRM source can select a supplier. */
final class MonthlyPurchaseQuotes {
  enum Source { FIXED, TIER, ORDER }

  record Quote(Source source, SupplierPriceCandidate supplier, PurchasePriceApproval approval, Candidate candidate) {
    boolean current(LocalDate date) {
      return (supplier.effectiveFrom() == null || !supplier.effectiveFrom().isAfter(date))
          && (supplier.effectiveTo() == null || !supplier.effectiveTo().isBefore(date));
    }
  }

  record Decision(Quote quote, List<Quote> options, List<SupplierSupplyRatio> ratios, SupplierPriceReview review) {}

  private final Map<MonthlyPriceRequest, List<Quote>> quotes = new HashMap<>();
  private final Map<MonthlyPriceRequest, List<SupplierSupplyRatio>> ratios = new HashMap<>();
  private final Map<MonthlyPriceRequest, Set<Source>> available = new HashMap<>();

  void available(MonthlyPriceRequest request, Source source) {
    available.computeIfAbsent(request, ignored -> EnumSet.noneOf(Source.class)).add(source);
  }

  boolean hasSource(MonthlyPriceRequest request, Source source) {
    return available.getOrDefault(request, Set.of()).contains(source);
  }

  void add(MonthlyPriceRequest request, Quote quote, List<SupplierSupplyRatio> active) {
    quotes.computeIfAbsent(request, ignored -> new ArrayList<>()).add(quote);
    ratios.putIfAbsent(request, active);
  }

  boolean hasQuote(MonthlyPriceRequest request, Source source) {
    return quotes.getOrDefault(request, List.of()).stream().anyMatch(quote -> quote.source() == source);
  }

  Decision select(Context context, MonthlyPriceRequest request) {
    List<SupplierSupplyRatio> active = ratios.getOrDefault(request, List.of());
    LocalDate asOf = context.priceAsOfTime().toLocalDate();
    Comparator<Quote> preference = Comparator.comparing((Quote quote) -> quote.current(asOf))
        .thenComparing(quote -> quote.approval() == null ? null : quote.approval().documentDate(),
            Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(Quote::source, Comparator.reverseOrder());
    var perSupplier = new TreeMap<String, Quote>();
    for (Quote quote : quotes.getOrDefault(request, List.of())) {
      perSupplier.merge(quote.supplier().supplierCode(), quote,
          (first, second) -> preference.compare(first, second) >= 0 ? first : second);
    }
    List<Quote> options = List.copyOf(perSupplier.values());
    if (options.size() <= 1) {
      return new Decision(options.isEmpty() ? null : options.getFirst(), options, active, null);
    }
    var suppliers = options.stream().map(Quote::supplier).toList();
    var eligible = SupplierRatioPricePolicy.eligible(suppliers, active);
    var index = SupplierRatioPricePolicy.index(active);
    var primary = SupplierRatioPricePolicy.primarySuppliers(active);
    var chosen = !primary.isEmpty()
        ? eligible.stream().filter(supplier -> primary.contains(SupplierRatioPricePolicy.match(index, supplier)))
            .max(Comparator.comparing(SupplierPriceCandidate::unitPrice).thenComparing(SupplierPriceCandidate::supplierCode)).orElse(null)
        : eligible.stream().anyMatch(supplier -> {
          var ratio = SupplierRatioPricePolicy.match(index, supplier);
          return ratio != null && ratio.getSupplyRatio() != null && ratio.getSupplyRatio().signum() > 0;
        })
            ? SupplierRatioPricePolicy.choose(eligible, active) : null;
    if (chosen != null) return new Decision(perSupplier.get(chosen.supplierCode()), options, active, null);

    var scope = new SupplierPriceScope(context.businessUnitType(), context.oaNo(), context.oaFormItemId(),
        context.month().toString(), asOf, request.priceOrgCode(), request.materialCode(),
        SupplierPriceSelectionService.SRM_PURCHASE);
    var review = SupplierPriceSelectionService.requireRatio(scope, suppliers, active);
    return new Decision(null, options, active, review);
  }
}
