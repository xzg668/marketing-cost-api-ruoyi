package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.service.reprice.report.FinanceMonthContributors.Member;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthRevisions.*;
import java.util.*;
import java.util.stream.Stream;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** The active pointer advances only after all categories are present and the producing close/publication still matches. */
@Service
public class FinanceMonthStore {
  private record Sources(List<Member> closed,List<Member> repriced) {}
  private static final class Superseded extends RuntimeException {}
  private final JdbcTemplate jdbc;
  private final TransactionTemplate read,write;
  private final FinanceMonthRevisions revisions;
  private final FinanceMonthContributors contributors;
  private final FinanceVersionCache cache;
  private final MonthlyFirstQuoteService firstQuotes;

  public FinanceMonthStore(JdbcTemplate jdbc,PlatformTransactionManager tx,FinanceMonthRevisions revisions,
      FinanceMonthContributors contributors,FinanceVersionCache cache,MonthlyFirstQuoteService firstQuotes) {
    this.jdbc=jdbc;this.revisions=revisions;this.contributors=contributors;this.cache=cache;this.firstQuotes=firstQuotes;
    read=new TransactionTemplate(tx);read.setReadOnly(true);read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    write=new TransactionTemplate(tx);write.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  public boolean refresh(Month m) {
    var stamp=revisions.stamp(m);var head=revisions.head(m);
    if(head!=null && stamp.value().equals(head.stamp())) return false;
    var token=UUID.randomUUID().toString();
    jdbc.update("INSERT IGNORE INTO lp_fin_report_month(business_unit_type,report_month,review_mode) VALUES(?,?,?)",m.unit(),m.month(),m.review());
    if(jdbc.update("""
        UPDATE lp_fin_report_month SET lease_token=?,lease_until=NOW(6)+INTERVAL 5 MINUTE
        WHERE business_unit_type=? AND report_month=? AND review_mode=? AND NOT(source_stamp <=> ?)
        AND (lease_token IS NULL OR lease_until<NOW(6))
        """,token,m.unit(),m.month(),m.review(),stamp.value())==0) return false;
    try {
      if(stamp.closeId()!=null && Boolean.FALSE.equals(jdbc.queryForObject("""
          SELECT EXISTS(SELECT 1 FROM lp_monthly_first_quote WHERE business_unit_type=? AND period_month=? AND close_revision=?)
          """,Boolean.class,m.unit(),m.month(),stamp.closeId())))
        write.executeWithoutResult(tx->firstQuotes.freeze(stamp.closeId()));
      var source=read.execute(tx->new Sources(contributors.closed(m.unit(),m.month()),contributors.repriced(m.unit(),m.month(),m.review())));
      var ids=Stream.concat(source.closed().stream(),source.repriced().stream()).map(Member::versionId)
          .filter(Objects::nonNull).distinct().sorted().toList();
      for(int i=0;i<ids.size();i+=32) {
        renew(m,token);
        cache.prepare(m.unit(),ids.subList(i,Math.min(ids.size(),i+32)));
      }
      return Boolean.TRUE.equals(write.execute(tx->{
        var active=revisions.head(m);
        if(!Objects.equals(revisions.stamp(m),stamp)) throw new Superseded();
        renew(m,token);
        members(token,"C",source.closed());members(token,"R",source.repriced());
        jdbc.update("""
            UPDATE lp_fin_report_member m JOIN lp_fin_report_version v ON v.version_id=m.version_id AND v.format_revision=?
            SET m.source_state='DATA_ISSUE' WHERE m.generation=? AND v.state='ISSUE'
            """,FinanceVersionCache.FORMAT,token);
        winners(token,"B",true);
        winners(token,"A",false);
        if(!Objects.equals(revisions.stamp(m),stamp)) throw new Superseded();
        if(jdbc.update("""
            UPDATE lp_fin_report_month SET active_generation=?,source_stamp=?,close_revision=?,has_prices=?,
              has_unpublished=?,published_at=NOW(6),lease_token=NULL,lease_until=NULL
            WHERE business_unit_type=? AND report_month=? AND review_mode=? AND lease_token=?
            """,token,stamp.value(),stamp.closeId(),!ids.isEmpty(),stamp.unpublished(),m.unit(),m.month(),m.review(),token)!=1)
          throw new Superseded();
        if(active!=null && active.generation()!=null) {
          jdbc.update("DELETE FROM lp_fin_report_winner WHERE generation=?",active.generation());
          jdbc.update("DELETE FROM lp_fin_report_member WHERE generation=?",active.generation());
        }
        return true;
      }));
    } catch(Superseded newerState) { return false; }
    finally {jdbc.update("""
        UPDATE lp_fin_report_month SET lease_until=NULL,lease_token=NULL
        WHERE business_unit_type=? AND report_month=? AND review_mode=? AND lease_token=?
        """,m.unit(),m.month(),m.review(),token);}
  }

  private void renew(Month m,String token) {
    if(jdbc.update("""
        UPDATE lp_fin_report_month SET lease_until=NOW(6)+INTERVAL 5 MINUTE
        WHERE business_unit_type=? AND report_month=? AND review_mode=? AND lease_token=?
        """,m.unit(),m.month(),m.review(),token)!=1) throw new Superseded();
  }
  private void members(String gen,String role,List<Member> members) {
    if(members.isEmpty()) return;
    jdbc.batchUpdate("""
        INSERT INTO lp_fin_report_member(generation,role_code,source_id,version_id,product_code,oa_no,item_id,first_at,source_state)
        VALUES(?,?,?,?,?,?,?,?,?)
        """,members,256,(s,m)->{
      s.setString(1,gen);s.setString(2,role);s.setLong(3,m.sourceId());s.setObject(4,m.versionId());s.setString(5,m.product());
      s.setString(6,m.oaNo());s.setLong(7,m.itemId());s.setObject(8,m.firstAt());s.setString(9,m.state());
    });
  }

  private void winners(String gen,String side,boolean closeOnly) {
    String where=closeOnly?" AND m.role_code='C'":"";
    jdbc.update("""
        INSERT INTO lp_fin_report_winner(generation,month_side,category,material_code,role_code,source_id)
        SELECT ?,?,'FINISHED',product_code,role_code,source_id FROM (
          SELECT m.product_code,m.role_code,m.source_id,ROW_NUMBER() OVER(PARTITION BY m.product_code
              ORDER BY (m.role_code='C') DESC,m.first_at,m.item_id,m.source_id) pos
          FROM lp_fin_report_member m WHERE m.generation=? %s
        ) q WHERE pos=1
        """.formatted(where),gen,side,gen);
    jdbc.update("""
        INSERT INTO lp_fin_report_winner(generation,month_side,category,material_code,role_code,source_id)
        SELECT ?,?,category,material_code,role_code,source_id FROM (
          SELECT f.category,f.material_code,m.role_code,m.source_id,ROW_NUMBER() OVER(PARTITION BY f.category,f.material_code
              ORDER BY m.first_at,m.oa_no,m.item_id,m.version_id,f.part_id,m.source_id) pos
          FROM lp_fin_report_member m JOIN lp_fin_report_fact f ON f.version_id=m.version_id AND f.format_revision=?
          WHERE m.generation=? AND f.category<>'FINISHED' %s
        ) q WHERE pos=1
        """.formatted(where),gen,side,FinanceVersionCache.FORMAT,gen);
  }
}
