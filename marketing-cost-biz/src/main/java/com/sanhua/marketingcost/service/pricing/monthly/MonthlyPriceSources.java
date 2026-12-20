package com.sanhua.marketingcost.service.pricing.monthly;

import static com.sanhua.marketingcost.service.pricing.monthly.FormulaPricePriority.taxGroup;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.enums.MaterialPriceSourceType;
import com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext;
import java.time.LocalDate;
import com.sanhua.marketingcost.service.MaterialPricePriorityService;
import com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceType;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import com.sanhua.marketingcost.mapper.monthly.MonthlyLegacyRangeSourceMapper;
import com.sanhua.marketingcost.mapper.monthly.FormulaPriceSourceMapper;
import com.sanhua.marketingcost.service.pricing.QuotationPreviewReads;
import java.util.*;
import java.util.function.Function;
import org.springframework.stereotype.Component;

/** Read-only routing: household, existing per-material price order, then supplemental fixed. */
@Component
public final class MonthlyPriceSources implements MonthlyPriceCandidateResolver {
  private static final ObjectMapper APPROVAL_EVIDENCE = new ObjectMapper();
  private record ApprovedCandidate(PurchasePriceApproval approval,String supplier,String specification,
      String unit,boolean current) {}
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs materialShapes;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies specialPolicies;
  @org.springframework.beans.factory.annotation.Autowired
  private FormulaPriceSourceMapper formulaRows;
  private final MaterialPricePriorityService priorities;
  private final HouseholdMonthlyPriceSource household;
  private final MonthlyFixedPriceSource fixed;
  private final MonthlySettlementPriceSource settlement;
  private final MonthlyLegacyLinkedPriceSource linked;
  private final MonthlyOriginalLinkedPriceSource originalLinked;
  private final MonthlyLegacyRangePriceSource range;
  private final MonthlyOriginalRangePriceSource originalRange;
  private final MonthlyQuantityRangeSource quantities;
  private final MonthlyLegacyRangeSourceMapper rangeRows;
  private final MonthlySupplementalFixedPriceSource supplemental;
  private final MonthlyScrapPriceSource scrap;
  private final MonthlyOdsPriceSource ods;
  private final MonthlyInvoicePriceSource invoices;
  private final MonthlyInquiryPriceSource inquiries;
  private final MonthlyRepriceSupplementalPriceSource historicalSupplemental;

  public MonthlyPriceSources(MaterialPricePriorityService priorities,HouseholdMonthlyPriceSource household,
      MonthlyFixedPriceSource fixed,MonthlySettlementPriceSource settlement,MonthlyLegacyLinkedPriceSource linked,
      MonthlyOriginalLinkedPriceSource originalLinked,MonthlyLegacyRangePriceSource range,
      MonthlyOriginalRangePriceSource originalRange,MonthlyQuantityRangeSource quantities,
      MonthlyLegacyRangeSourceMapper rangeRows,MonthlySupplementalFixedPriceSource supplemental,MonthlyScrapPriceSource scrap,
      MonthlyOdsPriceSource ods,MonthlyInvoicePriceSource invoices,MonthlyInquiryPriceSource inquiries,
      MonthlyRepriceSupplementalPriceSource historicalSupplemental) {
    this.priorities=priorities;this.household=household;this.fixed=fixed;this.settlement=settlement;
    this.linked=linked;this.originalLinked=originalLinked;this.range=range;this.originalRange=originalRange;
    this.quantities=quantities;this.rangeRows=rangeRows;this.supplemental=supplemental;this.scrap=scrap;
    this.ods=ods;
    this.invoices=invoices;
    this.inquiries=inquiries;
    this.historicalSupplemental=historicalSupplemental;
  }

  @Override public Candidates resolve(Context context,Set<MonthlyPriceRequest> requests,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies) {
    if(requests.isEmpty())return new Candidates(Map.of(),Map.of());
    var special=specialPolicies==null?Map.<MonthlyPriceRequest,com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy>of():specialPolicies.read(requests,false);
    if(!special.isEmpty())return resolveSpecial(context,requests,dependencies,special,false);
    var inherited = new LinkedHashMap<MonthlyPriceRequest, SupplierPriceReviewContext.ProcessingFeePreference>();
    for (var request : requests) {
      String scope = request.conditions().materialShapeScope();
      if (!MaterialShapePriceScope.isProcessingFee(scope)) continue;
      var preference = context.supplierReviews().repriceProcessingFeeSource(request);
      if (preference != null && preference.sourceType().equals(MaterialShapePriceScope.pinnedSource(scope)))
        inherited.put(request, preference);
    }
    if (!inherited.isEmpty()) return resolveRepriceProcessingFees(context, requests, dependencies, inherited);
    var orders=orders(context,requests);
    var supplementalEligible = new LinkedHashSet<MonthlyPriceRequest>();
    var local=resolveOrganization(context,requests,dependencies,orders,true,supplementalEligible);
    var coded=withOtherOrganization(context,requests,local,alternatives->{
      var alternativeOrders=new LinkedHashMap<MonthlyPriceRequest,List<MaterialPricePriorityService.Entry>>();
      for(var request:requests)alternativeOrders.put(otherOrganization(context,request),orders.get(request));
      return resolveOrganization(context,alternatives,dependencies,alternativeOrders,false,supplementalEligible);
    });
    var blockedTaxGroups=requests.stream()
        .filter(request -> coded.values().containsKey(request)
            || coded.problems().containsKey(request) && coded.problems().get(request).reason()!=Failure.MISSING)
        .map(FormulaPricePriority::taxGroup).collect(java.util.stream.Collectors.toSet());
    var pending=requests.stream()
        .filter(request -> !request.family().specificationOnly() && request.family().taxBasis()==TaxBasis.EXCLUDED)
        .filter(request -> !blockedTaxGroups.contains(taxGroup(request)))
        .filter(request -> orders.get(request).size()>1)
        .filter(request -> MaterialShapePriceScope.allows(request.conditions().materialShapeScope(),"INQUIRY"))
        .collect(java.util.stream.Collectors.toCollection(LinkedHashSet::new));
    var publicPrices = coded;
    if (!pending.isEmpty()) publicPrices = fillModelInquiries(context, coded, pending);
    var localPrices = fillSupplemental(context, publicPrices, supplementalEligible);
    return withOtherOrganization(context, requests, localPrices, alternatives -> {
      var noPrices = new LinkedHashMap<MonthlyPriceRequest,Problem>();
      for (var request : alternatives) noPrices.put(request, new Problem(Failure.MISSING, "本组织没有适用补录价"));
      return fillSupplemental(context, new Candidates(Map.of(), noPrices), supplementalEligible);
    });
  }

  private Candidates fillModelInquiries(Context context, Candidates coded, Set<MonthlyPriceRequest> pending) {
    var fallback=MaterialShapePriceScope.read("INQUIRY",pending,batch -> inquiries.readModelFallback(context,batch));
    requireComplete(pending,fallback);
    var values=new LinkedHashMap<>(coded.values());
    var problems=new LinkedHashMap<>(coded.problems());
    fallback.values().forEach((request,candidate) -> { values.put(request,candidate); problems.remove(request); });
    fallback.problems().forEach((request,problem) -> {
      if (problem.reason()!=Failure.MISSING) problems.put(request,problem);
    });
    return new Candidates(values,problems);
  }

  /** Supplemental prices are only considered after all eligible public sources. */
  private Candidates fillSupplemental(Context context, Candidates original, Set<MonthlyPriceRequest> eligible) {
    var batch = new LinkedHashSet<MonthlyPriceRequest>();
    var resolved = new HashSet<MonthlyPriceRequest>();
    original.values().keySet().forEach(request -> resolved.add(taxGroup(request)));
    original.problems().forEach((request, problem) -> {
      if (problem.reason() != Failure.MISSING) resolved.add(taxGroup(request));
    });
    original.problems().forEach((request, problem) -> {
      if (eligible.contains(request) && !resolved.contains(taxGroup(request))) batch.add(request);
    });
    if (batch.isEmpty()) return original;
    var found = MaterialShapePriceScope.read("FIXED", batch, group -> {
      var current = supplemental.read(context, group);
      requireComplete(group, current);
      return historicalSupplemental.fill(context, current);
    });
    requireComplete(batch, found);
    var values = new LinkedHashMap<>(original.values());
    var problems = new LinkedHashMap<>(original.problems());
    found.values().forEach((request, value) -> { values.put(request, value); problems.remove(request); });
    found.problems().forEach((request, problem) -> {
      if (problem.reason() != Failure.MISSING) problems.put(request, problem);
    });
    return new Candidates(values, problems);
  }

  private Candidates resolveOrganization(Context context,Set<MonthlyPriceRequest> requests,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies,
      Map<MonthlyPriceRequest,List<MaterialPricePriorityService.Entry>> orders, boolean allowBareMatch,
      Set<MonthlyPriceRequest> supplementalEligible) {
    var chosen=new LinkedHashMap<String,Set<MonthlyPriceRequest>>();
    var ordinary=new LinkedHashSet<MonthlyPriceRequest>();
    for(var request:requests) {
      String source=MaterialShapePriceScope.pinnedSource(request.conditions().materialShapeScope());
      if(source==null) ordinary.add(request);
      else chosen.computeIfAbsent(source,ignored->new LinkedHashSet<>()).add(request);
    }
    if(!chosen.isEmpty()) {
      var unchanged=resolveOrganization(context,ordinary,dependencies,orders,allowBareMatch,supplementalEligible);
      var selected=new LinkedHashMap<>(unchanged.values());var failures=new LinkedHashMap<>(unchanged.problems());
      for(var group:chosen.entrySet()) {
        var found=MaterialShapePriceScope.read(group.getKey(),group.getValue(),batch ->
            !allowBareMatch && "HOUSEHOLD_INQUIRY".equals(group.getKey()) ? household.read(context,batch,false)
                : readChosenSource(context,group.getKey(),batch,dependencies));
        selected.putAll(found.values());
        for(var request:group.getValue()) if(!found.values().containsKey(request)) {
          var problem=found.problems().get(request);
          if ("FIXED".equals(group.getKey()) && (problem == null || problem.reason() == Failure.MISSING))
            supplementalEligible.add(request);
          failures.put(request,new Problem(problem==null?Failure.MISSING:problem.reason(),
              "本单选用的"+group.getKey()+"来源未取得适用价格"+(problem==null?"":"："+problem.message())));
        }
      }
      return new Candidates(selected,failures);
    }
    var values=new LinkedHashMap<MonthlyPriceRequest,Candidate>();var problems=new LinkedHashMap<MonthlyPriceRequest,Problem>();
    var pending=new LinkedHashSet<>(requests);
    var automatic=new LinkedHashSet<MonthlyPriceRequest>();pending.stream().filter(request->orders.get(request).size()>1).forEach(automatic::add);
    if(!automatic.isEmpty())accept(MaterialShapePriceScope.read("HOUSEHOLD_INQUIRY",automatic,
        batch -> allowBareMatch ? household.read(context,batch) : household.read(context,batch,false)),pending,values,problems);
    // Existing scrap rules retain priority; a genuinely missing scrap price may use inquiry.
    automatic.retainAll(pending);
    if (!automatic.isEmpty()) {
      var scrapCandidates=automatic.stream().filter(r -> MaterialShapePriceScope.allows(r.conditions().materialShapeScope(),"SCRAP"))
          .collect(java.util.stream.Collectors.toSet());
      var registeredScrap = scrapCandidates.isEmpty() ? new Candidates(Map.of(),Map.of())
          : MaterialShapePriceScope.read("SCRAP",scrapCandidates,b -> scrap.read(context,b));
      accept(registeredScrap,pending,values,problems);
      var missingScrap=new LinkedHashSet<MonthlyPriceRequest>();
      registeredScrap.problems().forEach((request,problem)->{if(problem.reason()==Failure.MISSING)missingScrap.add(request);});
      if(!missingScrap.isEmpty()) {
        var inquiry=MaterialShapePriceScope.read("INQUIRY",missingScrap,b -> inquiries.read(context,b));requireComplete(missingScrap,inquiry);
        accept(inquiry,pending,values,problems);
        for(var request:missingScrap)if(pending.remove(request))problems.put(request,registeredScrap.problems().get(request));
      }
    }
    // 联动和区间分别查完本组织及其他组织，再按原顺序查普通价。财务指定类型仍然排他。
    if (allowBareMatch) {
      automatic.retainAll(pending);
      preferFormulas(context, automatic, Map.of(), dependencies, pending, values, problems);
    }
    for(int rank=0;rank<MaterialPriceSourceType.DEFAULT_ORDER.size() && !pending.isEmpty();rank++) {
      var groups=new EnumMap<MaterialPriceSourceType,Set<MonthlyPriceRequest>>(MaterialPriceSourceType.class);
      for (var request : pending) {
        var type = orders.get(request).get(rank).type();
        if (orders.get(request).size() > 1 && PREFERRED.contains(type)) continue;
        groups.computeIfAbsent(type, ignored -> new LinkedHashSet<>()).add(request);
      }
      for(var group:groups.entrySet()) {
        Candidates found=switch(group.getKey()) {
          case FIXED -> purchaseAt(context, group.getValue(), orders, MonthlyPurchaseQuotes.Source.FIXED);
          case SETTLE_FIXED,SETTLE_LINKED -> {
            var types=new LinkedHashMap<MonthlyPriceRequest,SettlementPriceType>();
            group.getValue().forEach(request->types.put(request,SettlementPriceType.valueOf(group.getKey().name())));
            yield MaterialShapePriceScope.read(group.getKey().name(),group.getValue(),b -> {
              var allowed=new LinkedHashMap<MonthlyPriceRequest,SettlementPriceType>();
              b.forEach(r -> allowed.put(r,types.get(r)));return settlement.read(context,allowed);
            });
          }
          case LINKED, RANGE -> readPriceType(context, group.getKey(), group.getValue(), dependencies);
        };
        requireComplete(group.getValue(),found);
        accept(found,pending,values,problems);
        // A finance designation is exclusive: missing that type cannot activate a different type.
        for(var request:group.getValue())if(orders.get(request).size()==1 && pending.remove(request))
          problems.put(request,new Problem(Failure.MISSING,"财务指定的"+group.getKey().label()+"没有适用价格"));
      }
    }
    if(!pending.isEmpty()) {
      var found = purchaseAt(context, Set.copyOf(pending), orders, MonthlyPurchaseQuotes.Source.TIER);
      requireComplete(pending, found);
      accept(found, pending, values, problems);
    }
    if(!pending.isEmpty()) {
      var found=MaterialShapePriceScope.read("INVOICE",Set.copyOf(pending),b -> invoices.read(context,b));requireComplete(pending,found);
      accept(found,pending,values,problems);
    }
    if(!pending.isEmpty()) {
      var found = purchaseAt(context, Set.copyOf(pending), orders, MonthlyPurchaseQuotes.Source.ORDER);
      requireComplete(pending, found);
      accept(found, pending, values, problems);
    }
    if(!pending.isEmpty()) {
      var found=MaterialShapePriceScope.read("INQUIRY",Set.copyOf(pending),b -> inquiries.read(context,b));requireComplete(pending,found);
      accept(found,pending,values,problems);
    }
    if(!pending.isEmpty()) {
      supplementalEligible.addAll(pending);
      pending.forEach(request->problems.computeIfAbsent(request,ignored->
          new Problem(Failure.MISSING,"未取得可用价格，请核对各价格来源")));
    }
    return new Candidates(values,problems);
  }

  private static final List<MaterialPriceSourceType> PREFERRED =
      List.of(MaterialPriceSourceType.LINKED, MaterialPriceSourceType.RANGE);

  @Override public List<FormulaSource> formulaSources(String unit, Set<String> materials) {
    var codes = materials.stream().sorted().toList();
    var rows = new ArrayList<FormulaSource>();
    for (int start=0; start<codes.size(); start+=256) {
      var batch = codes.subList(start,Math.min(start+256,codes.size()));
      rows.addAll(QuotationPreviewReads.read(formulaRows,List.of("formulaSources",unit,batch),
          () -> List.copyOf(formulaRows.formulaSources(unit,batch))));
    }
    return rows;
  }

  @Override public Candidates resolveHigher(Context context, Map<MonthlyPriceRequest,FormulaPricePriority> saved,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies) {
    var automatic = new LinkedHashSet<>(saved.keySet());
    var orders = orders(context,automatic);
    automatic.removeIf(request -> orders.get(request).size()==1);
    var values = new LinkedHashMap<MonthlyPriceRequest, Candidate>();
    var problems = new LinkedHashMap<MonthlyPriceRequest, Problem>();
    var pending = new LinkedHashSet<>(automatic);
    preferFormulas(context, automatic, saved, dependencies, pending, values, problems);
    pending.forEach(problems::remove);
    return new Candidates(values,problems);
  }

  private void preferFormulas(Context context, Set<MonthlyPriceRequest> automatic,
      Map<MonthlyPriceRequest,FormulaPricePriority> saved, Function<Set<MonthlyPriceRequest>,Candidates> dependencies,
      Set<MonthlyPriceRequest> pending, Map<MonthlyPriceRequest,Candidate> values, Map<MonthlyPriceRequest,Problem> problems) {
    for (var type : PREFERRED) {
      var localBatch = new LinkedHashSet<MonthlyPriceRequest>();
      var crossOrg = new LinkedHashSet<MonthlyPriceRequest>();
      for (var request : automatic) {
        if (!pending.contains(request)) continue;
        var limit = saved.getOrDefault(request,FormulaPricePriority.ORDINARY);
        if (FormulaPricePriority.of(type,true).compareTo(limit)<0) localBatch.add(request);
        if (FormulaPricePriority.of(type,false).compareTo(limit)<0) crossOrg.add(request);
      }
      if (localBatch.isEmpty()) break;
      var local = readPriceType(context, type, localBatch, dependencies);
      var found = withOtherOrganization(context, crossOrg, local,
          other -> readPriceType(context, type, other, dependencies));
      var resolved = new HashSet<MonthlyPriceRequest>();
      for (var request : localBatch) {
        if (found.values().containsKey(request) || found.problems().get(request).reason() != Failure.MISSING)
          resolved.add(taxGroup(request));
      }
      accept(found, pending, values, problems);
      // 含税和未税是同一次询价的两种口径。一种有结果后，另一种不得再选低优先级来源。
      for (var request : localBatch) if (resolved.contains(taxGroup(request)) && pending.remove(request))
        problems.put(request,found.problems().get(request));
    }
  }

  private Candidates readPriceType(Context context, MaterialPriceSourceType type,
      Set<MonthlyPriceRequest> requests, Function<Set<MonthlyPriceRequest>, Candidates> dependencies) {
    var result = MaterialShapePriceScope.read(type.name(), requests,
        batch -> readChosenSource(context, type.name(), batch, dependencies));
    requireComplete(requests, result);
    return result;
  }

  private Candidates purchaseAt(Context context, Set<MonthlyPriceRequest> requests,
      Map<MonthlyPriceRequest,List<MaterialPricePriorityService.Entry>> orders, MonthlyPurchaseQuotes.Source anchor) {
    return MaterialShapePriceScope.read(anchor.name(), requests, permitted -> {
      var grouped = new LinkedHashSet<MonthlyPriceRequest>();
      var legacy = new LinkedHashSet<MonthlyPriceRequest>();
      for (var request : permitted) {
        String shapeScope = request.conditions().materialShapeScope();
        boolean ordinary = "COMMERCIAL".equals(context.businessUnitType())
            && orders.get(request).size() > 1 && MaterialShapePriceScope.pinnedSource(shapeScope) == null
            && !MaterialShapePriceScope.isProcessingFee(shapeScope)
            && !"OUTSOURCE_WEIGHT".equals(MaterialShapePriceScope.shape(shapeScope));
        (ordinary ? grouped : legacy).add(request);
      }

      var values = new LinkedHashMap<MonthlyPriceRequest, Candidate>();
      var problems = new LinkedHashMap<MonthlyPriceRequest, Problem>();
      if (!grouped.isEmpty()) {
        var found = resolvePurchaseQuotes(context, grouped, anchor);
        values.putAll(found.values());
        problems.putAll(found.problems());
      }
      if (!legacy.isEmpty()) {
        var found = switch (anchor) {
          case FIXED -> fixed.read(context, legacy);
          case TIER -> ods.tiers(context, legacy);
          case ORDER -> ods.orders(context, legacy);
        };
        if (anchor != MonthlyPurchaseQuotes.Source.ORDER) {
          var comparable = legacy.stream().filter(request -> orders.get(request).size() > 1).toList();
          found = latestPurchaseApproval(context, found, comparable, anchor == MonthlyPurchaseQuotes.Source.FIXED);
        }
        values.putAll(found.values());
        problems.putAll(found.problems());
      }
      return new Candidates(values, problems);
    });
  }

  private Candidates resolvePurchaseQuotes(Context context, Set<MonthlyPriceRequest> requests,
      MonthlyPurchaseQuotes.Source anchor) {
    var quotes = new MonthlyPurchaseQuotes();
    var initial = collectPurchaseQuotes(context, requests, anchor, false, quotes);
    var pending = new LinkedHashSet<MonthlyPriceRequest>();
    var values = new LinkedHashMap<MonthlyPriceRequest, Candidate>();
    var problems = new LinkedHashMap<>(initial.problems());
    for (var request : requests) {
      if (quotes.hasQuote(request, anchor)
          && (!problems.containsKey(request) || problems.get(request).reason() == Failure.MISSING)) {
        pending.add(request);
      }
    }
    if (anchor != MonthlyPurchaseQuotes.Source.ORDER) {
      // A source only activates its group at the existing priority step. If fixed and tier
      // are absent, an applicable invoice still precedes the standalone order source.
      if (anchor == MonthlyPurchaseQuotes.Source.FIXED)
        collectPurchaseQuotes(context, pending, MonthlyPurchaseQuotes.Source.TIER, true, quotes);
      collectPurchaseQuotes(context, pending, MonthlyPurchaseQuotes.Source.ORDER, true, quotes);
    }
    for (var request : pending) {
      var decision = quotes.select(context, request);
      if (decision.review() != null) {
        context.supplierReviews().forOrganization(request.priceOrgCode()).add(decision.review());
        problems.put(request, new Problem(Failure.WAITING, decision.review().message()));
      } else {
        var candidate = withPurchaseSupplierEvidence(decision);
        if (quotes.requiresExactAnnualUsage(request, decision)) {
          candidate = forAnnualUsage(candidate, request);
        }
        values.put(request, candidate);
        problems.remove(request);
      }
    }
    return new Candidates(values, problems);
  }

  private Candidates collectPurchaseQuotes(Context context, Set<MonthlyPriceRequest> requests,
      MonthlyPurchaseQuotes.Source source, boolean comparison, MonthlyPurchaseQuotes quotes) {
    return MaterialShapePriceScope.read(source.name(), requests, permitted -> source == MonthlyPurchaseQuotes.Source.FIXED
        ? fixed.collectPurchaseQuotes(context, permitted, quotes)
        : ods.collectPurchaseQuotes(context, permitted, source == MonthlyPurchaseQuotes.Source.TIER, comparison, quotes));
  }

  private static Candidate withPurchaseSupplierEvidence(MonthlyPurchaseQuotes.Decision decision) {
    var candidate = decision.quote().candidate();
    if (decision.options().size() <= 1) return candidate;
    var selection = candidate.selection();
    var fact = selection.fact();
    try {
      var evidence = (ObjectNode) APPROVAL_EVIDENCE.readTree(fact.evidence().json());
      ((ObjectNode) evidence.path("source")).put("selectionRule", decision.rule());
      var options = evidence.putArray("purchaseSupplierOptions");
      var ratios = com.sanhua.marketingcost.service.pricing.SupplierRatioPricePolicy.index(decision.ratios());
      for (var option : decision.options()) {
        var row = options.addObject();
        row.put("source", option.source().name());
        row.put("supplierCode", option.supplier().supplierCode());
        row.put("supplierName", option.supplier().supplierName());
        row.put("unitPrice", option.supplier().unitPrice());
        if (option.approval() != null) row.put("approvalNo", option.approval().documentNumber());
        var ratio = com.sanhua.marketingcost.service.pricing.SupplierRatioPricePolicy.match(ratios, option.supplier());
        if (ratio != null && ratio.getSupplyRatio() != null) row.put("supplyRatio", ratio.getSupplyRatio());
      }
      var selected = new MonthlyAdoptionPlan.PriceFact(fact.type(), fact.price(), fact.householdRate(),
          MonthlyAdoptionPlan.SourceEvidence.ofJson(evidence.toString()), fact.dependencies());
      return new Candidate(new MonthlyAdoptionPlan.Selection(selection.monthlyPriceId(), selection.applicability(),
          selected), candidate.householdSourceId());
    } catch (java.io.IOException invalid) {
      throw new MonthlyPriceProblem(Failure.EVIDENCE_UNAVAILABLE, "SRM 采购选供依据无法读取");
    }
  }

  /** Keep the supplier chosen at the existing priority step; only compare versions of that supplier. */
  private Candidates latestPurchaseApproval(Context context,Candidates base,Collection<MonthlyPriceRequest> requests,
      boolean includeTier) {
    if(!"COMMERCIAL".equals(context.businessUnitType()) || base.values().isEmpty()) return base;
    var probes=new LinkedHashMap<MonthlyPriceRequest,MonthlyPriceRequest>();
    var approvals=new HashMap<MonthlyPriceRequest,ApprovedCandidate>();
    LocalDate asOf=context.priceAsOfTime().toLocalDate();
    for(var request:requests) {
      var candidate=base.values().get(request);
      if(candidate==null) continue;
      var approval=approved(candidate,asOf);
      if(approval==null || !request.family().unit().equals(approval.unit())
          || request.family().specification()!=null && !request.family().specification().equals(approval.specification())) continue;
      var key=request.family();
      var scoped=new MonthlyPriceFamilyKey(key.month(),key.businessUnitType(),key.materialCode(),
          approval.specification(),key.unit(),key.currency(),key.taxBasis(),approval.supplier(),approval.specification()!=null);
      probes.put(request,new MonthlyPriceRequest(scoped,request.priceOrgCode(),request.conditions(),
          request.priceBasisQuantity(),request.annualUsagePieces()));
      approvals.put(request,approval);
    }
    if(probes.isEmpty()) return base;
    var reviews=new SupplierPriceReviewContext(context.oaFormItemId()).forOrganization(context.consumerOrg());
    var comparison=new Context(context.businessUnitType(),context.oaNo(),context.oaFormItemId(),context.productCode(),
        context.month(),context.priceAsOfTime(),context.actor(),context.consumerOrg(),reviews,context.annualUsage());
    var values=new LinkedHashMap<>(base.values());
    var tierAvailable=new HashSet<MonthlyPriceRequest>();
    var tiers=includeTier ? compareApproval(comparison,"TIER",true,probes,values,approvals,tierAvailable) : Map.<MonthlyPriceRequest,Candidate>of();
    compareApproval(comparison,"ORDER",false,probes,values,approvals,new HashSet<>());
    probes.forEach((request,probe)->{
      if(tierAvailable.contains(probe) && values.get(request)!=tiers.get(probe)) {
        values.computeIfPresent(request,(key,chosen)->forAnnualUsage(chosen,key));
      }
    });
    return new Candidates(values,base.problems());
  }

  private Map<MonthlyPriceRequest,Candidate> compareApproval(Context context,String type,boolean tier,
      Map<MonthlyPriceRequest,MonthlyPriceRequest> probes,Map<MonthlyPriceRequest,Candidate> values,
      Map<MonthlyPriceRequest,ApprovedCandidate> approvals,Set<MonthlyPriceRequest> available) {
    var found=MaterialShapePriceScope.read(type,new LinkedHashSet<>(probes.values()),
        batch->ods.comparablePrices(context,batch,tier,available)).values();
    probes.forEach((request,probe)->{
      var challenger=found.get(probe);
      if(challenger==null) return;
      var offered=approved(challenger,context.priceAsOfTime().toLocalDate());
      var current=approvals.get(request);
      if(offered!=null && offered.current() && offered.supplier().equals(current.supplier())
          && Objects.equals(offered.specification(),current.specification()) && offered.unit().equals(current.unit())
          && (!current.current() || offered.approval().documentDate().isAfter(current.approval().documentDate()))) {
        values.put(request,challenger);
        approvals.put(request,offered);
      }
    });
    return found;
  }

  private static Candidate forAnnualUsage(Candidate candidate,MonthlyPriceRequest request) {
    var chosen=candidate.selection();
    var annual=request.annualUsagePieces();
    var domain=annual==null ? new AnnualUsageDomain(null,true)
        : AnnualUsageDomain.known(new QuantityInterval(annual,true,annual,true));
    var fragments=chosen.applicability().fragments().stream().filter(fragment->fragment.matches(request))
        .map(fragment->new MonthlyPriceCoverage(fragment.organizations(),fragment.quantities(),fragment.conditions(),domain)).toList();
    return new Candidate(new MonthlyAdoptionPlan.Selection(chosen.monthlyPriceId(),
        new MonthlyPriceApplicability(fragments),chosen.fact()),candidate.householdSourceId());
  }

  private static ApprovedCandidate approved(Candidate candidate,LocalDate asOf) {
    try {
      JsonNode evidence=APPROVAL_EVIDENCE.readTree(candidate.selection().fact().evidence().json());
      JsonNode row=evidence.path("source").path("selected");
      boolean fixed="PURCHASE_FIXED".equals(evidence.path("sourceKind").asText());
      var approval=PurchasePriceApproval.parse(row.path(fixed?"remark":"source").asText(null));
      String supplier=row.path("supplierCode").asText("").strip();
      if(approval==null || supplier.isEmpty()) return null;
      String specification=row.path(fixed?"specModel":"spec").asText("").strip();
      String unit=row.path("unit").asText("").strip();
      String from=row.path(fixed?"effectiveFrom":"effDate").asText("");
      String to=row.path(fixed?"effectiveTo":"expDate").asText("");
      // Date-valued fixed-price evidence can be encoded as an ISO string or a JSON array.
      if(fixed) {
        from=dateText(row.path("effectiveFrom"));
        to=dateText(row.path("effectiveTo"));
      }
      boolean current=(from.isBlank() || !LocalDate.parse(from).isAfter(asOf))
          && (to.isBlank() || !LocalDate.parse(to).isBefore(asOf));
      return new ApprovedCandidate(approval,supplier,specification.isEmpty()?null:specification,unit,current);
    } catch(java.io.IOException | java.time.format.DateTimeParseException invalid) {
      return null;
    }
  }

  private static String dateText(JsonNode value) {
    if(value.isArray() && value.size()==3) return LocalDate.of(value.get(0).asInt(),value.get(1).asInt(),value.get(2).asInt()).toString();
    return value.asText("");
  }

  private Candidates readChosenSource(Context context,String source,Set<MonthlyPriceRequest> batch,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies) {
    return switch(source) {
      case "FIXED" -> fixed.read(context,batch);
      case "LINKED" -> chain(batch,b->linked.read(context,b,dependencies),b->originalLinked.read(context,b));
      case "RANGE" -> range(context,batch);
      case "SETTLE_FIXED","SETTLE_LINKED" -> {
        var types=new LinkedHashMap<MonthlyPriceRequest,SettlementPriceType>();batch.forEach(r->types.put(r,SettlementPriceType.valueOf(source)));
        yield settlement.read(context,types);
      }
      case "TIER" -> ods.tiers(context,batch);
      case "ORDER" -> ods.orders(context,batch);
      case "INVOICE" -> invoices.read(context,batch);
      case "INQUIRY" -> inquiries.read(context,batch);
      case "HOUSEHOLD_INQUIRY" -> household.read(context,batch);
      case "SCRAP" -> scrap.read(context,batch);
      default -> new Candidates(Map.of(),Map.of());
    };
  }

  private Candidates withOtherOrganization(Context context,Set<MonthlyPriceRequest> requests,Candidates local,
      Function<Set<MonthlyPriceRequest>,Candidates> lookup) {
    var aliases=new LinkedHashMap<MonthlyPriceRequest,MonthlyPriceRequest>();
    var localResults=new HashSet<MonthlyPriceRequest>();
    for(var request:requests)if(local.values().containsKey(request)
        || local.problems().containsKey(request) && local.problems().get(request).reason()!=Failure.MISSING)
      localResults.add(taxGroup(request));
    for(var request:requests) {
      var problem=local.problems().get(request);
      if(problem==null || problem.reason()!=Failure.MISSING)continue;
      // A valid local tax basis or actual public-source blocker retains priority.
      // Unsubmitted technical supplements are ignored by their own source adapter.
      if(!localResults.contains(taxGroup(request)))aliases.put(request,otherOrganization(context,request));
    }
    if(aliases.isEmpty())return local;
    var foreignRequests=new LinkedHashSet<>(aliases.values());
    var foreign=lookup.apply(foreignRequests);
    requireComplete(foreignRequests,foreign);
    var values=new LinkedHashMap<>(local.values());var problems=new LinkedHashMap<>(local.problems());
    var dependencies=new HashSet<MonthlyPriceRequest>();
    foreign.values().values().forEach(candidate->dependencies.addAll(candidate.selection().fact().dependencies()));
    // Source callbacks may return a complete dependency graph. Keep its actual request identities.
    foreign.values().forEach((request,candidate)->{
      if(!foreignRequests.contains(request) || dependencies.contains(request)) {
        var previous=values.putIfAbsent(request,candidate);
        if(previous!=null && !previous.equals(candidate))throw new MonthlyPriceProblem(Failure.REPLAN_REQUIRED,
            "跨组织取价的依赖依据发生变化，请重新取价");
      }
    });
    aliases.forEach((request,sourceRequest)->{
      var candidate=foreign.values().get(sourceRequest);
      if(candidate!=null) {
        var selected=candidate.selection();
        if(selected.monthlyPriceId()!=null)throw new MonthlyPriceProblem(Failure.PERSISTENCE_INCOMPLETE,
            "跨组织来源不能替换已采用月价身份");
        var fragments=selected.applicability().fragments().stream()
            .filter(fragment->fragment.matches(sourceRequest))
            .map(fragment->new MonthlyPriceCoverage(Set.of(request.priceOrgCode()),fragment.quantities(),
                ConditionDomain.exact(request.conditions()),fragment.annualUsage())).toList();
        // The consumer keeps its BOM organization; the immutable source retains its real org,
        // selected supplier, formula, factors and amount, without rewriting source records.
        values.put(request,new Candidate(new MonthlyAdoptionPlan.Selection(null,
            new MonthlyPriceApplicability(fragments),selected.fact()),candidate.householdSourceId()));
        problems.remove(request);
      } else if(foreign.problems().get(sourceRequest).reason()!=Failure.MISSING) {
        problems.put(request,foreign.problems().get(sourceRequest));
      }
    });
    return new Candidates(values,problems);
  }

  private MonthlyPriceRequest otherOrganization(Context context,MonthlyPriceRequest request) {
    String organization="210".equals(request.priceOrgCode())?"220":"210";
    String scope=request.conditions().materialShapeScope();
    String chosen=MaterialShapePriceScope.pinnedSource(scope);
    if(chosen!=null) {
      scope=MaterialShapePriceScope.pinned(MaterialShapePriceScope.shape(scope),chosen,
          MonthlyPriceDocumentCodec.sha256(scope+"|"+organization));
    } else if(scope!=null && materialShapes!=null && !"OUTSOURCE_WEIGHT".equals(MaterialShapePriceScope.shape(scope))) {
      String shape=MaterialShapePriceScope.shape(scope);
      var catalog=materialShapes.read(context.businessUnitType(),context.month().toString(),context.oaFormItemId(),Set.of(request.materialCode()));
      String foreign=catalog.priceScope(organization,request.materialCode(),shape);
      scope=foreign==null ? MaterialShapePriceScope.of(shape,Set.of(),MonthlyPriceDocumentCodec.sha256(scope+"|UNCLASSIFIED|"+organization)) : foreign;
    }
    return new MonthlyPriceRequest(request.family(),organization,
        ("220".equals(organization)?request.conditions():NonCuConditions.empty()).withMaterialShapeScope(scope),
        request.priceBasisQuantity(),request.annualUsagePieces());
  }


  @Override public Candidates resolveScrap(Context context,Set<MonthlyPriceRequest> requests,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies) {
    if(requests.isEmpty())return new Candidates(Map.of(),Map.of());
    var special=specialPolicies==null?Map.<MonthlyPriceRequest,com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy>of():specialPolicies.read(requests,false);
    if(!special.isEmpty())return resolveSpecial(context,requests,dependencies,special,true);
    var local=resolveScrapOrganization(context,requests);
    var original = withOtherOrganization(context,requests,local,alternatives->resolveScrapOrganization(context,alternatives));
    var declared = new LinkedHashSet<MonthlyPriceRequest>();
    original.problems().forEach((request, problem) -> {
      if (problem.reason() == Failure.MISSING && MonthlySupplementalFixedPriceSource.isDrawingScrap(request))
        declared.add(request);
    });
    if (declared.isEmpty()) return original;
    var technical = supplemental.read(context, declared);
    var values = new LinkedHashMap<>(original.values());
    var problems = new LinkedHashMap<>(original.problems());
    technical.values().forEach((request, value) -> { values.put(request, value); problems.remove(request); });
    technical.problems().forEach((request, problem) -> {
      if (problem.reason() != Failure.MISSING) problems.put(request, problem);
    });
    return new Candidates(values, problems);
  }

  private Candidates resolveScrapOrganization(Context context,Set<MonthlyPriceRequest> requests) {
    var found = scrap.read(context,requests);
    var values = new LinkedHashMap<>(found.values());
    var problems = new LinkedHashMap<>(found.problems());
    var missing = new LinkedHashSet<MonthlyPriceRequest>();
    for (var request : requests) if (!found.values().containsKey(request))
      if(!problems.containsKey(request)||problems.get(request).reason()==Failure.MISSING)missing.add(request);
    if(!missing.isEmpty()) {
      var inquiry=inquiries.read(context,missing);requireComplete(missing,inquiry);
      for(var request:missing)problems.remove(request);
      values.putAll(inquiry.values());problems.putAll(inquiry.problems());
    }
    return new Candidates(values,problems);
  }


  private Candidates resolveSpecial(Context context,Set<MonthlyPriceRequest> requests,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies,
      Map<MonthlyPriceRequest,com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy> policies,boolean scrapOnly) {
    var ordinary=new LinkedHashSet<>(requests);ordinary.removeAll(policies.keySet());
    var original=scrapOnly?resolveScrap(context,ordinary,dependencies):resolve(context,ordinary,dependencies);
    var values=new LinkedHashMap<>(original.values());var problems=new LinkedHashMap<>(original.problems());
    var groups=new LinkedHashMap<String,Set<MonthlyPriceRequest>>();
    policies.forEach((request,rule)->groups.computeIfAbsent(rule.priceUsage()+":"+rule.priceType()+":"+rule.refreshMode(),
        ignored->new LinkedHashSet<>()).add(request));
    for(var group:groups.values()) {
      var first=policies.get(group.iterator().next());
      var found=MaterialShapePriceScope.read(first.sourceType(),group,batch->
          readSpecialSource(context,batch,policies,dependencies));
      for(var request:group) {
        var rule=policies.get(request);var candidate=found.values().get(request);
        if(candidate==null) {
          var problem=found.problems().get(request);
          if (rule.processingFee() && problem != null && problem.reason() != Failure.MISSING) {
            problems.put(request, processingFeeSourceProblem(request, rule.priceType(), problem));
          } else {
            problems.put(request,new Problem(Failure.SPECIAL_PRICE_REQUIRED,rule.requiredMessage(context.month().toString())
                +(problem==null?"":"；"+problem.message())));
          }
        } else try { values.put(request,specialPolicies.stamp(context,request,candidate,rule)); }
        catch(MonthlyPriceProblem problem) { problems.put(request,new Problem(problem.reason(),problem.getMessage())); }
      }
      found.values().forEach((request,candidate)->{if(!group.contains(request))values.putIfAbsent(request,candidate);});
    }
    return new Candidates(values,problems);
  }

  private Candidates readSpecialSource(Context context,Set<MonthlyPriceRequest> requests,
      Map<MonthlyPriceRequest,com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy> policies,
      Function<Set<MonthlyPriceRequest>,Candidates> dependencies) {
    if(requests.isEmpty())return new Candidates(Map.of(),Map.of());
    var first=policies.get(requests.iterator().next());
    if (first.processingFee()) return readProcessingFeeSource(context, first.priceType(), requests);
    if("INQUIRY".equals(first.priceType()))return inquiries.readSpecial(context,requests,first.currentMonthOnly());
    if("FIXED".equals(first.priceType()))return fixed.readSpecial(context,requests,first.currentMonthOnly());
    if(first.priceType().startsWith("SETTLE_"))return readChosenSource(context,first.priceType(),requests,dependencies);
    var values=new LinkedHashMap<MonthlyPriceRequest,Candidate>();var problems=new LinkedHashMap<MonthlyPriceRequest,Problem>();
    for(var request:requests) {
      String month=specialPolicies.sourceMonth(request,policies.get(request));
      var batch=Set.of(request);
      var found="LINKED".equals(first.priceType())
          ?chain(batch,b->linked.read(context,b,dependencies,month),b->originalLinked.read(context,b,month))
          :chain(batch,b->range.read(context,b,month),b->originalRange.read(context,b,month));
      values.putAll(found.values());problems.putAll(found.problems());
    }
    return new Candidates(values,problems);
  }

  private static Problem processingFeeSourceProblem(MonthlyPriceRequest request, String type, Problem cause) {
    String label = MaterialSpecialPricePolicy.feeLabel(type);
    return new Problem(cause.reason(), request.materialCode() + "委外加工费（" + label + "）：" + cause.message());
  }

  private Candidates readProcessingFeeSource(Context context, String type, Set<MonthlyPriceRequest> requests) {
    return switch (type) {
      case "FIXED" -> fixed.readProcessingFees(context, requests);
      case "ORDER" -> ods.comparablePrices(context, requests, false, new HashSet<>());
      case MaterialSpecialPricePolicy.INQUIRY_FIXED -> inquiries.readFixedFees(context, requests);
      default -> throw new IllegalArgumentException("未知的委外加工费来源");
    };
  }

  private Candidates resolveRepriceProcessingFees(Context context, Set<MonthlyPriceRequest> requests,
      Function<Set<MonthlyPriceRequest>, Candidates> dependencies,
      Map<MonthlyPriceRequest, SupplierPriceReviewContext.ProcessingFeePreference> inherited) {
    var remaining = new LinkedHashSet<>(requests);
    remaining.removeAll(inherited.keySet());
    var ordinary = resolve(context, remaining, dependencies);
    var values = new LinkedHashMap<>(ordinary.values());
    var problems = new LinkedHashMap<>(ordinary.problems());
    var groups = new LinkedHashMap<String, Set<MonthlyPriceRequest>>();
    inherited.forEach((request, preference) ->
        groups.computeIfAbsent(preference.sourceType(), ignored -> new LinkedHashSet<>()).add(request));
    groups.forEach((type, batch) -> {
      var found = MaterialShapePriceScope.read(type, batch, permitted -> readProcessingFeeSource(context, type, permitted));
      var legacyRequests = batch.stream().filter(request -> inherited.get(request).legacyFixedPriceFallback())
          .filter(request -> !found.values().containsKey(request) && found.problems().containsKey(request)
              && found.problems().get(request).reason()==Failure.MISSING)
          .collect(java.util.stream.Collectors.toSet());
      var legacy = MaterialShapePriceScope.read(type, legacyRequests,
          permitted -> fixed.readLegacyProcessingFees(context, permitted));
      for (var request : batch) {
        var candidate = found.values().get(request);
        boolean usedLegacy = legacy.values().containsKey(request);
        if (usedLegacy) candidate = legacy.values().get(request);
        if (candidate == null) {
          var problem = legacy.problems().getOrDefault(request, found.problems().get(request));
          if (problem != null && problem.reason() != Failure.MISSING) {
            problems.put(request, processingFeeSourceProblem(request, type, problem));
            continue;
          }
          String label = MaterialSpecialPricePolicy.feeLabel(type);
          problems.put(request, new Problem(Failure.SPECIAL_PRICE_REQUIRED,
              request.materialCode() + "委外加工费：原结账来源" + label + "在目标月没有适用价格"
                  + (problem == null ? "" : "；" + problem.message())));
          continue;
        }
        values.put(request, stampRepriceProcessingFee(context, candidate, inherited.get(request), usedLegacy));
      }
    });
    return new Candidates(values, problems);
  }

  private static Candidate stampRepriceProcessingFee(Context context, Candidate candidate,
      SupplierPriceReviewContext.ProcessingFeePreference preference, boolean usedLegacy) {
    var selection = candidate.selection();
    var fact = selection.fact();
    try {
      var evidence = (ObjectNode) APPROVAL_EVIDENCE.readTree(fact.evidence().json());
      var source = evidence.putObject("repriceProcessingFeeSource");
      source.put("sourceCostVersionId", preference.sourceCostVersionId());
      source.put("sourceType", preference.sourceType());
      if (usedLegacy) source.put("legacyFixedPriceFallback", true);
      var stamped = new MonthlyAdoptionPlan.PriceFact(fact.type(), fact.price(), fact.householdRate(),
          MonthlyAdoptionPlan.SourceEvidence.ofJson(evidence.toString()), fact.dependencies());
      context.supplierReviews().successfulReviews().stream()
          .filter(binding -> binding.evidenceSha256().equals(fact.evidence().sha256())).toList()
          .forEach(binding -> context.supplierReviews().add(binding.review(), stamped.evidence().sha256()));
      return new Candidate(new MonthlyAdoptionPlan.Selection(selection.monthlyPriceId(), selection.applicability(), stamped),
          candidate.householdSourceId());
    } catch (java.io.IOException invalid) {
      throw new MonthlyPriceProblem(Failure.EVIDENCE_UNAVAILABLE, "委外加工费取价依据无法读取");
    }
  }

  private Map<MonthlyPriceRequest,List<MaterialPricePriorityService.Entry>> orders(Context context,Set<MonthlyPriceRequest> requests) {
    var groups=new TreeMap<String,Map<String,List<MonthlyPriceRequest>>>();
    requests.stream().filter(request->!request.materialCode().isBlank()).forEach(request->groups.computeIfAbsent(request.priceOrgCode(),ignored->new TreeMap<>())
        .computeIfAbsent(request.materialCode(),ignored->new ArrayList<>()).add(request));
    var result=new HashMap<MonthlyPriceRequest,List<MaterialPricePriorityService.Entry>>();
    requests.stream().filter(request->request.materialCode().isBlank()).forEach(request->result.put(request,
        MaterialPriceSourceType.DEFAULT_ORDER.stream().map(type->new MaterialPricePriorityService.Entry(type,type.getDefaultPriority())).toList()));
    groups.forEach((org,codes)->{
      var all=new ArrayList<>(codes.keySet());
      for(int start=0;start<all.size();start+=256) {
        var names=new LinkedHashMap<String,String>();all.subList(start,Math.min(start+256,all.size())).forEach(code->names.put(code,code));
        var scope=new MaterialPricePriorityService.Scope(context.businessUnitType(),context.month().toString(),org,names.keySet().iterator().next());
        priorities.readBatch(scope,names,false).forEach((code,configuration)->codes.get(code).forEach(request->result.put(request,
            "OUTSOURCE_WEIGHT".equals(MaterialShapePriceScope.shape(request.conditions().materialShapeScope()))
                ? MaterialPriceSourceType.DEFAULT_ORDER.stream().map(type->new MaterialPricePriorityService.Entry(type,type.getDefaultPriority())).toList()
                : configuration.manual()?List.of(configuration.order().getFirst()):configuration.order())));
      }
    });
    return result;
  }

  private Candidates range(Context context,Set<MonthlyPriceRequest> requests) {
    var factorRequests=new LinkedHashSet<MonthlyPriceRequest>();
    var groups=new TreeMap<String,List<MonthlyPriceRequest>>();requests.forEach(request->groups.computeIfAbsent(request.priceOrgCode(),ignored->new ArrayList<>()).add(request));
    groups.forEach((org,items)->{
      var codes=new ArrayList<>(items.stream().map(request->request.materialCode()).distinct().toList());
      var found=new HashSet<String>();
      for(int start=0;start<codes.size();start+=256)found.addAll(rangeRows.factorMaterials(context.businessUnitType(),org,codes.subList(start,Math.min(start+256,codes.size()))));
      items.stream().filter(request->found.contains(request.materialCode())).forEach(factorRequests::add);
    });
    var values=new LinkedHashMap<MonthlyPriceRequest,Candidate>();var problems=new LinkedHashMap<MonthlyPriceRequest,Problem>();
    if(!factorRequests.isEmpty()) {
      var found=chain(factorRequests,batch->range.read(context,batch),batch->originalRange.read(context,batch));
      values.putAll(found.values());problems.putAll(found.problems());
    }
    var qty=new LinkedHashSet<>(requests);qty.removeAll(factorRequests);
    if(!qty.isEmpty()){var found=quantities.read(context,qty);values.putAll(found.values());problems.putAll(found.problems());}
    return new Candidates(values,problems);
  }

  private static Candidates chain(Set<MonthlyPriceRequest> requests,Function<Set<MonthlyPriceRequest>,Candidates> first,
      Function<Set<MonthlyPriceRequest>,Candidates> next) {
    var found=first.apply(requests);requireComplete(requests,found);
    var values=new LinkedHashMap<>(found.values());var problems=new LinkedHashMap<>(found.problems());
    var missing=new LinkedHashSet<MonthlyPriceRequest>();
    requests.forEach(request->{var issue=problems.get(request);if(issue!=null && issue.reason()==Failure.MISSING)missing.add(request);});
    if(!missing.isEmpty()) {
      var rest=next.apply(missing);requireComplete(missing,rest);
      rest.values().forEach((request,value)->{values.put(request,value);problems.remove(request);});
      rest.problems().forEach((request,problem)->{
        var previous=problems.get(request);
        if(problem.reason()!=Failure.MISSING || !hasRestriction(previous))problems.put(request,problem);
      });
    }
    return new Candidates(values,problems);
  }

  private static void accept(Candidates found,Set<MonthlyPriceRequest> pending,
      Map<MonthlyPriceRequest,Candidate> values,Map<MonthlyPriceRequest,Problem> problems) {
    found.values().forEach((request,value)->{
      var previous=values.putIfAbsent(request,value);
      if(previous!=null && !previous.equals(value))throw new MonthlyPriceProblem(Failure.REPLAN_REQUIRED,"Price dependency changed between source batches");
      pending.remove(request);problems.remove(request);
    });
    found.problems().forEach((request,problem)->{
      if(problem.reason()!=Failure.MISSING){problems.put(request,problem);pending.remove(request);}
      else if(hasRestriction(problem))problems.putIfAbsent(request,problem);
    });
  }
  private static boolean hasRestriction(Problem problem) {
    if(problem==null || problem.message()==null)return false;
    String message=problem.message();
    return java.util.stream.Stream.of("主供","指定供应商","币种","税价口径","含税口径","规格不匹配",
        "数量未命中","没有适用档位","未发布","未生效","尚未生效").anyMatch(message::contains);
  }
  private static void requireComplete(Set<MonthlyPriceRequest> requests,Candidates found) {
    if(requests.stream().anyMatch(request->!found.values().containsKey(request) && !found.problems().containsKey(request)))
      throw new MonthlyPriceProblem(Failure.PERSISTENCE_INCOMPLETE,"Price source omitted requested material");
  }
}
