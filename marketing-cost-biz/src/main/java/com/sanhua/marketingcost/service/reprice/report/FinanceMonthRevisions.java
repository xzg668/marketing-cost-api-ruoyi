package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.service.reprice.MonthlyRepriceContract;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.YearMonth;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** Changes to an effective close or an eligible batch invalidate only its month and audience. */
@Repository
public class FinanceMonthRevisions {
  public record Month(String unit,String month,boolean review) {
    public Month {MonthlyRepriceContract.unit(unit);YearMonth.parse(month);}
  }
  public record Stamp(String value,Long closeId,boolean unpublished) {}
  public record Head(String generation,String stamp,Long closeId,boolean priced,boolean unpublished) {}
  private final JdbcTemplate jdbc;
  public FinanceMonthRevisions(JdbcTemplate jdbc) {this.jdbc=jdbc;}

  public List<Month> months() {
    var list=new ArrayList<Month>();
    jdbc.query("""
        SELECT business_unit_type unit,pricing_month period FROM lp_monthly_reprice_batch
        UNION SELECT 'COMMERCIAL',active_period_month FROM lp_quote_month_close WHERE active_period_month IS NOT NULL
        UNION SELECT business_unit_type,report_month FROM lp_fin_report_month ORDER BY period,unit
        """,rs->{
      String unit=rs.getString(1),month=rs.getString(2);
      if(unit!=null && month!=null) {list.add(new Month(unit,month,false));list.add(new Month(unit,month,true));}
    });
    return list;
  }

  public Stamp stamp(Month m) {
    Long close="COMMERCIAL".equals(m.unit())?jdbc.queryForObject(
        "SELECT MAX(id) FROM lp_quote_month_close WHERE active_period_month=?",Long.class,m.month()):null;
    var revisions=new StringBuilder().append(FinanceVersionCache.FORMAT).append('|').append(close);
    var pending=new boolean[1];
    jdbc.query("""
        SELECT id,result_revision,published_revision,status,confirmed_at,contract_version,success_count,failed_count
        FROM lp_monthly_reprice_batch WHERE business_unit_type=? AND pricing_month=? ORDER BY id
        """,rs->{
      var status=rs.getString("status");
      boolean publicBatch=rs.getTimestamp("confirmed_at")!=null || rs.getObject("contract_version")==null && "CONFIRMED".equals(status);
      pending[0]|=!publicBatch;
      revisions.append('|').append(rs.getLong("id")).append('/');
      if(m.review()) {
        revisions.append(status).append('/').append(rs.getObject("result_revision")).append('/')
            .append(rs.getObject("success_count")).append('/').append(rs.getObject("failed_count"));
      } else if(!publicBatch) revisions.append("UNPUBLISHED");
      if(publicBatch) revisions.append("/P/").append(rs.getObject("published_revision")).append('/').append(rs.getTimestamp("confirmed_at"));
    },m.unit(),m.month());
    try {
      var digest=MessageDigest.getInstance("SHA-256").digest(revisions.toString().getBytes(StandardCharsets.UTF_8));
      return new Stamp(HexFormat.of().formatHex(digest),close,pending[0]);
    } catch(NoSuchAlgorithmException ex) {throw new IllegalStateException(ex);}
  }

  public Head head(Month m) {
    var heads=jdbc.query("""
        SELECT active_generation,source_stamp,close_revision,has_prices,has_unpublished FROM lp_fin_report_month
        WHERE business_unit_type=? AND report_month=? AND review_mode=?
        """,(rs,row)->new Head(rs.getString(1),rs.getString(2),rs.getObject(3,Long.class),rs.getBoolean(4),rs.getBoolean(5)),
        m.unit(),m.month(),m.review());
    return heads.isEmpty()?null:heads.getFirst();
  }
}
