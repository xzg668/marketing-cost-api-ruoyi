package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Connects the original price form to the same authorized current-BOM inspection as the supplement page. */
@Service
@lombok.RequiredArgsConstructor
public class TechnicalDataPriceEditor {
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
        (task, product) -> current(product, actor, requirements.check(task, product)));
  }

  @Transactional
  public void save(Long productId,TechnicalDataPriceSaveRequest request,TechnicalDataActor actor) {
    var saved = application.read(productId, null, actor, true,
        (task, product) -> current(product, actor, requirements.check(task, product)));
    application.saveCurrent(productId,request,actor,saved.requirements());
  }

  private TechnicalDataPriceRequirementsResponse current(com.sanhua.marketingcost.entity.QuoteTechProduct product,
      TechnicalDataActor actor, TechnicalDataPriceRequirementsResponse old) {
    var request=new TechnicalDataPreviewRequest(product.getAccountingMonth(),null,null,product.getId(),product.getRowVersion(),null,null);
    var checked=inspection.preview(product.getOaFormItemId(),request,actor);
    var existing=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
    old.items().forEach(row->existing.put(row.itemKey(),row));
    var rows=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
    boolean complete=checked.bom().state()==TechnicalDataPreviewResponse.State.AVAILABLE;
    if(!complete)rows.putAll(existing);
    else old.items().stream().filter(row->"REVISION".equals(row.status())).forEach(row->rows.put(row.itemKey(),row));
    var materialNames = new HashMap<MaterialKey, String>();
    for (var row : checked.bom().settlementRows()) {
      var key = MaterialKey.of(row.getMaterialCode(), row.getMaterialSpec());
      if (!materialNames.containsKey(key)) materialNames.put(key, row.getMaterialName());
    }
    for(var demand:checked.demands()) {
      var input=demand.input();var previous=existing.get(demand.entryKey());
      String status=switch(demand.status()) {
        case "INPUT_COMPLETE" -> "MISSING";
        default -> demand.status();
      };
      if(previous!=null && "REVISION".equals(previous.status()) && !"WAIT_FINANCE_SOURCE".equals(status))status="REVISION";
      String name = previous != null ? previous.name()
          : materialNames.get(MaterialKey.of(input.materialCode(), input.specification()));
      rows.put(demand.entryKey(),new TechnicalDataPriceRequirement(demand.entryKey(),input.materialCode(),name,input.specification(),
          input.organization(),input.unit(),"CNY",
          previous==null?List.of(input.purpose().name()):previous.roles(),status,demand.unitPrice(),
          "INPUT_COMPLETE".equals(demand.status())?"本轮资料已填齐，尚未提交生效":demand.message(),
          input.materialCode().isBlank() || com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.isPriceCode(input.materialCode())
              ? input.specification() : previous == null ? null : previous.specification()));
    }
    var issues=new LinkedHashSet<String>();
    if(!complete)issues.addAll(old.issues());
    checked.issues().forEach(issues::add);
    checked.bom().issues().forEach(issue->issues.add(issue.message()));
    var items=List.copyOf(rows.values());var messages=List.copyOf(issues);
    return new TechnicalDataPriceRequirementsResponse(items,messages,
        json.canonicalHash(Arrays.asList(items,messages,checked.bom().sourceRevision())));
  }
}
