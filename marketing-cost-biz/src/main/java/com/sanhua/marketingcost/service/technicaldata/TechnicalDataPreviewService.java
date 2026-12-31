package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Module;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Readiness;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Nine-module coordination only; field, source and price rules remain in their original modules. */
@Service
@lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class TechnicalDataPreviewService {
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog vacuumCatalog;
  public static final String RULE_REVISION = "TECHNICAL_PREVIEW_V2";
  private final TechnicalDataPreviewContext contexts;
  private final TechnicalDataPublicSourceCheck sources;
  private final TechnicalDataSharedModuleQuery shared;
  private final OaMessageCodec json;
  private final TechnicalDataInputPreviewService inputs;
  private final TechnicalDataSavedInputPreviewService saved;
  private final TechnicalDataBomPreviewService boms;
  private final TechnicalDataPricePreviewService prices;

  @Transactional(readOnly=true,propagation=org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public TechnicalDataPreviewResponse preview(Long itemId,TechnicalDataPreviewRequest request,TechnicalDataActor actor) {
    var scope=contexts.read(itemId,request,actor);
    TechnicalDataPreviewInputCheck.validate(request.inputs(),scope.target().product());
    var context=scope.target().context();
    var facts = readPublicFacts(context);
    var current=inputs.inspect(scope,request,actor);
    var plain=new TechnicalDataPreviewRequest(request.accountingMonth(),request.businessUnitType(),request.priceOrgCode(),
        request.productId(),request.expectedProductVersion(),null,request.inputs());
    TechnicalDataBomPreviewService.Result bom=null;
    TechnicalDataPricePreviewService.Result price=null;
    Module bomFailure=null,priceFailure=null;
    try { bom=boms.preview(scope,plain,actor,current); }
    catch(RuntimeException error) {
      rethrowForbidden(error);
      log.warn("technical BOM inspection failed: item={}",itemId,error);
      bomFailure=failure(TechnicalDataModuleType.DRAWING_BOM,error,scope);
    }
    if(bom!=null) {
      currentBomFacts(facts,bom,context);
      try { price=prices.preview(scope,plain,actor,bom); }
      catch(RuntimeException error) {
        rethrowForbidden(error);
        log.warn("technical price inspection failed: item={}",itemId,error);
        priceFailure=failure(TechnicalDataModuleType.PRICE,error,scope);
      }
    }
    var product=new TechnicalDataProductSource(context.oaFormId(),context.oaNo(),itemId,null,null,context.productCode(),
        context.productName(),context.productModel(),context.productSpec(),null,null,null,null,null,
        context.businessUnitType(),context.priceOrgCode(),context.materialOrganizationCode());
    var review=TechnicalVacuumPower.check(context,vacuumCatalog,
        new TechnicalDataModuleRequirementEvaluator().evaluate(List.copyOf(facts.values())),
        shared.describe(product,context.accountingMonth(),List.copyOf(facts.values())),
        () -> shared.submittedAuxiliary(itemId, context.accountingMonth()));
    var requirements=review.requirements();
    var sharedFacts=review.shared();
    var modules=new EnumMap<TechnicalDataModuleType,Module>(TechnicalDataModuleType.class);
    requirements.forEach(row->{
      var type=TechnicalDataModuleType.valueOf(row.moduleType());
      if (TechnicalVacuumPower.requested(row.reasonCode())) {
        facts.put(type, new TechnicalDataSourceFact(type, row.availability(), row.reasonCode(),
            row.reason(), row.sourceReference(), row.checkedAt()));
      }
      State state="SOURCE_NOT_CHECKED".equals(row.reasonCode())?State.NOT_CHECKED:switch(row.availability()) {
        case AVAILABLE->State.AVAILABLE;case MISSING->State.MISSING;case UNCONFIRMED->State.WAITING;case ERROR->State.ERROR;
      };
      modules.put(type,new Module(type,state,row.reasonCode(),row.reason(),row.sourceReference(),scope.editable().contains(type)));
    });
    var supplied=request.inputs()==null?Set.<TechnicalDataModuleType>of():request.inputs().supplied();
    var needed=new HashSet<TechnicalDataModuleType>();
    modules.forEach((type,module)-> {
      if (supplied.contains(type) || module.state() == State.ERROR || module.reasonCode().startsWith("SHARED_MODULE_")) return;
      // 公共净损失率可用时，本轮本人草稿仍需与最新费率一致，复用提交时的来源校验。
      if (module.state() != State.AVAILABLE || type == TechnicalDataModuleType.NET_LOSS && module.editable()) {
        needed.add(type);
      }
    });
    var savedModules=saved.inspect(scope,actor,needed);
    for(var module:savedModules) modules.put(module.type(),module);
    for(var module:current.modules()) {
      var previous=modules.get(module.type());
      if(previous.state()==State.ERROR || previous.reasonCode().startsWith("SHARED_MODULE_")) continue;
      // A fresh public source takes priority; retained inapplicable inputs remain client data only.
      if(previous.state()!=State.AVAILABLE || module.type()==TechnicalDataModuleType.PROFILE) modules.put(module.type(),module);
    }
    if(bomFailure!=null) modules.put(bomFailure.type(),bomFailure);
    else if(bom!=null) {
      var original=modules.get(TechnicalDataModuleType.DRAWING_BOM);
      var state=bom.state()==State.AVAILABLE ? supplied.contains(TechnicalDataModuleType.DRAWING_BOM)?State.INPUT_COMPLETE:State.AVAILABLE
          :bom.state()==State.ERROR?State.ERROR:original.state()==State.MISSING?State.MISSING:State.WAITING;
      modules.put(TechnicalDataModuleType.DRAWING_BOM,new Module(TechnicalDataModuleType.DRAWING_BOM,state,
          state==State.INPUT_COMPLETE?"CURRENT_INPUT_COMPLETE":state==State.AVAILABLE?"BOM_AVAILABLE":"BOM_NOT_READY",
          state==State.INPUT_COMPLETE?"本轮BOM已核实，尚未保存或提交":state==State.AVAILABLE?"当前BOM已核实":
              bom.issues().stream().map(TechnicalDataBomPreviewService.Issue::message).distinct().collect(java.util.stream.Collectors.joining("；")),
          bom.sourceRevision(),scope.editable().contains(TechnicalDataModuleType.DRAWING_BOM)));
    }
    // 结构与用量已核实，缺的仅是回收料。保留价格页对其余用料的检查结果。
    if (bom != null && !bom.scrapGaps().isEmpty() && bom.state() == State.AVAILABLE) {
      var gap = bom.scrapGaps().getFirst();
      var message = "请在 BOM 明细下方确认 " + gap.hierarchy() + " " + gap.parentName()
          + " 的原料 " + gap.materialCode() + " 是否有回收废料";
      if (bom.scrapGaps().size() > 1) message += "，共 " + bom.scrapGaps().size() + " 处";
      modules.put(TechnicalDataModuleType.DRAWING_BOM, new Module(TechnicalDataModuleType.DRAWING_BOM,
          State.MISSING, "BOM_SCRAP_REQUIRED", message, bom.sourceRevision(),
          scope.editable().contains(TechnicalDataModuleType.DRAWING_BOM)));
    }
    if(priceFailure!=null) modules.put(TechnicalDataModuleType.PRICE,priceFailure);
    else if(price!=null) {
      State state=price.technicalReadiness()==Readiness.INCOMPLETE?State.MISSING:
          price.technicalReadiness()==Readiness.READY?price.financialReadiness()==Readiness.READY?State.AVAILABLE:State.INPUT_COMPLETE:
          price.demands().stream().anyMatch(d->"ERROR".equals(d.status()))?State.ERROR:State.WAITING;
      boolean ratioOnly=price.technicalReadiness()==Readiness.READY && price.demands().stream().anyMatch(d->"WAIT_FINANCE_RATIO".equals(d.status()))
          && price.demands().stream().allMatch(d->Set.of("AVAILABLE","WAIT_FINANCE_RATIO").contains(d.status()));
      if(ratioOnly) state=State.AVAILABLE;
      String message=state==State.MISSING?"实际用价物料仍有价格资料待填写":state==State.AVAILABLE?"实际用价物料已有适用价格":
          state==State.INPUT_COMPLETE?"技术价格资料已齐，财务取价条件单独确认":
          price.issues().isEmpty()?"价格来源尚未核实，请处理当前等待原因":String.join("；",price.issues());
      if (ratioOnly && price.financialReadiness()!=Readiness.READY) message="已有报价，待财务确认供应商比率，无需技术补价";
      if (state == State.INPUT_COMPLETE && bom != null && ("REFERENCE".equals(bom.source()) || "UPLOAD".equals(bom.source())))
        message = "本轮价格已填写，提交生效后可用于核算";
      modules.put(TechnicalDataModuleType.PRICE,new Module(TechnicalDataModuleType.PRICE,state,"PRICE_"+state,message,
          price.sourceRevision(),scope.editable().contains(TechnicalDataModuleType.PRICE)));
    }
    // Current input values never masquerade as public-source changes (e.g. editing a manual loss rate).
    var sourceBasis=Arrays.asList(scope.identity(),scope.modules(),facts.values().stream().map(f->Arrays.asList(
        f.moduleType(),f.availability(),f.reasonCode(),f.sourceReference())).toList(),sharedFacts,
        current.modules().stream().filter(m->m.sourceReference()!=null).map(m->List.of(m.type(),m.sourceReference())).toList(),
        savedModules,bom==null?null:bom.sourceRevision(),price==null?null:price.sourceRevision());
    String sourceRevision=json.dataFingerprint(sourceBasis);
    if(request.expectedSourceRevision()!=null && !request.expectedSourceRevision().equals(sourceRevision))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT,"当前资料或检查依据已变化，请重新检查");
    String inputRevision=json.dataFingerprint(Arrays.asList(scope.identity(),request.inputs()));
    var revised=new ArrayList<Module>();
    var identity=scope.identity();
    Object stableIdentity=Arrays.asList(identity.quoteItemId(),identity.month(),identity.businessUnit(),identity.priceOrgCode(),
        identity.materialOrgCode(),identity.productCode(),identity.productId(),identity.actorId());
    for(var module:modules.values()) {
      String inputHash=json.dataFingerprint(Arrays.asList(stableIdentity,module.type(),inputFor(request.inputs(),module.type())));
      var fact=facts.get(module.type());
      String sourceHash=json.dataFingerprint(Arrays.asList(stableIdentity,module.type(),
          fact==null?null:Arrays.asList(fact.availability(),fact.reasonCode(),fact.sourceReference()),module.sourceReference(),
          scope.modules().stream().filter(row->row.type().equals(module.type().name())).toList()));
      revised.add(new Module(module.type(),module.state(),module.reasonCode(),module.message(),module.sourceReference(),module.editable(),
          inputHash,sourceHash,json.dataFingerprint(List.of(inputHash,sourceHash,RULE_REVISION))));
    }
    Readiness technical=readiness(revised);
    Readiness financial=technical==Readiness.READY && price!=null && price.financialReadiness()==Readiness.READY
        && revised.stream().noneMatch(m->m.state()==State.INPUT_COMPLETE)?Readiness.READY:Readiness.UNCONFIRMED;
    return new TechnicalDataPreviewResponse(identity,inputRevision,sourceRevision,RULE_REVISION,
        json.dataFingerprint(List.of(inputRevision,sourceRevision,RULE_REVISION)),context.scanAt(),revised,sharedFacts,
        technical,financial,bom,price==null?List.of():price.demands());
  }

  private EnumMap<TechnicalDataModuleType, TechnicalDataSourceFact> readPublicFacts(QuoteBomReadContext context) {
    var types = EnumSet.complementOf(EnumSet.of(TechnicalDataModuleType.PRICE));
    var facts = new EnumMap<TechnicalDataModuleType, TechnicalDataSourceFact>(TechnicalDataModuleType.class);
    try {
      for (var fact : sources.previewDataSources(context, types)) facts.put(fact.moduleType(), fact);
      return facts;
    } catch (RuntimeException failure) {
      log.warn("Grouped technical source inspection failed for item {}, retrying individual modules", context.oaFormItemId(), failure);
    }
    // Each retry uses its own read transaction so a failed source cannot hide other modules.
    for (var type : types) {
      try {
        for (var fact : sources.previewDataSources(context, Set.of(type))) facts.put(fact.moduleType(), fact);
      } catch (RuntimeException failure) {
        log.warn("Technical source inspection failed for item {} module {}", context.oaFormItemId(), type, failure);
        facts.put(type, new TechnicalDataSourceFact(type, TechnicalDataAvailability.ERROR, "SOURCE_QUERY_FAILED",
            "当前资料来源读取失败，请重新核实", null, context.scanAt()));
      }
    }
    return facts;
  }

  private void currentBomFacts(Map<TechnicalDataModuleType,TechnicalDataSourceFact> facts,
      TechnicalDataBomPreviewService.Result bom,com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext context) {
    if(bom.calculation()==null) return;
    bom.calculation().materialSources().forEach(fact->facts.put(fact.moduleType(),fact));
    if(bom.calculation().completeBom()!=null) {
      var type = TechnicalDataModuleType.MANUFACTURING;
      facts.put(type,new TechnicalDataSourceFact(type,bom.state()==State.AVAILABLE?TechnicalDataAvailability.AVAILABLE:TechnicalDataAvailability.UNCONFIRMED,
            "CURRENT_BOM_MATERIALS",bom.state()==State.AVAILABLE?"已有（来自本轮BOM），无需重复填写":"当前BOM尚未完整，先核实材料关系",
            bom.sourceRevision(),context.scanAt()));
    }
  }
  public static Readiness readiness(List<Module> modules) {
    if(modules.stream().anyMatch(m->m.state()==State.MISSING)) return Readiness.INCOMPLETE;
    return modules.size()==TechnicalDataModuleType.values().length && modules.stream().allMatch(m->
        Set.of(State.AVAILABLE,State.INPUT_COMPLETE,State.NOT_APPLICABLE).contains(m.state()))?Readiness.READY:Readiness.UNCONFIRMED;
  }
  private Module failure(TechnicalDataModuleType type,RuntimeException error,TechnicalDataPreviewContext.Context scope) {
    boolean invalid=error instanceof IllegalArgumentException || error instanceof TechnicalDataTaskException e
        && e.code()==TechnicalDataTaskErrorCode.INVALID_REQUEST;
    return new Module(type,invalid?State.MISSING:State.ERROR,invalid?"CURRENT_INPUT_MISSING":"SOURCE_CHECK_FAILED",
        invalid?Objects.toString(error.getMessage(),"当前输入不完整"):"本模块检查失败，请重试；其他已确认结果仍保留",null,scope.editable().contains(type));
  }
  private void rethrowForbidden(RuntimeException error) {
    if(error instanceof TechnicalDataTaskException e && e.code()==TechnicalDataTaskErrorCode.FORBIDDEN) throw e;
  }
  private Object inputFor(TechnicalDataPreviewRequest.Inputs input,TechnicalDataModuleType type) {
    if(input==null) return null;
    Object value=switch(type) {
      case PROFILE->input.profile();case DRAWING_BOM->Arrays.asList(input.bom(),input.bomReference());
      case MANUFACTURING->input.manufacturing();case PACKAGE->input.packaging();case AUXILIARY->input.auxiliary();
      case SOLDER->input.solder();case SALARY->input.salary();case NET_LOSS->input.netLoss();case PRICE->input.prices();
    };
    if(value==null) return null;
    var tree=json.read(json.write(value));
    if(tree instanceof com.fasterxml.jackson.databind.node.ObjectNode object) object.remove("expectedVersion");
    return tree;
  }
}
