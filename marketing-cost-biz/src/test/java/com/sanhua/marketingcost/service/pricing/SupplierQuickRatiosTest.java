package com.sanhua.marketingcost.service.pricing;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;

class SupplierQuickRatiosTest {
  @Test void missingRatiosKeepEveryQuotedSupplierEligibleWithOneUniqueLeader() {
    var two = SupplierQuickRatios.offer(missing("2.6549", "1.7699"));
    assertThat(two.selected()).isEqualByComparingTo("0.51");
    assertThat(two.other()).isEqualByComparingTo("0.49");
    var three = SupplierQuickRatios.offer(missing("3", "1", "3"));
    assertThat(three.selected()).isEqualByComparingTo("0.34");
    assertThat(three.other()).isEqualByComparingTo("0.33");
  }

  @Test void arbitrarySupplierCountsKeepAnExactPositiveTotalWithEqualOtherShares() {
    var four = SupplierQuickRatios.offer(missing("1", "2", "3", "4"));
    assertThat(four.selected()).isEqualByComparingTo("0.2575");
    assertThat(four.other()).isEqualByComparingTo("0.2475");
    for (int size : List.of(2, 3, 4, 5, 6, 7, 13, 51, 100, 500)) {
      var shares = SupplierQuickRatios.offer(missing(IntStream.rangeClosed(1, size)
          .mapToObj(Integer::toString).toArray(String[]::new)));
      assertThat(shares.other()).isPositive();
      assertThat(shares.selected()).isGreaterThan(shares.other());
      assertThat(shares.selected().add(shares.other().multiply(BigDecimal.valueOf(size - 1))))
          .isEqualByComparingTo(BigDecimal.ONE);
      assertThat(shares.other().scale()).isLessThanOrEqualTo(6);
    }
  }

  @Test void noQuickChoiceForEqualPricesSingleSupplierPartialOrExplicitZero() {
    assertThat(SupplierQuickRatios.offer(missing("0.112", "0.112000"))).isNull();
    assertThat(SupplierQuickRatios.offer(missing("0.112"))).isNull();
    var review = missing("1", "2");
    for (String rate : List.of("0", "0.1")) {
      var existing = new com.sanhua.marketingcost.entity.SupplierSupplyRatio();
      existing.setSupplierCode("S0");
      existing.setSupplyRatio(new BigDecimal(rate));
      var partial = SupplierPriceSelectionService.requireRatio(review.scope(),
          review.candidates().stream().map(SupplierPriceReview.Candidate::price).toList(), List.of(existing));
      assertThat(SupplierQuickRatios.offer(partial)).isNull();
      existing.setSupplierCode("OLD");
      existing.setSupplyRatio(new BigDecimal("0.1"));
      assertThat(SupplierQuickRatios.offer(review, List.of(existing))).isNull();
    }
  }

  @Test void changedSupplierNamesRequireTheUserToCheckAgain() {
    var view = missing("1", "2");
    var first = view.candidates().getFirst().price();
    var renamed = new SupplierPriceCandidate(first.key(), first.supplierCode(), "更名后的供应商", first.unitPrice(), null, null);
    var changed = SupplierPriceSelectionService.requireRatio(view.scope(), List.of(renamed, view.candidates().getLast().price()), List.of());
    assertThat(changed.fingerprint()).isNotEqualTo(view.fingerprint());
  }

  private SupplierPriceReview missing(String... prices) {
    var date = LocalDate.of(2026, 12, 12);
    var scope = new SupplierPriceScope("COMMERCIAL", "006", 1L, "2026-12", date, "210", "PART",
        SupplierPriceSelectionService.SRM_PURCHASE);
    var candidates = IntStream.range(0, prices.length).mapToObj(i -> new SupplierPriceCandidate(
        "id" + i, "S" + i, "供应商" + i, new BigDecimal(prices[i]), null, null)).toList();
    return SupplierPriceSelectionService.requireRatio(scope, candidates, List.of());
  }
}
