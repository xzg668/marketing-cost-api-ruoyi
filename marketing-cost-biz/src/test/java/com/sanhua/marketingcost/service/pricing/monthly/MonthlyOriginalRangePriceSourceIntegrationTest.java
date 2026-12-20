package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.impl.*;
import com.sanhua.marketingcost.service.pricing.*;
import com.sanhua.marketingcost.formula.workbook.WorkbookFormulaCompiler.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.mapper.monthly.*;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.utility.*;

@Tag("integration")
class MonthlyOriginalRangePriceSourceIntegrationTest {
  static final MySQLContainer<?> MYSQL=new MySQLContainer<>(DockerImageName.parse(System.getProperty("mpp.mysql.image","mysql:8.4")).asCompatibleSubstituteFor("mysql"))
      .withDatabaseName("mpp_original_range_test").withUsername("root").withPassword("mpp-factor-range-test-only").withConfigurationOverride("monthly-pricing/mysql");
  static com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader financeReader;static JdbcTemplate jdbc;static MonthlyOriginalRangePriceSource source;static AtomicInteger prepared=new AtomicInteger();
  static PriceRangeFactorRuleMapper rules;static OriginalRangeRuleSnapshot snapshots;static OriginalRangePriceRuntime runtime;static Map<String,Long> originalBatches=new HashMap<>();static FinanceEffectivePriceService effective;static org.springframework.transaction.support.TransactionTemplate transaction;
  static MonthlyMaterialPriceService operation;static MonthlyPriceDocumentCodec codec;static AtomicInteger sourceCalls=new AtomicInteger();
  @BeforeAll static void database() throws Exception {
    MYSQL.start();var original=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
    var ds=new DelegatingDataSource(original){@Override public java.sql.Connection getConnection() throws java.sql.SQLException{
      var connection=super.getConnection();return (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args)->{
        if(method.getName().equals("prepareStatement"))prepared.incrementAndGet();try{return method.invoke(connection,args);}catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
      });
    }};jdbc=new JdbcTemplate(ds);assertThat(jdbc.queryForObject("SELECT @@version",String.class)).startsWith(System.getProperty("mpp.mysql.expected-version","8.4"));
    new ResourceDatabasePopulator(new ClassPathResource("monthly-pricing/original-range-source-schema.sql")).execute(ds);
    jdbc.execute("CREATE TABLE lp_quote_tech_data_version(id BIGINT PRIMARY KEY)");new ResourceDatabasePopulator(new ClassPathResource("monthly-pricing/pre-v342-schema.sql")).execute(ds);
    for(String migration:List.of("V342__monthly_material_price_storage.sql","V344__monthly_material_price_single_table.sql","V354__invoice_price_import.sql","V360__finance_correction_monthly_price.sql","V364__household_inquiry_header_schema.sql","V365__household_monthly_source_revision.sql","V372__monthly_price_disable.sql","V366__household_model_specification_match.sql")){
      MYSQL.copyFileToContainer(MountableFile.forClasspathResource("db/"+migration),"/tmp/scrap-monthly.sql");var result=MYSQL.execInContainer("sh","-c","MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot --default-character-set=utf8mb4 mpp_original_range_test < /tmp/scrap-monthly.sql");assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
    }
    // This isolated schema omits unrelated tables required to run V398 and V399 in full.
    jdbc.execute("ALTER TABLE lp_price_range_item ADD COLUMN row_voided TINYINT NOT NULL DEFAULT 0");
    jdbc.execute("ALTER TABLE lp_household_inquiry_price ADD COLUMN row_voided TINYINT NOT NULL DEFAULT 0");
    jdbc.execute("ALTER TABLE lp_factor_upload_batch ADD COLUMN range_workbook_group CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL");
    var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);configuration.addMapper(MonthlyOriginalRangeSourceMapper.class);for(var mapper:List.of(PriceLinkedItemMapper.class,PriceRangeFactorRuleMapper.class,FinanceEffectivePriceMapper.class,MaterialPriceMonthMapper.class,PriceRangeItemMapper.class,OaFormMapper.class))configuration.addMapper(mapper);for(var mapper:List.of(com.sanhua.marketingcost.mapper.FactorIdentityMapper.class,com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.class,com.sanhua.marketingcost.mapper.FactorMonthlyPriceMapper.class,com.sanhua.marketingcost.mapper.FactorRowRefMapper.class))configuration.addMapper(mapper);configuration.addMapper(MonthlySupplierInputMapper.class);configuration.addMapper(MonthlyPriceStorageMapper.class);configuration.addMapper(MonthlyPriceLinkMapper.class);var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(configuration);
    var sql=new SqlSessionTemplate(factory.getObject());codec=new MonthlyPriceDocumentCodec(new ObjectMapper());
    var finance=new com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader(sql.getMapper(com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.class),sql.getMapper(com.sanhua.marketingcost.mapper.FactorMonthlyPriceMapper.class),sql.getMapper(com.sanhua.marketingcost.mapper.FactorIdentityMapper.class),sql.getMapper(com.sanhua.marketingcost.mapper.FactorRowRefMapper.class));
    financeReader=finance;
    var json=new ObjectMapper().findAndRegisterModules();rules=sql.getMapper(PriceRangeFactorRuleMapper.class);snapshots=new OriginalRangeRuleSnapshot(json);var calculator=new OriginalLinkedRuleCalculator();
    var publicationSource=new OriginalLinkedPublicationSource(new OriginalLinkedWorkbookParser(new FactorCanonicalKeyServiceImpl(new PriceLinkedType2TextNormalizerImpl())),new OriginalLinkedRuleSnapshot(json),sql.getMapper(FactorUploadBatchMapper.class),sql.getMapper(FactorIdentityMapper.class));
    effective=new FinanceEffectivePriceService(sql.getMapper(FinanceEffectivePriceMapper.class),sql.getMapper(PriceLinkedItemMapper.class),rules,sql.getMapper(FactorUploadBatchMapper.class),finance,new OriginalRangeRuleSnapshot(json),calculator,new OriginalRangeRuleCalculator(),json,publicationSource);
    transaction=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(ds));
    runtime=new OriginalRangePriceRuntime(snapshots,new OriginalRangeRuleCalculator(),finance,sql.getMapper(PriceRangeItemMapper.class),sql.getMapper(OaFormMapper.class),json);
    source=new MonthlyOriginalRangePriceSource(sql.getMapper(MonthlyOriginalRangeSourceMapper.class),new MaterialPriceMonthSelector(sql.getMapper(MaterialPriceMonthMapper.class)),finance,effective,sql.getMapper(MonthlySupplierInputMapper.class),new SupplierPriceSelectionService(null,null),runtime,codec);
    var storage=new MonthlyPriceStorage(sql.getMapper(MonthlyPriceStorageMapper.class),codec,sql.getMapper(MonthlyPriceLinkMapper.class));operation=new MonthlyMaterialPriceService(storage,new DataSourceTransactionManager(ds),codec,(context,requests,dependencies)->{sourceCalls.incrementAndGet();return source.read(context,requests);});
  }
  @AfterAll static void stop(){MYSQL.stop();}
  static long publication(String bu,String month,String org){
    String batch=UUID.randomUUID().toString();jdbc.update("INSERT INTO lp_factor_upload_batch(batch_no,import_type,price_month,business_unit_type,file_name,file_sha256,content_hash,uploaded_by,status,price_org_code,publication_revision,default_scheme_code,published_at) VALUES(?,'FINANCE_BASE',?,?,'finance-range-original.xlsx',?,?,'finance-fixture','PUBLISHED',?,1,'DEFAULT',NOW())",batch,month,bu,"a".repeat(64),"b".repeat(64),org);long id=jdbc.queryForObject("SELECT id FROM lp_factor_upload_batch WHERE batch_no=?",Long.class,batch);
    for(String factor:org.equals("220")?List.of(PriceFactorContext.COPPER,"AVG|304/2B/1219"):List.of(PriceFactorContext.COPPER)){
      String seq=UUID.randomUUID().toString();jdbc.update("INSERT INTO lp_factor_identity(business_unit_type,factor_seq_no,factor_name,short_name,price_source,canonical_factor_key) VALUES(?, ?,?,?,'AVG',?)",bu,seq,factor,factor,factor);long identity=jdbc.queryForObject("SELECT id FROM lp_factor_identity WHERE factor_seq_no=?",Long.class,seq);
      for(String condition:org.equals("220")?List.of("NON_TENDER","TENDER"):List.of("GENERAL")){
        int value=factor.equals(PriceFactorContext.COPPER)?100:condition.equals("TENDER")?5:10;
        jdbc.update("INSERT INTO lp_factor_monthly_price(factor_identity_id,price_month,price,tax_included,source_upload_batch_id,status,price_org_code,scheme_code,condition_code,revision_no,unit,published_at) VALUES(?,?,?,1,?,'PUBLISHED',?,'DEFAULT',?,1,'CNY/KG',NOW())",identity,month,value,id,org,condition);long priceId=jdbc.queryForObject("SELECT id FROM lp_factor_monthly_price WHERE factor_identity_id=? AND condition_code=?",Long.class,identity,condition);
        jdbc.update("INSERT INTO lp_factor_row_ref(factor_upload_batch_id,source_sheet_name,source_row_number,factor_identity_id,factor_monthly_price_id,source_column_number,source_cell_ref,scheme_code,condition_code,source_value_text,source_unit,source_number_format,conversion_basis) VALUES(?,'财务基价',?,?,?,4,?,'DEFAULT',?,?,'CNY/KG','0.000000','IDENTITY')",id,factor.equals(PriceFactorContext.COPPER)?3:4,identity,priceId,factor.equals(PriceFactorContext.COPPER)?"D3":"D4",condition,Integer.toString(value));
      }
    }return id;
  }
  static Context context(String bu,String month,String org){return new Context(bu,"MPP05-FACTOR-RANGE",1L,"TOP",YearMonth.parse(month),YearMonth.parse(month).atDay(23).atStartOfDay(),"fixture",org);}
  static MonthlyPriceRequest request(String code,String bu,String month,String org,String quantity){return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.parse(month),bu,code,"SPEC","\u4ef6","CNY",TaxBasis.EXCLUDED,null),org,NonCuConditions.empty(),new BigDecimal(quantity));}
  static String code(){return "MPP05-factor-"+UUID.randomUUID();}
  static OriginalRangeWorkbookParser.CellSource cell(String sheet,String address,String value){return new OriginalRangeWorkbookParser.CellSource(new Address(sheet,address),value,"NUMERIC",null,"0.000000");}
  static long originalBatch(String bu,String month){
    return originalBatches.computeIfAbsent(bu+":"+month,ignored->{String batch=UUID.randomUUID().toString();jdbc.update("INSERT INTO lp_factor_upload_batch(batch_no,import_type,price_month,business_unit_type,file_name,file_sha256,content_hash,uploaded_by,status,price_org_code,parser_version) VALUES(?,'RANGE_ORIGINAL',?,?,'range-original.xlsx',?,?,'source-fixture','PUBLISHED','210','RANGE_ORIGINAL_V1')",batch,month,bu,"f".repeat(64),"c".repeat(64));return jdbc.queryForObject("SELECT id FROM lp_factor_upload_batch WHERE batch_no=?",Long.class,batch);});
  }
  static PriceRangeFactorRule rule(String code,String bu,String month,String supplier,String lowPrice,String highPrice){return rule(code,bu,month,"210",supplier,lowPrice,highPrice,PriceFactorContext.COPPER);}
  static PriceRangeFactorRule rule(String code,String bu,String month,String org,String supplier,String lowPrice,String highPrice,String factorKey){
    return rule(code,bu,month,org,supplier,supplier,lowPrice,highPrice,factorKey);
  }
  static PriceRangeFactorRule rule(String code,String bu,String month,String org,String supplier,String supplierName,String lowPrice,String highPrice,String factorKey){
    var key=new MaterialPriceRuleKey(bu,org,code,supplier,supplierName,"SPEC","\u4ef6");var split=new BigDecimal(factorKey.equals(PriceFactorContext.COPPER)?"100":"7");var lower=new OriginalRangeWorkbookParser.Bounds(BigDecimal.ZERO,split,true,true);var upper=new OriginalRangeWorkbookParser.Bounds(split,new BigDecimal("200"),false,true);
    var low=new OriginalRangeWorkbookParser.Band(lower,cell("RangeMatrix","H1","0-"+split.toPlainString()),new Address("RangeMatrix","H8"),cell("RangeMatrix","H8",lowPrice),new CompiledFormula(lowPrice,List.of(),Map.of()),new BigDecimal(lowPrice),null);
    var high=new OriginalRangeWorkbookParser.Band(upper,cell("RangeMatrix","I1",split.toPlainString()+"-200"),new Address("RangeMatrix","I8"),cell("RangeMatrix","I8",highPrice),new CompiledFormula(highPrice,List.of(),Map.of()),new BigDecimal(highPrice),null);
    var original=new OriginalRangeWorkbookParser.Rule(key,"fixture factor material","RangeOriginal",8,cell("RangeOriginal","H8",lowPrice),false,factorKey,FactorPriceUnit.CNY_KG,"RangeMatrix",8,"SPEC",supplier,"EXACT_SOURCE_IDENTITY",List.of(low,high),List.of());
    var row=new PriceRangeFactorRule();row.setBusinessUnitType(bu);row.setOrgCode(org);row.setMaterialCode(code);row.setMaterialName("fixture factor material");row.setSpecModel("SPEC");row.setPriceUnit("\u4ef6");row.setSupplierCode(supplier);row.setSupplierName(supplierName);row.setFactorCode(factorKey);row.setFactorName("Copper");row.setFactorUnit(FactorPriceUnit.CNY_KG.name());row.setVersionNo(1);row.setImportBatchNo("original-range-fixture");row.setEffectiveFrom(YearMonth.parse(month).atDay(1));row.setCurrentFlag(1);row.setCreatedAt(LocalDateTime.now());row.setUpdatedAt(LocalDateTime.now());row.setPricingMonth(month);row.setRuleIdentityKey(key.identityKey());row.setRuleStatus("PUBLISHED");row.setSourceUploadBatchId(originalBatch(bu,month));row.setSourceInputSnapshotJson(snapshots.write(List.of(original),"controlled-range-version"));row.setSourceFile("range-original.xlsx");row.setSourceSheet("RangeOriginal");rules.insert(row);
    for(var band:List.of(low,high))jdbc.update("INSERT INTO lp_price_range_item(org_code,supplier_code,supplier_name,material_code,material_name,spec_model,unit,range_low,lower_inclusive,range_high,upper_inclusive,range_basis,factor_rule_id,factor_code,price_excl_tax,tax_included,effective_from,business_unit_type,created_at,updated_at,source_sheet_name,source_cell_ref,source_value_text,source_formula_expr,import_batch_no) VALUES(?,?,?,?,'fixture factor material','SPEC',?,?,?,?,?,'FACTOR',?,?,?,0,?,?,NOW(),NOW(),?,?,?,'original band cell formula','original-range-fixture')",org,supplier,supplierName,code,key.unit(),band.bounds().low(),band.bounds().lowerInclusive()?1:0,band.bounds().high(),band.bounds().upperInclusive()?1:0,row.getId(),factorKey,band.price(),YearMonth.parse(month).atDay(1),bu,band.address().sheet(),band.address().cell(),band.price().toPlainString());
    return row;
  }
  static void publish(String bu){transaction.executeWithoutResult(status->effective.generateScope(bu,"210"));}
  static MonthlyAdoptionPlan plan(MonthlyPriceRequest request,MonthlyAdoptionPlan.Selection selection){return new MonthlyAdoptionPlan(Map.of(request,selection),List.of(new MonthlyAdoptionPlan.Use("root/factor-range",request,BigDecimal.ONE)),Set.of());}
  @Test void explicitRatioConfigurationUsesHighestApplicableFactorBandWithoutReview() {
    String month="2057-02",material=code();publication("COMMERCIAL",month,"210");
    rule(material,"COMMERCIAL",month,"S1","10","90");rule(material,"COMMERCIAL",month,"S2","20","80");publish("COMMERCIAL");
    jdbc.update("INSERT INTO lp_supplier_supply_ratio(business_unit_type,material_code,material_name,spec_model,supplier_name,supplier_code,supply_ratio,is_active,deleted,selection_rule) VALUES('COMMERCIAL',?,'fixture','SPEC','S1','S1',NULL,1,0,'无供货比例取最高价')",material);
    var request=request(material,"COMMERCIAL",month,"210","1");var c=context("COMMERCIAL",month,"210");
    var resolved=operation.resolveCandidates(c,Set.of(request));assertThat(resolved.problems()).isEmpty();
    var selected=resolved.values().get(request).selection();assertThat(selected.fact().price()).isEqualByComparingTo("20");
    assertThat(selected.fact().evidence().json()).contains("CONFIGURED_HIGH","无供货比例");
    assertThat(c.supplierReviews().reviews()).isEmpty();
    assertThat(operation.adopt(c,plan(request,selected)).plan().selections().get(request).monthlyPriceId()).isNotNull();
  }

  @Test void publishedNameOnlySupplierProvidesRangePriceWithoutRepeatedSupplement() {
    String code=code(), month="2055-01";
    publication("COMMERCIAL",month,"210");
    rule(code,"COMMERCIAL",month,"210","","原稿完整供应商名称","10","20",PriceFactorContext.COPPER);
    publish("COMMERCIAL");
    var request=request(code,"COMMERCIAL",month,"210","1");
    var result=operation.resolveCandidates(context("COMMERCIAL",month,"210"),Set.of(request));
    assertThat(result.problems()).isEmpty();
    assertThat(result.values().get(request).selection().fact().price()).isEqualByComparingTo("10");
    var included=new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.parse(month),"COMMERCIAL",code,"SPEC","件","CNY",TaxBasis.INCLUDED,null),"210",NonCuConditions.empty(),BigDecimal.ONE);
    assertThat(source.read(context("COMMERCIAL",month,"210"),Set.of(included)).problems().get(included).reason())
        .isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
  }
  @Test void actualPublishedFactorBandAdoptsIndependentlyOfQuantityAndRetainsAllSourceEvidence(){
    String month="2026-10";String code=code();long batch=publication("COMMERCIAL",month,"210");var row=rule(code,"COMMERCIAL",month,"S1","10","20");publish("COMMERCIAL");var r=request(code,"COMMERCIAL",month,"210","1");var c=context("COMMERCIAL",month,"210");var result=operation.resolveCandidates(c,Set.of(r));assertThat(result.problems()).isEmpty();var chosen=result.values().get(r).selection();assertThat(chosen.fact().price()).isEqualByComparingTo("10");assertThat(chosen.applicability().matches(request(code,"COMMERCIAL",month,"210","10000"))).isTrue();assertThat(chosen.applicability().matches(request(code,"COMMERCIAL",month,"220","1"))).isFalse();assertThat(chosen.fact().evidence().json()).contains("range-original.xlsx","finance-range-original.xlsx","RangeMatrix","H8","controlled-range-version");
    var saved=operation.adopt(c,plan(r,chosen));long id=saved.plan().selections().get(r).monthlyPriceId();jdbc.update("DELETE FROM lp_price_range_item WHERE factor_rule_id=?",row.getId());jdbc.update("DELETE FROM lp_finance_effective_price WHERE original_id=? AND price_type='RANGE'",row.getId());jdbc.update("DELETE FROM lp_price_range_factor_rule WHERE id=?",row.getId());jdbc.update("DELETE FROM lp_factor_row_ref WHERE factor_upload_batch_id=?",batch);jdbc.update("DELETE FROM lp_factor_monthly_price WHERE source_upload_batch_id=?",batch);jdbc.update("DELETE FROM lp_factor_upload_batch WHERE id=?",batch);int calls=sourceCalls.get();var later=request(code,"COMMERCIAL",month,"210","10000");assertThat(operation.resolveCandidates(c,Set.of(later)).values().get(later).selection().monthlyPriceId()).isEqualTo(id);assertThat(sourceCalls.get()).isEqualTo(calls);assertThat(operation.readByIds("COMMERCIAL",Set.of(id)).get(id).fact().evidence()).isEqualTo(chosen.fact().evidence());
    var scenarios = MonthlyScenarioTestSupport.create(null);
    var savedPrices = Map.of(r, operation.readByIds("COMMERCIAL", Set.of(id)).get(id));
    var copper = new BigDecimal("120000");
    assertThat(scenarios.calculate(savedPrices, copper).get(id).customerPrice()).isEqualByComparingTo("10");
    var linked = new CustomerMaterialPrices(copper, null, null, null, null, null, "联动");
    var pair = scenarios.calculateMaterials(savedPrices, linked, Map.of()).get(id);
    assertThat(pair.financialPrice()).isEqualByComparingTo("10");assertThat(pair.customerPrice()).isEqualByComparingTo("20");

  }
  @Test void missingFinanceAndMissingPublishedResultWaitWithoutGeneratingDuringReads(){
    String code=code();String month="2026-01";rule(code,"HOUSEHOLD",month,"S1","10","20");var r=request(code,"HOUSEHOLD",month,"210","1");var c=context("HOUSEHOLD",month,"210");assertThat(operation.resolveCandidates(c,Set.of(r)).problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);publication("HOUSEHOLD",month,"210");long before=jdbc.queryForObject("SELECT COUNT(*) FROM lp_finance_effective_price",Long.class);assertThat(operation.resolveCandidates(c,Set.of(r)).problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_finance_effective_price",Long.class)).isEqualTo(before);publish("HOUSEHOLD");assertThat(operation.resolveCandidates(c,Set.of(r)).values().get(r).selection().fact().price()).isEqualByComparingTo("10");
  }
  @Test void legitimateZeroIsNotMissingAndTheWholeScopeMonthDoesNotFallBackPerMaterial(){
    String month="2026-02";String code=code();publication("HOUSEHOLD",month,"210");rule(code,"HOUSEHOLD",month,"S1","0","20");publish("HOUSEHOLD");var r=request(code,"HOUSEHOLD",month,"210","1");assertThat(operation.resolveCandidates(context("HOUSEHOLD",month,"210"),Set.of(r)).values().get(r).selection().fact().price()).isZero();rule(code(),"HOUSEHOLD","2026-03","S1","10","20");var next=request(code,"HOUSEHOLD","2026-03","210","1");var missing=source.read(context("HOUSEHOLD","2026-03","210"),Set.of(next));assertThat(missing.values()).isEmpty();assertThat(missing.problems().get(next).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
  }
  @Test void missingCurrentBandIsUnavailableAndNeverAdoptsThePublishedValueAlone(){
    String month="2026-04";String code=code();publication("HOUSEHOLD",month,"210");var row=rule(code,"HOUSEHOLD",month,"S1","10","20");publish("HOUSEHOLD");var r=request(code,"HOUSEHOLD",month,"210","1");jdbc.update("DELETE FROM lp_price_range_item WHERE factor_rule_id=? AND source_cell_ref='H8'",row.getId());
    try {
      var result = operation.resolveCandidates(context("HOUSEHOLD",month,"210"), Set.of(r));
      assertThat(result.values()).isEmpty();
      assertThat(result.problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
      assertThat(result.problems().get(r).message()).contains("区间价格已失效");
      assertThat(operation.lookup(Set.of(r)).missing()).contains(r);
    } finally {
      jdbc.update("UPDATE lp_price_range_factor_rule SET rule_status='REJECTED' WHERE id=?",row.getId());
    }
  }
  @Test void actualRangeSupplierPolicyWaitsThenUsesItsPublishedFinancialCandidates(){
    String month="2026-05";String code=code();publication("COMMERCIAL",month,"210");rule(code,"COMMERCIAL",month,"S1","10","20");rule(code,"COMMERCIAL",month,"S2","11","21");publish("COMMERCIAL");var c=context("COMMERCIAL",month,"210");var r=request(code,"COMMERCIAL",month,"210","1");assertThat(operation.resolveCandidates(c,Set.of(r)).problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);assertThat(c.supplierReviews().reviews()).hasSize(1);for(String supplier:List.of("S1","S2"))jdbc.update("INSERT INTO lp_supplier_supply_ratio(business_unit_type,material_code,material_name,spec_model,supplier_name,supplier_code,supply_ratio,is_active,deleted,source_batch_no) VALUES('COMMERCIAL',?,'fixture','SPEC',?,?,?,1,0,'factor-ratio-original')",code,supplier,supplier,new BigDecimal(supplier.equals("S1")?"0.8":"0.2"));var ready=operation.resolveCandidates(c,Set.of(r));assertThat(ready.problems()).isEmpty();assertThat(ready.values().get(r).selection().fact().price()).isEqualByComparingTo("10");
  }
  @Test void thousandFactorMaterialsReadFinanceAndBandsInBoundedBatchesWithoutWrites(){
    String month="2026-08";publication("HOUSEHOLD",month,"210");var requests=new LinkedHashSet<MonthlyPriceRequest>();for(int i=0;i<1000;i++){String code=code();rule(code,"HOUSEHOLD",month,"S1","10","20");requests.add(request(code,"HOUSEHOLD",month,"210","1"));}publish("HOUSEHOLD");long before=jdbc.queryForObject("SELECT COUNT(*) FROM lp_finance_effective_price",Long.class);prepared.set(0);var result=source.read(context("HOUSEHOLD",month,"210"),requests);int count=prepared.get();assertThat(result.values()).hasSize(1000);assertThat(result.problems()).isEmpty();assertThat(count).isLessThanOrEqualTo(88);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_finance_effective_price",Long.class)).isEqualTo(before);
  }
  @Test void aCurrentOriginalFactorRuleIsNotBlockedByLegacyHistoryWhoseIdentityWasNeverBackfilled(){
    String code=code();String month="2026-06";publication("HOUSEHOLD",month,"210");var current=rule(code,"HOUSEHOLD",month,"S1","10","20");jdbc.update("UPDATE lp_price_range_factor_rule SET version_no=2 WHERE id=?",current.getId());current.setVersionNo(2);
    jdbc.update("INSERT INTO lp_price_range_factor_rule(business_unit_type,material_code,material_name,spec_model,factor_code,factor_unit,price_unit,version_no,import_batch_no,effective_from,current_flag,created_at,updated_at,pricing_month,org_code,supplier_code,supplier_name,rule_identity_key,rule_status) VALUES('HOUSEHOLD',?,'legacy factor history','SPEC','CU','CNY_KG',?,1,'legacy-fixture',?,0,DATE_SUB(NOW(),INTERVAL 1 DAY),DATE_SUB(NOW(),INTERVAL 1 DAY),?,'210','S1','S1',NULL,'LEGACY')",code,current.getPriceUnit(),YearMonth.parse(month).atDay(1),month);publish("HOUSEHOLD");
    var r=request(code,"HOUSEHOLD",month,"210","1");var result=operation.resolveCandidates(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.problems()).isEmpty();assertThat(result.values().get(r).selection().fact().price()).isEqualByComparingTo("10");assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_range_factor_rule WHERE material_code=? AND rule_identity_key IS NULL",Long.class,code)).isEqualTo(1);
  }
  @Test void organization220MatchesTheExistingDefaultFinancialP0EvenWhenCallerSusTenderAndCopperDiffer(){
    String code=code();String month="2026-07";publication("COMMERCIAL",month,"220");var row=rule(code,"COMMERCIAL",month,"220","S1","10","20","AVG|304/2B/1219");transaction.executeWithoutResult(status->effective.generateScope("COMMERCIAL","220"));
    var base=financeReader.readDefault(new com.sanhua.marketingcost.dto.FinanceFactorImportContext("COMMERCIAL","220",month,null,null),code).financial();var saved=effective.require(row,base);var rawBands=jdbc.query("SELECT * FROM lp_price_range_item WHERE factor_rule_id=? ORDER BY id",org.springframework.jdbc.core.BeanPropertyRowMapper.newInstance(PriceRangeItem.class),row.getId());var form=new OaForm();form.setBoardTender(true);form.setSus304Price(new BigDecimal("3000"));form.setCopperPrice(new BigDecimal("999999"));var run=new com.sanhua.marketingcost.dto.CostRunContext();run.setBusinessUnitType("COMMERCIAL");run.setPriceOrgCode("220");run.setPricingMonth(month);run.setPriceAsOfTime(YearMonth.parse(month).atDay(23).atStartOfDay());run.setPriceScenarioType("FINANCE_QUOTE_BASE");
    var original=runtime.resolveSaved(row,"MPP05-FACTOR-RANGE",run,new SupplierPreferredPriceSelection<>(row,"fixture"),new OriginalRangePriceRuntime.PreparedInputs(form,Map.of(row.getId(),rawBands)),saved,effective.calculation(saved));assertThat(original.unitPrice()).isEqualByComparingTo("20");
    var ordinary=request(code,"COMMERCIAL",month,"220","1");var r=new MonthlyPriceRequest(ordinary.family(),"220",new NonCuConditions(new BoardTerms(new BigDecimal("3000"),null,true)),BigDecimal.ONE);var c=context("COMMERCIAL",month,"220");var result=operation.resolveCandidates(c,Set.of(r));assertThat(result.problems()).isEmpty();var chosen=result.values().get(r).selection();assertThat(chosen.fact().price()).isEqualByComparingTo(original.unitPrice());assertThat(chosen.fact().evidence().json()).contains("NON_TENDER").doesNotContain("999999");var other=new MonthlyPriceRequest(ordinary.family(),"220",new NonCuConditions(new BoardTerms(new BigDecimal("25000"),null,false)),new BigDecimal("1000"));assertThat(chosen.applicability().matches(other)).isTrue();var receipt=operation.adopt(c,plan(r,chosen));int calls=sourceCalls.get();assertThat(operation.resolveCandidates(c,Set.of(other)).values().get(other).selection().monthlyPriceId()).isEqualTo(receipt.plan().selections().get(r).monthlyPriceId());assertThat(sourceCalls.get()).isEqualTo(calls);
  }
  @Test void singleSupplierWithZeroRatioUsesItsPublishedBandWithoutRegeneration() {
    String code=code(),month="2040-02"; publication("COMMERCIAL",month,"210"); rule(code,"COMMERCIAL",month,"S1","10","20"); publish("COMMERCIAL");
    var before=jdbc.queryForList("SELECT * FROM lp_finance_effective_price WHERE material_code=? ORDER BY id",code);
    var req=request(code,"COMMERCIAL",month,"210","1"); assertThat(source.read(context("COMMERCIAL",month,"210"),Set.of(req)).problems()).isEmpty();
    jdbc.update("INSERT INTO lp_supplier_supply_ratio(business_unit_type,material_code,material_name,spec_model,supplier_name,supplier_code,supply_ratio,is_active,deleted) VALUES('COMMERCIAL',?,'fixture','SPEC','S1','S1',0,1,0)",code);
    var result=source.read(context("COMMERCIAL",month,"210"),Set.of(req)); assertThat(result.problems()).isEmpty(); assertThat(result.values()).containsKey(req);
    assertThat(jdbc.queryForList("SELECT * FROM lp_finance_effective_price WHERE material_code=? ORDER BY id",code)).isEqualTo(before);
  }
}
