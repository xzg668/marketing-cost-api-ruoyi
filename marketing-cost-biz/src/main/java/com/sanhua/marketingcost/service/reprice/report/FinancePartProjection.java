package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.Row;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.CostRunPartItem;
import com.sanhua.marketingcost.entity.CostRunTraceSnapshot;
import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.stereotype.Component;

@Component
public class FinancePartProjection {
  @FunctionalInterface public interface Materials {
    Material find(String code,BomCostingRow parentRow,boolean child);
  }
  private final ObjectMapper json;
  public FinancePartProjection(ObjectMapper json) {this.json=json;}

  public List<Fact> project(List<Row> rows,List<CostRunPartItem> parts,Map<Long,BomCostingRow> boms,
      List<CostRunTraceSnapshot> traces,Materials materials,Basis basis) {
    var byId=new HashMap<Long,CostRunPartItem>();
    parts.forEach(p->byId.put(p.getId(),p));
    var evidence=new HashMap<Long,List<CostRunTraceSnapshot>>();
    traces.forEach(t->{if(t.getPartItemId()!=null) evidence.computeIfAbsent(t.getPartItemId(),k->new ArrayList<>()).add(t);});
    var facts=new ArrayList<Fact>();
    for(var row:rows) {
      if(!("PART".equals(row.kind()) || "HOUSEHOLD".equals(row.kind())) || row.partItemIds().size()!=1) continue;
      var part=byId.get(row.partItemIds().getFirst());
      if(part==null || !Objects.equals(part.getPartCode(),row.code()))
        throw new IllegalStateException("见机表部品与保存料号不符");
      var bom=part.getBomRowId()==null?null:boms.get(part.getBomRowId());
      if(bom!=null && !Objects.equals(bom.getMaterialCode(),row.code())) throw new IllegalStateException("部品与保存BOM不符");
      var category=category(row,bom);
      if(category==null) continue;
      var own=materials.find(row.code(),bom,false);
      var material=new Material(row.code(),first(row.name(),own.name()),own.model(),own.specification(),first(row.unit(),own.unit()),own.catalog());
      var children=new ArrayList<Child>();
      if(category==Category.MAKE) for(String code:children(row,evidence.getOrDefault(part.getId(),List.of()))) {
        var child=materials.find(code,bom,true);
        children.add(new Child(code,child.model(),child.catalog()));
      }
      var price=row.unitPrice()==null?null:new BigDecimal(row.unitPrice());
      facts.add(component(category,material,children,part.getId(),price,basis));
    }
    return List.copyOf(facts);
  }

  private static Category category(Row row,BomCostingRow bom) {
    String type=bom==null?null:bom.getSettlementRowType();
    if("OUTSOURCED_PROCESS_FEE".equals(type)) return Category.OUTSOURCE;
    if("BYPRODUCT_EXTRA".equals(type) || "PACKAGE_PARENT".equals(type)) return null;
    String shape=first(row.shape(),bom==null?null:bom.getShapeAttr());
    if(shape==null) return null;
    try {
      return switch(QuoteMaterialShape.fromU9(shape)) {
        case MANUFACTURE -> Category.MAKE;
        case PURCHASE -> Category.PURCHASE;
        case OUTSOURCE,VIRTUAL -> null;
      };
    } catch(IllegalArgumentException notAReportShape) {return null;}
  }

  private Set<String> children(Row row,List<CostRunTraceSnapshot> traces) {
    var result=new LinkedHashSet<String>();
    for(var line:row.manufacturing()) add(result,line.get("childMaterialNo"));
    if(!result.isEmpty()) return result;
    for(var trace:traces) {
      try {
        var snapshot=trace.getSourceSnapshotJson();
        if(snapshot!=null && !snapshot.isBlank())
          for(var child:json.readTree(snapshot).path("rollupDisplayComponents")) add(result,child.path("childMaterialCode").asText(null));
        String raw=trace.getChildrenJson();
        if("MAKE_PART".equals(trace.getSourceType()) && raw!=null && !raw.isBlank())
          for(var child:json.readTree(raw)) add(result,child.path("childMaterialNo").asText(null));
      } catch(java.io.IOException ex) {throw new IllegalStateException("制造件保存的子件关系不可读取",ex);}
    }
    return result;
  }
  private static void add(Set<String> codes,String value) {
    if(value!=null && !value.isBlank()) codes.add(value.trim());
  }
  static String first(String... options) {
    for(String value:options) if(value!=null && !value.isBlank()) return value.trim();
    return null;
  }
}
