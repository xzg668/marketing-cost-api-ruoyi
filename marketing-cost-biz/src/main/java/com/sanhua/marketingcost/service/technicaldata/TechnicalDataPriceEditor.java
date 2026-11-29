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
  private final QuoteTechnicalDataRepository repository;
  private final OaMessageCodec json;

  @Transactional(readOnly=true)
  public TechnicalDataPriceResponse get(Long productId,Long versionId,TechnicalDataActor actor) {
    var saved=application.get(productId,versionId,actor);
    if(saved.historical()) return saved;
    return application.withRequirements(saved,current(saved,actor));
  }

  @Transactional
  public void save(Long productId,TechnicalDataPriceSaveRequest request,TechnicalDataActor actor) {
    var saved=application.get(productId,null,actor);
    if(!saved.editable()) throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN,"当前价格模块未分派给本人或已送审");
    application.saveCurrent(productId,request,actor,current(saved,actor));
  }

  private TechnicalDataPriceRequirementsResponse current(TechnicalDataPriceResponse saved,TechnicalDataActor actor) {
    var product=repository.findProduct(saved.productId()).orElseThrow();
    var request=new TechnicalDataPreviewRequest(product.getAccountingMonth(),null,null,product.getId(),product.getRowVersion(),null,null);
    var checked=inspection.preview(product.getOaFormItemId(),request,actor);
    var old=saved.requirements();
    var existing=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
    old.items().forEach(row->existing.put(row.itemKey(),row));
    var rows=new LinkedHashMap<String,TechnicalDataPriceRequirement>();
    boolean complete=checked.bom().state()==TechnicalDataPreviewResponse.State.AVAILABLE;
    if(!complete)rows.putAll(existing);
    else old.items().stream().filter(row->"REVISION".equals(row.status())).forEach(row->rows.put(row.itemKey(),row));
    for(var demand:checked.demands()) {
      var input=demand.input();var previous=existing.get(demand.entryKey());
      String status=switch(demand.status()) {
        case "INPUT_COMPLETE" -> "MISSING";
        default -> demand.status();
      };
      if(previous!=null && "REVISION".equals(previous.status()))status="REVISION";
      var material=checked.bom().settlementRows().stream().filter(row->Objects.equals(row.getMaterialCode(),input.materialCode())
          && (!input.materialCode().isBlank() || Objects.equals(row.getMaterialSpec(),input.specification()))).findFirst().orElse(null);
      String name=previous!=null?previous.name():material==null?null:material.getMaterialName();
      rows.put(demand.entryKey(),new TechnicalDataPriceRequirement(demand.entryKey(),input.materialCode(),name,input.specification(),
          input.organization(),input.unit(),"CNY",
          previous==null?List.of(input.purpose().name()):previous.roles(),status,demand.unitPrice(),
          "INPUT_COMPLETE".equals(demand.status())?"本轮资料已填齐，尚未提交生效":demand.message(),
          input.materialCode().isBlank()?input.specification():null));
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
