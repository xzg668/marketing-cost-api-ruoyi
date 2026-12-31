package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Connects the original price form to the same authorized current-BOM inspection as the supplement page. */
@Service
@lombok.RequiredArgsConstructor
public class TechnicalDataPriceEditor {
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataPriceApplicationService application;
  private final TechnicalDataPricePreviewService inspection;
  private final TechnicalDataPriceRequirements requirements;

  private record MaterialKey(String code, String specification) {
    static MaterialKey of(String code, String specification) {
      return new MaterialKey(code, code != null && code.isBlank() ? specification : null);
    }
  }
  private final OaMessageCodec json;

  @Transactional(readOnly=true)
  public TechnicalDataPriceResponse get(Long productId,Long versionId,TechnicalDataActor actor) {
    return application.read(productId, versionId, actor, false,
        (task, product) -> currentRequirements(task, product, actor));
  }

  @Transactional
  public void save(Long productId,TechnicalDataPriceSaveRequest request,TechnicalDataActor actor) {
    var saved = application.read(productId, null, actor, true,
        (task, product) -> currentRequirements(task, product, actor));
    application.saveCurrent(productId,request,actor,saved.requirements());
  }

  // 调用方已核实本次任务权限。当前需求按本次用料计算，历史价格页仍只展示送审快照。
  TechnicalDataPriceRequirementsResponse currentRequirements(QuoteTechTask task, QuoteTechProduct product,
      TechnicalDataActor actor) {
    var old = requirements.check(task, product);
    if (old.items().stream().anyMatch(TechnicalDataPriceRequirement::fixedOnly)) return old;
    var modules = tasks.findModules(product.getId());
    boolean technical = TechnicalBomPriceReadiness.active(modules);
    if (TechnicalBomPriceReadiness.waiting(modules) != null) return old;
    var request=new TechnicalDataPreviewRequest(product.getAccountingMonth(),null,null,product.getId(),product.getRowVersion(),null,null);
    var checked=inspection.preview(product.getOaFormItemId(),request,actor);
    var existing=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
    old.items().forEach(row->existing.put(row.itemKey(),row));
    var rows=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
    boolean complete=checked.bom().state()==TechnicalDataPreviewResponse.State.AVAILABLE;
    if (!complete && !technical) rows.putAll(existing);
    else if (!TechnicalDataPriceRequirements.followsEditedBom(modules)) {
      old.items().stream().filter(row -> "REVISION".equals(row.status())).forEach(row -> rows.put(row.itemKey(), row));
    }
    // 完整用料按当前需求重建。仍被本轮使用的原价在下面按相同 itemKey 恢复更正状态。
    var materialNames = new HashMap<MaterialKey, String>();
    for (var row : checked.bom().settlementRows()) {
      var key = MaterialKey.of(row.getMaterialCode(), row.getMaterialSpec());
      if (!materialNames.containsKey(key)) materialNames.put(key, row.getMaterialName());
    }
    for(var demand:checked.demands()) {
      // The approved price will be bound only to this packaging use. It is not a missing PRICE entry.
      if ("PACKAGE_PRICE_ENTERED".equals(demand.reason())) continue;
      var input=demand.input();var previous=existing.get(demand.entryKey());
      String status=switch(demand.status()) {
        case "INPUT_COMPLETE" -> "MISSING";
        default -> demand.status();
      };
      if (previous != null && "REVISION".equals(previous.status())
          && !Set.of("WAIT_FINANCE_SOURCE", "WAIT_FINANCE_RATIO").contains(status)) status = "REVISION";
      String name = previous != null ? previous.name()
          : materialNames.get(MaterialKey.of(input.materialCode(), input.specification()));
      rows.put(demand.entryKey(),new TechnicalDataPriceRequirement(demand.entryKey(),input.materialCode(),name,input.specification(),
          input.organization(),input.unit(),"CNY",
          previous==null?List.of(input.purpose().name()):previous.roles(),status,demand.unitPrice(),
          previous != null && "REVISION".equals(status) && previous.roles().contains("PACKAGE") ? previous.message()
              : "INPUT_COMPLETE".equals(demand.status())?"本轮资料已填齐，尚未提交生效":demand.message(),
          input.materialCode().isBlank() || com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.isPriceCode(input.materialCode())
              ? input.specification() : previous == null ? null : previous.specification()));
    }
    var issues=new LinkedHashSet<String>();
    // 已按当前完整树生成计价行时，旧失败摘要不是本次检查依据。即使别的分支仍有问题也不要累加。
    if (!complete && !(technical && checked.bom().calculation() != null)) {
      issues.addAll(old.issues());
      // 图库缺部分下级时也能重新组出其余分支。只替换上次检查保存的失败原因，
      // 独立价格问题和已填内容仍沿用，当前仍存在的结构问题由本次预览重新加入。
      if ("GALLERY".equals(checked.bom().source()) && checked.bom().calculation() != null) {
        for (var module : modules) {
          if ("PRICE".equals(module.getModuleType())
              && "TECHNICAL_BOM_PRICE_FAILED".equals(module.getRequirementReasonCode())
              && module.getRequirementReason() != null) {
            issues.removeAll(Arrays.asList(module.getRequirementReason().split("；")));
          }
        }
      }
    }
    checked.issues().forEach(issues::add);
    checked.bom().issues().forEach(issue->issues.add(issue.message()));
    var items=List.copyOf(rows.values());var messages=List.copyOf(issues);
    return new TechnicalDataPriceRequirementsResponse(items,messages,
        json.canonicalHash(Arrays.asList(items,messages,checked.bom().sourceRevision())));
  }
}
