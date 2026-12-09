package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Reports actual inputs inspected by the existing price consumers; never publishes or adopts. */
@Service
public class TechnicalDataPricePreviewService {
  public record Demand(String demandKey,String entryKey,QuotationPriceSession.Input input,
      String status,boolean requiresEntry,BigDecimal unitPrice,String sourceType,Long monthlyPriceId,
      String reason,String message,List<String> inputIssues,String sourceFingerprint) {}
  public record Result(Identity identity,TechnicalDataBomPreviewService.Result bom,List<Demand> demands,
      Readiness technicalReadiness,Readiness financialReadiness,String sourceRevision,List<String> issues) {}
  private final TechnicalDataPreviewContext contexts;
  private final TechnicalDataBomPreviewService boms;
  private final PricePrepareService prices;
  private final OaMessageCodec json;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataReadPolicy reads;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataPriceApplicationService inputs;
  private final TechnicalDataPricePublication publication;
  private final TechnicalDataInputPreviewService inputChecks;
  private final TechnicalDataPriceRequirements requirements;
  public TechnicalDataPricePreviewService(TechnicalDataPreviewContext contexts,TechnicalDataBomPreviewService boms,
      PricePrepareService prices,OaMessageCodec json,QuoteTechnicalDataRepository repository,TechnicalDataTaskRepository tasks,
      TechnicalDataReadPolicy reads,TechnicalDataVersionContentCodec codec,TechnicalDataPriceApplicationService inputs,
      TechnicalDataPricePublication publication,TechnicalDataInputPreviewService inputChecks,TechnicalDataPriceRequirements requirements) {
    this.contexts=contexts;this.boms=boms;this.prices=prices;this.json=json;this.repository=repository;
    this.tasks=tasks;this.reads=reads;this.codec=codec;this.inputs=inputs;this.publication=publication;
    this.inputChecks=inputChecks;this.requirements=requirements;
  }

  @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public Result preview(Long itemId,TechnicalDataPreviewRequest request,TechnicalDataActor actor) {
    var scope=contexts.read(itemId,request,actor);
    var plain=new TechnicalDataPreviewRequest(request.accountingMonth(),request.businessUnitType(),request.priceOrgCode(),
        request.productId(),request.expectedProductVersion(),null,request.inputs());
    var current=inputChecks.inspect(scope,plain,actor);
    var bom=boms.preview(scope,plain,actor,current);
    return preview(scope,request,actor,bom);
  }

  @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public Result preview(TechnicalDataPreviewContext.Context scope,TechnicalDataPreviewRequest request,TechnicalDataActor actor,
      TechnicalDataBomPreviewService.Result bom) {
    return inspect(scope, request, actor, bom, false);
  }

  @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public Result previewForQuotation(TechnicalDataPreviewContext.Context scope,TechnicalDataPreviewRequest request,
      TechnicalDataActor actor, TechnicalDataBomPreviewService.Result bom) {
    return inspect(scope, request, actor, bom, true);
  }

  private Result inspect(TechnicalDataPreviewContext.Context scope,TechnicalDataPreviewRequest request,
      TechnicalDataActor actor, TechnicalDataBomPreviewService.Result bom, boolean showFinanceGaps) {
    var issues=new ArrayList<String>();
    var demands=new ArrayList<Demand>();
    if(bom.calculation()==null) {
      issues.add("实际结算对象尚未确认，请先处理BOM等待原因");
      return result(scope,bom,demands,Readiness.UNCONFIRMED,Readiness.UNCONFIRMED,issues,request,false);
    }
    var prepared=prices.calculateInput(bom.calculation());
    var inspected=prepared.getInspectedInputs();
    if(inspected==null) {
      issues.add(Objects.toString(prepared.getSummary().getMessage(),"价格来源尚未完成检查"));
      return result(scope,bom,demands,Readiness.UNCONFIRMED,Readiness.UNCONFIRMED,issues,request,false);
    }
    var all=new LinkedHashSet<>(inspected.values().keySet());all.addAll(inspected.problems().keySet());
    for(var input:all) {
      var value=inspected.values().get(input);var problem=inspected.problems().get(input);
      boolean ratio=prepared.getSupplierPriceReviews().stream().anyMatch(review->
          Set.of("PENDING","WAIT_IMPORT").contains(review.status())
          && Objects.equals(input.materialCode(),review.scope().materialCode())
          && Objects.equals(input.organization(),review.scope().orgCode()));
      String status=value!=null?"AVAILABLE":problem.reason()==MonthlyAdoptionRetryPolicy.Failure.OUTSOURCE_FEE_CONFIRMATION_REQUIRED
          ?"WAIT_FINANCE_SOURCE":ratio?"WAIT_FINANCE_RATIO":problem.reason()==MonthlyAdoptionRetryPolicy.Failure.MISSING
          ?"MISSING":problem.reason()==MonthlyAdoptionRetryPolicy.Failure.WAITING?"WAIT_APPROVAL":"ERROR";
      var entryIdentity=new ArrayList<Object>(Arrays.asList(input.materialCode(),input.organization(),scope.identity().businessUnit(),input.unit(),"CNY"));
      if(input.materialCode()==null || input.materialCode().isBlank()) entryIdentity.add(input.specification());
      String key=json.canonicalHash(entryIdentity);
      demands.add(new Demand(json.canonicalHash(input),key,input,status,"MISSING".equals(status),value==null?null:value.customerPrice(),
          value==null?null:value.selection().fact().type().name(),value==null?null:value.selection().monthlyPriceId(),
          value==null?problem.reason().name():"PRICE_AVAILABLE",value==null?problem.message():"已有适用价格，无需补录",List.of(),value==null?null:value.selection().fact().evidence().sha256()));
    }
    for(int index=0;index<demands.size();index++) {
      var demand=demands.get(index);
      if(!Set.of("MISSING","WAIT_APPROVAL").contains(demand.status())) continue;
      var owner=requirements.inspectOwnerForProduct(scope.identity().productId(),demand.input().materialCode(),demand.input().specification(),demand.input().organization(),scope.identity().businessUnit(),demand.input().unit());
      if(owner==null || Objects.equals(owner.owner().productId(),scope.identity().productId())) continue;
      demands.set(index,new Demand(demand.demandKey(),demand.entryKey(),demand.input(),"MISSING",true,null,null,null,
          "MISSING","尚无适用的生效价，本单可独立补价",List.of(),null));
    }
    demands.sort(Comparator.comparing(Demand::demandKey));
    var current=scope.identity().productId()==null?null:repository.findProduct(scope.identity().productId()).orElseThrow();
    Prices content=null;var published=new HashMap<String,TechnicalDataPricePublicationStatus>();String versionState=null;
    if(current!=null) {
      var module=tasks.findModules(current.getId()).stream().filter(m->"PRICE".equals(m.getModuleType())).findFirst().orElseThrow();
      Long versionId=reads.version(current,module,actor,null);
      var version=versionId==null?null:repository.findVersion(versionId).orElseThrow();
      content=codec.prices(version);versionState=version==null?null:version.getVersionStatus();
      publication.statuses(version).forEach(row->published.put(row.itemKey(),row));
    }
    if(request.inputs()!=null && request.inputs().prices()!=null) {
      if(current==null) throw new IllegalArgumentException("当前价格输入需要原补录产品身份");
      var missing=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
      for(var d:demands) if(d.requiresEntry()) missing.putIfAbsent(d.entryKey(),new TechnicalDataPriceRequirement(d.entryKey(),
          d.input().materialCode(),null,d.input().specification(),d.input().organization(),d.input().unit(),"CNY",
          List.of(d.input().purpose().name()),"MISSING",null,d.message(),
          d.input().materialCode()==null || d.input().materialCode().isBlank()?d.input().specification():null));
      var submitted=request.inputs().prices();
      if(submitted.getItems()==null || submitted.getItems().size()>500 || !submitted.getUnknownFields().isEmpty()
          || submitted.getItems().stream().anyMatch(row->row==null || !row.getUnknownFields().isEmpty()))
        throw new IllegalArgumentException("价格请求缺少明细或包含未知字段");
      var active=new TechnicalDataPriceSaveRequest();
      active.setItems(submitted.getItems().stream().filter(row->missing.containsKey(row.getItemKey())).toList());
      content=inputs.previewContent(repository.findTask(current.getTaskId()).orElseThrow(),active,List.copyOf(missing.values()));
      versionState="CURRENT_INPUT";published.clear();
    }
    var entries=new HashMap<String,PriceItem>();
    if(content!=null && content.items()!=null) content.items().forEach(row->entries.put(row.itemKey(),row));
    var filled=new ArrayList<Demand>();
    for(var d:demands) {
      var entry=entries.get(d.entryKey());String status=d.status();boolean required=d.requiresEntry();
      var inputIssues=entry==null?List.<String>of():inputs.validateInput(entry);
      String message=d.message();
      if(entry!=null && Set.of("MISSING","WAIT_APPROVAL").contains(status) && inputIssues.isEmpty()) {
        var released=published.get(d.entryKey());
        status=released!=null && Set.of("FAILED","UNPUBLISHED").contains(released.status())?"ERROR"
            :released!=null && "WAIT_FINANCE".equals(released.status())?"WAIT_FINANCE_IMPORT"
            : "CURRENT_INPUT".equals(versionState)||"DRAFT".equals(versionState)?"INPUT_COMPLETE":"WAIT_APPROVAL";
        required=false;
        message="ERROR".equals(status)?released.message()
            :"WAIT_FINANCE_IMPORT".equals(status)?"资料已生效，待财务导入联动价格后核算"
            :"INPUT_COMPLETE".equals(status)?"本轮价格资料已填齐，提交审批后才可用于取价":"价格资料待审批或生效核实";
      }
      filled.add(new Demand(d.demandKey(),d.entryKey(),d.input(),status,required,d.unitPrice(),d.sourceType(),d.monthlyPriceId(),
          d.reason(),message,inputIssues,d.sourceFingerprint()));
    }
    // Remaining structure/source failures must not erase independent confirmed price demands.
    for(var gap:TechnicalDataPriceRequirements.technicalGaps(prepared)) {
      if(!TechnicalDataPriceRequirements.missingPriceGap(gap)) issues.add(gap.getMessage());
    }
    if(all.isEmpty()) issues.add("尚未取得实际用价需求，不能判定价格已齐全");
    boolean unknown=bom.state()!=State.AVAILABLE || !issues.isEmpty() || filled.stream().anyMatch(d->"ERROR".equals(d.status())
        || "ASSIGNED".equals(d.status()) || "WAIT_APPROVAL".equals(d.status()) && !entries.containsKey(d.entryKey()));
    Readiness technical=filled.stream().anyMatch(d->d.requiresEntry()||!d.inputIssues().isEmpty())?Readiness.INCOMPLETE
        :unknown?Readiness.UNCONFIRMED:Readiness.READY;
    boolean mappingMissing=prepared.getGaps().stream().anyMatch(TechnicalDataPriceRequirements::financeScrapMapping);
    Readiness financial=bom.state()==State.AVAILABLE && !unknown && !filled.isEmpty() && !mappingMissing
        && filled.stream().allMatch(d->"AVAILABLE".equals(d.status()))?Readiness.READY:Readiness.UNCONFIRMED;
    if (showFinanceGaps && mappingMissing) {
      prepared.getGaps().stream().filter(TechnicalDataPriceRequirements::financeScrapMapping)
          .map(gap -> "财务维护" + (gap.getMaterialCode() == null ? "" : "（制造件" + gap.getMaterialCode() + "）")
              + "：" + gap.getMessage()).distinct().forEach(issues::add);
    }
    return result(scope,bom,filled,technical,financial,issues,request,mappingMissing);
  }
  private Result result(TechnicalDataPreviewContext.Context scope,TechnicalDataBomPreviewService.Result bom,List<Demand> demands,
      Readiness technical,Readiness financial,List<String> issues,TechnicalDataPreviewRequest request,boolean mappingMissing) {
    var basis = new ArrayList<Object>(Arrays.asList(bom.sourceRevision(),demands,issues,request.inputs()==null?null:request.inputs().prices()));
    if (mappingMissing) basis.add("MISSING_SCRAP_MAPPING");
    String revision=json.dataFingerprint(basis);
    if(request.expectedSourceRevision()!=null && !request.expectedSourceRevision().equals(revision))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,"价格需求或来源已变化，请重新检查");
    return new Result(scope.identity(),bom,List.copyOf(demands),technical,financial,revision,List.copyOf(issues));
  }
}
