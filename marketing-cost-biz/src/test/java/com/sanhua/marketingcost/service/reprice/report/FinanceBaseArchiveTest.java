package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;

class FinanceBaseArchiveTest {
  private final LocalDateTime saved=LocalDateTime.parse("2026-12-02T10:00:00");
  private final FinanceBaseArchive.Scope scope=new FinanceBaseArchive.Scope("COMMERCIAL","210","2026-12");
  private FinanceBaseArchive.Publication publication(long id,int hour,String unit,String value) {
    return new FinanceBaseArchive.Publication(id,scope,saved.withHour(hour),null,
        "F4","CU_90000",value==null?null:new BigDecimal(value),unit);
  }
  @Test void usesActualLeftmostCellOfCapturedRevisionEvenAfterAnotherPublication() {
    var a=publication(10,8,"CNY/TON","103000");
    var b=publication(15,9,"CNY/KG","99");
    var later=publication(16,12,"CNY/KG","80");
    var entries=List.of(later,b,a);
    assertThat(FinanceBaseArchive.select(entries,Set.of(10L),saved).pricePerKg()).isEqualByComparingTo("103");
    assertThat(FinanceBaseArchive.select(entries,Set.of(),saved).batchId()).isEqualTo(15);
    assertThat(FinanceBaseArchive.select(entries,Set.of(99L),saved)).isNull();
    assertThat(FinanceBaseArchive.select(entries,Set.of(10L,15L),saved)).isNull();
    assertThat(FinanceBaseArchive.select(List.of(a,publication(17,9,"CNY/KG",null)),Set.of(),saved)).isNull();
  }
  @Test void bindsOnlyFinancialArchivesOfThisCostMonthAndOrganization() {
    var evidence="""
      {"customerCopperPerTon":120000,"customerFactorContexts":[
       {"financial":{"batchId":11,"scope":{"priceMonth":"2026-11","priceOrgCode":"210","businessUnitType":"COMMERCIAL"}}},
       {"financial":{"batchId":12,"scope":{"priceMonth":"2026-12","priceOrgCode":"220","businessUnitType":"COMMERCIAL"}}},
       {"financial":{"batchId":15,"scope":{"priceMonth":"2026-12","priceOrgCode":"210","businessUnitType":"COMMERCIAL"}}}]}
      """;
    assertThat(FinanceBaseArchive.pins(scope,List.of(evidence),new ObjectMapper())).containsExactly(15L);
  }
}
