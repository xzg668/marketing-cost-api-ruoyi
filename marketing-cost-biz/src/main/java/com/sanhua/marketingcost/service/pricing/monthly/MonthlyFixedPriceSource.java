package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.monthly.MonthlyFixedSourceMapper;
import com.sanhua.marketingcost.mapper.monthly.MonthlySupplierInputMapper;
import com.sanhua.marketingcost.service.pricing.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils;
import java.util.*;
import org.springframework.stereotype.Component;

/** Fixed purchase candidates preserve the existing version/supplier policy and full raw rows. */
@Component
public final class MonthlyFixedPriceSource {
  public record Source(PriceFixedItem selected,List<PriceFixedItem> candidates,List<SupplierSupplyRatio> ratios,String selectionRule) {}
  public record Basis(String unit,String currency,TaxBasis taxBasis,String unitConversion,String currencyConversion,String taxConversion) {}
  public record Snapshot(int snapshotSchema,String sourceKind,Source source,Basis financialBasis) {}
  private final MonthlyFixedSourceMapper rows;
  private final MonthlySupplierInputMapper supplierInputs;
  private final SupplierPriceSelectionService suppliers;
  private final MonthlyPriceDocumentCodec codec;
  public MonthlyFixedPriceSource(MonthlyFixedSourceMapper rows,MonthlySupplierInputMapper supplierInputs,SupplierPriceSelectionService suppliers,MonthlyPriceDocumentCodec codec){this.rows=rows;this.supplierInputs=supplierInputs;this.suppliers=suppliers;this.codec=codec;}

  public Candidates read(Context context,Set<MonthlyPriceRequest> requests){return read(context,requests,null,false,false);}
  public Candidates readSpecial(Context context,Set<MonthlyPriceRequest> requests,Boolean currentOnly){
    return read(context,requests,currentOnly,false,false);
  }
  Candidates readProcessingFees(Context context, Set<MonthlyPriceRequest> requests) {
    return read(context,requests,null,true,false);
  }
  Candidates readLegacyProcessingFees(Context context, Set<MonthlyPriceRequest> requests) {
    return read(context,requests,null,true,true);
  }
  Candidates collectPurchaseQuotes(Context context, Set<MonthlyPriceRequest> requests, MonthlyPurchaseQuotes quotes) {
    return read(context, requests, null, false, false, quotes);
  }
  private Candidates read(Context context,Set<MonthlyPriceRequest> requests,Boolean currentOnly,
      boolean processingFee,boolean allowExpiredFee){
    return read(context, requests, currentOnly, processingFee, allowExpiredFee, null);
  }
  private Candidates read(Context context,Set<MonthlyPriceRequest> requests,Boolean currentOnly,
      boolean processingFee,boolean allowExpiredFee,MonthlyPurchaseQuotes quotes){
    var values=new LinkedHashMap<MonthlyPriceRequest,Candidate>();var problems=new LinkedHashMap<MonthlyPriceRequest,Problem>();
    var groups=new TreeMap<String,Map<String,List<MonthlyPriceRequest>>>();
    for(var request:requests){
      if(!context.businessUnitType().equals(request.family().businessUnitType()) || !context.month().equals(request.family().month()))throw new MonthlyPriceProblem(Failure.INVALID_INPUT,"Fixed source scope differs from request");
      groups.computeIfAbsent(request.priceOrgCode(),ignored->new TreeMap<>()).computeIfAbsent(request.materialCode(),ignored->new ArrayList<>()).add(request);
    }
    for(var organization:groups.entrySet()){
      var codes=new ArrayList<>(organization.getValue().keySet());
      for(int start=0;start<codes.size();start+=256){
        var batch=codes.subList(start,Math.min(start+256,codes.size()));
        var raw=rows.prices(context.businessUnitType(),organization.getKey(),batch);
        var byCode=new HashMap<String,List<PriceFixedItem>>();raw.forEach(row->byCode.computeIfAbsent(row.getMaterialCode(),ignored->new ArrayList<>()).add(row));
        var ratioCodes=new TreeSet<>(byCode.keySet());
        var ratios=new HashMap<String,List<SupplierSupplyRatio>>();if(!ratioCodes.isEmpty())supplierInputs.ratios(context.businessUnitType(),context.priceAsOfTime().toLocalDate(),ratioCodes).forEach(row->ratios.computeIfAbsent(row.getRequestedMaterialCode(),ignored->new ArrayList<>()).add(row));
        var scopes=new HashMap<String,SupplierPriceScope>();for(String code:ratioCodes)if(byCode.get(code).size()>1)scopes.put(code,scope(context,organization.getKey(),code));
        var decisions=new HashMap<String,SupplierPriceDecision>();if(!scopes.isEmpty())supplierInputs.decisions(scopes.values().stream().map(SupplierPriceSelectionService::scopeKey).distinct().toList()).forEach(row->decisions.put(row.getScopeKey(),row));
        for(String code:batch)for(var request:organization.getValue().get(code)){
          var candidates=byCode.getOrDefault(code,List.of()).stream()
              .filter(row->request.matchesSpecification(row.getSpecModel()))
              .filter(row->PurchasePriceApproval.availableBefore(row.getRemark(),context.month()))
              .filter(row->!processingFee || isSrmContract(row,context,request,allowExpiredFee))
              .toList();
          if(currentOnly!=null) {
            String month=context.month().toString();
            String chosenMonth=currentOnly?month:candidates.stream().map(PriceFixedItem::getPricingMonth).filter(Objects::nonNull).filter(m->m.compareTo(month)<=0).max(String::compareTo).orElse(month);
            candidates=candidates.stream().filter(row->chosenMonth.equals(row.getPricingMonth())).toList();
          }
          if(candidates.isEmpty())continue;
          try{
            String requested=SupplierSupplyRatioNormalizeUtils.normalizeToNull(request.family().requestedSupplierCode());
            var scoped=requested==null?candidates:candidates.stream().filter(row->requested.equals(SupplierSupplyRatioNormalizeUtils.normalizeToNull(row.getSupplierCode()))).toList();
            if (quotes != null) {
              var asOf = context.priceAsOfTime().toLocalDate();
              scoped = scoped.stream().filter(row -> row.getEffectiveFrom() == null || !row.getEffectiveFrom().isAfter(asOf))
                  .filter(row -> row.getUnit() == null || request.family().unit().equals(row.getUnit().strip())).toList();
            }
            var preferred=SupplyPriceDatePolicy.preferCurrentOrLatestPeriod(scoped,context.priceAsOfTime().toLocalDate(),PriceFixedItem::getEffectiveFrom,PriceFixedItem::getEffectiveTo);
            var actualRatios=ratios.getOrDefault(code,List.of());
            if (quotes != null) {
              collectQuotes(request, quotes, preferred, actualRatios);
              continue;
            }
            preferred=SupplierRatioPricePolicy.forPrimarySupplier(preferred,actualRatios,PriceFixedItem::getSupplierCode,PriceFixedItem::getSupplierName);
            var versions=versions(preferred);
            if(versions.isEmpty())continue;
            var active=List.copyOf(versions.values());for(var row:active)validateBasis(request,row);
            var supplierCandidates=versions.entrySet().stream().map(entry->new SupplierPriceCandidate(entry.getKey(),entry.getKey(),entry.getValue().getSupplierName(),entry.getValue().getFixedPrice(),entry.getValue().getEffectiveFrom(),entry.getValue().getEffectiveTo())).toList();
            var scope=scope(context,organization.getKey(),code);
            var selected=suppliers.selectPrepared(scope,supplierCandidates,actualRatios,decisions.get(SupplierPriceSelectionService.scopeKey(scope)),context.supplierReviews());
            if(selected.review()!=null)context.supplierReviews().forOrganization(request.priceOrgCode()).add(selected.review());
            if(selected.candidate()==null){problems.put(request,new Problem(SupplierPriceSelectionService.NO_PRIMARY_SUPPLIER_PRICE.equals(selected.rule())?Failure.MISSING:Failure.WAITING,selected.message()));continue;}
            var chosen=versions.get(selected.candidate().key());
            var candidate = candidate(request, chosen, active, actualRatios, selected.rule());
            if(selected.review()!=null)context.supplierReviews().forOrganization(request.priceOrgCode()).add(selected.review(),candidate.selection().fact().evidence().sha256());
            values.put(request,candidate);
          }catch(IllegalArgumentException | IllegalStateException invalid){problems.put(request,new Problem(Failure.INVALID_INPUT,"固定采购来源无效："+invalid.getMessage()));}
        }
      }
    }
    for(var request:requests) if(!values.containsKey(request))
      problems.putIfAbsent(request,new Problem(Failure.MISSING,"没有适用的固定采购价格"));
    return new Candidates(values,problems);
  }

  private void collectQuotes(MonthlyPriceRequest request, MonthlyPurchaseQuotes quotes,
      List<PriceFixedItem> rows, List<SupplierSupplyRatio> ratios) {
    var applicable = versions(rows);
    for (var row : applicable.values()) validateBasis(request, row);
    for (var entry : applicable.entrySet()) {
      var row = entry.getValue();
      var supplier = new SupplierPriceCandidate(entry.getKey(), entry.getKey(), row.getSupplierName(),
          row.getFixedPrice(), row.getEffectiveFrom(), row.getEffectiveTo());
      quotes.add(request, new MonthlyPurchaseQuotes.Quote(MonthlyPurchaseQuotes.Source.FIXED, supplier,
          PurchasePriceApproval.parse(row.getRemark()),
          candidate(request, row, List.of(row), ratios, "SINGLE")), ratios);
    }
  }

  private Candidate candidate(MonthlyPriceRequest request, PriceFixedItem chosen, List<PriceFixedItem> candidates,
      List<SupplierSupplyRatio> ratios, String rule) {
    var snapshot = new Snapshot(1, "PURCHASE_FIXED", new Source(chosen, candidates, ratios, rule),
        new Basis(request.family().unit(), "CNY", request.family().taxBasis(), "IDENTITY",
            "EXISTING_CNY_COST_PRICE_CONTRACT", "IDENTITY"));
    var fact = PriceFact.normal(chosen.getFixedPrice(), SourceEvidence.ofJson(codec.unwrap(codec.encode(snapshot))), Set.of());
    var coverage = MonthlyPriceApplicability.of(new MonthlyPriceCoverage(Set.of(request.priceOrgCode()),
        QuantityInterval.all(), ConditionDomain.any()));
    return new Candidate(new Selection(null, coverage, fact), null);
  }
  private static boolean isSrmContract(PriceFixedItem row, Context context, MonthlyPriceRequest request,
      boolean allowExpired) {
    var asOf = context.priceAsOfTime().toLocalDate();
    return "SRM".equalsIgnoreCase(row.getSourceSystem())
        && row.getUnit() != null && request.family().unit().equals(row.getUnit().strip())
        && Objects.equals(row.getTaxIncluded(), request.family().taxBasis() == TaxBasis.INCLUDED ? 1 : 0)
        && (row.getEffectiveFrom() == null || !row.getEffectiveFrom().isAfter(asOf))
        && (allowExpired || row.getEffectiveTo() == null || !row.getEffectiveTo().isBefore(asOf));
  }
  private LinkedHashMap<String,PriceFixedItem> versions(List<PriceFixedItem> candidates){
    var result=new LinkedHashMap<String,PriceFixedItem>();
    for(var row:candidates){
      String supplier=SupplierSupplyRatioNormalizeUtils.normalizeToNull(row.getSupplierCode());if(supplier==null)throw new IllegalArgumentException("固定采购价缺少供应商代码");
      var old=result.get(supplier);if(old==null){result.put(supplier,row);continue;}
      int order=PurchasePriceApproval.compareDates(row.getRemark(),old.getRemark());
      if(order==0) order=Comparator.comparing(PriceFixedItem::getEffectiveFrom,Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(PriceFixedItem::getEffectiveTo,Comparator.nullsFirst(Comparator.naturalOrder())).compare(row,old);
      if(order>0)result.put(supplier,row);else if(order==0 && row.getFixedPrice().compareTo(old.getFixedPrice())!=0)throw new IllegalArgumentException("同供应商同有效期间存在冲突价格");
    }
    return result;
  }
  private void validateBasis(MonthlyPriceRequest request,PriceFixedItem row){
    if(row.getFixedPrice().signum()<0 || !"CNY".equals(request.family().currency()) || row.getTaxIncluded()==null || row.getTaxIncluded()!=(request.family().taxBasis()==TaxBasis.INCLUDED?1:0))throw new IllegalArgumentException("币种、税口径或价格与请求不匹配，不能猜测转换");
  }
  private SupplierPriceScope scope(Context context,String org,String code){return new SupplierPriceScope(context.businessUnitType(),context.oaNo(),context.oaFormItemId(),context.month().toString(),context.priceAsOfTime().toLocalDate(),org,code,"FIXED");}
}
