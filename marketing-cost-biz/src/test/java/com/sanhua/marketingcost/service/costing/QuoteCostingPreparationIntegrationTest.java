package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.quotecosting.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.workflow.*;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;

@Tag("integration")
@TestPropertySource(properties={"cms.sync-publish.enabled=false"})
class QuoteCostingPreparationIntegrationTest extends BomMapperTestBase {
  @org.springframework.test.context.DynamicPropertySource
  static void quotationMonth(org.springframework.test.context.DynamicPropertyRegistry registry) {
    registry.add("monthly.reprice.go-live-months.COMMERCIAL", CostPricingPeriodUtils::currentPricingMonth);
  }
  @Autowired JdbcTemplate jdbc;
  @Autowired QuoteCostingPreparationService service;
  @Autowired OaWorkflowAccessPolicy access;
  @org.springframework.boot.test.mock.mockito.SpyBean QuoteCostingSubmissionService submissionService;
  @MockBean ProductCostingPipeline pipeline;
  @MockBean ProductCostingContextResolver contexts;
  @MockBean QuoteBatchCostRunService batches;
  @MockBean OaWorkflowClient oa;
  @MockBean BusinessUnitRepriceLockGuard repriceLock;
  String oaNo, requestId, workItem;
  long formId;
  List<Long> items;
  String month = CostPricingPeriodUtils.currentPricingMonth();

  void actor() {
    var authentication = new UsernamePasswordAuthenticationToken("admin", "unused", List.of());
    authentication.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }
  @BeforeEach void fixture() {
    actor();
    jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
    oaNo = "LOCAL-COST-" + UUID.randomUUID();
    requestId = "REQ-" + UUID.randomUUID();
    workItem = "MAT-" + UUID.randomUUID();
    jdbc.update(
        "INSERT INTO oa_form(oa_no,source_type,business_unit_type) VALUES(?,'OA','COMMERCIAL')",
        oaNo);
    formId = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, oaNo);
    for (int n = 1; n <= 2; n++)
      jdbc.update(
          "INSERT INTO oa_form_item(oa_form_id,seq,material_no) VALUES(?,?,?)", formId, n, "P" + n);
    items =
        jdbc.queryForList(
            "SELECT id FROM oa_form_item WHERE oa_form_id=? ORDER BY id", Long.class, formId);
    jdbc.update(
        "INSERT INTO"
            + " lp_oa_quote_document(source_system,environment,external_document_id,oa_form_id,source_version)"
            + " VALUES('LOCAL-COST','TEST',?,?,1)",
        requestId,
        formId);
    jdbc.update(
        "INSERT INTO"
            + " lp_oa_workflow_state(source_system,environment,workflow_request_id,applied_version,form_version,observed_form_version,state,active_work_items_json)"
            + " VALUES('LOCAL-COST','TEST',?,1,1,1,'COSTING',?)",
        requestId,
        todo(workItem));
    when(contexts.resolve(any()))
        .thenAnswer(
            call -> {
              ProductCostingRequest req = call.getArgument(0);
              var form = new OaForm();
              form.setId(formId);
              form.setOaNo(oaNo);
              var item = new OaFormItem();
              item.setId(req.oaFormItemId());
              item.setOaFormId(formId);
              return new ProductCostingContext(
                  form, item, "P" + req.oaFormItemId(), month, "admin", "revision");
            });
    when(contexts.resolveRevisions(any())).thenAnswer(call ->
        ((List<ProductCostingContext>) call.getArgument(0)).stream().collect(java.util.stream.Collectors.toMap(
            ProductCostingContext::itemId, ProductCostingContext::sourceRevision)));
    when(pipeline.prepare(any()))
        .thenAnswer(
            call -> {
              ProductCostingRequest req = call.getArgument(0);
              return check(req.oaFormItemId(), "READY");
            });
    when(pipeline.execute(any()))
        .thenAnswer(
            call -> check(((ProductCostingRequest) call.getArgument(0)).oaFormItemId(), "SUCCESS"));
    when(batches.submit(anyString(), any(), anyString()))
        .thenReturn(new QuoteBatchCostRunResponse());
    when(batches.submitForPreparation(anyString(), any(), anyString()))
        .thenReturn(new QuoteBatchCostRunResponse());
  }

  @AfterEach
  void clear() {
    SecurityContextHolder.clearContext();
  }

  String todo(String id) {
    return "[{\"workItemId\":\"" + id + "\",\"nodeRole\":\"COSTING\",\"employeeNo\":\"001001\"}]";
  }

  ProductCostingResult check(long id, String status) {
    var r = new ProductCostingResult();
    r.setOaNo(oaNo);
    r.setOaFormItemId(id);
    r.setProductCode("P" + id);
    r.setPipelineStatus(status);
    r.setSourceRevision("revision");
    return r;
  }

  QuoteCostingPreparationService.Request request(Long item) {
    return new QuoteCostingPreparationService.Request(item, month, false);
  }

  private long emptySupplementTask(String period, int active) {
    String task = "ENTRY-" + UUID.randomUUID();
    jdbc.update("INSERT INTO lp_quote_tech_task(task_no,oa_form_id,oa_no,accounting_month,business_unit_type,applicable_org_code,task_status,oa_form_item_id,active_flag,active_lock_key) VALUES(?,?,?,?,'COMMERCIAL','210','UNASSIGNED',?,?,?)",
        task, formId, oaNo, period, items.getFirst(), active, active == 1 ? "ITEM:"+items.getFirst()+":MONTH:"+period : null);
    return jdbc.queryForObject("SELECT id FROM lp_quote_tech_task WHERE task_no=?", Long.class, task);
  }

  @Test void emptyCurrentOrHistoricalTasksDoNotExposeAnEmptySupplementEntry() {
    long task = emptySupplementTask(month, 1);
    assertThat(service.state(oaNo, items.getFirst()).hasSupplement()).isFalse();
    assertThat(service.state(oaNo).hasSupplement()).isFalse();
    String previousMonth = java.time.YearMonth.parse(month).minusMonths(1).toString();
    long historical = emptySupplementTask(previousMonth, 1);
    assertThat(service.state(oaNo, items.getFirst()).hasSupplement()).isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_task WHERE id=?",Integer.class,historical)).isEqualTo(1);
    jdbc.update("UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL WHERE id=?",task);
    assertThat(service.state(oaNo).hasSupplement()).isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_task WHERE id=?",Integer.class,task)).isEqualTo(1);
  }

  @Test void currentRequiredModuleRetainsEntryAndResolvedModuleRemovesItWithoutDeletingHistory() {
    long task = emptySupplementTask(month, 1);
    jdbc.update("INSERT INTO lp_quote_tech_product(task_id,oa_form_item_id,quote_no,accounting_month,source_snapshot_json,source_fingerprint,active_lock_key) VALUES(?,?,?,?,'{}',REPEAT('a',64),?)",task,items.getFirst(),oaNo,month,"ITEM:"+items.getFirst()+":MONTH:"+month);
    long product = jdbc.queryForObject("SELECT id FROM lp_quote_tech_product WHERE task_id=?",Long.class,task);
    jdbc.update("INSERT INTO lp_quote_tech_module(product_id,module_type,required_flag,requirement_reason_code,requirement_reason,module_status) VALUES(?,'SALARY',1,'SALARY_SOURCE_MISSING','缺工资','PENDING')",product);
    assertThat(service.state(oaNo,items.getFirst()).hasSupplement()).isTrue();
    assertThat(service.state(oaNo).hasSupplement()).isTrue();
    var sibling = service.state(oaNo, items.getLast());
    assertThat(sibling.hasSupplement()).isFalse();
    assertThat(sibling.supplements()).isEmpty();
    assertThat(sibling.canCost()).isTrue();
    assertThat(sibling.hasOrderSupplement()).isTrue();
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='NOT_REQUIRED' WHERE product_id=?",product);
    assertThat(service.state(oaNo,items.getFirst()).hasSupplement()).isFalse();
    assertThat(service.state(oaNo).hasSupplement()).isFalse();
    assertThat(service.state(oaNo, items.getLast()).hasOrderSupplement()).isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_module WHERE product_id=?",Integer.class,product)).isEqualTo(1);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,module_status='PENDING' WHERE product_id=?",product);
    jdbc.update("UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL WHERE id=?",task);
    assertThat(service.state(oaNo,items.getFirst()).hasSupplement()).isFalse();
  }

  @Test void explicitProductRecalculationPreservesForceThroughCheckAndExecution() throws Exception {
    var request = new com.fasterxml.jackson.databind.ObjectMapper().readValue(
        "{\"itemId\":"+items.getFirst()+",\"periodMonth\":\""+month+"\",\"force\":true}",
        QuoteCostingPreparationService.Request.class);
    assertThat(service.prepareAndCost(oaNo, request, "admin").product().getPipelineStatus()).isEqualTo("SUCCESS");
    verify(pipeline).prepare(argThat(r -> r.force() && r.oaFormItemId().equals(items.getFirst())));
    verify(pipeline).execute(argThat(r -> r.force() && r.oaFormItemId().equals(items.getFirst())
        && "revision".equals(r.preparedSourceRevision())));
    verifyNoInteractions(batches, oa);
    assertThatThrownBy(() -> service.prepareAndCost(oaNo,
        new QuoteCostingPreparationService.Request(null, month, true), "admin"))
        .hasMessageContaining("需要指定产品");
  }

  @Test
  void wholeOrderChecksAllProductsAndSingleProductChecksOnlyItsOwnInputs() {
    assertThat(service.state(oaNo).status()).isEqualTo("AVAILABLE");
    verifyNoInteractions(oa,pipeline);
    var first=service.prepareAndCost(oaNo,request(null),"admin");
    assertThat(first.batch()).isNotNull();
    var second=service.prepareAndCost(oaNo,request(items.getFirst()),"admin");
    assertThat(second.product().getPipelineStatus()).isEqualTo("SUCCESS");
    verifyNoInteractions(oa);
    verify(pipeline,times(1)).prepare(any());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_material_confirmation WHERE oa_form_id=?",Long.class,formId)).isZero();
    assertThat(jdbc.queryForObject("SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,requestId)).isEqualTo("COSTING");
  }

  @Test void wholeOrderQueues107ProductsWithoutSynchronouslyCheckingTheirSources() {
    for (int n=3;n<=107;n++) jdbc.update(
        "INSERT INTO oa_form_item(oa_form_id,seq,material_no) VALUES(?,?,?)",formId,n,"P"+n);
    service.prepareAndCost(oaNo,request(null),"admin");
    verify(pipeline,never()).prepare(any());
    verify(pipeline,never()).execute(any());
  }
  @Test void anotherProductsMissingInputsDoNotBlockSingleProduct() {
    doReturn(check(items.getLast(),"BLOCKED")).when(pipeline).prepare(argThat(r->r != null && r.oaFormItemId().equals(items.getLast())));
    var single=service.prepareAndCost(oaNo,request(items.getFirst()),"admin");
    assertThat(single.product().getPipelineStatus()).isEqualTo("SUCCESS");
    assertThat(single.checks()).hasSize(1);
    var whole=service.prepareAndCost(oaNo,request(null),"admin");
    assertThat(whole.batch()).isNotNull();
    assertThat(whole.checks()).isEmpty();
    verifyNoInteractions(oa);
    verify(pipeline,times(1)).execute(any());
  }

  @Test
  void systemFailureIsReportedSeparatelyFromMissingInputs() {
    doReturn(check(items.getLast(), "FAILED"))
        .when(pipeline)
        .prepare(argThat(r -> r != null && r.oaFormItemId().equals(items.getLast())));
    var outcome = service.prepareAndCost(oaNo, request(items.getLast()), "admin");
    assertThat(outcome.preparation().status()).isEqualTo("FAILED");
    assertThat(outcome.preparation().message()).contains("系统错误", "重试核算").doesNotContain("尚未齐全");
    verifyNoInteractions(oa, batches);
  }

  @Test
  void anotherProductsPendingTechnicalTaskDoesNotBlockSingleProduct() {
    long otherItem = items.getLast();
    jdbc.update(
        "INSERT INTO"
            + " lp_quote_tech_task(task_no,oa_form_id,oa_no,accounting_month,business_unit_type,applicable_org_code,assignee_user_id,assignee_name,task_status,oa_form_item_id,active_lock_key)"
            + " VALUES(?,?,?,?,'COMMERCIAL','210',1,'技术员','SUBMITTED',?,?)",
        oaNo,
        formId,
        oaNo,
        month,
        otherItem,
        "ITEM:" + otherItem + ":MONTH:" + month);
    assertThat(service.state(oaNo).canCost()).isTrue();
    assertThat(service.state(oaNo,items.getFirst()).canCost()).isTrue();
    var single=service.prepareAndCost(oaNo,request(items.getFirst()),"admin");
    assertThat(single.product().getPipelineStatus()).isEqualTo("SUCCESS");
    assertThat(service.prepareAndCost(oaNo,request(null),"admin").batch()).isNotNull();
    assertThat(service.prepareQueuedProduct(new ProductCostingRequest(oaNo,otherItem,month,"admin",false)).getPipelineStatus()).isEqualTo("BLOCKED");
  }

  @Test
  void taskWithoutSuccessfulSubmissionBlocksEvenIfPublicSourcesBecameReady() {
    jdbc.update(
        "INSERT INTO"
            + " lp_quote_tech_task(task_no,oa_form_id,oa_no,accounting_month,business_unit_type,applicable_org_code,assignee_user_id,assignee_name,task_status,oa_form_item_id,active_lock_key)"
            + " VALUES(?,?,?,?,'COMMERCIAL','210',1,'技术员','SUBMITTED',?,?)",
        oaNo,
        formId,
        oaNo,
        month,
        items.getFirst(),
        "ITEM:" + items.getFirst() + ":MONTH:" + month);
    assertThat(service.state(oaNo).canCost()).isTrue();
    assertThatThrownBy(()->service.prepareAndCost(oaNo,request(items.getFirst()),"admin")).hasMessageContaining("尚未全部成功提交");
    assertThatThrownBy(()->access.requireCostPublication(formId)).hasMessageContaining("尚未全部成功提交");
    verifyNoInteractions(oa,batches);
  }
  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void firstPackagingAcceptanceRechecksBeforeCosting(boolean sourceRemainsCurrent) {
    long item = items.getFirst();
    doReturn(true).when(submissionService).accept(eq(formId), anyLong(), eq(item));
    when(contexts.resolveRevision(any())).thenAnswer(call ->
        ((ProductCostingContext) call.getArgument(0)).withRevision("accepted-package"));
    var after = check(item, "READY");
    after.setSourceRevision(sourceRemainsCurrent ? "accepted-package" : "later-change");
    doReturn(check(item, "READY"), after).when(pipeline).prepare(any());
    if (sourceRemainsCurrent) {
      assertThat(service.prepareAndCost(oaNo,request(item),"admin").product().getPipelineStatus()).isEqualTo("SUCCESS");
      verify(pipeline).execute(argThat(cmd -> "accepted-package".equals(cmd.preparedSourceRevision())));
    } else {
      assertThatThrownBy(() -> service.prepareAndCost(oaNo,request(item),"admin")).hasMessageContaining("资料已变化");
      verify(pipeline,never()).execute(any());
    }
  }

  @Test void materialChangeAfterPreparationDoesNotStartCosting() {
    doReturn(java.util.Map.of()).when(contexts).resolveRevisions(any());
    assertThatThrownBy(()->service.prepareAndCost(oaNo,request(items.getFirst()),"admin")).hasMessageContaining("资料已变化");
    verifyNoInteractions(oa,batches);verify(pipeline,never()).execute(any());
  }
  @ParameterizedTest
  @ValueSource(strings = {"bu_staff", "bu_director", "admin"})
  void openedAccountWithoutEmployeeCanCostWholeQuoteAndProduct(String role) {
    jdbc.update("DELETE FROM lp_oa_workflow_state WHERE workflow_request_id=?", requestId);
    jdbc.update("UPDATE sys_user SET employee_no=NULL WHERE user_id=1");
    var authentication = new UsernamePasswordAuthenticationToken("admin", null,
        List.of(new SimpleGrantedAuthority("ROLE_" + role)));
    authentication.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(authentication);
    assertThat(service.state(oaNo).canCost()).isTrue();
    assertThat(service.state(oaNo, items.getFirst()).canCost()).isTrue();
    assertThat(service.prepareAndCost(oaNo, request(null), "admin").batch()).isNotNull();
    assertThat(service.prepareAndCost(oaNo, request(items.getFirst()), "admin").product().getPipelineStatus()).isEqualTo("SUCCESS");
    assertThat(access.costingScope(formId).actorId()).isEqualTo(1L);
    assertThatThrownBy(() -> access.quoterNode(formId)).hasMessageContaining("OA 有效办理人");
    verifyNoInteractions(oa);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_workflow_state WHERE workflow_request_id=?", Long.class, requestId)).isZero();
  }

  @Test void costingDoesNotRequireAssignedOaActorButStillRequiresCurrentSourceVersion() {
    jdbc.update("UPDATE sys_user SET employee_no='other' WHERE user_id=1");
    assertThat(service.prepareAndCost(oaNo,request(null),"admin").batch()).isNotNull();
    clearInvocations(pipeline,batches);
    jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
    jdbc.update("UPDATE lp_oa_workflow_state SET observed_form_version=2 WHERE workflow_request_id=?",requestId);
    assertThatThrownBy(()->service.prepareAndCost(oaNo,request(null),"admin")).hasMessageContaining("未同步");
    verifyNoInteractions(oa,pipeline,batches);
  }
  @Test void disabledAccountCannotCostEvenWithAdministratorRole() {
    jdbc.update("UPDATE sys_user SET status='1' WHERE user_id=1");
    try {
      assertThat(service.state(oaNo).canCost()).isFalse();
      assertThatThrownBy(() -> service.prepareAndCost(oaNo, request(null), "admin")).hasMessageContaining("账号未开通");
      verifyNoInteractions(oa,pipeline,batches);
    } finally { jdbc.update("UPDATE sys_user SET status='0' WHERE user_id=1"); }
  }
  @Test void costingFailureCanRetryLocallyWithoutAnyOaSubmission() {
    when(batches.submitForPreparation(anyString(),any(),anyString())).thenThrow(new IllegalStateException("队列暂不可用"))
        .thenReturn(new QuoteBatchCostRunResponse());
    assertThatThrownBy(()->service.prepareAndCost(oaNo,request(null),"admin")).hasMessageContaining("队列暂不可用");
    assertThat(service.prepareAndCost(oaNo,request(null),"admin").batch()).isNotNull();
    verifyNoInteractions(oa);
  }
}
