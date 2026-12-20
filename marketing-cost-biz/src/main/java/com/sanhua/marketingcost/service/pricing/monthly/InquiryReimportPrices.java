package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies;
import com.sanhua.marketingcost.service.pricing.inquiry.InquiryPriceRepository;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Selection;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPriceService.InquiryPublication;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.springframework.stereotype.Component;

/** 询价重传与新月价同事务生效。保留旧报价的真实料号、计价单位和组织，不复用旧报价单的选供决定。 */
@Component
public class InquiryReimportPrices {
  private final InquiryPriceRepository inquiries;
  private final VoidedSourceMonthlyPrices withdrawals;
  private final MonthlyPriceStorage storage;
  private final MonthlyInquiryPriceSource source;
  private final MonthlyPriceDocumentCodec codec;
  private final InquiryMonthlyPrices adoption;
  private final MaterialSpecialPricePolicies policies;

  public InquiryReimportPrices(InquiryPriceRepository inquiries, VoidedSourceMonthlyPrices withdrawals,
      MonthlyPriceStorage storage, MonthlyInquiryPriceSource source, MonthlyPriceDocumentCodec codec,
      InquiryMonthlyPrices adoption, MaterialSpecialPricePolicies policies) {
    this.inquiries = inquiries;
    this.withdrawals = withdrawals;
    this.storage = storage;
    this.source = source;
    this.codec = codec;
    this.adoption = adoption;
    this.policies = policies;
  }

  public void apply(String unit, String month, long batchId, String actor) {
    var revised = withdrawals.revisedInquiries(unit, month, batchId);
    if (revised.isEmpty()) return;

    publish(unit, YearMonth.parse(month), batchId, actor, inquiries.batch(unit, batchId), revised);
  }

  void publish(String unit, YearMonth period, long batchId, String actor,
      List<InquiryPriceRepository.Source> rows, Set<Long> revised) {
    var published = new InquiryPublication("INQUIRY", batchId, rows.getFirst().importedAt());
    var requests = new LinkedHashMap<MonthlyPriceRequest, Boolean>();
    var prior = storage.readByIds(unit, revised);
    for (var old : prior) {
      if (old.family().confirmedPackageItemId() != null) continue;
      var evidence = codec.decode(codec.wrap(old.evidence().json()), JsonNode.class);
      boolean model = "MODEL_FALLBACK".equals(evidence.path("source").path("materialMatch").asText());
      for (var fragment : old.applicability().fragments()) {
        for (var org : fragment.organizations()) requests.put(probe(old.family(), org), model);
      }
    }
    var current = new HashSet<Long>();
    for (var row : rows) current.add(row.id());
    if (requests.isEmpty()) return;
    var rules = policies.read(requests.keySet(), true);
    requests.keySet().removeIf(request -> rules.containsKey(request)
        && !"INQUIRY".equals(rules.get(request).priceType()));
    var date = published.publishedAt().toLocalDate();
    var revisions = storage.invoiceRevisions(requests.keySet());
    var resolved = new LinkedHashMap<MonthlyPriceRequest, Candidate>();
    for (boolean byModel : List.of(false, true)) {
      var group = new LinkedHashSet<MonthlyPriceRequest>();
      requests.forEach((request, model) -> { if (model == byModel) group.add(request); });
      if (group.isEmpty()) continue;
      resolved.putAll(source.published(unit, period, date, group, byModel).values());
    }
    var candidates = new LinkedHashMap<MonthlyPriceRequest, Candidate>();
    var selections = new LinkedHashMap<MonthlyPriceRequest, Selection>();
    resolved.forEach((request, candidate) -> {
      var fact = candidate.selection().fact();
      var evidence = codec.decode(codec.wrap(fact.evidence().json()), JsonNode.class);
      if (Collections.disjoint(current, PriceImportReferences.inquiryRows(evidence))) return;
      var priced = storage.withInvoiceRevision(candidate, revisions.get(request));
      var rule = rules.get(request);
      if (rule != null) priced = policies.stampPublication(request, priced, rule);
      candidates.put(request, priced);
      selections.put(request, priced.selection());
    });
    if (candidates.isEmpty()) return;
    storage.lockAndCheckSupplierRatios(unit, date, new MonthlyAdoptionPlan(selections, List.of(), Set.of()));
    adoption.save(published, actor, candidates, prior);
  }

  private static MonthlyPriceRequest probe(MonthlyPriceFamilyKey family, String org) {
    return new MonthlyPriceRequest(family, org, NonCuConditions.empty(), BigDecimal.ONE);
  }
}
