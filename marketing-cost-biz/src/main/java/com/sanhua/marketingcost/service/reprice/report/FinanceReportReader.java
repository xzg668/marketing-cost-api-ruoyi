package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthRevisions.*;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthContributors.Member;
import com.sanhua.marketingcost.service.reprice.report.FinanceVersionCache.Key;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.*;

@Service
@Transactional(readOnly=true,isolation=Isolation.REPEATABLE_READ)
public class FinanceReportReader {
  public record Snapshot(Month baseline,Month comparison,Head before,Head after,boolean basePending,boolean targetPending) {
    public boolean ready() {return !basePending && !targetPending;}
  }
  public record Page(Category category,String baselineMonth,String comparisonMonth,boolean ready,long total,
                     int offset,int size,List<Row> rows) {}
  private record Match(String code,Member before,Member after,Member repriced) {}
  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate db;
  private final FinanceMonthRevisions revisions;
  private final FinanceVersionCache cache;

  public FinanceReportReader(JdbcTemplate jdbc,FinanceMonthRevisions revisions,FinanceVersionCache cache) {
    this.jdbc=jdbc;this.db=new NamedParameterJdbcTemplate(jdbc);this.revisions=revisions;this.cache=cache;
  }

  public Snapshot pin(Scope scope) {
    var b=new Month(scope.unit(),scope.baseline(),scope.review());var a=new Month(scope.unit(),scope.comparison(),scope.review());
    var before=revisions.head(b);var after=revisions.head(a);
    return new Snapshot(b,a,before,after,pending(b,before),pending(a,after));
  }
  private boolean pending(Month month,Head head) {
    if(head!=null && head.generation()!=null) return !head.stamp().equals(revisions.stamp(month).value());
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_monthly_reprice_batch WHERE business_unit_type=? AND pricing_month=?)
          OR (?='COMMERCIAL' AND EXISTS(SELECT 1 FROM lp_quote_month_close WHERE active_period_month=?))
        """,Boolean.class,month.unit(),month.month(),month.unit(),month.month()));
  }
  public Page page(Scope s,Category category) {
    var snapshot=pin(s);var params=params(s,category,snapshot);
    long total=db.queryForObject(FinanceReportPageSql.select(s,category,true,false),params,Long.class);
    var rows=load(s,category,snapshot,null,s.size());
    return new Page(category,s.baseline(),s.comparison(),snapshot.ready(),total,s.offset(),s.size(),rows);
  }

  /** Callers exporting several pages hold the same repeatable-read transaction and the two captured heads. */
  public List<Row> load(Scope s,Category category,Snapshot snapshot,String cursor,int limit) {
    if(!s.unit().equals(snapshot.baseline().unit()) || !s.baseline().equals(snapshot.baseline().month())
        || !s.comparison().equals(snapshot.comparison().month()) || s.review()!=snapshot.baseline().review())
      throw new IllegalArgumentException("月份或业务单元与已选报表修订不一致");
    var params=params(s,category,snapshot).addValue("cursor",cursor).addValue("size",limit);
    var matches=db.query(FinanceReportPageSql.select(s,category,false,cursor!=null),params,
        (rs,n)->new Match(rs.getString("code"),member(rs,"b"),member(rs,"a"),member(rs,"t")));
    var keys=new HashSet<Key>();
    for(var m:matches) {
      key(keys,m.before(),category,m.code());key(keys,comparison(m,category),category,m.code());
    }
    var facts=cache.facts(s.unit(),keys);
    return matches.stream().map(m->row(m,category,snapshot,facts)).toList();
  }
  private static Member comparison(Match m,Category category) {
    return category==Category.FINISHED && m.before()!=null?m.repriced():m.after();
  }
  private static Row row(Match m,Category category,Snapshot snapshot,Map<Key,Fact> facts) {
    var before=m.before();var after=comparison(m,category);
    var source=before!=null?before:after;
    String baseState=before!=null?before.state():snapshot.basePending()?"PREPARING":
        snapshot.before()!=null && snapshot.before().closeId()!=null?"ABSENT":"NOT_CALCULATED";
    String targetState=after!=null?after.state():absentTarget(snapshot,m.repriced(),category);
    var a=fact(facts,before,category,m.code());var b=fact(facts,after,category,m.code());
    if(category==Category.FINISHED)
      return finished(new FinancialReportSources.Pair(m.code(),source.oaNo(),source.itemId(),source.firstAt(),
          sMonth(snapshot,before),source.sourceId(),before==null?null:before.versionId(),after==null?null:after.versionId(),
          baseState,targetState),a,b);
    if(a==null && b==null) throw new IllegalStateException("报表物料缺少已发布的保存行");
    return compare(selected(before,a),selected(after,b),baseState,targetState);
  }
  private static String sMonth(Snapshot snapshot,Member before) {
    return before==null?snapshot.comparison().month():snapshot.baseline().month();
  }
  private static String absentTarget(Snapshot s,Member repriced,Category category) {
    if(s.targetPending()) return "PREPARING";
    if(repriced!=null && repriced.versionId()==null) return repriced.state();
    if(s.after()!=null && s.after().unpublished() && !s.comparison().review()) return "UNPUBLISHED";
    if(category!=Category.FINISHED && s.after()!=null && s.after().priced()) return "ABSENT";
    return "NOT_CALCULATED";
  }
  private static Selected selected(Member m,Fact f) {
    return f==null?null:new Selected(f,new Origin(m.versionId(),m.oaNo(),m.itemId(),m.firstAt()));
  }
  private static Fact fact(Map<Key,Fact> facts,Member m,Category c,String code) {
    return m==null || m.versionId()==null?null:facts.get(new Key(m.versionId(),c,code));
  }
  private static void key(Set<Key> keys,Member m,Category c,String code) {
    if(m!=null && m.versionId()!=null) keys.add(new Key(m.versionId(),c,code));
  }
  private static Member member(ResultSet rs,String prefix) throws SQLException {
    Long id=rs.getObject(prefix+"_source_id",Long.class);
    return id==null?null:new Member(id,rs.getObject(prefix+"_version_id",Long.class),rs.getString(prefix+"_product_code"),
        rs.getString(prefix+"_oa_no"),rs.getLong(prefix+"_item_id"),rs.getObject(prefix+"_first_at",LocalDateTime.class),
        rs.getString(prefix+"_source_state"));
  }
  private static MapSqlParameterSource params(Scope s,Category c,Snapshot snapshot) {
    return new MapSqlParameterSource().addValue("unit",s.unit()).addValue("code",s.product()).addValue("oa",s.oa())
        .addValue("item",s.item()).addValue("format",FinanceVersionCache.FORMAT).addValue("category",c.name())
        .addValue("bg",snapshot.before()==null?null:snapshot.before().generation())
        .addValue("ag",snapshot.after()==null?null:snapshot.after().generation()).addValue("offset",s.offset()).addValue("size",s.size());
  }
}
