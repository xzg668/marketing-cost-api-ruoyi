package com.sanhua.marketingcost.service.reprice.report;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.pricing.FactorPriceUnit;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceScenarios;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonInputs.Loaded;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** The finance workbook's first scenario column and actual copper cell belong to a published revision. */
@Repository
public class FinanceBaseArchive {
  record Scope(String unit,String organization,String month) {}
  record Publication(long id,Scope scope,LocalDateTime published,LocalDateTime voided,
                     String cell,String scheme,BigDecimal price,String unit) {}
  private final NamedParameterJdbcTemplate db;
  private final ObjectMapper json;
  public FinanceBaseArchive(JdbcTemplate jdbc,ObjectMapper json) {
    this.db=new NamedParameterJdbcTemplate(jdbc);this.json=json;
  }

  public Map<Long,FinanceReportRows.Basis> read(List<Loaded> inputs) {
    var scopes=new HashMap<Long,Scope>();
    var versionsByScope=new HashMap<Scope,List<Loaded>>();
    for(var input:inputs) {
      var v=input.saved().version();
      var scope=new Scope(v.getBusinessUnitType(),organization(input),v.getPricingMonth());
      if(scope.organization()!=null && scope.month()!=null) {
        scopes.put(v.getId(),scope);
        versionsByScope.computeIfAbsent(scope,k->new ArrayList<>()).add(input);
      }
    }
    if(scopes.isEmpty()) return Map.of();
    var allowed=versionsByScope.keySet();
    var params=Map.of("units",allowed.stream().map(Scope::unit).distinct().toList(),
        "orgs",allowed.stream().map(Scope::organization).distinct().toList(),
        "months",allowed.stream().map(Scope::month).distinct().toList());
    var publications=new HashMap<Scope,List<Publication>>();
    db.query("""
        WITH batches AS (
          SELECT id,business_unit_type,price_org_code,price_month,published_at,voided_at
          FROM lp_factor_upload_batch WHERE import_type='FINANCE_BASE' AND published_at IS NOT NULL
          AND business_unit_type IN (:units) AND price_org_code IN (:orgs) AND price_month IN (:months)
        ), first_columns AS (
          SELECT r.factor_upload_batch_id batch_id,MIN(r.source_column_number) col
          FROM lp_factor_row_ref r JOIN batches b ON b.id=r.factor_upload_batch_id
          WHERE r.scheme_code IS NOT NULL AND r.condition_code='GENERAL' GROUP BY r.factor_upload_batch_id
        ), copper AS (
          SELECT r.factor_upload_batch_id batch_id,r.source_cell_ref,r.scheme_code,r.price,r.unit,
                 COUNT(*) OVER(PARTITION BY r.factor_upload_batch_id) matches
          FROM first_columns f JOIN lp_factor_row_ref r ON r.factor_upload_batch_id=f.batch_id
            AND r.source_column_number=f.col AND r.condition_code='GENERAL'
          JOIN lp_factor_identity i ON i.id=r.factor_identity_id AND i.canonical_factor_key='AVG|1#CU'
        )
        SELECT b.*,c.source_cell_ref,c.scheme_code,c.price,c.unit FROM batches b
        LEFT JOIN copper c ON c.batch_id=b.id AND c.matches=1
        """,params,rs->{
      var scope=new Scope(rs.getString("business_unit_type"),rs.getString("price_org_code"),rs.getString("price_month"));
      publications.computeIfAbsent(scope,k->new ArrayList<>()).add(new Publication(rs.getLong("id"),scope,
          rs.getObject("published_at",LocalDateTime.class),rs.getObject("voided_at",LocalDateTime.class),
          rs.getString("source_cell_ref"),rs.getString("scheme_code"),rs.getBigDecimal("price"),rs.getString("unit")));
    });
    var result=new HashMap<Long,FinanceReportRows.Basis>();
    versionsByScope.forEach((scope,versions)->{
      for(var input:versions) {
        var stored=input.saved();
        var evidence=stored.snapshot()==null?List.<String>of():stored.snapshot().priceScenarios().stream()
            .map(MonthlyPriceScenarios.Pair::customerEvidenceJson).filter(Objects::nonNull).distinct().toList();
        var found=select(publications.getOrDefault(scope,List.of()),pins(scope,evidence,json),stored.version().getTrialFinishedAt());
        if(found!=null) result.put(stored.version().getId(),found);
      }
    });
    return Map.copyOf(result);
  }

  static String organization(Loaded input) {
    var quote=input.quotation();
    if(quote!=null && quote.context()!=null && quote.context().organization()!=null)
      return quote.context().organization().priceOrgCode();
    var orgs=new HashSet<String>();
    input.roots().forEach(r->{if(r.getPriceOrgCode()!=null) orgs.add(r.getPriceOrgCode());});
    if(orgs.isEmpty()) input.saved().parts().forEach(p->{if(p.getPriceOrgCode()!=null) orgs.add(p.getPriceOrgCode());});
    return orgs.size()==1?orgs.iterator().next():null;
  }

  static Set<Long> pins(Scope scope,List<String> evidence,ObjectMapper json) {
    var ids=new HashSet<Long>();
    for(String document:evidence) {
      if(document==null || document.isBlank()) continue;
      try {
        for(var context:json.readTree(document).path("customerFactorContexts")) {
          var financial=context.path("financial");var saved=financial.path("scope");
          if(scope.unit().equals(saved.path("businessUnitType").asText())
              && scope.organization().equals(saved.path("priceOrgCode").asText())
              && scope.month().equals(saved.path("priceMonth").asText()) && financial.path("batchId").canConvertToLong())
            ids.add(financial.get("batchId").longValue());
        }
      } catch(java.io.IOException ex) {throw new IllegalStateException("财务基价来源快照不可读取",ex);}
    }
    return ids;
  }

  static FinanceReportRows.Basis select(List<Publication> revisions,Set<Long> pins,LocalDateTime at) {
    if(pins.size()>1 || at==null) return null;
    var selected=revisions.stream().filter(p->pins.isEmpty()
        ? !p.published().isAfter(at) && (p.voided()==null || p.voided().isAfter(at))
        : pins.contains(p.id())).max(Comparator.comparing(Publication::published).thenComparingLong(Publication::id)).orElse(null);
    if(selected==null || selected.price()==null || selected.cell()==null) return null;
    try {
      var price=FactorPriceUnit.require(selected.unit()).convert(selected.price(),FactorPriceUnit.CNY_KG);
      return new FinanceReportRows.Basis(price,selected.id(),selected.cell(),selected.scheme());
    } catch(IllegalArgumentException invalidUnit) {return null;}
  }
}
