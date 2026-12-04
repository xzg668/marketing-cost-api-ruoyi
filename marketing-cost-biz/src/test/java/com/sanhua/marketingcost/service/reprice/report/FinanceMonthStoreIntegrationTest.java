package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthContributors.Member;
import com.sanhua.marketingcost.service.reprice.report.FinanceMonthRevisions.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

@Testcontainers
class FinanceMonthStoreIntegrationTest {
  @Container static final MySQLContainer<?> mysql=new MySQLContainer<>(System.getProperty("mpp.mysql.image","mysql:8.0.36"));
  @Test void publishesOnlyTheCompleteCurrentRevisionAndReusesPersistedFactsAfterAnInterruption() {
    var ds=new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword());
    new ResourceDatabasePopulator(new ClassPathResource("db/V408__monthly_finance_report.sql")).execute(ds);
    var db=new JdbcTemplate(ds);var tx=new DataSourceTransactionManager(ds);
    var scope=new Month("COMMERCIAL","2026-12",false);
    var rev=spy(new FinanceMonthRevisions(db));var revision=new AtomicReference<>("revision-1");
    doAnswer(i->new Stamp(revision.get(),null,false)).when(rev).stamp(scope);
    var sources=mock(FinanceMonthContributors.class);var costs=mock(FinanceSavedVersionFacts.class);
    var current=new AtomicReference<List<Member>>(List.of(member(11,1),member(12,2)));
    when(sources.closed(scope.unit(),scope.month())).thenAnswer(i->current.get());
    when(sources.repriced(scope.unit(),scope.month(),false)).thenReturn(List.of());
    var prepared=new ArrayList<Long>();var changesDuringWork=new AtomicBoolean();
    when(costs.read(anyString(),anyCollection())).thenAnswer(i->{
      Collection<Long> ids=i.getArgument(1);var facts=new HashMap<Long,List<Fact>>();
      for(long id:ids) {
        prepared.add(id);
        var p=new Material("P"+id,null,null,null,"只");var c=new Material("C",null,null,null,"只");
        facts.put(id,List.of(new Fact(Category.FINISHED,p,List.of(),0,new Values(null,Map.of(),null,null,null,null),List.of()),
            component(Category.PURCHASE,c,List.of(),id,BigDecimal.valueOf(id),null)));
      }
      if(changesDuringWork.getAndSet(false)) revision.set("revision-3");
      return facts;
    });
    var cache=new FinanceVersionCache(db,tx,costs,new ObjectMapper().findAndRegisterModules());
    var store=new FinanceMonthStore(db,tx,rev,sources,cache,mock(MonthlyFirstQuoteService.class));
    assertThat(store.refresh(scope)).isTrue();var old=rev.head(scope).generation();
    assertThat(winner(db,old)).isEqualTo(11);
    assertThat(store.refresh(scope)).isFalse();
    current.set(List.of(member(11,1),member(12,2),member(13,0)));
    revision.set("revision-2");changesDuringWork.set(true);
    assertThat(store.refresh(scope)).isFalse();
    assertThat(rev.head(scope).generation()).isEqualTo(old);
    assertThat(winner(db,old)).isEqualTo(11);
    assertThat(store.refresh(scope)).isTrue();
    assertThat(prepared).containsExactly(11L,12L,13L);
    assertThat(winner(db,rev.head(scope).generation())).isEqualTo(13);
    assertThat(db.queryForObject("SELECT COUNT(*) FROM lp_fin_report_member WHERE generation=?",Integer.class,old)).isZero();
    assertThat(db.queryForObject("SELECT COUNT(*) FROM lp_fin_report_version WHERE state='READY'",Integer.class)).isEqualTo(3);
    var pinned=new org.springframework.transaction.support.TransactionTemplate(tx);
    pinned.setReadOnly(true);pinned.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
    pinned.executeWithoutResult(status->{
      var previous=rev.head(scope).generation();
      assertThat(winner(db,previous)).isEqualTo(13);
      revision.set("revision-4");current.set(List.of(member(12,2)));
      assertThat(java.util.concurrent.CompletableFuture.supplyAsync(()->store.refresh(scope)).join()).isTrue();
      assertThat(rev.head(scope).generation()).isEqualTo(previous);
      assertThat(winner(db,previous)).isEqualTo(13);
    });
    assertThat(winner(db,rev.head(scope).generation())).isEqualTo(12);
  }
  private static Member member(long id,int day) {
    return new Member(id,id,"P"+id,"OA"+id,id,LocalDateTime.parse("2026-11-03T00:00:00").plusDays(day),"CLOSED");
  }
  private static long winner(JdbcTemplate db,String gen) {
    return db.queryForObject("SELECT source_id FROM lp_fin_report_winner WHERE generation=? AND month_side='B' AND category='PURCHASE' AND material_code='C'",Long.class,gen);
  }
}
