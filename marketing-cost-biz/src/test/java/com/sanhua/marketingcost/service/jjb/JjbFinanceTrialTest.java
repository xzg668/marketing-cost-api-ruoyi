package com.sanhua.marketingcost.service.jjb;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Snapshot;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.*;
import com.sanhua.marketingcost.service.costing.OrdinaryCostAmounts;
import com.sanhua.marketingcost.service.jjb.JjbFinanceTrial.Changes;
import java.io.*;
import java.math.BigDecimal;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class JjbFinanceTrialTest {
  private static BigDecimal n(String s) { return new BigDecimal(s); }
  private final ObjectMapper json = new ObjectMapper();
  private final CostRunCacheLookupService rules = mock(CostRunCacheLookupService.class);
  private final JjbReadService reader = mock(JjbReadService.class);
  private final JjbFinanceTrial trial = new JjbFinanceTrial(reader, rules, new JjbProjection(json),
      json, new OaMessageCodec(json));

  private JjbReadModel source(String status, String note, String salesNote) {
    var input = new Ordinary(List.of(), n("80"), n("15"), n("5"), n("0"), n("0"), n("1"),
        n(".1"), n(".07"), n(".02"), n("0"));
    var ordinary = new OrdinaryCostAmounts.Result(n("100"), n("0"), n("100"), n("0"),
        n("100"), n("10"), n("7"), n("2"), n("119"));
    var calc = new Result(MonthlyProductCost.ALGORITHM_VERSION, "FEE_PROFILE_OPTIONAL_V2", input,
        ordinary, List.of(), List.of(), Set.of(), List.of(), List.of(), n("80"), n("0"), n("0"),
        n("0"), n("119"), n("0"), n("119"), null);
    var snap = new Snapshot(1, "COMMERCIAL", 3L, "R", "OA", 7L, "A", "2025-12", calc, List.of(), Map.of());
    var sheet = new JjbReadModel(new Identity(3L, "R", "V1", "OA", 7L, "A", "COMMERCIAL", "2025-12",
        calc.algorithmVersion(), calc.feePolicyVersion(), status, true),
        new Header("阀", "M", "客户", null, null, "依据", "60", "65", "元/公斤", "标准品", "1"),
        List.of(cost("LOSS","净损失","0","0.000000",null), cost("MANUFACTURE","制造费用","0","0.000000",null),
            cost("MANUFACTURE_COST","制造成本",null,"100.000000",null),
            cost("ADJUSTED_MANUFACTURE_COST","属性调整后制造成本","1","100.000000",note),
            cost("MGMT_EXP","管理费用","0.1","10.000000",null),
            cost("SALES_EXP","营业费用","0.07","7.000000",salesNote),
            cost("FIN_EXP","财务费用","0.02","2.000000",null),
            Row.builder().key("THREE_SUBTOTAL").kind("SUBTOTAL").section("THREE_EXPENSES")
                .name("三项费用小计").rate("0.19").amount("19.000000").build(),
            Row.builder().key("PRODUCT_PROPERTY").kind("PROPERTY").section("PROPERTY")
                .name("产品属性").coefficient("1").remark("标准品").build()),
        List.of(),new Totals("119.000000","0.000000","119.000000"),List.of());
    when(reader.trialSource("OA",7L,3L)).thenReturn(new JjbReadService.TrialSource(sheet,snap));
    return sheet;
  }

  private Row cost(String code,String name,String rate,String amount,String remark) {
    return Row.builder().key(code).code(code).kind("COST").name(name).remark(remark)
        .section(code.endsWith("_EXP") ? "THREE_EXPENSES" : "ORDINARY").rate(rate).amount(amount).build();
  }

  @Test void keepsOriginalAndUsesOnlyRequestedAnnualRuleForANewClassification() throws Exception {
    var source = source("SUCCESS", "属性=标准品；规则年度=2026", null);
    String before = json.writeValueAsString(source);
    when(rules.findProductPropertyCoefficient("非标品",2026,"COMMERCIAL")).thenReturn(n("1.05"));
    var change = new Changes("8","6","0","2","非标品");
    var preview = trial.preview("OA",7L,3L,change);
    assertThat(preview.adjustments()).hasSize(5).noneMatch(label -> label.contains("制造成本率"));
    var result = preview.sheet();
    assertThat(result.totals()).isEqualTo(new Totals("122.094000","0.000000","122.094000"));
    assertThat(result.header().productProperty()).isEqualTo("非标品");
    assertThat(result.rows()).extracting(Row::amount).containsExactly("2.000000","0.000000","102.000000",
        "107.100000","8.568000","6.426000","0.000000","14.994000",null);
    assertThat(result.rows().get(7).rate()).isEqualTo("0.14");
    assertThat(result.rows().get(4).baseAmount()).isEqualTo("107.100000");
    assertThat(result.explanation().totalItems().getFirst().formula()).contains("1.05");
    assertThat(json.writeValueAsString(source)).isEqualTo(before);
    var book = new ByteArrayOutputStream();
    new JjbExcelRenderer().writeTrial(trial.forExport("OA",7L,3L,change,preview.previewKey()),book);
    try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(book.toByteArray()))) {
      assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
      for (int i=0;i<2;i++) assertThat(workbook.getSheetAt(i).getRow(0).getCell(0).getStringCellValue())
          .contains("财务试算版");
      assertThat(workbook.getSheetAt(1).getRow(workbook.getSheetAt(1).getLastRowNum())
          .getCell(8).getNumericCellValue()).isEqualTo(3.094);
      var first=workbook.getSheetAt(0);
      assertThat(first.getRow(10).getCell(3).getNumericCellValue()).isEqualTo(.08);
      assertThat(first.getRow(10).getCell(6).getNumericCellValue()).isEqualTo(8.568);
      assertThat(first.getRow(14).getCell(2).getStringCellValue()).isEqualTo("非标品");
    }
    when(rules.findProductPropertyCoefficient("非标品",2026,"COMMERCIAL")).thenReturn(n("1.09"));
    assertThatThrownBy(() -> trial.forExport("OA",7L,3L,change,preview.previewKey()))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重新试算");
  }

  @Test void canModelAnOemRateAndANonStandardProductEvenWhenTheOriginalCoefficientWasFixed() {
    var formal = source("CONFIRMED","板换产品统一按系数 1.0 核算；属性=标准品；规则年度=2026","（OEM）");
    when(rules.findProductPropertyCoefficient("定制品",2026,"COMMERCIAL")).thenReturn(n("1.08"));
    var preview = trial.preview("OA",7L,3L,new Changes("0","10","0","0","定制品"));
    assertThat(preview.sheet().totals().totalCost()).isEqualTo("118.800000");
    assertThat(preview.difference().totalCost()).isEqualTo("-0.200000");
    assertThat(preview.sheet().rows().get(5).remark()).contains("（OEM）");
    assertThat(preview.sheet().rows().get(5).rate()).isEqualTo("0.1");
    assertThat(formal.header().coefficient()).isEqualTo("1");
    assertThat(formal.totals().totalCost()).isEqualTo("119.000000");
  }

  @Test void exactSavedBaselineAndUnchangedAttributeAreIndependentOfCurrentRules() {
    var original=source("HISTORY","属性=标准品；规则年度=2026",null);
    assertThat(trial.preview("OA",7L,3L,new Changes(null,null,null,null,null)).sheet()).isSameAs(original);
    var preview=trial.preview("OA",7L,3L,new Changes("0",null,null,null,"标准品")).sheet();
    assertThat(preview.totals().totalCost()).isEqualTo("109.000000");
    assertThat(preview.rows().get(4).rate()).isEqualTo("0");
    assertThat(preview.rows().get(5).rate()).isEqualTo("0.07");
    verifyNoInteractions(rules);
  }

  @Test void rejectsUnknownAttributeMissingRuleInvalidPercentageAndUnfinishedSources() {
    source("SUCCESS","属性=标准品",null);
    for (var bad : List.of("100.1","-1","1E9","abc"," ")) {
      assertThatThrownBy(() -> trial.preview("OA",7L,3L,new Changes(bad,null,null,null,null)))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("管理费用");
    }
    for (var attr : List.of("其他","定制品")) {
      assertThatThrownBy(() -> trial.preview("OA",7L,3L,new Changes(null,null,null,null,attr)))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("属性");
    }
    source("RUNNING",null,null);
    assertThatThrownBy(() -> trial.preview("OA",7L,3L,new Changes(null,null,null,null,null)))
        .isInstanceOf(IllegalArgumentException.class);
  }
}
