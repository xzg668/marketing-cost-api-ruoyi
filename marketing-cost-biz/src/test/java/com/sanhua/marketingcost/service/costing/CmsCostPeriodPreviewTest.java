package com.sanhua.marketingcost.service.costing;

import static java.math.BigDecimal.ONE;
import static java.math.BigDecimal.ZERO;
import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.FinanceSalaryPeriod;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.SalaryLine;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.DepartmentFundRate;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class CmsCostPeriodPreviewTest {
  @Test void changingLaborKeepsTheTwoOemExclusionsAtZeroAndStillRecomputesWaterAndPower() {
    var water = new DepartmentFundRate();
    water.setManhourRate(BigDecimal.TEN);
    var inputs = saved(List.of(exclusion("OVERHAUL"), exclusion("TOOLING_REPAIR"),
        new MonthlyProductCost.OrdinaryDetail("WATER_POWER", "水电费", new BigDecimal("0.1"),
            new BigDecimal("0.3"), new BigDecimal("0.03"), "lp_department_fund_rate", 123L, null,
            "EXPENSE", CmsCostCompositions.department(water, ONE))));
    var preview = CmsCostPeriodPreview.calculate(inputs, CmsCostPeriodService.DIRECT, "直接人工",
        new BigDecimal("2"), null);
    assertThat(preview.unavailableFee()).isNull();
    var amounts = preview.amounts().stream().collect(java.util.stream.Collectors.toMap(
        CmsCostPeriodPreview.Amount::code, a -> new BigDecimal(a.proposed())));
    assertThat(amounts.get("OVERHAUL")).isZero();
    assertThat(amounts.get("TOOLING_REPAIR")).isZero();
    assertThat(amounts.get("WATER_POWER")).isEqualByComparingTo("0.06");
    assertThat(amounts.get("MATERIAL")).isEqualByComparingTo("10.03");
    assertThat(amounts.get("TOTAL")).isEqualByComparingTo("12.03");
  }

  @Test void anUnexplainedZeroInAnOldCostStillNeedsItsOriginalParameters() {
    var incomplete = new MonthlyProductCost.OrdinaryDetail("OVERHAUL", "大修费", ZERO, ZERO, ZERO,
        null, null, null, "EXPENSE");
    var preview = CmsCostPeriodPreview.calculate(saved(List.of(incomplete)), CmsCostPeriodService.DIRECT,
        "直接人工", BigDecimal.TEN, null);
    assertThat(preview.unavailableFee()).isEqualTo("大修费");
  }

  private static MonthlyProductCost.OrdinaryDetail exclusion(String code) {
    return new MonthlyProductCost.OrdinaryDetail(code, code, ZERO, ZERO, ZERO,
        QuoteItemOem.SOURCE_TABLE, 12L, QuoteItemOem.EXCLUSION_NOTE, "EXPENSE");
  }

  private static MonthlyProductCost.Result saved(List<MonthlyProductCost.OrdinaryDetail> fees) {
    var input = new MonthlyProductCost.Ordinary(List.of(), BigDecimal.TEN, ONE, ZERO, ZERO, ZERO,
        ONE, ZERO, ZERO, ZERO, ZERO, fees);
    var amounts = OrdinaryCostAmounts.calculate(BigDecimal.TEN, ONE, ZERO, ZERO, ZERO, ONE, ZERO, ZERO, ZERO, ZERO);
    return new MonthlyProductCost.Result("test", "test", input, amounts, List.of(), List.of(), Set.of(),
        List.of(), List.of(), BigDecimal.TEN, ZERO, ZERO, ZERO, amounts.total(), ZERO, amounts.total(), null);
  }

  @Test void reloadingTheSameWageDoesNotChangeTheFinanceSelection() {
    var source = new CmsCostSourceEffective();
    source.setId(30L);
    source.setSourceTable("cms_workshop_labor_raw");
    source.setParentCode("P");
    source.setSubjectCode("0301");
    source.setSourceRowIds("50,51");
    source.setPeriod("2026-09");
    source.setAmountYuan(ONE);
    var selected = new FinanceSalaryPeriod("P", "2026-09", 30L, "finance",
        CmsCostCompositions.labor(List.of(source)));
    var stored = new SalaryLine(1L, 1, "DIRECT", ONE, selected);
    source.setSourceRowIds("100,101");
    assertThat(CmsCostPeriodService.matchesSavedSalary(stored, source)).isTrue();
    source.setAmountYuan(BigDecimal.TEN);
    assertThat(CmsCostPeriodService.matchesSavedSalary(stored, source)).isFalse();
    source.setAmountYuan(ONE);
    source.setSubjectCode("0302");
    assertThat(CmsCostPeriodService.matchesSavedSalary(stored, source)).isFalse();
    source.setSubjectCode("0301");
    source.setParentCode("ANOTHER");
    assertThat(CmsCostPeriodService.matchesSavedSalary(stored, source)).isFalse();
    source.setParentCode("P");
    source.setPeriod("2026-10");
    assertThat(CmsCostPeriodService.matchesSavedSalary(stored, source)).isFalse();
  }
}
