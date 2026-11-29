package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class MonthlyPriceInspectionTest {
  @Test void sourceFailureDoesNotEraseAlreadyConfirmedMissingInputOrBecomeMissingPrice() {
    var prices=mock(MonthlyMaterialPrices.class);
    var codec=new MonthlyPriceDocumentCodec(new com.fasterxml.jackson.databind.ObjectMapper());
    var household=new HouseholdMonthlyPriceSource(mock(HouseholdInquiryStorage.class),codec,
        mock(com.sanhua.marketingcost.service.MaterialPricePriorityService.class),
        mock(com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader.class));
    var reader=new MonthlyQuotationPrices(prices,household);
    var context=new Context("COMMERCIAL","OA",1L,"TOP",YearMonth.of(2026,11),LocalDateTime.of(2026,11,26,0,0),"TEST","210");
    var customer=new CustomerMaterialPrices(null,null,null,null,null,null);
    var scenarios=new MonthlyPriceScenarios(codec,null,null,null,null,null,null,null);
    var storage=mock(MonthlyPriceStorage.class);
    var checked=new MonthlyQuotationSession(context,customer,reader,scenarios,storage,codec,false,true);
    var a=new QuotationPriceSession.Input("MISSING-A","210","件",null,TaxBasis.EXCLUDED,null,NonCuConditions.empty(),BigDecimal.ONE,QuotationPriceSession.Purpose.MATERIAL);
    var b=new QuotationPriceSession.Input("TIMEOUT-B","210","件",null,TaxBasis.EXCLUDED,null,NonCuConditions.empty(),BigDecimal.ONE,QuotationPriceSession.Purpose.MATERIAL);
    when(prices.lookup(anyCollection())).thenAnswer(call->new Lookup(Map.of(),new HashSet<>(call.getArgument(0))));
    when(prices.resolveCandidates(any(),anySet())).thenAnswer(call->{
      Set<MonthlyPriceRequest> requested=call.getArgument(1);var problems=new LinkedHashMap<MonthlyPriceRequest,Problem>();
      requested.forEach(row->problems.put(row,new Problem(MonthlyAdoptionRetryPolicy.Failure.MISSING,"确实无价")));
      return new Candidates(Map.of(),problems);
    });
    assertThat(checked.read(List.of(a)).problems().get(a).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
    var timeout=new MonthlyPriceProblem(MonthlyAdoptionRetryPolicy.Failure.TRANSIENT_CONCURRENCY_FAILURE,"受控连接超时");
    when(prices.lookup(anyCollection())).thenThrow(timeout);
    assertThat(checked.read(List.of(b)).problems().get(b).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.TRANSIENT_CONCURRENCY_FAILURE);
    assertThat(checked.inspected().problems()).containsOnlyKeys(a,b);
    assertThat(checked.inspected().problems().get(a).reason()).isEqualTo(MonthlyAdoptionRetryPolicy.Failure.MISSING);
    var formal=new MonthlyQuotationSession(context,customer,reader,scenarios,storage,codec,false);
    assertThatThrownBy(()->formal.read(List.of(b))).isSameAs(timeout);
    verify(prices,never()).adopt(any(),any());
  }
}
