package com.sanhua.marketingcost.service.pricing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sanhua.marketingcost.dto.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.enums.*;
import com.sanhua.marketingcost.mapper.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;

class FixedPriceResolverTest {
  private final PriceFixedItemMapper prices = mock(PriceFixedItemMapper.class);
  private final SupplierSupplyRatioMapper ratios = mock(SupplierSupplyRatioMapper.class);
  private final SupplierPriceDecisionMapper decisions = mock(SupplierPriceDecisionMapper.class);
  private final com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceReader settlement = mock(com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceReader.class);
  private final FixedPriceResolver resolver = new FixedPriceResolver(prices,
      new SupplierPriceSelectionService(ratios, decisions), mock(TechnicalPriceSourceResolver.class), settlement);
  private final LocalDate date = LocalDate.parse("2026-10-08");
  private CostRunContext context;

  @BeforeAll static void metadata() {
    var assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, PriceFixedItem.class);
    TableInfoHelper.initTableInfo(assistant, SupplierSupplyRatio.class);
  }
  @BeforeEach void setup() {
    context = new CostRunContext();
    context.setBusinessUnitType("COMMERCIAL"); context.setPricingMonth("2026-10");
    context.setPriceAsOfTime(date.atStartOfDay()); context.setPriceOrgCode("210");
    context.setOaFormItemId(17L); context.setSupplierPriceReviewContext(new SupplierPriceReviewContext(17L));
  }
  @Test void missingAccountingDateCannotUseRouteStartAsDate() {
    context.setPriceAsOfTime(null);
    assertThat(resolve(twoPrices()).failureCode()).isEqualTo("FIXED_PRICE_SCOPE_MISSING");
    verifyNoInteractions(ratios, decisions);
  }
  @Test void queriesOrganizationMaterialAndLatestDatesWithoutCurrentDateFilter() {
    resolve(List.of(row("A","12","2026-10-01","2027-01-01")));
    ArgumentCaptor<Wrapper<PriceFixedItem>> query=ArgumentCaptor.forClass(Wrapper.class);
    verify(prices).selectList(query.capture());
    assertThat(query.getValue().getCustomSqlSegment()).contains("org_code", "material_code", "business_unit_type", "effective_from DESC", "effective_to DESC")
        .doesNotContain("effective_from <=", "effective_to >");
    verify(ratios).selectList(any(Wrapper.class)); verifyNoInteractions(decisions);
  }
  @Test void currentlyValidVersionWinsOverTheFutureVersion() {
    var result=resolve(List.of(row("A","12","2026-10-08","2027-01-01"),row("A","9","2026-11-01","2027-11-01")));
    assertThat(result.unitPrice()).isEqualByComparingTo("12");
    verify(ratios).selectList(any(Wrapper.class));
  }
  @Test void fixedApprovalsUseTheLatestDocumentStrictlyBeforeTheAccountingMonth() {
    var march = row("S001135","0.8558","2026-04-01","2027-03-31");
    march.setRemark("固定价GDJGCG05202603160015");
    var april = row("S001135","0.7127","2026-04-01","2027-03-31");
    april.setRemark("固定价GDJGCG05202604150003");
    var may = row("S001135","0.6000","2026-04-01","2027-03-31");
    may.setRemark("固定价GDJGCG05202605010001");
    var rows = List.of(may, april, march);
    context.setPricingMonth("2026-04");
    assertThat(resolve(rows).unitPrice()).isEqualByComparingTo("0.8558");
    context.setPricingMonth("2026-05");
    assertThat(resolve(rows).unitPrice()).isEqualByComparingTo("0.7127");
    context.setPricingMonth("2026-06");
    assertThat(resolve(rows).unitPrice()).isEqualByComparingTo("0.6000");
  }
  @Test void latestExpiredPriceIsStillEligible() {
    var result=resolve(List.of(row("A","12","2026-01-01","2026-10-08")));
    assertThat(result.unitPrice()).isEqualByComparingTo("12");
  }
  @Test void currentSuppliersDoNotResurrectAnotherSuppliersExpiredPrice() {
    var result=resolve(List.of(row("S001058","0.09","2026-03-01","2027-02-28"),
        row("S003236","0.09","2026-06-01","2027-05-31"),
        row("S001324","0.10","2025-05-01","2025-12-31")));
    assertThat(result.unitPrice()).isEqualByComparingTo("0.09");
    assertThat(context.getSupplierPriceReviewContext().reviews()).isEmpty();
  }
  @Test void latestHistoryIsUsedOnlyWhenNoSupplierHasACurrentPrice() {
    var result=resolve(List.of(row("A","9","2024-01-01","2024-12-31"),
        row("A","12","2025-01-01","2025-12-31")));
    assertThat(result.unitPrice()).isEqualByComparingTo("12");
    assertThat(context.getSupplierPriceReviewContext().reviews()).isEmpty();
  }
  @Test void changingMonthKeepsOnlyTheLatestFixedPeriodWhenAllPricesExpire() {
    context.setPricingMonth("2026-11");
    context.setPriceAsOfTime(LocalDate.parse("2026-11-30").atStartOfDay());
    var result=resolve(List.of(row("S001296","0.3451","2025-11-01","2026-10-31"),
        row("S001310","0.28908","2025-08-01","2026-07-31"),
        row("S001358","0.35","2025-08-01","2026-07-31")));
    assertThat(result.unitPrice()).isEqualByComparingTo("0.3451");
    assertThat(result.evidence().supplierCode()).isEqualTo("S001296");
    assertThat(result.evidence().effectiveTo()).isEqualTo(LocalDate.parse("2026-10-31"));
    assertThat(context.getSupplierPriceReviewContext().reviews()).isEmpty();
    verify(ratios).selectList(any(Wrapper.class)); verifyNoInteractions(decisions);
  }
  @Test void oneSupplierUsesLatestStartNotHighestPrice() {
    var result=resolve(List.of(row("A","64.7","2026-04-01","2027-03-31"),row("A","62.9","2026-10-01","2027-09-30")));
    assertThat(result.unitPrice()).isEqualByComparingTo("62.9");
  }
  @Test void equalStartsUseLatestEnd() {
    var result=resolve(List.of(row("A","14.115","2026-05-01","2026-12-31"),row("A","14.2","2026-05-01","2027-04-30")));
    assertThat(result.unitPrice()).isEqualByComparingTo("14.2");
  }
  @Test void ambiguousSameVersionIsExplicitGap() {
    var result=resolve(List.of(row("A","12","2026-01-01","2027-01-01"),row("A","13","2026-01-01","2027-01-01")));
    assertThat(result.failureCode()).isEqualTo("FIXED_PRICE_VERSION_CONFLICT");
  }
  @Test void ratioWinsBeforePrice() {
    when(ratios.selectList(any(Wrapper.class))).thenReturn(List.of(ratio("A","0.7"),ratio("B","0.3")));
    assertThat(resolve(twoPrices()).unitPrice()).isEqualByComparingTo("12");
  }
  @Test void equalLargestRatiosChooseHighestPrice() {
    when(ratios.selectList(any(Wrapper.class))).thenReturn(List.of(ratio("A","0.5"),ratio("B","0.5")));
    assertThat(resolve(twoPrices()).unitPrice()).isEqualByComparingTo("18");
  }
  @Test void supplierWithoutValidPriceCannotBeChosen() {
    when(ratios.selectList(any(Wrapper.class))).thenReturn(List.of(ratio("A","0.1"),ratio("B","0.2"),ratio("C","0.7")));
    assertThat(resolve(twoPrices()).unitPrice()).isNull();
  }
  @Test void missingRatiosRequireReviewAndNoWrites() {
    assertThat(resolve(twoPrices()).failureCode()).isEqualTo(SupplierPriceSelectionService.REVIEW_REQUIRED);
    assertThat(context.getSupplierPriceReviewContext().reviews()).singleElement().satisfies(r -> {
      assertThat(r.scope().oaFormItemId()).isEqualTo(17L); assertThat(r.status()).isEqualTo("PENDING");
      assertThat(r.candidates()).allSatisfy(c -> assertThat(c.supplyRatio()).isNull());
    });
    verify(decisions,never()).insert(any(SupplierPriceDecision.class));
  }
  @Test void confirmedNoChoosesHighestAndReentryKeepsDecision() {
    resolve(twoPrices()); var review=context.getSupplierPriceReviewContext().reviews().getFirst();
    var decision=new SupplierPriceDecision(); decision.setDecision("FALLBACK_HIGH"); decision.setFingerprint(review.fingerprint());
    when(decisions.latest(review.scopeKey())).thenReturn(decision);
    var result=resolve(twoPrices()); assertThat(result.unitPrice()).isEqualByComparingTo("18");
    assertThat(result.warningMessage()).contains("已确认按最高价");
    assertThat(resolve(twoPrices()).unitPrice()).isEqualByComparingTo("18");
  }
  @Test void changedPriceInvalidatesPreviousConfirmation() {
    resolve(twoPrices()); var review=context.getSupplierPriceReviewContext().reviews().getFirst();
    var decision=new SupplierPriceDecision(); decision.setDecision("FALLBACK_HIGH"); decision.setFingerprint(review.fingerprint());
    when(decisions.latest(review.scopeKey())).thenReturn(decision);
    var changed=twoPrices(); changed.getFirst().setFixedPrice(new BigDecimal("19"));
    assertThat(resolve(changed).unitPrice()).isNull();
  }
  @Test void waitingDecisionAutomaticallyResolvesAfterImport() {
    var decision=new SupplierPriceDecision(); decision.setDecision("WAIT_IMPORT");
    when(decisions.latest(any())).thenReturn(decision);
    assertThat(resolve(twoPrices()).unitPrice()).isNull();
    when(ratios.selectList(any(Wrapper.class))).thenReturn(List.of(ratio("A","1"),ratio("B",null)));
    assertThat(resolve(twoPrices()).unitPrice()).isEqualByComparingTo("12");
  }
  @Test void srmEvidenceDoesNotUseVolatileId() {
    var row=row("A","12","2026-01-01","2027-01-01");row.setId(123L);row.setSourceSystem("SRM");row.setSourceKind("PUBLIC");row.setSourceBatchNo("batch");
    var result=resolve(List.of(row));assertThat(result.resultRefId()).isNull();assertThat(result.evidence().sourceBatchNo()).isEqualTo("batch");
  }
  @Test void settlementUsesIndependentReaderAndNeverQueriesLegacyPricesOrSupplierRatios() {
    when(settlement.resolve(any())).thenReturn(PriceResolveResult.hit(new BigDecimal("11"), "结算固定价"));
    var result=resolver.resolve("OA-TEST",part(),route("结算价"),context);
    assertThat(result.unitPrice()).isEqualByComparingTo("11");assertThat(result.priceSource()).isEqualTo("结算固定价");verifyNoInteractions(prices,ratios,decisions);
    verify(settlement).resolve(new com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceRequest(
        "COMMERCIAL", "MAT-1", "2026-10", "210", com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceType.SETTLE_FIXED));
  }
  private PriceResolveResult resolve(List<PriceFixedItem> rows) {
    when(prices.selectList(any(Wrapper.class))).thenReturn(rows);return resolver.resolve("OA-TEST",part(),route("固定采购价"),context);
  }
  private CostRunPartItemDto part() {var p=new CostRunPartItemDto();p.setPartCode("MAT-1");return p;}
  private PriceTypeRoute route(String type) {return new PriceTypeRoute("MAT-1",MaterialFormAttrEnum.PURCHASED,PriceTypeEnum.FIXED,1,date,null,"manual",type);}
  private List<PriceFixedItem> twoPrices() {return List.of(row("A","12","2026-01-01","2027-01-01"),row("B","18","2026-01-01","2027-01-01"));}
  private PriceFixedItem row(String supplier,String price,String start,String end) {
    var r=new PriceFixedItem();r.setSupplierCode(supplier);r.setSourceType("PURCHASE_FIXED");r.setFixedPrice(new BigDecimal(price));r.setEffectiveFrom(LocalDate.parse(start));r.setEffectiveTo(LocalDate.parse(end));return r;
  }
  private SupplierSupplyRatio ratio(String supplier,String value) {var r=new SupplierSupplyRatio();r.setSupplierCode(supplier);r.setSupplyRatio(value==null?null:new BigDecimal(value));return r;}
}
