package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPriceService.FirstUse;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPriceService.InquiryPublication;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceStorage.StoredPrice;
import java.util.*;
import org.springframework.stereotype.Component;

/** 在询价发布的同一事务内锁价。只补本次发布涉及的空缺范围，保留其他有效来源。 */
@Component
public final class InquiryMonthlyPrices {
  private final MonthlyPriceStorage storage;
  private final MonthlyPriceDocumentCodec codec;

  public InquiryMonthlyPrices(MonthlyPriceStorage storage, MonthlyPriceDocumentCodec codec) {
    this.storage = storage;
    this.codec = codec;
  }

  void save(InquiryPublication publication, String actor, Map<MonthlyPriceRequest, Candidate> candidates,
      Collection<StoredPrice> prior) {
    if (candidates.isEmpty()) return;
    var selections = new LinkedHashMap<MonthlyPriceRequest, MonthlyAdoptionPlan.Selection>();
    var families = new TreeSet<MonthlyPriceFamilyKey>();
    candidates.forEach((request, candidate) -> {
      var selected = candidate.selection();
      if (selected.monthlyPriceId() != null || !selected.fact().dependencies().isEmpty())
        throw new IllegalArgumentException("询价发布只能锁定本次直接来源");
      selections.put(request, selected);
      families.add(request.family());
    });
    storage.lockAndCheckFinance(new MonthlyAdoptionPlan(selections, List.of(), Set.of()));
    storage.lockFamilies(families);
    var previous = new HashMap<MonthlyPriceFamilyKey, List<MonthlyPriceCoverage>>();
    for (var row : prior)
      previous.computeIfAbsent(row.family(), ignored -> new ArrayList<>()).addAll(row.applicability().fragments());
    var occupied = new HashMap<MonthlyPriceFamilyKey, List<MonthlyPriceApplicability>>();
    for (var row : storage.readFamilies(families))
      occupied.computeIfAbsent(row.family(), ignored -> new ArrayList<>()).add(row.applicability());

    candidates.forEach((request, candidate) -> {
      var family = request.family();
      var existing = occupied.computeIfAbsent(family, ignored -> new ArrayList<>());
      var available = previousScope(request, candidate, previous.getOrDefault(family, List.of()), candidates);
      for (var scope : existing) available = available.flatMap(value -> value.subtract(scope));
      if (available.isEmpty()) return;
      var first = new FirstUse(2, null, List.of(), List.of(), family.specificationOnly(),
          family.confirmedPackageItemId(), publication);
      storage.insertPrice(family, available.get(), candidate.selection().fact(), candidate.householdSourceId(),
          codec.unwrap(codec.encode(first)), actor);
      existing.add(available.get());
    });
  }

  /** 新旧范围取交集，保留原组织、数量、年用量与条件。一个组织被限定其他价时不能由另一组织带入。 */
  private static Optional<MonthlyPriceApplicability> previousScope(MonthlyPriceRequest request, Candidate candidate,
      List<MonthlyPriceCoverage> prior, Map<MonthlyPriceRequest, Candidate> candidates) {
    var scope = candidate.selection().applicability();
    var parts = new ArrayList<MonthlyPriceCoverage>();
    for (var old : prior) {
      if (!old.organizations().contains(request.priceOrgCode())) continue;
      for (var next : scope.fragments()) {
        old.intersection(next).ifPresent(common -> {
          var orgs = new TreeSet<>(common.organizations());
          orgs.removeIf(org -> !candidate.equals(candidates.get(new MonthlyPriceRequest(request.family(),
              org, request.conditions(), request.priceBasisQuantity()))));
          if (!orgs.isEmpty()) parts.add(new MonthlyPriceCoverage(orgs, common.quantities(),
              common.conditions(), common.annualUsage()));
        });
      }
    }
    return parts.isEmpty() ? Optional.empty() : Optional.of(new MonthlyPriceApplicability(parts, scope.specialPolicyRevision()));
  }
}
