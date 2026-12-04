package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.assertThat;
import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;

class FinanceReportRowsTest {
  private static final LocalDateTime NOV = LocalDateTime.parse("2026-11-20T09:54:31");
  private static final Material VALVE = new Material("201290416","阀针","HDF6H-045051","不锈钢","只");
  private static final List<Child> CHILDREN = List.of(new Child("301220018",null),new Child("301220021","M2"));
  private static final Basis COPPER = new Basis(new BigDecimal("90"),95L,"F4","CU_90000");
  private static Fact make(String code,String price,long row) {
    var material = new Material(code,VALVE.name(),VALVE.model(),VALVE.specification(),VALVE.unit());
    return component(Category.MAKE,material,CHILDREN,row,new BigDecimal(price),COPPER);
  }
  private static Origin origin(long version,long item,int days) {
    return new Origin(version,"OA-"+item,item,NOV.plusDays(days));
  }

  @Test void unitPriceOccursOnceAndChildrenRemainPairedWhenOneModelIsMissing() {
    var a = make(VALVE.code(),"0.102142",7);
    assertThat(a.values().amounts()).containsEntry("MATERIAL",new BigDecimal("0.102142"))
        .containsEntry("TOTAL",new BigDecimal("0.102142")).doesNotContainKey("DIRECT_LABOR");
    var row = compare(new Selected(a,origin(602,5,0)),new Selected(make(VALVE.code(),"0.110000",8),origin(703,5,3)),
        "CLOSED","PUBLISHED");
    assertThat(row.material()).isEqualTo(VALVE);
    assertThat(row.children()).containsExactlyElementsOf(CHILDREN);
    assertThat(row.firstQuotedAt()).isEqualTo(NOV);
    assertThat(row.change()).isEqualTo("变化");
    assertThat(row.differences().get("TOTAL").amount()).isEqualByComparingTo("0.007858");
    assertThat(row.differences().get("DIRECT_LABOR")).isNull();
    assertThat(row.baseline().basis().cell()).isEqualTo("F4");
  }

  @Test void wholeScopeSelectsEarliestQuotePerCodeBeforePagingAndKeepsSameModelDifferentCodes() {
    var b = new Selected(make("202","9",37),origin(52,91,1));
    var a = new Selected(make("202","7",36),origin(51,92,0));
    var c = new Selected(make("203","1",2),origin(52,91,1));
    assertThat(earliest(List.of(b,c,a)).values()).containsExactly(a,c);
    assertThat(earliest(List.of(a,c,b)).get("202")).isEqualTo(a);
    assertThat(compare(null,c,"ABSENT","PUBLISHED").change()).isEqualTo("新增");
    assertThat(compare(a,null,"CLOSED","ABSENT").change()).isEqualTo("减少");
    assertThat(compare(a,null,"CLOSED","NOT_CALCULATED").change()).isEqualTo("该月未核算");
    assertThat(compare(a,null,"CLOSED","NOT_CALCULATED").differences().get("TOTAL").state()).isEqualTo("MISSING_MONTH");
  }

  @Test void equalNumericScalesAndActualZeroHaveDifferentTreatmentFromMissingValues() {
    var a = new Selected(make("A","0.000000",1),origin(1,1,0));
    var z = new Selected(make("A","0",2),origin(2,1,0));
    var b = new Selected(make("A","1",3),origin(3,1,2));
    assertThat(compare(a,z,"CLOSED","PUBLISHED").change()).isEmpty();
    var difference=compare(a,b,"CLOSED","PUBLISHED").differences().get("TOTAL");
    assertThat(difference.amount()).isEqualByComparingTo("1");
    assertThat(difference.rate()).isNull();
    assertThat(difference.state()).isEqualTo("ZERO_BASE");
  }

  @Test void outsourceAndPurchaseOnlyReportTotalFromTheirOwnChargeableRow() {
    for(var category:List.of(Category.OUTSOURCE,Category.PURCHASE)) {
      var f=component(category,VALVE,List.of(),29,new BigDecimal("2.876106"),null);
      assertThat(f.values().amounts()).containsOnly(Map.entry("TOTAL",new BigDecimal("2.876106")));
      assertThat(f.values().basis()).isNull();
    }
  }

  @Test void finishedWithoutAnAvailableVersionStillShowsItsFirstOaAndNoAmounts() {
    var pair=new FinancialReportSources.Pair("P","OA-first",73,NOV,"2026-11",50,null,null,"DATA_ISSUE","NOT_CALCULATED");
    var row=finished(pair,null,null);
    assertThat(row.material().code()).isEqualTo("P");
    assertThat(row.firstOa()).isEqualTo("OA-first");
    assertThat(row.firstQuotedAt()).isEqualTo(NOV);
    assertThat(row.baseline()).isNull();
    assertThat(row.comparison()).isNull();
    assertThat(row.differences().get("MATERIAL").amount()).isNull();
  }
}
