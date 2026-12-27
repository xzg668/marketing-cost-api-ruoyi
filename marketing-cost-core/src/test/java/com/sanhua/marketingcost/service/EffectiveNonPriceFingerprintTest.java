package com.sanhua.marketingcost.service;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.dto.CostAmountComposition;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.FinanceSalaryPeriod;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.SalaryLine;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class EffectiveNonPriceFingerprintTest {
  @Test void priceResubmissionDoesNotChangeProductInputButEffectiveProfileAndNullAmountsDo() {
    var input = new AtomicReference<>(value(10L, 20L, null));
    EffectiveTechnicalDataQueryService query = (item, month) -> input.get();
    var initial = query.effectiveNonPriceFingerprint(1L, "2026-10");
    input.set(value(11L, 20L, null));
    assertThat(query.effectiveNonPriceFingerprint(1L, "2026-10")).isEqualTo(initial);
    input.set(value(11L, 21L, null));
    assertThat(query.effectiveNonPriceFingerprint(1L, "2026-10")).isNotEqualTo(initial);
    input.set(value(11L, 20L, BigDecimal.ZERO));
    assertThat(query.effectiveNonPriceFingerprint(1L, "2026-10")).isNotEqualTo(initial);
  }

  @Test void confirmedReferenceWagesKeepTheirBusinessIdentityWhenOnlyEvidenceRowsMove() {
    var input = new AtomicReference<>(referenceWage("11", "2026-09", "3"));
    EffectiveTechnicalDataQueryService query = (item, month) -> input.get();
    var before = query.effectiveNonPriceFingerprint(1L, "2026-10");
    input.set(referenceWage("85", "2026-09", "3"));
    assertThat(query.effectiveNonPriceFingerprint(1L, "2026-10")).isEqualTo(before);
    assertThat(input.get().salaryItems().getFirst().financePeriod().composition().sources().getFirst().rowIds())
        .isEqualTo("85");
    input.set(referenceWage("85", "2026-08", "3"));
    assertThat(query.effectiveNonPriceFingerprint(1L, "2026-10")).isNotEqualTo(before);
    input.set(referenceWage("85", "2026-09", "4"));
    assertThat(query.effectiveNonPriceFingerprint(1L, "2026-10")).isNotEqualTo(before);
  }

  private static EffectiveTechnicalDataInput referenceWage(String id, String period, String amount) {
    var source = new CostAmountComposition.Source("cms_workshop_labor_raw", id, "REF", period, "0301", amount);
    var evidence = new CostAmountComposition("SAVED", "", amount, null, null, List.of(source), List.of());
    var reference = new FinanceSalaryPeriod("REF", period, 15L, "finance", evidence);
    return value(10L, 20L, null, new SalaryLine(1L, 1, "DIRECT", new BigDecimal(amount), reference));
  }

  private static EffectiveTechnicalDataInput value(long priceVersion, long profileModule, BigDecimal fee,
      SalaryLine... wages) {
    return new EffectiveTechnicalDataInput(1L, priceVersion, 1, "2026-10", "QUOTE_TECH_EFFECTIVE_VERSION",
        "whole-version-" + priceVersion, LocalDateTime.now(), false, false, wages.length > 0,
        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(), List.of(wages),
        new EffectiveTechnicalDataInput.ProductFees(null, null, null, null, "CNY", fee, 2), null, null,
        List.of(new EffectiveTechnicalDataInput.ModuleSource("PRICE", 1L, priceVersion, priceVersion, "price-" + priceVersion),
            new EffectiveTechnicalDataInput.ModuleSource("PROFILE", 1L, priceVersion, profileModule, "whole-" + priceVersion)),
        List.of(), List.of(new EffectiveTechnicalDataInput.PriceSource("A", "FIXED", priceVersion, 1L, priceVersion, priceVersion, "price-" + priceVersion)), null);
  }
}
