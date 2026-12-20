package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.InquiryMaterial;
import com.sanhua.marketingcost.entity.monthly.HouseholdInquiryPriceRow;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.monthly.MonthlyPriceStorageMapper;
import com.sanhua.marketingcost.service.pricing.household.HouseholdInquiryModels.*;
import com.sanhua.marketingcost.service.pricing.household.HouseholdInquiryKey;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Component;

/** Selects the household inquiry for the BOM identity and records how it was matched. */
@Component
public final class HouseholdMonthlyPriceSource {
  public static final String BARE_CODE = "BARE_CODE";
  public record Source(long versionId,int revisionNo,long importBatchId,String fileKey,String fileSha256,
      String recordFingerprint,String pricingFingerprint,StoredEvidence evidence) {}
  public record Match(String kind,String requestedMaterialCode,String requestedSpecification,String matchedValue,String organization) {}
  public record Snapshot(int snapshotSchema,String sourceKind,long householdSourceId,Source source,
      PriceContext financialBasis,String unitConversion,String currencyConversion,String taxConversion,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) HouseholdMetalCalculation.Inputs metalInputs,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) Match match) {
    public Snapshot(int snapshotSchema,String sourceKind,long householdSourceId,Source source,PriceContext financialBasis,String unitConversion,String currencyConversion,String taxConversion) {
      this(snapshotSchema,sourceKind,householdSourceId,source,financialBasis,unitConversion,currencyConversion,taxConversion,null,null);
    }
    public Snapshot(int snapshotSchema,String sourceKind,long householdSourceId,Source source,PriceContext financialBasis,String unitConversion,String currencyConversion,String taxConversion,HouseholdMetalCalculation.Inputs metalInputs) {
      this(snapshotSchema,sourceKind,householdSourceId,source,financialBasis,unitConversion,currencyConversion,taxConversion,metalInputs,null);
    }
  }
  private final HouseholdInquiryStorage storage;
  private final MonthlyPriceDocumentCodec codec;
  private final com.sanhua.marketingcost.service.MaterialPricePriorityService priorities;
  private final com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader finance;
  private final MonthlyPriceStorageMapper monthly;
  public HouseholdMonthlyPriceSource(HouseholdInquiryStorage storage,MonthlyPriceDocumentCodec codec,
      com.sanhua.marketingcost.service.MaterialPricePriorityService priorities,com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader finance) {
    this(storage,codec,priorities,finance,null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public HouseholdMonthlyPriceSource(HouseholdInquiryStorage storage, MonthlyPriceDocumentCodec codec,
      com.sanhua.marketingcost.service.MaterialPricePriorityService priorities,
      com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader finance, MonthlyPriceStorageMapper monthly) {
    this.storage=storage;this.codec=codec;this.priorities=priorities;this.finance=finance;this.monthly=monthly;
  }

  /** An absent source is left for ordinary routing. A matched but invalid source blocks fallback. */
  public Candidates read(Context context,Set<MonthlyPriceRequest> requests){
    return read(context,requests,true);
  }

  Candidates read(Context context,Set<MonthlyPriceRequest> requests,boolean allowBareMatch) {
    return readForScope(new Scope(context.businessUnitType(),context.month()),requests,allowBareMatch);
  }

  record Scope(String businessUnitType, java.time.YearMonth month) {}

  Candidates readForScope(Scope context, Set<MonthlyPriceRequest> requests, boolean allowBareMatch) {
    for (var request : requests) {
      if (!request.family().businessUnitType().equals(context.businessUnitType()) || !request.family().month().equals(context.month()))
        throw new MonthlyPriceProblem(MonthlyAdoptionRetryPolicy.Failure.INVALID_INPUT,"Household source scope differs from request");
    }
    requests=automatic(context,requests);
    var codes=new TreeSet<String>();
    for(var request:requests) codes.add(request.materialCode());
    var rows=new HashMap<String,HouseholdInquiryPriceRow>();
    for(var row:storage.asOfMonth(context.businessUnitType(),codes,context.month()))if(rows.putIfAbsent(row.getMaterialCode(),row)!=null)throw new MonthlyPriceProblem(MonthlyAdoptionRetryPolicy.Failure.PERSISTENCE_INCOMPLETE,"Multiple current household versions");
    var modelKeys = new HashMap<MonthlyPriceRequest, String>();
    for (var request : requests) {
      String specification = request.family().specification();
      if (InquiryMaterial.isRepeatedModel(request.materialCode(), specification)
          || request.family().specificationOnly() && !rows.containsKey(request.materialCode())) {
        modelKeys.put(request, HouseholdInquiryKey.of(null, specification));
      }
    }
    var byModel = storage.asOfKeys(context.businessUnitType(), modelKeys.values(), context.month()).stream()
        .collect(java.util.stream.Collectors.groupingBy(HouseholdInquiryPriceRow::getMatchKey));
    var values=new LinkedHashMap<MonthlyPriceRequest,Candidate>();var problems=new LinkedHashMap<MonthlyPriceRequest,Problem>();var facts=new HashMap<Long,PriceFact>();
    var bareSources = allowBareMatch ? bareSources(context, requests, rows, modelKeys.keySet(), problems)
        : Map.<MonthlyPriceRequest, HouseholdInquiryPriceRow>of();
    for(var request:requests){
      var selected=modelKeys.containsKey(request) ? null : rows.get(request.materialCode());
      if(selected!=null && !request.matchesSpecification(selected.getSpecification()))selected=null;
      Match match = null;
      if(selected==null) {
        if(modelKeys.containsKey(request)) {
          var matches = byModel.getOrDefault(modelKeys.get(request), List.of());
          if(matches.size()>1) {
            problems.put(request,new Problem(MonthlyAdoptionRetryPolicy.Failure.INVALID_INPUT,"家用询价规格匹配到多个来源，请明确匹配："+matches.stream().map(HouseholdInquiryPriceRow::getSpecification).toList()));continue;
          }
          if(matches.isEmpty())continue;
          selected=matches.getFirst();
          match = new Match("SPECIFICATION",request.materialCode(),request.family().specification(),selected.getSpecification(),request.priceOrgCode());
        } else {
          selected = bareSources.get(request);
          if (selected == null) continue;
          match = new Match(BARE_CODE, request.materialCode(), request.family().specification(), selected.getMaterialCode(), request.priceOrgCode());
        }
      }
      final var row=selected;
      if(!request.matchesSpecification(row.getSpecification()))continue;
      var family=request.family();
      if(!family.currency().equals(row.getCurrency()) || !family.taxBasis().name().equals(row.getTaxBasis()) || family.requestedSupplierCode()!=null){
        problems.put(request,new Problem(MonthlyAdoptionRetryPolicy.Failure.INVALID_INPUT,"家用询价来源与请求的币种、税口径或指定供应商条件不匹配；需要明确依据"));continue;
      }
      try{
        var fact=match!=null?capture(row,context,request,match):facts.computeIfAbsent(row.getId(),ignored->capture(row,context,request,null));
        var coverage=MonthlyPriceApplicability.of(new MonthlyPriceCoverage(match!=null?Set.of(request.priceOrgCode()):Set.of("210","220"),QuantityInterval.all(),ConditionDomain.any()));
        values.put(request,new Candidate(new Selection(null,coverage,fact),row.getId()));
      }catch(IllegalArgumentException invalid){problems.put(request,new Problem(MonthlyAdoptionRetryPolicy.Failure.EVIDENCE_UNAVAILABLE,"家用来源依据不完整："+invalid.getMessage()));}
    }
    return new Candidates(values,problems);
  }

  private Map<MonthlyPriceRequest, HouseholdInquiryPriceRow> bareSources(Scope context,
      Set<MonthlyPriceRequest> requests, Map<String, HouseholdInquiryPriceRow> direct,
      Set<MonthlyPriceRequest> modelRequests, Map<MonthlyPriceRequest, Problem> problems) {
    if (monthly == null) return Map.of();
    var groups = new TreeMap<String, List<MonthlyPriceRequest>>();
    requests.stream().filter(request -> !modelRequests.contains(request) && !request.family().specificationOnly()
        && request.family().requestedSupplierCode() == null && !direct.containsKey(request.materialCode()))
        .forEach(request -> groups.computeIfAbsent(request.priceOrgCode(), ignored -> new ArrayList<>()).add(request));
    var winners = new HashMap<MonthlyPriceRequest, MonthlyPriceStorageMapper.HouseholdBareInquiry>();
    groups.forEach((org, group) -> {
      var codes = group.stream().map(MonthlyPriceRequest::materialCode).distinct().sorted().toList();
      var matches = new HashMap<String, List<MonthlyPriceStorageMapper.HouseholdBareInquiry>>();
      for (int start = 0; start < codes.size(); start += 256) {
        monthly.householdBareInquiries(context.businessUnitType(), context.month().toString(),
            MaterialOrganization.fromPriceOrgCode(org).getCode(), codes.subList(start, Math.min(start + 256, codes.size())), false)
            .forEach(row -> matches.computeIfAbsent(row.bareCode(), ignored -> new ArrayList<>()).add(row));
      }
      for (var request : group) {
        var eligible = matches.getOrDefault(request.materialCode(), List.of()).stream()
            .filter(row -> request.family().currency().equals(row.currency()) && request.family().taxBasis().name().equals(row.taxBasis()))
            .toList();
        if (eligible.size() == 1) winners.put(request, eligible.getFirst());
        if (eligible.size() > 1) problems.put(request, new Problem(MonthlyAdoptionRetryPolicy.Failure.INVALID_INPUT,
            "裸品 " + request.materialCode() + " 匹配到多条家用询价，请核对组件料号："
                + eligible.stream().map(MonthlyPriceStorageMapper.HouseholdBareInquiry::materialCode).toList()));
      }
    });
    var componentCodes = winners.values().stream().map(MonthlyPriceStorageMapper.HouseholdBareInquiry::materialCode).distinct().toList();
    var inquiryRows = new HashMap<Long, HouseholdInquiryPriceRow>();
    storage.asOfMonth(context.businessUnitType(), componentCodes, context.month()).forEach(row -> inquiryRows.put(row.getId(),row));
    var resolved = new HashMap<MonthlyPriceRequest, HouseholdInquiryPriceRow>();
    winners.forEach((request, candidate) -> {
      var row = inquiryRows.get(candidate.id());
      if (row == null) problems.put(request, new Problem(MonthlyAdoptionRetryPolicy.Failure.REPLAN_REQUIRED,"组件家用询价已更新，请重新取价"));
      else resolved.put(request,row);
    });
    return resolved;
  }
  /** Scope probes also call this adapter directly; finance designations must apply there too. */
  private Set<MonthlyPriceRequest> automatic(Scope context,Set<MonthlyPriceRequest> requests) {
    var result=new LinkedHashSet<>(requests);var groups=new TreeMap<String,Map<String,String>>();
    requests.stream().filter(request->!request.materialCode().isBlank()).forEach(request->groups.computeIfAbsent(request.priceOrgCode(),ignored->new TreeMap<>())
        .put(request.materialCode(),request.materialCode()));
    groups.forEach((org,names)->{
      var codes=new ArrayList<>(names.keySet());
      for(int start=0;start<codes.size();start+=256){
        var batch=new LinkedHashMap<String,String>();codes.subList(start,Math.min(start+256,codes.size())).forEach(code->batch.put(code,code));
        var scope=new com.sanhua.marketingcost.service.MaterialPricePriorityService.Scope(context.businessUnitType(),context.month().toString(),org,batch.keySet().iterator().next());
        priorities.readBatch(scope,batch,false).forEach((code,config)->{
          if(config.manual())result.removeIf(request->org.equals(request.priceOrgCode()) && code.equals(request.materialCode()));
        });
      }
    });return Set.copyOf(result);
  }
  private PriceFact capture(HouseholdInquiryPriceRow row,Scope context,MonthlyPriceRequest request,Match match){
    var evidence=codec.decode(codec.wrap(row.getReferenceJson()),StoredEvidence.class);
    if(!Objects.equals(row.getMaterialCode(),evidence.source().materialCode()) || row.getUnitPrice().compareTo(new BigDecimal(evidence.source().unitPrice()))!=0 || row.getHouseholdRate().compareTo(new BigDecimal(evidence.source().householdRate()))!=0 || !row.getSourceMonth().equals(evidence.sourceMonth()) || !row.getPricingUnit().equals(evidence.priceContext().unit()) || !row.getCurrency().equals(evidence.priceContext().currency()) || !row.getTaxBasis().equals(evidence.priceContext().taxBasis().name()))throw new IllegalArgumentException("保存行与原始P/H及来源口径不一致");
    var source=new Source(row.getId(),row.getRevisionNo(),row.getImportBatchId(),row.getFileKey(),row.getFileSha256(),row.getRecordFingerprint(),row.getPricingFingerprint(),evidence);
    var original=evidence.source();
    var financial=original.copperGrams().signum()==0 && original.zincGrams().signum()==0 ? null :
        finance.readDefault(new com.sanhua.marketingcost.dto.FinanceFactorImportContext(context.businessUnitType(),"210",context.month().toString(),null,null),request.materialCode().isBlank()?"MONTHLY_HOUSEHOLD":request.materialCode())
            .evidenceForFactors(Set.of(com.sanhua.marketingcost.service.pricing.PriceFactorContext.COPPER,com.sanhua.marketingcost.service.pricing.PriceFactorContext.ZINC));
    var inputs=new HouseholdMetalCalculation.Inputs(original.copperGrams(),original.zincGrams(),financial);
    var snapshot=new Snapshot(1,"HOUSEHOLD_INQUIRY",row.getId(),source,evidence.priceContext(),"IDENTITY","IDENTITY","IDENTITY",inputs,match);
    return PriceFact.household(row.getUnitPrice(),row.getHouseholdRate(),SourceEvidence.ofJson(codec.unwrap(codec.encode(snapshot))));
  }
}
