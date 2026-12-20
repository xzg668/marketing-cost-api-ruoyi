package com.sanhua.marketingcost.service.pricing.inquiry;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.mapper.monthly.*;
import com.sanhua.marketingcost.service.MaterialPricePriorityService;
import com.sanhua.marketingcost.service.pricing.*;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.utility.MountableFile;

@Tag("integration")
class MaterialSpecialPricePolicyIntegrationTest {
  static final InquiryDatabaseTestSupport db=new InquiryDatabaseTestSupport();
  static MonthlyPriceDocumentCodec codec;
  static MonthlyMaterialPriceService prices;
  static MaterialSpecialPricePolicies policies;
  static MonthlyInquiryPriceSource inquiry;
  static MonthlyFixedPriceSource fixed;
  static MonthlyOdsPriceSource ods;
  @BeforeAll static void start() throws Exception {
    db.start();db.jdbc.execute("CREATE TABLE lp_quote_tech_data_version(id BIGINT PRIMARY KEY)");
    new ResourceDatabasePopulator(new ClassPathResource("monthly-pricing/fixed-source-schema.sql"),new ClassPathResource("monthly-pricing/pre-v342-schema.sql")).execute(db.jdbc.getDataSource());
    db.jdbc.execute("CREATE TABLE lp_material_master_raw(id BIGINT AUTO_INCREMENT PRIMARY KEY,organization_code VARCHAR(32),material_code VARCHAR(64),material_name VARCHAR(128),material_model VARCHAR(128),material_spec VARCHAR(128),active_flag INT DEFAULT 1)");
    db.jdbc.execute("""
        CREATE TABLE lp_material_price_type(id BIGINT AUTO_INCREMENT PRIMARY KEY,business_unit_type VARCHAR(32),period CHAR(7),
          price_org_code VARCHAR(32),material_code VARCHAR(64),material_name VARCHAR(128),material_spec VARCHAR(128),material_model VARCHAR(128),
          price_type VARCHAR(32),priority INT,source VARCHAR(32),source_system VARCHAR(16),manual_priority INT,
          priority_updated_by BIGINT,priority_updated_at DATETIME(6),created_at DATETIME(6),updated_at DATETIME(6))
        """);
    for(String migration:List.of("V342__monthly_material_price_storage.sql","V344__monthly_material_price_single_table.sql",
        "V354__invoice_price_import.sql","V360__finance_correction_monthly_price.sql","V364__household_inquiry_header_schema.sql",
        "V365__household_monthly_source_revision.sql","V372__monthly_price_disable.sql","V366__household_model_specification_match.sql",
        "V387__material_special_price_policy.sql","V403__outsource_processing_fee_price_usage.sql",
            "V423__outsource_fee_fixed_inquiry.sql")) {
      db.mysql.copyFileToContainer(MountableFile.forClasspathResource("db/"+migration),"/tmp/special-policy.sql");
      var result=db.mysql.execInContainer("sh","-c","MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot --default-character-set=utf8mb4 inquiry_pricing_test < /tmp/special-policy.sql");
      assertThat(result.getExitCode()).as(result.getStderr()).isZero();
    }
    var withdrawalSql = new ClassPathResource("db/V399__individual_price_withdrawal.sql")
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    for (String line : withdrawalSql.lines().toList()) {
      if (line.startsWith("ALTER TABLE ") && line.contains("row_voided")
          && !line.startsWith("ALTER TABLE lp_inquiry_rule ")) db.jdbc.execute(line);
    }
    db.jdbc.execute("""
        CREATE TABLE ods_sy_v_mm_material_order_price_cg05_df(
          id BIGINT PRIMARY KEY, company_name VARCHAR(128), material_code VARCHAR(64), spec VARCHAR(128),
          supply_code VARCHAR(32), supply_name VARCHAR(128), unit VARCHAR(32), price DECIMAL(24,8),
          eff_date VARCHAR(16), exp_date VARCHAR(16), source VARCHAR(128), dt VARCHAR(16))
        """);
    for(var mapper:List.of(FormulaPriceSourceMapper.class,MonthlyFixedSourceMapper.class,MonthlySupplierInputMapper.class,
        MonthlyPriceStorageMapper.class,MonthlyPriceLinkMapper.class,MonthlyOdsPriceSourceMapper.class))
      db.sql.getConfiguration().addMapper(mapper);
    codec=new MonthlyPriceDocumentCodec(db.json);policies=new MaterialSpecialPricePolicies(db.jdbc,codec);
    inquiry=new MonthlyInquiryPriceSource(db.jdbc,db.repository,db.sql.getMapper(MonthlySupplierInputMapper.class),new SupplierPriceSelectionService(null,null),codec);
    var suppliers = new SupplierPriceSelectionService(null,null);
    var supplierInputs = db.sql.getMapper(MonthlySupplierInputMapper.class);
    fixed = new MonthlyFixedPriceSource(db.sql.getMapper(MonthlyFixedSourceMapper.class),supplierInputs,suppliers,codec);
    ods = new MonthlyOdsPriceSource(db.sql.getMapper(MonthlyOdsPriceSourceMapper.class),supplierInputs,suppliers,codec);
    var sources=new MonthlyPriceSources(null,null,fixed,null,null,null,null,null,null,null,null,null,ods,null,inquiry,null);
    ReflectionTestUtils.setField(sources,"specialPolicies",policies);
    ReflectionTestUtils.setField(sources,"formulaRows",db.sql.getMapper(FormulaPriceSourceMapper.class));
    prices=new MonthlyMaterialPriceService(new MonthlyPriceStorage(db.sql.getMapper(MonthlyPriceStorageMapper.class),codec,db.sql.getMapper(MonthlyPriceLinkMapper.class)),
        db.manager,codec,sources).withSpecialPolicies(policies);
  }
  @AfterAll static void close(){db.close();}
  static Context context(String month){return new Context("COMMERCIAL","SPECIAL-PRICE-TEST",1L,"TOP",YearMonth.parse(month),YearMonth.parse(month).atEndOfMonth().atStartOfDay(),"test","210");}
  static MonthlyPriceRequest request(String code,String month){return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.parse(month),"COMMERCIAL",code,null,"只","CNY",TaxBasis.EXCLUDED,null),"210",NonCuConditions.empty(),BigDecimal.ONE);}
  static Selection original(String amount){return new Selection(null,MonthlyPriceApplicability.of(new MonthlyPriceCoverage(Set.of("210"),QuantityInterval.all(),ConditionDomain.any())),PriceFact.normal(new BigDecimal(amount),SourceEvidence.ofJson("{\"sourceKind\":\"PURCHASE_FIXED\"}"),Set.of()));}
  static Selection adopt(MonthlyPriceRequest request,Selection selected){return prices.adopt(context(request.family().month().toString()),new MonthlyAdoptionPlan(Map.of(request,selected),List.of(new Use("root/part",request,BigDecimal.ONE)),Set.of())).plan().selections().get(request);}
  static void rule(String code,String mode){db.jdbc.update("INSERT INTO lp_material_price_type(business_unit_type,period,price_org_code,material_code,material_name,price_type,priority,special_rule,price_refresh_mode) VALUES('COMMERCIAL',NULL,'210',?,?,'INQUIRY',1,1,?)",code,"隔离测试物料",mode);}
  static void publish(String month,String code,String price)throws Exception{db.importFile(month,MonthlyInquiryPriceIntegrationTest.fixedRows(MonthlyInquiryPriceIntegrationTest.fixed(code,"测试规格","",price)));}

  @Test void fixedInquiryFeeUsesExactCodeAcrossProductsAndMonthsWhileRetainingTheOriginalPurchase() throws Exception {
    String code = "1009000300043";
    String month = "2026-12";
    var config = new MaterialSpecialPriceConfiguration(db.jdbc);
    var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("quoter", null, List.of());
    auth.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    try {
      publish(month, code, "2.23");
      var purchase = request(code, month);
      var whole = adopt(purchase, original("7.51"));
      config.save(null, new MaterialSpecialPriceConfiguration.Input(code, "弹簧-委外加工费", "", "",
          "210", "ORDER", "LATEST_VALID", true, null, null, "OUTSOURCE_PROCESS_FEE"), "finance");
      var quote = new MonthlyQuotationPrices(prices, mock(HouseholdMonthlyPriceSource.class,
          withSettings().mockMaker(org.mockito.MockMakers.INLINE)));
      ReflectionTestUtils.setField(quote, "specialPolicies", policies);
      var fee = new MonthlyQuotationPrices.Item(code, "210", "只", "LTF16H-020002,发黑", TaxBasis.EXCLUDED, null,
          NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);
      assertThat(quote.read(context(month), List.of(fee)).problems().get(fee).message()).contains("缺少已确认的适用订单价");
      ReflectionTestUtils.setField(quote, "processingFeeReview", new ProcessingFeePriceReview(fixed, ods, codec, inquiry));
      var review = quote.reviewProcessingFees(context(month), List.of(fee)).get(fee);
      assertThat(review.confirmedType()).isEqualTo("ORDER");
      assertThat(review.options()).extracting(ProcessingFeePriceReview.Option::type).containsExactly("INQUIRY_FIXED");
      assertThat(review.options().getFirst().unitPrice()).isEqualByComparingTo("2.23");
      assertThat(review.options().getFirst().unit()).isEqualTo("只");
      assertThat(review.options().getFirst().inquiryRuleId()).isPositive();
      assertThat(review.policyVersion()).isOne();
      var policy = config.list(code).getFirst();
      config.save(((Number)policy.get("id")).longValue(), new MaterialSpecialPriceConfiguration.Input(
          code, "弹簧-委外加工费", "", "", "210", "INQUIRY_FIXED", "LATEST_VALID", true,
          null, 1L, "OUTSOURCE_PROCESS_FEE"), "quoter");
      var selected = quote.read(context(month), List.of(fee)).values().get(fee);
      assertThat(selected.candidate().selection().fact().price()).isEqualByComparingTo("2.23");
      var saved = adopt(selected.request(), selected.candidate().selection());
      assertThat(saved.fact().evidence().json()).contains("INQUIRY_FIXED", "OUTSOURCE_PROCESS_FEE", "固定价");
      assertThat(prices.lookup(List.of(purchase)).values().get(purchase)).isEqualTo(whole);
      var next = new Context("COMMERCIAL", "OTHER-QUOTE", 42L, "OTHER-PRODUCT", YearMonth.of(2027, 1),
          LocalDate.of(2027, 1, 12).atStartOfDay(), "test", "210");
      assertThat(quote.read(next, List.of(fee)).values().get(fee).candidate().selection().fact().price())
          .isEqualByComparingTo("2.23");
      publish("2027-01", code, "2.51");
      assertThat(quote.read(next, List.of(fee)).values().get(fee).candidate().selection().fact().price())
          .isEqualByComparingTo("2.51");
      assertThat(quote.read(context(month), List.of(fee)).values().get(fee).candidate().selection()).isEqualTo(saved);
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
  }

  @Test void voidedFixedFeeDoesNotFallBackToOtherCodesOrRangePrices() throws Exception {
    String month = "2026-10", code = "FEE-VOID-129";
    db.publishFinance(month, "CU_90000");
    var request = request(code, month);
    var quote = new MonthlyQuotationPrices(prices, mock(HouseholdMonthlyPriceSource.class,
        withSettings().mockMaker(org.mockito.MockMakers.INLINE)));
    ReflectionTestUtils.setField(quote, "specialPolicies", policies);
    ReflectionTestUtils.setField(quote, "processingFeeReview", new ProcessingFeePriceReview(fixed, ods, codec, inquiry));
    var fee = new MonthlyQuotationPrices.Item(code, "210", "只", null, TaxBasis.EXCLUDED, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);
    db.importFile(month, MonthlyInquiryPriceIntegrationTest.fixedRows(
        MonthlyInquiryPriceIntegrationTest.fixed("", code, "", "99")));
    try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(
        InquiryRangePricingTest.workbook("RANGE-FEE-TEST", "7", "8")));
        var bytes = new java.io.ByteArrayOutputStream()) {
      for (int i = 1; i <= 2; i++) book.getSheetAt(0).getRow(i).getCell(0).setCellValue(code);
      book.write(bytes);
      db.importFile(month, bytes.toByteArray());
    }
    assertThat(inquiry.read(context(month), Set.of(request)).values()).containsKey(request);
    assertThat(quote.reviewProcessingFees(context(month), List.of(fee)).get(fee).options()).isEmpty();
    var active = db.importFile(month, MonthlyInquiryPriceIntegrationTest.fixedRows(
        MonthlyInquiryPriceIntegrationTest.fixed(code, "固定价工序", "", "3.61")));
    assertThat(quote.reviewProcessingFees(context(month), List.of(fee)).get(fee).options().getFirst().unitPrice()).isEqualByComparingTo("3.61");
    var voids = new InquiryImportVoidService(db.repository, db.jdbc, codec,
        mock(com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState.class));
    new org.springframework.transaction.support.TransactionTemplate(db.manager)
        .execute(status -> voids.voidBatch("COMMERCIAL", active.batchId(), "finance"));
    assertThat(quote.reviewProcessingFees(context(month), List.of(fee)).get(fee).options()).isEmpty();
  }

  @Test void confirmedFeeUsesEffectiveSrmContractAcrossMonthsAndKeepsSameCodeWholePurchaseAndHistory() {
    var november = "2026-11";
    var code = "2012300161201";
    var original = request(code, november);
    var old = adopt(original, original("13.2743"));
    db.jdbc.update("""
        INSERT INTO lp_price_fixed_item(material_code,business_unit_type,org_code,source_type,supplier_code,
          supplier_name,fixed_price,tax_included,pricing_month,source_system,unit,effective_from,effective_to,
          remark,created_at,updated_at)
        VALUES(?,'COMMERCIAL','210','PURCHASE_FIXED','S002074','电镀厂',2.1681,0,'','SRM','只',
          '2026-02-01','2027-01-31','固定价GDJGCG05202512190006',NOW(),NOW())
        """,code);
    db.jdbc.update("""
        INSERT INTO ods_sy_v_mm_material_order_price_cg05_df VALUES(475,'浙江三花商用制冷有限公司',
          ?,'阀座电镀','S002074','电镀厂','只',13.2743,NULL,NULL,'DDJGCG05202609090006','2026-11-24')
        """,code);
    db.jdbc.update("""
        INSERT INTO lp_material_price_type(business_unit_type,period,price_org_code,material_code,
          material_name,price_type,priority,special_rule,price_refresh_mode,price_usage)
        VALUES('COMMERCIAL',NULL,'210',?,'阀座','FIXED',1,2,'LATEST_VALID','OUTSOURCE_PROCESS_FEE')
        """,code);

    var quotation = new MonthlyQuotationPrices(prices, mock(HouseholdMonthlyPriceSource.class,
        withSettings().mockMaker(org.mockito.MockMakers.INLINE)));
    ReflectionTestUtils.setField(quotation, "specialPolicies", policies);
    ReflectionTestUtils.setField(quotation, "processingFeeReview", new ProcessingFeePriceReview(fixed, ods, codec, inquiry));
    var purchase = new MonthlyQuotationPrices.Item(code,"210","只",null,TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.MATERIAL);
    var fee = new MonthlyQuotationPrices.Item(code,"210","只",null,TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);

    var read = quotation.read(context(november),List.of(fee,purchase));
    assertThat(read.problems()).isEmpty();
    assertThat(read.values().get(purchase).candidate().selection()).isEqualTo(old);
    var bound = read.values().get(fee);
    assertThat(bound.candidate().selection().fact().price()).isEqualByComparingTo("2.1681");
    var plan = new MonthlyAdoptionPlan(Map.of(original,old,bound.request(),bound.candidate().selection()),
        List.of(new Use("root/fee",bound.request(),BigDecimal.ONE),new Use("root/purchase",original,BigDecimal.ONE)),Set.of());
    var accepted = prices.adopt(context(november),plan).plan().selections();
    assertThat(accepted.get(original)).isEqualTo(old);
    assertThat(accepted.get(bound.request()).monthlyPriceId()).isNotEqualTo(old.monthlyPriceId());
    assertThat(quotation.read(context(november),List.of(fee,purchase)).values().get(fee).candidate().selection())
        .isEqualTo(accepted.get(bound.request()));

    var review = quotation.reviewProcessingFees(context(november),List.of(fee)).get(fee);
    assertThat(review.confirmedType()).isEqualTo("FIXED");
    assertThat(review.options()).extracting(ProcessingFeePriceReview.Option::type).containsExactly("FIXED","ORDER");
    assertThat(review.options().getFirst().unitPrice()).isEqualByComparingTo("2.1681");
    assertThat(review.options().getLast().unitPrice()).isEqualByComparingTo("13.2743");

    var december = quotation.read(context("2026-12"), List.of(fee));
    assertThat(december.values().get(fee).candidate().selection().fact().price()).isEqualByComparingTo("2.1681");
    db.jdbc.update("""
        INSERT INTO lp_price_fixed_item(material_code,business_unit_type,org_code,source_type,supplier_code,
          supplier_name,fixed_price,tax_included,pricing_month,source_system,unit,effective_from,effective_to,
          remark,created_at,updated_at)
        VALUES(?,'COMMERCIAL','210','PURCHASE_FIXED','S002074','电镀厂',2.35,0,'','SRM','只',
          '2027-01-01','2027-01-31','固定价GDJGCG05202612300006',NOW(),NOW())
        """,code);
    var january = quotation.read(context("2027-01"),List.of(fee));
    assertThat(january.values().get(fee).candidate().selection().fact().price()).isEqualByComparingTo("2.35");
    var expired = quotation.read(context("2027-02"),List.of(fee));
    assertThat(expired.problems().get(fee).message()).contains("委外加工费","缺少已确认的适用SRM固定价");
    var foreign = new MonthlyPriceRequest(bound.request().family(),"220",bound.request().conditions(),BigDecimal.ONE);
    assertThat(policies.read(Set.of(foreign),false)).doesNotContainKey(foreign);
    db.jdbc.update("UPDATE lp_material_price_type SET price_type='ORDER',rule_version=rule_version+1 WHERE material_code=? AND price_usage='OUTSOURCE_PROCESS_FEE'",code);
    var changed = quotation.read(context(november),List.of(fee,purchase));
    assertThat(changed.values().get(fee).candidate().selection().fact().evidence().json()).contains("ODS_ORDER");
    assertThat(changed.values().get(fee).candidate().selection().fact().price()).isEqualByComparingTo("13.2743");
    assertThat(changed.values().get(purchase).candidate().selection()).isEqualTo(old);
    db.jdbc.update("UPDATE lp_material_price_type SET rule_enabled=0,rule_version=rule_version+1 WHERE material_code=? AND price_usage='OUTSOURCE_PROCESS_FEE'",code);
    var pending = quotation.read(context(november),List.of(fee,purchase));
    assertThat(pending.problems().get(fee).reason()).isEqualTo(Failure.OUTSOURCE_FEE_CONFIRMATION_REQUIRED);
    assertThat(pending.values()).doesNotContainKey(fee);
    assertThat(pending.values().get(purchase).candidate().selection()).isEqualTo(old);
    db.jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=13.2743 WHERE material_code=? AND source_system='SRM'", code);
    assertThat(quotation.read(context(november),List.of(fee)).problems().get(fee).reason())
        .isEqualTo(Failure.OUTSOURCE_FEE_CONFIRMATION_REQUIRED);
    assertThat(prices.readByIds("COMMERCIAL",Set.of(old.monthlyPriceId(),accepted.get(bound.request()).monthlyPriceId())))
        .containsValue(old).containsValue(accepted.get(bound.request()));
  }

  @Test void oldFixedMonthlyPriceCannotBypassTheRuleAndImportAdoptsNewInquiryWithoutRewritingHistory()throws Exception {
    String code="201851022";var request=request(code,"2026-11");var old=adopt(request,original("100"));
    rule(code,"CURRENT_MONTH");
    assertThat(prices.lookup(List.of(request)).missing()).contains(request);
    var missing=prices.resolveCandidates(context("2026-11"),Set.of(request));
    assertThat(missing.problems().get(request).message()).contains("2026-11","请财务导入","询价");
    assertThat(db.jdbc.queryForObject("SELECT disabled FROM lp_material_monthly_price WHERE id=?",Integer.class,old.monthlyPriceId())).isZero();
    publish("2026-11",code,"12.34");
    var candidate=prices.resolveCandidates(context("2026-11"),Set.of(request)).values().get(request);
    assertThat(candidate.selection().fact().price()).isEqualByComparingTo("12.34");
    var adopted=adopt(request,candidate.selection());
    assertThat(adopted.monthlyPriceId()).isNotEqualTo(old.monthlyPriceId());
    for(int i=0;i<3;i++)assertThat(prices.lookup(List.of(request)).values().get(request)).isEqualTo(adopted);
    assertThat(prices.readByIds("COMMERCIAL",Set.of(old.monthlyPriceId())).get(old.monthlyPriceId())).isEqualTo(old);
    assertThat(prices.resolveCandidates(context("2026-12"),Set.of(request(code,"2026-12"))).problems().values()).anySatisfy(problem->assertThat(problem.message()).contains("2026-12"));
  }

  @Test void confirmedFixedFeeReportsSupplierReviewAcrossTaxVariantsAndNeverFallsBackToOrder() {
    String code = "201305439";
    db.jdbc.update("""
        INSERT INTO lp_price_fixed_item(material_code,business_unit_type,org_code,source_type,supplier_code,
          supplier_name,fixed_price,tax_included,pricing_month,source_system,unit,spec_model,effective_from,effective_to,remark,created_at,updated_at)
        VALUES(?,'COMMERCIAL','210','PURCHASE_FIXED','S000108','供应商一',28.74,0,'','SRM','只','VPF100-009001',
          '2026-07-01','2027-06-30','固定价GDJGCG05202606050005',NOW(),NOW()),
          (?,'COMMERCIAL','210','PURCHASE_FIXED','S001285','供应商二',23,0,'','SRM','只','VPF100-009001',
          '2026-11-01','2027-05-01','固定价GDJGCG05202611160008',NOW(),NOW())
        """, code, code);
    db.jdbc.update("""
        INSERT INTO ods_sy_v_mm_material_order_price_cg05_df VALUES(477,'浙江三花商用制冷有限公司',
          ?,'VPF100-009001','S000108','供应商一','只',19.9115,NULL,NULL,'DDJGCG05202609090006','2026-11-25')
        """, code);
    var reader = new MonthlyQuotationPrices(prices, mock(HouseholdMonthlyPriceSource.class,
        withSettings().mockMaker(org.mockito.MockMakers.INLINE)));
    ReflectionTestUtils.setField(reader, "specialPolicies", policies);
    var item = new MonthlyQuotationPrices.Item(code, "210", "只", "VPF100-009001", null, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);
    var decemberContext = context("2026-12");
    var previousRequest = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(decemberContext.month(), "COMMERCIAL",
        code, "VPF100-009001", "只", "CNY", TaxBasis.EXCLUDED, null), "210", NonCuConditions.empty(), BigDecimal.ONE);
    var inheritedReviews = new SupplierPriceReviewContext(1L).withRepriceProcessingFeeSources(Map.of(
        SupplierPriceReviewContext.ProcessingFeeScope.of(previousRequest),
        new SupplierPriceReviewContext.ProcessingFeePreference(99L, "FIXED")));
    var inheritedContext = new Context("COMMERCIAL", decemberContext.oaNo(), 1L, "TOP", decemberContext.month(),
        decemberContext.priceAsOfTime(), "test", "210", inheritedReviews, null);
    var inherited = reader.read(inheritedContext, List.of(item)).problems().get(item);
    assertThat(inherited.reason()).isEqualTo(Failure.WAITING);
    assertThat(inherited.message()).contains("SRM固定价", "供货比率");
    db.jdbc.update("""
        INSERT INTO lp_material_price_type(business_unit_type,period,price_org_code,material_code,
          material_name,price_type,priority,special_rule,price_refresh_mode,price_usage,rule_enabled)
        VALUES('COMMERCIAL',NULL,'210',?,'电机','FIXED',1,2,'LATEST_VALID','OUTSOURCE_PROCESS_FEE',1)
        """, code);
    var november = reader.read(context("2026-11"), List.of(item));
    assertThat(november.values().get(item).candidate().selection().fact().price()).isEqualByComparingTo("28.74");
    var december = reader.read(context("2026-12"), List.of(item));
    assertThat(december.values()).isEmpty();
    var issue = december.problems().get(item);
    assertThat(issue.reason()).isEqualTo(Failure.WAITING);
    assertThat(issue.message()).contains("SRM固定价", "供货比率").doesNotContain("缺少已确认", "没有适用");
    db.jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", code);
    var missing = reader.read(context("2026-12"), List.of(item));
    assertThat(missing.values()).isEmpty();
    assertThat(missing.problems().get(item).reason()).isEqualTo(Failure.SPECIAL_PRICE_REQUIRED);
    assertThat(missing.problems().get(item).message()).contains("缺少已确认的适用SRM固定价");
  }

  @Test void repriceInheritsFeeSourceAndReadsTheTargetMonthAmount() {
    String code = "REPRICE-FEE-CHOICE";
    db.jdbc.update("""
        INSERT INTO lp_price_fixed_item(material_code,business_unit_type,org_code,source_type,supplier_code,
          supplier_name,fixed_price,tax_included,pricing_month,source_system,unit,effective_from,effective_to,
          remark,created_at,updated_at)
        VALUES(?,'COMMERCIAL','210','PURCHASE_FIXED','S002074','电镀厂',35,0,'','SRM','只',
          '2026-12-01','2026-12-31','固定价GDJGCG05202611250006',NOW(),NOW())
        """, code);
    db.jdbc.update("""
        INSERT INTO ods_sy_v_mm_material_order_price_cg05_df VALUES(476,'浙江三花商用制冷有限公司',
          ?,'阀座电镀','S002074','电镀厂','只',15,NULL,NULL,'DDJGCG05202611250006','2026-11-25')
        """, code);
    var quotation = new MonthlyQuotationPrices(prices, mock(HouseholdMonthlyPriceSource.class,
        withSettings().mockMaker(org.mockito.MockMakers.INLINE)));
    ReflectionTestUtils.setField(quotation, "specialPolicies", policies);
    ReflectionTestUtils.setField(quotation, "processingFeeReview", new ProcessingFeePriceReview(fixed, ods, codec, inquiry));
    var fee = new MonthlyQuotationPrices.Item(code, "210", "只", null, TaxBasis.EXCLUDED, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);
    var ordinary = context("2026-12");
    assertThat(quotation.read(ordinary, List.of(fee)).problems().get(fee).reason())
        .isEqualTo(Failure.OUTSOURCE_FEE_CONFIRMATION_REQUIRED);
    var reviews = new SupplierPriceReviewContext(ordinary.oaFormItemId()).withRepriceProcessingFeeSources(Map.of(
        SupplierPriceReviewContext.ProcessingFeeScope.of(request(code, "2026-12")),
        new SupplierPriceReviewContext.ProcessingFeePreference(99L, "FIXED")));
    var monthly = new Context(ordinary.businessUnitType(), ordinary.oaNo(), ordinary.oaFormItemId(),
        ordinary.productCode(), ordinary.month(), ordinary.priceAsOfTime(), ordinary.actor(),
        ordinary.consumerOrg(), reviews, ordinary.annualUsage());
    var fresh = quotation.read(monthly, List.of(fee));
    assertThat(fresh.problems()).isEmpty();
    var selected = fresh.values().get(fee).candidate().selection();
    assertThat(selected.fact().price()).isEqualByComparingTo("35");
    assertThat(selected.fact().evidence().json()).contains("\"sourceKind\":\"PURCHASE_FIXED\"",
        "\"repriceProcessingFeeSource\":{\"sourceCostVersionId\":99,\"sourceType\":\"FIXED\"}");
    db.jdbc.update("UPDATE lp_price_fixed_item SET effective_to='2026-12-02' WHERE material_code=?", code);
    assertThat(quotation.read(monthly, List.of(fee)).problems().get(fee).message())
        .contains("原结账来源SRM固定价在目标月没有适用价格");
    var legacyReviews = new SupplierPriceReviewContext(ordinary.oaFormItemId()).withRepriceProcessingFeeSources(Map.of(
        SupplierPriceReviewContext.ProcessingFeeScope.of(request(code, "2026-12")),
        new SupplierPriceReviewContext.ProcessingFeePreference(98L, "FIXED", true)));
    var legacyMonthly = new Context(ordinary.businessUnitType(), ordinary.oaNo(), ordinary.oaFormItemId(),
        ordinary.productCode(), ordinary.month(), ordinary.priceAsOfTime(), ordinary.actor(),
        ordinary.consumerOrg(), legacyReviews, ordinary.annualUsage());
    var legacy = quotation.read(legacyMonthly, List.of(fee));
    assertThat(legacy.problems()).isEmpty();
    var legacyPrice = legacy.values().get(fee).candidate().selection().fact();
    assertThat(legacyPrice.price()).isEqualByComparingTo("35");
    assertThat(legacyPrice.evidence().json()).contains("\"legacyFixedPriceFallback\":true");
    db.jdbc.update("UPDATE lp_price_fixed_item SET effective_from='2027-01-01' WHERE material_code=?", code);
    assertThat(quotation.read(legacyMonthly, List.of(fee)).problems()).containsKey(fee);
    db.jdbc.update("UPDATE lp_price_fixed_item SET effective_from='2026-12-01' WHERE material_code=?", code);
    db.jdbc.update("UPDATE lp_price_fixed_item SET effective_to='2026-12-31' WHERE material_code=?", code);
    db.jdbc.update("""
        INSERT INTO lp_material_price_type(business_unit_type,period,price_org_code,material_code,
          material_name,price_type,priority,special_rule,price_refresh_mode,price_usage,rule_enabled)
        VALUES('COMMERCIAL',NULL,'210',?,'阀座','ORDER',1,2,'LATEST_VALID','OUTSOURCE_PROCESS_FEE',1)
        """, code);
    assertThat(quotation.read(monthly, List.of(fee)).values().get(fee).candidate().selection().fact().price())
        .isEqualByComparingTo("15");
    db.jdbc.update("UPDATE lp_material_price_type SET rule_enabled=0 WHERE material_code=?", code);
    assertThat(quotation.read(monthly, List.of(fee)).problems().get(fee).reason())
        .isEqualTo(Failure.OUTSOURCE_FEE_CONFIRMATION_REQUIRED);
  }
  @Test void currentMonthNeedsAnEffectiveInquiryBeforeFirstCosting()throws Exception {
    String code="339950198";rule(code,"CURRENT_MONTH");publish("2032-01",code,"9");
    var request=request(code,"2032-02");
    assertThat(prices.resolveCandidates(context("2032-02"),Set.of(request)).problems()).containsKey(request);
    publish("2032-02",code,"23.45");
    assertThat(prices.resolveCandidates(context("2032-02"),Set.of(request)).values().get(request).selection().fact().price()).isEqualByComparingTo("23.45");
  }

  @Test void refreshedInquiryMergesNineOverlapsOneCarriedFormulaAndOneNewRow() throws Exception {
    String prior = "2031-11", target = "2031-12";
    String carried = "MONTHLY-INQUIRY-LINKED";
    db.publishFinance(prior, "CU_90000");
    var original = InquiryWorkbookParserTest.edit(book -> {
      var sheet = book.getSheetAt(0);
      sheet.getRow(1).getCell(0).setCellValue(carried);
      var price = sheet.getRow(1).getCell(21);
      price.setCellFormula("((Y1*0.15+Y2*0.1+Y3*0.75*1.05)*1.02+0.1+L2)*K2/1000/1.13");
      price.setCellValue(66.24497719995264);
    });
    var previous = db.importFile(prior, original);
    rule(carried, "CURRENT_MONTH");
    var oldRequest = request(carried, prior);
    var old = adopt(oldRequest, prices.resolveCandidates(context(prior), Set.of(oldRequest))
        .values().get(oldRequest).selection());
    var oldRows = new ArrayList<String[]>();
    var newRows = new ArrayList<String[]>();
    for (int index = 1; index <= 9; index++) {
      String code = "MONTHLY-INQUIRY-OVERLAP-" + index;
      oldRows.add(MonthlyInquiryPriceIntegrationTest.fixed(code, "", "", "10"));
      newRows.add(MonthlyInquiryPriceIntegrationTest.fixed(code, "", "", "12"));
    }
    newRows.add(MonthlyInquiryPriceIntegrationTest.fixed("MONTHLY-INQUIRY-NEW", "", "", "15"));
    db.importFile(prior, MonthlyInquiryPriceIntegrationTest.fixedRows(oldRows.toArray(String[][]::new)));
    db.publishFinance(target, "CU_100000");
    db.importFile(target, MonthlyInquiryPriceIntegrationTest.fixedRows(newRows.toArray(String[][]::new)));
    // A correction to the older month arrives after the target workbook.
    publish(prior, "MONTHLY-INQUIRY-OVERLAP-1", "999");
    db.refresh.refresh("COMMERCIAL", target, "MONTHLY_REPRICE", "director");
    var sourceRows = db.prices(target).stream()
        .filter(row -> row.source().rule().materialCode().startsWith("MONTHLY-INQUIRY-")).toList();
    assertThat(sourceRows).hasSize(11);
    assertThat(sourceRows.stream().filter(row -> row.source().rule().materialCode().contains("OVERLAP")))
        .hasSize(9).allSatisfy(row -> {
          assertThat(row.source().sourceMonth()).isEqualTo(target);
          assertThat(row.price()).isEqualByComparingTo("12");
        });
    var targetRequest = request(carried, target);
    var refreshed = prices.resolveCandidates(context(target), Set.of(targetRequest));
    assertThat(refreshed.problems()).isEmpty();
    var selected = refreshed.values().get(targetRequest).selection();
    assertThat(selected.fact().price()).isNotEqualByComparingTo(old.fact().price());
    assertThat(selected.fact().evidence().json()).contains("\"financeMonth\":\"2031-12\"",
        "\"effectivePriceMonth\":\"2031-12\"", "\"sourceMonth\":\"2031-11\"");
    var adopted = adopt(targetRequest, selected);
    assertThat(prices.lookup(Set.of(targetRequest)).values().get(targetRequest)).isEqualTo(adopted);
    assertThat(prices.readByIds("COMMERCIAL", Set.of(old.monthlyPriceId()))).containsValue(old);
    assertThat(db.service.original("COMMERCIAL", previous.batchId()).bytes()).isEqualTo(original);
  }
  @Test void carryForwardUsesCurrentMonthThenLatestHistoricalMonthAndNeverAFutureMonth()throws Exception {
    String code="SPECIAL-CARRY";rule(code,"LATEST_VALID");publish("2026-10",code,"10");publish("2026-11",code,"11");publish("2026-09",code,"99");publish("2027-01",code,"999");
    for(var month:List.of("2026-11","2026-12")) {
      var request=request(code,month);
      assertThat(prices.resolveCandidates(context(month),Set.of(request)).values().get(request).selection().fact().price()).isEqualByComparingTo("11");
    }
    var early=request(code,"2026-08");assertThat(prices.resolveCandidates(context("2026-08"),Set.of(early)).problems()).containsKey(early);
  }
  @Test void ordinaryMonthlyPriceAndOtherOrganizationsKeepTheirOriginalValues() {
    var plain=request("ORDINARY","2026-11");var old=adopt(plain,original("55"));
    assertThat(prices.lookup(List.of(plain)).values().get(plain)).isEqualTo(old);
    var foreign=new MonthlyPriceRequest(plain.family(),"220",plain.conditions(),BigDecimal.ONE);
    assertThat(policies.read(Set.of(foreign),false)).isEmpty();
  }
  @Test void configurationChangeBetweenPreparationAndAdoptionRejectsTheObsoleteCandidate()throws Exception {
    String code="SPECIAL-RACE";rule(code,"LATEST_VALID");publish("2026-10",code,"7");var request=request(code,"2026-11");
    var selected=prices.resolveCandidates(context("2026-11"),Set.of(request)).values().get(request).selection();
    db.jdbc.update("UPDATE lp_material_price_type SET price_refresh_mode='CURRENT_MONTH',rule_version=rule_version+1 WHERE material_code=?",code);
    assertThatThrownBy(()->adopt(request,selected)).isInstanceOf(MonthlyPriceProblem.class).hasMessageContaining("配置已变化");
  }
  @Test void sharedOldPriceSurvivesForOtherOrganizationAndDisableRestoresOrdinarySelection()throws Exception {
    String code="SPECIAL-SHARED";var req=request(code,"2026-11");
    var original=original("60");var shared=new Selection(null,MonthlyPriceApplicability.of(new MonthlyPriceCoverage(Set.of("210","220"),QuantityInterval.all(),ConditionDomain.any())),original.fact());
    var old=adopt(req,shared);rule(code,"CURRENT_MONTH");publish("2026-11",code,"20");
    var current=adopt(req,prices.resolveCandidates(context("2026-11"),Set.of(req)).values().get(req).selection());
    var foreign=new MonthlyPriceRequest(req.family(),"220",req.conditions(),BigDecimal.ONE);
    assertThat(prices.lookup(Set.of(foreign)).values().get(foreign)).isEqualTo(old);
    assertThat(prices.lookup(Set.of(req)).values().get(req)).isEqualTo(current);
    assertThat(db.jdbc.queryForObject("SELECT disabled FROM lp_material_monthly_price WHERE id=?",Integer.class,old.monthlyPriceId())).isZero();
    db.jdbc.update("UPDATE lp_material_price_type SET rule_enabled=0,rule_version=rule_version+1 WHERE material_code=?",code);
    assertThat(prices.lookup(Set.of(req)).values().get(req)).isEqualTo(old);
  }
  @Test void fixedTypeAlsoUsesPerMaterialSourceMonthBeforeExistingEffectiveDateRules() {
    String code="SPECIAL-FIXED";rule(code,"LATEST_VALID");
    db.jdbc.update("UPDATE lp_material_price_type SET price_type='FIXED' WHERE material_code=?",code);
    for(var entry:Map.of("2026-09","99","2026-10","10","2026-11","11","2027-01","999").entrySet())
      db.jdbc.update("INSERT INTO lp_price_fixed_item(material_code,business_unit_type,org_code,source_type,supplier_code,supplier_name,fixed_price,tax_included,pricing_month,created_at,updated_at) VALUES(?,'COMMERCIAL','210','PURCHASE','TEST','测试供应商',?,0,?,NOW(),NOW())",code,new BigDecimal(entry.getValue()),entry.getKey());
    var req=request(code,"2026-12");
    assertThat(prices.resolveCandidates(context("2026-12"),Set.of(req)).values().get(req).selection().fact().price()).isEqualByComparingTo("11");
    db.jdbc.update("UPDATE lp_material_price_type SET price_refresh_mode='CURRENT_MONTH',rule_version=rule_version+1 WHERE material_code=?",code);
    assertThat(prices.resolveCandidates(context("2026-12"),Set.of(req)).problems().get(req).message()).contains("2026-12","固定价");
  }

  @Test void oldParentDependingOnChangedSpecialChildIsRebuiltAndHistoricalDependencyIdentitySurvives()throws Exception {
    var child=request("SPECIAL-CHILD","2026-11");var parent=request("SPECIAL-PARENT","2026-11");
    var oldChild=adopt(child,original("70"));
    var parentFact=original("80");
    var parentSelection=new Selection(null,parentFact.applicability(),PriceFact.normal(new BigDecimal("80"),parentFact.fact().evidence(),Set.of(child)));
    var oldPlan=prices.adopt(context("2026-11"),new MonthlyAdoptionPlan(Map.of(child,oldChild,parent,parentSelection),List.of(new Use("root",parent,BigDecimal.ONE)),Set.of())).plan();
    rule(child.materialCode(),"CURRENT_MONTH");publish("2026-11",child.materialCode(),"10");
    assertThat(prices.lookup(Set.of(parent)).missing()).contains(parent);
    MonthlyPriceCandidateResolver resolver=(context,requests,dependencies)->{
      var selected=prices.resolveCandidates(context,Set.of(child));var values=new LinkedHashMap<>(selected.values());
      var amount=selected.values().get(child).selection().fact().price().add(BigDecimal.TEN);
      values.put(parent,new Candidate(new Selection(null,parentFact.applicability(),PriceFact.normal(amount,parentFact.fact().evidence(),Set.of(child))),null));
      return new Candidates(values,selected.problems());
    };
    var service=new MonthlyMaterialPriceService(new MonthlyPriceStorage(db.sql.getMapper(MonthlyPriceStorageMapper.class),codec,db.sql.getMapper(MonthlyPriceLinkMapper.class)),db.manager,codec,resolver).withSpecialPolicies(policies);
    var candidates=service.resolveCandidates(context("2026-11"),Set.of(parent));var selections=new LinkedHashMap<MonthlyPriceRequest,Selection>();candidates.values().forEach((k,v)->selections.put(k,v.selection()));
    var adopted=service.adopt(context("2026-11"),new MonthlyAdoptionPlan(selections,List.of(new Use("root",parent,BigDecimal.ONE)),Set.of())).plan();
    assertThat(adopted.selections().get(parent).fact().price()).isEqualByComparingTo("20");
    assertThat(adopted.selections().get(parent).monthlyPriceId()).isNotEqualTo(oldPlan.selections().get(parent).monthlyPriceId());
    assertThat(service.lookup(Set.of(parent)).values()).containsAllEntriesOf(adopted.selections());
    assertThat(service.readByIds("COMMERCIAL",Set.of(oldPlan.selections().get(parent).monthlyPriceId()))).containsValue(oldChild);
  }

  @Test void persistentConfigurationKeepsMasterMetadataAllOrganizationsAndBusinessUnitIsolation() {
    var service=new MaterialSpecialPriceConfiguration(db.jdbc);
    var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("finance",null,List.of());
    auth.setDetails(Map.of("businessUnitType","COMMERCIAL"));org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    try {
      db.jdbc.update("INSERT INTO lp_material_master_raw(organization_code,material_code,material_name,material_spec,material_model) VALUES('COMMERCIAL','SPECIAL-CONFIG','信号调理芯片','SNU501','')");
      assertThat(service.material("SPECIAL-CONFIG").getFirst()).containsEntry("materialSpec","SNU501").containsEntry("materialModel","");
      service.save(null,new MaterialSpecialPriceConfiguration.Input("SPECIAL-CONFIG","信号调理芯片","SNU501","","ALL","INQUIRY","CURRENT_MONTH",true,"年度采购量价",null),"finance");
      var row=service.list("SPECIAL-CONFIG").getFirst();long id=((Number)row.get("id")).longValue();
      var req=request("SPECIAL-CONFIG","2026-11");var foreign=new MonthlyPriceRequest(req.family(),"220",req.conditions(),BigDecimal.ONE);
      assertThat(policies.read(Set.of(req,foreign),false)).containsKeys(req,foreign);
      var update=new MaterialSpecialPriceConfiguration.Input("SPECIAL-CONFIG","信号调理芯片","SNU501","","ALL","INQUIRY","LATEST_VALID",true,null,1L);
      service.save(id,update,"finance2");assertThat(service.list("SPECIAL-CONFIG").getFirst()).containsEntry("updatedBy","finance2");
      assertThatThrownBy(()->service.save(id,update,"stale")).isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
      auth.setDetails(Map.of("businessUnitType","HOUSEHOLD"));assertThat(service.list("SPECIAL-CONFIG")).isEmpty();assertThat(service.material("SPECIAL-CONFIG")).isEmpty();
      assertThatThrownBy(()->service.save(id,update,"foreign")).isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    } finally {org.springframework.security.core.context.SecurityContextHolder.clearContext();}
  }

}
