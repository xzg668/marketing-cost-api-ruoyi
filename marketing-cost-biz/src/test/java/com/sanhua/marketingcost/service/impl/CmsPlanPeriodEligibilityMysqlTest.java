package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean;
import com.sanhua.marketingcost.dto.CmsEffectiveSourceRefreshRequest;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveLogMapper;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.CmsPlanCostRawMapper;
import com.sanhua.marketingcost.mapper.CmsProductSubjectCostRawMapper;
import com.sanhua.marketingcost.mapper.CmsSubjectSettingRawMapper;
import com.sanhua.marketingcost.mapper.CmsWorkshopLaborRawMapper;
import com.sanhua.marketingcost.mapper.CostRunManufacturingSourceMapper;
import com.sanhua.marketingcost.service.costing.CmsCompositionReader;
import com.sanhua.marketingcost.service.costing.CmsCostCompositions;
import com.sanhua.marketingcost.service.costing.CmsShapeCostAdjustment;
import com.sanhua.marketingcost.service.technicaldata.*;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.util.Set;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

@Tag("integration")
class CmsPlanPeriodEligibilityMysqlTest {
  private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36")
      .withDatabaseName("cms_plan_period_test").withUsername("test").withPassword("test");
  private static JdbcTemplate jdbc;
  private static TransactionTemplate transaction;
  private static SqlSessionTemplate session;
  private CmsSalaryCostSourceEffectiveServiceImpl salary;
  private CmsAuxSubjectSourceEffectiveServiceImpl auxiliary;
  private CmsPlanEligibilityServiceImpl eligibility;

  @BeforeAll
  static void start() throws Exception {
    MYSQL.start();
    var source = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    jdbc = new JdbcTemplate(source);
    transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
    new ResourceDatabasePopulator(new ClassPathResource("sql/cms-default-source-sync-schema.sql"),
        new ClassPathResource("db/V410__finance_direct_wage_override.sql"),
        new ClassPathResource("db/V412__finance_direct_wage_successor_period.sql"))
        .execute(source);
    String schema = new ClassPathResource("db/V64__cms_cost_source_schema.sql")
        .getContentAsString(StandardCharsets.UTF_8);
    var ddl = Pattern.compile("CREATE TABLE IF NOT EXISTS cms_plan_cost_raw \\(.*?;", Pattern.DOTALL)
        .matcher(schema);
    assertThat(ddl.find()).isTrue();
    jdbc.execute(ddl.group());
    // Reproduce the existing ETL source-month column only in this disposable database.
    jdbc.execute("ALTER TABLE cms_plan_cost_raw ADD period VARCHAR(255) NULL");
    var configuration = new MybatisConfiguration();
    configuration.setMapUnderscoreToCamelCase(true);
    for (Class<?> mapper : List.of(CmsPlanCostRawMapper.class, CmsWorkshopLaborRawMapper.class,
        CmsProductSubjectCostRawMapper.class, CmsSubjectSettingRawMapper.class,
        CmsCostSourceEffectiveMapper.class, CmsCostSourceEffectiveLogMapper.class,
        com.sanhua.marketingcost.mapper.FinanceDirectWageMapper.class, CostRunManufacturingSourceMapper.class)) {
      configuration.addMapper(mapper);
    }
    var factory = new MybatisSqlSessionFactoryBean();
    factory.setDataSource(source);
    factory.setConfiguration(configuration);
    session = new SqlSessionTemplate(factory.getObject());
  }

  @AfterAll
  static void stop() { MYSQL.stop(); }

  @BeforeEach
  void prepare() {
    for (String table : List.of("lp_finance_direct_wage_override", "cms_plan_cost_raw", "cms_workshop_labor_raw", "cms_product_subject_cost_raw",
        "cms_subject_setting_raw", "cms_cost_source_effective", "cms_cost_source_effective_log")) {
      jdbc.update("DELETE FROM " + table);
    }
    jdbc.update("""
        INSERT INTO cms_subject_setting_raw
          (import_batch_id,first_subject_code,first_subject_name,second_subject_code,
           second_subject_name,third_subject_code,business_unit_type)
        VALUES (1,'03','工资','0399','辅助人员工资','','COMMERCIAL'),
               (1,'02','辅助材料','0201','辅助焊料类','','COMMERCIAL')
        """);
    eligibility = new CmsPlanEligibilityServiceImpl(session.getMapper(CmsPlanCostRawMapper.class));
    var effective = session.getMapper(CmsCostSourceEffectiveMapper.class);
    var logs = session.getMapper(CmsCostSourceEffectiveLogMapper.class);
    salary = new CmsSalaryCostSourceEffectiveServiceImpl(session.getMapper(CmsWorkshopLaborRawMapper.class),
        session.getMapper(CmsProductSubjectCostRawMapper.class), session.getMapper(CmsSubjectSettingRawMapper.class),
        effective, logs, eligibility);
    auxiliary = new CmsAuxSubjectSourceEffectiveServiceImpl(session.getMapper(CmsProductSubjectCostRawMapper.class),
        session.getMapper(CmsSubjectSettingRawMapper.class), effective, logs, eligibility);
  }

  @Test
  void laterApprovedDifferentWageReplacesFinanceCorrectionAndStaysThroughRepeatedSync() {
    var wages = session.getMapper(com.sanhua.marketingcost.mapper.FinanceDirectWageMapper.class);
    raw("A", "2026-10", 980);
    raw("B", "2026-10", 980);
    plan("A", "2026-10", "2026-10", "", "COMMERCIAL");
    plan("B", "2026-10", "2026-10", "", "COMMERCIAL");
    sync();
    // Existing V410 correction, made against a manually chosen October source.
    jdbc.update("UPDATE cms_cost_source_effective SET default_flag=0 WHERE parent_code='A' AND source_type='SALARY_DIRECT'");
    BigDecimal original = new BigDecimal("9.80");
    wages.addCorrection("A", 2026, "COMMERCIAL", new BigDecimal("11"), "十月错价", 1,
        original, wages.lastCmsChange("A", 2026, "COMMERCIAL", original), "tester", null);
    raw("A", "2026-11", 1200);
    raw("B", "2026-11", 1200);
    plan("A", "2026-11", "2026-11", "工时", "COMMERCIAL");
    plan("B", "2026-11", "2026-11", "", "COMMERCIAL");
    sync();
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").active()).isTrue();
    assertSource("A", "SALARY_DIRECT", "2026-10", "9.8");
    jdbc.update("UPDATE cms_plan_cost_raw SET unapproved_items='' WHERE period='2026-11'");
    jdbc.update("UPDATE cms_workshop_labor_raw SET working_cost_cent=980 WHERE period='2026-11'");
    sync();
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").amountYuan()).isEqualByComparingTo("11");
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").active()).isTrue();
    jdbc.update("UPDATE cms_workshop_labor_raw SET working_cost_cent=1200 WHERE period='2026-11'");
    sync();
    sync();
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").active()).isFalse();
    assertSource("A", "SALARY_DIRECT", "2026-11", "12");
    assertSource("B", "SALARY_DIRECT", "2026-10", "9.8");
    assertSource("A", "SALARY_INDIRECT", "2026-10", "19.6");
    assertThat(jdbc.queryForObject("SELECT adopted_period FROM lp_finance_direct_wage_override", String.class)).isEqualTo("2026-11");
    jdbc.update("UPDATE cms_workshop_labor_raw SET working_cost_cent=980 WHERE period='2026-11'");
    sync();
    assertSource("A", "SALARY_DIRECT", "2026-11", "9.8");
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").active()).isFalse();
  }

  @Test
  void correctedWageCanAdoptApprovedPlanZeroThenHonorsAnExplicitPeriodChange() {
    var wages = session.getMapper(com.sanhua.marketingcost.mapper.FinanceDirectWageMapper.class);
    raw("A", "2026-10", 980);
    plan("A", "2026-10", "2026-10", "", "COMMERCIAL");
    sync();
    var original = new BigDecimal("9.80");
    wages.addCorrection("A", 2026, "COMMERCIAL", BigDecimal.TEN, "核实后暂用", 1,
        original, wages.lastCmsChange("A", 2026, "COMMERCIAL", original), "tester", "2026-10");
    plan("A", "2026-11", "2026-11", "", "COMMERCIAL");
    jdbc.update("UPDATE cms_plan_cost_raw SET business_status='finishStatus',salary_cost=0 WHERE period='2026-11'");
    sync();
    assertSource("A", "SALARY_DIRECT", "2026-11", "0");
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").active()).isFalse();
    var manual = request("SALARY_DIRECT");
    manual.setNewPeriod("2026-10");
    transaction.execute(ignored -> salary.refreshSource(manual, "tester", "COMMERCIAL"));
    sync();
    assertSource("A", "SALARY_DIRECT", "2026-10", "9.8");
    assertThat(wages.latestCorrection("A", 2026, "COMMERCIAL").active()).isFalse();
  }

  @Test
  void skipsMissingJanuaryAndUnapprovedFebruaryThenAdoptsMarchAmountsAndRawIdentities() {
    raw("A", "2026-12", 1200);
    raw("A", "2026-03", 300);
    raw("A", "2026-01", 100);
    raw("A", "2026-02", 200);
    plan("A", "2026-02", "2026-11", "工时;辅料", "COMMERCIAL");
    plan("A", "2026-03", "2026-11", "", "COMMERCIAL");
    plan("A", "2026-12", "2026-11", null, "COMMERCIAL");
    var rawBefore = rawSnapshot();

    sync();

    assertSource("A", "SALARY_DIRECT", "2026-03", "3");
    assertSource("A", "SALARY_INDIRECT", "2026-03", "6");
    assertSource("A", "AUX_SUBJECT", "2026-03", "9");
    String rawId = jdbc.queryForObject("SELECT CAST(id AS CHAR) FROM cms_workshop_labor_raw "
        + "WHERE parent_code='A' AND period='2026-03'", String.class);
    assertThat(source("A", "SALARY_DIRECT")).containsEntry("source_row_ids", rawId);
    assertThat(rawSnapshot()).isEqualTo(rawBefore);
  }

  @Test
  void matchesPeriodEvenWhenEffectivePeriodPointsAtAnotherCandidateMonth() {
    raw("A", "2026-01", 100);
    raw("A", "2026-02", 200);
    plan("A", "2026-02", "2026-01", null, "COMMERCIAL");

    sync();

    assertSource("A", "SALARY_DIRECT", "2026-02", "2");
    assertSource("A", "SALARY_INDIRECT", "2026-02", "4");
    assertSource("A", "AUX_SUBJECT", "2026-02", "6");
  }

  @Test
  void workingHourAndAuxiliaryFlagsChooseTheirOwnFirstAllowedMonthAndKeepZeroAmounts() {
    raw("A", "2026-01", 0);
    raw("A", "2026-02", 200);
    plan("A", "2026-01", "2026-11", "工时", "COMMERCIAL");
    plan("A", "2026-02", "2026-11", "辅料", "COMMERCIAL");

    sync();

    assertSource("A", "SALARY_DIRECT", "2026-02", "2");
    assertSource("A", "SALARY_INDIRECT", "2026-01", "0");
    assertSource("A", "AUX_SUBJECT", "2026-01", "0");
  }

  @Test
  void anyUnapprovedRowInTheSameMonthBlocksThatTypeAndSearchContinues() {
    raw("A", "2026-01", 100);
    raw("A", "2026-02", 200);
    plan("A", "2026-01", "2026-11", null, "COMMERCIAL");
    plan("A", "2026-01", "2026-10", "工时", "COMMERCIAL");
    plan("A", "2026-01", "2026-09", "辅料", "COMMERCIAL");
    plan("A", "2026-02", "2026-11", null, "COMMERCIAL");

    sync();

    assertThat(jdbc.queryForList("SELECT period FROM cms_cost_source_effective", String.class))
        .hasSize(3).containsOnly("2026-02");
  }

  @Test
  void anEmptyPlanTableNeverGeneratesDefaultsOrManualSources() {
    raw("A", "2026-01", 100);
    raw("A", "2026-12", 1200);

    sync();

    assertThat(effectiveCount()).isZero();
    assertThatThrownBy(() -> transaction.execute(ignored -> salary.refreshSource(request("SALARY_DIRECT"), "tester", "COMMERCIAL")))
        .hasMessageContaining("未找到计划成本记录");
    assertThatThrownBy(() -> transaction.execute(ignored -> auxiliary.refreshSource(request("AUX_SUBJECT"), "tester", "COMMERCIAL")))
        .hasMessageContaining("未找到计划成本记录");
    assertThat(effectiveCount()).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective_log", Integer.class)).isZero();
  }

  @Test
  void allRejectedOrMissingMonthsDoNotBorrowAnotherYearOrAnEmptyPeriod() {
    raw("A", "2026-01", 100);
    raw("A", "2026-12", 1200);
    raw("A", "2027-01", 1300);
    plan("A", "2026-01", "2026-11", "工时;辅料", "COMMERCIAL");
    plan("A", null, "2026-12", null, "COMMERCIAL");
    plan("A", "2025-12", "2026-12", null, "COMMERCIAL");
    plan("A", "2027-01", "2026-12", null, "COMMERCIAL");

    sync();

    assertThat(effectiveCount()).isZero();
  }

  @Test
  void eachProductAndBusinessUnitRequiresItsOwnPlanWhileUnusedPlanMonthsCannotSupplyMoney() {
    raw("A", "2026-01", 100);
    raw("A", "2026-03", 300);
    raw("B", "2026-01", 400);
    plan("A", "2026-01", "2026-11", null, "HOUSEHOLD");
    plan("A", "2026-02", "2026-11", null, "COMMERCIAL");
    plan("A", "2026-03", "2026-11", null, "COMMERCIAL");
    plan("B", "2026-01", "2026-11", null, "COMMERCIAL");

    sync();

    assertSource("A", "SALARY_DIRECT", "2026-03", "3");
    assertSource("B", "SALARY_DIRECT", "2026-01", "4");
    assertThat(effectiveCount()).isEqualTo(6);
  }

  @Test
  void synchronizeAdvancesExistingDefaultsPreservesManualSelectionAndCancelsUnusableDefaultsOnce() {
    raw("A", "2026-01", 100);
    raw("A", "2026-02", 200);
    plan("A", "2026-01", "2026-11", null, "COMMERCIAL");
    sync();
    var indirectId = source("A", "SALARY_INDIRECT").get("id");
    transaction.execute(ignored -> salary.refreshSource(request("SALARY_DIRECT"), "tester", "COMMERCIAL"));
    var manual = source("A", "SALARY_DIRECT");
    jdbc.update("UPDATE cms_plan_cost_raw SET unapproved_items='工时;辅料'");
    plan("A", "2026-02", "2026-11", null, "COMMERCIAL");

    sync();

    assertThat(source("A", "SALARY_DIRECT")).isEqualTo(manual);
    assertSource("A", "SALARY_INDIRECT", "2026-02", "4");
    assertThat(source("A", "SALARY_INDIRECT")).containsEntry("id", indirectId);
    assertSource("A", "AUX_SUBJECT", "2026-02", "6");
    int logs = jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective_log", Integer.class);
    sync();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective_log", Integer.class)).isEqualTo(logs);

    jdbc.update("DELETE FROM cms_plan_cost_raw");
    sync();
    assertThat(effectiveCount()).isEqualTo(1);
    assertThat(source("A", "SALARY_DIRECT")).isEqualTo(manual);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective_log WHERE action_type='CANCEL'", Integer.class))
        .isEqualTo(2);
    sync();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective_log WHERE action_type='CANCEL'", Integer.class))
        .isEqualTo(2);
  }

  @Test
  void rebuildAdoptsThePreviousDecemberWhileApprovalAndManualSelectionRemainIndependent() {
    raw("A", "2026-01", 100);
    plan("A", "2026-01", "2026-01", null, "COMMERCIAL");
    sync();
    var directId = source("A", "SALARY_DIRECT").get("id");
    transaction.execute(ignored -> auxiliary.refreshSource(request("AUX_SUBJECT"), "tester", "COMMERCIAL"));
    var manual = source("A", "AUX_SUBJECT");

    raw("A", "2025-11", 1100);
    plan("A", "2025-11", "2026-01", null, "COMMERCIAL");
    raw("A", "2025-12", 1200);
    plan("A", "2025-12", "2026-01", "辅料", "COMMERCIAL");
    raw("B", "2025-12", 1300);
    plan("B", "2025-12", "2026-01", null, "HOUSEHOLD");

    sync();

    assertSource("A", "SALARY_DIRECT", "2025-12", "12");
    assertThat(source("A", "SALARY_DIRECT")).containsEntry("id", directId);
    assertSource("A", "SALARY_INDIRECT", "2026-01", "2");
    assertThat(source("A", "AUX_SUBJECT")).isEqualTo(manual);
    assertThat(effectiveCount()).isEqualTo(3);
  }

  @Test
  void followingYearUsesItsOwnPreviousDecemberAndSupportsManualPeriodChanges() {
    raw("A", "2025-12", 500);
    plan("A", "2025-12", "2026-01", null, "COMMERCIAL");
    raw("A", "2026-11", 1100);
    plan("A", "2026-11", "2026-11", null, "COMMERCIAL");
    raw("A", "2026-12", 1200);
    plan("A", "2026-12", "2027-01", "工时", "COMMERCIAL");
    raw("A", "2027-01", 100);
    plan("A", "2027-01", "2027-01", null, "COMMERCIAL");

    sync(2027);

    assertSource("A", "SALARY_DIRECT", "2027-01", "1");
    assertSource("A", "SALARY_INDIRECT", "2026-12", "24");
    assertSource("A", "AUX_SUBJECT", "2026-12", "36");
    assertThat(jdbc.queryForList("SELECT cost_year FROM cms_cost_source_effective", Integer.class))
        .containsOnly(2027);

    var request = request("SALARY_INDIRECT");
    request.setCostYear(2027);
    request.setNewPeriod("2026-12");
    transaction.execute(ignored -> salary.refreshSource(request, "tester", "COMMERCIAL"));
    assertThat(((Number) source("A", "SALARY_INDIRECT").get("default_flag")).intValue()).isZero();
    request.setNewPeriod("2026-11");
    assertThatThrownBy(() -> transaction.execute(
        ignored -> salary.refreshSource(request, "tester", "COMMERCIAL"))).hasMessageContaining("上年 12 月");
  }

  @Test
  void finishedZeroPlanWithoutLaborDetailsBecomesAnEffectiveSalaryForTheQuotedProduct() {
    String code = "TEST-ZERO-WAGE";
    var first = java.time.YearMonth.of(2025, 12);
    for (int month = 0; month < 11; month++) {
      String period = first.plusMonths(month).toString();
      plan(code, period, period, null, "COMMERCIAL");
    }
    jdbc.update("UPDATE cms_plan_cost_raw SET salary_cost=0, working_hours=0, business_status='finishStatus'");
    jdbc.update("""
        INSERT INTO cms_product_subject_cost_raw
          (import_batch_id,row_no,period,parent_code,source_row_id,second_subject_code,material_price,business_unit_type)
        VALUES (1,1,'2026-10',?,'packaging','0103',50,'COMMERCIAL')
        """, code);
    assertThat(salaryFact(code).reasonCode()).isEqualTo("SALARY_SOURCE_MISSING");
    sync();
    assertThat(salaryFact(code).reasonCode()).isEqualTo("SALARY_SOURCE_AVAILABLE");
    var scope = new CostRunManufacturingSourceMapper.Scope(2026, "COMMERCIAL", "2026-11", Set.of(code));
    var batch = session.getMapper(CostRunManufacturingSourceMapper.class)
        .selectSalarySourcesBatch(List.of(new CostRunManufacturingSourceMapper.Read(0, scope)));
    assertThat(batch).hasSize(1);
    var selected = batch.getFirst();
    assertThat(new CmsShapeCostAdjustment(jdbc).salary(selected, "COMMERCIAL", Map.of("changed", BigDecimal.ONE)))
        .isSameAs(selected);
    var item = new com.sanhua.marketingcost.dto.CostRunCostItemDto();
    item.setComposition(CmsCostCompositions.labor(List.of(selected)));
    new CmsCompositionReader(jdbc).complete(List.of(item), "COMMERCIAL");
    assertThat(item.getComposition().rows()).singleElement().satisfies(row -> {
      assertThat(row).containsEntry("sourceTable", "cms_plan_cost_raw").containsEntry("period", "2025-12");
      assertThat(new BigDecimal(row.get("amountYuan"))).isEqualByComparingTo("0");
    });
    var planPage = new CmsCostQueryServiceImpl(null, session.getMapper(CmsPlanCostRawMapper.class),
        null, null, null, null, null);
    long sourceId = Long.parseLong(selected.getSourceRowIds());
    assertThat(planPage.planSourceRow(sourceId, code, "2025-12", "COMMERCIAL").getList())
        .singleElement().satisfies(row -> assertThat(row.getSalaryCost()).isEqualByComparingTo("0"));
    assertThat(planPage.planSourceRow(sourceId, code, "2025-12", "HOUSEHOLD").getList()).isEmpty();
    assertThat(planPage.planSourceRow(sourceId, code, "2026-10", "COMMERCIAL").getList()).isEmpty();
    assertThat(item.getComposition().note()).isEmpty();
    var effective = session.getMapper(CmsCostSourceEffectiveMapper.class);
    assertThat(effective.selectSalarySources(2026, "COMMERCIAL", List.of(code))).singleElement().satisfies(row -> {
      assertThat(row.getPeriod()).isEqualTo("2025-12");
      assertThat(row.getAmountYuan()).isEqualByComparingTo("0");
      assertThat(row.getSourceTable()).isEqualTo("cms_plan_cost_raw");
      assertThat(row.getSourceRowIds()).isEqualTo(jdbc.queryForObject(
          "SELECT CAST(id AS CHAR) FROM cms_plan_cost_raw WHERE period='2025-12'", String.class));
    });
    sync();
    assertThat(effectiveCount()).isOne();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective_log", Integer.class)).isOne();
    var preview = salary.previewDirectSource(code, "2026-10", "COMMERCIAL");
    assertThat(preview.getSourceTable()).isEqualTo("cms_plan_cost_raw");
    assertThat(preview.getAmountYuan()).isEqualByComparingTo("0");
    jdbc.update("UPDATE cms_plan_cost_raw SET salary_cost=3 WHERE period='2025-12'");
    sync();
    assertThat(salaryFact(code).reasonCode()).isEqualTo("SALARY_SOURCE_MISSING");
  }

  @Test
  void zeroPlanCannotMaskMissingApprovalConflictingRowsOrRealLaborDetails() {
    for (String code : List.of("NULL","POS","OPEN","HOURS","AUX","MIX","RAW","ONLY-INDIRECT","OTHER-YEAR")) {
      String month = "OTHER-YEAR".equals(code) ? "2025-11" : "2026-01";
      plan(code, month, month, null, "COMMERCIAL");
    }
    plan("OTHER-UNIT", "2026-01", "2026-01", null, "HOUSEHOLD");
    plan("MIX", "2026-01", "2026-02", null, "COMMERCIAL");
    jdbc.update("UPDATE cms_plan_cost_raw SET salary_cost=0, business_status='finishStatus'");
    jdbc.update("UPDATE cms_plan_cost_raw SET salary_cost=NULL WHERE parent_code='NULL'");
    jdbc.update("UPDATE cms_plan_cost_raw SET salary_cost=2 WHERE parent_code='POS' OR (parent_code='MIX' AND effective_period='2026-02')");
    jdbc.update("UPDATE cms_plan_cost_raw SET business_status='draft' WHERE parent_code='OPEN'");
    jdbc.update("UPDATE cms_plan_cost_raw SET unapproved_items='工时' WHERE parent_code='HOURS'");
    jdbc.update("UPDATE cms_plan_cost_raw SET unapproved_items='辅料' WHERE parent_code='AUX'");
    for (String code : List.of("RAW","ONLY-INDIRECT")) {
      raw(code, "2026-02", 200);
      plan(code, "2026-02", "2026-02", null, "COMMERCIAL");
    }
    jdbc.update("DELETE FROM cms_workshop_labor_raw WHERE parent_code='ONLY-INDIRECT'");
    sync();
    var parents = jdbc.queryForList("SELECT parent_code FROM cms_cost_source_effective", String.class);
    assertThat(parents).containsOnly("RAW", "ONLY-INDIRECT");
    assertSource("RAW", "SALARY_DIRECT", "2026-02", "2");
    assertSource("ONLY-INDIRECT", "SALARY_INDIRECT", "2026-02", "4");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective WHERE source_table='cms_plan_cost_raw'", Integer.class)).isZero();
  }

  @Test
  void previewingMarchKeepsJanuaryUntilConfirmedAndLaterSyncPreservesEachSelectedPeriod() {
    raw("A", "2026-01", 100);
    raw("A", "2026-03", 300);
    plan("A", "2026-01", "2026-11", null, "COMMERCIAL");
    plan("A", "2026-03", "2026-11", null, "COMMERCIAL");
    sync();
    var direct = request("SALARY_DIRECT");
    direct.setNewPeriod("2026-03");
    var aux = request("AUX_SUBJECT");
    aux.setNewPeriod("2026-03");
    assertThat(salary.previewDirectSource("A", "2026-03", "COMMERCIAL").getAmountYuan()).isEqualByComparingTo("3");
    assertThat(auxiliary.previewSource(aux, "COMMERCIAL").getAmountYuan()).isEqualByComparingTo("9");
    assertSource("A", "SALARY_DIRECT", "2026-01", "1");
    assertSource("A", "AUX_SUBJECT", "2026-01", "3");
    assertThat(salaryFact("A").sourceReference()).contains("2026-01").doesNotContain("2026-03");

    transaction.execute(ignored -> salary.refreshSource(direct, "tester", "COMMERCIAL"));
    sync();
    assertSource("A", "SALARY_DIRECT", "2026-03", "3");
    assertSource("A", "SALARY_INDIRECT", "2026-01", "2");
    assertSource("A", "AUX_SUBJECT", "2026-01", "3");
    assertThat(salaryFact("A").sourceReference()).contains("2026-01", "2026-03");

    transaction.execute(ignored -> auxiliary.refreshSource(aux, "tester", "COMMERCIAL"));
    sync();
    assertSource("A", "SALARY_DIRECT", "2026-03", "3");
    assertSource("A", "SALARY_INDIRECT", "2026-01", "2");
    assertSource("A", "AUX_SUBJECT", "2026-03", "9");
  }

  @Test
  void unapprovedHoursRequireTechnicalSalaryEvenWithEffectiveIndirectWage() {
    String code = "1108900030940";
    raw(code, "2026-10", 156);
    plan(code, "2026-10", "2026-12", "工时", "COMMERCIAL");
    sync();
    assertSource(code, "SALARY_INDIRECT", "2026-10", "3.12");
    var blocked = salaryFact(code);
    assertThat(blocked.availability().name()).isEqualTo("MISSING");
    assertThat(blocked.reason()).contains("工时未审批", "2026-10", "技术补录");
    jdbc.update("UPDATE cms_plan_cost_raw SET unapproved_items='' WHERE parent_code=?", code);
    plan(code, "2026-11", "2026-12", "工时", "HOUSEHOLD");
    plan(code, "2025-11", "2026-12", "工时", "COMMERCIAL");
    // 工时刚获批时，生效来源仍只有辅助工资。要等直接人工实际进入生效表。
    assertThat(salaryFact(code).reasonCode()).isEqualTo("SALARY_SOURCE_MISSING");
    assertThat(salaryFact(code).reason()).contains("直接人工");
    sync();
    assertSource(code, "SALARY_DIRECT", "2026-10", "1.56");
    assertThat(salaryFact(code).availability().name()).isEqualTo("AVAILABLE");
  }

  private TechnicalDataSourceFact salaryFact(String code) {
    var codec = new OaMessageCodec(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
    var query = new TechnicalDataSalarySourceQuery(session.getMapper(CmsCostSourceEffectiveMapper.class), null, null, codec, eligibility);
    var check = new TechnicalDataPublicSourceCheck(org.mockito.Mockito.mock(CurrentU9BomGateway.class), query, codec,
        null, null, null, null, null, null, null, null, null, null, null,
        new TechnicalDataProductMaterialCheck(null, null, null, null, null));
    var context = new QuoteBomReadContext(1L, 2L, "OA-TEST-ZERO-WAGE", "2026-11", "COMMERCIAL",
        code, "测试产品", null, "TEST-MODEL", "210", "210", null, java.time.LocalDateTime.now());
    return check.checkDataSources(context, Set.of(TechnicalDataModuleType.SALARY)).getFirst();
  }

  private void sync() {
    sync(2026);
  }

  private void sync(int costYear) {
    transaction.executeWithoutResult(ignored -> {
      salary.synchronizeDefaultSources(costYear, "SYSTEM_CMS_SYNC", "COMMERCIAL");
      auxiliary.synchronizeDefaultSources(costYear, "SYSTEM_CMS_SYNC", "COMMERCIAL");
    });
  }

  private void raw(String parent, String period, int cents) {
    jdbc.update("""
        INSERT INTO cms_workshop_labor_raw
          (import_batch_id,row_no,period,parent_code,source_row_id,working_cost_cent,business_unit_type)
        VALUES (1,1,?,?,?,?,'COMMERCIAL')
        """, period, parent, parent + "-" + period + "-direct", cents);
    for (String subject : List.of("0399", "0201")) {
      jdbc.update("""
          INSERT INTO cms_product_subject_cost_raw
            (import_batch_id,row_no,period,parent_code,source_row_id,second_subject_code,material_price,business_unit_type)
          VALUES (1,1,?,?,?,?,?,'COMMERCIAL')
          """, period, parent, parent + "-" + period + "-" + subject, subject,
          cents * ("0399".equals(subject) ? 2 : 3));
    }
  }

  private void plan(String parent, String period, String effectivePeriod, String unapproved, String unit) {
    jdbc.update("""
        INSERT INTO cms_plan_cost_raw
          (import_batch_id,row_no,parent_code,period,effective_period,unapproved_items,business_unit_type)
        VALUES (1,1,?,?,?,?,?)
        """, parent, period, effectivePeriod, unapproved, unit);
  }

  private Map<String, Object> source(String parent, String type) {
    return jdbc.queryForMap("SELECT * FROM cms_cost_source_effective WHERE parent_code=? AND source_type=?",
        parent, type);
  }

  private void assertSource(String parent, String type, String period, String amount) {
    var row = source(parent, type);
    assertThat(row).containsEntry("period", period);
    assertThat((BigDecimal) row.get("amount_yuan")).isEqualByComparingTo(amount);
  }

  private int effectiveCount() {
    return jdbc.queryForObject("SELECT COUNT(*) FROM cms_cost_source_effective", Integer.class);
  }

  private List<List<Map<String, Object>>> rawSnapshot() {
    return List.of("cms_plan_cost_raw", "cms_workshop_labor_raw", "cms_product_subject_cost_raw",
        "cms_subject_setting_raw").stream().map(table -> jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id")).toList();
  }

  private CmsEffectiveSourceRefreshRequest request(String type) {
    var request = new CmsEffectiveSourceRefreshRequest();
    request.setCostYear(2026);
    request.setParentCode("A");
    request.setNewPeriod("2026-01");
    request.setSourceType(type);
    request.setSubjectCode("0201");
    request.setRefreshReason("test manual selection");
    return request;
  }
}
