package com.sanhua.marketingcost.service.quotefinal;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.workflow.*;
import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import com.sanhua.marketingcost.service.costing.*;
import com.sanhua.marketingcost.service.technicaldata.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.*;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

@Tag("integration")
class QuoteFinalSubmissionServiceTest extends OriginalPricingIntegrationTestBase {
  private static final String REVIEW = "本次成本及有效期已核对";
  @org.springframework.test.context.DynamicPropertySource
  static void pricingPeriod(org.springframework.test.context.DynamicPropertyRegistry registry) {
    registry.add("monthly.reprice.go-live-months.COMMERCIAL", CostPricingPeriodUtils::currentPricingMonth);
    registry.add("quote.month-close.mode", () -> "ENABLED");
  }

  @Autowired QuoteFinalSubmissionService service;
  @Autowired QuoteFinalSubmissionRepository repository;
  @Autowired JdbcTemplate jdbc;
  @Autowired OaWorkflowProperties workflowProperties;
  @MockBean ProductCostingContextResolver contexts;
  @MockBean ProductCostingSuccessLookup successes;
  @MockBean TechnicalDataOaContext oaContext;
  @MockBean OaWorkflowClient oa;
  @MockBean OaWorkflowAccessPolicy access;
  @MockBean DivisionQuoters quoters;
  @Autowired com.sanhua.marketingcost.service.QuoteSubmittedProducts submittedProducts;
  String oaNo, requestId;
  long formId;
  String month = CostPricingPeriodUtils.currentPricingMonth();
  List<Long> items;
  Map<Long,QuoteCostRunVersion> versions = new ConcurrentHashMap<>();
  TechnicalDataActor actor = new TechnicalDataActor(1L,"报价员",Set.of("*:*:*"));

  void identity() {
    var auth = new UsernamePasswordAuthenticationToken("admin","unused",List.of());
    auth.setDetails(Map.of("businessUnitType","COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(auth);
  }
  @BeforeEach void fixture() {
    identity(); oaNo="I07-"+UUID.randomUUID();requestId="ORIGINAL-"+UUID.randomUUID();
    jdbc.update("INSERT INTO oa_form(oa_no,process_code,business_unit_type) VALUES(?,'FI-SC-006','COMMERCIAL')",oaNo);
    formId=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,oaNo);
    jdbc.update("INSERT INTO lp_oa_quote_document(source_system,environment,external_document_id,oa_form_id,source_version) VALUES('I07','TEST',?,?,1)",requestId,formId);
    for (int n=1;n<=2;n++) jdbc.update("INSERT INTO oa_form_item(oa_form_id,seq,material_no,business_type,business_unit_type) VALUES(?,?,?,'批量品','COMMERCIAL')",formId,n,"P"+n);
    items=jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? ORDER BY id",Long.class,formId);
    for (long id : items) {
      jdbc.update("INSERT INTO lp_oa_form_item_extra_field(oa_form_id,oa_form_item_id,field_code,field_name,field_value,business_unit_type) VALUES(?,?,'OA_ROW_ID','原明细行',?,'COMMERCIAL')",formId,id,String.valueOf(1137224760702033920L+items.indexOf(id)));
      var v=new QuoteCostRunVersion();v.setId(id*100);v.setVersionNo("V1");v.setTotalCost(new BigDecimal("152.503400"));v.setFinalQuoteAmount(new BigDecimal("152.503400"));v.setSourceRevision("revision");versions.put(id,v);
    }
    when(contexts.resolve(any())).thenAnswer(call->{
      ProductCostingRequest req=call.getArgument(0);var form=new OaForm();form.setId(formId);form.setOaNo(oaNo);
      var item=new OaFormItem();item.setId(req.oaFormItemId());return new ProductCostingContext(form,item,"P",month,"admin","revision");
    });
    when(successes.findSaved(any())).thenAnswer(call->{var v=versions.get(((ProductCostingContext)call.getArgument(0)).itemId());return v==null?Optional.empty():Optional.of(new ProductCostingSuccessLookup.ReusableCost(v,"prepare",0));});
    when(oaContext.document(formId)).thenReturn(new TechnicalDataOaContext.Document(formId,requestId,"FI-SC-006",new OaPeer("I07","TEST",Set.of("COMMERCIAL")),null));
    when(oaContext.operatorEmployeeNo(1)).thenReturn("001001");
    divisions("电子产品事业部");
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.SUCCESS));
  }
  @AfterEach void clear(){SecurityContextHolder.clearContext();}
  OaWorkflowResult receipt(OaWorkflowResult.Status status){return new OaWorkflowResult("call",status,200,status==OaWorkflowResult.Status.SUCCESS?"0":"200031",status==OaWorkflowResult.Status.SUCCESS?"success":"OA测试错误",requestId,null,1);}
  QuoteFinalSubmissionService.Status read(){return service.status(oaNo,month,actor);}
  QuoteFinalSubmissionService.Selection pick(long itemId, int month) {
    return new QuoteFinalSubmissionService.Selection(itemId, BigDecimal.valueOf(month));
  }
  QuoteFinalSubmissionService.Status send(String hash,String key) {
    return service.confirm(oaNo,month,hash,key,List.of(pick(items.getFirst(),3), pick(items.getLast(),6)),REVIEW, null, actor);
  }
  String key(){return UUID.randomUUID().toString();}

  private QuoteFinalSubmissionService.Status resubmit(QuoteFinalSubmissionService.Status previous, String key,
      List<QuoteFinalSubmissionService.Selection> products) {
    return service.confirm(oaNo, month, previous.fingerprint(), key, products, "已复核本次勾选产品",
        previous.submissionId(), actor);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"FI-SR-005","FI-SC-006"})
  void resubmissionCombinesOwnFrozenAndMissedProductsAndKeepsOtherRows(String process) {
    if ("FI-SR-005".equals(process)) household("批量品");
    addLine();
    var sent = service.confirm(oaNo, month, read().fingerprint(), key(),
        List.of(pick(items.getFirst(),3), pick(items.get(1),6)), REVIEW, null, actor);
    assertThat(sent.resubmittableItemIds()).containsOnly(items.getFirst(), items.get(1));
    versions.clear();
    var missing = read();
    var picks = List.of(pick(items.getFirst(),1), pick(items.getLast(),6));
    assertThatThrownBy(() -> resubmit(missing,key(),picks)).hasMessageContaining("第 7 行尚无已完成的核算结果");
    var extra = new QuoteCostRunVersion();
    extra.setId(921L);extra.setVersionNo("V3");extra.setFinalQuoteAmount(BigDecimal.TEN);
    versions.put(items.getLast(),extra);
    assertThatThrownBy(() -> resubmit(missing,key(),picks)).hasMessageContaining("已变化");
    var before = read();
    assertThatThrownBy(() -> resubmit(before,key(),List.of())).hasMessageContaining("勾选");
    assertThatThrownBy(() -> resubmit(before,key(),List.of(pick(items.getFirst(),2)))).hasMessageContaining("有效期");
    assertThatThrownBy(() -> service.confirm(oaNo, month, before.fingerprint(), key(), picks,
        "　", before.submissionId(), actor)).hasMessageContaining("评审意见");
    clearInvocations(access);
    String requestKey = key();
    var after = resubmit(before,requestKey,picks);
    assertThat(after.status()).isEqualTo("SUBMITTED");
    assertThat(after.costs().getFirst()).isEqualTo(sent.costs().getFirst().confirmed(1,sent.costs().getFirst().submittedDivisions()));
    assertThat(after.costs().get(1)).isEqualTo(sent.costs().get(1));
    assertThat(after.costs().getLast().costVersionId()).isEqualTo(921L);
    assertThat(resubmit(before,requestKey,picks).submissionId()).isEqualTo(after.submissionId());
    assertThatThrownBy(() -> resubmit(before,key(),picks)).hasMessageContaining("进度已变化");
    verify(access).requireCostPublication(formId, items.getLast());
    verify(access,never()).requireCostPublication(formId, items.getFirst());
    var bodies = ArgumentCaptor.forClass(ObjectNode.class);
    verify(oa,times(2)).submit(bodies.capture());
    var body = bodies.getValue();
    assertThat(body.get("remark").asText()).isEqualTo("已复核本次勾选产品");
    assertThat(body.toString()).doesNotContain("resubmitOf", "remainingProducts", "cbhsy");
    assertThat(body.findValues("dataIndex")).extracting(v -> v.asInt()).containsOnly(1,7);
  }

  @Test void resubmissionUsesActualSenderAcrossSuccessiveSubmissionsAndResetsOnReturn() {
    household("衍生品");
    divisions("电子产品事业部、商用部品事业部");
    addLine();
    var first = sendOne(0,1);
    actor = new TechnicalDataActor(2L,"第二人",Set.of("*:*:*"));
    var second = sendOne(1,3);
    assertThat(second.resubmittableItemIds()).containsExactly(items.get(1));
    assertThatThrownBy(() -> resubmit(second,key(),List.of(pick(items.getFirst(),3)))).hasMessageContaining("已提交");
    actor = new TechnicalDataActor(1L,"第一人",Set.of("*:*:*"));
    assertThatThrownBy(() -> resubmit(first,key(),List.of(pick(items.getFirst(),1)))).hasMessageContaining("进度已变化");
    var mine = read();
    assertThat(mine.resubmittableItemIds()).containsExactly(items.getFirst());
    var done = resubmit(mine,key(),List.of(pick(items.getLast(),6)));
    assertThat(done.status()).isEqualTo("SUBMITTED");
    assertThat(done.resubmittableItemIds()).containsOnly(items.getFirst(),items.getLast());
    var again = resubmit(done,key(),List.of(pick(items.getFirst(),3)));
    assertThat(again.status()).isEqualTo("SUBMITTED");
    assertThat(again.costs()).hasSize(3);
    repository.returned(again.submissionId(),1,"退回核对");
    assertThat(read().resubmittableItemIds()).isEmpty();
    assertThatThrownBy(() -> resubmit(again,key(),List.of(pick(items.getFirst(),6)))).hasMessageContaining("进度已变化");
    actor = new TechnicalDataActor(2L,"第二人",Set.of("*:*:*"));
    sendOne(0,1);
    actor = new TechnicalDataActor(1L,"第一人",Set.of("*:*:*"));
    assertThat(read().resubmittableItemIds()).isEmpty();
    verify(oa,times(5)).submit(any());
  }

  @Test void failedResubmissionKeepsOriginalResultsAndUnknownBlocksAnotherSend() {
    var sent = send(read().fingerprint(), key());
    var products = List.of(pick(items.getFirst(),6));
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.REJECTED),
        receipt(OaWorkflowResult.Status.NOT_SENT),receipt(OaWorkflowResult.Status.UNKNOWN));
    for (var status : List.of("REJECTED","NOT_SENT")) {
      var failed = resubmit(sent,key(),products);
      assertThat(failed.error()).contains("保留原提交结果","OA测试错误");
      assertThat(failed.status()).isEqualTo("SUBMITTED");
      assertThat(failed.costs()).isEqualTo(sent.costs());
      assertThat(repository.latest(formId).status()).isEqualTo(status);
      assertThat(repository.current(formId).id()).isEqualTo(sent.submissionId());
    }
    var unknown = resubmit(sent,key(),products);
    assertThat(unknown.status()).isEqualTo("UNKNOWN");
    assertThat(unknown.resubmittableItemIds()).isEmpty();
    assertThatThrownBy(() -> resubmit(sent,key(),products)).hasMessageContaining("进度已变化");
    verify(oa,times(4)).submit(any());
  }

  @Test void invalidReviewNeverFreezesCostsOrSendsToOa() {
    var before = read();
    var products = List.of(pick(items.getFirst(), 1), pick(items.getLast(), 6));
    for (String remark : Arrays.asList(null, "", " \t\r\n　\u00a0\ufeff", "审".repeat(201))) {
      assertThatThrownBy(() -> service.confirm(oaNo,month,before.fingerprint(),key(),products,remark, null, actor))
          .hasMessageContaining("评审意见");
    }
    assertThat(repository.latest(formId)).isNull();
    assertThat(read().canConfirm()).isTrue();
    verifyNoInteractions(oa);
  }

  @Test void oneReviewForThreeProductsIsPartOfTheIdempotentRequest() {
    household("新品");
    addLine();
    jdbc.update("UPDATE oa_form_item SET business_type='新品' WHERE oa_form_id=?", formId);
    var products = List.of(pick(items.get(0), 1), pick(items.get(1), 3), pick(items.get(2), 6));
    String before = read().fingerprint(), requestKey = key();
    String review = "成本已复核\n" + "好".repeat(193) + "✅";
    var first = service.confirm(oaNo,month,before,requestKey,products,"　" + review + "  ", null, actor);
    assertThat(first.status()).isEqualTo("SUBMITTED");
    assertThat(first.costs()).extracting(QuoteFinalSubmissionService.CostLine::validMonth).containsExactly(1,3,6);
    assertThat(service.confirm(oaNo,month,before,requestKey,products,review, null, actor).submissionId())
        .isEqualTo(first.submissionId());
    assertThatThrownBy(() -> service.confirm(oaNo,month,before,requestKey,products,"另一条意见", null, actor))
        .hasMessageContaining("同一提交编号");
    var captured = ArgumentCaptor.forClass(ObjectNode.class);
    verify(oa).submit(captured.capture());
    assertThat(captured.getValue().path("remark").asText()).isEqualTo(review);
    assertThat(captured.getValue().findValues("remark")).hasSize(1);
    var details = captured.getValue().at("/formData/dataDetails");
    assertThat(details).hasSize(9);
    for (int i = 0; i < 3; i++) {
      var validity = details.get(3*i+2);
      assertThat(validity.get("dataKey").asText()).isEqualTo("xpjgyxq");
      assertThat(validity.get("content").textValue()).isEqualTo(String.valueOf(i));
      assertThat(validity.get("matchByName").booleanValue()).isFalse();
    }
  }

  @Test void noDefaultAndNoMissingOrInvalidMonthsAcceptedEvenWhenInboundSuppliesOne() {
    jdbc.update("UPDATE oa_form_item SET valid_month='6' WHERE oa_form_id=?", formId);
    var state = read();
    assertThat(state.validityMonths()).containsExactly(1,3,6);
    assertThat(state.costs()).allMatch(c -> c.validMonth() == null);
    assertThatThrownBy(() -> service.confirm(oaNo,month,state.fingerprint(),key(),null,REVIEW, null, actor)).hasMessageContaining("请勾选");
    for (BigDecimal v : Arrays.asList(null, BigDecimal.ZERO, new BigDecimal("3.5"), BigDecimal.valueOf(12))) {
      var products = List.of(pick(items.getFirst(),3),new QuoteFinalSubmissionService.Selection(items.getLast(), v));
      assertThatThrownBy(() -> service.confirm(oaNo,month,state.fingerprint(),key(),products,REVIEW, null, actor)).hasMessageContaining("有效期");
    }
    var duplicate = Collections.nCopies(2,pick(items.getFirst(),1));
    assertThatThrownBy(() -> service.confirm(oaNo,month,state.fingerprint(),key(),duplicate,REVIEW, null, actor)).hasMessageContaining("重复");
    assertThat(repository.latest(formId)).isNull();
    verifyNoInteractions(oa);
  }

  private void divisions(String source) {
    jdbc.update("UPDATE oa_form SET source_business_division=? WHERE id=?", source,formId);
    when(quoters.active("COMMERCIAL")).thenReturn(Map.of(
        "电子产品事业部",new DivisionQuoters.Account(1,"俞俊毅","001001"),
        "商用部品事业部",new DivisionQuoters.Account(2,"郑舒淇","001002"),
        "商用四通阀事业部",new DivisionQuoters.Account(3,"胡颖岚","001003"),
        "板换事业部",new DivisionQuoters.Account(4,"叶淑威","001004")));
    when(oaContext.operatorEmployeeNo(2)).thenReturn("001002");
    when(oaContext.operatorEmployeeNo(3)).thenReturn("001003");
  }

  private void addLine() {
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,seq,material_no,business_type,business_unit_type) VALUES(?,7,'P7','批量品','COMMERCIAL')",formId);
    var id = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=? AND seq=7", Long.class,formId);
    items.add(id);
    var v = new QuoteCostRunVersion();
    v.setId(id*100);v.setVersionNo("V1");v.setFinalQuoteAmount(new BigDecimal("123.456700"));v.setSourceRevision("revision");
    versions.put(id,v);
  }
  private QuoteFinalSubmissionService.Status sendOne(int row, int validMonth) {
    return service.confirm(oaNo,month,read().fingerprint(),key(),List.of(pick(items.get(row),validMonth)),REVIEW, null, actor);
  }

  private void closePreviousMonth(int closed) {
    String previous = java.time.YearMonth.parse(month).minusMonths(1).toString();
    jdbc.update("UPDATE lp_quote_final_submission SET accounting_month=? WHERE oa_form_id=?", previous, formId);
    jdbc.update("INSERT INTO lp_quote_month_close(period_month,closed_by,closed_at) VALUES(?,'director',NOW())",previous);
    for (int i = 0; i < closed; i++) {
      long item = items.get(i);
      jdbc.update("""
          INSERT INTO lp_quote_cost_run_version(id,cost_run_no,oa_no,oa_form_item_id,product_code,pricing_month,
            result_period,status,total_cost,final_quote_amount,business_unit_type)
          VALUES(?,?,?,?,?,?,?,'SUCCESS',152.5034,152.5034,'COMMERCIAL')
          """, item*100, key(), oaNo, item, "P"+(i+1), previous, previous);
      jdbc.update("""
          INSERT INTO lp_quote_month_close_item(close_id,oa_form_item_id,cost_version_id,oa_no,line_no)
          SELECT id,?,?,?,? FROM lp_quote_month_close WHERE active_period_month=?
          """, item, item*100, oaNo, i+1, previous);
    }
    assertThat(read().repricing()).isNull();
    jdbc.update("""
        INSERT INTO lp_monthly_reprice_batch(reprice_no,pricing_month,price_as_of_time,business_unit_type,
          status,contract_version,go_live_month,result_revision,check_status,confirmed_at,confirmed_by,
          checked_revision,checked_at,check_result_json)
        VALUES(?,?,NOW(),'COMMERCIAL','CONFIRMED',1,?,1,'PASSED',NOW(),'director',1,NOW(),'{}')
        """, key(), month, previous);
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void partialCloseReopensTheWholeOrderAtCurrentCostsAndKeepsTheOriginalSender() {
    var first = items.getFirst();
    var old = sendOne(0, 3);
    String snapshot = repository.find(old.submissionId()).snapshotJson();
    assertThat(submittedProducts.handedOff(formId)).containsExactly(first);
    closePreviousMonth(1);
    var newVersion = versions.remove(first);
    assertThat(submittedProducts.handedOff(formId)).isEmpty();
    assertThat(read().readyProducts()).isEqualTo(1);
    assertThat(read().costs().getFirst().totalCost()).isNull();
    assertThatThrownBy(() -> resubmit(read(),key(),List.of(pick(first,1)))).hasMessageContaining("第 1 行尚无已完成的核算结果");
    newVersion.setId(9001L);
    newVersion.setFinalQuoteAmount(new BigDecimal("193.250000"));
    versions.put(first,newVersion);
    var original = actor;
    actor = new TechnicalDataActor(2L,"郑舒琪",Set.of("ingest:quote:cost-run:execute"));
    assertThatThrownBy(() -> sendOne(0,3)).hasMessageContaining("原报价员");
    var partial = sendOne(1,6);
    assertThat(partial.status()).isEqualTo("PARTIAL");
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getLast());
    actor = original;
    var review = read();
    assertThat(review.resubmittableItemIds()).containsOnly(first);
    clearInvocations(access);
    var next = resubmit(review,key(),List.of(pick(first,1)));
    assertThat(next.status()).isEqualTo("SUBMITTED");
    assertThat(next.costs().getFirst().costVersionId()).isEqualTo(9001L);
    assertThat(next.costs().getFirst().totalCost()).isEqualTo("193.250000");
    verify(access).requireCostPublication(formId,first);
    assertThat(repository.find(old.submissionId()).snapshotJson()).isEqualTo(snapshot);
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void partiallyCostedWithoutPreviousSubmissionStillNeedsCurrentCosts() {
    closePreviousMonth(1);
    versions.remove(items.getFirst());
    var initial = read();
    assertThat(initial.repricing().previousItemIds()).isEmpty();
    assertThat(initial.readyProducts()).isOne();
    assertThat(initial.resubmittableItemIds()).isEmpty();
    assertThatThrownBy(() -> sendOne(0, 3)).hasMessageContaining("第 1 行尚无已完成的核算结果");
    var result = sendOne(1, 3);
    assertThat(result.status()).isEqualTo("PARTIAL");
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getLast());
    verify(oa).submit(any());
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void completeCloseKeepsTheOldPartialProtected() {
    sendOne(0, 3);
    closePreviousMonth(2);
    assertThat(read().repricing()).isNull();
    assertThat(read().resubmittableItemIds()).isEmpty();
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getFirst());
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void revokedCloseAndChangedOaDocumentDoNotReopenPreviousRows() {
    sendOne(0,3);
    closePreviousMonth(1);
    assertThat(read().repricing()).isNotNull();
    jdbc.update("UPDATE lp_oa_quote_document SET source_version=2 WHERE oa_form_id=?",formId);
    assertThat(read().repricing()).isNull();
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getFirst());
    jdbc.update("UPDATE lp_oa_quote_document SET source_version=1 WHERE oa_form_id=?",formId);
    jdbc.update("UPDATE lp_quote_month_close SET revoked_at=NOW(),revoked_by='director',revoke_reason='test' WHERE active_period_month=?",
        java.time.YearMonth.parse(month).minusMonths(1).toString());
    assertThat(read().repricing()).isNull();
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getFirst());
  }

  @Test
  @org.springframework.transaction.annotation.Transactional
  void repricingRetainsOriginalMultiDivisionParticipantsAndRebuildsTheirCurrentProgress() {
    addLine();
    String names = "电子产品事业部、商用部品事业部、商用四通阀事业部";
    divisions(names);
    var original = actor;
    sendOne(0,3);
    actor = new TechnicalDataActor(2L,"郑舒淇",Set.of("*:*:*"));
    sendOne(1,3);
    actor = original;
    closePreviousMonth(2);
    var review = read();
    assertThat(review.nextQuoters()).containsExactly("郑舒淇","胡颖岚");
    when(quoters.active("COMMERCIAL")).thenReturn(Map.of(
        "电子产品事业部",new DivisionQuoters.Account(1,"俞俊毅","001001"),
        "商用部品事业部",new DivisionQuoters.Account(2,"郑舒淇","001002"),
        "商用四通阀事业部",new DivisionQuoters.Account(9,"新人员","009999")));
    assertThat(read().resubmittableItemIds()).isEmpty();
    divisions(names);
    assertThat(resubmit(read(),key(),List.of(pick(items.getFirst(),1))).status()).isEqualTo("PARTIAL");
    actor = new TechnicalDataActor(2L,"郑舒淇",Set.of("*:*:*"));
    assertThat(read().nextQuoters()).containsExactly("胡颖岚");
    assertThat(resubmit(read(),key(),List.of(pick(items.get(1),3))).status()).isEqualTo("PARTIAL");
    actor = new TechnicalDataActor(3L,"胡颖岚",Set.of("*:*:*"));
    assertThat(sendOne(2,6).status()).isEqualTo("SUBMITTED");
    verify(oa,times(5)).submit(any());
  }
  @Test void threeQuotersSendOnlyTheirRowsSkipUnreadyColleaguesAndFreezeOnSuccess() {
    addLine();
    divisions("电子产品事业部、商用部品事业部，商用四通阀事业部,电子产品事业部");
    var pending = versions.remove(items.get(1));
    var state = read();
    assertThat(state.multiDivision()).isTrue();
    assertThat(state.currentDivisions()).containsExactly("电子产品事业部");
    assertThat(state.nextQuoters()).containsExactly("郑舒淇","胡颖岚");
    assertThat(state.canConfirm()).isTrue();
    assertThatThrownBy(() -> sendOne(1,3)).hasMessageContaining("第 2 行尚无已完成的核算结果");
    assertThatThrownBy(() -> service.confirm(oaNo,month,state.fingerprint(),key(),null,REVIEW, null, actor)).hasMessageContaining("勾选");
    assertThatThrownBy(() -> send(state.fingerprint(),key())).hasMessageContaining("剩余产品");
    assertThatThrownBy(() -> service.confirm(oaNo,month,state.fingerprint(),key(),List.of(pick(-5,1)),REVIEW, null, actor)).hasMessageContaining("不属于");
    String idem = key();
    var first = service.confirm(oaNo,month,state.fingerprint(),idem,List.of(pick(items.getLast(),3)),REVIEW, null, actor);
    assertThat(first.status()).isEqualTo("PARTIAL");
    assertThat(first.canConfirm()).isFalse();
    assertThat(first.costs().getLast().validMonth()).isEqualTo(3);
    assertThat(first.costs().getFirst().validMonth()).isNull();
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getLast());
    assertThatThrownBy(() -> service.confirm(oaNo,month,state.fingerprint(),idem,List.of(pick(items.getLast(),1)),REVIEW, null, actor))
        .hasMessageContaining("同一提交编号");
    assertThatThrownBy(() -> sendOne(0,1)).hasMessageContaining("转交");
    versions.put(items.get(1),pending);
    versions.remove(items.getLast());
    actor = new TechnicalDataActor(3L,"胡颖岚",Set.of("*:*:*"));
    assertThat(read().nextQuoters()).containsExactly("郑舒淇");
    assertThatThrownBy(() -> sendOne(2,6)).hasMessageContaining("已提交");
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.REJECTED),receipt(OaWorkflowResult.Status.SUCCESS));
    assertThat(sendOne(1,6).status()).isEqualTo("REJECTED");
    assertThat(submittedProducts.handedOff(formId)).containsExactly(items.getLast());
    assertThat(sendOne(1,6).status()).isEqualTo("PARTIAL");
    actor = new TechnicalDataActor(2L,"郑舒淇",Set.of("*:*:*"));
    assertThat(read().nextQuoters()).isEmpty();
    var result = sendOne(0,1);
    assertThat(result.status()).isEqualTo("SUBMITTED");
    assertThat(result.costs()).extracting(QuoteFinalSubmissionService.CostLine::validMonth).containsExactly(1,6,3);
    assertThat(result.costs().getLast().totalCost()).isEqualTo("123.456700");
    var capture = ArgumentCaptor.forClass(ObjectNode.class);
    verify(oa,times(4)).submit(capture.capture());
    var calls = capture.getAllValues();
    assertThat(calls.getFirst().at("/formData/dataDetails/0/dataKey").asText()).isEqualTo("cbhsy");
    assertThat(calls.getFirst().at("/formData/dataDetails/0/dataOptions")).hasSize(2);
    assertThat(calls.getFirst().at("/formData/dataDetails/1/dataIndex").asInt()).isEqualTo(7);
    assertThat(calls.get(2).at("/formData/dataDetails/0/dataOptions")).hasSize(1);
    assertThat(calls.get(2).at("/formData/dataDetails/0/dataOptions/0/optionId").asText()).isEqualTo("001002");
    assertThat(calls.getLast().at("/formData/dataDetails")).hasSize(3);
    assertThat(calls.getLast().toString()).doesNotContain("cbhsy");
    repository.returned(result.submissionId(),1,"请重新核对");
    assertThat(submittedProducts.handedOff(formId)).isEmpty();
    assertThat(read().costs()).allMatch(c -> c.validMonth() == null);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void sc006PrimaryDivisionDoesNotReserveAllThreeProductsForOneQuoter(boolean electronicsFirst) {
    divisions("商用部品事业部");
    addLine();
    var electronics = new TechnicalDataActor(1L, "俞俊毅", Set.of("ingest:quote:cost-run:execute"));
    var parts = new TechnicalDataActor(2L, "郑舒琪", Set.of("ingest:quote:cost-run:execute"));
    var one = List.of(pick(items.getLast(), 6));
    var two = List.of(pick(items.getFirst(), 1), pick(items.get(1), 3));

    actor = electronicsFirst ? electronics : parts;
    var before = read();
    assertThat(before.canHandle()).isTrue();
    assertThat(before.personalSelection()).isTrue();
    assertThat(before.multiDivision()).isFalse();
    assertThat(before.nextQuoters()).isEmpty();
    var partial = service.confirm(oaNo, month, before.fingerprint(), key(), electronicsFirst ? one : two, REVIEW, null, actor);
    assertThat(partial.status()).isEqualTo("PARTIAL");
    assertThat(partial.canHandle()).isFalse();
    assertThatThrownBy(() -> sendOne(electronicsFirst ? 0 : 2, 3)).hasMessageContaining("本轮已提交");

    actor = electronicsFirst ? parts : electronics;
    var remaining = read();
    assertThat(remaining.canConfirm()).isTrue();
    assertThat(remaining.nextQuoters()).isEmpty();
    assertThatThrownBy(() -> sendOne(electronicsFirst ? 2 : 0, 1)).hasMessageContaining("已提交");
    var result = service.confirm(oaNo, month, remaining.fingerprint(), key(), electronicsFirst ? two : one, REVIEW, null, actor);
    assertThat(result.status()).isEqualTo("SUBMITTED");
    assertThat(result.costs()).extracting(QuoteFinalSubmissionService.CostLine::validMonth).containsExactly(1, 3, 6);
    assertThat(result.costs().getLast().submittedDivisions()).containsExactly("电子产品事业部");
    assertThat(result.costs().getFirst().submittedDivisions()).containsExactly("商用部品事业部");

    var calls = ArgumentCaptor.forClass(ObjectNode.class);
    verify(oa, times(2)).submit(calls.capture());
    for (var body : calls.getAllValues()) {
      assertThat(body.toString()).doesNotContain("cbhsy", "remainingProducts");
      var details = body.at("/formData/dataDetails");
      boolean electronicRow = body.path("userid").asText().equals("001001");
      assertThat(details).hasSize(electronicRow ? 3 : 6);
      assertThat(details.get(0).path("dataIndex").asInt()).isEqualTo(electronicRow ? 7 : 1);
      assertThat(details.get(2).path("dataKey").asText()).isEqualTo("cbyxqy1");
      assertThat(details.get(2).path("content").asText()).isEqualTo(electronicRow ? "6" : "1");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"FI-SC-005", "FI-SC-006"})
  void commercialHandoffUsesAllSelectedDivisionsWithoutChangingTheCostingDivision(String process) {
    process(process);
    divisions("电子产品事业部");
    jdbc.update("""
        INSERT INTO lp_oa_integration_message(source_system,environment,direction,request_id,interface_type,
          schema_version,occurred_at,raw_payload,payload_hash,allowed_business_units)
        VALUES('I07','TEST','INBOUND',?,'QUOTE_REQUEST',1,NOW(3),?,?,'COMMERCIAL')
        """,requestId,"{\"mainData\":{\"sybdx\":[\"商用部品事业部\",\"电子产品事业部\"]}}","f".repeat(64));
    jdbc.update("UPDATE lp_oa_quote_document SET latest_message_id=(SELECT id FROM lp_oa_integration_message WHERE request_id=?) WHERE oa_form_id=?",requestId,formId);
    assertThat(read().nextQuoters()).containsExactly("郑舒淇");
    assertThat(jdbc.queryForObject("SELECT source_business_division FROM oa_form WHERE id=?",String.class,formId)).isEqualTo("电子产品事业部");
    var first = new QuoteFinalSubmissionService.Selection(items.getFirst(),
        "FI-SC-005".equals(process) ? null : BigDecimal.valueOf(3));
    assertThat(service.confirm(oaNo, month, read().fingerprint(), key(), List.of(first), REVIEW, null, actor).status())
        .isEqualTo("PARTIAL");
  }

  private void process(String process) {
    jdbc.update("UPDATE oa_form SET process_code=? WHERE id=?",process,formId);
    when(oaContext.document(formId)).thenReturn(new TechnicalDataOaContext.Document(formId,requestId,process,
        new OaPeer("I07","TEST",Set.of("COMMERCIAL")),null));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"FI-SC-005","FI-SC-020"})
  void evenWholeOrdersRequireTheirOwnQuoterAndExcludeAdmin(String process) {
    process(process);
    var allowed = read();
    assertThat(allowed.canHandle()).isTrue();
    assertThat(allowed.canConfirm()).isTrue();
    for (var viewer : List.of(new TechnicalDataActor(1L,"管理员",Set.of("*:*:*","ROLE_admin"),null,"admin"),
        new TechnicalDataActor(2L,"其他事业部",Set.of("*:*:*")))) {
      actor = viewer;
      var view = read();
      assertThat(view.readyProducts()).isEqualTo(2);
      assertThat(view.canHandle()).isFalse();
      assertThat(view.canConfirm()).isFalse();
      assertThatThrownBy(() -> send(allowed.fingerprint(),key())).hasMessageContaining("事业部");
    }
    assertThat(repository.latest(formId)).isNull();
    verifyNoInteractions(oa);
  }

  @Test void assignedQuoterCanActBeforeCostIsReadyAndDivisionChangeCancelsAuthority() {
    process("FI-SC-005");
    versions.remove(items.getLast());
    var state = read();
    assertThat(state.canHandle()).isTrue();
    assertThat(state.canConfirm()).isFalse();
    divisions("商用四通阀事业部");
    assertThat(read().canHandle()).isFalse();
    actor = new TechnicalDataActor(3L,"胡颖岚",Set.of("*:*:*"));
    assertThat(read().canHandle()).isTrue();
    assertThat(read().multiDivision()).isFalse();
    verifyNoInteractions(oa);
  }

  @Test void plateDirectUsesThePlateAccountAndHouseholdSkipsPlateEvenForLegacyNames() {
    divisions("板换事业部-直销产品");
    assertThat(read().canHandle()).isFalse();
    actor = new TechnicalDataActor(4L,"叶淑威",Set.of("*:*:*"));
    when(oaContext.operatorEmployeeNo(4)).thenReturn("001004");
    assertThat(read().canHandle()).isTrue();
    assertThat(read().personalSelection()).isFalse();
    assertThatThrownBy(() -> sendOne(0, 3)).hasMessageContaining("剩余产品");
    divisions("商用部品事业部 板换事业部 电子产品事业部 成本核算员 俞俊毅 郑舒琪 胡颖岚");
    jdbc.update("UPDATE oa_form SET process_code='FI-SR-005' WHERE id=?",formId);
    assertThat(read().canHandle()).isFalse();
    actor = new TechnicalDataActor(3L,"胡颖岚",Set.of("*:*:*"));
    assertThat(read().canHandle()).isFalse();
    actor = new TechnicalDataActor(2L,"郑舒琪",Set.of("*:*:*"));
    assertThat(read().canHandle()).isTrue();
    divisions(null);
    assertThatThrownBy(() -> send(read().fingerprint(),key())).hasMessageContaining("缺少事业部");
    verifyNoInteractions(oa);
  }

  @Test void unknownDivisionAndWrongActorDoNotHideTheSavedAmountsOrSend() {
    divisions("电子产品事业部、未配置事业部");
    assertThat(read().costs().getFirst().totalCost()).isEqualTo("152.503400");
    assertThatThrownBy(() -> sendOne(0,3)).hasMessageContaining("未配置事业部");
    jdbc.update("UPDATE oa_form SET source_business_division='商用部品事业部、商用四通阀事业部' WHERE id=?", formId);
    assertThatThrownBy(() -> sendOne(0,3)).hasMessageContaining("本单没有");
    verifyNoInteractions(oa);
  }

  @Test void plateRemainsWholeEvenWithMultipleDivisions() {
    String process = "FI-SC-020";
    jdbc.update("UPDATE oa_form SET process_code=?,source_business_division='电子产品事业部、未配置事业部' WHERE id=?",process,formId);
    when(oaContext.document(formId)).thenReturn(new TechnicalDataOaContext.Document(formId,requestId,process,
        new OaPeer("I07","TEST",Set.of("COMMERCIAL")),null));
    var before=read();
    assertThat(before.multiDivision()).isFalse();
    assertThatThrownBy(() -> sendOne(0,3)).hasMessageContaining("剩余产品");
    assertThat(send(before.fingerprint(),key()).status()).isEqualTo("SUBMITTED");
    var captured=ArgumentCaptor.forClass(ObjectNode.class);verify(oa).submit(captured.capture());
    assertThat(captured.getValue().toString()).doesNotContain("cbhsy");
    verify(quoters,atLeastOnce()).active("COMMERCIAL");
  }


  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"衍生品","新品","批量品"})
  void householdSingleDivisionOnlyAllowsItsOwnQuoterToSubmit(String kind) {
    household(kind);
    var owner = actor;
    var preview = read();
    assertThat(preview.canConfirm()).isTrue();
    assertThat(preview.currentDivisions()).containsExactly("电子产品事业部");
    for (long userId : List.of(2L, 3L)) {
      actor = new TechnicalDataActor(userId, "其他事业部报价员", Set.of("ingest:quote:cost-run:execute"));
      var view = read();
      assertThat(view.canHandle()).isFalse();
      assertThat(view.canConfirm()).isFalse();
      assertThat(view.currentDivisions()).isEmpty();
      assertThat(view.costs()).isEqualTo(preview.costs());
      assertThatThrownBy(() -> send(preview.fingerprint(), key())).hasMessageContaining("本单所属事业部");
    }
    assertThat(repository.latest(formId)).isNull();
    verifyNoInteractions(oa);
    actor = owner;
    assertThat(send(preview.fingerprint(), key()).status()).isEqualTo("SUBMITTED");
  }

  @Test void householdUsesOnlyListedDivisionsForSelectionAndSubmissionSnapshot() {
    household("新品");
    divisions("商用部品事业部、电子产品事业部、商用部品事业部");
    var owner = actor;
    when(quoters.active("COMMERCIAL")).thenReturn(Map.of(
        "电子产品事业部", new DivisionQuoters.Account(1,"电子","001001"),
        "其他事业部", new DivisionQuoters.Account(1,"电子","001001"),
        "商用部品事业部", new DivisionQuoters.Account(2,"部品","001002"),
        "商用四通阀事业部", new DivisionQuoters.Account(3,"四通阀","001003")));
    var first = sendOne(0, 1);
    assertThat(first.costs().getFirst().submittedDivisions()).containsExactly("电子产品事业部");
    actor = new TechnicalDataActor(3L,"四通阀",Set.of("*:*:*"));
    assertThat(read().canHandle()).isFalse();
    assertThatThrownBy(() -> sendOne(1,3)).hasMessageContaining("本单所属事业部");
    actor = new TechnicalDataActor(2L,"部品",Set.of("*:*:*"));
    assertThat(sendOne(1,3).status()).isEqualTo("SUBMITTED");
    actor = owner;
    assertThat(read().resubmittableItemIds()).containsOnly(items.getFirst());
    verify(oa,times(2)).submit(any());
  }

  @Test void householdRechecksDivisionAfterPreviewAndBeforeResubmission() {
    household("衍生品");
    var before = read();
    divisions("商用部品事业部");
    assertThatThrownBy(() -> send(before.fingerprint(), key())).hasMessageContaining("本单所属事业部");
    assertThat(repository.latest(formId)).isNull();
    divisions("电子产品事业部");
    var sent = sendOne(0, 1);
    divisions("商用部品事业部");
    var view = read();
    assertThat(view.canHandle()).isFalse();
    assertThat(view.resubmittableItemIds()).isEmpty();
    assertThat(view.costs()).isEqualTo(sent.costs());
    assertThatThrownBy(() -> resubmit(sent,key(),List.of(pick(items.getFirst(),3))))
        .hasMessageContaining("本单所属事业部");
    assertThat(repository.latest(formId).id()).isEqualTo(sent.submissionId());
    assertThat(submittedProducts.handedOff(formId)).containsOnly(items.getFirst());
    verify(oa).submit(any());
  }

  @Test void householdFourOfTenSubmitOnceWithoutWaitingForTheOtherSix() {
    household("批量品");
    divisions("电子产品事业部、商用部品事业部");
    for (int row=3; row<=10; row++) {
      jdbc.update("INSERT INTO oa_form_item(oa_form_id,seq,material_no,business_type,business_unit_type) VALUES(?,?,?,'批量品','COMMERCIAL')",
          formId,row,"H"+row);
      var id=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=? AND seq=?",Long.class,formId,row);
      items.add(id);
      if (row<=4) versions.put(id, versions.get(items.getFirst()));
    }
    doThrow(new IllegalArgumentException("第 10 行待补录")).when(access).requireCostPublication(formId);
    doThrow(new IllegalArgumentException("非原技术分派人")).when(access).requireOaHandling(formId);
    var first = read();
    assertThat(first.readyProducts()).isEqualTo(4);
    assertThat(first.canHandle()).isTrue();
    assertThat(first.canConfirm()).isTrue();
    assertThat(first.nextQuoters()).isEmpty();
    assertThatThrownBy(() -> sendOne(4,3)).hasMessageContaining("第 5 行尚无已完成的核算结果");
    assertThatThrownBy(() -> service.confirm(oaNo,month,first.fingerprint(),key(),List.of(),REVIEW, null, actor))
        .hasMessageContaining("勾选");
    var four = items.subList(0,4).stream().map(id -> pick(id,3)).toList();
    var sent = service.confirm(oaNo,month,first.fingerprint(),key(),four,REVIEW, null, actor);
    assertThat(sent.status()).isEqualTo("PARTIAL");
    assertThat(sent.canHandle()).isFalse();
    assertThat(submittedProducts.handedOff(formId)).containsExactlyInAnyOrderElementsOf(items.subList(0,4));
    assertThatThrownBy(() -> sendOne(4,3)).hasMessageContaining("已提交");
    actor = new TechnicalDataActor(2L,"其他报价员",Set.of("*:*:*"));
    assertThat(read().canHandle()).isTrue();
    assertThat(read().canConfirm()).isFalse();
    for (var id : items.subList(4,10)) versions.put(id,versions.get(items.getFirst()));
    versions.remove(items.getFirst());
    assertThatThrownBy(() -> sendOne(0,6)).hasMessageContaining("已提交");
    var six = items.subList(4,10).stream().map(id -> pick(id,6)).toList();
    var second = service.confirm(oaNo,month,read().fingerprint(),key(),six,REVIEW, null, actor);
    assertThat(second.status()).isEqualTo("SUBMITTED");
    assertThat(second.costs()).extracting(QuoteFinalSubmissionService.CostLine::validMonth)
        .containsExactly(3,3,3,3,6,6,6,6,6,6);
    var calls = ArgumentCaptor.forClass(ObjectNode.class);
    verify(oa,times(2)).submit(calls.capture());
    var bodies = calls.getAllValues();
    assertThat(bodies.getFirst().at("/formData/dataDetails")).hasSize(12);
    assertThat(bodies.getLast().at("/formData/dataDetails")).hasSize(18);
    assertThat(bodies.getFirst().get("userid").asText()).isEqualTo("001001");
    assertThat(bodies.getLast().get("userid").asText()).isEqualTo("001002");
    assertThat(bodies.toString()).doesNotContain("cbhsy","remainingProducts");
    repository.returned(second.submissionId(),1,"按新轮次核对");
    actor = new TechnicalDataActor(1L,"报价员",Set.of("*:*:*"));
    assertThat(read().canHandle()).isTrue();
    assertThat(read().costs()).noneMatch(QuoteFinalSubmissionService.CostLine::submitted);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"FI-SR-005","FI-SC-006"})
  void personalSubmissionChecksOnlySelectedTasksAndExcludesAdminPlateAndUnmappedStaff(String process) {
    if ("FI-SR-005".equals(process)) {
      household("新品");
      divisions("电子产品事业部、商用部品事业部、商用四通阀事业部");
    }
    doThrow(new IllegalArgumentException("其他人分派的技术任务")).when(access).requireOaHandling(formId);
    doThrow(new IllegalArgumentException("已退回待修改")).when(access).requireCostPublication(formId,items.getLast());
    var before = read();
    for (var viewer : List.of(new TechnicalDataActor(1L,"管理员",Set.of("*:*:*","ROLE_admin")),
        new TechnicalDataActor(4L,"板换",Set.of("*:*:*")),new TechnicalDataActor(12L,"未配置",Set.of("*:*:*")))) {
      actor=viewer;
      assertThat(read().canHandle()).isFalse();
      assertThatThrownBy(() -> send(before.fingerprint(),key())).isInstanceOf(IllegalArgumentException.class);
    }
    actor=new TechnicalDataActor(3L,"报价员",Set.of("*:*:*"));
    assertThatThrownBy(() -> sendOne(1,6)).hasMessageContaining("已退回");
    assertThat(repository.latest(formId)).isNull();
    verifyNoInteractions(oa);
    assertThat(sendOne(0,1).status()).isEqualTo("PARTIAL");
    actor=new TechnicalDataActor(2L,"报价员",Set.of("*:*:*"));
    assertThatThrownBy(() -> sendOne(1,1)).hasMessageContaining("已退回");
    assertThat(submittedProducts.handedOff(formId)).containsOnly(items.getFirst());
  }

  @Test void householdRejectionAndReassignmentDoNotUnfreezeOrRepeatAnotherPersonsRows() {
    household("衍生品");
    divisions("电子产品事业部、商用部品事业部");
    addLine();
    jdbc.update("UPDATE oa_form_item SET business_type='衍生品' WHERE oa_form_id=?",formId);
    assertThat(sendOne(0,1).status()).isEqualTo("PARTIAL");
    actor = new TechnicalDataActor(2L,"第二人",Set.of("*:*:*"));
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.REJECTED),receipt(OaWorkflowResult.Status.SUCCESS));
    assertThat(sendOne(1,3).status()).isEqualTo("REJECTED");
    assertThat(read().canHandle()).isTrue();
    assertThat(sendOne(1,6).status()).isEqualTo("PARTIAL");
    actor = new TechnicalDataActor(1L,"第一人",Set.of("*:*:*"));
    when(quoters.active("COMMERCIAL")).thenReturn(Map.of("另一个事业部",new DivisionQuoters.Account(1,"第一人","001001")));
    assertThat(read().canHandle()).isFalse();
    assertThat(read().resubmittableItemIds()).isEmpty();
    assertThatThrownBy(() -> sendOne(2,1)).hasMessageContaining("本单所属事业部");
    assertThat(submittedProducts.handedOff(formId)).containsExactlyInAnyOrder(items.get(0),items.get(1));
    verify(oa,times(3)).submit(any());
  }

  @Test void sc005DoesNotRequireValidityButCanHandOffToAnotherDivision() {
    divisions("电子产品事业部、商用四通阀事业部");
    jdbc.update("UPDATE oa_form SET process_code='FI-SC-005' WHERE id=?",formId);
    when(oaContext.document(formId)).thenReturn(new TechnicalDataOaContext.Document(formId,requestId,"FI-SC-005",
        new OaPeer("I07","TEST",Set.of("COMMERCIAL")),null));
    assertThat(read().validityMonths()).isEmpty();
    var selected = new QuoteFinalSubmissionService.Selection(items.getFirst(),null);
    var result = service.confirm(oaNo,month,read().fingerprint(),key(),List.of(selected),REVIEW, null, actor);
    assertThat(result.status()).isEqualTo("PARTIAL");
    var captured=ArgumentCaptor.forClass(ObjectNode.class); verify(oa).submit(captured.capture());
    assertThat(captured.getValue().toString()).contains("cbhsy","001003").doesNotContain("cbyxq","xpjgyxq");
  }

  @Test void wholeQuoteUsesDisplayedCostsAndOriginalIdsAndRepeatDoesNotSend() {
    var before=read();assertThat(before.canConfirm()).isTrue();assertThat(before.readyProducts()).isEqualTo(2);
    String key=key();var result=send(before.fingerprint(),key);assertThat(result.status()).isEqualTo("SUBMITTED");
    assertThat(result.costs()).usingRecursiveComparison().ignoringFields("validMonth","submittedDivisions").isEqualTo(before.costs());send(before.fingerprint(),key);send(before.fingerprint(),key());
    var body=ArgumentCaptor.forClass(ObjectNode.class);verify(oa,times(1)).submit(body.capture());
    assertThat(body.getValue().path("requestId").asText()).isEqualTo(requestId);
    assertThat(body.getValue().path("userid").asText()).isEqualTo("001001");
    assertThat(body.getValue().at("/formData/dataDetails/0/content").asText()).isEqualTo("152.503400");
    assertThat(body.getValue().at("/formData/dataDetails/0/subFormId").asText()).isEqualTo("1317497487388790985");
    assertThat(body.getValue().at("/formData/dataDetails/1/subFormId").asText()).isEqualTo("1317497487388790985");
    assertThat(body.getValue().at("/formData/dataDetails/0/dataIndex").asInt()).isEqualTo(1);
    assertThat(body.getValue().at("/formData/dataDetails/3/dataIndex").asInt()).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_final_submission WHERE oa_form_id=?",Integer.class,formId)).isEqualTo(1);
  }
  @Test void incompleteWholeQuoteStillShowsSuccessfulProductButCannotSubmit() {
    process("FI-SC-020");
    versions.remove(items.get(1));var state=read();assertThat(state.readyProducts()).isEqualTo(1);assertThat(state.costs()).hasSize(2);assertThat(state.canConfirm()).isFalse();
    assertThatThrownBy(()->send(state.fingerprint(),key())).hasMessageContaining("第 2 行尚无已完成的核算结果");verifyNoInteractions(oa);
  }
  @Test void sendsFrozenFinalCostsIncludingPositiveAndNegativeMaterialDifferences() {
    var first = versions.get(items.getFirst());
    first.setCuMaterialAdjustment(new BigDecimal("139.65634237"));
    first.setFinalQuoteAmount(new BigDecimal("292.15974237"));
    var second = versions.get(items.getLast());
    second.setCuMaterialAdjustment(new BigDecimal("-0.92920427"));
    second.setFinalQuoteAmount(new BigDecimal("151.57419573"));
    var ready = read();
    assertThat(ready.costs()).extracting(QuoteFinalSubmissionService.CostLine::totalCost)
        .containsExactly("292.15974237", "151.57419573");
    var submitted = send(ready.fingerprint(), key());
    var body = ArgumentCaptor.forClass(ObjectNode.class);
    verify(oa).submit(body.capture());
    assertThat(body.getValue().at("/formData/dataDetails/0/content").asText()).isEqualTo("292.15974237");
    assertThat(body.getValue().at("/formData/dataDetails/3/content").asText()).isEqualTo("151.57419573");
    first.setFinalQuoteAmount(new BigDecimal("999"));
    assertThat(read().costs()).isEqualTo(submitted.costs());
  }
  @Test void missingFinalCostCannotSubmitTheFinancialBaseAsAFallback() {
    versions.get(items.getFirst()).setFinalQuoteAmount(null);
    var state = read();
    assertThat(state.canConfirm()).isTrue();
    assertThat(state.costs().getFirst().message()).contains("最终成本缺失");
    assertThatThrownBy(() -> send(state.fingerprint(), key())).hasMessageContaining("第 1 行最终成本缺失或为负数");
    verifyNoInteractions(oa);
    assertThat(sendOne(1, 3).status()).isEqualTo("PARTIAL");
  }
  @Test void negativeFinalCostCannotBeSubmitted() {
    versions.get(items.getFirst()).setFinalQuoteAmount(new BigDecimal("-0.01"));
    assertThat(read().costs().getFirst().message()).contains("为负数");
    assertThatThrownBy(() -> sendOne(0, 3)).hasMessageContaining("第 1 行最终成本缺失或为负数");
    verifyNoInteractions(oa);
    assertThat(sendOne(1, 3).status()).isEqualTo("PARTIAL");
  }
  @Test void changedCostOrPositionIsRejectedBeforeSending() {
    var before=read();versions.get(items.getFirst()).setFinalQuoteAmount(new BigDecimal("100"));
    assertThatThrownBy(()->send(before.fingerprint(),key())).hasMessageContaining("已变化");verifyNoInteractions(oa);
  }
  @Test void changedPricesAndRatesDoNotBlockSavedCostsOrSubmission() {
    when(contexts.resolveRevision(any())).thenThrow(new IllegalStateException("价格费率已变化"));
    when(contexts.resolveRevisions(anyList())).thenThrow(new IllegalStateException("价格费率已变化"));
    var ready = read();
    assertThat(ready.canConfirm()).isTrue();
    assertThat(send(ready.fingerprint(), key()).status()).isEqualTo("SUBMITTED");
    verify(contexts, never()).resolveRevision(any());
    verify(contexts, never()).resolveRevisions(anyList());
    verify(successes, never()).find(any());
    verify(oa).submit(any());
  }
  @Test void regenerationReplacesOnlyTheNextSubmissionAndPreservesTheOldVersion() {
    var before = read();
    var original = versions.get(items.getFirst());
    var latest = new QuoteCostRunVersion();
    latest.setId(original.getId() + 1); latest.setVersionNo("V2");
    latest.setFinalQuoteAmount(new BigDecimal("32.93162700")); latest.setSourceRevision("new-rates");
    versions.put(items.getFirst(), latest);
    assertThatThrownBy(() -> send(before.fingerprint(), key())).hasMessageContaining("已变化");
    verifyNoInteractions(oa);
    var regenerated = read();
    assertThat(regenerated.canConfirm()).isTrue();
    assertThat(regenerated.costs().getFirst().costVersionId()).isEqualTo(latest.getId());
    assertThat(regenerated.costs().getFirst().totalCost()).isEqualTo("32.93162700");
    assertThat(send(regenerated.fingerprint(), key()).status()).isEqualTo("SUBMITTED");
    assertThat(original.getFinalQuoteAmount()).isEqualByComparingTo("152.503400");
    var body = ArgumentCaptor.forClass(ObjectNode.class); verify(oa).submit(body.capture());
    assertThat(body.getValue().at("/formData/dataDetails/0/content").asText()).isEqualTo("32.93162700");
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "FI-SC-005,新品,zcbbhyf,hyfzcbbhs,1315730937451335132",
      "FI-SC-006,批量品,zcb1bhs,zcbbhs,1317497487388790985",
      "FI-SC-020,批量品,bhysfzcbbhs,hysfzcbbhs,1315726685492431674",
      "FI-SR-005,新品,zcbbhs,hysfzcbbhs,1328371833677696778",
      "FI-SR-005,衍生品,cb1,zcbbhs,1328371833677696778",
      "FI-SR-005,批量品,cb1,zcbbhs,1328371833677696777"})
  void finalWritebackAddsEachOriginalRowsFreightOnce(String process, String businessType,
      String without, String with, String tableId) {
    jdbc.update("UPDATE oa_form SET process_code=? WHERE id=?", process, formId);
    jdbc.update("UPDATE oa_form_item SET business_type=? WHERE oa_form_id=?", businessType, formId);
    when(oaContext.document(formId)).thenReturn(new TechnicalDataOaContext.Document(formId,requestId,process,
        new OaPeer("I07","TEST",Set.of("COMMERCIAL")),null));
    jdbc.update("UPDATE oa_form_item SET shipping_fee=1.2345,seq=7 WHERE id=?", items.getFirst());
    jdbc.update("UPDATE oa_form_item SET shipping_fee=2.500000,seq=3 WHERE id=?", items.getLast());
    versions.get(items.getFirst()).setFinalQuoteAmount(new BigDecimal("292.15974237"));
    versions.get(items.getLast()).setFinalQuoteAmount(new BigDecimal("151.57419573"));
    var before = read();
    var submitted = send(before.fingerprint(), key());
    assertThat(submitted.status()).isEqualTo("SUBMITTED");
    var captured = ArgumentCaptor.forClass(ObjectNode.class); verify(oa).submit(captured.capture());
    var details = captured.getValue().at("/formData/dataDetails");
    assertThat(details.size()).isEqualTo("FI-SC-005".equals(process) ? 4 : 6);
    details.forEach(field -> assertThat(field.path("subFormId").asText()).isEqualTo(tableId));
    assertThat(submitted.costs()).allSatisfy(cost -> assertThat(cost.businessType()).isEqualTo(businessType));
    var actual = new HashMap<String, String>();
    details.forEach(field -> actual.put(field.path("dataIndex").asText()+":"+field.path("dataKey").asText(), field.path("content").asText()));
    if (!"FI-SC-005".equals(process)) {
      String key = switch (process) {
        case "FI-SC-006" -> "cbyxqy1";
        case "FI-SC-020" -> "cbyxq1";
        default -> "批量品".equals(businessType) ? "cbyxq" : "xpjgyxq";
      };
      boolean household = "FI-SR-005".equals(process);
      assertThat(actual.remove("7:"+key)).isEqualTo(household ? "1" : "3");
      assertThat(actual.remove("3:"+key)).isEqualTo(household ? "2" : "6");
      assertThat(details.get(2).get("matchByName").booleanValue()).isEqualTo(!household);
    }
    assertThat(actual).containsExactlyInAnyOrderEntriesOf(Map.of(
        "7:"+without, "292.15974237", "7:"+with, "293.39424237",
        "3:"+without, "151.57419573", "3:"+with, "154.07419573"));
    jdbc.update("UPDATE oa_form_item SET shipping_fee=999 WHERE oa_form_id=?", formId);
    assertThat(read().costs()).isEqualTo(submitted.costs());
    send(before.fingerprint(), key()); verify(oa, times(1)).submit(any());
  }

  @Test void householdBusinessTypeChangeInvalidatesPreviewBeforeFreezingOrSending() {
    household("新品");
    var before = read();
    assertThat(before.canConfirm()).isTrue();
    jdbc.update("UPDATE oa_form_item SET business_type='批量品' WHERE oa_form_id=?", formId);
    assertThatThrownBy(() -> send(before.fingerprint(), key())).hasMessageContaining("已变化");
    assertThat(repository.latest(formId)).isNull();
    verifyNoInteractions(oa);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.NullSource
  @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "批量品"})
  void householdInvalidOrMixedTypesCannotFreezeOrSend(String secondType) {
    household("新品");
    jdbc.update("UPDATE oa_form_item SET business_type=? WHERE id=?", secondType, items.getLast());
    var state = read();
    assertThat(state.canConfirm()).isFalse();
    assertThat(state.error()).contains("业务类型");
    assertThatThrownBy(() -> send(state.fingerprint(), key())).hasMessageContaining("业务类型");
    assertThat(repository.latest(formId)).isNull();
    verifyNoInteractions(oa);
  }

  private void household(String businessType) {
    jdbc.update("UPDATE oa_form SET process_code='FI-SR-005' WHERE id=?", formId);
    jdbc.update("UPDATE oa_form_item SET business_type=? WHERE oa_form_id=?", businessType, formId);
    when(oaContext.document(formId)).thenReturn(new TechnicalDataOaContext.Document(formId, requestId,
        "FI-SR-005", new OaPeer("I07", "TEST", Set.of("COMMERCIAL")), null));
  }

  @Test void changedFreightInvalidatesTheConfirmedPreviewBeforeSending() {
    jdbc.update("UPDATE oa_form_item SET shipping_fee=1 WHERE oa_form_id=?", formId);
    var before = read();
    jdbc.update("UPDATE oa_form_item SET shipping_fee=2 WHERE id=?", items.getFirst());
    assertThat(read().fingerprint()).isNotEqualTo(before.fingerprint());
    assertThatThrownBy(() -> send(before.fingerprint(), key())).hasMessageContaining("已变化");
    verifyNoInteractions(oa);
  }

  @Test void negativeFreightBlocksTheProductBeforeAnySubmissionIsFrozen() {
    jdbc.update("UPDATE oa_form_item SET shipping_fee=-1 WHERE id=?", items.getFirst());
    var state = read();
    assertThat(state.canConfirm()).isTrue();
    assertThat(state.costs().getFirst().message()).contains("运费不能为负数");
    assertThatThrownBy(() -> send(state.fingerprint(), key())).hasMessageContaining("第 1 行产品运费不能为负数");
    assertThat(repository.latest(formId)).isNull(); verifyNoInteractions(oa);
    assertThat(sendOne(1, 3).status()).isEqualTo("PARTIAL");
  }

  @Test void historicalSubmissionWithoutFreightKeepsItsOriginalSnapshot() throws Exception {
    var submitted = send(read().fingerprint(), key());
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var rows = json.readTree(repository.find(submitted.submissionId()).snapshotJson());
    rows.forEach(row -> ((ObjectNode) row).remove("shippingFee"));
    jdbc.update("UPDATE lp_quote_final_submission SET cost_snapshot_json=? WHERE id=?", json.writeValueAsString(rows), submitted.submissionId());
    jdbc.update("UPDATE oa_form_item SET shipping_fee=999 WHERE oa_form_id=?", formId);
    assertThat(read().costs()).allSatisfy(row -> assertThat(row.shippingFee()).isNull());
    assertThat(repository.find(submitted.submissionId()).snapshotJson()).doesNotContain("shippingFee");
    verify(oa, times(1)).submit(any());
  }
  @Test void sourceRowChangeAfterReadIsRejected() {
    var before=read();jdbc.update("UPDATE lp_oa_form_item_extra_field SET field_value='999' WHERE oa_form_item_id=? AND field_code='OA_ROW_ID'",items.getFirst());
    assertThatThrownBy(()->send(before.fingerprint(),key())).hasMessageContaining("已变化");verifyNoInteractions(oa);
  }
  @Test void missingEmployeeCannotSubmitButSourceRowIdDoesNotDetermineTableId() {
    when(oaContext.operatorEmployeeNo(1)).thenThrow(new IllegalArgumentException("当前账号未维护工号"));
    assertThat(read().canConfirm()).isFalse();
    assertThatThrownBy(()->send(read().fingerprint(),key())).hasMessageContaining("工号");
    verifyNoInteractions(oa);
    doReturn("001001").when(oaContext).operatorEmployeeNo(1);
    jdbc.update("UPDATE lp_oa_form_item_extra_field SET field_value='ROW-X' WHERE oa_form_item_id=?",items.getFirst());
    var state=read();assertThat(state.canConfirm()).isTrue();
    assertThat(send(state.fingerprint(),key()).status()).isEqualTo("SUBMITTED");
    var body=ArgumentCaptor.forClass(ObjectNode.class);verify(oa).submit(body.capture());
    assertThat(body.getValue().at("/formData/dataDetails/0/subFormId").asText()).isEqualTo("1317497487388790985");
  }
  @Test void missingConfiguredTableBlocksBeforeFreezingOrSending() {
    String previous=workflowProperties.getFinalCostSubFormIds().remove("FI-SC-006");
    try {
      var state=read();assertThat(state.canConfirm()).isFalse();assertThat(state.error()).contains("subFormId");
      assertThatThrownBy(()->send(state.fingerprint(),key())).hasMessageContaining("subFormId");
      assertThat(repository.latest(formId)).isNull();verifyNoInteractions(oa);
    } finally {workflowProperties.getFinalCostSubFormIds().put("FI-SC-006",previous);}
  }
  @Test void timeoutIsUnknownAndNeitherRefreshNorNewRequestResends() {
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.UNKNOWN));var before=read();
    assertThat(send(before.fingerprint(),key()).status()).isEqualTo("UNKNOWN");assertThat(read().canConfirm()).isFalse();
    send(before.fingerprint(),key());verify(oa,times(1)).submit(any());
  }
  @Test void rejectionRequiresNewExplicitRequestAndDoesNotHideSavedAmounts() {
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.REJECTED));var before=read();String request=key();
    assertThat(send(before.fingerprint(),request).status()).isEqualTo("REJECTED");send(before.fingerprint(),request);verify(oa,times(1)).submit(any());
    when(oa.submit(any())).thenReturn(receipt(OaWorkflowResult.Status.SUCCESS));assertThat(send(before.fingerprint(),key()).status()).isEqualTo("SUBMITTED");verify(oa,times(2)).submit(any());
  }
  @Test void doubleClickConcurrentRequestsOnlySendOnce() throws Exception {
    var ready=read();var entered=new CountDownLatch(1);var release=new CountDownLatch(1);var secondStarted=new CountDownLatch(1);
    when(oa.submit(any())).thenAnswer(call->{entered.countDown();assertThat(release.await(10,TimeUnit.SECONDS)).isTrue();return receipt(OaWorkflowResult.Status.SUCCESS);});
    try(var pool=Executors.newVirtualThreadPerTaskExecutor()) {
      var first=pool.submit(()->{identity();try{return send(ready.fingerprint(),key());}finally{clear();}});
      try {
        assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
        var second=pool.submit(()->{identity();secondStarted.countDown();try{return send(ready.fingerprint(),key());}finally{clear();}});
        assertThat(secondStarted.await(10,TimeUnit.SECONDS)).isTrue();
        release.countDown();
        var submitted=first.get(10,TimeUnit.SECONDS);
        var repeated=second.get(10,TimeUnit.SECONDS);
        assertThat(submitted.status()).isEqualTo("SUBMITTED");
        assertThat(repeated.submissionId()).isEqualTo(submitted.submissionId());
        assertThat(repeated.status()).isIn("PENDING", "SUBMITTED");
      } finally {release.countDown();}
    }
    verify(oa,times(1)).submit(any());
  }
  @Test void returnedQuoteCanResubmitSavedCostsWithoutRecalculation() {
    var first=send(read().fingerprint(),key());
    String frozen=repository.find(first.submissionId()).snapshotJson();
    repository.returned(first.submissionId(),1,"成本结果没有回写成功");
    jdbc.update("UPDATE oa_form_item SET calc_status='待核算' WHERE oa_form_id=?",formId);
    var ready=read();
    assertThat(ready.canConfirm()).isTrue();
    assertThat(ready.readyProducts()).isEqualTo(2);
    assertThat(ready.costs()).usingRecursiveComparison().ignoringFields("validMonth","submittedDivisions").isEqualTo(first.costs());
    assertThat(ready.costs()).allMatch(c -> c.validMonth() == null);
    String request=key();
    var second=send(ready.fingerprint(),request);
    assertThat(second.status()).isEqualTo("SUBMITTED");
    assertThat(second.submissionId()).isNotEqualTo(first.submissionId());
    assertThat(repository.find(second.submissionId()).round()).isEqualTo(2);
    send(ready.fingerprint(),request);send(ready.fingerprint(),key());
    verify(oa,times(2)).submit(any());
    assertThat(repository.find(first.submissionId()).snapshotJson()).isEqualTo(frozen);
  }
  @Test void returnedQuoteCanCombineRecalculatedAndExistingSavedCosts() {
    var first=send(read().fingerprint(),key());
    String frozen=repository.find(first.submissionId()).snapshotJson();
    repository.returned(first.submissionId(),1,"重新确认");
    var changed=versions.get(items.getFirst());changed.setId(changed.getId()+1);changed.setVersionNo("V2");
    var ready=read();
    assertThat(ready.canConfirm()).isTrue();
    assertThat(ready.costs().getFirst().costVersionId()).isNotEqualTo(first.costs().getFirst().costVersionId());
    assertThat(ready.costs().getLast().costVersionId()).isEqualTo(first.costs().getLast().costVersionId());
    assertThat(send(ready.fingerprint(),key()).status()).isEqualTo("SUBMITTED");
    assertThat(repository.find(first.submissionId()).snapshotJson()).isEqualTo(frozen);
  }
  @Test void lateSuccessDoesNotOverrideAnEarlierReturnNotification() {
    when(oa.submit(any())).thenAnswer(call->{var pending=repository.latest(formId);repository.returned(pending.id(),1,"先到的通知");return receipt(OaWorkflowResult.Status.SUCCESS);});
    var result=send(read().fingerprint(),key());assertThat(result.status()).isEqualTo("RETURNED");assertThat(result.returnReason()).isEqualTo("先到的通知");
  }
  @Test void materialGateMustPassBeforeWholeOrderSubmission() {
    process("FI-SC-020");
    var ready=read();doThrow(new IllegalArgumentException("整单资料尚未确认")).when(access).requireCostPublication(formId);
    assertThatThrownBy(()->send(ready.fingerprint(),key())).hasMessageContaining("资料尚未确认");verifyNoInteractions(oa);
  }
}
