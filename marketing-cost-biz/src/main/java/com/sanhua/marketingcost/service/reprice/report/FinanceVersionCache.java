package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.*;
import org.springframework.transaction.event.TransactionalEventListener;
import org.springframework.transaction.support.TransactionTemplate;

/** All categories of one version become readable in a single transaction. */
@Repository
public class FinanceVersionCache {
  public static final int FORMAT=1;
  private static final int READ_BLOCK=8;
  public record Key(long version,Category category,String code) {}
  private final JdbcTemplate jdbc;
  private final NamedParameterJdbcTemplate db;
  private final TransactionTemplate write;
  private final FinanceSavedVersionFacts projector;
  private final ObjectMapper json;

  public FinanceVersionCache(JdbcTemplate jdbc,PlatformTransactionManager tx,FinanceSavedVersionFacts projector,ObjectMapper json) {
    this.jdbc=jdbc;db=new NamedParameterJdbcTemplate(jdbc);write=new TransactionTemplate(tx);this.projector=projector;this.json=json;
  }

  @Transactional(propagation=Propagation.REQUIRES_NEW)
  @TransactionalEventListener
  public void ordinarySaved(OrdinaryCostSaved event) {
    jdbc.update("""
        INSERT IGNORE INTO lp_fin_report_version(version_id,format_revision,business_unit_type,state)
        SELECT id,?,business_unit_type,'QUEUED' FROM lp_quote_cost_run_version WHERE id=?
        """,FORMAT,event.versionId());
  }

  public void warmPending() {
    var grouped=new LinkedHashMap<String,List<Long>>();
    jdbc.query("""
        SELECT business_unit_type,version_id FROM lp_fin_report_version WHERE state='QUEUED' AND format_revision=?
        ORDER BY business_unit_type,version_id LIMIT 16
        """,rs->{grouped.computeIfAbsent(rs.getString(1),k->new ArrayList<>()).add(rs.getLong(2));},FORMAT);
    grouped.forEach(this::prepare);
  }

  public void prepare(String unit,Collection<Long> versions) {
    var all=versions.stream().filter(Objects::nonNull).distinct().sorted().toList();
    for(int i=0;i<all.size();i+=256) {
      var ids=all.subList(i,Math.min(all.size(),i+256));
      var done=new HashSet<>(db.queryForList("""
          SELECT version_id FROM lp_fin_report_version WHERE format_revision=:rev AND business_unit_type=:unit
            AND state IN ('READY','ISSUE') AND version_id IN (:ids)
          """,Map.of("rev",FORMAT,"ids",ids,"unit",unit),Long.class));
      var pending=ids.stream().filter(id->!done.contains(id)).toList();
      for(int j=0;j<pending.size();j+=READ_BLOCK) project(unit,pending.subList(j,Math.min(j+READ_BLOCK,pending.size())));
    }
  }

  private void project(String unit,List<Long> ids) {
    Map<Long,List<Fact>> loaded;
    try {loaded=projector.read(unit,ids);}
    catch(IllegalArgumentException | IllegalStateException invalidSavedEvidence) {
      if(ids.size()>1) {
        int half=ids.size()/2;
        project(unit,ids.subList(0,half));project(unit,ids.subList(half,ids.size()));
      } else {
        String message=Objects.toString(invalidSavedEvidence.getMessage(),"历史版本依据不可读取");
        persist(unit,ids.getFirst(),List.of(),message.substring(0,Math.min(450,message.length())));
      }
      return;
    }
    for(long id:ids) {
      var rows=loaded.get(id);
      if(rows==null || rows.stream().filter(f->f.category()==Category.FINISHED).count()!=1)
        throw new IllegalStateException("保存版本缺少唯一成品行 "+id);
      persist(unit,id,rows,null);
    }
  }

  private void persist(String unit,long version,List<Fact> projected,String issue) {
    var unique=new LinkedHashMap<Key,Fact>();
    for(var fact:projected) unique.merge(new Key(version,fact.category(),fact.material().code()),fact,
        (a,b)->a.partId()<=b.partId()?a:b);
    var values=new ArrayList<Object[]>();
    unique.forEach((key,f)->values.add(new Object[]{version,FORMAT,key.category().name(),key.code(),f.partId(),encode(f)}));
    write.executeWithoutResult(tx->{
      jdbc.update("INSERT IGNORE INTO lp_fin_report_version(version_id,format_revision,business_unit_type,state) VALUES(?,?,?,'QUEUED')",
          version,FORMAT,unit);
      var state=jdbc.queryForObject("""
          SELECT state FROM lp_fin_report_version WHERE version_id=? AND format_revision=? AND business_unit_type=? FOR UPDATE
          """,String.class,version,FORMAT,unit);
      if(!"QUEUED".equals(state)) return;
      if(!values.isEmpty()) jdbc.batchUpdate("""
          INSERT INTO lp_fin_report_fact(version_id,format_revision,category,material_code,part_id,fact_json) VALUES(?,?,?,?,?,?)
          """,values);
      jdbc.update("""
          UPDATE lp_fin_report_version SET state=?,fact_count=?,issue=?,updated_at=NOW(6)
          WHERE version_id=? AND format_revision=?
          """,issue==null?"READY":"ISSUE",values.size(),issue,version,FORMAT);
    });
  }

  public Map<Key,Fact> facts(String unit,Collection<Key> keys) {
    var ids=keys.stream().distinct().toList();var found=new HashMap<Key,Fact>();
    for(int i=0;i<ids.size();i+=256) {
      var group=ids.subList(i,Math.min(i+256,ids.size())).stream().map(k->new Object[]{k.version(),k.category().name(),k.code()}).toList();
      db.query("""
          SELECT f.version_id,f.category,f.material_code,f.fact_json FROM lp_fin_report_fact f
          JOIN lp_fin_report_version v ON v.version_id=f.version_id AND v.format_revision=f.format_revision
          WHERE f.format_revision=:rev AND v.state='READY' AND v.business_unit_type=:unit
          AND (f.version_id,f.category,f.material_code) IN (:keys)
          """,Map.of("rev",FORMAT,"keys",group,"unit",unit),rs->{
        var key=new Key(rs.getLong(1),Category.valueOf(rs.getString(2)),rs.getString(3));
        try {found.put(key,json.readValue(rs.getString(4),Fact.class));}
        catch(java.io.IOException ex) {throw new IllegalStateException("已准备的报表版本不可读取",ex);}
      });
    }
    return found;
  }

  private String encode(Fact row) {
    try {return json.writeValueAsString(row);}
    catch(java.io.IOException ex) {throw new IllegalStateException("报表行不可序列化",ex);}
  }
}
