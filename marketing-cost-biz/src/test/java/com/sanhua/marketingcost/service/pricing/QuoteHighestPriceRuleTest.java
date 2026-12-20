package com.sanhua.marketingcost.service.pricing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.SupplierPriceDecision;
import com.sanhua.marketingcost.entity.SupplierSupplyRatio;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.supplier.SupplierSupplyRatioEditService;
import com.sanhua.marketingcost.service.supplier.SupplierSupplyRatioImportLock;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class QuoteHighestPriceRuleTest {
  private final SupplierSupplyRatioMapper ratios = mock(SupplierSupplyRatioMapper.class);
  private final SupplierPriceDecisionMapper decisions = mock(SupplierPriceDecisionMapper.class);
  private final BusinessChangeLogMapper logs = mock(BusinessChangeLogMapper.class);
  private final OaFormItemMapper items = mock(OaFormItemMapper.class);
  private final QuotePricePrepareWorkbenchService workbench = mock(QuotePricePrepareWorkbenchService.class);
  private final ApplicationEventPublisher events = mock(ApplicationEventPublisher.class);
  private final SupplierSupplyRatioImportLock lock = mock(SupplierSupplyRatioImportLock.class);
  private final SupplierSupplyRatioEditService edits =
      new SupplierSupplyRatioEditService(ratios, logs, lock, events, new ObjectMapper());
  private final SupplierPriceSelectionService prices = new SupplierPriceSelectionService(ratios, decisions);
  private final String month = CostPricingPeriodUtils.currentPricingMonth();
  private final LocalDate today = CostPricingPeriodUtils.currentPricingDate();
  private final SupplierPriceReviewWorkflow workflow =
      new SupplierPriceReviewWorkflow(workbench, decisions, items, unit -> month, edits);
  private final List<SupplierSupplyRatio> relations = new ArrayList<>();
  private final List<BusinessChangeLog> history = new ArrayList<>();
  private final List<SupplierPriceCandidate> candidates = List.of(
      price("A", "19.20345132743363"), price("B", "19.20353982300885"));

  @BeforeAll static void metadata() {
    TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), OaFormItem.class);
  }

  @BeforeEach void setup() {
    var auth = new UsernamePasswordAuthenticationToken("alice", "", List.of());
    auth.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(auth);
    when(items.selectOne(any(Wrapper.class))).thenReturn(new OaFormItem());
    when(ratios.currentMaterialRelations("COMMERCIAL", "301260139")).thenAnswer(i -> List.copyOf(relations));
    when(ratios.insert(any(SupplierSupplyRatio.class))).thenAnswer(i -> {
      SupplierSupplyRatio row = i.getArgument(0);
      row.setId(101L + relations.size());
      relations.add(row);
      return 1;
    });
    when(logs.insert(any(BusinessChangeLog.class))).thenAnswer(i -> {
      history.add(i.getArgument(0));
      return 1;
    });
    when(decisions.insert(any(SupplierPriceDecision.class))).thenAnswer(i -> {
      SupplierPriceDecision row = i.getArgument(0);
      row.setId(41L);
      return 1;
    });
  }

  @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

  private SupplierPriceCandidate price(String code, String amount) {
    return new SupplierPriceCandidate("source-" + code, code, "钢厂" + code, new BigDecimal(amount), null, null);
  }

  private SupplierPriceScope scope(String oa, long item, LocalDate date) {
    return new SupplierPriceScope("COMMERCIAL", oa, item, month, date, "220", "301260139", "LINKED");
  }

  private SupplierPriceReviewWorkflow.Confirmation request(boolean approval) {
    var review = prices.select(scope("OA-020", 1, today), candidates, relations).review();
    var result = new QuotePricePrepareWorkbenchResponse();
    result.setSupplierPriceReviews(List.of(review));
    result.setSupplierPriceReviewMaterials(List.of(new SupplierPriceReviewMaterials.Material(
        review.scopeKey(), "不锈钢板", "规格", "型号", "千克", "采购件", SupplierQuickRatios.offer(review, relations))));
    when(workbench.checkPriceSources(eq("OA-020"), eq(1L), any())).thenReturn(result);
    when(workbench.checkSupplierReviewCandidates(eq("OA-020"), eq(1L), any())).thenReturn(result);
    return new SupplierPriceReviewWorkflow.Confirmation(month, review.scopeKey(), review.fingerprint(), approval, today);
  }

  @Test void highestIsReusableByMaterialEvenIfRepricingIsBlocked() {
    var choice = request(false);
    var receipt = workflow.saveReviews("OA-020", 1L, List.of(choice), "alice").getFirst();
    assertThat(receipt.decision()).isEqualTo("FALLBACK_HIGH");
    assertThat(relations).extracting(SupplierSupplyRatio::getSupplierCode).containsExactlyInAnyOrder("A","B");
    assertThat(relations).allSatisfy(row -> {
      assertThat(row.getSupplyRatio()).isEqualByComparingTo(row.getSupplierCode().equals("B") ? "0.51" : "0.49");
      assertThat(row.getSelectionRule()).isNull();
      assertThat(row.getSourceType()).isEqualTo("QUOTE_SELECT");
      assertThat(row.getMaterialName()).isEqualTo("不锈钢板");
    });
    assertThat(history).hasSize(2).allSatisfy(entry -> {
      assertThat(entry.getOaNo()).isEqualTo("OA-020");
      assertThat(entry.getOaFormItemId()).isEqualTo(1L);
      assertThat(entry.getChangedByName()).isEqualTo("alice");
      assertThat(entry.getRequestId()).isEqualTo(choice.fingerprint());
    });
    verify(lock).acquire("COMMERCIAL");
    verify(events).publishEvent(new SupplierSupplyRatioEditService.HighestAssigned("COMMERCIAL", java.util.Set.of("301260139")));
    verify(workbench, never()).generate(any(), any(), any());
    var next = prices.select(scope("OA-020", 1, today.plusDays(1)), candidates, relations);
    assertThat(next.candidate().supplierCode()).isEqualTo("B");
    assertThat(next.review()).isNull();
    var changed = prices.select(scope("OTHER", 2, today),
        List.of(price("A","20"), price("B","18")), relations);
    assertThat(changed.candidate().supplierCode()).isEqualTo("B");
    assertThat(changed.candidate().unitPrice()).isEqualByComparingTo("18");
    assertThat(changed.review()).isNull();
    relations.getFirst().setSupplyRatio(new BigDecimal("0.8"));
    relations.getLast().setSupplyRatio(new BigDecimal("0.2"));
    assertThat(prices.select(scope("OTHER", 2, today), candidates, relations).candidate().supplierCode())
        .isEqualTo("A");
  }

  @Test void confirmedProductKeepsItsReceiptEvenWhenTheSourcePrefiltersThePrimary() {
    var choice = request(false);
    var saved = workflow.confirm("OA-020", 1L, choice, "alice");
    when(decisions.latest(choice.scopeKey())).thenReturn(saved);
    for (var input : List.of(candidates, List.of(candidates.getLast()))) {
      var result = prices.select(scope("OA-020", 1, today), input, relations);
      assertThat(result.review().status()).isEqualTo("FALLBACK_HIGH");
      assertThat(result.review().fingerprint()).isEqualTo(choice.fingerprint());
      assertThat(result.candidate().supplierCode()).isEqualTo("B");
      assertThat(prices.select(scope("OTHER", 2, today), input, relations).review()).isNull();
    }
    assertThat(workflow.confirm("OA-020", 1L, choice, "alice")).isSameAs(saved);
    assertThat(relations).hasSize(2);
    verify(decisions).insert(any(SupplierPriceDecision.class));
  }

  @Test void changedSharesAreNotOverwrittenAndWithdrawnSuppliersStayWithdrawn() {
    var choice = request(false);
    var row = new SupplierSupplyRatio();
    row.setSupplierCode("C");
    row.setSupplyRatio(new BigDecimal("0.3"));
    relations.add(row);
    assertThatThrownBy(() -> workflow.confirm("OA-020", 1L, choice, "alice"))
        .hasMessageContaining("已有供货比率");
    assertThat(relations).containsExactly(row);
    workflow.confirm("OA-020", 1L, request(false), "alice");
    assertThat(relations).containsExactly(row);
    row.setSupplyRatio(BigDecimal.ZERO);
    workflow.confirm("OA-020", 1L, request(false), "alice");
    assertThat(relations).hasSize(3);
    assertThat(relations.getFirst().getSupplyRatio()).isZero();
  }

  @Test void originalPendingHighestCanOnlyBeRecoveredWithUnchangedCandidatesAndMatchingQuote() {
    var choice = request(false);
    var old = new SupplierPriceDecision();
    old.setId(27L);
    old.setBusinessUnitType("COMMERCIAL");
    old.setPeriodMonth(month);
    old.setPricingDate(today.minusDays(1));
    old.setOaNo("OA-020");
    old.setOaFormItemId(1L);
    old.setOrgCode("220");
    old.setMaterialCode("301260139");
    old.setPriceType("LINKED");
    old.setConfirmedBy("original");
    old.setDecision("FALLBACK_HIGH");
    old.setRetryStatus("REPRICE_PENDING");
    old.setScopeKey("yesterday");
    old.setFingerprint("changed");
    var ids = List.of(27L);
    when(decisions.selectBatchIds(anyCollection())).thenReturn(List.of(old));
    when(decisions.latest("yesterday")).thenReturn(old);
    when(decisions.unassignedHighest("OA-020", 1L, ids)).thenReturn(ids);
    workflow.restorePendingHighest("OA-020", 1L, ids);
    assertThat(relations).isEmpty();
    old.setFingerprint(choice.fingerprint());
    workflow.restorePendingHighest("OA-020", 1L, ids);
    assertThat(relations).hasSize(2);
    assertThat(history).allSatisfy(h -> assertThat(h.getChangedByName()).isEqualTo("original"));
    verify(decisions, never()).insert(any(SupplierPriceDecision.class));
    verify(workbench, never()).generate(any(), any(), any());
  }

  @Test void highestDoesNotAcceptAStalePriceDateOrManuallySubmittedSupplier() {
    var choice = request(false);
    var stale = new SupplierPriceReviewWorkflow.Confirmation(month, choice.scopeKey(), choice.fingerprint(),
        false, today.minusDays(1));
    assertThatThrownBy(() -> workflow.saveReviews("OA-020", 1L, List.of(stale), "alice"))
        .hasMessageContaining("取价日期已变化");
    var manual = new SupplierPriceReviewWorkflow.SupplierChoice(month, choice.scopeKey(), choice.fingerprint(), today, "A");
    assertThatThrownBy(() -> workflow.chooseSupplier("OA-020", 1L, manual, "alice"))
        .hasMessageContaining("不支持手工选择");
    assertThat(relations).isEmpty();
  }

  @Test void originalSingleEndpointAndNewApprovalStayDistinct() {
    workflow.confirm("OA-020", 1L, request(true), "alice");
    assertThat(relations).isEmpty();
    workflow.confirm("OA-020", 1L, request(false), "alice");
    assertThat(relations).hasSize(2);
  }
}
