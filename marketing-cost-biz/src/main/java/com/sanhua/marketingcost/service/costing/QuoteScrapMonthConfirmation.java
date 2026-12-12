package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.MaterialScrapRef;
import com.sanhua.marketingcost.mapper.MaterialScrapRefMapper;
import com.sanhua.marketingcost.service.QuoteEffectiveBomApplicationService;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.MakePartNoScrapConfirmationService;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class QuoteScrapMonthConfirmation {
  public record Result(int confirmed, int u9Added, int alreadyConfirmed, List<String> unresolved) {}
  private record Relation(String parent, String material, String materialName, String version,
                          String scrap, String scrapName, String scrapUnit) {}

  private final QuoteEffectiveBomApplicationService boms;
  private final QuotePricingPeriod periods;
  private final MaterialScrapRefMapper refs;
  private final MakePartNoScrapConfirmationService noScrap;
  private final NamedParameterJdbcTemplate sql;

  public QuoteScrapMonthConfirmation(QuoteEffectiveBomApplicationService boms, QuotePricingPeriod periods,
      MaterialScrapRefMapper refs, MakePartNoScrapConfirmationService noScrap, NamedParameterJdbcTemplate sql) {
    this.boms=boms;
    this.periods=periods;
    this.refs=refs;
    this.noScrap=noScrap;
    this.sql=sql;
  }

  @Transactional
  public Result confirm(String oaNo, long item, String unit, String requestedMonth, String actor) {
    String month = periods.requireActiveMonth(requestedMonth, unit);
    var bom = boms.readPreparedBom(oaNo, item);
    if (!Objects.equals(bom.costPeriodMonth(), month) || !bom.blockIssues().isEmpty() || bom.nodes().isEmpty())
      throw new IllegalArgumentException("请先准备当前核算月的有效 BOM，再确认废料映射");
    var codes = new TreeSet<String>();
    var parentsByOrg = new TreeMap<String, Map<String, Set<String>>>();
    var purchaseChildren = new HashMap<String, Set<String>>();
    for (var node : bom.nodes()) {
      if (node.materialCode()==null || node.qtyPerTop()!=null && node.qtyPerTop().signum()<=0) continue;
      if ("PURCHASE".equals(node.effectiveMaterialShape())) codes.add(node.materialCode());
      if (node.parentNodeKey()!=null)
        purchaseChildren.computeIfAbsent(node.parentNodeKey(), k -> new HashSet<>()).add(
            "PURCHASE".equals(node.effectiveMaterialShape()) ? node.materialCode() : "");
    }
    for (var node : bom.nodes()) {
      if (!"MANUFACTURE".equals(node.effectiveMaterialShape()) || node.materialCode()==null
          || node.qtyPerTop()!=null && node.qtyPerTop().signum()<=0) continue;
      String org = node.priceOrgCode() == null ? bom.priceOrgCode() : node.priceOrgCode();
      if (org == null || org.isBlank()) continue;
      parentsByOrg.computeIfAbsent(org, k -> new TreeMap<>())
          .computeIfAbsent(node.materialCode(), k -> new TreeSet<>())
          .addAll(purchaseChildren.getOrDefault(node.nodeKey(),Set.of()));
    }
    var pricingMonth = java.time.YearMonth.parse(month);
    var today = CostPricingPeriodUtils.currentPricingDate();
    LocalDate date = pricingMonth.equals(java.time.YearMonth.from(today)) ? today : pricingMonth.atEndOfMonth();
    Map<String,List<Relation>> candidates = new TreeMap<>();
    for (var org : parentsByOrg.entrySet()) {
      var parents = org.getValue();
      for (var row : u9(org.getKey(), parents.keySet(), date)) {
        var visible = parents.get(row.parent());
        if (visible==null || !visible.isEmpty() && !visible.contains(row.material())) continue;
        codes.add(row.material());
        candidates.computeIfAbsent(row.material(), k -> new ArrayList<>()).add(row);
      }
    }
    if (codes.isEmpty()) return new Result(0,0,0,List.of());
    var scope=Map.of("unit",unit,"month",month,"codes",codes);
    // Lock the indexed material ranges before selecting whole groups to freeze. A competing
    // confirmation either observes the completed version or rolls back as one transaction.
    var locked = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
    sql.query("""
        SELECT material_code,origin,effective_month FROM lp_material_scrap_effective_ref
        WHERE business_unit_type=:unit AND material_code IN (:codes)
        ORDER BY material_code,origin,effective_month,source_slot FOR UPDATE
        """,scope,(org.springframework.jdbc.core.RowCallbackHandler) row -> {
          if (month.equals(row.getString("effective_month")) && !"CMS".equals(row.getString("origin")))
            locked.add(row.getString("material_code"));
        });
    var effective=new TreeMap<String,List<MaterialScrapRef>>(String.CASE_INSENSITIVE_ORDER);
    for(var ref:refs.forMonth(unit,month,date,codes))
      effective.computeIfAbsent(ref.getMaterialCode(),k -> new ArrayList<>()).add(ref);
    int confirmed=0, added=0, existing=0;
    var unresolved=new ArrayList<String>();
    for (String code:codes) {
      if (locked.contains(code)) { existing++; continue; }
      var mapping=effective.getOrDefault(code,List.of());
      List<Relation> relations=candidates.getOrDefault(code,List.of());
      String source;
      if (!mapping.isEmpty()) {
        source = mapping.getFirst().getSourceType();
        if (source==null || source.length()>16) source="MAPPING";
      } else {
        if (relations.isEmpty()) continue;
        // A multi-input parent cannot attribute its outputs to an individual input.
        // Use positive attribution from other sole-input occurrences of this same material.
        var byParent = new HashMap<String, Set<String>>();
        for (var relation : relations) {
          if (relation.scrap() != null) {
            byParent.computeIfAbsent(relation.parent(), k -> new HashSet<>()).add(relation.scrap());
          }
        }
        var groups = new HashSet<>(byParent.values());
        var none = noScrap.findEffective(code, month, unit);
        if (groups.size() != 1 || none != null && "ACTIVE".equals(none.getStatus())) {
          unresolved.add(code);
          continue;
        }
        var unique = new TreeMap<String, MaterialScrapRef>();
        for (var relation : relations) {
          if (relation.scrap() == null) continue;
          var ref = new MaterialScrapRef();
          ref.setMaterialCode(code);
          ref.setScrapCode(relation.scrap());
          ref.setMaterialName(relation.materialName());
          ref.setScrapName(relation.scrapName());
          ref.setScrapUnit(relation.scrapUnit());
          ref.setRatio(BigDecimal.ONE);
          ref.setBusinessUnitType(unit);
          ref.setSourceType("U9_CONFIRMED");
          unique.putIfAbsent(ref.getScrapCode(), ref);
        }
        source = "U9_CONFIRMED";
        mapping = List.copyOf(unique.values());
      }
      if ("U9_CONFIRMED".equals(source) && !effective.containsKey(code)) added++;
      for (MaterialScrapRef ref : mapping) {
        var params = new org.springframework.jdbc.core.namedparam.BeanPropertySqlParameterSource(ref);
        var values = new org.springframework.jdbc.core.namedparam.MapSqlParameterSource();
        for (String field : params.getReadablePropertyNames()) values.addValue(field,params.getValue(field));
        values.addValue("month",month).addValue("actor",actor).addValue("item",item);
        sql.update("""
            INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,business_unit_type,
                material_code,scrap_code,material_name,material_spec,material_unit,scrap_name,scrap_spec,scrap_unit,
                ratio,source_type,source_doc_no,cms_record_id,link_detail_id,cms_posting_period,cms_effective_date,
                effective_from,effective_to,approval_time,sync_time,confirmed_by,confirmed_item_id)
            VALUES (:month,'CONFIRMED',:businessUnitType,:materialCode,:scrapCode,:materialName,:materialSpec,
                :materialUnit,:scrapName,:scrapSpec,:scrapUnit,:ratio,:sourceType,:sourceDocNo,:cmsRecordId,
                :linkDetailId,:cmsPostingPeriod,:cmsEffectiveDate,:effectiveFrom,:effectiveTo,:approvalTime,
                :syncTime,:actor,:item)
            """, values);
      }
      confirmed++;
    }
    return new Result(confirmed,added,existing,List.copyOf(unresolved));
  }

  // A byproduct belongs to its manufacturing parent and BOM version. Its raw material
  // is unambiguous only for a single input. Preserve ambiguous rows as unresolved.
  private List<Relation> u9(String org, Set<String> parents, LocalDate date) {
    return sql.query("""
        WITH valid AS (
          SELECT parent_material_no,child_material_no,child_material_name,bom_version,
                 DENSE_RANK() OVER(PARTITION BY parent_material_no ORDER BY effective_from DESC,bom_version DESC) version_rank
          FROM lp_bom_u9_source
          WHERE price_org_code=:org AND parent_material_no IN (:parents)
            AND bom_purpose='主制造' AND bom_status='已核准' AND NULLIF(bom_version,'') IS NOT NULL
            AND (effective_from IS NULL OR effective_from<=:day) AND (effective_to IS NULL OR effective_to>=:day)
        ), versions AS (
          SELECT DISTINCT parent_material_no,bom_version FROM valid WHERE version_rank=1
        ), raw_lines AS (
          SELECT v.parent_material_no,v.bom_version,v.child_material_no,MAX(v.child_material_name) material_name
          FROM valid v JOIN versions s USING(parent_material_no,bom_version)
          GROUP BY v.parent_material_no,v.bom_version,v.child_material_no
        ), inputs AS (
          SELECT raw_lines.*,COUNT(*) OVER(PARTITION BY parent_material_no,bom_version) input_count FROM raw_lines
        )
        SELECT i.parent_material_no,i.child_material_no,i.material_name,i.bom_version,
               IF(i.input_count=1,b.byproduct_material_no,NULL) scrap,b.byproduct_material_name,b.unit
          FROM inputs i JOIN lp_u9_bom_byproduct_master b ON b.price_org_code=:org
           AND b.parent_material_no=i.parent_material_no AND b.version_no=i.bom_version
           AND b.bom_purpose='主制造' AND b.output_type='副产品' AND b.status='已核准'
           AND b.effective_from<=:day AND b.effective_to>=:day AND NULLIF(TRIM(b.byproduct_material_no),'') IS NOT NULL
         ORDER BY i.parent_material_no,i.child_material_no,b.byproduct_material_no
        """,Map.of("org",org,"parents",parents,"day",date),(rs,n)->new Relation(
          rs.getString(1),rs.getString(2),rs.getString(3),rs.getString(4),rs.getString(5),rs.getString(6),rs.getString(7)));
  }
}
