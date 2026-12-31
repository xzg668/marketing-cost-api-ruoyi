package com.sanhua.marketingcost.service.quotefinal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.workflow.OaFinalCostSubmissionClient;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs;
import com.sanhua.marketingcost.service.costing.*;
import com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService.PublicationIssue;
import com.sanhua.marketingcost.service.impl.CostInputRevisionServiceImpl;
import com.sanhua.marketingcost.service.technicaldata.*;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.LongStream;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

/** Completed submissions never reread mutable source tables, even for large quotations. */
class QuoteFinalSubmissionPerformanceTest {
  private final AtomicInteger publicScans = new AtomicInteger();
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final OaFormMapper forms = mock(OaFormMapper.class);
  private final OaFormItemMapper items = mock(OaFormItemMapper.class);
  private final QuoteFinalSubmissionRepository repository = mock(QuoteFinalSubmissionRepository.class);
  private final ProductCostingSuccessLookup successes = mock(ProductCostingSuccessLookup.class);
  private final QuoteCostingSubmissionService submissions = mock(QuoteCostingSubmissionService.class);
  private final QuotationMonthlyPriceInputs monthly = mock(QuotationMonthlyPriceInputs.class);
  private final TechnicalDataOaContext oaContext = mock(TechnicalDataOaContext.class);
  private final TechnicalDataActor actor = new TechnicalDataActor(1L, "报价员", Set.of("*:*:*"));
  private final OaForm form = new OaForm();
  private QuoteFinalSubmissionService service;

  @BeforeEach void setup() {
    var auth = new UsernamePasswordAuthenticationToken("finance", "unused", List.of());
    auth.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    form.setId(9L); form.setOaNo("FI-SC-006-20261105-035"); form.setBusinessUnitType("COMMERCIAL");
    form.setProcessCode("FI-SC-006"); form.setSourceBusinessDivision("电子产品事业部");
    var quoters = mock(DivisionQuoters.class);
    when(quoters.active("COMMERCIAL")).thenReturn(Map.of("电子产品事业部", new DivisionQuoters.Account(1,"俞俊毅","001001")));
    when(forms.selectOne(any())).thenReturn(form);
    when(jdbc.queryForList(startsWith("CHECKSUM TABLE "))).thenAnswer(call -> {
      publicScans.incrementAndGet();
      String sql = call.getArgument(0);
      return Arrays.stream(sql.substring("CHECKSUM TABLE ".length()).split(","))
          .map(table -> Map.<String, Object>of("Table", "test." + table.replace("`", ""), "Checksum", 100L)).toList();
    });
    when(monthly.read(any(), any(), anyString())).thenReturn(
        new QuotationMonthlyPriceInputs.Scope("adopted-price", Set.of(), Set.of(), true));
    QuotePricingPeriod periods = unit -> "2026-11";
    var revisions = new CostInputRevisionServiceImpl(jdbc, monthly);
    var contexts = new ProductCostingContextResolver(forms, items, revisions, periods);
    var json = new ObjectMapper();
    service = new QuoteFinalSubmissionService(repository, forms, items, contexts, successes,
        mock(OaMessageRepository.class), new OaMessageCodec(json), json, oaContext,
        mock(OaFinalCostSubmissionClient.class), mock(OaWorkflowAccessPolicy.class),
        mock(PlatformTransactionManager.class), periods, quoters,
        mock(com.sanhua.marketingcost.service.IncompleteQuoteRepricing.class), submissions);
  }

  @AfterEach void clearIdentity() { SecurityContextHolder.clearContext(); }

  private void products(int count, Set<Long> withoutCosts) {
    var rows = LongStream.rangeClosed(1, count).mapToObj(id -> {
      var item = new OaFormItem(); item.setId(id); item.setOaFormId(form.getId());
      item.setMaterialNo("P-" + id); item.setBusinessUnitType("COMMERCIAL"); item.setSeq((int) id);
      when(items.selectById(id)).thenReturn(item);
      return item;
    }).toList();
    when(items.selectList(any())).thenReturn(rows);
    org.mockito.stubbing.Answer<Optional<ProductCostingSuccessLookup.ReusableCost>> saved = call -> {
      ProductCostingContext context = call.getArgument(0);
      if (withoutCosts.contains(context.itemId())) return Optional.empty();
      var version = new QuoteCostRunVersion(); version.setId(context.itemId() * 100);
      version.setVersionNo("V1"); version.setFinalQuoteAmount(new BigDecimal("196.800000"));
      version.setSourceRevision("saved-source-revision");
      return Optional.of(new ProductCostingSuccessLookup.ReusableCost(version, "prepare", 0));
    };
    when(successes.findSaved(any())).thenAnswer(saved);
  }

  @Test void completedCostRemainsVisibleAndSubmittableWhenPublicPricesCannotBeRead() {
    products(1, Set.of());
    when(repository.linked(form.getId())).thenReturn(true);
    var document = new TechnicalDataOaContext.Document(form.getId(), "OA-REQUEST", "FI-SC-006",
        new OaPeer("I07", "TEST", Set.of("COMMERCIAL")), null);
    when(oaContext.document(form.getId())).thenReturn(document);
    // A price/rate refresh can be incomplete while the previously saved result is still valid.
    when(monthly.read(any(), any(), anyString())).thenThrow(new IllegalStateException("公共价格正在更新"));
    var result = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(result.readyProducts()).isEqualTo(1);
    assertThat(result.canConfirm()).isTrue();
    assertThat(result.costs().getFirst().totalCost()).isEqualTo("196.800000");
    assertThat(publicScans.get()).isZero();
    verifyNoInteractions(monthly);
  }

  @ParameterizedTest @ValueSource(ints = {107, 500})
  void uncostedQuoteDoesNotScanSourcesForEveryProduct(int count) {
    products(count, new HashSet<>(LongStream.rangeClosed(1, count).boxed().toList()));
    var status = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(status.costs()).hasSize(count);
    assertThat(status.readyProducts()).isZero();
    assertThat(status.canConfirm()).isFalse();
    assertThat(publicScans.get()).as("No cost candidate exists; source scans must not grow with product count").isZero();
    verifyNoInteractions(monthly);
  }

  @ParameterizedTest @ValueSource(ints = {107, 500})
  void costedQuoteReadsEverySavedResultWithoutRescanningSources(int count) {
    products(count, Set.of());
    var status = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(status.readyProducts()).isEqualTo(count);
    assertThat(status.costs()).allSatisfy(row -> assertThat(row.totalCost()).isEqualTo("196.800000"));
    assertThat(publicScans.get()).isZero();
    verifyNoInteractions(monthly);
    verify(successes, times(count)).findSaved(any());
  }

  @Test void mixedQuoteSkipsOnlyUncostedProductsAndPreservesOrder() {
    products(107, Set.of(2L, 50L, 107L));
    var status = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(status.readyProducts()).isEqualTo(104);
    assertThat(status.costs()).extracting(QuoteFinalSubmissionService.CostLine::itemId)
        .containsExactlyElementsOf(LongStream.rangeClosed(1, 107).boxed().toList());
    assertThat(status.costs().get(1).status()).isEqualTo("NOT_READY");
    assertThat(publicScans.get()).isZero();
    verifyNoInteractions(monthly);
  }

  @Test void sourceUpdatesDoNotHideOrAlterTheCompletedCosts() {
    products(107, Set.of());
    var before = service.status(form.getOaNo(), "2026-11", actor);
    when(monthly.read(any(), any(), anyString())).thenReturn(
        new QuotationMonthlyPriceInputs.Scope("changed-adopted-price", Set.of(), Set.of(), true));
    var after = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(after.fingerprint()).isEqualTo(before.fingerprint());
    assertThat(after.costs()).isEqualTo(before.costs());
    assertThat(publicScans.get()).isZero();
    verifyNoInteractions(monthly);
  }

  @Test void oneInvalidProductDoesNotHideOtherCosts() {
    products(3, Set.of());
    doThrow(new IllegalArgumentException("第二个产品的核算结果尚未保存完成"))
        .when(successes).findSaved(argThat(context -> context.itemId() == 2L));
    var status = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(status.readyProducts()).isEqualTo(2);
    assertThat(status.costs().get(1).message()).isEqualTo("第二个产品的核算结果尚未保存完成");
    assertThat(status.costs().getFirst().totalCost()).isEqualTo("196.800000");
    assertThat(status.costs().getLast().totalCost()).isEqualTo("196.800000");
    assertThat(status.canConfirm()).isFalse();
  }

  @Test void selectingBlockedProductReportsItsReasonAndRow() {
    String reason = "技术资料已更新，请检查补录内容后点击核算";
    var blocked = new QuoteFinalSubmissionService.CostLine(2L, "P-2", null, null, null, null, null,
        null, null, null, 2, "NOT_READY", reason, null, null);
    var pick = new QuoteFinalSubmissionService.Selection(2L, null);
    assertThatThrownBy(() -> QuoteSubmissionSelection.choose(List.of(blocked), List.of(pick),
        DivisionHandoff.WHOLE, false, Set.of(), List.of())).hasMessageContaining("第 2 行").hasMessageContaining(reason);
  }

  @Test void returnedAndReapprovedProductsDoNotOfferPreviousCostsAlongsideTheOtherProducts() {
    products(500, Set.of());
    var open = new HashSet<>(LongStream.rangeClosed(1, 500).boxed().toList());
    for (long id : List.of(2L, 3L, 4L)) items.selectById(id).setConfirmedCostVersionId(id * 100);
    when(submissions.publicationIssues(9L, open)).thenReturn(
        Map.of(2L, PublicationIssue.NOT_SUBMITTED, 3L, PublicationIssue.AWAITING_APPROVAL, 4L, PublicationIssue.CHANGED));
    var status = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(status.readyProducts()).isEqualTo(497);
    assertThat(status.costs().subList(1, 4)).allSatisfy(row -> {
      assertThat(row.status()).isEqualTo(row.itemId() == 4L ? "STALE" : "NOT_READY");
      assertThat(row.totalCost()).isNull();
      assertThat(row.costVersionId()).isNull();
    }).extracting(QuoteFinalSubmissionService.CostLine::message)
        .containsExactly(PublicationIssue.NOT_SUBMITTED.message(), PublicationIssue.AWAITING_APPROVAL.message(),
            PublicationIssue.CHANGED.message());
    assertThat(status.costs().getFirst().totalCost()).isEqualTo("196.800000");
    assertThat(status.costs().getLast().totalCost()).isEqualTo("196.800000");
    verify(submissions).publicationIssues(9L, open);
    verifyNoMoreInteractions(submissions);
    verify(successes, times(497)).findSaved(any());
    verifyNoInteractions(monthly);
  }

  @Test void blockedRecalculationDoesNotExposeHistoricalAmountAsCurrentCost() {
    products(3, Set.of(1L, 2L));
    var first = items.selectById(1L);
    first.setConfirmedCostVersionId(44L);
    var saved = new QuoteCostRunVersion();
    saved.setId(44L); saved.setVersionNo("V1");
    saved.setFinalQuoteAmount(new BigDecimal("7.11906600"));
    saved.setSourceRevision("saved-revision");
    // The workbench has a new price gap, while the successful version remains saved.

    var status = service.status(form.getOaNo(), "2026-11", actor);
    assertThat(status.costs().getFirst().totalCost()).isNull();
    assertThat(status.costs().getFirst().costVersionId()).isNull();
    assertThat(status.costs().getFirst().status()).isEqualTo("STALE");
    assertThat(status.costs().get(1).totalCost()).isNull();
    assertThat(status.costs().get(2).status()).isEqualTo("READY");
    assertThat(status.readyProducts()).isEqualTo(1);
    assertThat(status.canConfirm()).isFalse();
    assertThat(publicScans.get()).isZero();
    verifyNoInteractions(monthly);
  }
}
