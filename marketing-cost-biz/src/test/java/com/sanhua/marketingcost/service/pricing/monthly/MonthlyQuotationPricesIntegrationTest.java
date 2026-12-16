package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.mapper.monthly.HouseholdInquiryStorageMapper;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Use;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;

@Tag("integration")
class MonthlyQuotationPricesIntegrationTest {
  static MonthlyQuotationPrices reader;

  @BeforeAll
  static void start() throws Exception {
    MonthlyFixedPriceSourceIntegrationTest.database();
    var jdbc = MonthlyFixedPriceSourceIntegrationTest.jdbc;
    jdbc.execute("""
        CREATE TABLE lp_material_master_raw(material_code VARCHAR(64),organization_code VARCHAR(24),
          active_flag TINYINT,drawing_no VARCHAR(512),material_model VARCHAR(512),material_spec VARCHAR(512))
        """);
    jdbc.execute("""
        CREATE TABLE lp_material_price_type(material_code VARCHAR(64),business_unit_type VARCHAR(24),
          price_org_code VARCHAR(16),period VARCHAR(7),manual_priority INT)
        """);
    var config = new org.apache.ibatis.session.Configuration();
    config.setMapUnderscoreToCamelCase(true);
    config.addMapper(HouseholdInquiryStorageMapper.class);
    var factory = new SqlSessionFactoryBean();
    factory.setDataSource(MonthlyFixedPriceSourceIntegrationTest.jdbc.getDataSource());
    factory.setConfiguration(config);
    var mapper = new SqlSessionTemplate(factory.getObject()).getMapper(HouseholdInquiryStorageMapper.class);
    var codec = new MonthlyPriceDocumentCodec(new ObjectMapper());
    reader = new MonthlyQuotationPrices(MonthlyFixedPriceSourceIntegrationTest.operation,
        new HouseholdMonthlyPriceSource(new HouseholdInquiryStorage(mapper, codec), codec, org.mockito.Mockito.mock(com.sanhua.marketingcost.service.MaterialPricePriorityService.class), org.mockito.Mockito.mock(com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader.class)));
  }

  @Test
  void drawingFallbackAdoptsTheSourceAndKeepsTheBomCodeUntilADirectPriceAppears() {
    var operation = MonthlyFixedPriceSourceIntegrationTest.operation;
    var context = MonthlyFixedPriceSourceIntegrationTest.context();
    String original = MonthlyFixedPriceSourceIntegrationTest.code();
    String priced = MonthlyFixedPriceSourceIntegrationTest.code();
    String second = MonthlyFixedPriceSourceIntegrationTest.code();
    String drawing = "FRAME-022004";
    var item = new MonthlyQuotationPrices.Item(original,"210","件","电镀后",TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);
    var inline = org.mockito.Mockito.withSettings().mockMaker(org.mockito.MockMakers.INLINE);
    var identities = org.mockito.Mockito.mock(BomSpecificationPriceIdentity.class, inline);
    var checked = new MonthlyQuotationPrices(operation,org.mockito.Mockito.mock(HouseholdMonthlyPriceSource.class,inline),identities);
    assertThat(checked.read(context,List.of(item)).values()).isEmpty();
    org.mockito.Mockito.when(identities.drawingNumbers(context,"210",Set.of(original)))
        .thenReturn(Map.of(original,Set.of(drawing)));
    org.mockito.Mockito.when(identities.drawingPriceCodes(context,"210",drawing,"件")).thenReturn(Set.of(priced));
    MonthlyFixedPriceSourceIntegrationTest.price(priced,"210","S1","2.96","2026-10-01","2027-01-01");
    var result=checked.read(context,List.of(item));
    var bound=result.values().get(item);
    assertThat(bound).as(result.problems().toString()).isNotNull();
    assertThat(bound.request().matchesBomMaterialCode(original)).isTrue();
    assertThat(bound.request().materialCode()).isEqualTo(priced);
    assertThat(bound.request().drawingUse().drawingNumber()).isEqualTo(drawing);
    assertThat(bound.candidate().selection().fact().price()).isEqualByComparingTo("2.96");
    var codec=MonthlyFixedPriceSourceIntegrationTest.codec;
    assertThat(codec.decode(codec.encode(bound.request()),MonthlyPriceRequest.class)).isEqualTo(bound.request());
    var plan=new MonthlyAdoptionPlan(Map.of(bound.request(),bound.candidate().selection()),
        List.of(new Use("root/part",bound.request(),BigDecimal.ONE)),Set.of());
    operation.adopt(context,plan);
    assertThat(checked.read(context,List.of(item)).values().get(item).candidate().selection().monthlyPriceId()).isNotNull();
    MonthlyFixedPriceSourceIntegrationTest.price(second,"210","S1","7.10","2026-10-01","2027-01-01");
    org.mockito.Mockito.when(identities.drawingPriceCodes(context,"210",drawing,"件")).thenReturn(Set.of(priced,second));
    assertThat(checked.read(context,List.of(item)).problems().get(item).message()).contains(priced,second);
    MonthlyFixedPriceSourceIntegrationTest.price(original,"210","S1","1.25","2026-10-01","2027-01-01");
    var direct=checked.read(context,List.of(item)).values().get(item);
    assertThat(direct.request().drawingUse()).isNull();
    assertThat(direct.candidate().selection().fact().price()).isEqualByComparingTo("1.25");
  }

  @Test
  void materialWithRawSpecificationCanAdoptOnlyTheMatchingDrawingPurchase() {
    var operation = MonthlyFixedPriceSourceIntegrationTest.operation;
    var context = MonthlyFixedPriceSourceIntegrationTest.context();
    String drawing = "US9075-800-A";
    String bomCode = MonthlyFixedPriceSourceIntegrationTest.code();
    var identities = org.mockito.Mockito.mock(BomSpecificationPriceIdentity.class,
        org.mockito.Mockito.withSettings().mockMaker(org.mockito.MockMakers.INLINE));
    var checked = new MonthlyQuotationPrices(operation, readerHousehold(), identities);
    var item = new MonthlyQuotationPrices.Item(bomCode, "210", "件", drawing, TaxBasis.EXCLUDED, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.MATERIAL);
    MonthlyFixedPriceSourceIntegrationTest.price("DRAW-F:" + drawing, "210", "S1", "2", "2026-10-01", "2027-01-01");
    assertThat(checked.read(context, List.of(item)).values()).isEmpty();
    MonthlyFixedPriceSourceIntegrationTest.price("DRAW-P:" + drawing, "210", "S1", "10", "2026-10-01", "2027-01-01");
    var batch = checked.read(context, List.of(item));
    var bound = batch.values().get(item);
    assertThat(bound).as(batch.problems().toString()).isNotNull();
    assertThat(bound.request().materialCode()).isEqualTo(bomCode);
    assertThat(bound.candidate().selection().fact().price()).isEqualByComparingTo("10");
    assertThat(bound.candidate().selection().fact().evidence().json()).contains("DRAW-P:" + drawing);
    var plan = new MonthlyAdoptionPlan(Map.of(bound.request(), bound.candidate().selection()),
        List.of(new Use("root/part", bound.request(), BigDecimal.ONE)), Set.of());
    operation.adopt(context, plan);
    var saved = checked.read(context, List.of(item)).values().get(item);
    assertThat(saved.candidate().selection().monthlyPriceId()).isNotNull();
    assertThat(saved.candidate().selection().fact()).isEqualTo(bound.candidate().selection().fact());
  }

  @Test
  void drawingWinsThenModelOrSpecificationAndOnlyForMissingPurchasePrices() {
    var jdbc = MonthlyFixedPriceSourceIntegrationTest.jdbc;
    var context = MonthlyFixedPriceSourceIntegrationTest.context();
    var checked = new MonthlyQuotationPrices(MonthlyFixedPriceSourceIntegrationTest.operation,
        readerHousehold(), new BomSpecificationPriceIdentity(jdbc));
    String number = "PURCHASE-EXACT-A", second = "PURCHASE-EXACT-B";
    for (var price : Map.of("DRAW-P:" + number, "10", "DRAW-P:" + second, "30",
        "DRAW-F:" + number, "2", "DRAW-P:" + number + "-1", "50").entrySet())
      MonthlyFixedPriceSourceIntegrationTest.price(price.getKey(), "210", "S1", price.getValue(), "2026-10-01", "2027-01-01");
    var byDrawing = purchaseItem(number, second, second);
    var byModel = purchaseItem("NO-SUCH-DRAWING", number, null);
    var bySpec = purchaseItem(null, null, "  " + number + "  ");
    var ambiguous = purchaseItem(null, number, second);
    var unmatched = purchaseItem(number.substring(0, number.length() - 1), null, null);
    var designated = purchaseItem(number, null, null);
    var direct = purchaseItem(number, null, null);
    var wrongOrg = purchaseItem(null, null, null);
    jdbc.update("INSERT INTO lp_material_master_raw VALUES (?, 'PLATE', 1, ?, NULL, NULL),"
        + "(?, 'COMMERCIAL', 0, ?, NULL, NULL)", wrongOrg.materialCode(), number, wrongOrg.materialCode(), number);
    jdbc.update("INSERT INTO lp_material_price_type VALUES (?, 'COMMERCIAL','210','2026-10',1)", designated.materialCode());
    MonthlyFixedPriceSourceIntegrationTest.price(direct.materialCode(), "210", "S1", "17", "2026-10-01", "2027-01-01");
    var fee = new MonthlyQuotationPrices.Item(byModel.materialCode(), "210", "件", number, TaxBasis.EXCLUDED, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.OUTSOURCE_PROCESS_FEE);
    var result = checked.read(context, List.of(byDrawing, byModel, bySpec, direct, ambiguous, unmatched, designated, wrongOrg, fee));
    assertThat(result.values()).containsOnlyKeys(byDrawing, byModel, bySpec, direct);
    for (var item : List.of(byDrawing, byModel, bySpec)) {
      var value = result.values().get(item);
      assertThat(value.request().materialCode()).isEqualTo(item.materialCode());
      assertThat(value.candidate().selection().fact().price()).isEqualByComparingTo("10");
      assertThat(value.candidate().selection().fact().evidence().json()).contains("DRAW-P:" + number);
    }
    assertThat(result.values().get(direct).candidate().selection().fact().price()).isEqualByComparingTo("17");
    assertThat(result.problems().get(ambiguous).message()).contains("核对", number, second);
    for (var item : List.of(unmatched, designated, wrongOrg, fee))
      assertThat(result.problems().get(item).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
  }

  private static MonthlyQuotationPrices.Item purchaseItem(String drawing, String model, String specification) {
    String code = MonthlyFixedPriceSourceIntegrationTest.code();
    MonthlyFixedPriceSourceIntegrationTest.jdbc.update(
        "INSERT INTO lp_material_master_raw VALUES (?, 'COMMERCIAL', 1, ?, ?, ?)", code, drawing, model, specification);
    return new MonthlyQuotationPrices.Item(code, "210", "件", null, TaxBasis.EXCLUDED, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.MATERIAL);
  }

  private static HouseholdMonthlyPriceSource readerHousehold() {
    return org.mockito.Mockito.mock(HouseholdMonthlyPriceSource.class,
        org.mockito.Mockito.withSettings().mockMaker(org.mockito.MockMakers.INLINE));
  }

  @AfterAll
  static void stop() {
    MonthlyFixedPriceSourceIntegrationTest.stop();
  }

  @Test
  void onlySupplementalPackagingAutomaticallyUsesHighestWithoutRatioAndAdoptedMonthIsReused() {
    String code = MonthlyFixedPriceSourceIntegrationTest.code();
    for (String supplier : List.of("P1", "P2"))
      MonthlyFixedPriceSourceIntegrationTest.price(code,"210",supplier,supplier.equals("P1")?"3":"5","2026-10-01","2099-01-01");
    var context = MonthlyFixedPriceSourceIntegrationTest.context();
    var ordinary = new MonthlyQuotationPrices.Item(code,"210","件",null,null,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.MATERIAL);
    var packaging = new MonthlyQuotationPrices.Item(code,"210","件",null,null,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.PACKAGE);
    var fresh = MonthlyFixedPriceSourceIntegrationTest.context();
    var result = reader.read(fresh,List.of(packaging));
    assertThat(result.problems()).isEmpty();
    var bound = result.values().get(packaging);
    assertThat(bound.candidate().selection().fact().price()).isEqualByComparingTo("5");
    assertThat(bound.candidate().selection().fact().evidence().json()).contains("PACKAGE_AUTO_HIGH");
    assertThat(fresh.supplierReviews().reviews()).isEmpty();
    assertThat(fresh.supplierReviews().packagingHighestFallback()).isFalse();
    assertThat(reader.read(context,List.of(ordinary)).problems().get(ordinary).reason())
        .isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);
    MonthlyFixedPriceSourceIntegrationTest.operation.adopt(fresh,new MonthlyAdoptionPlan(
        Map.of(bound.request(),bound.candidate().selection()),List.of(new Use("root/package",bound.request(),BigDecimal.ONE)),Set.of()));
    assertThat(reader.read(MonthlyFixedPriceSourceIntegrationTest.context(),List.of(ordinary)).values().get(ordinary)
        .candidate().selection().fact().price()).isEqualByComparingTo("5");
  }

  @Test
  void legacyRawAmountBindsItsTaxBasisOnceAndSavedPriceWinsOverNewSources() {
    String code = MonthlyFixedPriceSourceIntegrationTest.code();
    MonthlyFixedPriceSourceIntegrationTest.price(code, "210", "S1", "11.3", "2026-10-01", "2027-01-01");
    var db = MonthlyFixedPriceSourceIntegrationTest.jdbc;
    db.update("UPDATE lp_price_fixed_item SET tax_included=1 WHERE material_code=?", code);
    var context = MonthlyFixedPriceSourceIntegrationTest.context();
    var item = new MonthlyQuotationPrices.Item(code, "210", "件", null, null, null,
        NonCuConditions.empty(), BigDecimal.ONE, MonthlyQuotationPrices.Purpose.MATERIAL);
    var first = reader.read(context, List.of(item));
    assertThat(first.problems()).isEmpty();
    var bound = first.values().get(item);
    assertThat(bound.request().family().taxBasis()).isEqualTo(TaxBasis.INCLUDED);
    assertThat(bound.candidate().selection().monthlyPriceId()).isNull();
    assertThat(bound.candidate().selection().fact().price()).isEqualByComparingTo("11.3");
    var module = MonthlyFixedPriceSourceIntegrationTest.operation;
    assertThat(module.lookup(Set.of(bound.request())).missing()).containsExactly(bound.request());
    var adopted = module.adopt(context, new MonthlyAdoptionPlan(
        Map.of(bound.request(), bound.candidate().selection()),
        List.of(new Use("root/part", bound.request(), BigDecimal.ONE)), Set.of()));
    db.update("UPDATE lp_price_fixed_item SET fixed_price=19,tax_included=0 WHERE material_code=?", code);
    var repeated = reader.read(context, List.of(item));
    assertThat(repeated.problems()).isEmpty();
    assertThat(repeated.values().get(item).request()).isEqualTo(bound.request());
    assertThat(repeated.values().get(item).candidate().selection())
        .isEqualTo(adopted.plan().selections().get(bound.request()));
  }

  @Test void manyConsumersReuseOneBoundedSavedLookupWithIdenticalResultsAndNoWrites() {
    var context=MonthlyFixedPriceSourceIntegrationTest.context();
    var items=new java.util.ArrayList<MonthlyQuotationPrices.Item>();
    var selected=new java.util.LinkedHashMap<MonthlyPriceRequest,MonthlyAdoptionPlan.Selection>();
    var uses=new java.util.ArrayList<Use>();
    for(int i=0;i<10;i++) {
      String code=MonthlyFixedPriceSourceIntegrationTest.code();
      MonthlyFixedPriceSourceIntegrationTest.price(code,"210","S1","11.3","2026-10-01","2027-01-01");
      var item=new MonthlyQuotationPrices.Item(code,"210","件",null,TaxBasis.EXCLUDED,null,
          NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.MATERIAL);
      items.add(item);
      var bound=reader.read(context,List.of(item)).values().get(item);
      selected.put(bound.request(),bound.candidate().selection());
      uses.add(new Use("root/"+i,bound.request(),BigDecimal.ONE));
    }
    MonthlyFixedPriceSourceIntegrationTest.operation.adopt(context,new MonthlyAdoptionPlan(selected,uses,Set.of()));
    var demands=new java.util.ArrayList<MonthlyQuotationPrices.Demand>();
    for(long id=100;id<132;id++) demands.add(new MonthlyQuotationPrices.Demand(
        new MonthlyMaterialPrices.Context(context.businessUnitType(),"OA-"+id,id,"TOP-"+id,
            context.month(),context.priceAsOfTime(),context.actor(),context.consumerOrg()),items));
    var db=MonthlyFixedPriceSourceIntegrationTest.jdbc;
    var before=db.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id");
    int initial=MonthlyFixedPriceSourceIntegrationTest.prepared.get();
    var individual=demands.stream().map(demand -> reader.read(demand.context(),demand.items())).toList();
    int serialSql=MonthlyFixedPriceSourceIntegrationTest.prepared.get()-initial;
    initial=MonthlyFixedPriceSourceIntegrationTest.prepared.get();
    var prepared=reader.prepareBatch(demands);
    int batchSql=MonthlyFixedPriceSourceIntegrationTest.prepared.get()-initial;
    initial=MonthlyFixedPriceSourceIntegrationTest.prepared.get();
    var together=new java.util.ArrayList<MonthlyQuotationPrices.Batch>();
    for(int i=0;i<demands.size();i++) {
      var demand=demands.get(i);
      together.add(reader.usePrepared(prepared.get(i), () -> reader.read(demand.context(),demand.items())));
    }
    int consumeSql=MonthlyFixedPriceSourceIntegrationTest.prepared.get()-initial;
    assertThat(consumeSql).isZero();
    assertThat(together).isEqualTo(individual);
    assertThat(together).hasSize(32).allSatisfy(batch -> {
      assertThat(batch.problems()).isEmpty();assertThat(batch.values()).hasSize(10);
      assertThat(batch.candidates().values()).allSatisfy(value -> assertThat(value.selection().monthlyPriceId()).isNotNull());
    });
    assertThat(batchSql).isPositive().isLessThan(serialSql/8);
    System.out.println("REPRICE_INITIAL_PRICE_SQL serial="+serialSql+" preparation="+batchSql+" consumption="+consumeSql+" consumers=32");
    assertThat(db.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id")).isEqualTo(before);
    System.out.println("REPRICE_PRICE_READ_SQL serial="+serialSql+" batch="+batchSql+" consumers=32 materials=10");
  }

  @Test void mixedConsumersDoNotShareUnadoptedPackagingSupplierFallback() {
    String code=MonthlyFixedPriceSourceIntegrationTest.code();
    MonthlyFixedPriceSourceIntegrationTest.price(code,"210","P1","3","2026-10-01","2099-01-01");
    MonthlyFixedPriceSourceIntegrationTest.price(code,"210","P2","5","2026-10-01","2099-01-01");
    var ordinary=new MonthlyQuotationPrices.Item(code,"210","件",null,TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.MATERIAL);
    var pack=new MonthlyQuotationPrices.Item(code,"210","件",null,TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.PACKAGE);
    var context=MonthlyFixedPriceSourceIntegrationTest.context();
    var other=new MonthlyMaterialPrices.Context(context.businessUnitType(),"OTHER-OA",99L,"TOP",
        context.month(),context.priceAsOfTime(),context.actor(),context.consumerOrg());
    int before=MonthlyFixedPriceSourceIntegrationTest.jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price",Integer.class);
    var result=reader.readBatch(List.of(new MonthlyQuotationPrices.Demand(context,List.of(pack)),
        new MonthlyQuotationPrices.Demand(other,List.of(ordinary))));
    assertThat(result.get(0).values().get(pack).candidate().selection().fact().price()).isEqualByComparingTo("5");
    assertThat(result.get(1).values()).isEmpty();
    assertThat(result.get(1).problems().get(ordinary).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.WAITING);
    assertThat(MonthlyFixedPriceSourceIntegrationTest.jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price",Integer.class)).isEqualTo(before);
    assertThat(context.supplierReviews().packagingHighestFallback()).isFalse();
    assertThat(other.supplierReviews().packagingHighestFallback()).isFalse();
  }
  @Test void unadoptedPrefetchReadsFreshAtConsumptionAfterAnotherConsumerAdopts() {
    String code=MonthlyFixedPriceSourceIntegrationTest.code();
    MonthlyFixedPriceSourceIntegrationTest.price(code,"210","S1","2","2026-10-01","2027-01-01");
    var c=MonthlyFixedPriceSourceIntegrationTest.context();
    var item=new MonthlyQuotationPrices.Item(code,"210","件",null,TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.MATERIAL);
    var first=reader.prepareBatch(List.of(new MonthlyQuotationPrices.Demand(c,List.of(item)))).getFirst();
    assertThat(first.batch().values()).isEmpty();
    assertThat(first.batch().problems().get(item).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
    MonthlyFixedPriceSourceIntegrationTest.jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=3 WHERE material_code=?",code);
    var winner=reader.read(c,List.of(item)).values().get(item);
    var module=MonthlyFixedPriceSourceIntegrationTest.operation;
    var adopted=module.adopt(c,new MonthlyAdoptionPlan(Map.of(winner.request(),winner.candidate().selection()),
        List.of(new Use("root/part",winner.request(),BigDecimal.ONE)),Set.of()));
    var attempts=new java.util.concurrent.atomic.AtomicInteger();
    var actual=reader.usePrepared(first, () -> new MonthlyAdoptionExecutor(module).execute(c,budget -> {
      attempts.incrementAndGet();
      var found=reader.read(c,List.of(item)).values().get(item);
      return new MonthlyAdoptionPlan(Map.of(found.request(),found.candidate().selection()),
          List.of(new Use("root/part",found.request(),BigDecimal.ONE)),Set.of());
    }));
    assertThat(attempts.get()).isEqualTo(1);
    assertThat(actual.plan()).isEqualTo(adopted.plan());
    assertThat(actual.plan().selections().values()).allSatisfy(value -> assertThat(value.fact().price()).isEqualByComparingTo("3"));
    assertThat(MonthlyFixedPriceSourceIntegrationTest.jdbc.queryForObject(
        "SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,code)).isEqualTo(1);
  }

}
