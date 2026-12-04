package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import static com.sanhua.marketingcost.service.reprice.report.FinancePartProjection.first;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper;
import com.sanhua.marketingcost.mapper.PricePrepareItemMapper;
import com.sanhua.marketingcost.service.jjb.JjbProjection;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonInputs;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonProjection;
import java.util.*;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonSalary;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Converts a bounded group of immutable costs to finance rows. No costing or price-adoption service is called. */
@Service
@Transactional(readOnly=true)
public class FinanceSavedVersionFacts {
  private final MonthlyCostComparisonMapper versions;
  private final MonthlyCostComparisonInputs inputs;
  private final MonthlyCostComparisonProjection products;
  private final PricePrepareItemMapper preparations;
  private final FinanceBaseArchive bases;
  private final FinanceMaterialDescriptions materials;
  private final FinancePartProjection parts;
  private final JjbProjection sheet;
  public FinanceSavedVersionFacts(MonthlyCostComparisonMapper versions,MonthlyCostComparisonInputs inputs,
      MonthlyCostComparisonProjection products,PricePrepareItemMapper preparations,FinanceBaseArchive bases,
      FinanceMaterialDescriptions materials,FinancePartProjection parts,ObjectMapper json) {
    this.versions=versions;this.inputs=inputs;this.products=products;this.preparations=preparations;
    this.bases=bases;this.materials=materials;this.parts=parts;
    this.sheet=new JjbProjection(json);
  }

  public Map<Long,List<Fact>> read(String unit,Collection<Long> versionIds) {
    var ids=versionIds.stream().distinct().toList();
    if(ids.isEmpty()) return Map.of();
    if(ids.size()>64) throw new IllegalArgumentException("每次最多准备64个保存成本版本");
    var selected=versions.versions(ids);
    if(selected.size()!=ids.size()) throw new IllegalStateException("报表所选成本版本已不存在");
    var batch=inputs.load(unit,selected);
    var preparationIds=batch.stream().flatMap(i->i.saved().parts().stream())
        .map(CostRunPartItem::getPricePrepareItemId).filter(Objects::nonNull).distinct().toList();
    var prepared=new HashMap<Long,PricePrepareItem>();
    for(int start=0;start<preparationIds.size();start+=256)
      preparations.selectBatchIds(preparationIds.subList(start,Math.min(start+256,preparationIds.size())))
          .forEach(p->prepared.put(p.getId(),p));
    var rows=new HashMap<Long,List<JjbReadModel.Row>>();
    for(var i:batch) {
      var quote=i.quotation();
      var own=i.saved().parts().stream().map(CostRunPartItem::getPricePrepareItemId).filter(Objects::nonNull).distinct()
          .map(prepared::get).filter(Objects::nonNull).toList();
      var projected=sheet.project(i.saved(),quote==null?new OaForm():quote.form(),
          quote==null?new OaFormItem():quote.item(),i.traces(),own);
      rows.put(i.saved().version().getId(),projected.rows());
    }
    var catalog=materials.read(batch,rows);
    var finance=bases.read(batch);
    var result=new LinkedHashMap<Long,List<Fact>>();
    for(var i:batch) {
      var v=i.saved().version();var basis=finance.get(v.getId());var issues=new ArrayList<String>();
      if(basis==null) issues.add("缺少当月财务首档电解铜依据");
      var product=products.product(i,issues::add);
      var p=product.parent();
      var closed=catalog.headers.get(v.getId());
      var root=i.roots().stream().filter(n->Objects.equals(n.getMaterialCode(),v.getProductCode())).findFirst().orElse(null);
      var org=FinanceMaterialDescriptions.stockOrganization(i);
      var parent=catalog.supplement(new Material(p.code(),first(closed==null?null:closed.name(),p.name()),
          first(closed==null?null:closed.model(),p.model()),first(closed==null?null:closed.spec(),p.specification()),
          root==null?null:first(root.getMaterialUnit())),org,v.getTrialFinishedAt());
      var amounts=new LinkedHashMap<String,java.math.BigDecimal>();
      product.amounts().forEach((metric,amount)->{
        amounts.put(metric.name(),amount);
        if(amount==null) issues.add("历史成本缺少"+metric.label);
      });
      var salary=new MonthlyCostComparisonSalary.Evidence(product.wageSource(),product.unapproved());
      var calc=i.saved().snapshot()==null?null:i.saved().snapshot().calculation();
      if(salary.source()==null && calc!=null && (calc.technicalInput()==null || !calc.technicalInput().salaryRequired()))
        salary=MonthlyCostComparisonSalary.savedComposition(p.code(),calc.ordinaryInputs().details());
      if(salary.source()==null && amounts.get("DIRECT_LABOR")!=null) issues.add("历史成本缺少直接人工工资来源");
      var facts=new ArrayList<Fact>();
      facts.add(new Fact(Category.FINISHED,parent,List.of(),0,new Values(basis,amounts,product.productProperty(),
          salary.unapproved(),product.lossRate(),salary.source()),issues));
      facts.addAll(parts.project(rows.get(v.getId()),i.saved().parts(),i.bomRows(),i.traces(),
          (code,bom,child)->catalog.material(code,bom,child,first(bom==null?null:bom.getMaterialOrganizationCode(),org),
              v.getTrialFinishedAt()),basis));
      result.put(v.getId(),List.copyOf(facts));
    }
    return Collections.unmodifiableMap(result);
  }
}
