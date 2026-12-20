package com.sanhua.marketingcost.service.pricing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.service.supplier.SupplierSupplyRatioEditService;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.*;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class SupplierPriceReviewWorkflowTest {
  private final QuotePricePrepareWorkbenchService prices = mock(QuotePricePrepareWorkbenchService.class);
  private final SupplierPriceDecisionMapper decisions = mock(SupplierPriceDecisionMapper.class);
  private final OaFormItemMapper items = mock(OaFormItemMapper.class);
  private final SupplierSupplyRatioEditService ratios = mock(SupplierSupplyRatioEditService.class);
  private final SupplierPriceReviewWorkflow workflow = new SupplierPriceReviewWorkflow(prices, decisions, items,
      unit -> CostPricingPeriodUtils.currentPricingMonth(), ratios);
  private final String month = CostPricingPeriodUtils.currentPricingMonth();
  private final LocalDate date = CostPricingPeriodUtils.currentPricingDate();
  private final SupplierPriceScope scope = new SupplierPriceScope("COMMERCIAL", "OA-1", 1L, month, date,"210","MAT","FIXED");
  private final SupplierPriceReview review = new SupplierPriceReview("scope", "fingerprint", scope, List.of(), "PENDING",null,null,"待确认");
  @BeforeAll static void metadata() {
    TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(),""), OaFormItem.class);
  }
  @BeforeEach void setup() {
    var auth = new UsernamePasswordAuthenticationToken("alice", "", List.of());
    auth.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    when(items.selectOne(any(Wrapper.class))).thenReturn(new OaFormItem());
    when(prices.checkPriceSources(eq("OA-1"),eq(1L),any())).thenReturn(response(review));
  }
  @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }
  @Test void quickChoiceUsesFreshCandidatesAndSavesOneRetryableDecision() {
    var purchase = new SupplierPriceScope("COMMERCIAL", "OA-1", 1L, month, date, "210", "MAT",
        SupplierPriceSelectionService.SRM_PURCHASE);
    var missing = SupplierPriceSelectionService.requireRatio(purchase, List.of(
        new SupplierPriceCandidate("a", "A", "供应商甲", java.math.BigDecimal.TEN, null, null),
        new SupplierPriceCandidate("b", "B", "供应商乙", java.math.BigDecimal.ONE, null, null)), List.of());
    var material = new SupplierPriceReviewMaterials.Material(missing.scopeKey(), "密封圈", "01", null,
        "件", "采购", SupplierQuickRatios.offer(missing));
    var current = response(missing);
    current.setSupplierPriceReviewMaterials(List.of(material));
    when(prices.checkPriceSources(eq("OA-1"),eq(1L),any())).thenReturn(current);
    when(decisions.insert(any(SupplierPriceDecision.class))).thenAnswer(call -> {
      SupplierPriceDecision decision = call.getArgument(0);
      assertThat(decision.getRetryStatus()).isEqualTo("REPRICE_PENDING");
      assertThat(decision.getConfirmedBy()).isEqualTo("alice");
      decision.setId(42L);
      return 1;
    });
    var request = new SupplierPriceReviewWorkflow.SupplierChoice(month, missing.scopeKey(), missing.fingerprint(), date, "B");
    var result = workflow.chooseSupplier("OA-1", 1L, request, "alice");
    assertThat(result).isEqualTo(new SupplierPriceReviewWorkflow.SavedReview(42L, missing.scopeKey(),
        missing.fingerprint(), "QUOTE_SELECT"));
    verify(ratios).chooseForQuote(missing, material, "B", "alice");
    verify(prices, never()).generate(any(), any(), any());
  }

  @Test void staleOrUnrelatedChoicesNeverReachRatioWrites() {
    for (var request : List.of(
        new SupplierPriceReviewWorkflow.SupplierChoice(month, "scope", "old", date, "B"),
        new SupplierPriceReviewWorkflow.SupplierChoice(month, "scope", "fingerprint", date, "B"),
        new SupplierPriceReviewWorkflow.SupplierChoice(month, "scope", "fingerprint", date.minusDays(1), "B"),
        new SupplierPriceReviewWorkflow.SupplierChoice(month, "scope", "fingerprint", date, " "),
        new SupplierPriceReviewWorkflow.SupplierChoice(month, "other", "fingerprint", date, "B"))) {
      assertThatThrownBy(() -> workflow.chooseSupplier("OA-1", 1L, request, "alice"))
          .isInstanceOf(IllegalArgumentException.class);
    }
    verifyNoInteractions(ratios, decisions);
  }

  @Test void yesRecordsWaitingAndNoRecordsFallback() {
    var yes=workflow.confirm("OA-1",1L,request(true,"fingerprint"),"alice");
    assertThat(yes.getDecision()).isEqualTo("WAIT_IMPORT");
    assertThat(yes.getPricingDate()).isEqualTo(date);
    var no=workflow.confirm("OA-1",1L,request(false,"fingerprint"),"alice");
    assertThat(no.getDecision()).isEqualTo("FALLBACK_HIGH");
    assertThat(no.getConfirmedBy()).isEqualTo("alice");
    verify(decisions,times(2)).insert(any(SupplierPriceDecision.class));
  }
  @Test void missingChoiceCannotDefaultToNo() {
    assertThatThrownBy(() -> workflow.confirm("OA-1",1L,request(null,"fingerprint"),"alice")).isInstanceOf(IllegalArgumentException.class);
    verifyNoInteractions(decisions);
  }
  @Test void staleCandidateSnapshotRequiresFreshConfirmation() {
    assertThatThrownBy(() -> workflow.confirm("OA-1",1L,request(false,"old"),"alice")).hasMessageContaining("已变化");
    verify(decisions,never()).insert(any(SupplierPriceDecision.class));
  }
  @Test void confirmationCannotCrossBusinessUnits() {
    var auth=new UsernamePasswordAuthenticationToken("other","",List.of());
    auth.setDetails(Map.of("businessUnitType","HOUSEHOLD"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    assertThatThrownBy(() -> workflow.confirm("OA-1",1L,request(false,"fingerprint"),"other")).hasMessageContaining("其他业务单元");
    verify(decisions,never()).insert(any(SupplierPriceDecision.class));
  }
  @Test void duplicateSubmissionKeepsOneAuditRow() {
    var previous=new SupplierPriceDecision();previous.setDecision("WAIT_IMPORT");previous.setFingerprint("fingerprint");
    when(decisions.latest("scope")).thenReturn(previous);
    assertThat(workflow.confirm("OA-1",1L,request(true,"fingerprint"),"alice")).isSameAs(previous);
    verify(decisions,never()).insert(any(SupplierPriceDecision.class));
  }

  @Test void multipleChoicesReturnSavedIdsBeforeAnyRepricingAndValidateCandidatesOnce() {
    var other = otherReview();
    when(prices.checkSupplierReviewCandidates(eq("OA-1"),eq(1L),any())).thenReturn(response(review,other));
    var sequence = new java.util.concurrent.atomic.AtomicLong(10L);
    when(decisions.insert(any(SupplierPriceDecision.class))).thenAnswer(call -> {
      SupplierPriceDecision decision = call.getArgument(0);
      assertThat(decision.getRetryStatus()).isEqualTo("REPRICE_PENDING");
      decision.setId(sequence.incrementAndGet());
      return 1;
    });
    var saved = workflow.saveReviews("OA-1",1L,List.of(request(false,"fingerprint"),
        new SupplierPriceReviewWorkflow.Confirmation(month,"another","second",false,date)),"alice");
    assertThat(saved).extracting(SupplierPriceReviewWorkflow.SavedReview::decisionId).containsExactly(11L,12L);
    verify(prices,times(1)).checkSupplierReviewCandidates(eq("OA-1"),eq(1L),any());
    verify(prices,never()).generate(any(),any(),any());
  }

  @Test void oneChangedFingerprintAbortsTheEntireBatchBeforeSaving() {
    when(prices.checkSupplierReviewCandidates(eq("OA-1"),eq(1L),any())).thenReturn(response(review,otherReview()));
    assertThatThrownBy(() -> workflow.saveReviews("OA-1",1L,List.of(request(false,"fingerprint"),
        new SupplierPriceReviewWorkflow.Confirmation(month,"another","expired",false,date)),"alice"))
        .hasMessageContaining("已变化");
    verifyNoInteractions(decisions);
  }

  @Test void savedReviewsRepriceOnceAndACompletedReplayOnlyReadsTheCurrentResult() {
    var first=decision(1L,"scope");
    var second=decision(2L,"another");
    first.setRetryStatus("REPRICE_PENDING");
    second.setRetryStatus("REPRICE_PENDING");
    first.setDecision("FALLBACK_HIGH");
    second.setDecision("FALLBACK_HIGH");
    when(decisions.selectBatchIds(any())).thenReturn(List.of(first,second));
    when(decisions.latest("scope")).thenReturn(first);
    when(decisions.latest("another")).thenReturn(second);
    when(decisions.pendingReprice("OA-1",1L,month)).thenAnswer(call -> List.of(first,second).stream()
        .filter(d -> "REPRICE_PENDING".equals(d.getRetryStatus())).toList());
    when(prices.generate(eq("OA-1"),eq(1L),any())).thenReturn(response());
    when(prices.getPricePrepare("OA-1",1L,month)).thenReturn(response());

    assertThat(workflow.repriceSaved("OA-1",1L,List.of(1L,2L)).repriceStatus()).isEqualTo("COMPLETED");
    assertThat(workflow.repriceSaved("OA-1",1L,List.of(1L,2L)).repriceStatus()).isEqualTo("CURRENT");
    assertThat(first.getRetryStatus()).isEqualTo("RESOLVED");
    assertThat(second.getRetryStatus()).isEqualTo("RESOLVED");
    verify(prices,times(1)).generate(eq("OA-1"),eq(1L),any());
  }

  private SupplierPriceReview otherReview() {
    var other = new SupplierPriceScope("COMMERCIAL","OA-1",1L,month,date,"210","MAT-2","FIXED");
    return new SupplierPriceReview("another","second",other,List.of(),"PENDING",null,null,"待确认");
  }
  @Test void importClosesEveryResolvedMaterialForTheProduct() {
    var first=decision(1L,"scope");
    var second=decision(2L,"other-scope");
    when(decisions.waiting("COMMERCIAL",month)).thenReturn(List.of(first,second));
    when(prices.generate(eq("OA-1"),eq(1L),any())).thenReturn(response());
    workflow.reprice(first);
    assertThat(first.getRetryStatus()).isEqualTo("RESOLVED");
    assertThat(second.getRetryStatus()).isEqualTo("RESOLVED");
    verify(prices,times(1)).generate(eq("OA-1"),eq(1L),any());
  }
  @Test void withdrawnSuppliersLeaveOnlyTheirMaterialWaitingEvenWhenNoReviewRemains() {
    var withdrawn=decision(1L,"scope"); withdrawn.setMaterialCode("WITHDRAWN"); withdrawn.setPriceType("FIXED");
    var ready=decision(2L,"ready-scope"); ready.setMaterialCode("READY"); ready.setPriceType("FIXED");
    var gap=new PricePrepareGap(); gap.setMaterialCode("WITHDRAWN"); gap.setPriceType("FIXED");
    var result=response(); result.setGaps(new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGapPageResponse(1,List.of(gap)));
    when(decisions.waiting("COMMERCIAL",month)).thenReturn(List.of(withdrawn,ready));
    when(prices.generate(eq("OA-1"),eq(1L),any())).thenReturn(result);
    workflow.reprice(withdrawn);
    assertThat(withdrawn.getRetryStatus()).isEqualTo("WAITING");
    assertThat(withdrawn.getRetryMessage()).contains("价格缺口");
    assertThat(ready.getRetryStatus()).isEqualTo("RESOLVED");
    verify(prices,times(1)).generate(eq("OA-1"),eq(1L),any());
  }
  private SupplierPriceReviewWorkflow.Confirmation request(Boolean has,String fingerprint) {
    return new SupplierPriceReviewWorkflow.Confirmation(month,"scope",fingerprint,has,date);
  }
  private SupplierPriceDecision decision(long id,String key) {
    var d=new SupplierPriceDecision();d.setId(id);d.setScopeKey(key);d.setBusinessUnitType("COMMERCIAL");d.setOaNo("OA-1");d.setOaFormItemId(1L);d.setPeriodMonth(month);d.setPricingDate(date);return d;
  }
  private QuotePricePrepareWorkbenchResponse response(SupplierPriceReview... reviews) {
    var r=new QuotePricePrepareWorkbenchResponse();r.setSupplierPriceReviews(List.of(reviews));return r;
  }
}
