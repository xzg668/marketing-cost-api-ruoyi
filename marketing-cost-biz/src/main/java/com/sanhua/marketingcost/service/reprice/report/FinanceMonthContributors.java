package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** All eligible finished quotations can contribute parts, including a product's second and subsequent quotations. */
@Repository
@Transactional(readOnly=true)
public class FinanceMonthContributors {
  public record Member(long sourceId,Long versionId,String product,String oaNo,long itemId,LocalDateTime firstAt,String state) {}
  private record Target(Long version,String state) {}
  private final NamedParameterJdbcTemplate db;
  public FinanceMonthContributors(JdbcTemplate jdbc) { db=new NamedParameterJdbcTemplate(jdbc); }

  private static final String FIRST_AT="""
      COALESCE((SELECT MIN(COALESCE(h.trial_finished_at,h.confirmed_at,h.created_at)) FROM lp_quote_cost_run_version h
         WHERE h.oa_form_item_id=v.oa_form_item_id AND BINARY h.oa_no=BINARY v.oa_no AND h.business_unit_type=v.business_unit_type
           AND h.pricing_month=v.pricing_month AND BINARY h.product_code=BINARY v.product_code
           AND h.status IN ('SUCCESS','HISTORY','CONFIRMED') AND h.total_cost IS NOT NULL
           AND (h.reprice_no IS NULL OR h.reprice_no='')), v.trial_finished_at,v.confirmed_at,v.created_at)
      """;
  private static final String VISIBLE="""
      JOIN oa_form_item i ON i.id=v.oa_form_item_id AND i.business_unit_type=:unit
      JOIN oa_form f ON f.id=i.oa_form_id AND f.business_unit_type=:unit AND BINARY f.oa_no=BINARY v.oa_no
      """;

  public List<Member> closed(String unit,String month) {
    var sql="""
        SELECT v.id,CASE WHEN %s THEN v.id END version_id,v.product_code,v.oa_no,v.oa_form_item_id,%s first_at
        FROM lp_quote_month_close c JOIN lp_quote_month_close_item q ON q.close_id=c.id
        JOIN lp_quote_cost_run_version v ON v.id=q.cost_version_id AND BINARY v.oa_no=BINARY q.oa_no
            AND v.oa_form_item_id=q.oa_form_item_id AND BINARY v.product_code=BINARY q.product_code
            AND v.business_unit_type=:unit AND v.pricing_month=c.period_month
        %s WHERE c.active_period_month=:month AND (v.reprice_no IS NULL OR v.reprice_no='') AND (%s) ORDER BY v.id
        """.formatted(FinancialReportSourceSql.COMPLETE,FIRST_AT,VISIBLE,QuoteVisibilityContext.formCondition("f"));
    return db.query(sql,Map.of("unit",unit,"month",month),(rs,row)->{
      var version=rs.getObject("version_id",Long.class);
      return new Member(rs.getLong("id"),version,rs.getString("product_code"),rs.getString("oa_no"),
          rs.getLong("oa_form_item_id"),rs.getObject("first_at",LocalDateTime.class),version==null?"DATA_ISSUE":"CLOSED");
    });
  }

  public List<Member> repriced(String unit,String month,boolean review) {
    var params=new MapSqlParameterSource().addValue("unit",unit).addValue("target",month).addValue("review",review);
    var query="""
        WITH captured AS (
          SELECT s.source_cost_version_id id,s.oa_form_item_id item,CONVERT(s.oa_no USING utf8mb4) COLLATE utf8mb4_bin oa
          FROM lp_monthly_reprice_batch b JOIN lp_monthly_reprice_source s ON s.batch_id=b.id
          WHERE b.scope_version=1 AND %1$s
          UNION
          SELECT CAST(%2$s AS UNSIGNED),t.oa_form_item_id,CONVERT(t.oa_no USING utf8mb4) COLLATE utf8mb4_bin
          FROM lp_monthly_reprice_batch b JOIN lp_cost_run_task t ON BINARY t.source_no=BINARY b.reprice_no
            AND t.scene='MONTHLY_REPRICE' AND t.business_unit_type=b.business_unit_type AND t.pricing_month=b.pricing_month
          WHERE b.scope_version IS NULL AND %1$s AND BINARY %2$s=BINARY CAST(CAST(%2$s AS UNSIGNED) AS CHAR)
        )
        SELECT v.id,v.product_code,v.oa_no,v.oa_form_item_id,%3$s first_at
        FROM captured cap JOIN lp_quote_cost_run_version v ON v.id=cap.id AND v.business_unit_type=:unit
          AND v.oa_form_item_id=cap.item AND BINARY v.oa_no=BINARY cap.oa
        %4$s WHERE (v.reprice_no IS NULL OR v.reprice_no='') AND (%5$s) ORDER BY v.id
        """.formatted(FinancialReportSourceSql.eligibleBatch(),FinancialReportSourceSql.LEGACY_SOURCE,FIRST_AT,
            VISIBLE,QuoteVisibilityContext.formCondition("f"));
    var origins=db.query(query,params,(rs,row)->new Member(rs.getLong("id"),null,rs.getString("product_code"),rs.getString("oa_no"),
        rs.getLong("oa_form_item_id"),rs.getObject("first_at",LocalDateTime.class),"NOT_CALCULATED"));
    var targets=new HashMap<Long,Target>();
    var ids=origins.stream().map(Member::sourceId).toList();
    for(int start=0;start<ids.size();start+=512) {
      params.addValue("ids",ids.subList(start,Math.min(start+512,ids.size())));
      db.query(FinancialReportSourceSql.targets(review),params,rs->{targets.putIfAbsent(rs.getLong("source_id"),
          new Target(rs.getObject("target_id",Long.class),rs.getString("target_state")));});
    }
    return origins.stream().map(m->{
      var t=targets.get(m.sourceId());
      return t==null?m:new Member(m.sourceId(),t.version(),m.product(),m.oaNo(),m.itemId(),m.firstAt(),t.state());
    }).toList();
  }
}
