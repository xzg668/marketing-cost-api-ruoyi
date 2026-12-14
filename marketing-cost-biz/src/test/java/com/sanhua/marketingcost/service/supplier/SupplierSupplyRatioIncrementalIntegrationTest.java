package com.sanhua.marketingcost.service.supplier;

import static org.assertj.core.api.Assertions.*;
import com.baomidou.mybatisplus.annotation.DbType;
import com.baomidou.mybatisplus.extension.plugins.MybatisPlusInterceptor;
import com.baomidou.mybatisplus.extension.plugins.inner.PaginationInnerInterceptor;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.*;
import com.sanhua.marketingcost.service.impl.*;
import com.sanhua.marketingcost.service.pricing.SupplierRatiosImported;
import com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewMaterials;
import com.sanhua.marketingcost.service.pricing.SupplierPriceScope;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.SupplierQuickRatios;
import com.zaxxer.hikari.HikariDataSource;
import java.io.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.EnableTransactionManagement;
import org.springframework.transaction.event.TransactionalEventListener;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.DockerImageName;

/** Production workbook parser, Spring transaction proxy, MyBatis and after-commit listener on real MySQL. */
@Tag("integration")
class SupplierSupplyRatioIncrementalIntegrationTest {
  static final MySQLContainer<?> MYSQL=new MySQLContainer<>(DockerImageName.parse(System.getProperty("mpp.mysql.image","mysql:8.4")).asCompatibleSubstituteFor("mysql"))
      .withDatabaseName("mrp02_ratio_test").withUsername("root").withPassword("mrp02-test-only").withConfigurationOverride("monthly-pricing/mysql")
      .withLabel("sales-cost.task",System.getProperty("mpp.mysql.task","supplier-ratio-tests"))
      .withLabel("sales-cost.run",java.util.UUID.randomUUID().toString())
      .withReuse(Boolean.getBoolean("mpp.mysql.retain"));
  static HikariDataSource ds;static JdbcTemplate jdbc;static SqlSessionTemplate sql;
  static AnnotationConfigApplicationContext context;static SupplierSupplyRatioImportService imports;
  static SupplierSupplyRatioService queries;static CommitObserver observer;
  @Configuration @EnableTransactionManagement static class Config {
    @Bean JdbcTemplate jdbcTemplate() { return jdbc; }
    @Bean PlatformTransactionManager transactionManager(){return new DataSourceTransactionManager(ds);}
    @Bean SupplierSupplyRatioImportService imports(ApplicationEventPublisher events){return new SupplierSupplyRatioImportServiceImpl(sql.getMapper(SupplierSupplyRatioMapper.class),new SupplierSupplyRatioWorkbookParserImpl(),events,sql.getMapper(BusinessChangeLogMapper.class),new SupplierSupplyRatioImportLock(ds),new ObjectMapper());}
    @Bean SupplierSupplyRatioService queries(){return new SupplierSupplyRatioServiceImpl(sql.getMapper(SupplierSupplyRatioMapper.class),sql.getMapper(SupplierSupplyRatioHistoryMapper.class));}
    @Bean SupplierSupplyRatioEditService edits(ApplicationEventPublisher events) {
      return new SupplierSupplyRatioEditService(sql.getMapper(SupplierSupplyRatioMapper.class),
          sql.getMapper(BusinessChangeLogMapper.class), new SupplierSupplyRatioImportLock(ds), events, new ObjectMapper());
    }
    @Bean SupplierSupplyRatioVoidService voids(ApplicationEventPublisher events) {
      return new SupplierSupplyRatioVoidService(sql.getMapper(SupplierSupplyRatioMapper.class),
          sql.getMapper(SupplierSupplyRatioImportBatchMapper.class), sql.getMapper(BusinessChangeLogMapper.class),
          new SupplierSupplyRatioImportLock(ds), org.mockito.Mockito.mock(
              com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState.class),
          events, new ObjectMapper());
    }
    @Bean SupplierRatioMonthlyPriceRefresh monthlyPriceRefresh() {
      return new SupplierRatioMonthlyPriceRefresh(jdbc,
          new com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec(new ObjectMapper()));
    }
    @Bean CommitObserver observer(){return new CommitObserver();}
  }
  static class CommitObserver {
    final List<SupplierRatiosImported> committed=Collections.synchronizedList(new ArrayList<>());
    @TransactionalEventListener public void imported(SupplierRatiosImported event){committed.add(event);}
  }
  @BeforeAll static void database() throws Exception {
    MYSQL.start();ds=new HikariDataSource();ds.setJdbcUrl(MYSQL.getJdbcUrl());ds.setUsername(MYSQL.getUsername());ds.setPassword(MYSQL.getPassword());ds.setMaximumPoolSize(12);jdbc=new JdbcTemplate(ds);
    assertThat(jdbc.queryForObject("SELECT @@version",String.class)).startsWith(System.getProperty("mpp.mysql.expected-version","8.4"));
    new ResourceDatabasePopulator(new ClassPathResource("supplier-ratio/schema.sql")).execute(ds);
    jdbc.execute("""
        CREATE TABLE lp_material_monthly_price (
          id BIGINT PRIMARY KEY, material_code VARCHAR(64), business_unit_type VARCHAR(32),
          pricing_month CHAR(7), family_hash VARCHAR(64), applicability_hash VARCHAR(64),
          disabled TINYINT DEFAULT 0, superseded_by_finance_batch_id BIGINT,
          source_evidence_json TEXT, first_use_json TEXT
        )
        """);
    var config=new com.baomidou.mybatisplus.core.MybatisConfiguration();config.setMapUnderscoreToCamelCase(true);
    for(var type:List.of(SupplierSupplyRatioMapper.class,BusinessChangeLogMapper.class,SupplierSupplyRatioHistoryMapper.class,SupplierSupplyRatioImportBatchMapper.class))config.addMapper(type);
    var global=new com.baomidou.mybatisplus.core.config.GlobalConfig();global.setDbConfig(new com.baomidou.mybatisplus.core.config.GlobalConfig.DbConfig());global.setMetaObjectHandler(new com.sanhua.marketingcost.config.MetaObjectHandlerConfig());com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils.setGlobalConfig(config,global);
    var pagination=new MybatisPlusInterceptor();pagination.addInnerInterceptor(new PaginationInnerInterceptor(DbType.MYSQL));config.addInterceptor(pagination);
    var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(config);sql=new SqlSessionTemplate(factory.getObject());
    context=new AnnotationConfigApplicationContext(Config.class);imports=context.getBean(SupplierSupplyRatioImportService.class);queries=context.getBean(SupplierSupplyRatioService.class);observer=context.getBean(CommitObserver.class);
    assertThat(org.springframework.aop.support.AopUtils.isAopProxy(imports)).isTrue();
  }
  @AfterAll static void stop(){if(context!=null)context.close();if(ds!=null)ds.close();if(!Boolean.getBoolean("mpp.mysql.retain"))MYSQL.stop();}
  @BeforeEach void clean(){jdbc.update("DELETE FROM lp_business_change_log");jdbc.update("DELETE FROM lp_supplier_supply_ratio");jdbc.update("DELETE FROM lp_material_monthly_price");observer.committed.clear();auth("COMMERCIAL");}
  @AfterEach void logout(){SecurityContextHolder.clearContext();}
  static void auth(String unit){var a=new UsernamePasswordAuthenticationToken("mrp02-finance",null);a.setDetails(Map.of("businessUnitType",unit));SecurityContextHolder.getContext().setAuthentication(a);}
  static SupplierSupplyRatioExcelRow row(String supplier,String ratio){return row("000M",supplier,ratio);}
  static SupplierSupplyRatioExcelRow row(String material,String supplier,String ratio){var r=new SupplierSupplyRatioExcelRow();r.setRowNo(2);r.setMaterialCode(material);r.setMaterialName("物料"+material);r.setSpecModel("SPEC");r.setUnit("件");r.setMaterialShape("B");r.setSupplierCode(supplier);r.setSupplierName("供应商"+supplier);r.setSupplyRatio(ratio==null?null:new BigDecimal(ratio));return r;}
  static SupplierSupplyRatioImportResponse save(SupplierSupplyRatioExcelRow... rows){return imports.importRows(List.of(rows),"controlled-ratio.xlsx",com.sanhua.marketingcost.security.BusinessUnitContext.getCurrentBusinessUnitType(),"mrp02-finance");}
  static List<Map<String,Object>> all(){return jdbc.queryForList("SELECT * FROM lp_supplier_supply_ratio ORDER BY id");}
  static Map<String,Object> current(String supplier){return jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE business_unit_type='COMMERCIAL' AND material_code='000M' AND supplier_code=? AND is_active=1",supplier);}
  static int logs(){return jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log",Integer.class);}
  static com.sanhua.marketingcost.entity.SupplierSupplyRatio edit(long id, String ratio, String rule) {
    return context.getBean(SupplierSupplyRatioEditService.class).update(id,
        new SupplierSupplyRatioUpdateRequest(ratio == null ? null : new BigDecimal(ratio), rule),
        com.sanhua.marketingcost.security.BusinessUnitContext.getCurrentBusinessUnitType(), "finance-editor");
  }
  static long currentId(String supplier) { return ((Number)current(supplier).get("id")).longValue(); }

  static SupplierPriceReview missingReview(String... codes) {
    var date = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingDate();
    var scope = new SupplierPriceScope("COMMERCIAL", "FI-SC-006-20261212-006", 1L,
        java.time.YearMonth.from(date).toString(), date, "210", "000M", SupplierPriceSelectionService.SRM_PURCHASE);
    var prices = Arrays.stream(codes).map(code -> new SupplierPriceCandidate(code, code, "供应商" + code,
        new BigDecimal(code.equals("A") ? "2.6549" : "1.7699"), null, null)).toList();
    return SupplierPriceSelectionService.requireRatio(scope, prices, List.of());
  }

  static void choose(SupplierPriceReview review, String selected) {
    var material = new SupplierPriceReviewMaterials.Material(review.scopeKey(), "O形圈", "T-OR-0140",
        "T-OR-0140", "只", "采购件", SupplierQuickRatios.offer(review));
    context.getBean(SupplierSupplyRatioEditService.class).chooseForQuote(review, material, selected, "quote-staff");
  }

  @Test void businessChoiceFillsOnlyCurrentCandidatesAndCanLaterBeCorrected() {
    save(row("A", null), row("OFF", "0"), row("UNQUOTED", null), row("OTHER", "KEEP", "1"));
    var oldId = currentId("A");
    var off = current("OFF");
    var untouched = current("UNQUOTED");
    observer.committed.clear();
    choose(missingReview("A", "B"), "B");
    var batch = (String) current("B").get("source_batch_no");
    assertThat(current("B")).containsEntry("source_type", "QUOTE_SELECT")
        .containsEntry("supply_ratio", new BigDecimal("0.510000")).containsEntry("material_name", "O形圈");
    assertThat(current("A")).containsEntry("supply_ratio", new BigDecimal("0.490000"))
        .containsEntry("source_batch_no", batch);
    assertThat(current("OFF")).isEqualTo(off);
    assertThat(current("UNQUOTED")).isEqualTo(untouched);
    assertThat(queries.changes("000M", null, batch, 1, 20, "COMMERCIAL").records()).hasSize(2)
        .allSatisfy(change -> {
          assertThat(change.changeReason()).contains("业务自行选择", "供应商B", "FI-SC-006-20261212-006");
          assertThat(change.changedByName()).isEqualTo("quote-staff");
          if (change.supplierCode().equals("A")) assertThat(change.previousVersionId()).isEqualTo(oldId);
        });
    assertThat(observer.committed).containsExactly(new SupplierRatiosImported("COMMERCIAL", Set.of("000M")));
    edit(currentId("A"), "0.6", null);
    edit(currentId("B"), "0.4", null);
    assertThat(current("A")).containsEntry("supply_ratio", new BigDecimal("0.600000"));
    assertThat(current("B")).containsEntry("supply_ratio", new BigDecimal("0.400000"));
  }

  @Test void staleQuickChoicesCannotReplaceExistingValuesOrRestoreWithdrawnSuppliers() throws Exception {
    var review = missingReview("A", "B", "C");
    assertThatThrownBy(() -> choose(review, "UNKNOWN")).hasMessageContaining("有效报价");
    assertThat(all()).isEmpty();
    save(row("B", "0"));
    assertThatThrownBy(() -> choose(review, "A")).hasMessageContaining("已有供货比率");
    assertThat(all()).hasSize(1);
    save(row("B", null));
    observer.committed.clear();
    var successes = new java.util.concurrent.atomic.AtomicInteger();
    concurrent(4, i -> {
      try {
        choose(review, i % 2 == 0 ? "B" : "C");
        successes.incrementAndGet();
      } catch (IllegalArgumentException stale) {
        assertThat(stale).hasMessageContaining("已有供货比率");
      }
      return null;
    });
    assertThat(successes.get()).isOne();
    assertThat(observer.committed).hasSize(1);
    assertThat(List.of(current("A"), current("B"), current("C"))).extracting(r -> r.get("supply_ratio"))
        .containsExactlyInAnyOrder(new BigDecimal("0.340000"), new BigDecimal("0.330000"), new BigDecimal("0.330000"));
    assertThat(save(row("A", "0.6"), row("B", "0.3"), row("C", "0.1")).getChangedRelations()).isEqualTo(3);
    assertThatThrownBy(() -> choose(review, "B")).hasMessageContaining("已有供货比率");
    assertThat(current("A")).containsEntry("source_type", "EXCEL").containsEntry("supply_ratio", new BigDecimal("0.600000"));
  }

  @Test void quickChoiceRollsBackEarlierSuppliersWhenLastChangeLogFails() {
    save(row("A", null));
    var before = all();
    observer.committed.clear();
    jdbc.execute("CREATE TRIGGER quick_log_failure BEFORE INSERT ON lp_business_change_log FOR EACH ROW BEGIN IF NEW.after_value LIKE '%供应商B%' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='QUICK_LOG_ROLLBACK'; END IF; END");
    try {
      assertThatThrownBy(() -> choose(missingReview("A", "B"), "A")).hasStackTraceContaining("QUICK_LOG_ROLLBACK");
    } finally {
      jdbc.execute("DROP TRIGGER quick_log_failure");
    }
    assertThat(all()).isEqualTo(before);
    assertThat(logs()).isOne();
    assertThat(observer.committed).isEmpty();
  }

  @Test void discardedImportNeverRestoresOldRatiosAndCannotSelectUntilCorrected() {
    var highest = row("000C", null);
    highest.setSelectionRule("无供货比例取最高价");
    save(row("000A", "0.6"), row("000B", "0"), highest);
    String batch = save(row("000A", "0.2"), row("000B", "0.8"), row("NEW", "ONLY", "1")).getBatchNo();
    save(row("OTHER", "OUT", "1"));
    var untouched = jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE material_code='OTHER'");
    var service = context.getBean(SupplierSupplyRatioVoidService.class);
    var selector = new com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService(sql.getMapper(SupplierSupplyRatioMapper.class), null);
    var scope = new com.sanhua.marketingcost.service.pricing.SupplierPriceScope("COMMERCIAL", "TEST", null, "2026-10", java.time.LocalDate.of(2026,10,8), "210", "000M", "FIXED");
    var candidates = List.of(new com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate("A", "000A", "供应商000A", new BigDecimal("10"), null, null),
        new com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate("B", "000B", "供应商000B", new BigDecimal("20"), null, null));
    assertThat(selector.select(scope, candidates).candidate().unitPrice()).isEqualByComparingTo("20");
    var before = all();
    assertThat(service.list("COMMERCIAL", 1, 20).total()).isEqualTo(3);
    assertThat(all()).isEqualTo(before);
    observer.committed.clear();
    assertThat(service.voidBatch("COMMERCIAL", batch, 3, "finance").voidedRows()).isEqualTo(3);
    assertThat(all()).hasSameSizeAs(before);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_supplier_supply_ratio WHERE is_active=1 AND material_code IN ('000M','NEW')", Integer.class)).isZero();
    assertThat(jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE material_code='OTHER'")).isEqualTo(untouched);
    assertThat(selector.select(scope, candidates).candidate()).isNull();
    assertThat(selector.selectPrepared(scope, candidates,
        selector.prepareRatios("COMMERCIAL", Set.of("000M"), scope.pricingDate()).getOrDefault("000M", List.of()), null).candidate()).isNull();
    assertThat(sql.getMapper(SupplierSupplyRatioMapper.class).currentRelations("COMMERCIAL", scope.pricingDate(), List.of("000M", "NEW"))).isEmpty();
    assertThat(service.list("COMMERCIAL", 1, 20).records().stream().filter(r -> r.batchNo().equals(batch)).findFirst().orElseThrow().voided()).isTrue();
    assertThat(observer.committed).isEmpty(); // Discarding must not launch an automatic costing retry.
    var after = all();
    assertThatThrownBy(() -> service.voidBatch("COMMERCIAL", batch, 3, "finance")).hasMessageContaining("已无生效数据");
    assertThat(all()).isEqualTo(after);
    var corrected = save(row("000A", "0.9"), row("000B", "0.1"));
    assertThat(corrected.getInsertedRows()).isEqualTo(2);
    assertThat(corrected.getBatchNo()).isNotEqualTo(batch);
    assertThat(selector.select(scope, candidates).candidate().unitPrice()).isEqualByComparingTo("10");
  }

  @Test void voidDisablesReusableSelectionsIncludingPriorMonthAndTheirDependencies() {
    String batch = save(row("NEW", "ONLY", "1")).getBatchNo();
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var codec = new com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec(new ObjectMapper());
    String selected = codec.encode(Map.of("source", Map.of("selectionRule", "RATIO_MAX", "ratios", List.of())));
    String plain = codec.encode(Map.of("source", Map.of()));
    String none = codec.encode(Map.of("dependencies", List.of()));
    String dependency = codec.encode(Map.of("dependencies", List.of(Map.of("monthlyPriceId", 1))));
    for (var price : List.of(
        List.of(1, "NEW", "COMMERCIAL", month, selected, none),
        List.of(2, "PARENT", "COMMERCIAL", month, plain, dependency),
        List.of(3, "OTHER", "COMMERCIAL", month, selected, none),
        List.of(4, "NEW", "HOUSEHOLD", month, selected, none),
        List.of(5, "NEW", "COMMERCIAL", java.time.YearMonth.parse(month).minusMonths(1).toString(), selected, none),
        List.of(6, "NEW", "COMMERCIAL", java.time.YearMonth.parse(month).plusMonths(1).toString(), selected, none))) {
      jdbc.update("INSERT INTO lp_material_monthly_price (id,material_code,business_unit_type,pricing_month,source_evidence_json,first_use_json) VALUES (?,?,?,?,?,?)", price.toArray());
    }
    var evidenceBefore = jdbc.queryForList("SELECT id,source_evidence_json,first_use_json FROM lp_material_monthly_price ORDER BY id");
    context.getBean(SupplierSupplyRatioVoidService.class).voidBatch("COMMERCIAL", batch, 1, "finance");
    assertThat(jdbc.queryForList("SELECT disabled FROM lp_material_monthly_price ORDER BY id", Integer.class)).containsExactly(1, 1, 0, 0, 1, 1);
    assertThat(jdbc.queryForList("SELECT id,source_evidence_json,first_use_json FROM lp_material_monthly_price ORDER BY id")).isEqualTo(evidenceBefore);
  }

  @Test void sameFilenameLaterImportAndManualUpdatesRemainWhileLegacyBatchCanBeDiscarded() {
    String old = save(row("000A", "0.6"), row("000B", "0.4"), row("NEW", "ONLY", "1")).getBatchNo();
    String later = save(row("000A", "0.9"), row("000B", "0.1")).getBatchNo();
    var current = current("000A");
    var service = context.getBean(SupplierSupplyRatioVoidService.class);
    assertThat(service.list("COMMERCIAL", 1, 20).records()).hasSize(2);
    assertThat(service.list("COMMERCIAL", 1, 1).records().getFirst().batchNo()).isEqualTo(later);
    var before = all();
    assertThatThrownBy(() -> service.voidBatch("COMMERCIAL", old, 3, "finance")).hasMessageContaining("条数已变化");
    assertThat(all()).isEqualTo(before);
    jdbc.update("DELETE FROM lp_business_change_log"); // Old imports have batch ownership but no audit history.
    service.voidBatch("COMMERCIAL", old, 1, "finance");
    assertThat(current("000A")).isEqualTo(current);
    edit(currentId("000A"), "0.8", null);
    var manuallyEdited = current("000A");
    service.voidBatch("COMMERCIAL", later, 1, "finance");
    assertThat(current("000A")).isEqualTo(manuallyEdited);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_supplier_supply_ratio WHERE is_active=1", Integer.class)).isEqualTo(1);
    auth("HOUSEHOLD");
    assertThatThrownBy(() -> service.list("COMMERCIAL", 1, 20)).hasMessageContaining("其他业务单元");
    assertThat(service.list("HOUSEHOLD", 1, 20).total()).isZero();
    assertThatThrownBy(() -> service.voidBatch("HOUSEHOLD", later, 1, "finance")).hasMessageContaining("已无生效数据");
  }

  @Test void voidRollsBackAllRowsWhenSecondAuditWriteFails() {
    String batch = save(row("000A", "0.6"), row("000B", "0.4")).getBatchNo();
    var service = context.getBean(SupplierSupplyRatioVoidService.class);
    var before = all();
    int beforeLogs = logs();
    jdbc.execute("""
        CREATE TRIGGER ssr_void_fail BEFORE INSERT ON lp_business_change_log FOR EACH ROW
        BEGIN IF NEW.change_source='FINANCE_VOID' AND JSON_UNQUOTE(JSON_EXTRACT(NEW.after_value,'$.supplierCode'))='000B'
          THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='void audit failure'; END IF; END
        """);
    try {
      assertThatThrownBy(() -> service.voidBatch("COMMERCIAL", batch, 2, "finance")).hasStackTraceContaining("void audit failure");
    } finally { jdbc.execute("DROP TRIGGER ssr_void_fail"); }
    assertThat(all()).isEqualTo(before);
    assertThat(logs()).isEqualTo(beforeLogs);
  }

  @Test void manualCorrectionKeepsOtherSuppliersAndOldValuesWithOneAuditedVersion() throws Exception {
    save(row("000A", "0.2"), row("000B", "0.8"), row("OTHER", "000C", "1"));
    var before = current("000A");
    var otherSupplier = current("000B");
    var otherMaterial = jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE material_code='OTHER'");
    observer.committed.clear();
    var edited = edit(currentId("000A"), "0.9", "无供货比例取最高价");
    assertThat(edited.getId()).isNotEqualTo(before.get("id"));
    assertThat(edited.getSourceType()).isEqualTo("MANUAL");
    assertThat(edited.getSupplyRatio()).isEqualByComparingTo("0.9");
    assertThat(edited.getImportFileName()).isNull();
    assertThat(current("000B")).isEqualTo(otherSupplier);
    assertThat(jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE material_code='OTHER'")).isEqualTo(otherMaterial);
    assertThat(jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE id=?",before.get("id")))
        .containsEntry("supply_ratio",new BigDecimal("0.200000")).containsEntry("is_active",0);
    var log = queries.changes("000M", "000A", edited.getSourceBatchNo(), 1, 20, "COMMERCIAL").records().getFirst();
    assertThat(log.previousVersionId()).isEqualTo(before.get("id"));
    assertThat(log.changedByName()).isEqualTo("finance-editor");
    assertThat(new ObjectMapper().readTree(log.beforeValue()).path("supplyRatio").decimalValue()).isEqualByComparingTo("0.2");
    assertThat(observer.committed).hasSize(1);
  }

  @Test void manualZeroAndBlankAreDifferentAndUnchangedSaveDoesNotCreateHistory() {
    save(row("000A", "0.2"));
    var zero = edit(currentId("000A"), "0", null);
    assertThat(current("000A").get("supply_ratio")).isEqualTo(new BigDecimal("0.000000"));
    var blank = edit(zero.getId(), null, null);
    assertThat(current("000A").get("supply_ratio")).isNull();
    var before = all(); int count = logs(); int events = observer.committed.size();
    assertThat(edit(blank.getId(), null, "  ").getId()).isEqualTo(blank.getId());
    assertThat(all()).isEqualTo(before); assertThat(logs()).isEqualTo(count);
    assertThat(observer.committed).hasSize(events);
  }

  @Test void manualCorrectionRejectsStaleMissingCrossUnitAndInvalidValuesWithoutChanges() {
    save(row("000A", "0.2")); long stale = currentId("000A");
    edit(stale, "0.3", null);
    var before = all(); int count = logs();
    assertThatThrownBy(() -> edit(stale,"0.4",null)).hasMessageContaining("刷新");
    assertThatThrownBy(() -> edit(-1,"0.4",null)).hasMessageContaining("不存在");
    for (String ratio : List.of("-0.1", "1.1", "0.1234567"))
      assertThatThrownBy(() -> edit(currentId("000A"),ratio,null)).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> edit(currentId("000A"),"0.4","x".repeat(256))).hasMessageContaining("255");
    long id = currentId("000A"); auth("HOUSEHOLD");
    assertThatThrownBy(() -> edit(id,"0.4",null)).hasMessageContaining("不存在");
    assertThat(all()).isEqualTo(before); assertThat(logs()).isEqualTo(count);
  }

  @Test void manualCorrectionRollsBackRetirementAndInsertIfAuditFails() {
    save(row("000A", "0.2")); var before = all(); int count = logs();
    observer.committed.clear();
    jdbc.execute("CREATE TRIGGER ssr_edit_fail BEFORE INSERT ON lp_business_change_log FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='edit audit failure'");
    try {
      assertThatThrownBy(() -> edit(currentId("000A"),"0.4",null)).hasStackTraceContaining("edit audit failure");
      assertThat(all()).isEqualTo(before); assertThat(logs()).isEqualTo(count);
      assertThat(observer.committed).isEmpty();
    } finally { jdbc.execute("DROP TRIGGER ssr_edit_fail"); }
  }

  @Test void concurrentManualCorrectionsAcceptOnlyOneAndImportMakesTheOldEditorStale() throws Exception {
    save(row("000A", "0.2"),row("000B", "0.8")); long id = currentId("000A");
    var ready = new CountDownLatch(2); var start = new CountDownLatch(1);
    var pool = Executors.newFixedThreadPool(2);
    try {
      var futures = new ArrayList<Future<Boolean>>();
      for (String value : List.of("0.4","0.6")) futures.add(pool.submit(() -> {
        auth("COMMERCIAL"); ready.countDown(); start.await();
        try { edit(id,value,null);return true; }
        catch (IllegalArgumentException conflict) { assertThat(conflict).hasMessageContaining("刷新");return false; }
        finally { SecurityContextHolder.clearContext(); }
      }));
      assertThat(ready.await(5,TimeUnit.SECONDS)).isTrue(); start.countDown();
      assertThat(List.of(futures.get(0).get(15,TimeUnit.SECONDS),futures.get(1).get(15,TimeUnit.SECONDS)))
          .containsExactlyInAnyOrder(true,false);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_supplier_supply_ratio WHERE supplier_code='000A' AND is_active=1",Integer.class)).isEqualTo(1);
    } finally { pool.shutdownNow(); }
    long beforeImport = currentId("000A");
    save(row("000A","0.9"),row("000B","0.1"));
    var imported = all();
    assertThatThrownBy(() -> edit(beforeImport,"0.7",null)).hasMessageContaining("刷新");
    assertThat(all()).isEqualTo(imported);
  }

  @Test void selectionImmediatelyUsesManualRatioRuleAndZeroWithdrawal() {
    save(row("000A", "0.2"),row("000B", "0.8"));
    var selector = new com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService(sql.getMapper(SupplierSupplyRatioMapper.class),null);
    var scope = new com.sanhua.marketingcost.service.pricing.SupplierPriceScope("COMMERCIAL","TEST",null,"2026-11",java.time.LocalDate.of(2026,11,8),"210","000M","FIXED");
    var candidates = List.of(new com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate("A","000A","供应商000A",new BigDecimal("10"),null,null),new com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate("B","000B","供应商000B",new BigDecimal("20"),null,null));
    assertThat(selector.select(scope,candidates).candidate().unitPrice()).isEqualByComparingTo("20");
    edit(currentId("000A"),"0.9",null);
    assertThat(selector.select(scope,candidates).candidate().unitPrice()).isEqualByComparingTo("10");
    edit(currentId("000A"),null,"无供货比例取最高价"); edit(currentId("000B"),null,null);
    assertThat(selector.select(scope,candidates).rule()).isEqualTo("CONFIGURED_HIGH");
    edit(currentId("000B"),"0",null);
    assertThat(selector.select(scope,candidates).candidate().unitPrice()).isEqualByComparingTo("10");
    edit(currentId("000A"),null,null);
    assertThat(current("000A").get("selection_rule")).isNull();
  }
  static byte[] workbook(SupplierSupplyRatioExcelRow... rows) throws Exception {
    try(var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()){
      var sheet=book.createSheet("供货比例");var header=sheet.createRow(0);String[] labels={"物料代码","物料名称","型号","单位","物料形态属性","供应商","供应商代码","供货比例","取价规则"};for(int i=0;i<labels.length;i++)header.createCell(i).setCellValue(labels[i]);
      for(int i=0;i<rows.length;i++){var r=rows[i];var x=sheet.createRow(i+1);String[] values={r.getMaterialCode(),r.getMaterialName(),r.getSpecModel(),r.getUnit(),r.getMaterialShape(),r.getSupplierName(),r.getSupplierCode()};for(int n=0;n<values.length;n++)if(values[n]!=null)x.createCell(n).setCellValue(values[n]);if(r.getSupplyRatio()!=null)x.createCell(7).setCellValue(r.getSupplyRatio().doubleValue());if(r.getSelectionRule()!=null)x.createCell(8).setCellValue(r.getSelectionRule());}
      book.write(out);return out.toByteArray();
    }
  }
  @Test void configuredHighestRoundTripsThroughImportVersioningAndActualMapper() throws Exception {
    var a=row("000A",null); var b=row("000B",null); save(a,b);
    var old=current("000A");
    a.setSelectionRule("无供货比例，取最高价");
    var bytes=workbook(a,b);
    var imported=imports.importExcel(new ByteArrayInputStream(bytes),"configured.xlsx","COMMERCIAL","finance",null);
    assertThat(imported.getChangedRelations()).isEqualTo(1);
    assertThat(current("000A").get("selection_rule")).isEqualTo(a.getSelectionRule());
    assertThat(jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE id=?",old.get("id")))
        .containsEntry("selection_rule",null).containsEntry("is_active",0);
    var saved=all();
    assertThat(imports.importExcel(new ByteArrayInputStream(bytes),"configured.xlsx","COMMERCIAL","finance",null).getUnchangedRows()).isEqualTo(2);
    assertThat(all()).isEqualTo(saved);
    var selector=new com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService(sql.getMapper(SupplierSupplyRatioMapper.class),null);
    var scope=new com.sanhua.marketingcost.service.pricing.SupplierPriceScope("COMMERCIAL","TEST",null,"2026-11",java.time.LocalDate.of(2026,11,8),"210","000M","FIXED");
    var candidates=List.of(new com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate("A","000A","供应商000A",new BigDecimal("10"),null,null),new com.sanhua.marketingcost.service.pricing.SupplierPriceCandidate("B","000B","供应商000B",new BigDecimal("20"),null,null));
    assertThat(selector.select(scope,candidates).candidate().unitPrice()).isEqualByComparingTo("20");
    assertThat(selector.selectPrepared(scope,candidates,selector.prepareRatios("COMMERCIAL",Set.of("000M"),scope.pricingDate()).get("000M"),null).rule()).isEqualTo("CONFIGURED_HIGH");
    jdbc.update("UPDATE lp_supplier_supply_ratio SET effective_to='2026-10-31' WHERE material_code='000M' AND selection_rule IS NOT NULL");
    assertThat(selector.select(scope,candidates).candidate()).isNull();
    jdbc.update("UPDATE lp_supplier_supply_ratio SET effective_to=NULL,business_unit_type='HOUSEHOLD' WHERE material_code='000M' AND selection_rule IS NOT NULL");
    assertThat(selector.select(scope,candidates).candidate()).isNull();
    a.setSelectionRule(null); save(a,b);
    assertThat(current("000A").get("selection_rule")).isNull();
    assertThat(selector.select(scope,candidates).candidate()).isNull();
  }

  @Test void importedMaterialReplacesItsSupplierSetAndUnmentionedMaterialCarriesForward() {
    save(row("000A","0.6"),row("000B","0.4"),row("OTHER","000D","1"));
    var other=jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE material_code='OTHER'");
    var result=save(row("000C","1"));
    assertThat(result.getNewRelations()).isEqualTo(1);
    assertThat(result.getDeactivatedRows()).isEqualTo(2);
    assertThat(jdbc.queryForList("SELECT supplier_code FROM lp_supplier_supply_ratio WHERE material_code='000M' AND is_active=1",String.class)).containsExactly("000C");
    assertThat(jdbc.queryForList("SELECT supply_ratio FROM lp_supplier_supply_ratio WHERE material_code='000M' AND is_active=0 ORDER BY id",BigDecimal.class)).containsExactly(new BigDecimal("0.600000"),new BigDecimal("0.400000"));
    assertThat(jdbc.queryForMap("SELECT * FROM lp_supplier_supply_ratio WHERE material_code='OTHER'")).isEqualTo(other);
    assertThat(logs()).isEqualTo(6);
  }
  @Test void removalOnlyImportIsLoggedAndRepeatedFileIsANoOp() throws Exception {
    save(row("000A","0.6"),row("000B","0.4"));
    observer.committed.clear();
    var result=imports.importExcel(new ByteArrayInputStream(workbook(row("000A","0.6"))),"replace.xlsx","COMMERCIAL","finance",null);
    assertThat(result.getUnchangedRows()).isEqualTo(1);
    assertThat(result.getInsertedRows()).isZero();
    assertThat(result.getDeactivatedRows()).isEqualTo(1);
    assertThat(result.getBatchNo()).isNotNull();
    var removed=queries.changes("000M","000B",result.getBatchNo(),1,20,null).records().getFirst();
    assertThat(removed.importFileName()).isEqualTo("replace.xlsx");
    assertThat(new ObjectMapper().readTree(removed.afterValue()).path("isActive").asInt()).isZero();
    assertThat(observer.committed).hasSize(1);
    var before=all();int count=logs();
    assertThat(save(row("000A","0.6")).getBatchNo()).isNull();
    assertThat(all()).isEqualTo(before);assertThat(logs()).isEqualTo(count);
    assertThat(observer.committed).hasSize(1);
  }

  @Test void unnamedWorkbookImportsIdempotentlyAndLaterCodeKeepsOneCurrentRelationship() throws Exception {
    var a=row(null,"0.85");a.setSupplierName("供应商甲");
    var b=row(null,"0.15");b.setSupplierName("供应商乙");
    byte[] file=workbook(a,b);
    var first=imports.importExcel(new ByteArrayInputStream(file),"names.xlsx","COMMERCIAL","finance",null);
    assertThat(first.getInsertedRows()).isEqualTo(2);
    var original=all();
    assertThat(imports.importExcel(new ByteArrayInputStream(file),"names.xlsx","COMMERCIAL","finance",null).getUnchangedRows()).isEqualTo(2);
    assertThat(all()).isEqualTo(original);
    a.setSupplierCode("000A");
    assertThat(save(a,b).getChangedRelations()).isEqualTo(1);
    assertThat(current("000A").get("supplier_name")).isEqualTo("供应商甲");
    a.setSupplierCode(null);
    assertThat(save(a,b).getUnchangedRows()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_supplier_supply_ratio WHERE is_active=1",Integer.class)).isEqualTo(2);
  }
  @Test void replacingSupplierSetRetiresOmittedCAndRecordsExactPreviousAndNextVersions() throws Exception {
    save(row("000A","0.5"),row("000B","0.3"),row("000C","0.2"));var c=current("000C");var a=current("000A");
    var result=save(row("000A","0.4"),row("000B","0.4"));assertThat(result.getChangedRelations()).isEqualTo(2);
    assertThat(result.getRemovedRelations()).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT is_active FROM lp_supplier_supply_ratio WHERE id=?",Integer.class,c.get("id"))).isZero();
    var page=queries.changes("000M","000A",result.getBatchNo(),1,20,null);assertThat(page.total()).isEqualTo(1);var log=page.records().getFirst();
    assertThat(log.previousVersionId()).isEqualTo(((Number)a.get("id")).longValue());assertThat(log.versionId()).isEqualTo(((Number)current("000A").get("id")).longValue());
    var json=new ObjectMapper();assertThat(json.readTree(log.beforeValue()).get("supplyRatio").decimalValue()).isEqualByComparingTo("0.5");assertThat(json.readTree(log.afterValue()).get("supplyRatio").decimalValue()).isEqualByComparingTo("0.4");
    assertThat(log.changedByName()).isEqualTo("mrp02-finance");assertThat(log.importFileName()).isEqualTo("controlled-ratio.xlsx");assertThat(log.changedAt()).isNotNull();
    assertThat(jdbc.queryForObject("SELECT supply_ratio FROM lp_supplier_supply_ratio WHERE id=?",BigDecimal.class,log.previousVersionId())).isEqualByComparingTo("0.5");
  }
  @Test void theSameWorkbookTwiceProducesNoNewVersionLogOrCommitEvent() throws Exception {
    byte[] file=workbook(row("000A","0.6"),row("000B",null));imports.importExcel(new ByteArrayInputStream(file),"same.xlsx","COMMERCIAL","finance",null);var original=all();int events=observer.committed.size();
    var result=imports.importExcel(new ByteArrayInputStream(file),"same.xlsx","COMMERCIAL","finance",null);
    assertThat(result.getUnchangedRows()).isEqualTo(2);assertThat(result.getInsertedRows()).isZero();assertThat(result.getBatchNo()).isNull();assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(2);assertThat(observer.committed).hasSize(events);
  }
  @Test void increaseDecreaseZeroAndBlankCreateOnlyActualChangedVersions() throws Exception {
    save(row("000A","0.4"));for(String value:List.of("0.6","0.2","0"))save(row("000A",value));
    assertThat((BigDecimal)current("000A").get("supply_ratio")).isEqualByComparingTo("0");save(row("000A",null));assertThat(current("000A").get("supply_ratio")).isNull();assertThat(logs()).isEqualTo(5);
    var latest=queries.changes("000M","000A",null,1,20,null).records().getFirst();var json=new ObjectMapper();assertThat(json.readTree(latest.beforeValue()).get("supplyRatio").decimalValue()).isEqualByComparingTo("0");assertThat(json.readTree(latest.afterValue()).get("supplyRatio").isNull()).isTrue();
    assertThat(save(row("000A",null)).getUnchangedRows()).isEqualTo(1);assertThat(logs()).isEqualTo(5);
  }
  @Test void leadingZerosAndNullAndZeroSurviveTheActualWorkbookParser() throws Exception {
    imports.importExcel(new ByteArrayInputStream(workbook(row("000001","000010",null),row("000001","000011","0"))),"zeros.xlsx","COMMERCIAL","finance",null);
    assertThat(jdbc.queryForList("SELECT material_code FROM lp_supplier_supply_ratio",String.class)).containsOnly("000001");
    assertThat(jdbc.queryForList("SELECT supplier_code FROM lp_supplier_supply_ratio ORDER BY supplier_code",String.class)).containsExactly("000010","000011");
    assertThat(jdbc.queryForObject("SELECT supply_ratio FROM lp_supplier_supply_ratio WHERE supplier_code='000010'",BigDecimal.class)).isNull();assertThat(jdbc.queryForObject("SELECT supply_ratio FROM lp_supplier_supply_ratio WHERE supplier_code='000011'",BigDecimal.class)).isEqualByComparingTo("0");
  }
  @Test void identicalDuplicatesMergeAndConflictingDuplicatesPreserveAllRows() throws Exception {
    var result=imports.importExcel(new ByteArrayInputStream(workbook(row("000A","0.5"),row("000A","0.50"))),"duplicate.xlsx","COMMERCIAL","finance",null);assertThat(result.getDuplicateRows()).isEqualTo(1);assertThat(logs()).isEqualTo(1);var original=all();
    assertThatThrownBy(()->imports.importExcel(new ByteArrayInputStream(workbook(row("000A","0.5"),row("000A","0.6"))),"conflict.xlsx","COMMERCIAL","finance",null)).hasMessageContaining("冲突");assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(1);
  }
  @Test void anyInvalidWorkbookRowRollsBackTheEntireImportBeforeWrites() throws Exception {
    save(row("000A","0.5"));var original=all();
    assertThatThrownBy(()->imports.importExcel(new ByteArrayInputStream(workbook(row("000A","0.6"),row("000B","1.1"))),"invalid.xlsx","COMMERCIAL","finance",null)).hasMessageContaining("第3行");assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(1);
    assertThatThrownBy(()->save(row("000A","0.1234567"))).hasMessageContaining("最多6位");assertThat(all()).isEqualTo(original);
  }
  @Test void lateAuditFailureRollsBackRetirementVersionsAndEarlierLogs() {
    save(row("000A","0.5"),row("000B","0.5"));var original=all();int events=observer.committed.size();
    jdbc.execute("CREATE TRIGGER mrp02_log_failure BEFORE INSERT ON lp_business_change_log FOR EACH ROW BEGIN IF NEW.after_value LIKE '%000B%' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MRP02_LOG_ROLLBACK'; END IF; END");
    try{assertThatThrownBy(()->save(row("000A","0.4"),row("000B","0.6"))).hasStackTraceContaining("MRP02_LOG_ROLLBACK");}finally{jdbc.execute("DROP TRIGGER mrp02_log_failure");}
    assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(2);assertThat(observer.committed).hasSize(events);
    assertThat(save(row("000A","0.4"),row("000B","0.6")).getChangedRelations()).isEqualTo(2);
  }
  @Test void lateVersionFailureAlsoRollsBackPreviousRowsAndLogs() {
    save(row("000A","0.5"));var original=all();
    jdbc.execute("CREATE TRIGGER mrp02_row_failure BEFORE INSERT ON lp_supplier_supply_ratio FOR EACH ROW BEGIN IF NEW.supplier_code='000B' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MRP02_ROW_ROLLBACK'; END IF; END");
    try{assertThatThrownBy(()->save(row("000A","0.4"),row("000B","0.6"))).hasStackTraceContaining("MRP02_ROW_ROLLBACK");}finally{jdbc.execute("DROP TRIGGER mrp02_row_failure");}
    assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(1);
  }
  @Test void removalAuditFailureRollsBackBothNewValuesAndRetirements() {
    save(row("000A","0.5"),row("000B","0.5"));var original=all();int events=observer.committed.size();
    jdbc.execute("CREATE TRIGGER ratio_removal_failure BEFORE INSERT ON lp_business_change_log FOR EACH ROW BEGIN IF NEW.idempotency_key LIKE 'SUPPLIER_RATIO_REPLACED:%' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='REMOVAL_ROLLBACK'; END IF; END");
    try { assertThatThrownBy(()->save(row("000A","1"))).hasStackTraceContaining("REMOVAL_ROLLBACK"); }
    finally { jdbc.execute("DROP TRIGGER ratio_removal_failure"); }
    assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(2);assertThat(observer.committed).hasSize(events);
  }
  @Test void reimportingLegacyDatedRatioCreatesTheNewOpenEndedCurrentVersion() {
    save(row("000A","1"));
    jdbc.update("UPDATE lp_supplier_supply_ratio SET effective_from='2026-01-01',effective_to='2026-03-31' WHERE material_code='000M'");
    var result=save(row("000A","1"));
    assertThat(result.getChangedRelations()).isEqualTo(1);
    assertThat(current("000A").get("effective_from")).isNull();assertThat(current("000A").get("effective_to")).isNull();
    assertThat(jdbc.queryForObject("SELECT effective_to FROM lp_supplier_supply_ratio WHERE is_active=0",java.sql.Date.class)).isEqualTo(java.sql.Date.valueOf("2026-03-31"));
  }
  @Test void concurrentMaterialReplacementsNeverCombineTwoSupplierSets() throws Exception {
    save(row("000A","1"));
    concurrent(2,i->i==0?save(row("000B","0.6"),row("000C","0.4")):save(row("000D","1")));
    var current=jdbc.queryForList("SELECT supplier_code FROM lp_supplier_supply_ratio WHERE is_active=1 ORDER BY supplier_code",String.class);
    assertThat(current).isIn(List.of("000B","000C"),List.of("000D"));
    assertThat(observer.committed).hasSize(3);
  }
  @Test void eightConcurrentFirstImportsPersistOneCurrentVersionAndOneLog() throws Exception {
    concurrent(8,i->save(row("000A","0.5")));assertThat(all()).hasSize(1);assertThat(logs()).isEqualTo(1);assertThat(observer.committed).hasSize(1);
  }
  @Test void concurrentUpdatesToTheSameRelationProduceOneVersionForTheSameValue() throws Exception {
    save(row("000A","0.5"));concurrent(8,i->save(row("000A","0.8")));assertThat(all()).hasSize(2);assertThat(logs()).isEqualTo(2);assertThat((BigDecimal)current("000A").get("supply_ratio")).isEqualByComparingTo("0.8");
  }
  @Test void concurrentDifferentValuesKeepAContinuousPreviousVersionChain() throws Exception {
    save(row("000A","0.5"));concurrent(2,i->save(row("000A",i==0?"0.6":"0.7")));
    var rows=all();assertThat(rows).hasSize(3);var history=queries.changes("000M","000A",null,1,20,null).records();assertThat(history).hasSize(3);
    assertThat(history.get(0).previousVersionId()).isEqualTo(history.get(1).versionId());assertThat(history.get(1).previousVersionId()).isEqualTo(history.get(2).versionId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_supplier_supply_ratio WHERE is_active=1",Integer.class)).isEqualTo(1);
  }
  interface ConcurrentImport { Object run(int index); }
  static void concurrent(int count,ConcurrentImport task) throws Exception {
    var barrier=new CyclicBarrier(count);try(var pool=Executors.newFixedThreadPool(count)){
      var futures=new ArrayList<Future<?>>();for(int i=0;i<count;i++){final int index=i;futures.add(pool.submit(()->{auth("COMMERCIAL");try{barrier.await(10,TimeUnit.SECONDS);return task.run(index);}finally{SecurityContextHolder.clearContext();}}));}
      for(var f:futures)f.get(35,TimeUnit.SECONDS);
    }
  }
  @Test void separateUnitsKeepIndependentVersionsAndHistoryAndRejectCrossUnitRequests() {
    save(row("000A","0.5"));auth("HOUSEHOLD");save(row("000A","0.7"));
    assertThat(queries.page("000M",null,null,null,"000A",null,null,1,1,20,null).getRecords()).hasSize(1).allSatisfy(r->assertThat(r.getBusinessUnitType()).isEqualTo("HOUSEHOLD"));
    assertThat(queries.changes("000M","000A",null,1,20,null).total()).isEqualTo(1);
    assertThatThrownBy(()->imports.importRows(List.of(row("000A","0.9")),"cross.xlsx","COMMERCIAL","finance")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThatThrownBy(()->queries.changes(null,null,null,1,20,"COMMERCIAL")).isInstanceOf(org.springframework.security.access.AccessDeniedException.class);
    assertThat(logs()).isEqualTo(2);
  }
  @Test void currentHistoryAndBatchFiltersReconcileWithoutChangingAnyRows() {
    var first=save(row("000A","0.5"),row("000B","0.5"));var changed=save(row("000A","0.6"));var original=all();
    assertThat(queries.page("000M",null,null,null,null,null,null,1,1,20,null).getTotal()).isEqualTo(1);
    assertThat(queries.page("000M",null,null,null,null,null,null,0,1,20,null).getTotal()).isEqualTo(2);
    assertThat(queries.page(null,null,null,null,null,first.getBatchNo(),null,null,1,20,null).getTotal()).isEqualTo(2);
    assertThat(queries.changes(null,null,changed.getBatchNo(),1,20,null).total()).isEqualTo(2);assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(4);
  }
  @Test void metadataChangesAreVersionedButFileOrDecimalScaleChangesAreNot() {
    save(row("000A","0.6"));var changed=row("000A","0.600000");changed.setUnit("套");assertThat(save(changed).getChangedRelations()).isEqualTo(1);var original=all();
    assertThat(imports.importRows(List.of(changed),"renamed.xlsx","COMMERCIAL","another-finance").getUnchangedRows()).isEqualTo(1);assertThat(all()).isEqualTo(original);assertThat(logs()).isEqualTo(2);
  }
  @Test void newVersionsNeedNoDatesAndUnrelatedHistoricalRowsAreNotBackfilled() {
    jdbc.update("INSERT INTO lp_supplier_supply_ratio(material_code,material_name,spec_model,supplier_code,supplier_name,supply_ratio,source_batch_no,is_active) VALUES('LEGACY','旧物料','SPEC','OLD','旧供应商',0.2,'old-batch',0)");var old=all().getFirst();
    save(row("000A","0.5"));assertThat(current("000A").get("effective_from")).isNull();assertThat(current("000A").get("effective_to")).isNull();assertThat(all().getFirst()).isEqualTo(old);assertThat(queries.changes("LEGACY",null,null,1,20,null).total()).isZero();
  }
  @Test void duplicateExistingCurrentVersionsAreReportedWithoutDeletingHistory() {
    save(row("000A","0.5"));jdbc.update("INSERT INTO lp_supplier_supply_ratio(material_code,material_name,spec_model,supplier_code,supplier_name,supply_ratio,source_batch_no) VALUES('000M','物料000M','SPEC','000A','供应商000A',0.3,'legacy-duplicate')");var old=all();assertThatThrownBy(()->save(row("000A","0.6"))).hasMessageContaining("多个当前版本");assertThat(all()).isEqualTo(old);assertThat(logs()).isEqualTo(1);
  }
  @Test void importPublishesOnlyChangedMaterialsAfterCommit() {
    save(row("000M","000A","0.5"));observer.committed.clear();
    save(row("000M","000A","0.50"),row("000N","000C","0.2"));assertThat(observer.committed).hasSize(1);assertThat(observer.committed.getFirst().materialCodes()).containsExactly("000N");
  }
  @Test void financePermissionPatchPreservesRetiredAndOtherRolesAndIsIdempotent() {
    jdbc.execute("CREATE TABLE sys_role(role_id BIGINT PRIMARY KEY,role_key VARCHAR(64),status CHAR(1),del_flag CHAR(1))");
    jdbc.execute("CREATE TABLE sys_menu(menu_id BIGINT PRIMARY KEY,parent_id BIGINT,perms VARCHAR(128))");
    jdbc.execute("CREATE TABLE sys_role_menu(role_id BIGINT,menu_id BIGINT,PRIMARY KEY(role_id,menu_id))");
    jdbc.update("INSERT INTO sys_role VALUES(4,'finance_reviewer','0','2'),(13,'finance_reviewer','0','0'),(14,'finance_reviewer','1','0'),(11,'bu_staff','0','0')");
    jdbc.update("INSERT INTO sys_menu VALUES(1,5,'base:supplier-supply-ratio:list'),(2,1,'base:supplier-supply-ratio:import'),(3,0,'unrelated:permission'),(5,6,NULL),(6,0,NULL),(7,1,'base:supplier-supply-ratio:edit')");
    jdbc.update("INSERT INTO sys_role_menu VALUES(4,1),(11,3),(13,6)");
    var patch=new ResourceDatabasePopulator(new ClassPathResource("db/V349__supplier_ratio_finance_import_permission.sql"));
    patch.execute(ds);patch.execute(ds);
    assertThat(jdbc.queryForList("SELECT menu_id FROM sys_role_menu WHERE role_id=13 ORDER BY menu_id",Long.class)).containsExactly(1L,2L,5L,6L);
    assertThat(jdbc.queryForList("SELECT menu_id FROM sys_role_menu WHERE role_id=4 ORDER BY menu_id",Long.class)).containsExactly(1L);
    assertThat(jdbc.queryForList("SELECT menu_id FROM sys_role_menu WHERE role_id=14",Long.class)).isEmpty();
    assertThat(jdbc.queryForList("SELECT menu_id FROM sys_role_menu WHERE role_id=11",Long.class)).containsExactly(3L);
  }
}
