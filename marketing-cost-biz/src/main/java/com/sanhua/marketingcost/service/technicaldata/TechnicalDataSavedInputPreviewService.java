package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Module;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.*;
import org.springframework.stereotype.Service;

/** Reads the actor's visible version and reuses each module's existing source validation. */
@Service
@lombok.RequiredArgsConstructor
@lombok.extern.slf4j.Slf4j
public class TechnicalDataSavedInputPreviewService {
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataReadPolicy reads;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataProfileApplicationService profiles;
  private final TechnicalDataManufacturingApplicationService manufacturing;
  private final TechnicalDataPackageApplicationService packaging;
  private final TechnicalDataAuxiliaryApplicationService auxiliary;
  private final TechnicalDataSolderApplicationService solder;
  private final TechnicalDataSalaryApplicationService salary;
  private final TechnicalDataNetLossApplicationService netLoss;
  private final OaMessageCodec json;

  public List<Module> inspect(TechnicalDataPreviewContext.Context scope,TechnicalDataActor actor,
      Set<TechnicalDataModuleType> needed) {
    if(scope.identity().productId()==null || needed.isEmpty()) return List.of();
    var product=repository.findProduct(scope.identity().productId()).orElseThrow();
    var result=new ArrayList<Module>();
    for(var module:tasks.findModules(product.getId())) {
      var type=TechnicalDataModuleType.valueOf(module.getModuleType());
      if(!needed.contains(type) || Set.of(TechnicalDataModuleType.DRAWING_BOM,TechnicalDataModuleType.PRICE).contains(type)) continue;
      try {
        Long id=reads.version(product,module,actor,null);
        if(id==null) {
          if(module.getCurrentVersionId()!=null) result.add(new Module(type,State.WAITING,"PRIVATE_DRAFT",
              "原办理人的资料尚未提交，请在原任务继续办理",null,false));
          continue;
        }
        var version=repository.findVersion(id).orElseThrow();
        if(!Objects.equals(version.getProductId(),product.getId())) throw new IllegalStateException("资料版本与产品不一致");
        List<String> issues;Object evidence;
        switch(type) {
          case PROFILE -> { if(version.getProductProperty()==null && !TechnicalDataSharedModules.isRequestedFeeModule(module)) continue;
            issues=profiles.validateCurrent(product,version);
            evidence=Arrays.asList(version.getProductProperty(),codec.productFees(version),codec.plateMaterial(version)); }
          case MANUFACTURING -> { if(codec.manufacturing(version)==null) continue;
            issues=manufacturing.validateCurrent(product,codec.manufacturing(version));evidence=codec.manufacturing(version); }
          case PACKAGE -> { if(codec.packaging(version)==null) continue;
            issues=packaging.validateCurrent(product,version);evidence=Arrays.asList(codec.packaging(version),repository.findPackageItems(id)); }
          case AUXILIARY -> {
            var rows=repository.findAuxItems(id);
            var power=codec.auxiliaryVacuum(version,module);
            if(rows.isEmpty() && power==null) continue;
            issues=auxiliary.validateCurrent(product,version);
            evidence=power==null ? rows : List.of(rows,power);
          }
          case SOLDER -> { if(codec.solder(version)==null) continue;
            issues=solder.validateCurrent(product,version);evidence=codec.solder(version); }
          case SALARY -> { var rows=repository.findSalaryItems(id);if(rows.isEmpty()) continue;
            issues=salary.validateCurrent(product,version);evidence=rows; }
          case NET_LOSS -> { if(codec.netLoss(version)==null) continue;
            issues=netLoss.validateCurrent(product,version);evidence=codec.netLoss(version); }
          default -> throw new IllegalStateException("未定义的已保存模块");
        }
        // 旧明细可以通过来源核对，但重新开放的板块必须保存后才能查价、冻结。
        if (issues.isEmpty() && Integer.valueOf(1).equals(module.getRequiredFlag())
            && "DRAFT".equals(version.getVersionStatus()) && Set.of("PENDING", "EDITING").contains(module.getModuleStatus())) {
          result.add(new Module(type, State.MISSING, "SAVED_INPUT_NEEDS_SAVE",
              "已保留原" + type.displayName() + "资料，请核对后保存", json.dataFingerprint(evidence), scope.editable().contains(type)));
          continue;
        }
        result.add(new Module(type,issues.isEmpty()?State.INPUT_COMPLETE:State.MISSING,
            issues.isEmpty()?"SAVED_INPUT_COMPLETE":"SAVED_INPUT_INVALID",
            issues.isEmpty()?"已有完整资料，按当前来源核对通过":String.join("；",issues),
            json.dataFingerprint(evidence),scope.editable().contains(type)));
      } catch(RuntimeException error) {
        log.warn("saved module inspection failed: product={} module={}",product.getId(),type,error);
        result.add(new Module(type,State.ERROR,"SAVED_INPUT_CHECK_FAILED","已保存资料检查失败，请重试",null,scope.editable().contains(type)));
      }
    }
    return List.copyOf(result);
  }
}
