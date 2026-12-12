package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

import com.sanhua.marketingcost.service.pricing.*;
import com.sanhua.marketingcost.service.pricing.inquiry.InquiryRangePricing;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class InquiryRangeWorkbenchTest {
  private final CuBandMaterialScenarioTest fixture = new CuBandMaterialScenarioTest();
  private final MonthlyQuotationPrices prices = mock(MonthlyQuotationPrices.class, withSettings().mockMaker(org.mockito.MockMakers.INLINE));

  @Test void unavailableInquiryOnlyMarksItsOwnMaterial() {
    var fixed = input("TEST-FIXED");
    var inquiry = input("TEST-INQUIRY");
    var fixedSelection = selection(Map.of("sourceKind","PURCHASE_FIXED","snapshotSchema",1,
        "source",Map.of("selected",Map.of("fixedPrice",5))),5);
    var range = new InquiryRangePricing(PriceFactorContext.COPPER,"元/吨",List.of(
        new InquiryRangePricing.Band(BigDecimal.valueOf(80000),BigDecimal.valueOf(100000),BigDecimal.ONE,2)));
    var rangeSelection = selection(Map.of("sourceKind","INQUIRY","snapshotSchema",1,"source",Map.of(
        "selected",Map.of("price",1,"original",Map.of("rule",Map.of("range",range)),"calculation",
        Map.of("priceType","区间价","financial",CuBandMaterialScenarioTest.financial())))),1);
    var bindings = new LinkedHashMap<MonthlyQuotationPrices.Item,MonthlyQuotationPrices.Bound>();
    var candidates = new LinkedHashMap<MonthlyPriceRequest,Candidate>();
    Map.of(fixed,fixedSelection,inquiry,rangeSelection).forEach((input,selected) -> {
      var request = fixture.request(input.materialCode(),"只");
      var candidate = new Candidate(selected,null);
      bindings.put(MonthlyQuotationPrices.item(input),new MonthlyQuotationPrices.Bound(request,candidate));
      candidates.put(request,candidate);
    });
    when(prices.read(any(),anyCollection())).thenReturn(new MonthlyQuotationPrices.Batch(bindings,Map.of(),candidates));
    var context = new Context("COMMERCIAL","TEST",1L,"TOP",YearMonth.of(2026,11),
        LocalDateTime.of(2026,11,1,0,0),"TEST","210");
    var session = new MonthlyQuotationSession(context,CustomerMaterialPrices.copperAndZinc(BigDecimal.valueOf(120000),null),prices,fixture.scenarios,
        mock(MonthlyPriceStorage.class),fixture.codec,false);
    var result = session.read(List.of(fixed,inquiry));
    assertThat(result.values()).containsOnlyKeys(fixed);
    assertThat(result.values().get(fixed).customerPrice()).isEqualByComparingTo("5");
    assertThat(result.problems()).containsOnlyKeys(inquiry);
    assertThat(result.problems().get(inquiry).message()).contains("TEST-INQUIRY","财务未税单价 1","客户侧行情价120000","材料差异待核价");
  }

  private Selection selection(Object evidence, int price) {
    return new Selection(null,fixture.coverage(),PriceFact.normal(BigDecimal.valueOf(price),fixture.evidence(evidence),Set.of()));
  }

  private QuotationPriceSession.Input input(String code) {
    return new QuotationPriceSession.Input(code,"210","只",null,TaxBasis.EXCLUDED,null,
        NonCuConditions.empty(),BigDecimal.ONE,QuotationPriceSession.Purpose.MATERIAL);
  }
}
