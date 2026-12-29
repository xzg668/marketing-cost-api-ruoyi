package com.sanhua.marketingcost.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

@Tag("integration")
class PendingDrawingRevisionIntegrationTest {
  @Test
  void onlyTheCurrentProductsUnsubmittedCorrectionDefersRecognition() {
    try (var db = new MySQLContainer<>(System.getProperty("mpp.mysql.image", "mysql:8.0.36"))) {
      db.start();
      var source = new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword());
      var sql = new JdbcTemplate(source);
      sql.execute("""
          CREATE TABLE lp_quote_bom_preparation_record(id BIGINT, electronic_source_version_id BIGINT,
            oa_form_item_id BIGINT, cost_period_month CHAR(7), active_flag INT,
            preparation_status VARCHAR(32), electronic_workflow_stage VARCHAR(32))""");
      sql.execute("""
          CREATE TABLE lp_quote_bom_supplement_version(id BIGINT, preparation_id BIGINT,
            oa_form_item_id BIGINT, period_month CHAR(7), active_flag INT, version_status VARCHAR(32),
            reused_from_version_id BIGINT)""");
      sql.execute("CREATE TABLE lp_quote_tech_task(id BIGINT, active_flag INT, task_status VARCHAR(32))");
      sql.execute("""
          CREATE TABLE lp_quote_tech_product(id BIGINT, task_id BIGINT, oa_form_item_id BIGINT,
            accounting_month CHAR(7), active_flag INT, effective_version_id BIGINT)""");
      sql.execute("""
          CREATE TABLE lp_quote_tech_module(product_id BIGINT, module_type VARCHAR(32),
            current_version_id BIGINT, requirement_reason_code VARCHAR(64), module_status VARCHAR(32))""");
      sql.update("INSERT INTO lp_quote_tech_task VALUES(1,1,'IN_PROGRESS')");
      sql.update("INSERT INTO lp_quote_tech_product VALUES(2,1,3,'2026-12',1,NULL)");
      sql.update("INSERT INTO lp_quote_tech_module VALUES(2,'MANUFACTURING',NULL,'MANUFACTURING_SOURCE_AVAILABLE','NOT_REQUIRED')");
      var config = new Configuration(new Environment("test", new JdbcTransactionFactory(), source));
      config.addMapper(BomCostingRowMapper.class);
      var sessions = new SqlSessionFactoryBuilder().build(config);
      java.util.function.BiPredicate<Long, String> pending = (item, month) -> {
        try (var session = sessions.openSession()) {
          return session.getMapper(BomCostingRowMapper.class).hasPendingDrawingRevision(item, month);
        }
      };
      assertThat(pending.test(3L, "2026-12")).isFalse();
      sql.update("UPDATE lp_quote_tech_module SET current_version_id=4,requirement_reason_code='MANUFACTURING_USAGE_CORRECTION',module_status='READY'");
      assertThat(pending.test(3L, "2026-12")).isTrue();
      assertThat(pending.test(3L, "2026-11")).isFalse();
      assertThat(pending.test(5L, "2026-12")).isFalse();
      sql.update("UPDATE lp_quote_tech_module SET requirement_reason_code='DRAWING_SUPPLY_NEEDED'");
      assertThat(pending.test(3L, "2026-12")).isFalse();
      sql.update("UPDATE lp_quote_tech_module SET requirement_reason_code='MANUFACTURING_USAGE_CORRECTION',module_status='SUBMITTED'");
      sql.update("UPDATE lp_quote_tech_product SET effective_version_id=6");
      sql.update("UPDATE lp_quote_tech_task SET task_status='SUBMITTED'");
      assertThat(pending.test(3L, "2026-12")).isFalse();
      sql.update("INSERT INTO lp_quote_bom_preparation_record VALUES(7,8,3,'2026-12',1,'NEED_TECH','E_DRAWING_COMPOSED')");
      sql.update("INSERT INTO lp_quote_bom_supplement_version VALUES(8,7,3,'2026-12',1,'DRAFT',9)");
      assertThat(pending.test(3L, "2026-12")).isTrue();
    }
  }
}
