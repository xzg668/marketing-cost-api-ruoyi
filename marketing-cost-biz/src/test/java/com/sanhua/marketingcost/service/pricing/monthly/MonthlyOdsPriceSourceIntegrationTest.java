package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.mapper.monthly.*;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.mybatis.spring.*;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("integration")
class MonthlyOdsPriceSourceIntegrationTest {
  static JdbcTemplate jdbc;static MonthlyOdsPriceSource source;static MonthlyMaterialPriceService operation;
  static MonthlyPriceDocumentCodec codec;static boolean useTiers;static AtomicInteger sourceCalls=new AtomicInteger();
  static MonthlyTierData monthlyTiers;
  @BeforeAll static void start() throws Exception {
    MonthlyFixedPriceSourceIntegrationTest.database();jdbc=MonthlyFixedPriceSourceIntegrationTest.jdbc;
    var ds=jdbc.getDataSource();
    new ResourceDatabasePopulator(new ClassPathResource("monthly-pricing/ods-price-source-schema.sql"),
        new ClassPathResource("db/V421__monthly_tier_data.sql")).execute(ds);
    var config=new org.apache.ibatis.session.Configuration();config.setMapUnderscoreToCamelCase(true);
    for(var type:List.of(MonthlyOdsPriceSourceMapper.class,MonthlySupplierInputMapper.class,MonthlyPriceStorageMapper.class,MonthlyPriceLinkMapper.class))config.addMapper(type);
    var factory=new SqlSessionFactoryBean();factory.setDataSource(ds);factory.setConfiguration(config);
    var sql=new SqlSessionTemplate(factory.getObject());codec=new MonthlyPriceDocumentCodec(new ObjectMapper());
    source=new MonthlyOdsPriceSource(sql.getMapper(MonthlyOdsPriceSourceMapper.class),sql.getMapper(MonthlySupplierInputMapper.class),new SupplierPriceSelectionService(null,null),codec);
    var storage=new MonthlyPriceStorage(sql.getMapper(MonthlyPriceStorageMapper.class),codec,sql.getMapper(MonthlyPriceLinkMapper.class));
    monthlyTiers=new MonthlyTierData(jdbc,codec);
    ReflectionTestUtils.setField(source,"monthlyTiers",monthlyTiers);
    ReflectionTestUtils.setField(storage,"monthlyTiers",monthlyTiers);
    operation=new MonthlyMaterialPriceService(storage,new DataSourceTransactionManager(ds),codec,(context,requests,dependencies)->{
      sourceCalls.incrementAndGet();return useTiers?source.tiers(context,requests):source.orders(context,requests);
    });
  }
  @AfterAll static void stop(){MonthlyFixedPriceSourceIntegrationTest.stop();}
  @BeforeEach void defaults(){useTiers=false;sourceCalls.set(0);}
  static String code(){return "ODS-"+UUID.randomUUID();}
  static Context context(String annual,String unit){return new Context("COMMERCIAL","ODS-TEST",1L,"FINISHED-ONE",YearMonth.of(2026,10),LocalDateTime.of(2026,10,25,0,0),"test","210",null,
      new AnnualUsageInput(annual==null?null:new BigDecimal(annual),unit));}
  static MonthlyPriceRequest request(String code,String annual){return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.of(2026,10),"COMMERCIAL",code,null,"只","CNY",TaxBasis.EXCLUDED,null),"210",NonCuConditions.empty(),BigDecimal.ONE,annual==null?null:new BigDecimal(annual));}
  static void order(String code,String supplier,String from,String price){jdbc.update("INSERT INTO ods_sy_v_mm_material_order_price_cg05_df(company_name,material_code,material_name,spec,supply_code,supply_name,unit,price,eff_date,source,order_no,order_line_no,dt) VALUES('浙江三花商用制冷有限公司',?,'fixture','SPEC',?,?,'只',?,?,'fixture order','ORDER-TRACE','7','2026-10-24')",code,supplier,supplier,new BigDecimal(price),from);}
  static void tier(String code,String supplier,String from,String to,String low,String high,String price){jdbc.update("INSERT INTO ods_sy_v_mm_material_jt_price_cg05_df(company_name,material_code,material_name,spec,supply_code,supply_name,unit,price,eff_date,exp_date,source,jieti_down,jieti_up,dt) VALUES('浙江三花商用制冷有限公司',?,'fixture','SPEC',?,?,'只',?,?,?,'fixture tier',?,?,'2026-10-24')",code,supplier,supplier,new BigDecimal(price),from,to,new BigDecimal(low),high==null?null:new BigDecimal(high));}
  static void ratio(String code,String supplier,String value){jdbc.update("INSERT INTO lp_supplier_supply_ratio(business_unit_type,material_code,material_name,spec_model,supplier_name,supplier_code,supply_ratio,is_active,deleted,source_batch_no) VALUES('COMMERCIAL',?,'fixture','SPEC',?,?,?,1,0,'ODS-TEST')",code,supplier,supplier,new BigDecimal(value));}
  static Selection selected(Candidates result,MonthlyPriceRequest request){assertThat(result.problems()).isEmpty();return result.values().get(request).selection();}
  static MonthlyAdoptionPlan plan(MonthlyPriceRequest request,Selection selected){return new MonthlyAdoptionPlan(Map.of(request,selected),List.of(new Use("finished/material",request,BigDecimal.ONE)),Set.of());}

  @Test void financeCanAdoptOneSavedMonthlyBandAndClearItWithoutRewritingTheOldCost() throws Exception {
    String material=code();
    tier(material,"S1","2026-01-01","2026-12-31","1","100","10");
    tier(material,"S1","2026-01-01","2026-12-31","100","1000","8");
    tier(material,"S1","2026-01-01","2026-12-31","1000",null,"6");
    var context=context("600","PIECES");
    var request=request(material,"600");
    var original=selected(source.tiers(context,Set.of(request)),request);
    assertThat(original.fact().price()).isEqualByComparingTo("10");
    long lock=operation.adopt(context,plan(request,original)).plan().selections().get(request).monthlyPriceId();
    assertThat(monthlyTiers.list("COMMERCIAL","2026-10",material)).isEmpty();
    jdbc.update("INSERT INTO lp_quote_cost_run_version(cost_run_no,oa_no,oa_form_item_id,product_code,pricing_month,result_period,status,business_unit_type) "
        +"VALUES(?, 'ODS-TEST',1,'FINISHED-ONE','2026-10','2026-10','RUNNING','COMMERCIAL')",material);
    long version=jdbc.queryForObject("SELECT id FROM lp_quote_cost_run_version WHERE cost_run_no=?",Long.class,material);
    jdbc.update("INSERT INTO lp_cost_run_part_item(oa_no,oa_form_item_id,cost_run_version_id,cost_run_no,business_unit_type,product_code,"
        +"part_code,price_org_code,monthly_price_id,monthly_pricing_type,unit_price) "
        +"VALUES('ODS-TEST',1,?,?,'COMMERCIAL','FINISHED-ONE',?,'210',?,'NORMAL',10)",version,material,material,lock);
    jdbc.update("UPDATE lp_quote_cost_run_version SET status='SUCCESS' WHERE id=?",version);
    var group=monthlyTiers.list("COMMERCIAL","2026-10",material).getFirst();
    assertThat(group.document().bands()).hasSize(3).allMatch(band->!band.adopted());
    assertThat(monthlyTiers.list("COMMERCIAL","2026-11",material)).isEmpty();
    var out=new java.io.ByteArrayOutputStream();
    MonthlyTierWorkbook.write(List.of(group),out);
    var imported=MonthlyTierWorkbook.read(new java.io.ByteArrayInputStream(out.toByteArray())).getFirst();
    assertThat(imported.scope()).isEqualTo(group.document().scope());
    assertThat(imported.bands()).hasSize(3).allMatch(band->!band.adopted());

    var transaction=new TransactionTemplate(new DataSourceTransactionManager(jdbc.getDataSource()));
    boolean changed=transaction.execute(status->monthlyTiers.select("COMMERCIAL",
        new MonthlyTierData.Selection(imported.scope(),0,2),"finance"));
    assertThat(changed).isTrue();
    assertThat(operation.lookup(Set.of(request)).values()).isEmpty();
    assertThatThrownBy(()->operation.adopt(context,plan(request,original)))
        .isInstanceOf(MonthlyPriceProblem.class).hasMessageContaining("阶梯数据已更新");
    var noUsage=request(material,null);
    var forced=selected(source.tiers(context(null,null),Set.of(noUsage)),noUsage);
    assertThat(forced.fact().price()).isEqualByComparingTo("6");
    long selectedLock=operation.adopt(context(null,null),plan(noUsage,forced)).plan().selections().get(noUsage).monthlyPriceId();
    assertThat(selectedLock).isNotEqualTo(lock);
    assertThat(jdbc.queryForObject("SELECT unit_price FROM lp_cost_run_part_item WHERE cost_run_version_id=?",BigDecimal.class,version))
        .isEqualByComparingTo("10");

    var updated=List.of(new MonthlyTierData.Band(new BigDecimal("1"),new BigDecimal("100"),new BigDecimal("9.95"),false),
        imported.bands().get(1),imported.bands().get(2));
    int published=transaction.execute(status->monthlyTiers.importGroups("COMMERCIAL",
        List.of(new MonthlyTierData.ImportGroup(imported.scope(),imported.approvalNo(),updated)),"finance"));
    assertThat(published).isEqualTo(1);
    assertThat(operation.lookup(Set.of(noUsage)).values()).isEmpty();
    var automatic=selected(source.tiers(context,Set.of(request)),request);
    assertThat(automatic.fact().price()).isEqualByComparingTo("9.95");
  }

  @Test void latestApprovalWinsEvenWhenItsPurchaseOrderIsOlderAndItsPriceIsLower() {
    String material=code();order(material,"MAIN",null,"1102.6549");order(material,"MAIN",null,"1094.6903");ratio(material,"MAIN","1");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source=IF(price=1094.6903,'订单价格审批单-DDJGCG05202604150004','订单价格审批单-DDJGCG05202603200008'),order_no=IF(price=1094.6903,'CGDDCG05202512090037','CGDDCG05202603200153') WHERE material_code=?",material);
    var r=request(material,null);var picked=selected(source.orders(context(null,null),Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo("1094.6903");
    assertThat(picked.fact().evidence().json()).contains("DDJGCG05202604150004","LATEST_SOURCE_APPROVAL");
  }

  @Test void latestTinWireApprovalWinsOverTheHistoricalHighestOrderPrice() {
    String material=code();order(material,"S002981",null,"1259.115");order(material,"S002981",null,"937.12");order(material,"S002981",null,"910.85");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source=CASE price WHEN 1259.115 THEN '订单价格审批单-DDJGCG05202603230003' WHEN 937.12 THEN '订单价格审批单-DDJGCG05202609140001' ELSE '订单价格审批单-DDJGCG05202609150009' END WHERE material_code=?",material);
    var r=request(material,null);var c=context(null,null);var picked=selected(operation.resolveCandidates(c,Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo("910.85");
    var adopted=operation.adopt(c,plan(r,picked)).plan().selections().get(r);
    assertThat(operation.lookup(Set.of(r)).values().get(r)).isEqualTo(adopted);
  }

  @Test void selectedEvidenceRetainsTheNewestApprovalEvenWhenPricesAreIdentical() throws Exception {
    String material=code();order(material,"S1",null,"10");order(material,"S1",null,"10");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source='订单价格审批单-DDJGCG05202609140001' WHERE material_code=?",material);
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source='订单价格审批单-DDJGCG05202609150009' WHERE material_code=? ORDER BY id DESC LIMIT 1",material);
    var r=request(material,null);var picked=selected(source.orders(context(null,null),Set.of(r)),r);
    var evidence=new ObjectMapper().readTree(picked.fact().evidence().json());
    assertThat(evidence.at("/source/selected/source").asText()).endsWith("202609150009");
  }

  @Test void sameApprovalDateUsesHighestPriceRegardlessOfDocumentSequence() {
    String material=code();order(material,"S1",null,"12");order(material,"S1",null,"10");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source=IF(price=12,'订单价格审批单-DDJGCG05202609150001','订单价格审批单-DDJGCG05202609150999') WHERE material_code=?",material);
    var r=request(material,null);
    assertThat(selected(source.orders(context(null,null),Set.of(r)),r).fact().price()).isEqualByComparingTo("12");
  }

  @Test void sameEffectivePriceAcrossPurchasingSourcesDoesNotNeedASupplierRatio() throws Exception {
    String material = code();
    var request = request(material, "1200");
    var context = context("1200", "PIECES");
    MonthlyFixedPriceSourceIntegrationTest.price(material, "210", "S1", "0.1120", "2026-08-01", "2026-12-31");
    jdbc.update("UPDATE lp_price_fixed_item SET unit='只',spec_model='SPEC',remark='固定价GDJGCG05202608180016' WHERE material_code=?", material);
    order(material, "S2", null, "0.112");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source='订单价格审批单-DDJGCG05202609110001' WHERE material_code=?", material);
    var selection = selected(purchasingRouter().resolve(context, Set.of(request), MonthlyPriceSourcesTest::missing), request);
    assertThat(selection.fact().price()).isEqualByComparingTo("0.112");
    assertThat(context.supplierReviews().reviews()).isEmpty();
    var adopted = operation.adopt(context, plan(request, selection)).plan().selections().get(request);
    var evidence = new ObjectMapper().readTree(operation.lookup(Set.of(request)).values().get(request).fact().evidence().json());
    assertThat(evidence.at("/source/selectionRule").asText()).isEqualTo("SAME_PRICE");
    assertThat(evidence.path("purchaseSupplierOptions")).hasSize(2).allMatch(row -> !row.has("supplyRatio"));
    assertThat(adopted.monthlyPriceId()).isPositive();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_supplier_supply_ratio WHERE material_code=?", Long.class, material)).isZero();
  }

  private void approvedFixed(String code, String supplier, String price, String start, String end, String source) {
    MonthlyFixedPriceSourceIntegrationTest.price(code, "210", supplier, price, start, end);
    jdbc.update("UPDATE lp_price_fixed_item SET unit='只',spec_model='SPEC',remark=? WHERE material_code=? AND supplier_code=? AND remark IS NULL", source, code, supplier);
  }

  private void approvedOrder(String code, String supplier, String price, String start, String end, String source) {
    order(code, supplier, start, price);
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source=?,exp_date=? WHERE material_code=? AND supply_code=? AND source='fixture order'", source, end, code, supplier);
  }

  @Test void purchaseReviewKeepsOneLatestApprovalPerSupplierAndReportsItsOriginalSource() throws Exception {
    String code = code();
    var r = request(code, "1200");
    var c = context("1200", "PIECES");
    approvedFixed(code, "S1", "0.3558", "2025-01-01", "2026-09-30", "固定价GDJGCG05202609300006");
    approvedFixed(code, "S1", "9.12", "2026-10-01", "2026-12-31", "固定价GDJGCG05202607010004");
    approvedOrder(code, "S1", "1.7699", null, null, "订单价格审批单-DDJGCG05202603300003");
    approvedOrder(code, "S1", "22", null, null, "订单价格审批单-DDJGCG05202610010001");
    approvedFixed(code, "S2", "0.3558", "2026-01-01", "2026-12-31", "固定价GDJGCG05202602120006");
    approvedOrder(code, "S2", "2.6549", "2026-12-01", "2027-12-31", "订单价格审批单-DDJGCG05202609120002");
    approvedOrder(code, "S2", "3.23", "2026-01-01", "2026-12-31", "订单价格审批单-DDJGCG05202606120001");
    tier(code, "S3", "2026-01-01", "2026-12-31", "0", null, "8");
    tier(code, "S3", "2025-01-01", "2026-08-31", "0", "100", "7");
    tier(code, "S3", "2025-01-01", "2026-08-31", "100", null, "6");
    jdbc.update("UPDATE ods_sy_v_mm_material_jt_price_cg05_df SET source=IF(price=8,'阶梯价格审批单-JTJGCG05202607010002','阶梯价格审批单-JTJGCG05202609200008') WHERE material_code=?", code);
    var router = purchasingRouter();
    var pending = router.resolve(c, Set.of(r), MonthlyPriceSourcesTest::missing);
    assertThat(pending.problems().get(r).reason()).isEqualTo(Failure.WAITING);
    var review = c.supplierReviews().reviews().getFirst();
    assertThat(review.candidates()).extracting(x -> x.price().supplierCode()).containsExactly("S1","S2","S3");
    assertThat(review.candidates()).extracting(x -> x.price().unitPrice().stripTrailingZeros().toPlainString())
        .containsExactly("0.3558","2.6549","6");
    var saved = codec.encode(review);
    var snapshot = codec.decode(saved, com.fasterxml.jackson.databind.JsonNode.class).path("candidates");
    assertThat(snapshot.findValuesAsText("sourceType")).containsExactly("FIXED", "ORDER", "TIER");
    assertThat(snapshot.findValuesAsText("source")).containsExactly("固定价GDJGCG05202609300006",
        "订单价格审批单-DDJGCG05202609120002","阶梯价格审批单-JTJGCG05202609200008");
    assertThat(snapshot.findValuesAsText("approvalDate")).containsExactly("2026-09-30","2026-09-12","2026-09-20");
    assertThat(codec.decode(saved, review.getClass())).isEqualTo(review);
    jdbc.update("UPDATE lp_price_fixed_item SET remark='固定价GDJGCG05202609300008' WHERE material_code=? AND supplier_code='S1' AND fixed_price=0.3558", code);
    var refresh = context("1200","PIECES");
    router.resolve(refresh, Set.of(r), MonthlyPriceSourcesTest::missing);
    assertThat(refresh.supplierReviews().reviews().getFirst().fingerprint()).isNotEqualTo(review.fingerprint());
    ratio(code, "S1", "0.20");
    ratio(code, "S2", "0.25");
    ratio(code, "S3", "0.55");
    var price = selected(router.resolve(context("1200","PIECES"), Set.of(r), MonthlyPriceSourcesTest::missing), r);
    assertThat(price.fact().price()).isEqualByComparingTo("6");
    assertThat(price.fact().evidence().json()).contains("阶梯价格审批单-JTJGCG05202609200008","2026-08-31");
    var small = request(code,"240");
    assertThat(selected(router.resolve(context("240","PIECES"),Set.of(small),MonthlyPriceSourcesTest::missing),small)
        .fact().price()).isEqualByComparingTo("7");
  }

  @Test void expiredAndFutureApprovalsInLaterSourcesCompeteWithoutExecutionDateFilters() {
    String code = code();
    var r = request(code, "1200");
    var router = purchasingRouter();
    approvedFixed(code, "S1", "12", "2026-01-01", "2026-12-31", "固定价GDJGCG05202601090001");
    approvedOrder(code, "S1", "4", "2025-01-01", "2025-12-31", "订单价格审批单-DDJGCG05202609250002");
    var order = selected(router.resolve(context("1200","PIECES"), Set.of(r), MonthlyPriceSourcesTest::missing), r);
    assertThat(order.fact().price()).isEqualByComparingTo("4");
    tier(code,"S1","2027-03-01","2028-12-31","0",null,"2");
    jdbc.update("UPDATE ods_sy_v_mm_material_jt_price_cg05_df SET source='阶梯价格审批单-JTJGCG05202609300008' WHERE material_code=?",code);
    var tier = selected(router.resolve(context("1200","PIECES"), Set.of(r), MonthlyPriceSourcesTest::missing), r);
    assertThat(tier.fact().price()).isEqualByComparingTo("2");
    approvedFixed(code, "S1", "1", "2027-03-01", "2027-05-31", "固定价GDJGCG05202609300017");
    assertThat(selected(router.resolve(context("1200","PIECES"), Set.of(r), MonthlyPriceSourcesTest::missing), r)
        .fact().price()).isEqualByComparingTo("1");
  }

  @Test void sameDayFixedDocumentsUseTheHigherPriceRegardlessOfExecutionPeriodOrSequence() {
    String material = code();
    approvedFixed(material,"S1","7","2026-01-01","2026-12-31","固定价GDJGCG05202609250999");
    approvedFixed(material,"S1","9","2025-01-01","2025-12-31","固定价GDJGCG05202609250001");
    var r = request(material, "1200");
    var price = selected(purchasingRouter().resolve(context("1200","PIECES"), Set.of(r), MonthlyPriceSourcesTest::missing), r);
    assertThat(price.fact().price()).isEqualByComparingTo("9");
    assertThat(price.fact().evidence().json()).contains("GDJGCG05202609250001");
  }

  @Test void sameDayTierDocumentsCompeteAfterBandSelectionAndCannotReuseAcrossAnotherDocumentsBoundary() {
    String material = code();
    tier(material, "S1", "2026-01-01","2026-12-31","0",null,"6");
    tier(material, "S1", "2025-01-01","2025-12-31","0","100","8");
    tier(material, "S1", "2025-01-01","2025-12-31","100",null,"5");
    jdbc.update("UPDATE ods_sy_v_mm_material_jt_price_cg05_df SET source=IF(price=6,'阶梯价格审批单-JTJGCG05202609250999','阶梯价格审批单-JTJGCG05202609250001') WHERE material_code=?",material);
    var router = purchasingRouter();
    var high = request(material, "1200");
    var low = request(material, "240");
    var c = context("1200","PIECES");
    var large = selected(router.resolve(c, Set.of(high), MonthlyPriceSourcesTest::missing), high);
    assertThat(large.fact().price()).isEqualByComparingTo("6");
    assertThat(large.fact().evidence().json()).contains("JTJGCG05202609250999");
    var small = selected(router.resolve(context("240","PIECES"),Set.of(low),MonthlyPriceSourcesTest::missing),low);
    assertThat(small.fact().price()).isEqualByComparingTo("8");
    assertThat(small.fact().evidence().json()).contains("JTJGCG05202609250001");
    assertThat(large.applicability().matches(low)).isFalse();
    operation.adopt(c,plan(high,large));
    assertThat(operation.lookup(Set.of(low)).missing()).containsExactly(low);
  }

  private MonthlyPriceSources purchasingRouter() {
    var fixture = new MonthlyPriceSourcesTest();
    fixture.missingSources();
    return new MonthlyPriceSources(fixture.priorities, fixture.household, MonthlyFixedPriceSourceIntegrationTest.source,
        fixture.settlement, fixture.linked, fixture.originalLinked, fixture.range, fixture.originalRange, fixture.quantities,
        fixture.rangeRows, fixture.supplemental, fixture.scrap, source, fixture.invoices, fixture.inquiries, fixture.historical);
  }

  @Test void latestApplicableApprovalAcrossPurchasingSourcesStopsAtAccountingMonth() {
    String material=code();
    var r=request(material,"1200");
    var c=context("1200","PIECES");
    var fixed=MonthlyFixedPriceSourceIntegrationTest.source;
    MonthlyFixedPriceSourceIntegrationTest.price(material,"210","S1","80","2026-08-01","2026-12-31");
    MonthlyFixedPriceSourceIntegrationTest.price(material,"210","S1","189","2026-10-01","2026-12-31");
    jdbc.update("UPDATE lp_price_fixed_item SET unit='只',spec_model='SPEC',remark=IF(fixed_price=80,'固定价GDJGCG05202608180016','固定价GDJGCG05202610010001') WHERE material_code=?",material);
    order(material,"S1",null,"84.17");
    order(material,"S1",null,"999");
    order(material,"S2",null,"888");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET source=CASE price WHEN 84.17 THEN '订单价格审批单-DDJGCG05202609110001' WHEN 888 THEN '订单价格审批单-DDJGCG05202609300002' ELSE '订单价格审批单-DDJGCG05202610010001' END WHERE material_code=?",material);
    var fixture=new MonthlyPriceSourcesTest(); fixture.missingSources();
    var router=new MonthlyPriceSources(fixture.priorities,fixture.household,fixed,fixture.settlement,fixture.linked,
        fixture.originalLinked,fixture.range,fixture.originalRange,fixture.quantities,fixture.rangeRows,fixture.supplemental,
        fixture.scrap,source,fixture.invoices,fixture.inquiries,fixture.historical);
    var missingRatio = router.resolve(c, Set.of(r), MonthlyPriceSourcesTest::missing);
    assertThat(missingRatio.values()).isEmpty();
    assertThat(missingRatio.problems().get(r).reason()).isEqualTo(Failure.WAITING);
    assertThat(c.supplierReviews().reviews()).singleElement().satisfies(review -> {
      assertThat(review.scope().priceType()).isEqualTo(SupplierPriceSelectionService.SRM_PURCHASE);
      assertThat(review.status()).isEqualTo(SupplierPriceSelectionService.WAIT_IMPORT);
      assertThat(review.candidates()).extracting(candidate -> candidate.price().supplierCode())
          .containsExactly("S1", "S2");
    });
    ratio(material,"S1","0.75");
    ratio(material,"S2","0.25");
    var winner=selected(router.resolve(c,Set.of(r),MonthlyPriceSourcesTest::missing),r);
    assertThat(winner.fact().price()).isEqualByComparingTo("84.17");
    assertThat(winner.fact().evidence().json()).contains("DDJGCG05202609110001","ODS_ORDER");
    var adopted=operation.adopt(c,plan(r,winner)).plan().selections().get(r);
    assertThat(operation.lookup(Set.of(r)).values().get(r)).isEqualTo(adopted);

    tier(material,"S1","2026-01-01","2026-12-31","1","100","89");
    tier(material,"S1","2026-01-01","2026-12-31","100",null,"85");
    tier(material,"S1","2026-01-01","2026-12-31","1",null,"98");
    tier(material,"S1","2026-01-01","2026-12-31","1",null,"100");
    jdbc.update("UPDATE ods_sy_v_mm_material_jt_price_cg05_df SET source=CASE WHEN price IN (85,89) THEN '阶梯价格审批单-JTJGCG05202609300001' WHEN price=98 THEN '阶梯价格审批单-JTJGCG05202608290001' ELSE '阶梯价格审批单-JTJGCG05202610010001' END WHERE material_code=?",material);
    var newest=selected(router.resolve(c,Set.of(r),MonthlyPriceSourcesTest::missing),r);
    assertThat(newest.fact().price()).isEqualByComparingTo("85");
    assertThat(newest.fact().evidence().json()).contains("JTJGCG05202609300001","ODS_TIER").doesNotContain("202610010001","202608290001");
    assertThat(operation.lookup(Set.of(r)).values().get(r)).isEqualTo(adopted);
    var small=request(material,"120");
    var cheaperBand=selected(router.resolve(context("120","PIECES"),Set.of(small),MonthlyPriceSourcesTest::missing),small);
    assertThat(cheaperBand.fact().price()).isEqualByComparingTo("89");
    jdbc.update("UPDATE lp_supplier_supply_ratio SET supply_ratio=1-supply_ratio WHERE material_code=?",material);
    var other = selected(router.resolve(context("1200","PIECES"), Set.of(r), MonthlyPriceSourcesTest::missing), r);
    assertThat(other.fact().price()).isEqualByComparingTo("888");
    assertThat(other.fact().evidence().json()).contains("DDJGCG05202609300002", "\"selectionRule\":\"RATIO_MAX\"");
  }

  @Test void mainSupplierContinuesPastFixedToItsOrderPrice() {
    String material=code();var request=request(material,null);var c=context(null,null);
    MonthlyFixedPriceSourceIntegrationTest.price(material,"210","OTHER","1057.5221","2025-01-01","2025-12-31");
    MonthlyFixedPriceSourceIntegrationTest.price(material,"210","SECOND","1050","2025-01-01","2025-12-31");
    ratio(material,"MAIN","1");order(material,"MAIN",null,"1094.6903");
    var fixed=MonthlyFixedPriceSourceIntegrationTest.source.read(c,Set.of(request));
    assertThat(fixed.values()).isEmpty();assertThat(fixed.problems().get(request).reason()).isEqualTo(Failure.MISSING);
    var next=selected(operation.resolveCandidates(c,Set.of(request)),request);
    assertThat(next.fact().price()).isEqualByComparingTo("1094.6903");
    var adopted=operation.adopt(c,plan(request,next));
    assertThat(operation.lookup(Set.of(request)).values().get(request).monthlyPriceId())
        .isEqualTo(adopted.plan().selections().get(request).monthlyPriceId());
  }

  @Test void currentDatedPriceWinsOverNullAndFuturePrices() {
    String code=code();order(code,"S1",null,"999");order(code,"S1","2026-09-01","888");order(code,"S1","2026-11-01","11");order(code,"S1","2026-11-01","12");
    var request=request(code,null);var price=selected(source.orders(context(null,null),Set.of(request)),request);
    assertThat(price.fact().price()).isEqualByComparingTo("888");
    assertThat(price.fact().evidence().json()).contains("ORDER-TRACE","2026-09-01","ODS_ORDER","supplierCode");
  }
  @Test void currentOrdersExcludeExpiredAndFutureSuppliersBeforeRatioSelection() {
    String code=code();order(code,"CURRENT","2026-01-01","10");
    order(code,"EXPIRED","2025-01-01","99");order(code,"FUTURE","2027-01-01","88");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET exp_date='2025-12-31' WHERE material_code=? AND supply_code='EXPIRED'",code);
    ratio(code,"EXPIRED","1");
    var r=request(code,null);var c=context(null,null);var result=source.orders(c,Set.of(r));
    assertThat(selected(result,r).fact().price()).isEqualByComparingTo("10");
    assertThat(c.supplierReviews().reviews()).isEmpty();
  }
  @Test void currentTierSetExcludesExpiredSuppliersAndFutureBands() {
    String code=code();tier(code,"CURRENT","2026-01-01","2026-12-31","1","20000","20");
    tier(code,"CURRENT","2026-01-01","2026-12-31","20000",null,"10");
    tier(code,"CURRENT","2027-01-01","2027-12-31","1",null,"88");
    tier(code,"EXPIRED","2025-01-01","2025-12-31","1",null,"99");
    ratio(code,"EXPIRED","1");
    var r=request(code,"360000");var c=context("360000","PIECES");var result=source.tiers(c,Set.of(r));
    assertThat(selected(result,r).fact().price()).isEqualByComparingTo("10");
    assertThat(c.supplierReviews().reviews()).isEmpty();
  }
  @Test void supplierWithOnlyNullDatesStillGetsAHighestOrderPriceAndNeedsNoAnnualUsage() {
    String code=code();order(code,"S1",null,"10");order(code,"S1",null,"12");var r=request(code,null);
    assertThat(selected(source.orders(context(null,null),Set.of(r)),r).fact().price()).isEqualByComparingTo("12");
  }
  @Test void expiredOrdersUseTheLatestExpiryBeforeTheHighestPrice() {
    String code=code();order(code,"S1","2025-01-01","999");order(code,"S1","2025-01-01","10");
    jdbc.update("UPDATE ods_sy_v_mm_material_order_price_cg05_df SET exp_date=IF(price=10,'2025-12-31','2025-06-30') WHERE material_code=?",code);
    var r=request(code,null);var picked=selected(source.orders(context(null,null),Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo("10");assertThat(picked.fact().evidence().json()).contains("2025-12-31");
  }
  @Test void expiredTierSetsUseTheLatestExpiryWithoutMixingDifferentPeriodBands() {
    String code=code();tier(code,"S1","2025-01-01","2025-06-30","1",null,"99");
    tier(code,"S1","2025-01-01","2025-12-31","1","20000","20");tier(code,"S1","2025-01-01","2025-12-31","20000",null,"10");
    var r=request(code,"360000");var picked=selected(source.tiers(context("360000","PIECES"),Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo("10");
    assertThat(picked.fact().evidence().json()).contains("2025-12-31").doesNotContain("2025-06-30");
  }
  @Test void ordersUseSupplyRatiosThenHighestPriceAmongEqualRatios() {
    String code=code();order(code,"S1","2026-01-01","10");order(code,"S2","2026-01-01","20");ratio(code,"S1","0.8");ratio(code,"S2","0.2");var r=request(code,null);
    assertThat(selected(source.orders(context(null,null),Set.of(r)),r).fact().price()).isEqualByComparingTo("10");
    jdbc.update("UPDATE lp_supplier_supply_ratio SET supply_ratio=0.5 WHERE material_code=?",code);
    assertThat(selected(source.orders(context(null,null),Set.of(r)),r).fact().price()).isEqualByComparingTo("20");
  }
  @Test void insufficientRatiosWaitAndExactConsumerApprovalAllowsHighestWithoutPublishingApproval() {
    String code=code();order(code,"S1",null,"10");order(code,"S2",null,"20");var r=request(code,null);var c=context(null,null);
    var pending=source.orders(c,Set.of(r));assertThat(pending.problems().get(r).reason()).isEqualTo(Failure.WAITING);
    var review=c.supplierReviews().reviews().getFirst();
    jdbc.update("INSERT INTO lp_supplier_price_decision(scope_key,fingerprint,business_unit_type,oa_no,oa_form_item_id,period_month,pricing_date,org_code,material_code,price_type,decision,confirmed_by,confirmed_at) VALUES(?,?,'COMMERCIAL','ODS-TEST',1,'2026-10','2026-10-25','210',?,'ODS_ORDER','FALLBACK_HIGH','ods-private-reviewer',NOW())",review.scopeKey(),review.fingerprint(),code);
    var next=context(null,null);var picked=selected(source.orders(next,Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo("20");assertThat(next.supplierReviews().successfulReviews()).hasSize(1);
    assertThat(picked.fact().evidence().json()).doesNotContain("ods-private-reviewer","confirmedBy","scopeKey");
  }
  @Test void tiersFallBackToLatestSetWhenNoCurrentSetExistsAndKeepExactBounds() {
    String code=code();tier(code,"S1","2025-01-01","2025-12-31","1",null,"99");
    tier(code,"S1","2026-12-01","2027-11-30","1","20000","0.570");tier(code,"S1","2026-12-01","2027-11-30","20000","200000","0.375");tier(code,"S1","2026-12-01","2027-11-30","200000",null,"0.250");
    for(var pair:List.of(new String[]{"239999.999999","0.570"},new String[]{"240000","0.375"},new String[]{"360000","0.375"},new String[]{"2400000","0.250"})) {
      var r=request(code,pair[0]);var picked=selected(source.tiers(context(pair[0],"PIECES"),Set.of(r)),r);
      assertThat(picked.fact().price()).isEqualByComparingTo(pair[1]);assertThat(picked.fact().evidence().json()).contains("2027-11-30").doesNotContain("2026-12-31","2025-12-31");
    }
  }
  @Test void annualUsageIsValidatedWhenLatestTierRowsExistIncludingExpiredRows() {
    String live=code();String expired=code();String absent=code();tier(live,"S1","2026-01-01","2026-12-31","1",null,"10");tier(expired,"S1","2025-01-01","2025-12-31","1",null,"10");
    for(var c:List.of(context(null,null),context("0","PIECES"),context("3","UNKNOWN"))) {
      var requests=Set.of(request(live,null),request(expired,null),request(absent,null));var result=source.tiers(c,requests);
      assertThat(result.problems().get(request(live,null)).reason()).isEqualTo(Failure.INVALID_INPUT);
      assertThat(result.problems().get(request(expired,null)).reason()).isEqualTo(Failure.INVALID_INPUT);
      assertThat(result.problems().get(request(absent,null)).reason()).isEqualTo(Failure.MISSING);
    }
  }
  @Test void tenThousandPieceUnitsAreConvertedOnceAndNoBomConsumptionMultiplierIsUsed() {
    String code=code();tier(code,"S1","2026-01-01","2026-12-31","1","2500","10");tier(code,"S1","2026-01-01","2026-12-31","2500",null,"20");
    var base=request(code,"30000");var r=new MonthlyPriceRequest(base.family(),"210",base.conditions(),new BigDecimal("999"),base.annualUsagePieces());
    assertThat(selected(source.tiers(context("3","TEN_THOUSAND_PIECES"),Set.of(r)),r).fact().price()).isEqualByComparingTo("20");
  }
  @Test void primarySupplierUsesItsLowestTierWhenDemandIsBelowItsMinimum() {
    String code=code();tier(code,"S1","2026-01-01","2026-12-31","1","50000","10");tier(code,"S2","2026-01-01","2026-12-31","50000",null,"20");ratio(code,"S1","0.1");ratio(code,"S2","0.9");var r=request(code,"360000");
    var result=source.tiers(context("360000","PIECES"),Set.of(r));
    assertThat(selected(result,r).fact().price()).isEqualByComparingTo("20");
  }
  @Test void smallAnnualDemandUsesTheLowestTierAndRetainsItsOriginalSourceBand() throws Exception {
    String material=code();tier(material,"S1","2026-01-01","2026-12-31","9000","10000","0.06");
    tier(material,"S1","2026-01-01","2026-12-31","10000",null,"0.05");
    for(String annual:List.of("100","108000","119999.999999","120000")) {
      var r=request(material,annual);var picked=selected(source.tiers(context(annual,"PIECES"),Set.of(r)),r);
      assertThat(picked.fact().price()).isEqualByComparingTo("120000".equals(annual)?"0.05":"0.06");
      if("100".equals(annual)) {
        var evidence=new ObjectMapper().readTree(picked.fact().evidence().json());
        assertThat(evidence.at("/source/selected/jietiDown").decimalValue()).isEqualByComparingTo("9000");
      }
    }
  }
  @Test void belowMinimumTierConvertsWanPiecesOnceAndUsesTheActualBomQuantity() {
    String material=code();tier(material,"S1","2026-01-01","2026-12-31","9000",null,"0.06");
    var base=request(material,"100");
    var r=new MonthlyPriceRequest(base.family(),"210",base.conditions(),new BigDecimal("9"),base.annualUsagePieces());
    var c=context("0.010","TEN_THOUSAND_PIECES");
    var picked=selected(source.tiers(c,Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo("0.06");
    assertThat(r.priceBasisQuantity()).isEqualByComparingTo("9");
    assertThat(c.annualUsage().piecesIfKnown()).isEqualByComparingTo("100");
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "201060082,9000,0.0593", "201308818,1000,2.88", "206800114,1000,6.003",
      "206800115,1000,4.032", "206850008,1000,4.1865", "206850010,1000,0.4441"})
  void reportedSmallDemandMaterialsUseTheirLowestRecordedBand(String referenceCode,String minimum,String price) {
    String material=referenceCode+"-"+code();
    tier(material,"S1","2026-01-01","2026-12-31",minimum,null,price);
    var r=request(material,"100");
    var picked=selected(source.tiers(context("0.010","TEN_THOUSAND_PIECES"),Set.of(r)),r);
    assertThat(picked.fact().price()).isEqualByComparingTo(price);
  }
  @Test void lowestTierDoesNotFillAnInternalQuantityGap() {
    String material=code();tier(material,"S1","2026-01-01","2026-12-31","9000","10000","0.06");
    tier(material,"S1","2026-01-01","2026-12-31","20000",null,"0.05");
    var r=request(material,"180000");var result=source.tiers(context("180000","PIECES"),Set.of(r));
    assertThat(result.values()).isEmpty();
    assertThat(result.problems().get(r).message()).isEqualTo("数量未命中阶梯");
  }
  @Test void adoptedLowestTierReusesSmallDemandAndKeepsTheNextTierSeparate() {
    useTiers=true;String material=code();tier(material,"S1","2026-01-01","2026-12-31","9000","10000","0.06");
    tier(material,"S1","2026-01-01","2026-12-31","10000",null,"0.05");
    var r=request(material,"100");var c=context("0.010","TEN_THOUSAND_PIECES");
    var picked=selected(operation.resolveCandidates(c,Set.of(r)),r);
    var saved=operation.adopt(c,plan(r,picked)).plan().selections().get(r);
    sourceCalls.set(0);
    for(String annual:List.of("1","108000","119999.999999")) {
      var next=request(material,annual);
      var reused=selected(operation.resolveCandidates(context(annual,"PIECES"),Set.of(next)),next);
      assertThat(reused.monthlyPriceId()).isEqualTo(saved.monthlyPriceId());
    }
    assertThat(sourceCalls.get()).isZero();
    assertThat(operation.lookup(Set.of(request(material,"120000")))).satisfies(result ->
        assertThat(result.missing()).hasSize(1));
    assertThat(operation.readByIds("COMMERCIAL",Set.of(saved.monthlyPriceId())).get(saved.monthlyPriceId())).isEqualTo(saved);
  }
  @Test void extendingTheLowestTierPreservesAnAlreadyAdoptedOriginalBand() throws Exception {
    useTiers=true;String material=code();tier(material,"S1","2026-01-01","2026-12-31","9000","10000","0.06");
    var originalRequest=request(material,"108000");var originalContext=context("108000","PIECES");
    var originalBand=new QuantityInterval(new BigDecimal("108000"),true,new BigDecimal("120000"),false);
    var candidate=selected(source.tiers(originalContext,Set.of(originalRequest)),originalRequest);
    var mapper=new ObjectMapper();var evidence=mapper.readTree(candidate.fact().evidence().json());
    ((com.fasterxml.jackson.databind.node.ObjectNode)evidence.path("source"))
        .set("annualDecisionRegions",mapper.valueToTree(List.of(originalBand)));
    var previous=new Selection(null,MonthlyPriceApplicability.of(new MonthlyPriceCoverage(Set.of("210"),
        QuantityInterval.all(),ConditionDomain.any(),AnnualUsageDomain.known(originalBand))),
        PriceFact.normal(candidate.fact().price(),SourceEvidence.ofJson(mapper.writeValueAsString(evidence)),Set.of()));
    var saved=operation.adopt(originalContext,plan(originalRequest,previous)).plan().selections().get(originalRequest);
    var small=request(material,"100");var smallContext=context("100","PIECES");
    var extended=selected(operation.resolveCandidates(smallContext,Set.of(small)),small);
    var newlySaved=operation.adopt(smallContext,plan(small,extended)).plan().selections().get(small);
    assertThat(newlySaved.monthlyPriceId()).isNotEqualTo(saved.monthlyPriceId());
    assertThat(newlySaved.fact().price()).isEqualByComparingTo("0.06");
    assertThat(operation.lookup(Set.of(originalRequest)).values().get(originalRequest)).isEqualTo(saved);
    assertThat(operation.readByIds("COMMERCIAL",Set.of(saved.monthlyPriceId())).get(saved.monthlyPriceId())).isEqualTo(saved);
  }
  @Test void adoptedTierSurvivesSourceReplacementAndReusesOnlyItsApplicableDemand() {
    useTiers=true;String code=code();tier(code,"S1","2026-01-01","2026-12-31","1","20000","10");tier(code,"S1","2026-01-01","2026-12-31","20000",null,"20");
    var r=request(code,"240000");var c=context("240000","PIECES");var candidate=selected(operation.resolveCandidates(c,Set.of(r)),r);
    var saved=operation.adopt(c,plan(r,candidate)).plan().selections().get(r);assertThat(saved.monthlyPriceId()).isPositive();
    jdbc.update("DELETE FROM ods_sy_v_mm_material_jt_price_cg05_df WHERE material_code=?",code);sourceCalls.set(0);
    var sameBand=request(code,"360000");var reused=selected(operation.resolveCandidates(context("360000","PIECES"),Set.of(sameBand)),sameBand);
    assertThat(reused.monthlyPriceId()).isEqualTo(saved.monthlyPriceId());assertThat(reused.fact().price()).isEqualByComparingTo("20");assertThat(sourceCalls.get()).isZero();
    assertThat(operation.lookup(Set.of(request(code,"120000"),request(code,null))).missing()).hasSize(2);
    assertThat(operation.readByIds("COMMERCIAL",Set.of(saved.monthlyPriceId())).get(saved.monthlyPriceId())).isEqualTo(saved);
  }
  @Test void generalSavedPriceBypassesTierAndAnnualUsageValidation() {
    useTiers=true;String code=code();var r=request(code,null);var fact=PriceFact.normal(new BigDecimal("7"),SourceEvidence.ofJson("{\"snapshotSchema\":1,\"sourceKind\":\"PURCHASE_FIXED\",\"source\":{\"selected\":{\"id\":1,\"fixedPrice\":7}}}"),Set.of());
    var candidate=new Selection(null,new MonthlyPriceCoverage(Set.of("210"),QuantityInterval.all(),ConditionDomain.any()),fact);
    operation.adopt(context(null,null),plan(r,candidate));tier(code,"S1","2026-01-01","2026-12-31","1",null,"10");sourceCalls.set(0);
    assertThat(selected(operation.resolveCandidates(context(null,null),Set.of(r)),r).fact().price()).isEqualByComparingTo("7");assertThat(sourceCalls.get()).isZero();
  }
  @Test void latestValidTierOverlapsWithDifferentPricesAreExplicitSourceErrors() {
    String code=code();tier(code,"S1","2026-01-01","2026-12-31","1",null,"10");tier(code,"S1","2026-01-01","2026-12-31","1",null,"20");var r=request(code,"360000");
    assertThat(source.tiers(context("360000","PIECES"),Set.of(r)).problems().get(r).reason()).isEqualTo(Failure.INVALID_INPUT);
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void thousandMaterialsUseBoundedQueriesForEachOdsSource(boolean tierSource) {
    String prefix="ODS-SCALE-"+UUID.randomUUID();var requests=new LinkedHashSet<MonthlyPriceRequest>();var values=new ArrayList<Object[]>();
    for(int i=0;i<1000;i++){String code=prefix+"-"+i;requests.add(request(code,"360000"));values.add(new Object[]{code});}
    String table=tierSource?"ods_sy_v_mm_material_jt_price_cg05_df":"ods_sy_v_mm_material_order_price_cg05_df";
    String extraColumns=tierSource?",exp_date,jieti_down,jieti_up":"";String extraValues=tierSource?",'2026-12-31',1,NULL":"";
    jdbc.batchUpdate("INSERT INTO "+table+"(company_name,material_code,supply_code,unit,price,eff_date,dt"+extraColumns+") VALUES('浙江三花商用制冷有限公司',?,'S1','只',10,'2026-01-01','2026-10-24'"+extraValues+")",values);
    MonthlyFixedPriceSourceIntegrationTest.prepared.set(0);long start=System.nanoTime();
    var result=tierSource?source.tiers(context("360000","PIECES"),requests):source.orders(context("360000","PIECES"),requests);
    long elapsed=(System.nanoTime()-start)/1_000_000;int sql=MonthlyFixedPriceSourceIntegrationTest.prepared.get();
    assertThat(result.values()).hasSize(1000);assertThat(result.problems()).isEmpty();
    assertThat(sql).as("SQL count for 1000 materials, including supplier inputs and one monthly tier lookup")
        .isLessThanOrEqualTo(tierSource ? 9 : 8);
    assertThat(elapsed).as("1000 ODS candidates, milliseconds").isLessThan(15000);
  }

  @Test void codedPriceIgnoresSpecificationAndUnitButKeepsTheSelectedOrganization() {
    String code=code();order(code,"S1",null,"10");var base=request(code,null);
    var board=new MonthlyPriceRequest(base.family(),"220",base.conditions(),BigDecimal.ONE);
    assertThat(source.orders(context(null,null),Set.of(board)).problems().get(board).reason()).isEqualTo(Failure.MISSING);
    var other=new MonthlyPriceRequest(new MonthlyPriceFamilyKey(base.family().month(),"COMMERCIAL",code,"OTHER-SPEC","KG","CNY",TaxBasis.EXCLUDED,null),"210",base.conditions(),BigDecimal.ONE);
    assertThat(source.orders(context(null,null),Set.of(other)).values().get(other).selection().fact().price()).isEqualByComparingTo("10");
  }
  @Test void singleOrderAndTierPricesDoNotRequireSupplierRatios() {
    String code=code(); order(code,"S1","2026-01-01","10"); tier(code,"S1","2026-01-01","2027-12-31","0","100","10");
    var req=request(code,"10"); assertThat(source.orders(context("10","PIECES"),Set.of(req)).problems()).isEmpty();
    assertThat(source.tiers(context("10","PIECES"),Set.of(req)).problems()).isEmpty(); ratio(code,"S1","0");
    assertThat(source.orders(context("10","PIECES"),Set.of(req)).values()).hasSize(1);
    assertThat(source.tiers(context("10","PIECES"),Set.of(req)).values()).hasSize(1);
  }
}
