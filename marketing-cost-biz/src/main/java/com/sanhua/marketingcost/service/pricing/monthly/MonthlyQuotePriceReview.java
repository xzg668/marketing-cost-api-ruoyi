package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Selection;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Context;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Purpose;
import java.util.*;
import org.springframework.dao.ConcurrencyFailureException;

/** 仅检查本次 BOM 真正消费的月价。保留各自的组织、供应商、用量、用途及税口径。 */
final class MonthlyQuotePriceReview {
  private final Context context;
  private final MonthlyAdoptionPlan plan;
  private final Map<MonthlyPriceRequest, Purpose> purposes = new HashMap<>();

  MonthlyQuotePriceReview(QuotationPriceSession session) {
    context = session.context();
    plan = session.plan();
    session.inspected().values().forEach((input, value) -> purposes.put(value.request(), input.purpose()));
    // 联动等公式带出的废料依赖没有单独的 BOM 行。
    plan.uses().forEach(use -> purposes.putIfAbsent(use.request(), Purpose.MATERIAL));
  }

  private Context context(Purpose purpose) {
    return purpose == Purpose.PACKAGE ? MonthlyQuotationPrices.packagingContext(context) : context;
  }

  private Map<Purpose, Set<MonthlyPriceRequest>> groups(Set<Long> ids) {
    var groups = new EnumMap<Purpose, Set<MonthlyPriceRequest>>(Purpose.class);
    plan.selections().forEach((request, selected) -> {
      if (selected.monthlyPriceId() == null || request.family().confirmedPackageItemId() != null) return;
      if (ids != null && !ids.contains(selected.monthlyPriceId())) return;
      groups.computeIfAbsent(purposes.getOrDefault(request, Purpose.SCRAP), ignored -> new LinkedHashSet<>())
          .add(request);
    });
    return groups;
  }

  /** 按现行取价顺序试算，缺价、待选供应商或金额相同都不能撤销有效月价。 */
  Set<Long> changes(MonthlyPriceCandidateResolver sources, MonthlyMaterialPrices prices) {
    var changed = new TreeSet<Long>();
    groups(null).forEach((purpose, requests) -> {
      var scope = context(purpose);
      var candidates = purpose == Purpose.SCRAP
          ? sources.resolveScrap(scope, requests, children -> prices.resolveScrapCandidates(scope, children))
          : sources.resolve(scope, requests, children -> prices.resolveScrapCandidates(scope, children));
      for (var request : requests) {
        var next = candidates.values().get(request);
        var old = plan.selections().get(request);
        if (next != null && changedPrice(old, next.selection())) changed.add(old.monthlyPriceId());
      }
    });
    return changed;
  }

  private static boolean changedPrice(Selection before, Selection after) {
    var old = before.fact();
    var current = after.fact();
    // 家用整件与普通展开的计价树不同，不能在已确定的计价范围上直接互换。
    return old.type() == current.type() && (old.price().compareTo(current.price()) != 0
        || !Objects.equals(old.householdRate(), current.householdRate()));
  }

  /** 旧价停用后由正式取价器核对适用范围、最新来源、依赖和财务修订，再整体采用。 */
  MonthlyAdoptionPlan replacement(MonthlyMaterialPrices prices, Set<Long> changed, Set<Long> retired) {
    var selected = new LinkedHashMap<MonthlyPriceRequest, Selection>();
    var confirmed = new HashSet<Long>();
    groups(retired).forEach((purpose, requests) -> {
      var scope = context(purpose);
      var candidates = purpose == Purpose.SCRAP
          ? prices.resolveScrapCandidates(scope, requests) : prices.resolveCandidates(scope, requests);
      for (var request : requests) {
        var next = candidates.values().get(request);
        var old = plan.selections().get(request);
        if (next == null || old.fact().type() != next.selection().fact().type()) throw sourceChanged();
        if (changedPrice(old, next.selection())) confirmed.add(old.monthlyPriceId());
      }
      candidates.values().forEach((request, value) -> {
        Selection previous = selected.putIfAbsent(request, value.selection());
        if (previous != null && !previous.equals(value.selection())) throw sourceChanged();
      });
    });
    if (!confirmed.containsAll(changed)) throw sourceChanged();
    // 只采用实际计价路径及其可达依赖，试算中旁路读取的价格不得落库。
    var uses = plan.uses().stream().filter(use -> selected.containsKey(use.request())).toList();
    var reachable = new LinkedHashMap<MonthlyPriceRequest, Selection>();
    var pending = new ArrayDeque<MonthlyPriceRequest>();
    uses.forEach(use -> pending.add(use.request()));
    while (!pending.isEmpty()) {
      var request = pending.remove();
      var value = selected.get(request);
      if (value == null) throw sourceChanged();
      if (reachable.putIfAbsent(request, value) == null) pending.addAll(value.fact().dependencies());
    }
    if (reachable.isEmpty()) throw sourceChanged();
    return new MonthlyAdoptionPlan(reachable, uses, Set.of(), plan.ordinaryScopeRequests());
  }

  private static ConcurrencyFailureException sourceChanged() {
    return new ConcurrencyFailureException("月价来源或适用范围已变化，请重新核算");
  }
}
