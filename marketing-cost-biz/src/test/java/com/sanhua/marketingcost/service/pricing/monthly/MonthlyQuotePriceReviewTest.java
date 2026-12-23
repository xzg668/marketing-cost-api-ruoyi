package com.sanhua.marketingcost.service.pricing.monthly;

import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPriceBatchTest.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.Use;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidates;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.dao.ConcurrencyFailureException;

class MonthlyQuotePriceReviewTest {
  private final MonthlyMaterialPrices prices = mock(MonthlyMaterialPrices.class);
  private final MonthlyMaterialPrices.Context scope = context(1);
  private final MonthlyPriceRequest raw = request("RAW");
  private final MonthlyPriceRequest scrap = request("SCRAP");
  private final MonthlyPriceRequest unused = request("UNUSED");
  private final List<Use> uses = List.of(new Use("A/1", raw, BigDecimal.ONE), new Use("B/1", raw, BigDecimal.TEN));

  private MonthlyPriceRequest request(String code) {
    return MonthlyQuotationPrices.requests(scope, item(code)).getFirst();
  }

  private MonthlyQuotePriceReview review(Long oldId) {
    var session = mock(QuotationPriceSession.class);
    when(session.context()).thenReturn(scope);
    when(session.inspected()).thenReturn(new QuotationPriceSession.Read(Map.of(), Map.of()));
    when(session.plan()).thenReturn(new MonthlyAdoptionPlan(
        Map.of(raw, selection(oldId, "1.045", List.of())), uses, Set.of()));
    return new MonthlyQuotePriceReview(session);
  }

  private Candidate price(String price, MonthlyPriceRequest... dependencies) {
    return new Candidate(selection(null, price, List.of(dependencies)), null);
  }

  @Test void repeatedOccurrencesChangeOnePriceOnlyWhenAValidReplacementHasADifferentValue() {
    var review = review(7L);
    assertThat(review.changes((c, r, d) -> new Candidates(Map.of(), Map.of()), prices)).isEmpty();
    assertThat(review.changes((c, r, d) -> new Candidates(Map.of(raw, price("1.045000")), Map.of()), prices)).isEmpty();
    assertThat(review.changes((c, r, d) -> new Candidates(Map.of(raw, price("0.16")), Map.of()), prices))
        .containsExactly(7L);
    assertThat(review(null).changes((c, r, d) -> { throw new AssertionError("首次采用不换价"); }, prices)).isEmpty();
    verifyNoInteractions(prices);
  }

  @Test void onlyActualUsesAndTheirDependenciesAreAdopted() {
    when(prices.resolveCandidates(scope, Set.of(raw))).thenReturn(new Candidates(
        Map.of(raw, price("0.16", scrap), scrap, price("0.03"), unused, price("9")), Map.of()));
    var result = review(7L).replacement(prices, Set.of(7L), Set.of(7L));
    assertThat(result.selections()).containsOnlyKeys(raw, scrap);
    assertThat(result.uses()).containsExactlyElementsOf(uses);
  }

  @Test void losingTheNewPriceOrItsDependencyRollsBackTheChange() {
    var review = review(7L);
    for (var candidates : List.of(new Candidates(Map.of(), Map.of()),
        new Candidates(Map.of(raw, price("1.045")), Map.of()),
        new Candidates(Map.of(raw, price("0.16", scrap)), Map.of()))) {
      when(prices.resolveCandidates(scope, Set.of(raw))).thenReturn(candidates);
      assertThatThrownBy(() -> review.replacement(prices, Set.of(7L), Set.of(7L)))
          .isInstanceOf(ConcurrencyFailureException.class);
    }
  }
}
