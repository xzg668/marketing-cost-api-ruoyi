package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.costing.ProductFeeCode;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.*;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class MonthlyProductCostTrialTest {
  private static BigDecimal n(String v) { return new BigDecimal(v); }

  @Test void reusesPricesAndFeesAndRecomputesBothSidesOfSeparatePartsAndHousehold() {
    var part = new ProductPartCostRule(2, 1, "COMMERCIAL", "A", null, null, null,
        "B", null, null, "采购件", n(".2"));
    var input = new Ordinary(List.of(
        new MaterialLine("01", "B", n("1"), List.of(1L), n("8"), n("12"), null, part),
        new MaterialLine("02", "C", n("1"), List.of(2L), n("100"), n("100"), null),
        new MaterialLine("02/01", "child", n("1"), List.of(2L), n("50"), n("90"), "02")),
        n("0"), n("15"), n("5"), n("0"), n(".2"), n("1"), n("0"), n("0"), n("0"), n("0"));
    var household = new HouseholdLine(3L, "D", "只", "saved", n("12"), n(".2"), n("0"),
        n("2"), n("24"), List.of("03"), n("18"), n("36"));
    var fees = List.of(new FeeLine(ProductFeeCode.MOULD, n("3"), ProductFeeContract.State.EXPLICIT_AMOUNT, 2L));
    var saved = new Result(MonthlyProductCost.ALGORITHM_VERSION, ProductFeeContract.POLICY_VERSION,
        input, new OrdinaryCostAmounts.Result(n("120"), n("0"), n("150"), n("30"), n("150"),
        n("0"), n("0"), n("0"), n("150")), List.of(), List.of(), Set.of(), List.of(household),
        fees, n("100"), n("24"), n("24"), n("3"), n("187"), n("17"), n("204"), null);

    var trial = MonthlyProductCost.calculateWithRates(saved, n(".05"), n("1.05"), n(".08"), n(".1"), n("0"));
    assertThat(trial.ordinary().loss()).isEqualByComparingTo("6");
    assertThat(trial.ordinary().manufactureCost()).isEqualByComparingTo("157.5");
    assertThat(trial.ordinary().adjustedManufactureCost()).isEqualByComparingTo("165.375");
    assertThat(trial.household().getFirst().amount()).isEqualByComparingTo("26");
    assertThat(trial.household().getFirst().effectiveCustomerAmount()).isEqualByComparingTo("39");
    assertThat(trial.household().getFirst().salesRate()).isEqualByComparingTo(".1");
    assertThat(trial.householdContribution()).isEqualByComparingTo("27.3");
    assertThat(trial.fees()).isEqualTo(fees);
    // 165.375 × 1.18 + 12.39 + 27.30 + 3.00. The difference excludes the attribute coefficient.
    assertThat(trial.totalCost()).isEqualByComparingTo("237.832500");
    assertThat(trial.cuMaterialAdjustment()).isEqualByComparingTo("19.195000");
    assertThat(trial.finalQuoteAmount()).isEqualByComparingTo("257.027500");
    assertThat(saved.totalCost()).isEqualByComparingTo("187");
    assertThat(saved.ordinaryInputs().salesRate()).isZero();
    assertThat(saved.household().getFirst().amount()).isEqualByComparingTo("24");
    var zero = MonthlyProductCost.calculateWithRates(saved, n("0"), n("1"), n("0"), n("0"), n("0"));
    assertThat(zero.finalQuoteAmount()).isEqualByComparingTo("204");
  }
}
