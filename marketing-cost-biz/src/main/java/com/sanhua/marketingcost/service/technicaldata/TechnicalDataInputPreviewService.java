package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Module;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.*;
import org.springframework.stereotype.Service;

/** Fixed module routing only. Each original application service owns its fields and sources. */
@Service
@lombok.extern.slf4j.Slf4j
public class TechnicalDataInputPreviewService {
  public record Current(TechnicalDataProfileApplicationService.Prepared profile,
      TechnicalDataManufacturingApplicationService.Prepared manufacturing,
      TechnicalDataPackageApplicationService.Prepared packaging,
      TechnicalDataAuxiliaryApplicationService.Prepared auxiliary,
      TechnicalDataSolderApplicationService.Prepared solder,
      TechnicalDataSalaryApplicationService.Prepared salary,
      TechnicalDataNetLossApplicationService.Prepared netLoss,List<Module> modules) {
    public Current { modules=List.copyOf(modules); }
  }
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataSharedModules owners;
  private final TechnicalDataProfileApplicationService profiles;
  private final TechnicalDataManufacturingApplicationService manufacturing;
  private final TechnicalDataPackageApplicationService packages;
  private final TechnicalDataAuxiliaryApplicationService auxiliary;
  private final TechnicalDataSolderApplicationService solder;
  private final TechnicalDataSalaryApplicationService salary;
  private final TechnicalDataNetLossApplicationService netLoss;
  private final OaMessageCodec json;
  public TechnicalDataInputPreviewService(QuoteTechnicalDataRepository repository,TechnicalDataSharedModules owners,
      TechnicalDataProfileApplicationService profiles,TechnicalDataManufacturingApplicationService manufacturing,
      TechnicalDataPackageApplicationService packages,TechnicalDataAuxiliaryApplicationService auxiliary,
      TechnicalDataSolderApplicationService solder,TechnicalDataSalaryApplicationService salary,
      TechnicalDataNetLossApplicationService netLoss,OaMessageCodec json) {
    this.repository=repository;this.owners=owners;this.profiles=profiles;this.manufacturing=manufacturing;
    this.packages=packages;this.auxiliary=auxiliary;this.solder=solder;this.salary=salary;this.netLoss=netLoss;this.json=json;
  }

  public Current inspect(TechnicalDataPreviewContext.Context scope,TechnicalDataPreviewRequest request,
      TechnicalDataActor actor) {
    TechnicalDataProfileApplicationService.Prepared profile=null;
    TechnicalDataManufacturingApplicationService.Prepared make=null;
    TechnicalDataPackageApplicationService.Prepared pack=null;
    TechnicalDataAuxiliaryApplicationService.Prepared aux=null;
    TechnicalDataSolderApplicationService.Prepared weld=null;
    TechnicalDataSalaryApplicationService.Prepared wage=null;
    TechnicalDataNetLossApplicationService.Prepared loss=null;
    var modules=new ArrayList<Module>();
    var input=request.inputs();
    if(input==null || scope.identity().productId()==null) return new Current(null,null,null,null,null,null,null,modules);
    var product=repository.findProduct(scope.identity().productId()).orElseThrow();
    var task=repository.findTask(product.getTaskId()).orElseThrow();
    for(var type:TechnicalDataModuleType.values()) {
      if(type==TechnicalDataModuleType.DRAWING_BOM || type==TechnicalDataModuleType.PRICE || !input.supplied().contains(type)) continue;
      try {
        owners.checkLocalModule(product.getId(), type.name());
        List<String> issues;Object evidence;
        switch(type) {
          case PROFILE -> { profile=profiles.previewInput(product,input.profile());issues=List.of();evidence=profile.plateMaterial() == null ? profile.fees() : profile.plateMaterial().revision(); }
          case MANUFACTURING -> { make=manufacturing.previewInput(task,product,input.manufacturing(),actor);issues=make.issues();
            evidence=List.of(make.source().fingerprint(),make.content().items().stream().map(row->row.evidence()).toList()); }
          case PACKAGE -> { pack=packages.previewInput(task,product,input.packaging());issues=pack.issues();
            evidence=TechnicalDataPackageRules.isDirectAmount(pack.content()) ? pack.content().directAmount()
                : Arrays.asList(pack.content().source(),pack.items().stream().map(row->row.getSourceSnapshotJson()).toList()); }
          case AUXILIARY -> {
            auxiliary.checkManualRequest(input.auxiliary(), actor);
            aux=auxiliary.previewInput(task,product,input.auxiliary());
            issues=aux.issues();
            evidence = aux.origins();
            if ("MANUAL".equals(input.auxiliary().getEntryMode())) {
              var amount = aux.items().getFirst().getAmount();
              var origin = aux.origins().getFirst();
              evidence = origin.furnace() == null ? amount : Arrays.asList(amount, origin.furnace());
              if (Boolean.TRUE.equals(origin.noFurnace())) evidence = List.of(amount, "NO_FURNACE");
            }
            if (input.auxiliary().getVacuumChoice() != null)
              evidence = Arrays.asList(evidence, input.auxiliary().getVacuumChoice(), input.auxiliary().getVacuumQuantity());
          }
          case SOLDER -> { weld=solder.previewInput(task,product,input.solder());issues=weld.issues();
            evidence=Arrays.asList(weld.content().reference(),weld.content().items().stream().map(row->row.evidence()).toList()); }
          case SALARY -> { salary.checkManualRequest(input.salary(),actor); wage=salary.previewInput(task,product,input.salary());issues=wage.issues();
            evidence=wage.items().stream().map(row -> row.getSourceSnapshotJson()).toList(); }
          case NET_LOSS -> { loss=netLoss.previewInput(task,product,input.netLoss());issues=loss.issues();evidence=loss.content().reference(); }
          default -> throw new IllegalStateException("未定义的当前输入模块");
        }
        modules.add(new Module(type,issues.isEmpty()?State.INPUT_COMPLETE:State.MISSING,
            issues.isEmpty()?"CURRENT_INPUT_COMPLETE":"CURRENT_INPUT_MISSING",
            issues.isEmpty()?"本轮资料已填齐，尚未保存或提交":String.join("；",issues),
            evidence==null?null:json.dataFingerprint(evidence),scope.editable().contains(type)));
      } catch(RuntimeException error) {
        if(error instanceof TechnicalDataTaskException failure && failure.code()==TechnicalDataTaskErrorCode.FORBIDDEN) throw failure;
        boolean stale=error instanceof TechnicalDataTaskException failure && Set.of(TechnicalDataTaskErrorCode.VERSION_CONFLICT,
            TechnicalDataTaskErrorCode.SHARED_MODULE_CONFLICT).contains(failure.code());
        boolean invalid=error instanceof IllegalArgumentException || error instanceof TechnicalDataTaskException failure
            && failure.code()==TechnicalDataTaskErrorCode.INVALID_REQUEST;
        if(!invalid && !stale) log.warn("temporary module input source failed: product={} module={}",product.getId(),type,error);
        modules.add(new Module(type,stale?State.WAITING:invalid?State.MISSING:State.ERROR,
            stale?"INPUT_SOURCE_CHANGED":invalid?"CURRENT_INPUT_MISSING":"INPUT_SOURCE_FAILED",
            invalid||stale?Objects.toString(error.getMessage(),"当前输入尚未核实"):"当前资料来源检查失败，请重试",
            null,scope.editable().contains(type)));
      }
    }
    return new Current(profile,make,pack,aux,weld,wage,loss,modules);
  }
}
