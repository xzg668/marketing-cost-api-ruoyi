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
class MonthlyLegacyRangePriceSourceIntegrationTest {
  static final MySQLContainer<?> MYSQL=new MySQLContainer<>(DockerImageName.parse(System.getProperty("mpp.mysql.image","mysql:8.4")).asCompatibleSubstituteFor("mysql"))
      .withDatabaseName("mpp_legacy_range_test").withUsername("root").withPassword("mpp-legacy-range-test-only").withConfigurationOverride("monthly-pricing/mysql");
  static MonthlyLegacyRangeSourceMapper sourceRows;
  static com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader financeReader;static JdbcTemplate jdbc;static MonthlyLegacyRangePriceSource source;static AtomicInteger prepared=new AtomicInteger();
  static PriceRangeFactorRuleMapper rules;static OriginalRangeRuleSnapshot snapshots;static OriginalRangePriceRuntime runtime;static RangePriceResolver engine;static SupplierPreferredPriceSelector preferred;static Map<String,Long> originalBatches=new HashMap<>();static FinanceEffectivePriceService effective;static org.springframework.transaction.support.TransactionTemplate transaction;
  static MonthlyMaterialPriceService operation;static MonthlyPriceDocumentCodec codec;static AtomicInteger sourceCalls=new AtomicInteger();
  @BeforeAll static void database() throws Exception {
    MYSQL.start();var original=new DriverManagerDataSource(MYSQL.getJdbcUrl(),MYSQL.getUsername(),MYSQL.getPassword());
    var ds=new DelegatingDataSource(original){@Override public java.sql.Connection getConnection() throws java.sql.SQLException{
      var connection=super.getConnection();return (java.sql.Connection)java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),new Class<?>[]{java.sql.Connection.class},(proxy,method,args)->{
        if(method.getName().equals("prepareStatement"))prepared.incrementAndGet();try{return method.invoke(connection,args);}catch(java.lang.reflect.InvocationTargetException failure){throw failure.getCause();}
      });
    }};jdbc=new JdbcTemplate(ds);assertThat(jdbc.queryForObject("SELECT @@version",String.class)).startsWith(System.getProperty("mpp.mysql.expected-version","8.4"));
    new ResourceDatabasePopulator(new ClassPathResource("monthly-pricing/legacy-range-source-schema.sql")).execute(ds);
    jdbc.execute("CREATE TABLE lp_quote_tech_data_version(id BIGINT PRIMARY KEY)");new ResourceDatabasePopulator(new ClassPathResource("monthly-pricing/pre-v342-schema.sql")).execute(ds);
    for(String migration:List.of("V342__monthly_material_price_storage.sql","V344__monthly_material_price_single_table.sql","V354__invoice_price_import.sql","V360__finance_correction_monthly_price.sql","V364__household_inquiry_header_schema.sql","V365__household_monthly_source_revision.sql","V372__monthly_price_disable.sql","V366__household_model_specification_match.sql")){
      MYSQL.copyFileToContainer(MountableFile.forClasspathResource("db/"+migration),"/tmp/scrap-monthly.sql");var result=MYSQL.execInContainer("sh","-c","MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot --default-character-set=utf8mb4 mpp_legacy_range_test < /tmp/scrap-monthly.sql");assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
    }
    // This isolated schema omits unrelated tables required to run V398 and V399 in full.
    jdbc.execute("ALTER TABLE lp_price_range_item ADD COLUMN row_voided TINYINT NOT NULL DEFAULT 0");
    jdbc.execute("ALTER TABLE lp_household_inquiry_price ADD COLUMN row_voided TINYINT NOT NULL DEFAULT 0");
    jdbc.execute("ALTER TABLE lp_factor_upload_batch ADD COLUMN range_workbook_group CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL");
    var configuration=new com.baomidou.mybatisplus.core.MybatisConfiguration();configuration.setMapUnderscoreToCamelCase(true);configuration.addMapper(MonthlyLegacyRangeSourceMapper.class);for(var mapper:List.of(PriceLinkedItemMapper.class,PriceRangeFactorRuleMapper.class,FinanceEffectivePriceMapper.class,MaterialPriceMonthMapper.class,PriceRangeItemMapper.class,OaFormMapper.class,SupplierSupplyRatioMapper.class,SupplierPriceDecisionMapper.class,PriceVariableMapper.class))configuration.addMapper(mapper);for(var mapper:List.of(com.sanhua.marketingcost.mapper.FactorIdentityMapper.class,com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.class,com.sanhua.marketingcost.mapper.FactorMonthlyPriceMapper.class,com.sanhua.marketingcost.mapper.FactorRowRefMapper.class))configuration.addMapper(mapper);configuration.addMapper(MonthlySupplierInputMapper.class);configuration.addMapper(MonthlyPriceStorageMapper.class);configuration.addMapper(MonthlyPriceLinkMapper.class);var factory=new com.baomidou.mybatisplus.extension.spring.MybatisSqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(configuration);
    var sql=new SqlSessionTemplate(factory.getObject());codec=new MonthlyPriceDocumentCodec(new ObjectMapper());
    var finance=new com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader(sql.getMapper(com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.class),sql.getMapper(com.sanhua.marketingcost.mapper.FactorMonthlyPriceMapper.class),sql.getMapper(com.sanhua.marketingcost.mapper.FactorIdentityMapper.class),sql.getMapper(com.sanhua.marketingcost.mapper.FactorRowRefMapper.class));
    financeReader=finance;
    var json=new ObjectMapper().findAndRegisterModules();rules=sql.getMapper(PriceRangeFactorRuleMapper.class);snapshots=new OriginalRangeRuleSnapshot(json);var calculator=new OriginalLinkedRuleCalculator();
    var publicationSource=new OriginalLinkedPublicationSource(new OriginalLinkedWorkbookParser(new FactorCanonicalKeyServiceImpl(new PriceLinkedType2TextNormalizerImpl())),new OriginalLinkedRuleSnapshot(json),sql.getMapper(FactorUploadBatchMapper.class),sql.getMapper(FactorIdentityMapper.class));
    effective=new FinanceEffectivePriceService(sql.getMapper(FinanceEffectivePriceMapper.class),sql.getMapper(PriceLinkedItemMapper.class),rules,sql.getMapper(FactorUploadBatchMapper.class),finance,new OriginalRangeRuleSnapshot(json),calculator,new OriginalRangeRuleCalculator(),json,publicationSource);
    transaction=new org.springframework.transaction.support.TransactionTemplate(new DataSourceTransactionManager(ds));
    runtime=new OriginalRangePriceRuntime(snapshots,new OriginalRangeRuleCalculator(),finance,sql.getMapper(PriceRangeItemMapper.class),sql.getMapper(OaFormMapper.class),json);
    preferred=new SupplierPreferredPriceSelector(new SupplierSupplyRatioResolveServiceImpl(sql.getMapper(SupplierSupplyRatioMapper.class)));var monthSelector=new MaterialPriceMonthSelector(sql.getMapper(MaterialPriceMonthMapper.class));var supplierPolicy=new SupplierPriceSelectionService(sql.getMapper(SupplierSupplyRatioMapper.class),sql.getMapper(SupplierPriceDecisionMapper.class));
    engine=new RangePriceResolver(sql.getMapper(PriceRangeItemMapper.class),rules,sql.getMapper(OaFormMapper.class),preferred,monthSelector,runtime,effective,new FinanceEffectivePriceSelectionService(effective,supplierPolicy),supplierPolicy);
    sourceRows=sql.getMapper(MonthlyLegacyRangeSourceMapper.class);
    source=new MonthlyLegacyRangePriceSource(sourceRows,monthSelector,finance,new FactorCanonicalKeyServiceImpl(new PriceLinkedType2TextNormalizerImpl()),sql.getMapper(MonthlySupplierInputMapper.class),preferred,engine,codec,new ObjectMapper().findAndRegisterModules());
    var storage=new MonthlyPriceStorage(sql.getMapper(MonthlyPriceStorageMapper.class),codec,sql.getMapper(MonthlyPriceLinkMapper.class));operation=new MonthlyMaterialPriceService(storage,new DataSourceTransactionManager(ds),codec,(context,requests,dependencies)->{sourceCalls.incrementAndGet();return source.read(context,requests);});
  }
  @Test void largeSavedSnapshotsKeepNewestVersionOrderWithoutDatabaseFilesort() throws Exception {
    String code=code();
    var old=legacy(code,"COMMERCIAL","2026-10",true,"S1");
    var newest=legacy(code,"COMMERCIAL","2026-10",true,"S2");
    var sameVersion=legacy(code,"COMMERCIAL","2026-10",true,"S3");
    String payload="{\"padding\":\""+"x".repeat(1_000_000)+"\"}";
    jdbc.update("UPDATE lp_price_range_factor_rule SET version_no=2,source_input_snapshot_json=? WHERE id IN (?,?)", payload,newest.getId(),sameVersion.getId());
    var found=transaction.execute(status->{
      jdbc.execute("SET SESSION sort_buffer_size=32768");
      return sourceRows.rules("COMMERCIAL","210",Set.of(code));
    });
    assertThat(found).extracting(PriceRangeFactorRule::getId).containsExactly(sameVersion.getId(),newest.getId(),old.getId());
    assertThat(new ObjectMapper().readTree(found.getFirst().getSourceInputSnapshotJson()).path("padding").asText().equals("x".repeat(1_000_000))).isTrue();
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
  static Context context(String bu,String month,String org){return new Context(bu,"MPP05-LEGACY-RANGE",1L,"TOP",YearMonth.parse(month),YearMonth.parse(month).atDay(23).atStartOfDay(),"fixture",org);}
  static MonthlyPriceRequest request(String code,String bu,String month,String org,String quantity){return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.parse(month),bu,code,"SPEC","\u4ef6","CNY",TaxBasis.EXCLUDED,null),org,NonCuConditions.empty(),new BigDecimal(quantity));}
  static String code(){return "MPP05-factor-"+UUID.randomUUID();}
  static OriginalRangeWorkbookParser.CellSource cell(String sheet,String address,String value){return new OriginalRangeWorkbookParser.CellSource(new Address(sheet,address),value,"NUMERIC",null,"0.000000");}
  static long originalBatch(String bu,String month){
    return originalBatches.computeIfAbsent(bu+":"+month,ignored->{String batch=UUID.randomUUID().toString();jdbc.update("INSERT INTO lp_factor_upload_batch(batch_no,import_type,price_month,business_unit_type,file_name,file_sha256,content_hash,uploaded_by,status,price_org_code,parser_version) VALUES(?,'RANGE_ORIGINAL',?,?,'range-original.xlsx',?,?,'source-fixture','PUBLISHED','210','RANGE_ORIGINAL_V1')",batch,month,bu,"f".repeat(64),"c".repeat(64));return jdbc.queryForObject("SELECT id FROM lp_factor_upload_batch WHERE batch_no=?",Long.class,batch);});
  }
  static PriceRangeFactorRule rule(String code,String bu,String month,String supplier,String lowPrice,String highPrice){return rule(code,bu,month,"210",supplier,lowPrice,highPrice,PriceFactorContext.COPPER);}
  static PriceRangeFactorRule rule(String code,String bu,String month,String org,String supplier,String lowPrice,String highPrice,String factorKey){
    var key=new MaterialPriceRuleKey(bu,org,code,supplier,supplier,"SPEC","\u4ef6");var split=new BigDecimal(factorKey.equals(PriceFactorContext.COPPER)?"100":"7");var lower=new OriginalRangeWorkbookParser.Bounds(BigDecimal.ZERO,split,true,true);var upper=new OriginalRangeWorkbookParser.Bounds(split,new BigDecimal("200"),false,true);
    var low=new OriginalRangeWorkbookParser.Band(lower,cell("RangeMatrix","H1","0-"+split.toPlainString()),new Address("RangeMatrix","H8"),cell("RangeMatrix","H8",lowPrice),new CompiledFormula(lowPrice,List.of(),Map.of()),new BigDecimal(lowPrice),null);
    var high=new OriginalRangeWorkbookParser.Band(upper,cell("RangeMatrix","I1",split.toPlainString()+"-200"),new Address("RangeMatrix","I8"),cell("RangeMatrix","I8",highPrice),new CompiledFormula(highPrice,List.of(),Map.of()),new BigDecimal(highPrice),null);
    var original=new OriginalRangeWorkbookParser.Rule(key,"fixture factor material","RangeOriginal",8,cell("RangeOriginal","H8",lowPrice),false,factorKey,FactorPriceUnit.CNY_KG,"RangeMatrix",8,"SPEC",supplier,"EXACT_SOURCE_IDENTITY",List.of(low,high),List.of());
    var row=new PriceRangeFactorRule();row.setBusinessUnitType(bu);row.setOrgCode(org);row.setMaterialCode(code);row.setMaterialName("fixture factor material");row.setSpecModel("SPEC");row.setPriceUnit("\u4ef6");row.setSupplierCode(supplier);row.setSupplierName(supplier);row.setFactorCode(factorKey);row.setFactorName("Copper");row.setFactorUnit(FactorPriceUnit.CNY_KG.name());row.setVersionNo(1);row.setImportBatchNo("original-range-fixture");row.setEffectiveFrom(YearMonth.parse(month).atDay(1));row.setCurrentFlag(1);row.setCreatedAt(LocalDateTime.now());row.setUpdatedAt(LocalDateTime.now());row.setPricingMonth(month);row.setRuleIdentityKey(key.identityKey());row.setRuleStatus("PUBLISHED");row.setSourceUploadBatchId(originalBatch(bu,month));row.setSourceInputSnapshotJson(snapshots.write(List.of(original),"controlled-range-version"));row.setSourceFile("range-original.xlsx");row.setSourceSheet("RangeOriginal");rules.insert(row);
    for(var band:List.of(low,high))jdbc.update("INSERT INTO lp_price_range_item(org_code,supplier_code,supplier_name,material_code,material_name,spec_model,unit,range_low,lower_inclusive,range_high,upper_inclusive,range_basis,factor_rule_id,factor_code,price_excl_tax,tax_included,effective_from,business_unit_type,created_at,updated_at,source_sheet_name,source_cell_ref,source_value_text,source_formula_expr,import_batch_no) VALUES(?,?,?,?,'fixture factor material','SPEC',?,?,?,?,?,'FACTOR',?,?,?,0,?,?,NOW(),NOW(),?,?,?,'original band cell formula','original-range-fixture')",org,supplier,supplier,code,key.unit(),band.bounds().low(),band.bounds().lowerInclusive()?1:0,band.bounds().high(),band.bounds().upperInclusive()?1:0,row.getId(),factorKey,band.price(),YearMonth.parse(month).atDay(1),bu,band.address().sheet(),band.address().cell(),band.price().toPlainString());
    return row;
  }
  static PriceRangeFactorRule legacy(String code,String bu,String month,boolean dated,String supplier){
    var row=rule(code,bu,month,supplier,"10","20");row.setRuleStatus("LEGACY");row.setSourceUploadBatchId(null);row.setSourceInputSnapshotJson(null);row.setFactorCode("CU");row.setFactorUnit("CNY/KG");if(!dated){row.setPricingMonth(null);row.setOrgCode(null);row.setRuleIdentityKey(null);}
    jdbc.update("UPDATE lp_price_range_factor_rule SET rule_status='LEGACY',source_upload_batch_id=NULL,source_input_snapshot_json=NULL,factor_code='CU',factor_unit='CNY/KG',pricing_month=?,org_code=?,rule_identity_key=? WHERE id=?",row.getPricingMonth(),row.getOrgCode(),row.getRuleIdentityKey(),row.getId());if(!dated)jdbc.update("UPDATE lp_price_range_item SET org_code=NULL WHERE factor_rule_id=?",row.getId());return row;
  }
  static MonthlyAdoptionPlan plan(MonthlyPriceRequest request,MonthlyAdoptionPlan.Selection selection){return new MonthlyAdoptionPlan(Map.of(request,selection),List.of(new MonthlyAdoptionPlan.Use("root/legacy-range",request,BigDecimal.ONE)),Set.of());}
  static void ratio(String code,String supplier,String value){jdbc.update("INSERT INTO lp_supplier_supply_ratio(business_unit_type,material_code,material_name,spec_model,supplier_name,supplier_code,supply_ratio,is_active,deleted,source_batch_no) VALUES('COMMERCIAL',?,'fixture','SPEC',?,?,?,1,0,'legacy-factor-ratio')",code,supplier,supplier,new BigDecimal(value));}
  static String binding(PriceRangeFactorRule row,String params){
    String code="mpp_"+UUID.randomUUID().toString().replace("-","").substring(0,20);
    jdbc.update("INSERT INTO lp_price_variable(business_unit_type,variable_code,variable_name,source_type,status,resolver_kind,resolver_params,created_at,updated_at) VALUES(?,?,'legacy factor fixture','FINANCE','active','FINANCE',?,NOW(),NOW())",row.getBusinessUnitType(),code,params);
    jdbc.update("UPDATE lp_price_range_factor_rule SET factor_code=? WHERE id=?",code,row.getId());return code;
  }
  @Test void datedLegacyFactorUsesPublishedFinancialP0AndMatchesTheExistingScenarioArithmetic(){
    String month="2026-10";String code=code();publication("COMMERCIAL",month,"210");var row=legacy(code,"COMMERCIAL",month,true,"S1");var r=request(code,"COMMERCIAL",month,"210","1");var c=context("COMMERCIAL",month,"210");var base=financeReader.readDefault(new com.sanhua.marketingcost.dto.FinanceFactorImportContext("COMMERCIAL","210",month,null,null),code).financial();var financial=new PriceFactorContext(code,new PriceMonthSelection(month,month),base,null);var rawBands=jdbc.query("SELECT * FROM lp_price_range_item WHERE factor_rule_id=? ORDER BY effective_from DESC,created_at DESC,id DESC",org.springframework.jdbc.core.BeanPropertyRowMapper.newInstance(PriceRangeItem.class),row.getId());
    var copper = new BigDecimal("200000");
    var date = c.priceAsOfTime().toLocalDate();
    var defaultMode = engine.resolveFactorScenarios(row, rawBands, financial, copper, date);
    assertThat(defaultMode.financialPrice().unitPrice()).isEqualByComparingTo("10");
    assertThat(defaultMode.customerPrice().unitPrice()).isEqualByComparingTo("10");
    var result = operation.resolveCandidates(c, Set.of(r));
    assertThat(result.problems()).isEmpty();
    var selection = result.values().get(r).selection();
    assertThat(selection.fact().price()).isEqualByComparingTo(defaultMode.financialPrice().unitPrice());
    assertThat(selection.fact().evidence().json()).doesNotContain("200000");
    var linked = new CustomerMaterialPrices(copper, null, null, null, null, null, "联动");
    var pair = MonthlyScenarioTestSupport.create(null).previewMaterials(Map.of(r, selection), linked, Map.of(r, date)).get(r);
    assertThat(pair.financialPrice()).isEqualByComparingTo("10");
    assertThat(pair.customerPrice()).isEqualByComparingTo("20");
  }
  @Test void legacyWithoutAnOriginalMonthRemainsReadableAndDoesNotInventOneOrMutateItsOrganization() throws Exception {
    String code=code();String month="2026-09";publication("HOUSEHOLD",month,"210");var row=legacy(code,"HOUSEHOLD",month,false,"S1");var r=request(code,"HOUSEHOLD",month,"210","1");var result=operation.resolveCandidates(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.problems()).isEmpty();assertThat(result.values().get(r).selection().fact().price()).isEqualByComparingTo("10");var snapshot=new ObjectMapper().readTree(result.values().get(r).selection().fact().evidence().json());assertThat(snapshot.path("source").path("selectedRule").path("pricingMonth").isNull()).isTrue();assertThat(jdbc.queryForObject("SELECT org_code FROM lp_price_range_factor_rule WHERE id=?",String.class,row.getId())).isNull();
  }
  @Test void missingFinanceWaitsAndAZeroBandRemainsARealAdoptablePrice(){
    String code=code();String month="2020-01";var row=legacy(code,"HOUSEHOLD",month,true,"S1");jdbc.update("UPDATE lp_price_range_item SET price_excl_tax=0 WHERE factor_rule_id=? AND source_cell_ref='H8'",row.getId());var r=request(code,"HOUSEHOLD",month,"210","1");var c=context("HOUSEHOLD",month,"210");var waiting=operation.resolveCandidates(c,Set.of(r));assertThat(waiting.values()).isEmpty();assertThat(waiting.problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);publication("HOUSEHOLD",month,"210");var ready=operation.resolveCandidates(c,Set.of(r));assertThat(ready.problems()).isEmpty();assertThat(ready.values().get(r).selection().fact().price()).isZero();operation.adopt(c,plan(r,ready.values().get(r).selection()));
  }
  @Test void primarySupplierIsChosenBeforeTheFinancialBandAndCannotFallBackToAnotherSupplier(){
    String code=code();String month="2026-02";publication("COMMERCIAL",month,"210");legacy(code,"COMMERCIAL",month,true,"S1");var primary=legacy(code,"COMMERCIAL",month,true,"S2");jdbc.update("DELETE FROM lp_price_range_item WHERE factor_rule_id=? AND source_cell_ref='H8'",primary.getId());ratio(code,"S1","0.2");ratio(code,"S2","0.8");var r=request(code,"COMMERCIAL",month,"210","1");var result=operation.resolveCandidates(context("COMMERCIAL",month,"210"),Set.of(r));assertThat(result.values()).isEmpty();assertThat(result.problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);assertThat(operation.lookup(Set.of(r)).missing()).contains(r);
  }
  @Test void aDatedRulePreventsAnOlderUndatedFallbackAndWholeScopeMonthStillApplies(){
    String code=code();String month="2026-03";publication("HOUSEHOLD",month,"210");legacy(code,"HOUSEHOLD",month,false,"S1");legacy(code,"HOUSEHOLD","2026-04",true,"S1");legacy(code(),"HOUSEHOLD",month,true,"S1");var r=request(code,"HOUSEHOLD",month,"210","1");var result=source.read(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.values()).isEmpty();assertThat(result.problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
  }
  @Test void adoptedLegacyEvidenceSurvivesReplacementOfRuleBandsAndFinancialRows(){
    String code=code();String month="2026-05";long batch=publication("HOUSEHOLD",month,"210");var row=legacy(code,"HOUSEHOLD",month,true,"S1");var r=request(code,"HOUSEHOLD",month,"210","1");var c=context("HOUSEHOLD",month,"210");var chosen=operation.resolveCandidates(c,Set.of(r)).values().get(r).selection();assertThat(chosen.fact().evidence().json()).contains("RangeMatrix","finance-range-original.xlsx");var receipt=operation.adopt(c,plan(r,chosen));long id=receipt.plan().selections().get(r).monthlyPriceId();jdbc.update("DELETE FROM lp_price_range_item WHERE factor_rule_id=?",row.getId());jdbc.update("DELETE FROM lp_price_range_factor_rule WHERE id=?",row.getId());jdbc.update("DELETE FROM lp_factor_row_ref WHERE factor_upload_batch_id=?",batch);jdbc.update("DELETE FROM lp_factor_monthly_price WHERE source_upload_batch_id=?",batch);jdbc.update("DELETE FROM lp_factor_upload_batch WHERE id=?",batch);int calls=sourceCalls.get();var other=request(code,"HOUSEHOLD",month,"210","1000");assertThat(operation.resolveCandidates(c,Set.of(other)).values().get(other).selection().monthlyPriceId()).isEqualTo(id);assertThat(sourceCalls.get()).isEqualTo(calls);assertThat(operation.readByIds("HOUSEHOLD",Set.of(id)).get(id).fact().evidence()).isEqualTo(chosen.fact().evidence());
    var scenarios = MonthlyScenarioTestSupport.create(null);
    var savedPrices = Map.of(r, operation.readByIds("HOUSEHOLD", Set.of(id)).get(id));
    var copper = new BigDecimal("120000");
    assertThat(scenarios.calculate(savedPrices, copper).get(id).customerPrice()).isEqualByComparingTo("10");
    var linked = new CustomerMaterialPrices(copper, null, null, null, null, null, "联动");
    var pair = scenarios.calculateMaterials(savedPrices, linked, Map.of()).get(id);
    assertThat(pair.financialPrice()).isEqualByComparingTo("10");assertThat(pair.customerPrice()).isEqualByComparingTo("20");

  }
  @Test void thousandLegacyFactorIdentitiesAreBatchedAndNeverWriteDuringCandidateReads(){
    String month="2026-08";publication("HOUSEHOLD",month,"210");var requests=new LinkedHashSet<MonthlyPriceRequest>();for(int i=0;i<1000;i++){String code=code();legacy(code,"HOUSEHOLD",month,true,"S1");requests.add(request(code,"HOUSEHOLD",month,"210","1"));}long before=jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price",Long.class);prepared.set(0);var result=source.read(context("HOUSEHOLD",month,"210"),requests);int count=prepared.get();assertThat(result.values()).hasSize(1000);assertThat(result.problems()).isEmpty();assertThat(count).isLessThanOrEqualTo(88);assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price",Long.class)).isEqualTo(before);
  }
  @Test void actualLowercaseActiveVariableIsReadAndFactorCodeKeepsItsExistingPriority(){
    String month="2025-12",code=code();publication("HOUSEHOLD",month,"210");var row=legacy(code,"HOUSEHOLD",month,true,"S1");String variable=binding(row,"{\"priceSource\":\"平均价\",\"factorCode\":\"Cu\",\"shortName\":\"UNUSED_OTHER_FACTOR\"}");var r=request(code,"HOUSEHOLD",month,"210","1");
    var result=source.read(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.problems()).isEmpty();assertThat(result.values().get(r).selection().fact().price()).isEqualByComparingTo("10");assertThat(result.values().get(r).selection().fact().evidence().json()).contains(variable,"AVG|1#CU","active");
  }
  @Test void activeHistoricalIdentityWithoutCanonicalKeyUsesItsActualSourceAndShortName(){
    String month="2025-11",code=code();publication("HOUSEHOLD",month,"210");String seq=UUID.randomUUID().toString();jdbc.update("INSERT INTO lp_factor_identity(business_unit_type,factor_seq_no,factor_name,short_name,price_source,canonical_factor_key) VALUES('HOUSEHOLD',?,'old technical alias','Cu','平均价',NULL)",seq);long id=jdbc.queryForObject("SELECT id FROM lp_factor_identity WHERE factor_seq_no=?",Long.class,seq);var row=legacy(code,"HOUSEHOLD",month,true,"S1");binding(row,"{\"factorIdentityId\":"+id+"}");var r=request(code,"HOUSEHOLD",month,"210","1");var result=source.read(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.problems()).isEmpty();assertThat(result.values().get(r).selection().fact().price()).isEqualByComparingTo("10");assertThat(jdbc.queryForObject("SELECT canonical_factor_key FROM lp_factor_identity WHERE id=?",String.class,id)).isNull();
  }
  @Test void fractionalIdentityCannotBeTruncatedIntoAnotherValidFactor(){
    String month="2025-10",code=code();long batch=publication("HOUSEHOLD",month,"210");long id=jdbc.queryForObject("SELECT factor_identity_id FROM lp_factor_monthly_price WHERE source_upload_batch_id=? LIMIT 1",Long.class,batch);var row=legacy(code,"HOUSEHOLD",month,true,"S1");binding(row,"{\"factorIdentityId\":"+id+".9}");var r=request(code,"HOUSEHOLD",month,"210","1");var result=source.read(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.values()).isEmpty();assertThat(result.problems().get(r).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.INVALID_INPUT);
  }
  @Test void datedLegacyBandsKeepTheOldDatePolicyWhileUndatedBandsFilterFutureRows(){
    String month="2025-09";publication("HOUSEHOLD",month,"210");String dated=code(),undated=code();var d=legacy(dated,"HOUSEHOLD",month,true,"S1");var u=legacy(undated,"HOUSEHOLD",month,false,"S1");jdbc.update("UPDATE lp_price_range_item SET effective_from='2027-01-01' WHERE factor_rule_id IN (?,?)",d.getId(),u.getId());var rd=request(dated,"HOUSEHOLD",month,"210","1");var ru=request(undated,"HOUSEHOLD",month,"210","1");var result=source.read(context("HOUSEHOLD",month,"210"),Set.of(rd,ru));assertThat(result.values().get(rd).selection().fact().price()).isEqualByComparingTo("10");assertThat(result.problems().get(ru).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
  }
  @Test void legacyBoardFactorKeepsActualSusTenderInputsInCoverageWithoutCustomerCu(){
    String month="2025-08",code=code();publication("HOUSEHOLD",month,"220");var row=rule(code,"HOUSEHOLD",month,"220","S1","10","20","AVG|304/2B/1219");jdbc.update("UPDATE lp_price_range_factor_rule SET rule_status='LEGACY',source_upload_batch_id=NULL,source_input_snapshot_json=NULL,factor_unit='CNY/KG' WHERE id=?",row.getId());var generic=request(code,"HOUSEHOLD",month,"220","1");var terms=new NonCuConditions(new BoardTerms(new BigDecimal("3000"),null,true));var specific=new MonthlyPriceRequest(generic.family(),"220",terms,BigDecimal.ONE);var c=context("HOUSEHOLD",month,"220");var result=source.read(c,Set.of(generic,specific));assertThat(result.problems()).isEmpty();assertThat(result.values().get(generic).selection().fact().price()).isEqualByComparingTo("20");var selection=result.values().get(specific).selection();assertThat(selection.fact().price()).isEqualByComparingTo("10");assertThat(selection.applicability().matches(specific)).isTrue();assertThat(selection.applicability().matches(generic)).isFalse();assertThat(selection.fact().evidence().json()).contains("sus304PricePerTon", "3000", "finalTender").doesNotContain("customerCopperPricePerTon\":200000");
  }
  @Test void nonCopperAliasUsesItsPublishedMetalWhileUnrelatedBrokenBindingsCannotBlockIt(){
    String month="2025-07",code=code();long batch=publication("HOUSEHOLD",month,"210");String seq=UUID.randomUUID().toString();jdbc.update("INSERT INTO lp_factor_identity(business_unit_type,factor_seq_no,factor_name,short_name,price_source,canonical_factor_key) VALUES('HOUSEHOLD',?,'fixture zinc','1#Zn','AVG','AVG|1#ZN')",seq);long id=jdbc.queryForObject("SELECT id FROM lp_factor_identity WHERE factor_seq_no=?",Long.class,seq);jdbc.update("INSERT INTO lp_factor_monthly_price(factor_identity_id,price_month,price,tax_included,source_upload_batch_id,status,price_org_code,scheme_code,condition_code,revision_no,unit,published_at) VALUES(?,?,150,1,?,'PUBLISHED','210','DEFAULT','GENERAL',1,'CNY/KG',NOW())",id,month,batch);long price=jdbc.queryForObject("SELECT id FROM lp_factor_monthly_price WHERE factor_identity_id=?",Long.class,id);jdbc.update("INSERT INTO lp_factor_row_ref(factor_upload_batch_id,source_sheet_name,source_row_number,factor_identity_id,factor_monthly_price_id,source_column_number,source_cell_ref,scheme_code,condition_code,source_value_text,source_unit,source_number_format,conversion_basis) VALUES(?,'财务基价',5,?,?,4,'D5','DEFAULT','GENERAL','150','CNY/KG','0.000000','IDENTITY')",batch,id,price);var row=legacy(code,"HOUSEHOLD",month,true,"S1");String variable=binding(row,"{\"shortName\":\"1#Zn\",\"priceSource\":\"平均价\"}");binding(legacy(code(),"HOUSEHOLD",month,true,"S1"),"{\"factorIdentityId\":\"bad unrelated id\"}");var r=request(code,"HOUSEHOLD",month,"210","1");var result=source.read(context("HOUSEHOLD",month,"210"),Set.of(r));assertThat(result.problems()).isEmpty();assertThat(result.values().get(r).selection().fact().price()).isEqualByComparingTo("20");assertThat(result.values().get(r).selection().fact().evidence().json()).contains(variable,"AVG|1#ZN");
  }
  @Test void invalidActualFactorUnitAndMissingSelectedAmountNeverBecomeZeroPrices(){
    String month="2025-06";publication("HOUSEHOLD",month,"210");String unitCode=code(),priceCode=code();var u=legacy(unitCode,"HOUSEHOLD",month,true,"S1");var p=legacy(priceCode,"HOUSEHOLD",month,true,"S1");jdbc.update("UPDATE lp_price_range_factor_rule SET factor_unit='CNY_KG' WHERE id=?",u.getId());jdbc.update("UPDATE lp_price_range_item SET price_excl_tax=NULL WHERE factor_rule_id=? AND source_cell_ref='H8'",p.getId());var ur=request(unitCode,"HOUSEHOLD",month,"210","1");var pr=request(priceCode,"HOUSEHOLD",month,"210","1");var result=operation.resolveCandidates(context("HOUSEHOLD",month,"210"),Set.of(ur,pr));assertThat(result.values()).isEmpty();assertThat(result.problems().values()).allMatch(problem->problem.reason()==MonthlyAdoptionRetryPolicy.Failure.INVALID_INPUT);assertThat(operation.lookup(Set.of(ur,pr)).missing()).containsExactlyInAnyOrder(ur,pr);
  }

  @Test void undatedLegacyCustomerBandsStayWithinTheFirstAdoptionDayAfterSourcesDisappear() {
    String code=code(),month="2029-03";long financeBatch=publication("HOUSEHOLD",month,"210");var row=legacy(code,"HOUSEHOLD",month,false,"S1");
    jdbc.update("INSERT INTO lp_price_range_item(supplier_code,supplier_name,material_code,material_name,spec_model,unit,range_low,lower_inclusive,range_high,upper_inclusive,range_basis,factor_rule_id,factor_code,price_excl_tax,tax_included,effective_from,business_unit_type,created_at,updated_at) VALUES('S1','S1',?,'future band','SPEC','件',100,0,200,1,'FACTOR',?,'CU',999,0,?,'HOUSEHOLD',NOW(),NOW())",code,row.getId(),YearMonth.parse(month).atDay(24));
    var r=request(code,"HOUSEHOLD",month,"210","1");var c=context("HOUSEHOLD",month,"210");var candidates=operation.resolveCandidates(c,Set.of(r));assertThat(candidates.problems()).isEmpty();
    var adopted=operation.adopt(c,plan(r,candidates.values().get(r).selection())).plan();long id=adopted.selections().get(r).monthlyPriceId();
    assertThat(adopted.selections().get(r).fact().price()).isEqualByComparingTo("10");
    jdbc.update("DELETE FROM lp_price_range_item WHERE factor_rule_id=?",row.getId());jdbc.update("DELETE FROM lp_price_range_factor_rule WHERE id=?",row.getId());
    jdbc.update("DELETE FROM lp_factor_row_ref WHERE factor_upload_batch_id=?",financeBatch);jdbc.update("DELETE FROM lp_factor_monthly_price WHERE source_upload_batch_id=?",financeBatch);jdbc.update("DELETE FROM lp_factor_upload_batch WHERE id=?",financeBatch);
    var projection=MonthlyScenarioTestSupport.create(null);
    assertThatThrownBy(()->projection.calculate(adopted.selections(),new BigDecimal("120000"))).hasMessageContaining("first-adoption date");
    String firstUseJson=jdbc.queryForObject("SELECT first_use_json FROM lp_material_monthly_price WHERE id=?",String.class,id);
    var firstUse=codec.decode(firstUseJson,MonthlyMaterialPriceService.FirstUse.class);
    assertThat(firstUse.origin().priceAsOfTime().toLocalDate()).isEqualTo(YearMonth.parse(month).atDay(23));
    var dates = Map.of(id, firstUse.origin().priceAsOfTime().toLocalDate());
    var copper = new BigDecimal("120000");
    assertThat(projection.calculate(adopted.selections(), copper, dates).get(id).customerPrice()).isEqualByComparingTo("10");
    var linked = new CustomerMaterialPrices(copper, null, null, null, null, null, "联动");
    var pair = projection.calculateMaterials(adopted.selections(), linked, dates).get(id);
    assertThat(pair.financialPrice()).isEqualByComparingTo("10");assertThat(pair.customerPrice()).isEqualByComparingTo("20");
  }

  @Test void explicitWithdrawalAppliesBeforeTheSingleLegacyFactorSupplierShortcut() {
    String code=code(),month="2040-04"; publication("COMMERCIAL",month,"210"); legacy(code,"COMMERCIAL",month,true,"S1");
    var req=request(code,"COMMERCIAL",month,"210","1"); assertThat(source.read(context("COMMERCIAL",month,"210"),Set.of(req)).problems()).isEmpty();
    ratio(code,"S1","0"); var result=source.read(context("COMMERCIAL",month,"210"),Set.of(req));
    assertThat(result.problems()).isEmpty(); assertThat(result.values()).containsKey(req);
  }
}
