package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinancePartProjection.first;
import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonInputs.Loaded;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** Saved BOM nodes are addressed by build and path; supplementary material descriptions retain their catalog receipt. */
@Repository
public class FinanceMaterialDescriptions {
  private final NamedParameterJdbcTemplate db;
  public FinanceMaterialDescriptions(JdbcTemplate jdbc) {db=new NamedParameterJdbcTemplate(jdbc);}

  record Path(String build,String path) {}
  record Relation(String build,String parent,String code) {}
  record Stock(String organization,String code) {}
  record Node(String key,Material material) {}
  record Header(String name,String model,String spec) {}
  static class Catalog {
    final Map<Path,Node> paths=new HashMap<>();
    final Map<Relation,Node> children=new HashMap<>();
    final Set<Relation> ambiguous=new HashSet<>();
    final Map<Stock,List<Material>> masters=new HashMap<>();
    final Map<Long,Header> headers=new HashMap<>();

    Material material(String code,BomCostingRow bound,boolean child,String org,LocalDateTime at) {
      var parent=bound==null?null:paths.get(new Path(bound.getBuildBatchId(),bound.getPath()));
      Node node=null;
      if(!child && parent!=null && code.equals(parent.material().code())) node=parent;
      if(child && parent!=null) {
        var key=new Relation(bound.getBuildBatchId(),parent.key(),code);
        if(!ambiguous.contains(key)) node=children.get(key);
      }
      var bom=!child && bound!=null && code.equals(bound.getMaterialCode())?bound:null;
      var saved=node==null?new Material(code,null,null,null,null):node.material();
      return supplement(new Material(code,first(saved.name(),bom==null?null:bom.getMaterialName()),saved.model(),
          first(saved.specification(),bom==null?null:bom.getMaterialSpec()),first(saved.unit(),bom==null?null:bom.getUnit())),org,at);
    }
    Material supplement(Material saved,String org,LocalDateTime at) {
      var records=masters.getOrDefault(new Stock(org,saved.code()),List.of());
      if(records.isEmpty()) return saved;
      // For legacy versions the U9 raw table can contain only a later import. Keep its actual date on the fact.
      var master=records.stream().filter(m->at!=null && !m.catalog().importedAt().isAfter(at)).findFirst().orElse(records.getFirst());
      boolean used=saved.name()==null && master.name()!=null || saved.model()==null && master.model()!=null
          || saved.specification()==null && master.specification()!=null || saved.unit()==null && master.unit()!=null;
      return new Material(saved.code(),first(saved.name(),master.name()),first(saved.model(),master.model()),
          first(saved.specification(),master.specification()),first(saved.unit(),master.unit()),used?master.catalog():null);
    }
  }

  Catalog read(List<Loaded> inputs,Map<Long,List<JjbReadModel.Row>> sheets) {
    var out=new Catalog();
    if(inputs.isEmpty()) return out;
    var builds=new HashSet<String>();var codes=new HashSet<String>();var orgs=new HashSet<String>();
    var ids=new ArrayList<Long>();
    for(var input:inputs) {
      var v=input.saved().version();ids.add(v.getId());codes.add(v.getProductCode());
      String rootOrg=stockOrganization(input);
      if(rootOrg!=null) orgs.add(rootOrg);
      input.bomRows().values().forEach(b->{if(b.getBuildBatchId()!=null) builds.add(b.getBuildBatchId());});
      input.saved().parts().forEach(p->{codes.add(p.getPartCode());if(p.getMaterialOrganizationCode()!=null) orgs.add(p.getMaterialOrganizationCode());});
      for(var row:sheets.getOrDefault(v.getId(),List.of())) for(var raw:row.manufacturing())
        if(raw.get("childMaterialNo")!=null) codes.add(raw.get("childMaterialNo"));
    }
    if(!builds.isEmpty()) db.query("""
        SELECT build_batch_id,node_path,node_key,parent_node_key,material_code,material_name,material_model,material_spec,material_unit
        FROM lp_quote_effective_bom_node WHERE build_batch_id IN (:builds)
        """,Map.of("builds",builds),rs->{
      String code=rs.getString("material_code");codes.add(code);
      String build=rs.getString("build_batch_id");
      var m=new Material(code,first(rs.getString("material_name")),first(rs.getString("material_model")),
          first(rs.getString("material_spec")),first(rs.getString("material_unit")));
      var node=new Node(rs.getString("node_key"),m);
      out.paths.put(new Path(build,rs.getString("node_path")),node);
      var relation=new Relation(build,rs.getString("parent_node_key"),code);
      var previous=out.children.putIfAbsent(relation,node);
      if(previous!=null && !Objects.equals(m.model(),previous.material().model())) out.ambiguous.add(relation);
    });
    codes.remove(null);
    if(!codes.isEmpty() && !orgs.isEmpty()) {
      var all=new ArrayList<>(codes);
      for(int start=0;start<all.size();start+=512) db.query("""
          SELECT id,organization_code,material_code,material_name,material_model,material_spec,unit,import_batch_id,imported_at
          FROM lp_material_master_raw WHERE organization_code IN (:orgs) AND material_code IN (:codes)
            AND imported_at IS NOT NULL ORDER BY imported_at DESC,id DESC
          """,Map.of("orgs",orgs,"codes",all.subList(start,Math.min(start+512,all.size()))),rs->{
        var receipt=new CatalogSource(rs.getLong("id"),rs.getString("import_batch_id"),rs.getObject("imported_at",LocalDateTime.class));
        var code=rs.getString("material_code");
        var m=new Material(code,first(rs.getString("material_name")),first(rs.getString("material_model")),
            first(rs.getString("material_spec")),first(rs.getString("unit")),receipt);
        out.masters.computeIfAbsent(new Stock(rs.getString("organization_code"),code),k->new ArrayList<>()).add(m);
      });
    }
    db.query("""
        SELECT i.cost_version_id,i.product_name,i.model,i.spec FROM lp_quote_month_close_item i
        JOIN lp_quote_cost_run_version v ON v.id=i.cost_version_id AND v.oa_form_item_id=i.oa_form_item_id
          AND BINARY v.oa_no=BINARY i.oa_no AND BINARY v.product_code=BINARY i.product_code
        WHERE i.cost_version_id IN (:ids) ORDER BY i.close_id DESC
        """,Map.of("ids",ids),rs->{out.headers.putIfAbsent(rs.getLong("cost_version_id"),
            new Header(first(rs.getString("product_name")),first(rs.getString("model")),first(rs.getString("spec"))));});
    return out;
  }
  static String stockOrganization(Loaded input) {
    String org=FinanceBaseArchive.organization(input);
    for(var e:MaterialOrganization.values()) if(e.getPriceOrgCode().equals(org)) return e.getCode();
    return null;
  }
}
