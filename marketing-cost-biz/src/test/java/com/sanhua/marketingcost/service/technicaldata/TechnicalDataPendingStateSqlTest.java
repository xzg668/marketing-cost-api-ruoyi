package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Set;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

@Tag("integration")
class TechnicalDataPendingStateSqlTest {
  @Test void twoApprovalsDoNotLockEachOthersActiveTasksWhileMarkingUnassignedQuotes() throws Exception {
    try (var db = new MySQLContainer<>("mysql:8.0.36")) {
      db.start();
      var source = new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword());
      var jdbc = new JdbcTemplate(source);
      createTables(jdbc);
      jdbc.execute("ALTER TABLE lp_quote_tech_task ADD PRIMARY KEY (oa_form_item_id)");
      jdbc.update("INSERT INTO oa_form VALUES(1,'OA-TEST','COMMERCIAL',0)");
      jdbc.update("INSERT INTO lp_quote_tech_task VALUES (1,'2026-11',1),(2,'2026-11',1)");
      for (int id = 1; id <= 3; id++) {
        jdbc.update("INSERT INTO oa_form_item(id,material_no) VALUES(?,'P1')",id);
        jdbc.update("""
            INSERT INTO lp_quote_costing_workspace(id,oa_form_item_id,period_month,business_unit_type,
              last_checked_at,technical_check_json,technical_check_fingerprint,updated_at)
            VALUES(?,?,'2026-11','COMMERCIAL',NOW(),?,'saved',NOW())
            """, id, id, """
            {"check":{"modules":[{"moduleType":"PRICE","required":true}]}}
            """);
      }
      var state = new TechnicalDataPendingState(jdbc,new ObjectMapper());
      var change = new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("P1"),Set.of());
      var tx = new TransactionTemplate(
          new DataSourceTransactionManager(source));
      tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
      var start = new CyclicBarrier(2);
      try (var pool = Executors.newFixedThreadPool(2)) {
        var jobs = IntStream.rangeClosed(1,2).mapToObj(id -> pool.submit(() ->
            tx.execute(status -> {
              jdbc.execute("SET SESSION innodb_lock_wait_timeout=4");
              jdbc.queryForObject("SELECT active_flag FROM lp_quote_tech_task WHERE oa_form_item_id=? FOR UPDATE",Integer.class,id);
              jdbc.queryForObject("SELECT id FROM lp_quote_costing_workspace WHERE id=? FOR UPDATE",Long.class,id);
              try { start.await(5,TimeUnit.SECONDS); }
              catch (Exception e) { throw new IllegalStateException(e); }
              return state.changed(change);
            }))).toList();
        for (var job : jobs) assertThat(job.get(12,TimeUnit.SECONDS)).isOne();
      }
      assertThat(jdbc.queryForList("SELECT id FROM lp_quote_costing_workspace WHERE JSON_EXTRACT(technical_check_json,'$.pending.dirty') IS NOT NULL",Long.class))
          .containsExactly(3L);
    }
  }

  @Test void marksAnEntireLargeBatchWithoutOverwritingOtherPendingFields() {
    try (var db = new MySQLContainer<>("mysql:8.0.36")) {
      db.start();
      var jdbc = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword()));
      createTables(jdbc);
      jdbc.update("INSERT INTO oa_form VALUES(1,'OA-TEST','COMMERCIAL',0)");
      jdbc.update("""
          INSERT INTO oa_form_item(id,material_no)
          WITH RECURSIVE ids(n) AS (SELECT 1 UNION ALL SELECT n+1 FROM ids WHERE n<258)
          SELECT n,IF(n=258,'OTHER','P1') FROM ids
          """);
      jdbc.update("""
          INSERT INTO lp_quote_costing_workspace(id,oa_form_item_id,period_month,business_unit_type,
            last_checked_at,technical_check_json,technical_check_fingerprint,updated_at)
          SELECT id,id,'2026-11','COMMERCIAL',NOW(),?,CONCAT('saved-',id),NOW() FROM oa_form_item
          """, """
          {"check":{"modules":[{"moduleType":"PRICE","required":true}]},"pending":{"retained":true}}
          """);
      var state = new TechnicalDataPendingState(jdbc,new ObjectMapper());
      var change = new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("P1"),Set.of());
      assertThat(state.changed(change)).isEqualTo(257);
      assertThat(jdbc.queryForObject("""
          SELECT COUNT(*) FROM lp_quote_costing_workspace WHERE id<=257
            AND technical_check_json->>'$.pending.retained'='true'
            AND technical_check_json->>'$.pending.dirty' IS NOT NULL
            AND technical_check_json->>'$.pending.nextAttemptEpoch'='0'
          """, Integer.class)).isEqualTo(257);
      assertThat(jdbc.queryForObject("""
          SELECT technical_check_json->>'$.pending.dirty' FROM lp_quote_costing_workspace WHERE id=258
          """, String.class)).isNull();
    }
  }

  @Test void marksLoadsAndCompletesOnlyMatchingPendingWork() {
    try(var db=new MySQLContainer<>("mysql:8.0.36")) {
      db.start();
      var jdbc=new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword()));
      createTables(jdbc);
      String check="""
          {"check":{"oaFormItemId":1,"accountingMonth":"2026-11","fingerprint":"saved","checkedAt":"2026-11-16T10:00:00",
            "modules":[{"moduleType":"PRICE","required":true,"reasonCode":"PRICE_SOURCE_MISSING","reason":"缺价","availability":"MISSING"}],"sharedModules":[]}}
          """;
      jdbc.update("INSERT INTO oa_form VALUES(1,'OA-TEST','COMMERCIAL',0)");
      jdbc.update("INSERT INTO oa_form_item(id,material_no) VALUES(1,'P1'),(2,'P2')");
      jdbc.update("INSERT INTO lp_quote_costing_workspace(id,oa_form_item_id,period_month,business_unit_type,last_checked_at,technical_check_json,technical_check_fingerprint,current_bom_build_batch_id,updated_at) VALUES(0,2,'2026-11','COMMERCIAL',NOW(),?,'saved',NULL,NOW())",check.replace("\"oaFormItemId\":1","\"oaFormItemId\":2").replace("PRICE_SOURCE_MISSING","PROFILE_MISSING").replace("\"PRICE\"","\"PROFILE\""));
      jdbc.update("INSERT INTO lp_quote_costing_workspace(id,oa_form_item_id,period_month,business_unit_type,last_checked_at,technical_check_json,technical_check_fingerprint,current_bom_build_batch_id,updated_at) VALUES(1,1,'2026-11','COMMERCIAL',NOW(),?,'saved',NULL,NOW())",check);
      var state=new TechnicalDataPendingState(jdbc,new ObjectMapper().findAndRegisterModules());
      assertThat(state.changed(new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("OTHER"),Set.of()))).isZero();
      assertThat(state.changed(new TechnicalDataPendingState.Change(Set.of("NET_LOSS"),"COMMERCIAL",Set.of(),Set.of()))).isZero();
      assertThat(state.changed(new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("P1"),Set.of()))).isEqualTo(1);
      var work=state.waiting(16);
      assertThat(work).as(jdbc.queryForList("SELECT technical_check_json FROM lp_quote_costing_workspace").toString()).hasSize(1);
      assertThat(state.complete(work.getFirst(),work.getFirst().original())).isTrue();
      assertThat(state.waiting(16)).isEmpty();
      for(int pass=0;pass<5;pass++) {
        assertThat(state.changed(new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("P1"),Set.of()))).isEqualTo(1);
        var next=state.waiting(100);assertThat(next).hasSize(1);
        assertThat(state.complete(next.getFirst(),next.getFirst().original())).isTrue();
      }
      var priceChange=new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("P1"),Set.of());
      state.changed(priceChange);var stale=state.waiting(16).getFirst();
      state.changed(priceChange);var latest=state.waiting(16).getFirst();
      assertThat(state.complete(stale,stale.original())).isFalse();
      state.retry(stale);assertThat(state.waiting(16)).hasSize(1);
      state.retry(latest);assertThat(state.waiting(16)).isEmpty();
      state.changed(priceChange);assertThat(state.waiting(16)).hasSize(1);
      assertThat(state.changed(new TechnicalDataPendingState.Change(Set.of("PRICE"),"HOUSEHOLD",Set.of("P1"),Set.of()))).isZero();
      var mapper=new ObjectMapper().findAndRegisterModules();
      var store=new TechnicalDataSourceCheckStore(jdbc,new com.sanhua.marketingcost.integration.oa.OaMessageCodec(mapper),mapper);
      var beforeSave=state.waiting(16).getFirst();
      store.save(1L,beforeSave.original(),java.util.Map.of("retained","yes"));
      assertThat(state.waiting(16)).singleElement().extracting(TechnicalDataPendingState.Work::token).isEqualTo(beforeSave.token());
      assertThat(state.complete(beforeSave,beforeSave.original())).isTrue();
      jdbc.update("UPDATE lp_quote_costing_workspace SET current_bom_build_batch_id='B1' WHERE id=1");
      jdbc.update("INSERT INTO lp_quote_effective_bom_node VALUES('B1','CHILD')");
      assertThat(state.changed(new TechnicalDataPendingState.Change(Set.of("PRICE"),"COMMERCIAL",Set.of("CHILD"),Set.of()))).isEqualTo(1);
      assertThat(state.waiting(16)).hasSize(1);
      jdbc.update("INSERT INTO lp_quote_tech_task VALUES(1,'2026-11',1)");
      assertThat(state.changed(priceChange)).isZero();assertThat(state.waiting(16)).isEmpty();
      assertThat(state.complete(work.getFirst(),work.getFirst().original())).isFalse();
    }
  }

  private static void createTables(JdbcTemplate jdbc) {
    jdbc.execute("CREATE TABLE oa_form_item(id BIGINT PRIMARY KEY,material_no VARCHAR(128),oa_form_id BIGINT NOT NULL DEFAULT 1,deleted TINYINT NOT NULL DEFAULT 0)");
    jdbc.execute("CREATE TABLE oa_form(id BIGINT PRIMARY KEY,oa_no VARCHAR(64),business_unit_type VARCHAR(32),deleted TINYINT NOT NULL DEFAULT 0)");
    jdbc.execute("CREATE TABLE lp_quote_tech_task(oa_form_item_id BIGINT,accounting_month VARCHAR(7),active_flag INT)");
    jdbc.execute("CREATE TABLE lp_quote_effective_bom_node(build_batch_id VARCHAR(128),material_code VARCHAR(128))");
    jdbc.execute("CREATE TABLE lp_quote_costing_workspace(id BIGINT PRIMARY KEY,oa_form_item_id BIGINT,period_month VARCHAR(7),business_unit_type VARCHAR(32),last_checked_at DATETIME,technical_check_json JSON,technical_check_fingerprint VARCHAR(64),current_bom_build_batch_id VARCHAR(128),updated_at DATETIME,oa_no VARCHAR(64) NOT NULL DEFAULT 'OA-TEST')");
  }
}
