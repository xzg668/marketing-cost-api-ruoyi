package com.sanhua.marketingcost.service.pricing.inquiry;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.mapper.monthly.*;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.utility.MountableFile;

@Tag("integration")
class MonthlyInquiryPriceIntegrationTest {
  static final InquiryDatabaseTestSupport db = new InquiryDatabaseTestSupport();
  static MonthlyInquiryPriceSource source;
  static MonthlyMaterialPriceService prices;
  static MonthlyPriceDocumentCodec codec;

  @BeforeAll
  static void start() throws Exception {
    db.start();
    db.jdbc.execute("CREATE TABLE lp_quote_tech_data_version(id BIGINT PRIMARY KEY)");
    new ResourceDatabasePopulator(
            new ClassPathResource("monthly-pricing/fixed-source-schema.sql"),
            new ClassPathResource("monthly-pricing/pre-v342-schema.sql"))
        .execute(db.jdbc.getDataSource());
    db.jdbc.execute(
        "CREATE TABLE lp_material_master_raw(id BIGINT AUTO_INCREMENT PRIMARY KEY,organization_code"
            + " VARCHAR(32),material_code VARCHAR(64),material_model VARCHAR(512),material_spec"
            + " VARCHAR(512),active_flag INT DEFAULT 1)");
    for (String script :
        List.of(
            "V342__monthly_material_price_storage.sql",
            "V344__monthly_material_price_single_table.sql",
            "V354__invoice_price_import.sql","V360__finance_correction_monthly_price.sql","V364__household_inquiry_header_schema.sql","V365__household_monthly_source_revision.sql","V372__monthly_price_disable.sql","V366__household_model_specification_match.sql")) {
      db.mysql.copyFileToContainer(
          MountableFile.forClasspathResource("db/" + script), "/tmp/inquiry-monthly.sql");
      var result =
          db.mysql.execInContainer(
              "sh",
              "-c",
              "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot --default-character-set=utf8mb4"
                  + " inquiry_pricing_test < /tmp/inquiry-monthly.sql");
      assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }
    var withdrawalSql = new ClassPathResource("db/V399__individual_price_withdrawal.sql")
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    for (String line : withdrawalSql.lines().toList()) {
      if (line.startsWith("ALTER TABLE ") && line.contains("row_voided")
          && !line.startsWith("ALTER TABLE lp_inquiry_rule ")) db.jdbc.execute(line);
    }
    // This focused schema has no costing tables for V369's triggers; use its actual identity constraint.
    db.jdbc.execute(new ClassPathResource("db/V369__bom_specification_price_matching.sql")
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8).split("DELIMITER", 2)[0].trim());
    for (var mapper :
        List.of(
            MonthlySupplierInputMapper.class,
            MonthlyPriceStorageMapper.class,
            MonthlyPriceLinkMapper.class)) db.sql.getConfiguration().addMapper(mapper);
    codec = new MonthlyPriceDocumentCodec(db.json);
    source =
        new MonthlyInquiryPriceSource(
            db.jdbc,
            db.repository,
            db.sql.getMapper(MonthlySupplierInputMapper.class),
            new SupplierPriceSelectionService(null, null),
            codec);
    var storage = new MonthlyPriceStorage(db.sql.getMapper(MonthlyPriceStorageMapper.class),
        codec, db.sql.getMapper(MonthlyPriceLinkMapper.class));
    prices = new MonthlyMaterialPriceService(storage, db.manager, codec,
        (context, requests, dependencies) -> source.read(context, requests));
    db.reimport = new InquiryReimportPrices(db.repository, db.monthly, storage, source, codec,
        new InquiryMonthlyPrices(storage, codec),
        org.mockito.Mockito.mock(com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies.class));
    db.service = new InquiryPriceService(db.repository, new InquiryWorkbookParser(), db.refresh, db.reimport, db.manager);
    db.publishFinance("2026-10", "CU_90000");
  }

  @AfterAll
  static void stop() {
    db.close();
  }

  @BeforeEach
  void clean() {
    db.clearInquiries();
    db.jdbc.update("DELETE FROM lp_supplier_supply_ratio");
    db.jdbc.update("DELETE FROM lp_material_master_raw");
  }

  static Context context() {
    return new Context(
        "COMMERCIAL",
        "INQUIRY-TEST",
        1L,
        "TOP",
        YearMonth.of(2026, 10),
        LocalDateTime.of(2026, 10, 31, 0, 0),
        "fixture",
        "210");
  }

  static MonthlyPriceRequest request(String code, String org, String unit) {
    return new MonthlyPriceRequest(
        new MonthlyPriceFamilyKey(
            context().month(), "COMMERCIAL", code, null, unit, "CNY", TaxBasis.EXCLUDED, null),
        org,
        NonCuConditions.empty(),
        BigDecimal.ONE);
  }

  static MonthlyPriceRequest specification(String sourceCode, String spec, String org, String unit) {
    return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(context().month(), "COMMERCIAL",
        sourceCode, spec, unit, "CNY", TaxBasis.EXCLUDED, null, true), org,
        NonCuConditions.empty(), BigDecimal.ONE);
  }

  static String code() {
    return "INQ-" + UUID.randomUUID().toString().substring(0, 12);
  }

  static byte[] fixedRows(String[]... rows) throws Exception {
    try (var book = new XSSFWorkbook();
        var bytes = new ByteArrayOutputStream()) {
      var s = book.createSheet("后来改名的询价");
      var header = s.createRow(0);
      String[] labels = {"料号", "规格型号", "供方名称", "价格类型", "批量价总价（元）", "不含税价格", "计量单位"};
      for (int i = 0; i < labels.length; i++) header.createCell(i).setCellValue(labels[i]);
      for (int i = 0; i < rows.length; i++) {
        var r = s.createRow(i + 1);
        for (int j = 0; j < rows[i].length; j++) r.createCell(j).setCellValue(rows[i][j]);
      }
      book.write(bytes);
      return bytes.toByteArray();
    }
  }

  static String[] fixed(String code, String model, String supplier, String price) {
    return new String[] {code.isEmpty() ? model : code, model, supplier, "固定价", price, "9999"};
  }

  static void material(String code, String org, String model, String specification) {
    db.jdbc.update(
        "INSERT INTO"
            + " lp_material_master_raw(organization_code,material_code,material_model,material_spec)"
            + " VALUES(?,?,?,?)",
        org,
        code,
        model,
        specification);
  }

  static void ratio(String code, String supplier, String name, String value) {
    db.jdbc.update(
        "INSERT INTO"
            + " lp_supplier_supply_ratio(business_unit_type,material_code,material_name,spec_model,supplier_name,supplier_code,supply_ratio,is_active,deleted,source_batch_no)"
            + " VALUES('COMMERCIAL',?,'物料','型号',?,?,?,1,0,'inquiry-test')",
        code,
        name,
        supplier,
        new BigDecimal(value));
  }

  static Selection selected(MonthlyPriceRequest request) {
    var result = source.read(context(), Set.of(request));
    assertThat(result.problems()).isEmpty();
    return result.values().get(request).selection();
  }

  @Test
  void codeMatchesWithoutDisplayRestrictionsAndOnlyAnAbsentBomCodeUsesSpecification()
      throws Exception {
    String material = code();
    material(material, "COMMERCIAL", "MODEL-X", "SPEC-Y");
    db.importFile(
        "2026-10",
        fixedRows(fixed("OTHER", "MODEL-X", "", "20"), fixed(material, "OTHER-MODEL", "", "10")));
    assertThat(selected(request(material, "210", "只")).fact().price()).isEqualByComparingTo("10");
    String other = code();
    material(other, "COMMERCIAL", "MODEL-X", "");
    var noSource = request(other, "210", "KG");
    assertThat(source.read(context(), Set.of(noSource)).problems().get(noSource).reason())
        .as("有料号不能回退到主数据型号或规格")
        .isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
    var fallback = selected(specification("OTHER", "MODEL-X", "210", "KG"));
    assertThat(fallback.fact().price()).isEqualByComparingTo("20");
    assertThat(fallback.fact().evidence().json()).contains("SPECIFICATION");
  }

  @Test
  void eachCodedMaterialUsesItsOwnSourcesAndSupplierRatios() throws Exception {
    String first = code(), second = code();
    material(first, "COMMERCIAL", "型号（X）", "");
    material(second, "PLATE", "型号(X)", "");
    db.importFile(
        "2026-10", fixedRows(fixed(first, "来源规格一", "浙江东信", "10"), fixed(first, "来源规格二", "另一供方", "20"), fixed(second, "来源规格三", "浙江东信", "10"), fixed(second, "来源规格四", "另一供方", "20")));
    ratio(first, "S001069", "浙江东信机械有限公司", "0.8");
    ratio(first, "S2", "另一供方有限公司", "0.2");
    ratio(second, "S001069", "浙江东信机械有限公司", "0.1");
    ratio(second, "S2", "另一供方有限公司", "0.9");
    var a = selected(request(first, "210", "只"));
    var b = selected(request(second, "220", "件"));
    assertThat(a.fact().price()).isEqualByComparingTo("10");
    assertThat(b.fact().price()).isEqualByComparingTo("20");
    assertThat(a.fact().evidence().json()).contains("S001069", "ABBREVIATION", "RATIO_MAX");
  }

  @Test
  void supplierUpdateRetainsOtherSuppliersAndSameBatchUsesHighestPrice() throws Exception {
    String code = code();
    ratio(code, "A", "甲有限公司", "0.8");
    ratio(code, "B", "乙有限公司", "0.2");
    db.importFile("2026-10", fixedRows(fixed(code, "", "甲", "100"), fixed(code, "", "乙", "12")));
    db.importFile(
        "2026-10", fixedRows(fixed(code, "", "甲有限公司", "10"), fixed(code, "", "甲有限公司", "11")));
    assertThat(selected(request(code, "210", "件")).fact().price()).isEqualByComparingTo("11");
    db.jdbc.update(
        "UPDATE lp_supplier_supply_ratio SET supply_ratio=IF(supplier_code='A',0.1,0.9) WHERE"
            + " material_code=?",
        code);
    assertThat(selected(request(code, "210", "件")).fact().price()).isEqualByComparingTo("12");
  }

  @Test
  void emptySupplierAndUnitPermitASingleZeroPriceAndSpecificationOnlyFallback() throws Exception {
    String code = code();
    material(code, "COMMERCIAL", "", "SPEC-ONLY");
    db.importFile("2026-10", fixedRows(fixed("", "SPEC-ONLY", "", "0")));
    var result = selected(specification("", "SPEC-ONLY", "210", "千克"));
    assertThat(result.fact().price()).isZero();
    assertThat(result.fact().evidence().json()).contains("EMPTY", "SINGLE");
  }

  @Test
  void multipleUnknownRatiosWaitAndAmbiguousSupplierNamesNeverGuessACode() throws Exception {
    String code = code();
    db.importFile("2026-10", fixedRows(fixed(code, "", "甲方", "10"), fixed(code, "", "乙方", "20")));
    var request = request(code, "210", "只");
    var context = context();
    var result = source.read(context, Set.of(request));
    assertThat(result.problems().get(request).reason())
        .isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);
    assertThat(context.supplierReviews().reviews()).hasSize(1);
    db.clearInquiries();
    db.importFile("2026-10", fixedRows(fixed(code, "", "浙江东信", "10")));
    ratio(code, "A", "浙江东信机械有限公司", "0.5");
    ratio(code, "B", "浙江东信配件有限公司", "0.5");
    assertThat(source.read(context(), Set.of(request)).problems().get(request).message())
        .contains("无法唯一匹配");
  }

  @Test
  void noCodeUsesTheActualBomSpecificationWithoutReadingOrganizationMasterModels() throws Exception {
    String code = code();
    material(code, "COMMERCIAL", "商用型号", "");
    material(code, "PLATE", "板换型号", "");
    db.importFile("2026-10", fixedRows(fixed("", "商用型号", "", "10"), fixed("", "板换型号", "", "20")));
    assertThat(selected(specification("", "商用型号", "210", "只")).fact().price()).isEqualByComparingTo("10");
    assertThat(selected(specification("", "板换型号", "220", "只")).fact().price()).isEqualByComparingTo("20");
  }

  private static Selection adopt(MonthlyPriceRequest request, Selection selection) {
    var plan = new MonthlyAdoptionPlan(Map.of(request, selection),
        List.of(new Use("root", request, BigDecimal.ONE)), Set.of());
    return prices.adopt(context(), plan).plan().selections().get(request);
  }

  @Test
  void reimportUsesOnlyTheLastPublishedQuoteAndPreservesEarlierCostReferences() throws Exception {
    String code = code(), other = code();
    var first = db.importFile("2026-10", fixedRows(fixed(code, "", "", "10"), fixed(other, "", "", "12")));
    var request = request(code, "210", "只");
    var untouched = request(other, "210", "只");
    var old = adopt(request, selected(request));
    var keep = adopt(untouched, selected(untouched));
    db.importFile("2026-11", fixedRows(fixed(code, "", "", "30")));
    assertThat(prices.lookup(Set.of(request)).values().get(request)).isEqualTo(old);
    db.importFile("2026-10", fixedRows(fixed(code, "", "", "20")));
    var immediately = prices.lookup(Set.of(request)).values().get(request);
    assertThat(immediately).as("重传提交后无需核算就有新月价").isNotNull();
    assertThat(immediately.fact().price()).isEqualByComparingTo("20");
    assertThat(immediately.monthlyPriceId()).isNotEqualTo(old.monthlyPriceId());
    var revised = prices.resolveCandidates(context(), Set.of(request)).values().get(request).selection();
    assertThat(revised.fact().price()).isEqualByComparingTo("20");
    assertThat(prices.lookup(Set.of(untouched)).values().get(untouched)).isEqualTo(keep);
    assertThat(db.service.batch("COMMERCIAL", first.batchId()).getFirst().rule().originalPrice()).isEqualByComparingTo("10");
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
    var saved = adopt(request, revised);
    assertThat(saved.monthlyPriceId()).isNotEqualTo(old.monthlyPriceId());
    assertThat(prices.lookup(Set.of(request)).values().get(request)).isEqualTo(saved);
    assertThat(db.prices("2026-11").stream().filter(r -> code.equals(r.source().rule().materialCode()))
        .findFirst().orElseThrow().price()).isEqualByComparingTo("30");
  }

  @Test
  void withdrawnInquiryReopensTheSameMonthlyPriceScopeOnReimport() throws Exception {
    String code = code();
    var first = db.importFile("2026-10", fixedRows(fixed(code, "原规格", "", "11")));
    var request = request(code, "220", "只");
    assertThat(prices.lookup(Set.of(request)).values()).isEmpty();
    var old = adopt(request, selected(request));
    var voids = new InquiryImportVoidService(db.repository, db.jdbc, codec,
        org.mockito.Mockito.mock(com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState.class));
    var tx = new org.springframework.transaction.support.TransactionTemplate(db.manager);
    org.springframework.test.util.ReflectionTestUtils.setField(voids, "monthly", db.monthly);
    long id = db.service.batch("COMMERCIAL", first.batchId()).getFirst().id();
    tx.executeWithoutResult(status -> voids.voidRow("COMMERCIAL", id, "fixture"));
    assertThat(prices.lookup(Set.of(request)).values()).isEmpty();
    var file = fixedRows(fixed(code, "修订规格", "", "21"));
    String token = UUID.randomUUID().toString();
    var second = db.service.publish("COMMERCIAL", "2026-10", "fixture", token, "修订.xlsx", file);
    var replacement = prices.lookup(Set.of(request)).values().get(request);
    assertThat(replacement).as("单行失效后重传即恢复原组织月价").isNotNull();
    assertThat(replacement.fact().price()).isEqualByComparingTo("21");
    assertThat(prices.lookup(Set.of(request(code, "210", "只"))).values()).isEmpty();
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
    assertThat(db.service.publish("COMMERCIAL", "2026-10", "fixture", token, "修订.xlsx", file).batchId())
        .isEqualTo(second.batchId());
    assertThat(prices.lookup(Set.of(request)).values().get(request)).isEqualTo(replacement);
  }

  @Test
  void aQuotePreparedBeforeReimportCannotReintroduceTheOldPrice() throws Exception {
    String code = code();
    db.importFile("2026-10", fixedRows(fixed(code, "", "", "10")));
    var request = request(code, "210", "只");
    var prepared = selected(request);
    db.importFile("2026-10", fixedRows(fixed(code, "", "", "20")));
    assertThatThrownBy(() -> adopt(request, prepared)).isInstanceOf(MonthlyPriceProblem.class);
    assertThat(adopt(request, selected(request)).fact().price()).isEqualByComparingTo("20");
  }

  @Test
  void aModelEnteredInBothColumnsReplacesThePreviousMonthSourceForThisMonthOnly() throws Exception {
    String model = code();
    var request = specification("", model, "220", "只");
    db.importFile("2026-09", fixedRows(fixed(model, model, "", "10")));
    db.refresh.refresh("COMMERCIAL", "2026-10", "MONTHLY_REPRICE", "fixture");
    var old = adopt(request, selected(request));
    db.importFile("2026-10", fixedRows(fixed(model, model, "", "20")));
    assertThat(prices.resolveCandidates(context(), Set.of(request)).values().get(request).selection().fact().price())
        .isEqualByComparingTo("20");
    var current = adopt(request, selected(request));
    db.importFile("2026-09", fixedRows(fixed(model, model, "", "16")));
    assertThat(prices.lookup(Set.of(request)).values().get(request)).isEqualTo(current);
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
  }

  @Test
  void withdrawalAndRepeatedUploadDoNotCreateMonthlyPricesWithoutPriorUse() throws Exception {
    String code = code();
    var prior = db.importFile("2026-10", fixedRows(new String[] {code, code, "", "固定价", "12", "12", "件"}));
    db.jdbc.update("UPDATE lp_inquiry_rule SET row_voided=1 WHERE batch_id=?",prior.batchId());
    db.importFile("2026-10", fixedRows(new String[] {code, code, "", "固定价", "13", "13", "件"}));
    db.importFile("2026-10", fixedRows(new String[] {code, code, "", "固定价", "14", "14", "件"}));
    assertThat(db.jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE specification=? OR material_code=?",
        Integer.class,code,code)).isZero();
    var request = specification("", code, "210", "件");
    assertThat(adopt(request, selected(request)).fact().price()).isEqualByComparingTo("14");
  }

  @Test
  void latestCodedReuploadKeepsItsIdentityWhenAnOlderModelWasWithdrawn() throws Exception {
    String model = code();
    var first = db.importFile("2026-10", fixedRows(fixed(model, model, "", "10")));
    var second = db.importFile("2026-10", fixedRows(fixed(model, model, "", "20")));
    // 旧版先以空料号建档并失效，后来在原表把型号抄入料号，按料号生成新身份。
    var specKey = MonthlyPriceDocumentCodec.sha256(InquiryWorkbookParser.identity("", model, "", ""));
    db.jdbc.update("UPDATE lp_inquiry_rule SET identity_key=?,material_key='',row_voided=1 WHERE batch_id=?",
        specKey, first.batchId());
    var row = db.repository.batch("COMMERCIAL",second.batchId()).getFirst();
    var legacy = db.json.valueToTree(row.rule());
    ((com.fasterxml.jackson.databind.node.ObjectNode)legacy).put("materialCode", model);
    db.jdbc.update("UPDATE lp_inquiry_rule SET rule_json=? WHERE id=?",codec.encode(legacy),row.id());
    var request = specification("", model, "210", "件");
    var old = adopt(request, selected(request));
    db.importFile("2026-10", fixedRows(fixed(model, model, "", "30")));
    assertThat(db.prices("2026-10")).singleElement().satisfies(r -> assertThat(r.price()).isEqualByComparingTo("30"));
    var replacement = prices.lookup(Set.of(request)).values().get(request);
    assertThat(replacement.fact().price()).isEqualByComparingTo("30");
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
  }

  @Test
  void repeatedModelAlsoWorksAsTheEnteredCodeAndUpdatesAnOlderCodedInquiry() throws Exception {
    var code = code();
    var request = request(code, "210", "只");
    db.importFile("2026-10", fixedRows(fixed(code, "规格1", "", "10")));
    var old = adopt(request, selected(request));
    db.importFile("2026-10", fixedRows(fixed(code, code, "", "20")));
    assertThat(db.prices("2026-10")).singleElement()
        .satisfies(row -> assertThat(row.price()).isEqualByComparingTo("20"));
    assertThat(prices.resolveCandidates(context(), Set.of(request)).values().get(request).selection().fact().price())
        .isEqualByComparingTo("20");
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
    String model = code();
    db.importFile("2026-10", fixedRows(fixed(model, model, "", "15")));
    assertThat(selected(request(model,"210","只")).fact().price()).isEqualByComparingTo("15");
    assertThat(selected(specification("",model,"210","只")).fact().price()).isEqualByComparingTo("15");
  }

  @Test
  void replacedCandidateIsRecomparedAndOnlySuccessfulUploadsRetirePrices() throws Exception {
    var code = code();
    var request = request(code, "210", "只");
    ratio(code, "A", "甲有限公司", "0.5");
    ratio(code, "B", "乙有限公司", "0.5");
    db.importFile("2026-10", fixedRows(fixed(code, "", "甲", "10"), fixed(code, "", "乙", "12")));
    var old = adopt(request, selected(request));
    assertThat(old.fact().price()).isEqualByComparingTo("12");
    var revised = fixedRows(fixed(code, "", "甲", "20"));
    db.service.preview("COMMERCIAL", "2026-10", "修订.xlsx", revised);
    assertThat(prices.lookup(Set.of(request)).values().get(request)).isEqualTo(old);
    db.jdbc.execute("""
        CREATE TRIGGER inquiry_test_failure BEFORE UPDATE ON lp_material_monthly_price
        FOR EACH ROW SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='TEST_ROLLBACK'
        """);
    try {
      assertThatThrownBy(() -> db.importFile("2026-10", revised)).hasStackTraceContaining("TEST_ROLLBACK");
    } finally {
      db.jdbc.execute("DROP TRIGGER inquiry_test_failure");
    }
    assertThat(selected(request).fact().price()).isEqualByComparingTo("12");
    assertThat(prices.lookup(Set.of(request)).values().get(request)).isEqualTo(old);
    db.importFile("2026-10", revised);
    assertThat(adopt(request, selected(request)).fact().price()).isEqualByComparingTo("20");
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
  }

  @Test
  void linkedInquiryForPlateUsesCommercialBaseAndSavedFormulaSurvivesLaterPublication()
      throws Exception {
    String code = code();
    material(code, "PLATE", "SBV-B10-001300(Q259A)", "");
    db.importFile("2026-10", InquiryWorkbookParserTest.original());
    var request = specification("", "SBV-B10-001300(Q259A)", "220", "件");
    var selected = selected(request);
    assertThat(selected.fact().evidence().json()).contains("CU_90000", "financeMonth");
    var stored = new Selection(999L, selected.applicability(), selected.fact());
    assertThat(new MonthlyMetalExposure(codec).read(Map.of(request, stored)))
        .containsEntry(999L, true);
    var projection = new MonthlyPriceScenarios(codec, null, null, null, null, null, null, null);
    var first = projection.calculate(Map.of(request, stored), new BigDecimal("100000")).get(999L);
    assertThat(first.financialPrice()).isEqualByComparingTo(selected.fact().price());
    assertThat(first.customerPrice()).isEqualByComparingTo(linkedCustomerPriceFromWorkbook());
    db.publishFinance("2026-10", "CU_100000");
    assertThat(projection.calculate(Map.of(request, stored), new BigDecimal("100000")).get(999L))
        .isEqualTo(first);
    db.publishFinance("2026-10", "CU_90000");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"210", "220"})
  void modelOnlyLinkedInquiryWithoutSupplierSurvivesAdoptionAndCustomerCalculation(String org)
      throws Exception {
    byte[] workbook = InquiryWorkbookParserTest.edit(book -> {
      var formatter = new org.apache.poi.ss.usermodel.DataFormatter();
      for (var sheet : book) {
        for (var row : sheet) {
          for (var cell : row) {
            String label = InquiryNames.normalize(formatter.formatCellValue(cell));
            if (!"供方名称".equals(label)) continue;
            for (int index = row.getRowNum() + 1; index <= sheet.getLastRowNum(); index++) {
              var line = sheet.getRow(index);
              if (line != null && line.getCell(cell.getColumnIndex()) != null)
                line.getCell(cell.getColumnIndex()).setBlank();
            }
          }
        }
      }
    });
    db.importFile("2026-10", workbook);
    var request = specification("", "SBV-B10-001300(Q259A)", org, "件");
    var candidate = selected(request);
    var evidence = db.json.readTree(candidate.fact().evidence().json());
    var rule = evidence.path("source").path("selected").path("original").path("rule");
    assertThat(rule.path("materialCode").asText()).isEmpty();
    assertThat(rule.path("supplierName").asText()).isEmpty();
    assertThat(evidence.path("source").path("selectionRule").asText()).isEqualTo("SINGLE");
    var adopted = prices.adopt(context(), new MonthlyAdoptionPlan(Map.of(request, candidate),
        List.of(new Use("root", request, new BigDecimal("10"))), Set.of()))
        .plan().selections().get(request);
    var projection = new MonthlyPriceScenarios(codec, null, null, null, null, null, null, null);
    var pair = projection.calculate(Map.of(request, adopted), new BigDecimal("100000"))
        .get(adopted.monthlyPriceId());
    assertThat(pair.financialPrice()).isEqualByComparingTo(candidate.fact().price());
    assertThat(pair.customerPrice()).isEqualByComparingTo(linkedCustomerPriceFromWorkbook());
    assertThat(prices.readByIds("COMMERCIAL", Set.of(adopted.monthlyPriceId()))
        .get(adopted.monthlyPriceId())).isEqualTo(adopted);
    assertThat(db.jdbc.queryForObject("SELECT material_code FROM lp_material_monthly_price WHERE id=?",
        String.class, adopted.monthlyPriceId())).isEmpty();
    assertThat(prices.resolveCandidates(context(), Set.of(request)).values().get(request).selection())
        .isEqualTo(adopted);
  }

  private static BigDecimal linkedCustomerPriceFromWorkbook() {
    // Original K2=1190.5g/L2=4.5. The fixture's CU_100000 brass row is 47.656...,
    // lower than its CU_90000 row, so a higher customer Cu does not imply a higher final price.
    return new BigDecimal("100").multiply(new BigDecimal("0.15"))
        .add(new BigDecimal("24.0403236023383").multiply(new BigDecimal("0.1")))
        .add(new BigDecimal("47.6562565130311").multiply(new BigDecimal("0.75")).multiply(new BigDecimal("1.05")))
        .multiply(new BigDecimal("1.02")).add(new BigDecimal("0.1")).add(new BigDecimal("4.5"))
        .multiply(new BigDecimal("1190.5")).divide(new BigDecimal("1000"))
        .divide(new BigDecimal("1.13"), 18, java.math.RoundingMode.HALF_UP);
  }
}
