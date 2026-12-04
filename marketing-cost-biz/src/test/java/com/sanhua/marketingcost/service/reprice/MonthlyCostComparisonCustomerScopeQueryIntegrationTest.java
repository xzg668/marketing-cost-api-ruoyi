package com.sanhua.marketingcost.service.reprice;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonScope.Selected;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Production comparison SQL on a fresh real database; synthetic contract rows are not costing acceptance. */
@Tag("integration")
class MonthlyCostComparisonCustomerScopeQueryIntegrationTest {
  static final MySQLContainer<?> MYSQL=new MySQLContainer<>(DockerImageName.parse(System.getProperty("mpp.mysql.image","mysql:8.4")).asCompatibleSubstituteFor("mysql"))
      .withLabel("sales-cost.task",System.getProperty("mpp.mysql.task","monthly-reprice-reuse-20261105-r02")).withReuse(Boolean.getBoolean("mpp.mysql.retain")).withConfigurationOverride("monthly-pricing/mysql").withDatabaseName("comparison_query").withUsername("root").withPassword("query-only-test");
  static JdbcTemplate jdbc;static MonthlyCostComparisonMapper mapper;
  static com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper contracts;
  static com.sanhua.marketingcost.mapper.MonthlyRepriceScopeMapper scopes;
  @BeforeAll static void setup() throws Exception {
    MYSQL.start();var properties=new Properties();properties.setProperty("connectionCollation","utf8mb4_unicode_ci");
    var ds=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());ds.setConnectionProperties(properties);jdbc=new JdbcTemplate(ds);
    assertThat(jdbc.queryForObject("SELECT @@version",String.class)).startsWith(System.getProperty("mpp.mysql.expected-version","8.4"));
    jdbc.execute("CREATE TABLE oa_form(id BIGINT PRIMARY KEY,oa_no VARCHAR(64),business_unit_type VARCHAR(32),customer VARCHAR(255),expense_product_category VARCHAR(128),copper_price DECIMAL(12,3))");
    jdbc.execute("CREATE TABLE oa_form_item(id BIGINT PRIMARY KEY,oa_form_id BIGINT,business_unit_type VARCHAR(32),material_no VARCHAR(64))");
    jdbc.execute("CREATE TABLE lp_oa_form_item_extra_field(oa_form_item_id BIGINT,field_code VARCHAR(64),field_value VARCHAR(32))");
    jdbc.execute("CREATE TABLE lp_quote_tech_data_version(id BIGINT PRIMARY KEY)");jdbc.execute("CREATE TABLE lp_material_monthly_price(id BIGINT PRIMARY KEY)");
    new ResourceDatabasePopulator(new ClassPathResource("monthly-reprice/pre-v348-schema.sql"),new ClassPathResource("db/V348__monthly_reprice_1130_contract.sql"),new ClassPathResource("db/V361__monthly_reprice_reuse_contract.sql"),new ClassPathResource("db/V363__monthly_reprice_partial_publication.sql")).execute(ds);
    new ResourceDatabasePopulator(new ClassPathResource("monthly-reprice/month-close-schema.sql")).execute(ds);
    new ResourceDatabasePopulator(new ClassPathResource("db/V404__monthly_reprice_oa_line_fallback.sql")).execute(ds);
    new ResourceDatabasePopulator(new ClassPathResource("db/V406__monthly_first_quote.sql")).execute(ds);
    for(int repeat=0;repeat<2;repeat++) new ResourceDatabasePopulator(new ClassPathResource("db/V407__monthly_first_quote_target_scope.sql")).execute(ds);
    var config=new com.baomidou.mybatisplus.core.MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);config.addMapper(MonthlyCostComparisonMapper.class);
    config.addMapper(com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper.class);
    config.addMapper(com.sanhua.marketingcost.mapper.MonthlyRepriceScopeMapper.class);
    var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();factory.setConfiguration(config);factory.setDataSource(ds);
    var session=new SqlSessionTemplate(factory.getObject());
    mapper=session.getMapper(MonthlyCostComparisonMapper.class);
    contracts=session.getMapper(com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper.class);
    scopes=session.getMapper(com.sanhua.marketingcost.mapper.MonthlyRepriceScopeMapper.class);
  }
  @AfterAll static void stop(){if(!Boolean.getBoolean("mpp.mysql.retain"))MYSQL.stop();}
  @BeforeEach void clear(){
    for(var table:List.of("lp_monthly_first_quote","lp_monthly_reprice_source","lp_monthly_reprice_result","lp_monthly_reprice_compute_group","lp_quote_month_close_item","lp_quote_month_close","lp_cost_run_task","lp_cost_run_batch","lp_cost_run_part_item","lp_cost_run_cost_item","lp_quote_cost_run_version","lp_monthly_reprice_batch","oa_form_item","oa_form")) jdbc.update("DELETE FROM "+table);
  }
  static Scope scope(String unit,boolean review,int page,int size){return new Scope(unit,"2025-12","2026-03",null,null,null,review,(page-1)*size,size);}
  static long version(String unit,String oa,long item,String month,String status,String finished,String owner,boolean complete){
    jdbc.update("INSERT IGNORE INTO oa_form(id,oa_no,business_unit_type) VALUES(?,?,?)",item,oa,unit);
    jdbc.update("INSERT IGNORE INTO oa_form_item(id,oa_form_id,business_unit_type) VALUES(?,?,?)",item,item,unit);
    String run=UUID.randomUUID().toString();
    jdbc.update("INSERT INTO lp_quote_cost_run_version(cost_run_no,oa_no,oa_form_item_id,product_code,pricing_month,result_period,status,total_cost,trial_finished_at,business_unit_type,reprice_no,part_item_count,cost_item_count) VALUES(?,?,?,'00001',?,?,?,100,?,?,?,1,1)",run,oa,item,month,month,status,finished,unit,owner);
    long id=jdbc.queryForObject("SELECT id FROM lp_quote_cost_run_version WHERE cost_run_no=?",Long.class,run);
    if(complete){
      jdbc.update("INSERT INTO lp_cost_run_part_item(oa_no,product_code,cost_run_version_id,part_code,qty,amount) VALUES(?,'00001',?,'000X',1,100)",oa,id);
      jdbc.update("INSERT INTO lp_cost_run_cost_item(oa_no,product_code,cost_run_version_id,cost_code,cost_name,amount) VALUES(?,'00001',?,'TOTAL','合计',100)",oa,id);
    }
    return id;
  }
  static void owner(String no,String unit,String month,String status){
    jdbc.update("INSERT INTO lp_monthly_reprice_batch(reprice_no,pricing_month,price_as_of_time,business_unit_type,status) VALUES(?,?,NOW(),?,?)",no,month,unit,status);
  }

  static void customerMonth(String month,String oa,long item,String customer,boolean success) {
    String no="CUSTOMER-"+month;
    Long batch=jdbc.query("SELECT id FROM lp_monthly_reprice_batch WHERE reprice_no=?",rs->rs.next()?rs.getLong(1):null,no);
    if(batch==null) {
      owner(no,"COMMERCIAL",month,"CONFIRMED");
      jdbc.update("UPDATE lp_monthly_reprice_batch SET contract_version=1,go_live_month='2025-01',result_revision=1,checked_revision=1,check_status='PASSED',check_result_json='{}',checked_at=NOW(),confirmed_at=NOW(),confirmed_by='READ-FIXTURE',scope_version=1,source_count=1,unresolved_source_count=0 WHERE reprice_no=?",no);
      batch=jdbc.queryForObject("SELECT id FROM lp_monthly_reprice_batch WHERE reprice_no=?",Long.class,no);
    } else jdbc.update("UPDATE lp_monthly_reprice_batch SET source_count=source_count+1 WHERE id=?",batch);
    jdbc.update("UPDATE lp_monthly_reprice_batch SET total_count=total_count+1 WHERE id=?",batch);
    long saved=version("COMMERCIAL",oa,item,month,success?"SUCCESS":"FAILED",month+"-15 12:00:00",no,success);
    String key="OBJECT-"+item;
    jdbc.update("INSERT INTO lp_monthly_reprice_result(reprice_no,pricing_month,business_unit_type,oa_no,oa_form_item_id,product_code,calc_object_key,contract_version,source_cost_version_id,cost_run_version_id,calc_status,total_cost,reuse_batch_id,customer_identity_source,customer_identity_value,merged_source_count) VALUES(?,?,'COMMERCIAL',?,?,'00001',?,1,?,?,?, ?,?,'OA_HEADER_CUSTOMER',?,1)",
        no,month,oa,item,key,saved,success?saved:null,success?"SUCCESS":"PENDING",success?100:null,batch,customer);
    long object=jdbc.queryForObject("SELECT id FROM lp_monthly_reprice_result WHERE reprice_no=? AND calc_object_key=?",Long.class,no,key);
    jdbc.update("INSERT INTO lp_cost_run_task(batch_no,scene,source_no,calc_object_key,oa_no,oa_form_item_id,product_code,business_unit_type,pricing_month,status,cost_run_version_id,error_message) VALUES(?,'MONTHLY_REPRICE',?,?,?,?,'00001','COMMERCIAL',?,?,?,?)",
        no,no,key,oa,item,month,success?"SUCCESS":"FAILED",success?saved:null,success?null:"Missing actual material price");
    jdbc.update("INSERT INTO lp_monthly_reprice_source(batch_id,object_id,source_cost_version_id,oa_no,oa_form_item_id,source_snapshot_json) VALUES(?,?,?,?,?,'{}')",batch,object,saved,oa,item);
  }
  @Test void mixedLegacyAndReuseCollationsRemainQueryableWithoutAnySavedObjects() {
    // The production schema intentionally preserves legacy unicode_ci and exact source identities.
    assertThat(jdbc.queryForObject("SELECT @@collation_connection",String.class)).isEqualTo("utf8mb4_unicode_ci");
    assertThat(jdbc.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='lp_quote_cost_run_version' AND COLUMN_NAME='oa_no'",String.class))
        .isEqualTo("utf8mb4_unicode_ci");
    assertThat(jdbc.queryForObject("SELECT COLLATION_NAME FROM information_schema.COLUMNS WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='lp_monthly_reprice_source' AND COLUMN_NAME='oa_no'",String.class))
        .isEqualTo("utf8mb4_bin");
    for(boolean review:List.of(false,true)) {
      var empty=scope("HOUSEHOLD",review,1,20);
      assertThat(mapper.coverage(empty)).isEmpty();
      assertThat(mapper.countObjects(empty)).isZero();
      assertThat(mapper.pageSelections(empty)).isEmpty();
      var exported=new ArrayList<Selected>();
      mapper.exportSelections(empty,row->exported.add(row.getResultObject()));
      assertThat(exported).isEmpty();
      assertThat(mapper.countHistoricalSources(empty,1)).isZero();
      assertThat(mapper.historicalSources(empty,1)).isEmpty();
    }
  }
  @Test void financialComparisonKeepsTheBaselineFirstQuoteOnBothSides() {
    long september=reportFirst("2026-09","OA-SEP",240,9);
    long october=reportFirst("2026-10","OA-OCT",260,10);
    customerMonth("2026-12","OA-SEP",240,"customer-1",true);
    customerMonth("2026-12","OA-OCT",260,"customer-2",true);
    long decA=bindReportTarget("OA-SEP",240,september);
    long decB=bindReportTarget("OA-OCT",260,october);
    jdbc.update("UPDATE lp_quote_cost_run_version SET total_cost=8.900171 WHERE id=?",decA);
    jdbc.update("UPDATE lp_quote_cost_run_version SET total_cost=9.821 WHERE id=?",decB);
    var query=new com.sanhua.marketingcost.service.reprice.report.FinancialReportSources(jdbc);
    var a=query.page(new Scope("COMMERCIAL","2026-09","2026-12",null,null,null,false,0,10));
    var b=query.page(new Scope("COMMERCIAL","2026-10","2026-12",null,null,null,false,0,10));
    assertThat(a).singleElement().satisfies(row -> {
      assertThat(row.oaNo()).isEqualTo("OA-SEP");
      assertThat(row.baselineVersionId()).isEqualTo(september);
      assertThat(row.comparisonVersionId()).isEqualTo(decA);
      assertThat(row.firstQuotedAt().toLocalDate().toString()).isEqualTo("2026-09-10");
    });
    assertThat(b).singleElement().satisfies(row -> {
      assertThat(row.oaNo()).isEqualTo("OA-OCT");
      assertThat(row.baselineVersionId()).isEqualTo(october);
      assertThat(row.comparisonVersionId()).isEqualTo(decB);
      assertThat(row.firstQuotedAt().toLocalDate().toString()).isEqualTo("2026-10-10");
    });
    assertThat(query.page(new Scope("HOUSEHOLD","2026-09","2026-12",null,null,null,true,0,10))).isEmpty();
  }

  private static long reportFirst(String month,String oa,long item,long closeId) {
    long original=version("COMMERCIAL",oa,item,month,"SUCCESS",month+"-10",null,true);
    jdbc.update("INSERT INTO lp_quote_month_close(id,period_month) VALUES(?,?)",closeId,month);
    jdbc.update("INSERT INTO lp_quote_month_close_item VALUES(?,?,?,?)",closeId,item,oa,original);
    jdbc.update("""
        INSERT INTO lp_monthly_first_quote(business_unit_type,period_month,product_code,close_revision,
          first_oa_no,first_item_id,first_version_id,first_quoted_at,effective_version_id,effective_at)
        VALUES('COMMERCIAL',?,'00001',?,?,?,?,?,?,?)
        """,month,closeId,oa,item,original,month+"-10",original,month+"-10");
    return original;
  }

  @Test void nextRepriceMustGiveEachMonthlyFirstQuoteItsOwnEligibleCostInput() {
    long first=reportFirst("2026-11","QA-NOV-FIRST",8101,11);
    long later=version("COMMERCIAL","QA-NOV-LATER",8102,"2026-11","SUCCESS","2026-11-25",null,true);
    jdbc.update("INSERT INTO lp_quote_month_close_item VALUES(11,8102,'QA-NOV-LATER',?)",later);
    jdbc.update("UPDATE oa_form_item SET material_no='00001' WHERE id IN (8101,8102)");
    jdbc.update("UPDATE oa_form SET customer='同一验收客户',expense_product_category=IF(id=8101,'类别A','类别B'),copper_price=IF(id=8101,90000,120000)");
    jdbc.update("""
        INSERT INTO lp_cost_run_cost_item(oa_no,product_code,cost_run_version_id,cost_code,cost_name,rate,amount)
        VALUES('QA-NOV-FIRST','00001',?,'SALES_EXP','营业费用',0.25,25),
        ('QA-NOV-LATER','00001',?,'SALES_EXP','营业费用',0.07,7)
        """,first,later);
    jdbc.update("UPDATE lp_quote_cost_run_version SET cost_item_count=2 WHERE id IN (?,?)",first,later);
    var tx=new org.springframework.transaction.support.TransactionTemplate(
        new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
    tx.executeWithoutResult(status -> {
      contracts.reserve("QA-DEC","COMMERCIAL","2026-12","2026-09","fixture");
      var batch=contracts.month("COMMERCIAL","2026-12");
      var sources=contracts.cumulativeSources("COMMERCIAL",java.time.LocalDateTime.parse("2026-09-01T00:00"),
          java.time.LocalDateTime.parse("2027-01-01T00:00"));
      assertThat(sources).extracting(com.sanhua.marketingcost.entity.QuoteCostRunVersion::getId)
          .containsExactlyInAnyOrder(first,later);
      contracts.queue("QA-DEC","COMMERCIAL","2026-12","fixture",0);
      new MonthlyRepriceScopeRegistration(scopes,contracts,
          new com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver(null,null),
          new com.fasterxml.jackson.databind.ObjectMapper()).register(batch,sources);
    });
    var sources=jdbc.queryForList("SELECT oa_no FROM lp_monthly_reprice_source ORDER BY oa_no",String.class);
    assertThat(sources).containsExactly("QA-NOV-FIRST","QA-NOV-LATER");
    var tasks=jdbc.queryForList("""
        SELECT CONCAT(oa_no,'/',oa_form_item_id,'/',JSON_UNQUOTE(JSON_EXTRACT(request_snapshot_json,'$.sourceCostVersionId')))
        FROM lp_cost_run_task WHERE batch_no='QA-DEC' ORDER BY oa_no
        """,String.class);
    assertThat(tasks).as("首报营业费率 25%%，后单 7%%，实际登记的核算来源 %s",tasks)
        .containsExactly("QA-NOV-FIRST/8101/"+first,"QA-NOV-LATER/8102/"+later);
  }

  @Test void repeatedOaLineInTwoClosedMonthsKeepsBothEffectiveSourceVersions() {
    long september=reportFirst("2026-09","SAME-OA",8201,9);
    long october=reportFirst("2026-10","SAME-OA",8201,10);
    jdbc.update("UPDATE oa_form_item SET material_no='00001' WHERE id=8201");
    var tx=new org.springframework.transaction.support.TransactionTemplate(
        new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
    tx.executeWithoutResult(status -> {
      contracts.reserve("QA-DEC","COMMERCIAL","2026-12","2026-09","fixture");
      contracts.queue("QA-DEC","COMMERCIAL","2026-12","fixture",0);
      var batch=contracts.month("COMMERCIAL","2026-12");
      var ordinary=contracts.cumulativeSources("COMMERCIAL",java.time.LocalDateTime.parse("2026-09-01T00:00"),
          java.time.LocalDateTime.parse("2027-01-01T00:00"));
      assertThat(ordinary).extracting(com.sanhua.marketingcost.entity.QuoteCostRunVersion::getId).containsExactly(october);
      new MonthlyRepriceScopeRegistration(scopes,contracts,
          new com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver(null,null),
          new com.fasterxml.jackson.databind.ObjectMapper()).register(batch,ordinary);
    });
    var binds=jdbc.queryForList("""
        SELECT s.source_cost_version_id FROM lp_monthly_reprice_source s JOIN lp_monthly_reprice_result r
          ON s.object_id=r.id AND s.batch_id=r.reuse_batch_id AND r.source_cost_version_id=s.source_cost_version_id
        JOIN lp_cost_run_task t ON t.calc_object_key=r.calc_object_key AND t.source_no=r.reprice_no
          AND t.oa_form_item_id=s.oa_form_item_id AND BINARY t.oa_no=BINARY s.oa_no
        WHERE s.oa_no='SAME-OA' AND s.oa_form_item_id=8201 ORDER BY s.source_cost_version_id
        """,Long.class);
    assertThat(binds).containsExactly(september,october);
  }

  @Test void financialSourcesRejectAnotherOaAndKeepPartialPublicationAndOldTasksScoped() {
    var query=new com.sanhua.marketingcost.service.reprice.report.FinancialReportSources(jdbc);
    long original=reportFirst("2026-09","A",501,9);
    long other=version("COMMERCIAL","B",502,"2026-09","SUCCESS","2026-09-22",null,true);
    customerMonth("2026-12","B",502,"同一客户",true);
    long current=bindReportTarget("B",502,other);
    jdbc.update("""
        INSERT INTO lp_monthly_reprice_source(batch_id,object_id,source_cost_version_id,oa_no,oa_form_item_id)
        SELECT batch_id,object_id,?,'A',501 FROM lp_monthly_reprice_source WHERE source_cost_version_id=?
        """,original,other);
    var publicView=new Scope("COMMERCIAL","2026-09","2026-12",null,null,null,false,0,10);
    var row=query.page(publicView).getFirst();
    assertThat(row.baselineVersionId()).isEqualTo(original);
    assertThat(row.comparisonVersionId()).isNull();
    assertThat(row.comparisonState()).isEqualTo("SOURCE_MISMATCH");
    assertThat(query.count(publicView)).isEqualTo(1);
    assertThat(query.page(new Scope("COMMERCIAL","2026-09","2026-12","B",null,null,false,0,10))).isEmpty();
    assertThat(current).isNotEqualTo(original);

    owner("LEGACY-A","COMMERCIAL","2026-10","CONFIRMED");
    long legacy=version("COMMERCIAL","A",501,"2026-10","SUCCESS","2026-10-15","LEGACY-A",true);
    capturedTask("LEGACY-A",legacy,original,"同一客户","A",501);
    jdbc.update("UPDATE lp_cost_run_task SET pricing_month='2026-10' WHERE source_no='LEGACY-A'");
    var old=new Scope("COMMERCIAL","2026-09","2026-10",null,null,null,false,0,10);
    assertThat(query.page(old).getFirst().comparisonVersionId()).isEqualTo(legacy);
    jdbc.update("UPDATE lp_cost_run_task SET request_snapshot_json=JSON_OBJECT('sourceCostVersionId',?) WHERE source_no='LEGACY-A'",other);
    assertThat(query.page(old).getFirst().comparisonVersionId()).isNull();
    jdbc.update("UPDATE lp_monthly_reprice_result SET published_cost_version_id=NULL,published_source_cost_version_id=NULL,cost_run_version_id=NULL,calc_status='PENDING'");
    jdbc.update("UPDATE lp_cost_run_task SET status='FAILED',cost_run_version_id=NULL WHERE pricing_month='2026-12'");
    assertThat(query.page(publicView).getFirst().comparisonState()).isEqualTo("SOURCE_MISMATCH");
    assertThat(query.page(publicView).getFirst().comparisonVersionId()).isNull();
  }

  @Test void financialPublicViewPinsLastPublicationWhileReviewReadsOnlyItsOwnSuccessfulTask() {
    var query=new com.sanhua.marketingcost.service.reprice.report.FinancialReportSources(jdbc);
    long source=reportFirst("2026-11","A",601,11);
    customerMonth("2026-12","A",601,"客户",true);
    long published=bindReportTarget("A",601,source);
    long later=version("COMMERCIAL","A",601,"2026-12","SUCCESS","2026-12-20","CUSTOMER-2026-12",true);
    jdbc.update("UPDATE lp_monthly_reprice_result SET cost_run_version_id=? WHERE oa_form_item_id=601",later);
    jdbc.update("UPDATE lp_cost_run_task SET cost_run_version_id=? WHERE oa_form_item_id=601",later);
    var pub=new Scope("COMMERCIAL","2026-11","2026-12",null,null,null,false,0,5);
    var review=new Scope("COMMERCIAL","2026-11","2026-12",null,null,null,true,0,5);
    assertThat(query.page(pub).getFirst().comparisonVersionId()).isEqualTo(published);
    assertThat(query.page(review).getFirst().comparisonVersionId()).isEqualTo(later);
    jdbc.update("UPDATE lp_monthly_reprice_result SET published_cost_version_id=NULL,published_source_cost_version_id=NULL");
    assertThat(query.page(pub).getFirst().comparisonState()).isEqualTo("UNPUBLISHED");
    assertThat(query.page(pub).getFirst().comparisonVersionId()).isNull();
    jdbc.update("DELETE FROM lp_cost_run_part_item WHERE cost_run_version_id=?",later);
    assertThat(query.page(review).getFirst().comparisonState()).isEqualTo("DATA_ISSUE");
    assertThat(query.page(review).getFirst().comparisonVersionId()).isNull();
  }

  @Test void financialComparisonIncludesTargetOnlyMaterialsAndKeepsAnUncalculatedBase() {
    var query=new com.sanhua.marketingcost.service.reprice.report.FinancialReportSources(jdbc);
    long left=reportFirst("2026-11","OLD",701,11);
    long added=reportFirst("2026-12","NEW",702,12);
    jdbc.update("UPDATE lp_monthly_first_quote SET product_code='00002' WHERE first_item_id=702");
    jdbc.update("UPDATE lp_quote_cost_run_version SET product_code='00002' WHERE id=?",added);
    var scope=new Scope("COMMERCIAL","2026-11","2026-12",null,null,null,false,0,1);
    assertThat(query.count(scope)).isEqualTo(2);
    var base=query.page(scope).getFirst();
    assertThat(base.baselineVersionId()).isEqualTo(left);
    assertThat(base.comparisonState()).isEqualTo("NOT_CALCULATED");
    var newRow=query.page(new Scope("COMMERCIAL","2026-11","2026-12",null,null,null,false,1,1)).getFirst();
    assertThat(newRow.baselineVersionId()).isNull();
    assertThat(newRow.comparisonVersionId()).isEqualTo(added);
    assertThat(newRow.oaNo()).isEqualTo("NEW");
  }

  @Test void unconfirmedCostsArePreviewOnlyAndHiddenQuoteScopesReturnNoRows() throws Exception {
    var query=new com.sanhua.marketingcost.service.reprice.report.FinancialReportSources(jdbc);
    long first=reportFirst("2026-11","A",801,11);
    customerMonth("2026-12","A",801,"C",true);
    long result=bindReportTarget("A",801,first);
    jdbc.update("UPDATE lp_monthly_reprice_batch SET status='WAIT_CONFIRM',confirmed_at=NULL,confirmed_by=NULL,published_revision=NULL");
    var pub=new Scope("COMMERCIAL","2026-11","2026-12",null,null,null,false,0,5);
    var review=new Scope("COMMERCIAL","2026-11","2026-12",null,null,null,true,0,5);
    assertThat(query.page(pub).getFirst().comparisonState()).isEqualTo("UNPUBLISHED");
    assertThat(query.page(pub).getFirst().comparisonVersionId()).isNull();
    assertThat(query.page(review).getFirst().comparisonVersionId()).isEqualTo(result);
    var policy=org.mockito.Mockito.mock(com.sanhua.marketingcost.security.QuoteVisibilityPolicy.class);
    org.mockito.Mockito.when(policy.resolve(org.mockito.ArgumentMatchers.any())).thenReturn(com.sanhua.marketingcost.security.QuoteVisibilityContext.Scope.NONE);
    String url="/api/v1/monthly-reprice/1130/comparison/finance";
    var req=new org.springframework.mock.web.MockHttpServletRequest("GET",url);
    req.setServletPath(url);
    new com.sanhua.marketingcost.security.QuoteVisibilityFilter(policy).doFilter(req,
        new org.springframework.mock.web.MockHttpServletResponse(),(ignored,res)->{
          assertThat(query.page(review)).isEmpty();
          assertThat(query.count(pub)).isZero();
        });
  }

  private static long bindReportTarget(String oa,long item,long original) {
    jdbc.update("UPDATE lp_monthly_reprice_source SET source_cost_version_id=? WHERE oa_no=? AND oa_form_item_id=?",original,oa,item);
    jdbc.update("UPDATE lp_monthly_reprice_result SET source_cost_version_id=?,published_cost_version_id=cost_run_version_id,published_source_cost_version_id=? WHERE oa_no=? AND oa_form_item_id=?",original,original,oa,item);
    jdbc.update("UPDATE lp_monthly_reprice_batch SET published_revision=1 WHERE reprice_no='CUSTOMER-2026-12'");
    return jdbc.queryForObject("SELECT cost_run_version_id FROM lp_monthly_reprice_result WHERE oa_no=? AND oa_form_item_id=?",Long.class,oa,item);
  }
  @Test void sameProductAndCustomerPairsAcrossDifferentRepresentativeOasBeforePagination() {
    customerMonth("2025-12","OA-OLD",1,"Customer-A",true);
    customerMonth("2026-03","OA-NEW",2,"Customer-A",true);
    assertThat(mapper.countObjects(scope("COMMERCIAL",true,1,1))).isEqualTo(1);
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,1))).extracting(Selected::oaNo).containsExactly("OA-OLD","OA-NEW");
  }
  @Test void customerWithNoSuccessfulCostInEitherMonthStillBelongsToTheReport() {
    customerMonth("2025-12","OA-OLD",1,"Customer-A",false);
    customerMonth("2026-03","OA-NEW",2,"Customer-A",false);
    assertThat(mapper.countObjects(scope("COMMERCIAL",true,1,1))).isEqualTo(1);
    assertThat(mapper.coverage(scope("COMMERCIAL",true,1,1))).extracting(MonthlyCostComparisonMapper.Coverage::month).containsExactly("2025-12","2026-03");
  }
  @Test void customerCaseAndSourceIdentityAreExactAndAnOaFilterKeepsBothWholeMonths() {
    customerMonth("2025-12","OA-OLD",1,"A",true);customerMonth("2026-03","OA-NEW",2,"A",true);
    customerMonth("2025-12","OA-OTHER",3,"a",true);customerMonth("2026-03","OA-OTHER-NEW",4,"a",true);
    assertThat(mapper.countObjects(scope("COMMERCIAL",true,1,20))).isEqualTo(2);
    var filtered=new Scope("COMMERCIAL","2025-12","2026-03","OA-OLD",1L,null,true,0,1);
    assertThat(mapper.pageSelections(filtered)).extracting(s->s.oaNo()).containsExactly("OA-OLD","OA-NEW");
    assertThat(mapper.countObjects(filtered)).isEqualTo(1);
  }
  @Test void aMergedSourceOutsideTheComparedMonthsStillFindsBothWholeCustomerMonths() {
    customerMonth("2025-12","OA-OLD",1,"A",true);
    customerMonth("2026-03","OA-NEW",2,"A",true);
    customerMonth("2026-03","OA-OTHER",4,"a",true);
    long original=version("COMMERCIAL","OA-MERGED",3,"2026-01","SUCCESS","2026-01-15",null,true);
    long object=jdbc.queryForObject("SELECT id FROM lp_monthly_reprice_result WHERE oa_no='OA-NEW'",Long.class);
    long batch=jdbc.queryForObject("SELECT reuse_batch_id FROM lp_monthly_reprice_result WHERE id=?",Long.class,object);
    jdbc.update("INSERT INTO lp_monthly_reprice_source(batch_id,object_id,source_cost_version_id,oa_no,oa_form_item_id,source_snapshot_json) VALUES(?,?,?,'OA-MERGED',3,'{}')",batch,object,original);
    jdbc.update("UPDATE lp_monthly_reprice_result SET merged_source_count=2 WHERE id=?",object);
    for(var filter:List.of(
        new Scope("COMMERCIAL","2025-12","2026-03","OA-MERGED",null,null,true,0,20),
        new Scope("COMMERCIAL","2025-12","2026-03",null,3L,null,true,0,20),
        new Scope("COMMERCIAL","2025-12","2026-03","OA-MERGED",3L,"00001",true,0,20))) {
      assertThat(mapper.countObjects(filter)).isEqualTo(1);
      var selected=mapper.pageSelections(filter);
      assertThat(selected).extracting(Selected::oaNo).containsExactly("OA-OLD","OA-NEW");
      var exported=new ArrayList<Selected>();mapper.exportSelections(filter,row->exported.add(row.getResultObject()));
      assertThat(exported).containsExactlyElementsOf(selected);
    }
    for(var filter:List.of(
        new Scope("COMMERCIAL","2025-12","2026-03","oa-merged",3L,null,true,0,20),
        new Scope("COMMERCIAL","2025-12","2026-03","OA-MERGED",2L,null,true,0,20),
        new Scope("HOUSEHOLD","2025-12","2026-03","OA-MERGED",3L,null,true,0,20)))
      assertThat(mapper.countObjects(filter)).isZero();
  }
  @Test void failedSelectedObjectDoesNotFallBackToAnEarlierSuccessfulCostInTheSameBatch() {
    customerMonth("2026-03","OA-NEW",2,"A",false);
    version("COMMERCIAL","OA-NEW",2,"2026-03","SUCCESS","2026-03-01","CUSTOMER-2026-03",true);
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,20))).singleElement().satisfies(s->{
      assertThat(s.status()).isEqualTo("FAILED");assertThat(s.versionId()).isNull();assertThat(s.reason()).contains("Missing");
    });
  }
  @Test void pendingAndRunningCustomersRemainVisibleWithNoCost() {
    customerMonth("2025-12","OA-PENDING",1,"A",false);customerMonth("2026-03","OA-RUNNING",2,"A",false);
    jdbc.update("UPDATE lp_cost_run_task SET status=CASE pricing_month WHEN '2025-12' THEN 'PENDING' ELSE 'RUNNING' END");
    var rows=mapper.pageSelections(scope("COMMERCIAL",true,1,1));
    assertThat(rows).extracting(Selected::status).containsExactly("PENDING","RUNNING");
    assertThat(rows).allSatisfy(s->assertThat(s.versionId()).isNull());
  }
  @Test void successfulTaskWithDifferentCostBindingCannotPublishAnApparentlyValidResult() {
    customerMonth("2026-03","OA-NEW",2,"A",true);
    jdbc.update("UPDATE lp_cost_run_task SET cost_run_version_id=NULL");
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,20))).singleElement().satisfies(s->{
      assertThat(s.status()).isEqualTo("DATA_ISSUE");assertThat(s.versionId()).isNull();
    });
  }
  @Test void taskFromAnotherQueueCannotSupplyTheCustomerResult() {
    customerMonth("2026-03","OA-NEW",2,"A",true);
    jdbc.update("UPDATE lp_cost_run_task SET batch_no='UNRELATED-QUEUE'");
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,20))).singleElement().satisfies(s->{
      assertThat(s.status()).isEqualTo("DATA_ISSUE");assertThat(s.versionId()).isNull();
    });
  }
  @Test void legacyEvidenceWithItsOriginalQueueNumberStillUsesTheLatestMatchingSuccess() {
    owner("LEGACY","COMMERCIAL","2025-12","CONFIRMED");
    long saved=version("COMMERCIAL","L-1",1,"2025-12","SUCCESS","2025-12-01","LEGACY",true);
    for(var customer:List.of("EARLIER","LATEST")) {
      jdbc.update("INSERT INTO lp_cost_run_task(batch_no,scene,source_no,calc_object_key,oa_no,oa_form_item_id,product_code,business_unit_type,pricing_month,status,cost_run_version_id,request_snapshot_json) VALUES(?,'MONTHLY_REPRICE','LEGACY',?,'L-1',1,'00001','COMMERCIAL','2025-12','SUCCESS',?,?)",
          "OLD-QUEUE-"+customer,customer,saved,"{\"customerIdentity\":{\"customerSource\":\"OA_HEADER_CUSTOMER\",\"customerValue\":\""+customer+"\"}}");
    }
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,20)))
        .singleElement().satisfies(s->assertThat(s.customerValue()).isEqualTo("LATEST"));
  }
  @Test void savedLegacyCustomerEvidenceGroupsOasAndKeepsEveryOriginalSourcePage() {
    owner("LEGACY","COMMERCIAL","2025-12","CONFIRMED");
    var first=version("COMMERCIAL","L-1",1,"2025-12","SUCCESS","2025-12-01","LEGACY",true);
    var last=version("COMMERCIAL","L-2",2,"2025-12","SUCCESS","2025-12-31","LEGACY",true);
    for(var pair:List.of(new long[]{first,1},new long[]{last,2})) {
      String oa="L-"+pair[1];
      jdbc.update("INSERT INTO lp_cost_run_task(batch_no,scene,source_no,calc_object_key,oa_no,oa_form_item_id,product_code,business_unit_type,pricing_month,status,cost_run_version_id,request_snapshot_json) VALUES('LEGACY','MONTHLY_REPRICE','LEGACY',?,?,?,'00001','COMMERCIAL','2025-12','SUCCESS',?,?)",
          oa,oa,pair[1],pair[0],"{\"bomInput\":{\"context\":{\"customer\":{\"source\":\"OA_HEADER_CUSTOMER\",\"value\":\"A\"}}}}");
    }
    var scope=scope("COMMERCIAL",true,1,1);
    assertThat(mapper.countObjects(scope)).isEqualTo(1);
    assertThat(mapper.pageSelections(scope)).singleElement().satisfies(s->{assertThat(s.versionId()).isEqualTo(last);assertThat(s.sourceCount()).isEqualTo(2);});
    assertThat(mapper.countHistoricalSources(scope,last)).isEqualTo(2);
    assertThat(mapper.historicalSources(scope,last)).singleElement().satisfies(s->{assertThat(s.oaNo()).isEqualTo("L-1");assertThat(s.selected()).isFalse();});
    assertThat(mapper.historicalSources(scope("COMMERCIAL",true,2,1),last)).singleElement().satisfies(s->{assertThat(s.oaNo()).isEqualTo("L-2");assertThat(s.selected()).isTrue();});
    assertThat(mapper.countHistoricalSources(scope("HOUSEHOLD",true,1,1),last)).isZero();
  }
  @Test void streamedExportMatchesAllPagesIncludingUnmatchedHistoryAndFailedCustomers() {
    customerMonth("2025-12","A-OLD",1,"A",true);
    customerMonth("2026-03","A-NEW",2,"A",false);
    customerMonth("2026-03","B-NEW",3,"B",true);
    version("COMMERCIAL","UNKNOWN-4",4,"2025-12","SUCCESS","2025-12-01",null,true);
    version("COMMERCIAL","UNKNOWN-5",5,"2025-12","SUCCESS","2025-12-01",null,true);
    version("HOUSEHOLD","OTHER-UNIT",6,"2025-12","SUCCESS","2025-12-01",null,true);
    var selection=scope("COMMERCIAL",true,1,1);
    var expected=new ArrayList<Selected>();
    for(int page=1;page<=mapper.countObjects(selection);page++)
      expected.addAll(mapper.pageSelections(scope("COMMERCIAL",true,page,1)));
    var streamed=new ArrayList<Selected>();
    var transaction=new org.springframework.transaction.support.TransactionTemplate(
        new org.springframework.jdbc.datasource.DataSourceTransactionManager(jdbc.getDataSource()));
    transaction.setReadOnly(true);
    transaction.executeWithoutResult(status->{
      mapper.exportSelections(selection,row->streamed.add(row.getResultObject()));
      // The streaming result is closed before snapshot/detail queries use this same connection.
      assertThat(mapper.countObjects(selection)).isEqualTo(4);
    });
    assertThat(streamed).containsExactlyElementsOf(expected).hasSize(5);
    assertThat(streamed.stream().filter(s->s.unmatchedKey()!=null)).hasSize(2);
    assertThat(streamed.stream().filter(s->"FAILED".equals(s.status())))
        .singleElement().satisfies(s->assertThat(s.versionId()).isNull());
    assertThat(streamed).allSatisfy(s->assertThat(s.businessUnitType()).isEqualTo("COMMERCIAL"));
  }
  @Test void capturedLegacyRepricingSourceIdentityAlsoIdentifiesItsExactPriorCost() {
    long old=version("COMMERCIAL","OA-CHAIN",901,"2025-12","SUCCESS","2025-12-10 12:00:00",null,true);
    owner("CHAIN-MR","COMMERCIAL","2026-03","CONFIRMED");
    long current=version("COMMERCIAL","OA-CHAIN",901,"2026-03","SUCCESS","2026-03-10 12:00:00","CHAIN-MR",true);
    capturedTask("CHAIN-MR",current,old,"Customer-A","OA-CHAIN",901);
    var rows=mapper.pageSelections(scope("COMMERCIAL",false,1,20));
    assertThat(mapper.countObjects(scope("COMMERCIAL",false,1,20))).isEqualTo(1);
    assertThat(rows).hasSize(2).allMatch(x->x.identity().matched() && x.customerValue().equals("Customer-A"));
    assertThat(rows.stream().map(Selected::versionId)).containsExactlyInAnyOrder(old,current);
  }
  @Test void conflictingCapturedCustomerClaimsNeverGuessAnOldCostCustomer() {
    long old=version("COMMERCIAL","OA-CONFLICT",902,"2025-12","SUCCESS","2025-12-10 12:00:00",null,true);
    owner("CLAIM-A","COMMERCIAL","2026-03","CONFIRMED");
    long a=version("COMMERCIAL","OA-CONFLICT",902,"2026-03","HISTORY","2026-03-10 12:00:00","CLAIM-A",true);
    capturedTask("CLAIM-A",a,old,"Customer-A","OA-CONFLICT",902);
    owner("CLAIM-B","COMMERCIAL","2026-03","CONFIRMED");
    long b=version("COMMERCIAL","OA-CONFLICT",902,"2026-03","SUCCESS","2026-03-11 12:00:00","CLAIM-B",true);
    capturedTask("CLAIM-B",b,old,"Customer-B","OA-CONFLICT",902);
    assertThat(mapper.pageSelections(scope("COMMERCIAL",false,1,20)).stream().filter(x->Objects.equals(x.versionId(),old)))
        .singleElement().satisfies(x->assertThat(x.identity().matched()).isFalse());
  }
  @Test void aDifferentOriginalOaCannotLendItsCapturedIdentityToAnotherCost() {
    long old=version("COMMERCIAL","OA-OWNER",903,"2025-12","SUCCESS","2025-12-10 12:00:00",null,true);
    owner("WRONG-CLAIM","COMMERCIAL","2026-03","CONFIRMED");
    long current=version("COMMERCIAL","OA-OTHER",904,"2026-03","SUCCESS","2026-03-10 12:00:00","WRONG-CLAIM",true);
    capturedTask("WRONG-CLAIM",current,old,"Customer-A","OA-OTHER",904);
    assertThat(mapper.pageSelections(scope("COMMERCIAL",false,1,20)).stream().filter(x->Objects.equals(x.versionId(),old)))
        .singleElement().satisfies(x->assertThat(x.identity().matched()).isFalse());
  }
  @Test void currentCapturedSourcePairsItsExactPriorCostWithAnUnfinishedCustomerObject() {
    long old=version("COMMERCIAL","OA-CAPTURE",905,"2025-12","SUCCESS","2025-12-10",null,true);
    customerMonth("2026-03","OA-CAPTURE",905,"Customer-A",false);
    captureSource(old,"OA-CAPTURE",905,"Customer-A");
    assertThat(mapper.countObjects(scope("COMMERCIAL",true,1,20))).isEqualTo(1);
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,20))).hasSize(2)
        .allSatisfy(row -> assertThat(row.customerValue()).isEqualTo("Customer-A"));
  }

  @Test void currentCaptureWithWrongVersionIdentityCannotLendACustomer() {
    long old=version("COMMERCIAL","OA-CAPTURE",905,"2025-12","SUCCESS","2025-12-10",null,true);
    customerMonth("2026-03","OA-CAPTURE",905,"Customer-A",false);
    captureSource(old,"OA-CAPTURE",905,"Customer-A");
    jdbc.update("UPDATE lp_monthly_reprice_source SET source_snapshot_json=JSON_SET(source_snapshot_json,'$.version.oaNo','WRONG-OA')");
    assertThat(mapper.countObjects(scope("COMMERCIAL",true,1,20))).isEqualTo(2);
    assertThat(mapper.pageSelections(scope("COMMERCIAL",true,1,20)).stream().filter(row -> Objects.equals(row.versionId(),old)))
        .singleElement().satisfies(row -> assertThat(row.identity().matched()).isFalse());
  }

  @Test void fallbackPairsEachLineWithItsExactClosedVersionForPageAndExport() {
    String oa="OA-CLOSED";
    var originalA=closedVersion(oa,905);
    var newer=version("COMMERCIAL",oa,905,"2026-02","SUCCESS","2026-02-20",null,true);
    var originalB=closedVersion(oa,906);
    jdbc.update("UPDATE lp_quote_cost_run_version SET reprice_no='' WHERE id=?",originalB);
    var currentA=fallbackMonth(oa,905,originalA);
    var currentB=fallbackMonth(oa,906,originalB);

    for(var months:List.of(List.of("2026-02","2026-03"),List.of("2026-03","2026-02"))) {
      for(var review:List.of(false,true)) {
        var scope=new Scope("COMMERCIAL",months.get(0),months.get(1),oa,null,"00001",review,0,20);
        assertThat(mapper.countObjects(scope)).isEqualTo(2);
        var page=mapper.pageSelections(scope);
        assertThat(page).extracting(Selected::versionId).containsExactlyInAnyOrder(originalA,currentA,originalB,currentB)
            .doesNotContain(newer);
        assertThat(page).allSatisfy(row -> {
          assertThat(row.identity().matched()).isTrue();
          assertThat(row.customerSource()).isEqualTo("OA_NUMBER_FALLBACK");
          assertThat(row.customerValue()).isNull();
          assertThat(row.sourceCount()).isEqualTo(1);
        });
        assertThat(page.get(0).identity()).isEqualTo(page.get(1).identity()).isNotEqualTo(page.get(2).identity());
        assertThat(page.get(2).identity()).isEqualTo(page.get(3).identity());
        var exported=new ArrayList<Selected>();
        mapper.exportSelections(scope,row->exported.add(row.getResultObject()));
        assertThat(exported).containsExactlyElementsOf(page);
      }
    }
  }

  @Test void fallbackDoesNotPairAnotherVersionOrInferAKeyForAnUnknownLegacyCost() {
    var locked=closedVersion("OA-WRONG-SOURCE",907);
    var unlocked=version("COMMERCIAL","OA-WRONG-SOURCE",907,"2026-02","SUCCESS","2026-02-20",null,true);
    var current=fallbackMonth("OA-WRONG-SOURCE",907,unlocked);
    var older=version("COMMERCIAL","OA-LEGACY",908,"2026-02","SUCCESS","2026-02-20",null,true);
    var newer=version("COMMERCIAL","OA-LEGACY",908,"2026-03","SUCCESS","2026-03-20",null,true);

    var scope=new Scope("COMMERCIAL","2026-02","2026-03",null,null,null,true,0,20);
    assertThat(mapper.countObjects(scope)).isEqualTo(4);
    var page=mapper.pageSelections(scope);
    assertThat(page).extracting(Selected::versionId).containsExactlyInAnyOrder(locked,current,older,newer);
    assertThat(page).allSatisfy(row -> assertThat(row.customerValue()).isNull());
    assertThat(page.stream().filter(row -> !Objects.equals(row.versionId(),current)))
        .allSatisfy(row -> assertThat(row.identity().matched()).isFalse());
  }

  @Test void anUnscheduledOriginalIsPendingAdmissionAndDoesNotCreateAnOaLinePair() {
    var original=closedVersion("OA-PENDING-ADMISSION",909);
    customerMonth("2026-03","OA-OTHER",910,"Customer A",true);
    long batch=jdbc.queryForObject("SELECT id FROM lp_monthly_reprice_batch WHERE reprice_no='CUSTOMER-2026-03'",Long.class);
    jdbc.update("UPDATE lp_monthly_reprice_batch SET source_count=2,unresolved_source_count=1 WHERE id=?",batch);
    jdbc.update("INSERT INTO lp_monthly_reprice_source(batch_id,source_cost_version_id,oa_no,oa_form_item_id,issue_code) VALUES(?,?,'OA-PENDING-ADMISSION',909,'MISSING_CUSTOMER')",batch,original);

    var scope=new Scope("COMMERCIAL","2026-02","2026-03","OA-PENDING-ADMISSION",909L,null,true,0,20);
    assertThat(mapper.countObjects(scope)).isEqualTo(2);
    assertThat(mapper.pageSelections(scope)).extracting(Selected::status).containsExactlyInAnyOrder("SUCCESS","PENDING_ADMISSION");
    assertThat(mapper.pageSelections(scope)).allSatisfy(row -> assertThat(row.identity().matched()).isFalse());
  }

  private static long closedVersion(String oa,long item) {
    long original=version("COMMERCIAL",oa,item,"2026-02","HISTORY","2026-02-10",null,true);
    jdbc.update("INSERT IGNORE INTO lp_quote_month_close(id,period_month) VALUES(1,'2026-02')");
    jdbc.update("INSERT INTO lp_quote_month_close_item VALUES(1,?,?,?)",item,oa,original);
    return original;
  }

  private static long fallbackMonth(String oa,long item,long source) {
    customerMonth("2026-03",oa,item,"UNKNOWN-"+item,true);
    jdbc.update("UPDATE lp_monthly_reprice_result SET customer_identity_source='OA_NUMBER_FALLBACK',customer_identity_value=?,source_cost_version_id=? WHERE oa_form_item_id=?",oa+"/"+item,source,item);
    jdbc.update("UPDATE lp_monthly_reprice_source SET source_cost_version_id=? WHERE oa_form_item_id=?",source,item);
    return jdbc.queryForObject("SELECT cost_run_version_id FROM lp_monthly_reprice_result WHERE oa_form_item_id=?",Long.class,item);
  }

  static void captureSource(long source,String oa,long item,String customer) {
    String snapshot="{\"version\":{\"id\":"+source+",\"oaNo\":\""+oa+"\",\"oaFormItemId\":"+item+",\"productCode\":\"00001\",\"businessUnitType\":\"COMMERCIAL\"},\"form\":{\"customer\":\""+customer+"\"}}";
    jdbc.update("UPDATE lp_monthly_reprice_source SET source_cost_version_id=?,source_snapshot_json=? WHERE oa_no=? AND oa_form_item_id=?",source,snapshot,oa,item);
  }

  static void capturedTask(String batch,long current,long source,String customer,String oa,long item) {
    var snapshot="{\"sourceCostVersionId\":"+source+",\"bomInput\":{\"context\":{\"customer\":{\"source\":\"OA_HEADER_CUSTOMER\",\"value\":\""+customer+"\"}}}}";
    jdbc.update("INSERT INTO lp_cost_run_task(batch_no,scene,source_no,calc_object_key,oa_no,oa_form_item_id,product_code,business_unit_type,pricing_month,status,cost_run_version_id,request_snapshot_json) VALUES(?,'MONTHLY_REPRICE',?,'CHAIN',?,?,'00001','COMMERCIAL','2026-03','SUCCESS',?,?)",batch,batch,oa,item,current,snapshot);
  }

}
