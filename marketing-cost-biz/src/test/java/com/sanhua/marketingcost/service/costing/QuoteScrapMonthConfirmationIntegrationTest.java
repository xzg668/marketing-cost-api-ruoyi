package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.CmsMaterialScrapRefManualRequest;
import com.sanhua.marketingcost.dto.quotebom.*;
import com.sanhua.marketingcost.entity.MaterialScrapRef;
import com.sanhua.marketingcost.mapper.MaterialScrapRefMapper;
import com.sanhua.marketingcost.mapper.monthly.MonthlyLinkedFormulaInputMapper;
import com.sanhua.marketingcost.service.*;
import com.sanhua.marketingcost.service.impl.CmsCostExcelParseServiceImpl;
import com.sanhua.marketingcost.service.impl.CmsMaterialScrapRefImportServiceImpl;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.MySQLContainer;

@Tag("integration")
class QuoteScrapMonthConfirmationIntegrationTest {
  static final String UNIT = "COMMERCIAL";
  static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.0.36");
  static JdbcTemplate jdbc;
  static MaterialScrapRefMapper mapper;
  static MonthlyLinkedFormulaInputMapper formulas;
  static TransactionTemplate tx;
  static DriverManagerDataSource ds;
  final AtomicReference<String> month = new AtomicReference<>("2026-12");
  final QuoteEffectiveBomApplicationService boms = mock(QuoteEffectiveBomApplicationService.class);
  QuoteScrapMonthConfirmation confirmations;

  @BeforeAll static void database() throws Exception {
    MYSQL.start();
    ds = new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
    var populator = new ResourceDatabasePopulator(new ClassPathResource("sql/cms-scrap-publish-schema.sql"));
    populator.execute(ds);
    jdbc = new JdbcTemplate(ds);
    String ddl = new ClassPathResource("db/V416__material_scrap_effective_ref.sql").getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    var installer = new JdbcTemplate(new DriverManagerDataSource(MYSQL.getJdbcUrl(), "root", MYSQL.getPassword()));
    String delimiter = ";";
    StringBuilder statement = new StringBuilder();
    for (String line : ddl.lines().toList()) {
      if (line.startsWith("DELIMITER ")) { delimiter = line.substring(10); continue; }
      statement.append(line).append("\n");
      if (line.stripTrailing().endsWith(delimiter)) {
        String sql = statement.toString().strip();
        installer.execute(sql.substring(0, sql.length()-delimiter.length()));
        statement.setLength(0);
      }
    }
    jdbc.execute("""
        CREATE TABLE lp_bom_u9_source (price_org_code VARCHAR(32), parent_material_no VARCHAR(64),
          child_material_no VARCHAR(64), child_material_name VARCHAR(64), bom_version VARCHAR(16), bom_purpose VARCHAR(32),
          bom_status VARCHAR(32),effective_from DATE,effective_to DATE)
        """);
    jdbc.execute("""
        CREATE TABLE lp_u9_bom_byproduct_master (price_org_code VARCHAR(32),parent_material_no VARCHAR(64),
          version_no VARCHAR(16),bom_purpose VARCHAR(32),output_type VARCHAR(32),status VARCHAR(32),effective_from DATE,
          effective_to DATE, byproduct_material_no VARCHAR(64), byproduct_material_name VARCHAR(64),unit VARCHAR(16))
        """);
    var configuration = new org.apache.ibatis.session.Configuration();
    configuration.setMapUnderscoreToCamelCase(true);
    configuration.addMapper(MaterialScrapRefMapper.class);
    configuration.addMapper(MonthlyLinkedFormulaInputMapper.class);
    var factory = new SqlSessionFactoryBean();
    factory.setConfiguration(configuration);
    factory.setDataSource(ds);
    var session = new SqlSessionTemplate(factory.getObject());
    mapper = session.getMapper(MaterialScrapRefMapper.class);
    formulas = session.getMapper(MonthlyLinkedFormulaInputMapper.class);
    tx = new TransactionTemplate(new DataSourceTransactionManager(ds));
  }
  @AfterAll static void end() { MYSQL.stop(); }

  @BeforeEach void setup() {
    for (String table : List.of("lp_material_scrap_effective_ref","lp_material_scrap_ref",
        "lp_bom_u9_source","lp_u9_bom_byproduct_master")) jdbc.update("DELETE FROM "+table);
    confirmations = new QuoteScrapMonthConfirmation(boms, unit -> month.get(), mapper,
        mock(MakePartNoScrapConfirmationService.class), new NamedParameterJdbcTemplate(ds));
    when(boms.readPreparedBom("ORDER", 1L)).thenAnswer(call -> {
      var nodes = List.of(node("P",null,"MANUFACTURE"),node("RAW","P","PURCHASE"),node("CMS",null,"PURCHASE"));
      return new ObjectMapper().convertValue(Map.of("costPeriodMonth",month.get(),"priceOrgCode","210","nodes",nodes),QuoteEffectiveBomResponse.class);
    });
  }
  Map<String,Object> node(String code,String parent,String shape) {
    var values = new HashMap<String,Object>(Map.of("materialCode", code,"nodeKey",code,
        "effectiveMaterialShape",shape,"priceOrgCode","210","qtyPerTop",BigDecimal.ONE));
    values.put("parentNodeKey",parent);
    return values;
  }
  void raw(String code,String version) {
    jdbc.update("INSERT INTO lp_bom_u9_source VALUES ('210','P',?,? ,?,'主制造','已核准','2026-01-01','2099-12-31')",code,code,version);
  }
  void byproduct(String code,String version,String org) {
    jdbc.update("INSERT INTO lp_u9_bom_byproduct_master VALUES (?,'P',?,'主制造','副产品','已核准','2026-01-01','2099-12-31',?,?,'克')",org,version,code,code);
  }
  void cms(String unit,String raw,String scrap,String ratio) {
    tx.executeWithoutResult(status -> {
    jdbc.execute("SET timestamp="+java.time.YearMonth.parse(month.get()).atDay(15).atStartOfDay(java.time.ZoneOffset.UTC).toEpochSecond());
    jdbc.update("INSERT INTO lp_material_scrap_ref(business_unit_type,material_code,scrap_code,ratio,source_type) VALUES(?,?,?,?,'CMS_API')",unit,raw,scrap,ratio);
    });
  }
  QuoteScrapMonthConfirmation.Result confirm() {
    return tx.execute(status -> confirmations.confirm("ORDER",1,UNIT,month.get(),"finance"));
  }
  List<String> codes(String unit,String period,String raw) {
    return mapper.forMonth(unit,period,null,List.of(raw)).stream().map(MaterialScrapRef::getScrapCode).sorted().toList();
  }
  @Test void manualDetailsUpdateTheSamePairWithoutErasingBlankFieldsOrOtherSources() throws Exception {
    var service = new CmsMaterialScrapRefImportServiceImpl(mapper, new CmsCostExcelParseServiceImpl());
    String current = CostPricingPeriodUtils.currentPricingMonth();
    month.set(current);
    cms(UNIT, "001", "CMS", "0.75");
    var codesOnly = new ObjectMapper().readValue(
        "{\"materialCode\":\"001\",\"scrapCode\":\"002\"}", CmsMaterialScrapRefManualRequest.class);
    service.addManualMapping(codesOnly, UNIT);
    var original = mapper.forMonth(UNIT, current, null, List.of("001")).getFirst();
    assertThat(original.getScrapCode()).isEqualTo("002");
    assertThat(original.getMaterialName()).isNull();
    service.addManualMapping(new CmsMaterialScrapRefManualRequest(
        "001", "紫铜带", "T2 Y2", "千克", "002", "铜沫", "干净", "千克"), UNIT);
    service.addManualMapping(new CmsMaterialScrapRefManualRequest(
        "001", "  ", null, null, "002", "铜沫2", null, null), UNIT);
    service.addManualMapping(codesOnly, UNIT);
    service.addManualMapping(new CmsMaterialScrapRefManualRequest(
        "001", null, null, null, "003", "铜屑", null, null), UNIT);
    service.addManualMapping(codesOnly, "HOUSEHOLD");

    assertThat(codes(UNIT, current, "001")).containsExactly("002", "003");
    var first = mapper.forMonth(UNIT, current, null, List.of("001")).getFirst();
    assertThat(first.getId()).isEqualTo(original.getId());
    assertThat(first.getSourceType()).isEqualTo("MANUAL");
    assertThat(first.getRatio()).isEqualByComparingTo("1");
    assertThat(List.of(first.getMaterialName(), first.getMaterialSpec(), first.getMaterialUnit(),
        first.getScrapName(), first.getScrapSpec(), first.getScrapUnit()))
        .containsExactly("紫铜带", "T2 Y2", "千克", "铜沫2", "干净", "千克");
    assertThat(mapper.forMonth("HOUSEHOLD", current, null, List.of("001")))
        .singleElement().satisfies(row -> assertThat(row.getScrapName()).isNull());
    assertThat(codes(UNIT, java.time.YearMonth.parse(current).plusMonths(1).toString(), "001"))
        .containsExactly("CMS");
  }

  @Test void stableMonthAndRollForwardAcrossFinanceU9AndFormulaReads() {
    raw("RAW","F005"); byproduct("U9-A","F005","210"); byproduct("WRONG-ORG","F005","220");
    byproduct("OLD","F004","210"); byproduct("U9-B","F005","210");
    cms(UNIT,"CMS","A","0.75"); cms("HOUSEHOLD","RAW","HOUSE","1");
    assertThat(codes(UNIT,"2026-12","RAW")).isEmpty();
    assertThat(confirm()).isEqualTo(new QuoteScrapMonthConfirmation.Result(2,1,0,List.of()));
    assertThat(confirm()).isEqualTo(new QuoteScrapMonthConfirmation.Result(0,0,2,List.of()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_scrap_effective_ref WHERE source_type='U9_CONFIRMED'",Integer.class)).isEqualTo(2);
    jdbc.update("DELETE FROM lp_material_scrap_ref WHERE business_unit_type=?",UNIT);
    cms(UNIT,"CMS","NEW","0.5");
    assertThat(codes(UNIT,"2026-12","RAW")).containsExactly("U9-A","U9-B");
    assertThat(codes(UNIT,"2026-12","CMS")).containsExactly("A");
    assertThat(mapper.forSettlementMonth(UNIT,"2026-12",LocalDate.of(2026,12,28),List.of("CMS")))
        .singleElement().satisfies(ref -> assertThat(ref.getRatio()).isEqualByComparingTo("0.75"));
    assertThat(formulas.scrapReferences(UNIT,"2026-12",LocalDate.of(2026,12,28),List.of("cms")))
        .singleElement().satisfies(ref -> {assertThat(ref.getRequestedMaterialCode()).isEqualTo("cms");assertThat(ref.getScrapCode()).isEqualTo("A");});
    assertThat(codes("HOUSEHOLD","2026-12","RAW")).containsExactly("HOUSE");
    assertThat(codes(UNIT,"2026-11","RAW")).isEmpty();
    month.set("2027-01");
    assertThat(codes(UNIT,month.get(),"CMS")).containsExactly("NEW");
    assertThat(codes(UNIT,month.get(),"RAW")).containsExactly("U9-A","U9-B");
    assertThat(confirm().confirmed()).isEqualTo(2);
    cms(UNIT,"RAW","JAN-LATE","1");
    assertThat(codes(UNIT,month.get(),"RAW")).containsExactly("U9-A","U9-B");
    assertThat(codes(UNIT,"2027-02","RAW")).containsExactly("JAN-LATE");
  }
  @Test void ambiguousMultipleInputsAndWrongVersionAreNotInserted() {
    raw("RAW","F005");raw("OTHER","F005");byproduct("AMBIGUOUS","F005","210");
    assertThat(confirm().unresolved()).containsExactly("RAW");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_scrap_effective_ref",Integer.class)).isZero();
    jdbc.update("DELETE FROM lp_bom_u9_source WHERE child_material_no='OTHER'");
    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET version_no='F006'");
    assertThat(confirm().confirmed()).isZero();
    assertThatThrownBy(() -> confirmations.confirm("ORDER",1,UNIT,"2027-04","finance")).isInstanceOf(IllegalArgumentException.class);
  }
}
