package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.entity.SupplierSupplyRatio;
import com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceScope;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.SupplierRatioPricePolicy;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Context;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Collects applicable quotes before any individual SRM source can select a supplier. */
final class MonthlyPurchaseQuotes {
  enum Source { FIXED, TIER, ORDER }

  record Quote(Source source, SupplierPriceCandidate supplier, PurchasePriceApproval approval, Candidate candidate) {
    static Quote of(Source type, String code, String name, BigDecimal price, LocalDate from, LocalDate to,
        String source, Candidate candidate) {
      var approval = PurchasePriceApproval.parse(source);
      var supplier = new SupplierPriceCandidate(code, code, name, price, from, to, type.name(), source,
          approval == null ? null : approval.documentDate());
      return new Quote(type, supplier, approval, candidate);
    }
  }

  record Decision(Quote quote, List<Quote> options, List<SupplierSupplyRatio> ratios, String rule, SupplierPriceReview review) {}

  private final Map<MonthlyPriceRequest, List<Quote>> quotes = new HashMap<>();
  private final Map<MonthlyPriceRequest, List<SupplierSupplyRatio>> ratios = new HashMap<>();
  private final Map<MonthlyPriceRequest, Integer> tierDocuments = new HashMap<>();

  void recordTierDocuments(MonthlyPriceRequest request, int count) {
    tierDocuments.put(request, count);
  }

  // 同日多张阶梯单分别选档，单张单据的档位范围不能覆盖另一张单的价格变化。
  boolean requiresExactAnnualUsage(MonthlyPriceRequest request, Decision decision) {
    int count = tierDocuments.getOrDefault(request, 0);
    return count > 1 || count == 1 && (decision.quote().source() != Source.TIER || decision.options().size() > 1);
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
    // 审批日仅在同一供方内部比较。执行起止日留作原始依据，不参与普通采购的选价。
    Comparator<Quote> preference = Comparator.comparing((Quote quote) -> quote.supplier().approvalDate(),
            Comparator.nullsFirst(Comparator.naturalOrder()))
        .thenComparing(Quote::source, Comparator.reverseOrder())
        .thenComparing(quote -> quote.supplier().unitPrice());
    var perSupplier = new TreeMap<String, Quote>();
    for (Quote quote : quotes.getOrDefault(request, List.of())) {
      perSupplier.merge(quote.supplier().supplierCode(), quote,
          (first, second) -> preference.compare(first, second) >= 0 ? first : second);
    }
    List<Quote> options = List.copyOf(perSupplier.values());
    if (options.size() <= 1) {
      return new Decision(options.isEmpty() ? null : options.getFirst(), options, active, "SINGLE", null);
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
    if (chosen != null) return new Decision(perSupplier.get(chosen.supplierCode()), options, active, "RATIO_MAX", null);

    // 只放行原先需要补比率的同价候选。保留已确定的主供和明确退出供货的限制。
    if (primary.isEmpty() && SupplierPriceSelectionService.samePrice(eligible)) {
      var same = SupplierRatioPricePolicy.highest(eligible);
      return new Decision(perSupplier.get(same.supplierCode()), options, active, "SAME_PRICE", null);
    }

    var scope = new SupplierPriceScope(context.businessUnitType(), context.oaNo(), context.oaFormItemId(),
        context.month().toString(), asOf, request.priceOrgCode(), request.materialCode(),
        SupplierPriceSelectionService.SRM_PURCHASE);
    var review = SupplierPriceSelectionService.requireRatio(scope, suppliers, active);
    return new Decision(null, options, active, null, review);
  }
}
