package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileUpdateRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaIntegrationProperties;
import com.sanhua.marketingcost.integration.oa.directory.*;
import com.sanhua.marketingcost.integration.oa.workflow.*;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import com.sanhua.marketingcost.service.SysUserService;
import com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService.PublicationIssue;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Tag("integration")
class TechnicalDataNativeChainIntegrationTest extends OriginalPricingIntegrationTestBase {
  private static final AtomicLong IDS=new AtomicLong(9_510_000);
  protected static final TechnicalDataActor ADMIN=new TechnicalDataActor(1L,"报价员",Set.of("ROLE_admin", "*:*:*"), null, "admin");
  protected static final TechnicalDataActor DING=new TechnicalDataActor(101L,"丁云龙",Set.of("technical:data:task:list","technical:data:task:edit"));
  private static final TechnicalDataActor PAN=new TechnicalDataActor(102L,"潘晓红",DING.authorities());
  @Autowired JdbcTemplate jdbc;
  @Autowired PlatformTransactionManager manager;
  @Autowired QuoteTechnicalDataPersistenceService persistence;
  @Autowired TechnicalDataTaskRepository repository;
  @Autowired QuoteTechTaskMapper taskMapper;
  @Autowired TechnicalDataOaDispatchService dispatch;
  @Autowired TechnicalDataDocumentSubmissionService documents;
  @Autowired com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository workflows;
  @Autowired TechnicalDataProfileApplicationService profiles;
  @Autowired TechnicalDataTaskApplicationService views;
  @Autowired TechnicalDataSubmissionValidationService validation;
  @Autowired TechnicalDataReadPolicy readPolicy;
  @org.springframework.boot.test.mock.mockito.SpyBean TechnicalDataPriceApplicationService sharedPriceInputs;
  @Autowired com.sanhua.marketingcost.service.platematerial.PlateMaterialMappingService plateMappings;
  @Autowired OaIntegrationProperties properties;
  @MockBean OaWorkflowClient oa;
  @MockBean SysUserService users;
  // These OA lifecycle fixtures provide profile inputs, not a BOM/CMS source graph.
  // Keep their original validators real; current-source composition has its own integration suite.
  @MockBean TechnicalDataPreviewService sourceInspection;
  @Autowired OaPersonDirectoryRepository directory;

  @Autowired TechnicalDataReturnService returns;
  @Autowired OaTechnicalBatchRepository batches;
  @Autowired OaTechnicalBatchDelivery delivery;
  @Autowired TechnicalDataGapStatusQuery gapStatus;
  @Autowired TechnicalDataOaSubmissionLifecycle lifecycle;
  @Autowired TechnicalDataNetLossApplicationService netLoss;
  @Autowired TechnicalDataRequirementRefreshService requirementRefresh;
  @Autowired com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository people;
  @Autowired com.sanhua.marketingcost.mapper.QuoteTechSubmissionMapper submissionMapper;
  @Autowired com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy access;

  protected String accountingMonth() { return "2026-09"; }

  @Test void resolvedUnassignedAdditionalGapRestoresSubmittedTaskWithoutResubmittingSavedModules() {
    var fixture = submittedFixture(1, true);
    long taskId = fixture.taskIds().getFirst();
    var product = repository.findProducts(taskId).getFirst();
    var saved = jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id", product.getId());
    var submissions = jdbc.queryForList("SELECT * FROM lp_quote_tech_submission WHERE task_id=? ORDER BY id", taskId);
    var tx = new TransactionTemplate(manager);
    var missing = new TechnicalDataModuleRequirement("DRAWING_BOM", true, "DRAWING_SOURCE_PENDING", "待核实图库",
        TechnicalDataAvailability.MISSING, "previous-source", java.time.LocalDateTime.now());
    tx.executeWithoutResult(status -> requirementRefresh.reconcile(product.getOaFormItemId(), accountingMonth(), "210", List.of(missing)));
    assertThat(taskMapper.selectById(taskId).getTaskStatus()).isEqualTo("PENDING");
    var ready = new TechnicalDataModuleRequirement("DRAWING_BOM", false, "DRAWING_SOURCE_AVAILABLE", "图库已发布",
        TechnicalDataAvailability.AVAILABLE, "published-source", java.time.LocalDateTime.now());
    clearInvocations(oa);
    tx.executeWithoutResult(status -> requirementRefresh.reconcile(product.getOaFormItemId(), accountingMonth(), "210", List.of(ready)));
    assertThat(taskMapper.selectById(taskId).getTaskStatus()).isEqualTo("SUBMITTED");
    var drawing = repository.findModules(product.getId()).stream().filter(m -> "DRAWING_BOM".equals(m.getModuleType())).findFirst().orElseThrow();
    assertThat(drawing.getRequiredFlag()).isZero();
    assertThat(drawing.getModuleStatus()).isEqualTo("NOT_REQUIRED");
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id", product.getId())).isEqualTo(saved);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_submission WHERE task_id=? ORDER BY id", taskId)).isEqualTo(submissions);
    verifyNoInteractions(oa);
  }

  record Fixture(long formId,List<Long> taskIds,String dispatchId) {}

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "P-740,YCQC06H802,SPEC-740,产品P-740",
      ",YCQC06H802,SPEC-740,产品型号：YCQC06H802",
      ",'  ',SPEC-740,产品规格：SPEC-740"
  })
  void documentSubmissionUsesSavedProductIdentity(String material, String model, String spec, String label) {
    var fixture = dispatched(1, false, false, product -> {
      product.setMaterialNo(material);
      product.setSourceModel(model);
      product.setSourceSpec(spec);
      jdbc.update("UPDATE oa_form_item SET material_no=?,sunl_model=?,spec=? WHERE id=?",
          material, model, spec, product.getOaFormItemId());
    });
    long task = fixture.taskIds().getFirst();
    save(task, DING, "1.25");
    clearInvocations(oa);
    var result = documents.submit(fixture.formId(), request(fixture.formId(), DING), DING);
    assertThat(result.status()).isEqualTo("SUCCESS");
    verify(oa).submit(argThat(body -> body.path("remark").asText().contains(label + "：")));
    assertThat(repository.findProducts(task).getFirst().getMaterialNo()).isEqualTo(material);
    enterCostingNode(fixture);
    materialActor();
    var candidate=returns.candidates(List.of(task),ADMIN).getFirst();
    assertThat("产品"+candidate.productNo()).isEqualTo(label);
    doReturn(new OaWorkflowResult("reject-test",OaWorkflowResult.Status.REJECTED,
        200,"1","测试首次退回失败","FLOW-"+fixture.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE"),ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    verify(oa).submit(argThat(body -> "save".equals(body.at("/otherParams/src").asText())
        && body.path("remark").asText().contains(label+" ")));
    success(); clearInvocations(oa);
    var retried=returns.retryRejection(failed.batchId(),failed.attempt(),
        List.of(new TechnicalDataReturnService.Reason(task,"请修改产品资料")),ADMIN);
    assertThat(retried.status()).isEqualTo("SUCCESS");
    verify(oa).submit(argThat(body -> body.path("remark").asText().contains(label+" ")
        && body.path("remark").asText().contains("请修改产品资料")));

  }

  @Test void dispatchSendsAnOpenSupplementLinkWithTheExistingTechnicianField() {
    var fixture = dispatched(1, false);
    var request = batches.find(fixture.dispatchId(), false).request();
    assertThat(request.path("remark").asText()).startsWith(
        "<a href=\"http://localhost:5173/collaboration/technical-data/forms/"
            + fixture.formId() + "\">补录链接</a>\n技术补录：").containsOnlyOnce("<a ");
    assertThat(request.path("userid").asText()).isEqualTo("11101516");
    assertThat(request.path("requestId").asText()).isEqualTo("FLOW-" + fixture.formId());
    assertThat(request.at("/otherParams/src").asText()).isEqualTo("submit");
    assertThat(request.at("/formData/dataDetails/0/dataKey").asText()).isEqualTo("jsy");
    assertThat(request.at("/formData/dataDetails/0/dataOptions/0/type").asText()).isEqualTo("resource");
    assertThat(request.at("/formData/dataDetails/0/dataOptions/0/optionId").asText()).isEqualTo("12211470");
    verify(oa).submit(eq(request));
  }

  @Test void dispatchKeepsTheLinkWhenManyProductsShareTheSameAssignee() {
    var fixture = dispatched(14, false);
    var request = batches.find(fixture.dispatchId(), false).request();
    assertThat(request.path("remark").asText()).isEqualTo(
        "<a href=\"http://localhost:5173/collaboration/technical-data/forms/"
            + fixture.formId() + "\">补录链接</a>\n技术补录：14个产品。");
    assertThat(request.at("/formData/dataDetails/0/dataKey").asText()).isEqualTo("jsy");
    assertThat(request.at("/formData/dataDetails/0/dataOptions/0/optionId").asText()).isEqualTo("12211470");
    verify(oa).submit(eq(request));
  }

  @BeforeEach void setup() {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(sourceInspection);
    properties.getOutbound().setFrontendBaseUrl("http://localhost:5173");
    for (long id:List.of(1L,101L,102L)) {
      jdbc.update("INSERT IGNORE INTO sys_user(user_id,user_name,nick_name,status,del_flag) VALUES(?,?,?,'0','0')",id,"chain-"+id,"技术员"+id);
      var user=new SysUser(); user.setUserId(id); user.setUserName("chain-"+id); user.setNickName(id==101?"丁云龙":id==102?"潘晓红":"报价员");
      user.setStatus("0"); user.setDelFlag("0"); user.setEmployeeNo(id==1?"11101516":id==101?"12211470":"11101516");
      when(users.findIdentityById(id)).thenReturn(user); when(users.getById(id)).thenReturn(user);
      when(users.findPermissionsByUserId(id)).thenReturn(Set.of("technical:data:task:edit"));
      if (id != 1) {
        jdbc.update("""
            INSERT INTO lp_oa_person_directory(source_system,environment,oa_user_id,employee_no,person_name,
                target_department_paths,actual_department_paths,oa_department_ids,target_department_ids,
                match_types,system_user_id,sync_batch_id)
            VALUES('HZ_KG_OA_TST','TEST',?,?,?,'测试','测试','TEST','TEST','TEST',?,?)
            ON DUPLICATE KEY UPDATE system_user_id=VALUES(system_user_id),active_flag=1,selectable_flag=1
            """, "CHAIN-"+id,user.getEmployeeNo(),user.getNickName(),id,UUID.randomUUID().toString());
        assertThat(directory.findActiveBySystemUserId(id).employeeNo()).isEqualTo(user.getEmployeeNo());
        assertThat(directory.findActiveByEmployeeNo(user.getEmployeeNo()).userId()).isEqualTo(id);
      }
    }
    success();
  }

  private void success() {
    doAnswer(call -> {
      ObjectNode body=call.getArgument(0);
      return new OaWorkflowResult("test",OaWorkflowResult.Status.SUCCESS,200,"0","成功",body.path("requestId").asText(),null,1);
    }).when(oa).submit(any());
    doAnswer(call -> {
      ObjectNode body=call.getArgument(0);
      return new OaWorkflowResult("reject-test",OaWorkflowResult.Status.SUCCESS,200,"0","成功",body.path("requestId").asText(),null,1);
    }).when(oa).reject(any());
  }

  protected Fixture dispatched(int dingProducts,boolean panProduct) { return dispatched(dingProducts,panProduct,false); }
  private Fixture dispatched(int dingProducts,boolean panProduct,boolean extraModule) {
    return dispatched(dingProducts, panProduct, extraModule, product -> {});
  }

  private Fixture dispatched(int dingProducts, boolean panProduct, boolean extraModule,
      java.util.function.Consumer<QuoteTechProduct> configureProduct) {
    return dispatched(dingProducts, panProduct ? 1 : 0, false, extraModule, configureProduct);
  }

  private Fixture byProduct(int dingProducts, int panProducts) {
    return dispatched(dingProducts, panProducts, true, false, product -> {});
  }

  private Fixture dispatched(int dingProducts, int panProducts, boolean byProduct, boolean extraModule,
      java.util.function.Consumer<QuoteTechProduct> configureProduct) {
    long form=IDS.incrementAndGet(); String oaNo="FI-SC-005-CHAIN-"+form;
    jdbc.update("INSERT INTO oa_form(id,oa_no,process_code,business_unit_type,deleted) VALUES(?,?,'FI-SC-005','COMMERCIAL',0)",form,oaNo);
    jdbc.update("INSERT INTO lp_oa_quote_document(source_system,environment,external_document_id,oa_form_id,source_version,reject_to_node_id) VALUES('HZ_KG_OA_TST','TEST',?,?,1,'00034567890123456789')","FLOW-"+form,form);
    List<Long> ids=new ArrayList<>();
    for (int i=0;i<dingProducts+panProducts;i++) {
      long item=IDS.incrementAndGet();
      jdbc.update("INSERT INTO oa_form_item(id,oa_form_id,seq,material_no,product_name,sunl_model,business_unit_type,deleted) VALUES(?,?,?,?,'测试产品','M','COMMERCIAL',0)",item,form,i+1,"P"+item);
      var task=new QuoteTechTask();task.setTaskNo("TD-CHAIN-"+item);task.setOaFormId(form);task.setOaFormItemId(item);task.setOaNo(oaNo);
      task.setAccountingMonth(accountingMonth());task.setBusinessUnitType("COMMERCIAL");task.setApplicableOrgCode("210");task.setAssigneeUserId(i<dingProducts?101L:102L);task.setAssigneeName("技术员");
      task=persistence.createTask(task); ids.add(task.getId());
      var product=new QuoteTechProduct();product.setTaskId(task.getId());product.setOaFormItemId(item);product.setMaterialNo("P"+item);product.setProductName("测试产品");product.setQuoteNo(oaNo);product.setAccountingMonth(accountingMonth());product.setContentSchemaVersion(2);
      product.setSourceModel("PMM-NATIVE-" + item);
      configureProduct.accept(product);
      product.setSourceSnapshotJson("{\"sourceModel\":\"PMM-NATIVE-" + item
          + "\",\"newProduct\":false,\"businessUnitType\":\"COMMERCIAL\",\"materialOrganizationCode\":\"COMMERCIAL\"}");
      product.setSourceFingerprint("b".repeat(64));product=persistence.createProduct(product);
      for (String type:TechnicalDataModuleType.codesForVersion(2)) {
        boolean required="PROFILE".equals(type) || extraModule && "NET_LOSS".equals(type);
        var module=new QuoteTechModule();module.setProductId(product.getId());module.setModuleType(type);module.setRequiredFlag(required?1:0);
        module.setRequirementReasonCode(required?"MISSING":"AVAILABLE");module.setRequirementReason("测试来源");module.setSourceAvailability(required?"MISSING":"AVAILABLE");module.setSourceCheckedAt(java.time.LocalDateTime.now());persistence.createModule(module);
      }
    }
    var tx=new TransactionTemplate(manager);
    if (byProduct) {
      String batch = tx.execute(status -> {
        var tasks = ids.stream().map(taskMapper::selectByIdForUpdate).toList();
        var owners = tasks.stream().collect(java.util.stream.Collectors.toMap(
            QuoteTechTask::getOaFormItemId, QuoteTechTask::getAssigneeUserId));
        return dispatch.prepare(tasks, new TechnicalDataDispatchPlan(null, Map.of(), owners),
            UUID.randomUUID().toString(), "d".repeat(64), ADMIN);
      });
      assertThat(dispatch.deliver(batch).status()).isEqualTo("SUCCESS");
      return new Fixture(form, ids, batch);
    }
    // 旧单每次 I02 的模块默认人相同。丁的多个产品一起分派，潘随后独立分派。
    String batch=tx.execute(status -> dispatch.prepare(ids.subList(0,dingProducts).stream().map(taskMapper::selectByIdForUpdate).toList(),101L,Map.of(),UUID.randomUUID().toString(),"a".repeat(64),ADMIN));
    assertThat(dispatch.deliver(batch).status()).isEqualTo("SUCCESS");
    if (panProducts > 0) {
      String other=tx.execute(status -> dispatch.prepare(List.of(taskMapper.selectByIdForUpdate(ids.getLast())),102L,Map.of(),UUID.randomUUID().toString(),"c".repeat(64),ADMIN));
      assertThat(dispatch.deliver(other).status()).isEqualTo("SUCCESS");
    }
    return new Fixture(form,ids,batch);
  }

  protected void save(long taskId,TechnicalDataActor actor,String amount) {
    var product=repository.findProducts(taskId).getFirst();
    var request=new TechnicalDataProfileUpdateRequest();request.setExpectedVersion(product.getRowVersion());request.setProductProperty("非标品");
    request.setHasAdditionalFees(true);request.setUnitToolingFee(amount);request.setUnitMouldFee("/");request.setUnitCertificationFee("/");
    // Supply a genuine revision even for forged saves, so the save itself must reject the wrong actor.
    long owner = repository.findModules(product.getId()).stream().filter(m -> "PROFILE".equals(m.getModuleType()))
        .findFirst().orElseThrow().getAssigneeUserId();
    var plate = views.detail(taskId, owner == DING.userId() ? DING : PAN).products().getFirst().profile().plateMaterial();
    if (plate != null) request.setExpectedPlateMaterialRevision(plate.revision());
    profiles.save(product.getId(),request,actor);
  }

  protected TechnicalDataDocumentSubmissionService.Request request(long form,TechnicalDataActor actor) {
    return new TechnicalDataDocumentSubmissionService.Request(UUID.randomUUID().toString(),documents.workbench(form,actor).fingerprint());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void savedJjbFeeCanBeSubmittedWithOtherProductsWithoutPlateConfirmation(boolean modelHasMapping) {
    var f = dispatched(2, false);
    long task = f.taskIds().getFirst();
    var product = repository.findProducts(task).getFirst();
    jdbc.update("""
        UPDATE lp_quote_tech_module SET requirement_reason_code=?
        WHERE product_id=? AND module_type='PROFILE'
        """, TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES, product.getId());
    if (modelHasMapping) plateMappings.create("COMMERCIAL", product.getSourceModel(), "水氟316L", 1);
    save(f.taskIds().getLast(), DING, "0");
    var pending = documents.workbench(f.formId(), DING);
    assertThat(pending.canSubmit()).isFalse();
    assertThat(pending.progress().pendingInputs().get(task)).extracting(input -> input.moduleType())
        .containsExactly("PROFILE");

    var fee = new TechnicalDataProfileUpdateRequest();
    fee.setExpectedVersion(product.getRowVersion());
    fee.setUnitToolingFee("1.02");
    var saved = profiles.save(product.getId(), fee, DING);
    var ready = documents.workbench(f.formId(), DING);
    assertThat(ready.progress().pendingInputs()).isEmpty();
    assertThat(ready.canSubmit()).isTrue();
    assertThat(ready.progress().readyTaskIds()).containsExactlyInAnyOrderElementsOf(f.taskIds());
    var profile = views.detail(task, DING).products().getFirst().profile();
    assertThat(profile.versionId()).isEqualTo(saved.versionId());
    assertThat(profile.plateMaterial()).isNull();

    var result = documents.submit(f.formId(), request(f.formId(), DING), DING);
    assertThat(result.status()).isEqualTo("SUCCESS");
    var submitted = documents.submitted(f.formId(), result.batchId(), DING);
    assertThat(submitted.tasks()).hasSize(2);
    var confirmed = submitted.tasks().stream().filter(row -> row.id() == task).findFirst().orElseThrow()
        .products().getFirst().profile();
    assertThat(confirmed.unitToolingFee()).isEqualTo("1.02");
    assertThat(confirmed.productProperty()).isNull();
    assertThat(confirmed.plateMaterial()).isNull();
  }

  @Test void ordinaryProfileWithHiddenPlateStillNeedsProductDetailsOnly() {
    var f = dispatched(1, false);
    long task = f.taskIds().getFirst();
    var pending = documents.workbench(f.formId(), DING);
    assertThat(pending.canSubmit()).isFalse();
    assertThat(pending.progress().pendingInputs().get(task)).singleElement().satisfies(input -> {
      assertThat(input.moduleType()).isEqualTo("PROFILE");
      assertThat(Objects.toString(input.message(), "")).doesNotContain("板片材质");
    });
    save(task, DING, "0");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
  }

  @Test void anUnconfirmedPlatePointsToProfileAndItsMessageClearsAfterSave() {
    var f = dispatched(1, false);
    long task = f.taskIds().getFirst();
    var product = repository.findProducts(task).getFirst();
    plateMappings.create("COMMERCIAL", product.getSourceModel(), "水氟316L", 1);
    var pending = documents.workbench(f.formId(), DING);
    assertThat(pending.canSubmit()).isFalse();
    assertThat(pending.progress().pendingInputs().get(task)).singleElement().satisfies(input -> {
      assertThat(input.moduleType()).isEqualTo("PROFILE");
      assertThat(input.message()).contains("板片材质");
    });
    save(task, DING, "0");
    var ready = documents.workbench(f.formId(), DING);
    assertThat(ready.progress().pendingInputs()).isEmpty();
    assertThat(ready.canSubmit()).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void returnedProfileKeepsSubmittedMaterialUnlessTechnicianAdoptsTheCurrentSource(boolean adoptCurrent) {
    var f = dispatched(1, false); long task = f.taskIds().getFirst();
    var product = repository.findProducts(task).getFirst();
    var mapping = plateMappings.create("COMMERCIAL", product.getSourceModel(), "水氟316L", 1);
    save(task, DING, "2.50");
    var first = documents.submit(f.formId(), request(f.formId(), DING), DING);
    assertThat(first.status()).isEqualTo("SUCCESS");
    var historical = jdbc.queryForList("SELECT * FROM lp_quote_tech_submission WHERE task_id=?", task);
    var frozen = views.detail(task, ADMIN).products().getFirst().profile().plateMaterial();
    assertThat(frozen.value().value()).isEqualTo("水氟316L");
    assertThat(frozen.historical()).isTrue();
    plateMappings.update("COMMERCIAL", mapping.getId(), product.getSourceModel(), "水水316L", 0, 1);
    assertThat(views.detail(task, ADMIN).products().getFirst().profile().plateMaterial()).isEqualTo(frozen);
    materialActor();
    assertThat(returns.submit(returnRequest(task, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(views.detail(task, DING).products().getFirst().profile().plateMaterial().sourceChanged()).isTrue();
    // 退回后公共对照表有变动，沿用未改的原提交与主动重新保存应分别采用各自的材质。
    assertThat(validation.validate(task, DING.userId(), DING).valid()).isTrue();
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    if (adoptCurrent) save(task, DING, "2.50");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    assertThat(views.detail(task, ADMIN).products().getFirst().profile().plateMaterial().value().value())
        .isEqualTo(adoptCurrent ? "水水316L" : "水氟316L");
    for (var row : historical) {
      assertThat(jdbc.queryForObject("SELECT content_snapshot_json FROM lp_quote_tech_submission WHERE id=?",
          String.class, row.get("id"))).isEqualTo(row.get("content_snapshot_json"));
      assertThat(jdbc.queryForObject("SELECT content_fingerprint FROM lp_quote_tech_submission WHERE id=?",
          String.class, row.get("id"))).isEqualTo(row.get("content_fingerprint"));
    }
  }

  @Test void configurationChangedAfterWorkbenchBlocksSubmissionBeforeAnyOaRequest() {
    var f = dispatched(1, false); long task = f.taskIds().getFirst();
    var product = repository.findProducts(task).getFirst();
    var mapping = plateMappings.create("COMMERCIAL", product.getSourceModel(), "水氟316L", 1);
    save(task, DING, "2.50");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    var request = request(f.formId(), DING);
    plateMappings.update("COMMERCIAL", mapping.getId(), product.getSourceModel(), "水水316L", 0, 1);
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isFalse();
    clearInvocations(oa);
    assertThatThrownBy(() -> documents.submit(f.formId(), request, DING)).hasMessageContaining("来源已变化");
    verifyNoInteractions(oa);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, task)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I03'",
        Integer.class, f.formId())).isZero();
  }

  @Test void unchangedReturnedProfileDoesNotDisableResubmissionWhenPublicSourceChanges() {
    var f = submittedFixture(1, true);
    long task = f.taskIds().getFirst();
    var product = repository.findProducts(task).getFirst();
    var history = jdbc.queryForList("SELECT * FROM lp_quote_tech_submission WHERE task_id=? ORDER BY id", task);
    jdbc.update("""
        INSERT INTO lp_material_master_raw(organization_code,material_code,material_model,
          production_division,active_flag,import_batch_id)
        VALUES('COMMERCIAL',?,?,'其他事业部',1,'RETURN-RESUBMIT-TEST')
        """, product.getMaterialNo(), product.getSourceModel());
    assertThat(returns.submit(returnRequest(task, "PROFILE", "NET_LOSS"), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    save(task, DING, "2.50");
    saveRate(task, "1");
    // 档案来源编号更新、适用结论未变，不再要求技术员重新填写。
    assertThat(views.detail(task, DING).products().getFirst().profile().plateMaterial().sourceChanged()).isFalse();
    assertThat(validation.validate(task, DING.userId(), DING).valid()).isTrue();
    assertThat(repository.findModules(product.getId()).stream().filter(m -> "PROFILE".equals(m.getModuleType())))
        .singleElement().satisfies(m -> assertThat(m.getLastValidationCode()).isEqualTo("REUSED_SUBMITTED"));
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    for (var row : history) {
      assertThat(jdbc.queryForObject("SELECT content_snapshot_json FROM lp_quote_tech_submission WHERE id=?",
          String.class, row.get("id"))).isEqualTo(row.get("content_snapshot_json"));
    }
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isFalse();
  }

  @Test void oneDispatchKeepsThreeAndTwoPrivateAndLetsTheFirstOwnerSubmitBeforeTheOtherStarts() {
    var f = byProduct(3, 2);
    var a = new TechnicalDataActor(DING.userId(), DING.name(), DING.authorities(), f.formId(), null, false,
        Set.copyOf(people.assignedTaskIds(f.formId(), DING.userId())));
    var b = new TechnicalDataActor(PAN.userId(), PAN.name(), PAN.authorities(), f.formId(), null, false,
        Set.copyOf(people.assignedTaskIds(f.formId(), PAN.userId())));
    var one = f.taskIds().getFirst();
    var five = f.taskIds().getLast();
    var all = f.taskIds();
    assertThat(documents.workbench(f.formId(), a).tasks()).extracting(t -> t.id()).containsExactlyElementsOf(all.subList(0, 3));
    assertThat(documents.workbench(f.formId(), b).tasks()).extracting(t -> t.id()).containsExactlyElementsOf(all.subList(3, 5));
    assertThatThrownBy(() -> views.detail(five, a)).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> views.detail(one, b)).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> save(five, a, "99")).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> save(one, b, "99")).isInstanceOf(TechnicalDataTaskException.class);
    clearInvocations(oa);
    for (int i = 0; i < 2; i++) save(all.get(i), a, Integer.toString(10 + i));
    var partial = documents.workbench(f.formId(), a).progress();
    assertThat(partial.readyTaskIds()).hasSize(2);
    assertThat(partial.pendingInputs()).containsOnlyKeys(all.get(2));
    assertThat(partial.pendingInputs().get(all.get(2))).extracting(input -> input.moduleType())
        .containsExactly("PROFILE");
    assertThat(documents.workbench(f.formId(), a).canSubmit()).isFalse();
    assertThatThrownBy(() -> documents.submit(f.formId(), request(f.formId(), a), a))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("产品缺少当前草稿或提交版本");
    verifyNoInteractions(oa);
    for (long task : all) assertThat(people.current(task).getFirst().latestSubmissionId()).isNull();
    save(all.get(2), a, "12");
    var mine = documents.workbench(f.formId(), a);
    var other = documents.workbench(f.formId(), b);
    assertThat(mine.progress().totalProducts()).isEqualTo(3);
    assertThat(mine.progress().readyTaskIds()).containsExactlyElementsOf(all.subList(0, 3));
    assertThat(mine.canSubmit()).isTrue();
    assertThat(other.progress().totalProducts()).isEqualTo(2);
    assertThat(mine.progress().pendingInputs()).isEmpty();
    assertThat(other.progress().readyTaskIds()).isEmpty();
    assertThat(other.progress().pendingInputs()).containsOnlyKeys(all.get(3), five);
    assertThat(other.canSubmit()).isFalse();
    var first = request(f.formId(), a);
    var second = request(f.formId(), b);
    assertThatThrownBy(() -> documents.submit(f.formId(), first, b)).hasMessageContaining("范围已变化");
    var sent = documents.submit(f.formId(), first, a);
    assertThat(sent.status()).isEqualTo("SUCCESS");
    assertThat(documents.submit(f.formId(), first, a).batchId()).isEqualTo(sent.batchId());
    verify(oa, times(1)).submit(argThat(body -> "12211470".equals(body.path("userid").asText())));
    assertThat(batches.messageIds(sent.batchId())).hasSize(3);
    assertThat(documents.submitted(f.formId(), sent.batchId(), a).tasks()).hasSize(3);
    assertThatThrownBy(() -> documents.submitted(f.formId(), sent.batchId(), b)).hasMessageContaining("无权");
    assertThat(documents.workbench(f.formId(), a).canSubmit()).isFalse();
    assertThat(documents.workbench(f.formId(), b).lastSubmission()).isNull();
    for (long task : all.subList(3, 5)) {
      assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("OPEN");
      assertThat(people.current(task).getFirst().latestSubmissionId()).isNull();
    }
    save(five, b, "14");
    assertThat(documents.workbench(f.formId(), b).canSubmit()).isFalse();
    save(all.get(3), b, "13");
    assertThat(documents.workbench(f.formId(), b).canSubmit()).isTrue();
    var sentB = documents.submit(f.formId(), second, b);
    assertThat(sentB.status()).isEqualTo("SUCCESS");
    assertThat(batches.messageIds(sentB.batchId())).hasSize(2);
    verify(oa, times(1)).submit(argThat(body -> "11101516".equals(body.path("userid").asText())));
    for (long task : all) {
      var owner = people.current(task).getFirst();
      var saved = submissionMapper.selectById(owner.latestSubmissionId());
      assertThat(saved.getAssigneeUserId()).isEqualTo(owner.userId());
      assertThat(saved.getSubmittedBy()).isEqualTo(owner.userId());
      assertThat(owner.todoStatus()).isEqualTo("SUBMITTED");
    }
    enterCostingNode(f); materialActor(); clearInvocations(oa);
    assertThat(returns.submit(returnRequest(one, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa).submit(argThat(body -> body.at("/formData/dataDetails/0/dataOptions").size() == 1
        && body.at("/formData/dataDetails/0/dataOptions/0/optionId").asText().equals("12211470")
        && body.path("remark").asText().contains("/forms/" + f.formId() + "\">补录链接</a>")));
    assertThat(documents.workbench(f.formId(), b).lastSubmission().status()).isEqualTo("SUCCESS");
    assertThat(documents.workbench(f.formId(), b).canSubmit()).isFalse();
    var returned = documents.workbench(f.formId(), a);
    assertThat(returned.lastSubmission().status()).isEqualTo("RETURNED");
    assertThat(returned.progress().totalProducts()).isEqualTo(1);
    assertThat(returned.progress().readyTaskIds()).containsExactly(one);
    assertThat(returned.progress().pendingInputs()).isEmpty();
    assertThat(returned.progress().returnReasons()).containsOnlyKeys(one).containsEntry(one, "请调整填写金额");
    assertThat(documents.workbench(f.formId(), b).progress().returnReasons()).isEmpty();
    assertThat(returned.canSubmit()).isTrue();
    clearInvocations(oa);
    save(one, a, "21");
    var saved = documents.workbench(f.formId(), a).progress();
    assertThat(saved.readyTaskIds()).containsExactly(one);
    assertThat(saved.pendingInputs()).isEmpty();
    var stale = new TechnicalDataDocumentSubmissionService.Request(UUID.randomUUID().toString(), first.fingerprint());
    assertThatThrownBy(() -> documents.submit(f.formId(), stale, a)).hasMessageContaining("范围已变化");
    var revised = documents.submit(f.formId(), request(f.formId(), a), a);
    assertThat(revised.status()).isEqualTo("SUCCESS");
    assertThat(batches.messageIds(revised.batchId())).hasSize(1);
    for (long task : all.subList(1, 5)) assertThat(people.current(task).getFirst().submissionRound()).isEqualTo(1);
  }

  private void notifyWithoutEmployees(Fixture f, String eventType, String reason) {
    notifyWorkflow(f, eventType, reason, List.of());
  }

  private void notifyWorkflow(Fixture f, String eventType, String reason, List<String> employees) {
    var event = JsonNodeFactory.instance.objectNode().put("requestId", "FLOW-" + f.formId())
        .put("eventType", eventType).put("reason", reason);
    if (!employees.isEmpty()) employees.forEach(event.putArray("employeeNos")::add);
    var peer = new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST", "TEST", Set.of("COMMERCIAL"));
    assertThat(notices.receive(peer, event.toString()).path("code").asText()).isEqualTo("0");
  }

  @Test void anonymousTechnicalNoticeUsesOneSavedDispatchAndNeverReturnsAllSubmittedPeople() {
    var f = byProduct(3, 2);
    notifyWithoutEmployees(f, "TECHNICAL", "通知");
    for (var id : f.taskIds()) assertThat(people.current(id).getFirst().callbackSequence()).isEqualTo(1);
    for (var id : f.taskIds().subList(0, 3)) save(id, DING, "2.50");
    documents.submit(f.formId(), request(f.formId(), DING), DING);
    notifyWithoutEmployees(f, "TECHNICAL", "通知");
    for (var id : f.taskIds().subList(3, 5)) save(id, PAN, "3.50");
    documents.submit(f.formId(), request(f.formId(), PAN), PAN);
    materialActor();
    notifyWithoutEmployees(f, "COSTING", "已到核算员");
    var before = f.taskIds().stream().map(people::current).toList();
    notifyWithoutEmployees(f, "TECHNICAL", "通知");
    assertThatThrownBy(() -> notifyWithoutEmployees(f, "TECHNICAL", "未经本地退回的另一条通知"))
        .hasMessageContaining("多位技术员");
    assertThat(f.taskIds().stream().map(people::current).toList()).isEqualTo(before);
    long one = f.taskIds().get(1);
    assertThat(returns.submit(returnRequest(one, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    notifyWithoutEmployees(f, "TECHNICAL", "通知");
    assertThat(people.current(one).getFirst().todoStatus()).isEqualTo("OPEN");
    for (int i : List.of(0, 2, 3, 4)) assertThat(people.current(f.taskIds().get(i))).isEqualTo(before.get(i));
    save(one, DING, "4.10");
    documents.submit(f.formId(), request(f.formId(), DING), DING);
    notifyWithoutEmployees(f, "COSTING", "已到核算员");
    var selected = List.of(f.taskIds().get(0), f.taskIds().get(4));
    var targets = selected.stream().map(t -> returnRequest(t, "PROFILE").targets().getFirst()).toList();
    doAnswer(call -> {
      notifyWithoutEmployees(f, "TECHNICAL", "通知");
      for (long task : selected) assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
      return returnReceipt(f, "SUCCESS");
    }).when(oa).reject(any());
    var result = returns.submit(new TechnicalDataReturnService.Request(UUID.randomUUID().toString(), targets), ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    notifyWithoutEmployees(f, "TECHNICAL", "通知");
    for (long id : f.taskIds()) {
      assertThat(people.current(id).getFirst().todoStatus()).isEqualTo(selected.contains(id) ? "OPEN" : "SUBMITTED");
    }
  }

  @Test void repeatedDispatchAcceptsLateTechnicalNoticeWithoutMergingSeparateDispatches() {
    var f = dispatched(1, true);
    var first = people.current(f.taskIds().getFirst());
    notifyWithoutEmployees(f, "TECHNICAL", "技术补录");
    assertThat(people.current(f.taskIds().getFirst())).isEqualTo(first);
    assertThat(people.current(f.taskIds().getLast()).getFirst().callbackSequence()).isEqualTo(1);
    var second = people.current(f.taskIds().getLast());
    notifyWorkflow(f, "TECHNICAL", "技术补录", List.of("12211470", "11101516"));
    assertThat(people.current(f.taskIds().getFirst())).isEqualTo(first);
    assertThat(people.current(f.taskIds().getLast())).isEqualTo(second);
  }

  private List<String> dispatchEmployees(String batchId) {
    return batches.find(batchId, false).request().at("/formData/dataDetails/0/dataOptions")
        .findValuesAsText("optionId");
  }

  private Long redispatchRecipient(long taskId, TechnicalDataActor viewer) {
    var task = taskMapper.selectById(taskId);
    return views.workbench(1, 20, null, accountingMonth(), null, task.getOaNo(), viewer)
        .records().stream().filter(row -> Objects.equals(row.taskId(), taskId)).findFirst().orElseThrow()
        .redispatchRecipientId();
  }

  @Test void redispatchWorkbenchIdentifiesOnlyOpenSingleOwnerProductsForTheCoordinator() {
    var form = byProduct(2, 1);
    long task = form.taskIds().getFirst(), untouched = form.taskIds().get(1), submitted = form.taskIds().getLast();
    save(task, DING, "1.55");
    save(submitted, PAN, "2.65");
    documents.submit(form.formId(), request(form.formId(), PAN), PAN);
    materialActor();
    assertThat(redispatchRecipient(task, ADMIN)).isEqualTo(people.current(task).getFirst().id());
    assertThat(redispatchRecipient(untouched, ADMIN)).isEqualTo(people.current(untouched).getFirst().id());
    assertThat(redispatchRecipient(submitted, ADMIN)).isNull();
    assertThat(redispatchRecipient(task, DING)).isNull();
  }

  @Test void redispatchTransfersSavedDraftOnTheSameTaskAndPreservesOtherProducts() {
    var form = dispatched(2, false);
    long task = form.taskIds().getFirst(), other = form.taskIds().getLast();
    save(task, DING, "2.56");
    var original = views.detail(task, DING);
    var product = original.products().getFirst();
    var untouched = people.current(other);
    var previous = people.current(task).getFirst();
    materialActor();
    stubReturnSource(form.formId(), product.oaFormItemId(), true);
    var command = dispatchRequest(Map.of(product.oaFormItemId(), PAN.userId()));
    command.setRedispatchRecipients(Map.of(product.oaFormItemId(), previous.id()));
    clearInvocations(oa);
    var result = views.publish(command, ADMIN);
    assertThat(result.oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(result.batchId());
    verify(oa, times(1)).submit(any());
    assertThat(dispatchEmployees(result.batchId())).containsExactlyInAnyOrder("12211470", "11101516");
    var handedOver = views.detail(task, PAN);
    assertThat(handedOver.taskNo()).isEqualTo(original.taskNo());
    assertThat(handedOver.assigneeUserId()).isEqualTo(PAN.userId());
    assertThat(handedOver.products().getFirst().currentEditVersionId()).isEqualTo(product.currentEditVersionId()).isNotNull();
    assertThat(handedOver.products().getFirst().profile().unitToolingFee()).isEqualTo("2.56");
    assertThat(people.current(task)).singleElement().satisfies(person -> {
      assertThat(person.userId()).isEqualTo(PAN.userId());
      assertThat(person.todoStatus()).isEqualTo("OPEN");
    });
    assertThat(people.current(other)).isEqualTo(untouched);
    assertThatThrownBy(() -> views.detail(task, DING)).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> save(task, DING, "99")).isInstanceOf(TechnicalDataTaskException.class);
    save(task, PAN, "3.75");
    assertThat(documents.submit(form.formId(), request(form.formId(), PAN), PAN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(other)).isEqualTo(untouched);
  }

  private TechnicalDataTaskPublishRequest redispatch(Fixture form, long task, long owner) {
    materialActor();
    long item = taskMapper.selectById(task).getOaFormItemId();
    stubReturnSource(form.formId(), item, true);
    var command = dispatchRequest(Map.of(item, owner));
    command.setRedispatchRecipients(Map.of(item, people.current(task).getFirst().id()));
    return command;
  }

  @Test void redispatchRejectsAChangedOriginalFlowBeforeSendingOrRebinding() {
    var form = dispatched(1, false);
    long task = form.taskIds().getFirst();
    var command = redispatch(form, task, PAN.userId());
    var original = people.current(task);
    jdbc.update("UPDATE lp_oa_technical_flow SET external_flow_id=? WHERE oa_form_id=?",
        "OTHER-" + form.formId(), form.formId());
    clearInvocations(oa);
    assertThatThrownBy(() -> views.publish(command, ADMIN)).hasMessageContaining("原单");
    verify(oa, never()).submit(any());
    assertThat(people.current(task)).isEqualTo(original);
    assertThat(redispatchRecipient(task, ADMIN)).isEqualTo(original.getFirst().id());
  }

  @Test void redispatchCanKeepTheOwnerAndAddANewProductWithoutReopeningOtherWork() {
    var form = byProduct(1, 1);
    long task = form.taskIds().getFirst(), submitted = form.taskIds().getLast();
    save(task, DING, "2.56");
    save(submitted, PAN, "3.75");
    documents.submit(form.formId(), request(form.formId(), PAN), PAN);
    var frozen = people.current(submitted);
    var original = redispatch(form, task, DING.userId());
    long item = original.getOaFormItemIds().getFirst(), added = omittedProduct(form);
    var command = dispatchRequest(Map.of(item, DING.userId(), added, PAN.userId()));
    command.setRedispatchRecipients(original.getRedispatchRecipients());
    var draft = views.detail(task, DING).products().getFirst().currentEditVersionId();
    clearInvocations(oa);
    doAnswer(call -> {
      ObjectNode body = call.getArgument(0);
      notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
      return new OaWorkflowResult("dispatch", OaWorkflowResult.Status.SUCCESS, 200, "0", "成功",
          body.path("requestId").asText(), null, 1);
    }).when(oa).submit(any());
    var published = views.publish(command, ADMIN);
    assertThat(published.oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(published.batchId());
    assertThat(dispatchEmployees(published.batchId())).containsExactlyInAnyOrder("12211470", "11101516");
    assertThat(taskForProduct(item)).isEqualTo(task);
    assertThat(views.detail(task, DING).products().getFirst().currentEditVersionId()).isEqualTo(draft).isNotNull();
    assertThat(people.current(task)).singleElement().satisfies(person -> {
      assertThat(person.id()).isNotEqualTo(original.getRedispatchRecipients().get(item));
      assertThat(person.userId()).isEqualTo(DING.userId());
    });
    assertThat(people.current(taskForProduct(added)).getFirst().userId()).isEqualTo(PAN.userId());
    assertThatThrownBy(() -> views.publish(original, ADMIN)).hasMessageContaining("原待办");
    var closed = redispatch(form, submitted, DING.userId());
    assertThatThrownBy(() -> views.publish(closed, ADMIN)).hasMessageContaining("原待办");
    assertThat(people.current(submitted)).isEqualTo(frozen);
    verify(oa, times(1)).submit(any());
  }

  @Test void oneDispatchKeepsEachSelectedMonthAndSkipsTheSubmittedProduct() {
    var form = byProduct(4, 1);
    long saved = form.taskIds().getFirst(), excluded = form.taskIds().getLast();
    save(saved, DING, "2.56");
    var draft = views.detail(saved, DING).products().getFirst().currentEditVersionId();
    save(excluded, PAN, "4.12");
    documents.submit(form.formId(), request(form.formId(), PAN), PAN);
    var untouched = people.current(excluded);
    materialActor();
    var owners = new LinkedHashMap<Long, Long>();
    var previous = new LinkedHashMap<Long, Long>();
    var months = new LinkedHashMap<Long, String>();
    for (long task : form.taskIds().subList(0, 4)) {
      long item = taskMapper.selectById(task).getOaFormItemId();
      stubReturnSource(form.formId(), item, true);
      owners.put(item, DING.userId());
      previous.put(item, people.current(task).getFirst().id());
      months.put(item, accountingMonth());
    }
    long added = omittedProduct(form);
    stubReturnSource(form.formId(), added, true, "2026-08");
    owners.put(added, DING.userId());
    months.put(added, "2026-08");
    var command = dispatchRequest(owners);
    command.setAccountingMonth(null);
    command.setProductAccountingMonths(months);
    command.setRedispatchRecipients(previous);
    clearInvocations(oa);
    doAnswer(call -> {
      ObjectNode body = call.getArgument(0);
      notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
      return new OaWorkflowResult("dispatch", OaWorkflowResult.Status.SUCCESS, 200, "0", "成功",
          body.path("requestId").asText(), null, 1);
    }).when(oa).submit(any());
    var result = views.publish(command, ADMIN);
    assertThat(result.oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    assertThat(result.items()).hasSize(5);
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(result.batchId());
    verify(oa, times(1)).submit(any());
    long addedTask = taskForProduct(added);
    assertThat(taskMapper.selectById(addedTask).getAccountingMonth()).isEqualTo("2026-08");
    assertThat(repository.findProducts(addedTask).getFirst().getAccountingMonth()).isEqualTo("2026-08");
    assertThat(views.detail(saved, DING).products().getFirst().currentEditVersionId()).isEqualTo(draft).isNotNull();
    assertThat(people.current(excluded)).isEqualTo(untouched);
    assertThat(jdbc.queryForList("SELECT accounting_month FROM lp_oa_technical_flow WHERE oa_form_id=?",
        String.class, form.formId())).containsExactlyInAnyOrder(accountingMonth(), "2026-08");
    assertThat(jdbc.queryForObject("SELECT COUNT(external_flow_id) FROM lp_oa_technical_flow WHERE oa_form_id=?",
        Long.class, form.formId())).isEqualTo(1);
    assertThat(documents.workbench(form.formId(), DING).tasks()).hasSize(5);
    // 同一 OA 流程的另一月份也能在原待办再次换人。
    var retry = dispatchRequest(Map.of(added, PAN.userId()));
    retry.setAccountingMonth("2026-08");
    retry.setRedispatchRecipients(Map.of(added, people.current(addedTask).getFirst().id()));
    success();
    assertThat(views.publish(retry, ADMIN).oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    assertThat(people.current(addedTask).getFirst().userId()).isEqualTo(PAN.userId());
    assertThat(people.current(excluded)).isEqualTo(untouched);
  }

  @Test void mixedMonthRetryBindsOnlyAfterConfirmationAndTheTechnicianCanSubmitTogether() {
    var form = dispatched(1, false);
    long task = form.taskIds().getFirst();
    long originalItem = taskMapper.selectById(task).getOaFormItemId();
    var original = people.current(task);
    long added = omittedProduct(form);
    materialActor();
    stubReturnSource(form.formId(), originalItem, true);
    stubReturnSource(form.formId(), added, true, "2026-08");
    var command = dispatchRequest(Map.of(originalItem, DING.userId(), added, DING.userId()));
    command.setAccountingMonth(null);
    command.setProductAccountingMonths(Map.of(originalItem, accountingMonth(), added, "2026-08"));
    command.setRedispatchRecipients(Map.of(originalItem, original.getFirst().id()));
    clearInvocations(oa);
    doReturn(new OaWorkflowResult("dispatch", OaWorkflowResult.Status.REJECTED, 200, "1200504",
        "无流程提交权限", "FLOW-" + form.formId(), null, 1)).when(oa).submit(any());
    var denied = views.publish(command, ADMIN);
    assertThat(denied.oaResult().status()).isEqualTo(OaWorkflowResult.Status.REJECTED);
    long addedTask = taskForProduct(added);
    String rejectedKey = command.getRequestId();
    var rejected = dispatch.receipt(rejectedKey, ADMIN);
    assertThat(rejected).isEqualTo(new TechnicalDataOaDispatchService.Receipt("REJECTED", "1200504", "无流程提交权限"));
    assertThat(dispatch.receipt(rejectedKey, ADMIN)).isEqualTo(rejected);
    assertThat(dispatch.receipt(UUID.randomUUID().toString(), ADMIN).status()).isEqualTo("NOT_FOUND");
    var otherActor = new TechnicalDataActor(99L, "另一人", ADMIN.authorities(), null, "admin");
    assertThat(dispatch.receipt(rejectedKey, otherActor).status()).isEqualTo("NOT_FOUND");
    assertThatThrownBy(() -> dispatch.receipt(rejectedKey, DING)).isInstanceOf(TechnicalDataTaskException.class);
    var scoped = new TechnicalDataActor(ADMIN.userId(), "协作", ADMIN.authorities(), form.formId(), "admin");
    assertThatThrownBy(() -> dispatch.receipt(rejectedKey, scoped)).isInstanceOf(TechnicalDataTaskException.class);
    long otherFlow = taskMapper.selectById(addedTask).getOaFlowId();
    assertThat(workflows.findFlow(otherFlow).externalFlowId()).isNull();
    assertThat(people.current(task)).isEqualTo(original);
    assertThat(people.current(addedTask)).isEmpty();
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(denied.batchId());
    verify(oa).submit(any());
    success();
    command.setRequestId(UUID.randomUUID().toString());
    assertThat(views.publish(command, ADMIN).oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    assertThat(dispatch.receipt(command.getRequestId(), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(dispatch.receipt(rejectedKey, ADMIN)).isEqualTo(rejected);
    verify(oa, times(2)).submit(any());
    assertThat(workflows.findFlow(otherFlow).externalFlowId()).isEqualTo("FLOW-" + form.formId());
    save(task, DING, "2.50");
    save(addedTask, DING, "1.90");
    assertThat(documents.submit(form.formId(), request(form.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(people.current(addedTask).getFirst().todoStatus()).isEqualTo("SUBMITTED");
  }

  @Test void productMonthsMustExactlyMatchTheChosenLinesBeforeAnyOaRequest() {
    var form = dispatched(1, false);
    var cmd = redispatch(form, form.taskIds().getFirst(), DING.userId());
    long item = cmd.getOaFormItemIds().getFirst();
    clearInvocations(oa);
    cmd.setProductAccountingMonths(Map.of(item, "2026-08"));
    assertThatThrownBy(() -> views.publish(cmd, ADMIN)).hasMessageContaining("月份");
    cmd.setAccountingMonth(null);
    cmd.setProductAccountingMonths(Map.of(item + 1, "2026-08"));
    assertThatThrownBy(() -> views.publish(cmd, ADMIN)).hasMessageContaining("月份");
    cmd.setProductAccountingMonths(Map.of(item, "2026-13"));
    assertThatThrownBy(() -> views.publish(cmd, ADMIN)).hasMessageContaining("YYYY-MM");
    verify(oa, never()).submit(any());
  }

  @Test void redispatchRejectionPreservesOriginalWorkAndAllowsAnExplicitRetry() {
    var form = dispatched(1, false);
    long task = form.taskIds().getFirst();
    save(task, DING, "2.56");
    var command = redispatch(form, task, PAN.userId());
    var original = people.current(task);
    clearInvocations(oa);
    doReturn(new OaWorkflowResult("dispatch", OaWorkflowResult.Status.REJECTED, 200, "1200504",
        "无流程提交权限", "FLOW-" + form.formId(), null, 1)).when(oa).submit(any());
    var result = views.publish(command, ADMIN);
    assertThat(result.oaResult().status()).isEqualTo(OaWorkflowResult.Status.REJECTED);
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(result.batchId());
    assertThat(people.current(task)).isEqualTo(original);
    assertThat(redispatchRecipient(task, ADMIN)).isEqualTo(original.getFirst().id());
    assertThatThrownBy(() -> views.detail(task, PAN)).isInstanceOf(TechnicalDataTaskException.class);
    save(task, DING, "3.01");
    success();
    var retry = redispatch(form, task, DING.userId());
    var accepted = views.publish(retry, ADMIN);
    assertThat(accepted.oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    assertThat(dispatchEmployees(accepted.batchId())).containsExactly("12211470");
    assertThat(views.detail(task, DING).products().getFirst().profile().unitToolingFee()).isEqualTo("3.01");
    verify(oa, times(2)).submit(any());
  }

  @Test void redispatchUnknownKeepsTheOldOwnerUntilConfirmedAndDoesNotResend() {
    var form = dispatched(1, false);
    long task = form.taskIds().getFirst();
    save(task, DING, "2.56");
    var original = people.current(task);
    var command = redispatch(form, task, PAN.userId());
    clearInvocations(oa);
    doReturn(new OaWorkflowResult("dispatch", OaWorkflowResult.Status.UNKNOWN, null, "TIMEOUT",
        "结果未确认", "FLOW-" + form.formId(), null, 1)).when(oa).submit(any());
    var result = views.publish(command, ADMIN);
    assertThat(result.oaResult().status()).isEqualTo(OaWorkflowResult.Status.UNKNOWN);
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(result.batchId());
    assertThat(people.current(task)).isEqualTo(original);
    assertThat(redispatchRecipient(task, ADMIN)).isNull();
    assertThatThrownBy(() -> views.detail(task, PAN)).isInstanceOf(TechnicalDataTaskException.class);
    var stale = redispatch(form, task, DING.userId());
    assertThatThrownBy(() -> views.publish(stale, ADMIN)).hasMessageContaining("原待办");
    notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
    notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
    assertThat(people.current(task)).singleElement().satisfies(person -> assertThat(person.userId()).isEqualTo(PAN.userId()));
    assertThat(views.detail(task, PAN).products().getFirst().profile().unitToolingFee()).isEqualTo("2.56");
    verify(oa, times(1)).submit(any());
  }

  @Test void redispatchInFlightLocksOnlyTheAffectedOwnerUntilAConfirmedHandover() throws Exception {
    var form = byProduct(2, 1);
    long task = form.taskIds().getFirst(), other = form.taskIds().get(1), separate = form.taskIds().getLast();
    save(task, DING, "2.56");
    save(other, DING, "4.50");
    save(separate, PAN, "6.52");
    var oldSubmit = request(form.formId(), DING);
    var command = redispatch(form, task, PAN.userId());
    var another = redispatch(form, task, DING.userId());
    var original = people.current(task);
    var untouched = people.current(other);
    clearInvocations(oa);
    var entered = new CountDownLatch(1);
    var finish = new CountDownLatch(1);
    doAnswer(call -> {
      entered.countDown();
      if (!finish.await(15, TimeUnit.SECONDS)) throw new AssertionError("改派重复点击未返回");
      return new OaWorkflowResult("dispatch", OaWorkflowResult.Status.UNKNOWN, null, "TIMEOUT",
          "结果未确认", "FLOW-" + form.formId(), null, 1);
    }).when(oa).submit(any());
    try (var executor = Executors.newSingleThreadExecutor()) {
      var first = executor.submit(() -> {
        materialActor();
        try { return views.publish(command, ADMIN); } finally { clearActor(); }
      });
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        var repeated = views.publish(command, ADMIN);
        assertThat(dispatch.receipt(command.getRequestId(), ADMIN).status()).isEqualTo("PENDING");
        assertThatThrownBy(() -> views.publish(another, ADMIN)).hasMessageContaining("原待办");
        assertThat(people.current(task)).isEqualTo(original);
        assertThatThrownBy(() -> save(task, DING, "99")).isInstanceOf(TechnicalDataTaskException.class);
        assertThatThrownBy(() -> save(task, PAN, "98")).isInstanceOf(TechnicalDataTaskException.class);
        assertThatThrownBy(() -> documents.submit(form.formId(), oldSubmit, DING)).hasMessageContaining("待确认");
        assertThat(documents.workbench(form.formId(), PAN).tasks()).extracting(row -> row.id()).containsExactly(separate);
        assertThat(documents.workbench(form.formId(), PAN).canSubmit()).isTrue();
        var waiting = documents.workbench(form.formId(), DING);
        assertThat(waiting.canSubmit()).as("等待改派回执时不可提交").isFalse();
        assertThat(waiting.progress().readyTaskIds()).containsExactly(other);
        assertThat(waiting.progress().pendingInputs()).containsOnlyKeys(task);
        finish.countDown();
        assertThat(first.get(10, TimeUnit.SECONDS).batchId()).isEqualTo(repeated.batchId());
      } finally { finish.countDown(); }
    }
    assertThat(dispatch.receipt(command.getRequestId(), ADMIN).status()).isEqualTo("UNKNOWN");
    var unconfirmed = documents.workbench(form.formId(), DING);
    assertThat(unconfirmed.canSubmit()).as("改派结果未知时不可提交").isFalse();
    assertThat(unconfirmed.progress().readyTaskIds()).containsExactly(other);
    var notice = unconfirmed.progress().pendingInputs().get(task).getFirst().message();
    assertThatThrownBy(() -> documents.submit(form.formId(), oldSubmit, DING)).hasMessage(notice);
    assertThat(views.publish(command, ADMIN).oaResult().status()).isEqualTo(OaWorkflowResult.Status.UNKNOWN);
    notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
    notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
    assertThat(dispatch.receipt(command.getRequestId(), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(other)).isEqualTo(untouched);
    assertThat(views.detail(task, PAN).products().getFirst().profile().unitToolingFee()).isEqualTo("2.56");
    assertThatThrownBy(() -> documents.submit(form.formId(), oldSubmit, DING)).hasMessageContaining("待办范围");
    verify(oa, times(1)).submit(any());
    success();
    var remaining = documents.submit(form.formId(), request(form.formId(), DING), DING);
    var received = documents.submit(form.formId(), request(form.formId(), PAN), PAN);
    assertThat(batches.messageIds(remaining.batchId())).hasSize(1);
    assertThat(batches.messageIds(received.batchId())).hasSize(2);
  }

  @Test void redispatchBackToTheFirstOwnerUsesTheLastDraftAndRejectsBothStaleScreens() {
    var form = dispatched(1, false);
    long task = form.taskIds().getFirst();
    save(task, DING, "2.56");
    var initial = request(form.formId(), DING);
    var first = redispatch(form, task, PAN.userId());
    var stale = redispatch(form, task, PAN.userId());
    clearInvocations(oa);
    var handover = views.publish(first, ADMIN);
    save(task, PAN, "3.88");
    var second = request(form.formId(), PAN);
    var returned = views.publish(redispatch(form, task, DING.userId()), ADMIN);
    assertThat(dispatchEmployees(returned.batchId())).containsExactlyInAnyOrder("12211470", "11101516");
    assertThat(views.publish(first, ADMIN).batchId()).isEqualTo(handover.batchId());
    assertThatThrownBy(() -> views.publish(stale, ADMIN)).hasMessageContaining("原待办");
    assertThatThrownBy(() -> documents.submit(form.formId(), initial, DING)).hasMessageContaining("待办范围");
    assertThatThrownBy(() -> documents.submit(form.formId(), second, PAN)).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> save(task, PAN, "100")).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(views.detail(task, DING).products().getFirst().profile().unitToolingFee()).isEqualTo("3.88");
    assertThat(documents.submit(form.formId(), request(form.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    verify(oa, times(3)).submit(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"REJECTED", "NOT_SENT"})
  void redispatchFailureRestoresTheOriginalOwnersReadinessAndDoesNotStealTheDraft(String outcome) {
    var form = byProduct(1, 1);
    long task = form.taskIds().getFirst(), separate = form.taskIds().getLast();
    save(task, DING, "2.56");
    save(separate, PAN, "5.12");
    var original = people.current(task);
    var oldSubmit = request(form.formId(), DING);
    var command = redispatch(form, task, PAN.userId());
    clearInvocations(oa);
    doAnswer(call -> {
      var pending = documents.workbench(form.formId(), DING);
      assertThat(pending.canSubmit()).isFalse();
      assertThat(pending.progress().pendingInputs().get(task)).singleElement().satisfies(notice -> {
        assertThat(notice.moduleType()).isNull();
        assertThat(notice.message()).contains("分派", "待确认");
      });
      assertThat(documents.workbench(form.formId(), PAN).canSubmit()).isTrue();
      return new OaWorkflowResult("dispatch", OaWorkflowResult.Status.valueOf(outcome), 200,
          "1200504", "改派未受理", "FLOW-" + form.formId(), null, 1);
    }).when(oa).submit(any());
    var rejected = views.publish(command, ADMIN);
    assertThat(rejected.oaResult().status().name()).isEqualTo(outcome);
    assertThat(views.publish(command, ADMIN).batchId()).isEqualTo(rejected.batchId());
    assertThat(people.current(task)).isEqualTo(original);
    var restored = documents.workbench(form.formId(), DING);
    assertThat(restored.canSubmit()).isTrue();
    assertThat(restored.progress().readyTaskIds()).containsExactly(task);
    assertThat(restored.progress().pendingInputs()).isEmpty();
    assertThat(views.detail(task, DING).products().getFirst().profile().unitToolingFee()).isEqualTo("2.56");
    assertThatThrownBy(() -> save(task, PAN, "100")).isInstanceOf(TechnicalDataTaskException.class);
    verify(oa, times(1)).submit(any());
    success();
    assertThat(documents.submit(form.formId(), oldSubmit, DING).status()).isEqualTo("SUCCESS");
    assertThat(documents.submit(form.formId(), request(form.formId(), PAN), PAN).status()).isEqualTo("SUCCESS");
    verify(oa, times(3)).submit(any());
  }

  @Test void repeatedDispatchAccumulatesOnlySuccessfulTechniciansOnTheSameForm() {
    var form = dispatched(1, false);
    var first = people.current(form.taskIds().getFirst());
    long second = omittedProduct(form);
    var next = publishWithEarlyNotice(form, Map.of(second, PAN.userId()));
    assertThat(dispatchEmployees(form.dispatchId())).containsExactly("12211470");
    assertThat(dispatchEmployees(next)).containsExactlyInAnyOrder("12211470", "11101516");
    assertThat(batches.messageIds(next)).hasSize(1);
    assertThat(batches.find(next, false).request().path("remark").asText())
        .contains("潘晓红").doesNotContain("丁云龙");
    var third = publishWithEarlyNotice(form, Map.of(omittedProduct(form), DING.userId()));
    assertThat(dispatchEmployees(third)).containsExactlyInAnyOrder("12211470", "11101516");
    assertThat(people.current(form.taskIds().getFirst())).isEqualTo(first);
    assertThat(dispatchEmployees(dispatched(1, false).dispatchId())).containsExactly("12211470");
  }

  @Test void repeatedDispatchDoesNotKeepAnEmployeeFromARejectedAttempt() {
    var form = dispatched(1, false);
    materialActor();
    long failedItem = omittedProduct(form);
    doReturn(new OaWorkflowResult("dispatch", OaWorkflowResult.Status.REJECTED, 200, "1200390",
        "发起未成功", "FLOW-" + form.formId(), null, 1)).when(oa).submit(any());
    var rejected = views.publish(dispatchRequest(Map.of(failedItem, PAN.userId())), ADMIN);
    assertThat(rejected.oaResult().status()).isEqualTo(OaWorkflowResult.Status.REJECTED);
    assertThat(dispatchEmployees(rejected.batchId())).containsExactlyInAnyOrder("12211470", "11101516");
    var next = publishWithEarlyNotice(form, Map.of(omittedProduct(form), DING.userId()));
    assertThat(dispatchEmployees(next)).containsExactly("12211470");
    assertThat(people.current(taskForProduct(failedItem))).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"", "12211470", "11101516", "12211470,11101516"})
  void repeatedDispatchAfterSubmissionUsesLocalProductsRegardlessOfCallbackEmployees(String employees) {
    var form = submittedFixture(1, false);
    var submitted = people.current(form.taskIds().getFirst());
    long item = omittedProduct(form);
    var current = publishWithEarlyNotice(form, Map.of(item, PAN.userId()),
        employees.isEmpty() ? List.of() : List.of(employees.split(",")));
    assertThat(dispatchEmployees(current)).containsExactlyInAnyOrder("12211470", "11101516");
    assertThat(people.current(form.taskIds().getFirst())).isEqualTo(submitted);
    var assigned = people.current(taskForProduct(item)).getFirst();
    assertThat(assigned.userId()).isEqualTo(PAN.userId());
    assertThat(assigned.todoStatus()).isEqualTo("OPEN");
    assertThat(assigned.callbackSequence()).isEqualTo(2);
  }

  @Test void earlyDispatchNoticeOnlyOpensTheNewTechniciansProducts() {
    var form = dispatched(1, false);
    var previous = people.current(form.taskIds().getFirst());
    long item = omittedProduct(form);
    publishWithEarlyNotice(form, Map.of(item, PAN.userId()));

    assertThat(people.current(form.taskIds().getFirst())).isEqualTo(previous);
    var current = people.current(taskForProduct(item)).getFirst();
    assertThat(current.userId()).isEqualTo(PAN.userId());
    assertThat(current.todoStatus()).isEqualTo("OPEN");
    assertThat(current.callbackSequence()).isEqualTo(1);
    assertThat(documents.workbench(form.formId(), DING).tasks()).extracting(t -> t.id())
        .containsExactly(form.taskIds().getFirst());
    assertThat(documents.workbench(form.formId(), PAN).tasks()).extracting(t -> t.id())
        .containsExactly(current.taskId());
  }

  @Test void twoDispatchesToOneTechnicianShareOneLinkAndBothOpenProductsAreSubmittedTogether() {
    var form = dispatched(1, false);
    long first = form.taskIds().getFirst();
    save(first, DING, "2.50");
    var original = people.current(first);
    long item = omittedProduct(form);
    var secondBatch = publishWithEarlyNotice(form, Map.of(item, DING.userId()));
    long second = taskForProduct(item);
    String href = "href=\"http://localhost:5173/collaboration/technical-data/forms/" + form.formId() + "\"";
    for (String batch : List.of(form.dispatchId(), secondBatch)) {
      assertThat(batches.find(batch, false).request().path("remark").asText()).containsOnlyOnce(href);
    }
    assertThat(people.current(first)).isEqualTo(original);
    var desk = documents.workbench(form.formId(), DING);
    assertThat(desk.tasks()).extracting(t -> t.id()).containsExactly(first, second);
    assertThat(desk.progress().totalProducts()).isEqualTo(2);
    assertThat(desk.progress().readyTaskIds()).containsExactly(first);
    save(second, DING, "3.50");
    var submitted = documents.submit(form.formId(), request(form.formId(), DING), DING);
    assertThat(submitted.status()).isEqualTo("SUCCESS");
    assertThat(documents.submitted(form.formId(), submitted.batchId(), DING).tasks())
        .extracting(t -> t.id()).containsExactlyInAnyOrder(first, second);
  }

  @Test void earlyDispatchNoticeKeepsTheSameTechniciansPreviousSubmissionClosed() {
    var form = submittedFixture(1, false);
    long first = form.taskIds().getFirst();
    var previous = people.current(first);
    long item = omittedProduct(form);
    publishWithEarlyNotice(form, Map.of(item, DING.userId()));

    assertThat(people.current(first)).isEqualTo(previous);
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    var current = people.current(taskForProduct(item)).getFirst();
    assertThat(current.todoStatus()).isEqualTo("OPEN");
    assertThat(current.callbackSequence()).isEqualTo(2);
    var desk = documents.workbench(form.formId(), DING);
    assertThat(desk.tasks()).extracting(t -> t.id()).containsExactly(first, current.taskId());
    assertThat(desk.progress().totalProducts()).isEqualTo(1);
    save(current.taskId(), DING, "3.50");
    var submitted = documents.submit(form.formId(), request(form.formId(), DING), DING);
    assertThat(submitted.status()).isEqualTo("SUCCESS");
    assertThat(documents.submitted(form.formId(), submitted.batchId(), DING).tasks())
        .extracting(t -> t.id()).containsExactly(current.taskId());
    assertThat(people.current(first)).isEqualTo(previous);
  }

  @Test void earlyDispatchNoticeCanBeReplayedAfterASeparateBatchWithoutReopeningProducts() {
    var form = submittedFixture(1, false);
    long first = form.taskIds().getFirst();
    long second = omittedProduct(form);
    long third = omittedProduct(form);
    var original = people.current(first);
    publishWithEarlyNotice(form, Map.of(second, DING.userId(), third, PAN.userId()));
    assertThat(people.current(first)).isEqualTo(original);
    var ding = people.current(taskForProduct(second)).getFirst();
    var pan = people.current(taskForProduct(third)).getFirst();
    assertThat(ding.callbackSequence()).isEqualTo(2);
    assertThat(pan.callbackSequence()).isEqualTo(2);
    notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
    assertThat(people.current(first)).isEqualTo(original);
    assertThat(people.current(ding.taskId())).containsExactly(ding);
    assertThat(people.current(pan.taskId())).containsExactly(pan);
  }

  @Test void identicalNoticeForANewReturnMustNotReplayAnotherTechniciansDispatch() {
    var form = submittedFixture(1, false);
    long first = form.taskIds().getFirst();
    long item = omittedProduct(form);
    publishWithEarlyNotice(form, Map.of(item, PAN.userId()));
    long second = taskForProduct(item);
    save(second, PAN, "5.00");
    assertThat(documents.submit(form.formId(), request(form.formId(), PAN), PAN).status()).isEqualTo("SUCCESS");
    notifyWithoutEmployees(form, "COSTING", "回到核算员");
    var previous = people.current(second);
    doAnswer(invocation -> {
      notifyWithoutEmployees(form, "TECHNICAL", "技术补录");
      return returnReceipt(form, "SUCCESS");
    }).when(oa).reject(any());
    assertThat(returns.submit(returnRequest(first, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(people.current(second)).isEqualTo(previous);
    assertThat(jdbc.queryForObject("SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?",
        String.class, "FLOW-" + form.formId())).isEqualTo("TECHNICAL");
  }

  private String publishWithEarlyNotice(Fixture form, Map<Long, Long> owners) {
    return publishWithEarlyNotice(form, owners, List.of());
  }

  private TechnicalDataTaskPublishRequest dispatchRequest(Map<Long, Long> owners) {
    var request = new TechnicalDataTaskPublishRequest();
    request.setRequestId(UUID.randomUUID().toString());
    request.setAccountingMonth(accountingMonth());
    request.setOaFormItemIds(List.copyOf(owners.keySet()));
    request.setAssigneeUserIds(owners.values().stream().distinct().toList());
    request.setProductAssignees(owners);
    request.setCheckFingerprints(owners.keySet().stream().collect(
        java.util.stream.Collectors.toMap(item -> item, item -> "e".repeat(64))));
    return request;
  }

  private String publishWithEarlyNotice(Fixture form, Map<Long, Long> owners, List<String> employees) {
    materialActor();
    doAnswer(call -> {
      ObjectNode body = call.getArgument(0);
      assertThatCode(() -> notifyWorkflow(form, "TECHNICAL", "技术补录", employees))
          .doesNotThrowAnyException();
      return new OaWorkflowResult("dispatch", OaWorkflowResult.Status.SUCCESS, 200, "0", "成功",
          body.path("requestId").asText(), null, 1);
    }).when(oa).submit(any());
    var published = views.publish(dispatchRequest(owners), ADMIN);
    assertThat(published.oaResult().status()).isEqualTo(OaWorkflowResult.Status.SUCCESS);
    success();
    return published.batchId();
  }

  @Test void oneDispatchAllowsConcurrentIndependentSubmissionsAndTwoSeparateRevisions() throws Exception {
    var f = byProduct(2, 1);
    var first = f.taskIds().getFirst();
    var last = f.taskIds().getLast();
    for (long task : f.taskIds()) save(task, task == last ? PAN : DING, "2.5");
    var a = request(f.formId(), DING);
    var b = request(f.formId(), PAN);
    var entered = new CountDownLatch(1);
    var release = new CountDownLatch(1);
    clearInvocations(oa);
    doAnswer(call -> {
      ObjectNode body = call.getArgument(0);
      if ("11101516".equals(body.path("userid").asText())) {
        entered.countDown();
        if (!release.await(12, TimeUnit.SECONDS)) throw new AssertionError("另一位技术员不能独立提交");
      }
      return new OaWorkflowResult("test", OaWorkflowResult.Status.SUCCESS, 200, "0", "成功", "FLOW-" + f.formId(), null, 1);
    }).when(oa).submit(any());
    try (var executor = Executors.newFixedThreadPool(2)) {
      var click = executor.submit(() -> documents.submit(f.formId(), b, PAN));
      try {
        assertThat(entered.await(10, TimeUnit.SECONDS)).isTrue();
        assertThat(documents.workbench(f.formId(), PAN).canSubmit()).isFalse();
        assertThat(documents.workbench(f.formId(), DING).lastSubmission()).isNull();
        assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
        var second = documents.submit(f.formId(), a, DING);
        assertThat(second.status()).isEqualTo("SUCCESS");
        assertThat(batches.messageIds(second.batchId())).hasSize(2);
      } finally { release.countDown(); }
      var result = click.get(10, TimeUnit.SECONDS);
      assertThat(result.status()).isEqualTo("SUCCESS");
      assertThat(batches.messageIds(result.batchId())).hasSize(1);
      assertThat(documents.submit(f.formId(), b, PAN).batchId()).isEqualTo(result.batchId());
    }
    verify(oa, times(2)).submit(any());
    success(); enterCostingNode(f); materialActor(); clearInvocations(oa);
    var targets = List.of(first, last).stream().map(id -> returnRequest(id, "PROFILE").targets().getFirst()).toList();
    assertThat(returns.submit(new TechnicalDataReturnService.Request(UUID.randomUUID().toString(), targets), ADMIN).status())
        .isEqualTo("SUCCESS");
    save(last, PAN, "4");
    assertThat(documents.workbench(f.formId(), PAN).canSubmit()).isTrue();
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    var revisedB = documents.submit(f.formId(), request(f.formId(), PAN), PAN);
    assertThat(batches.messageIds(revisedB.batchId())).hasSize(1);
    // 第二人按退回意见修改，第一人可直接按原内容重交。
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    var revisedA = documents.submit(f.formId(), request(f.formId(), DING), DING);
    assertThat(batches.messageIds(revisedA.batchId())).hasSize(1);
    assertThat(people.current(f.taskIds().get(1)).getFirst().submissionRound()).isEqualTo(1);
  }

  @Test void twoProductsUseOneI03AndDraftIsPrivateAndOverwritten() {
    var f=dispatched(2,true);
    clearInvocations(oa);
    save(f.taskIds().get(0),DING,"1.25");save(f.taskIds().get(0),DING,"2.50");save(f.taskIds().get(1),DING,"3.50");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id IN (SELECT id FROM lp_quote_tech_product WHERE task_id IN (?,?)) AND version_status='DRAFT'",Long.class,f.taskIds().get(0),f.taskIds().get(1))).isEqualTo(2);
    var before=views.detail(f.taskIds().getFirst(),ADMIN);
    assertThat(before.taskStatus()).isEqualTo("PENDING");
    assertThat(before.products().getFirst().profile().unitToolingFee()).isEqualTo("2.5");
    assertThat(before.products().getFirst().currentEditVersionId())
        .isEqualTo(repository.findProducts(f.taskIds().getFirst()).getFirst().getCurrentEditVersionId());
    assertThatThrownBy(() -> save(f.taskIds().getFirst(),PAN,"99")).isInstanceOf(TechnicalDataTaskException.class);
    var product=repository.findProducts(f.taskIds().getFirst()).getFirst();
    var module=repository.findModules(product.getId()).stream().filter(row -> "PROFILE".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(readPolicy.version(product,module,ADMIN,product.getCurrentEditVersionId())).isEqualTo(product.getCurrentEditVersionId());
    assertThatThrownBy(() -> readPolicy.version(product,module,PAN,product.getCurrentEditVersionId())).hasMessageContaining("只能查看");
    var req=request(f.formId(),DING);
    var result=documents.submit(f.formId(),req,DING);
    assertThat(result.status()).isEqualTo("SUCCESS");
    assertThat(documents.submit(f.formId(),req,DING).batchId()).isEqualTo(result.batchId());
    var emptyDetails = JsonNodeFactory.instance.arrayNode();
    verify(oa,times(1)).submit(argThat(body -> body.path("userid").asText().equals("12211470")
        && body.path("remark").asText().lines().count() == 2
        && body.path("remark").asText().lines().allMatch(line -> line.contains("属性非标品") && line.contains("工装费"))
        && !body.path("remark").asText().contains("2.5") && !body.path("remark").asText().contains("3.5")
        && !body.path("remark").asText().contains("元")
        && body.at("/formData/module").asText().equals("workflow")
        && body.at("/formData/dataDetails").equals(emptyDetails)));
    assertThat(batches.find(result.batchId(), false).request().at("/formData/dataDetails")).isEqualTo(emptyDetails);
    assertThat(documents.workbench(f.formId(),PAN).tasks()).hasSize(1);
    assertThat(documents.workbench(f.formId(),PAN).canSubmit()).isFalse();
    assertThat(views.detail(f.taskIds().getFirst(),ADMIN).products().getFirst().profile().unitToolingFee()).isEqualTo("2.5");
    assertThat(views.detail(f.taskIds().get(1),ADMIN).products().getFirst().profile().unitToolingFee()).isEqualTo("3.5");
    assertThat(documents.submitted(f.formId(),result.batchId(),ADMIN).tasks()).hasSize(2);
    assertThatThrownBy(() -> documents.submitted(f.formId(),result.batchId(),PAN)).hasMessageContaining("无权");
    save(f.taskIds().getLast(),PAN,"4.50");
    assertThat(documents.submit(f.formId(),request(f.formId(),PAN),PAN).status()).isEqualTo("SUCCESS");
    verify(oa,times(2)).submit(any());
    assertThat(documents.submitted(f.formId(),result.batchId(),ADMIN).tasks()).hasSize(2);
  }

  @Test void legacyPreparedI03SendsAnEmptyDataDetailsArrayAndPreservesTheSavedRequest() {
    var fixture = dispatched(1, false);
    clearInvocations(oa);
    String batchId = UUID.randomUUID().toString();
    String flowId = "FLOW-" + fixture.formId();
    var previous = JsonNodeFactory.instance.objectNode()
        .put("requestId", flowId).put("userid", "12211470").put("remark", "补录工资资料");
    previous.putObject("otherParams").put("src", "submit");
    previous.putObject("formData").put("module", "workflow").putArray("dataDetails").addObject()
        .put("dataKey", "bjxtdz").put("content", "https://quote.example.test/forms/52");
    new TransactionTemplate(manager).executeWithoutResult(status -> {
      batches.insert(batchId, "I03", fixture.formId(), DING.userId(), batchId, "0".repeat(64));
      batches.prepared(batchId, previous);
    });

    assertThat(delivery.send(batchId).status()).isEqualTo("OA_ACCEPTED");
    var expected = previous.deepCopy();
    expected.withObject("/formData").putArray("dataDetails");
    verify(oa, times(1)).submit(expected);
    assertThat(batches.find(batchId, false).request()).isEqualTo(previous);

    assertThat(delivery.send(batchId).status()).isEqualTo("OA_ACCEPTED");
    verifyNoMoreInteractions(oa);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"SUCCESS","REJECTED","UNKNOWN","EXCEPTION"})
  void earlyTechnicalNoticeCannotReplaceSubmissionReceipt(String receipt) {
    var f=dispatched(2,false);
    for(long task:f.taskIds()) save(task,DING,"2.50");
    clearInvocations(oa);
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL").put("reason","本次技术资料提交说明");
    doAnswer(call -> {
      assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
      for(long task:f.taskIds()) {
        assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("PREPARED");
        assertThat(submissionMapper.selectById(people.current(task).getFirst().latestSubmissionId()).getSubmissionStatus()).isEqualTo("SENDING");
      }
      assertThat(documents.workbench(f.formId(),DING).lastSubmission().status()).isEqualTo("SENDING");
      if("EXCEPTION".equals(receipt)) throw new IllegalStateException("response lost");
      return new OaWorkflowResult("actual-http",OaWorkflowResult.Status.valueOf(receipt),200,
          "SUCCESS".equals(receipt)?"0":"1200390","实际提交回执","FLOW-"+f.formId(),null,1);
    }).when(oa).submit(any());
    var request=request(f.formId(),DING);
    var result=documents.submit(f.formId(),request,DING);
    assertThat(result.status()).isEqualTo("SUCCESS".equals(receipt)?"RETURNED":"EXCEPTION".equals(receipt)?"UNKNOWN":receipt);
    if(!"EXCEPTION".equals(receipt)) assertThat(result.oaResult().callId()).isEqualTo("actual-http");
    for(long task:f.taskIds()) {
      assertThat(people.current(task).getFirst().todoStatus()).isEqualTo(Set.of("SUCCESS","REJECTED").contains(receipt)?"OPEN":"PREPARED");
    }
    assertThat(documents.submit(f.formId(),request,DING).status()).isEqualTo(result.status());
    assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
    verify(oa,times(1)).submit(any());
    if(Set.of("SUCCESS","REJECTED").contains(receipt)) {
      success();
      for(long task:f.taskIds()) save(task,DING,"3.75");
      var resubmitted=documents.submit(f.formId(),request(f.formId(),DING),DING);
      assertThat(resubmitted.status()).isEqualTo("SUCCESS");
      assertThat(views.detail(f.taskIds().getFirst(),DING).products().getFirst().profile().unitToolingFee()).isEqualTo("3.75");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void completeReturnCanBeResubmittedWithOrWithoutSavingTheSameValues(boolean saveAgain) throws Exception {
    var f = submittedFixture(1, true);
    long task = f.taskIds().getFirst();
    var first = submissionMapper.selectById(people.current(task).getFirst().latestSubmissionId());
    assertThat(returns.submit(returnRequest(task, "PROFILE", "NET_LOSS"), ADMIN).status()).isEqualTo("SUCCESS");
    if (saveAgain) {
      save(task, DING, "2.50");
      saveRate(task, "0.3");
    }
    clearInvocations(oa);
    var before = people.current(task);
    var product = repository.findProducts(task).getFirst();
    var modules = repository.findModules(product.getId());
    var view = documents.workbench(f.formId(), DING);
    assertThat(view.canSubmit()).as("退回后资料齐全，原样提交，不要求另存").isTrue();
    assertThat(view.progress().readyTaskIds()).containsExactly(task);
    assertThat(view.progress().pendingInputs()).isEmpty();
    assertThat(people.current(task)).isEqualTo(before);
    assertThat(repository.findProducts(task).getFirst().getRowVersion()).isEqualTo(product.getRowVersion());
    assertThat(repository.findModules(product.getId())).usingRecursiveComparison().isEqualTo(modules);
    verifyNoInteractions(oa);

    var send = new TechnicalDataDocumentSubmissionService.Request(UUID.randomUUID().toString(), view.fingerprint());
    var result = documents.submit(f.formId(), send, DING);
    assertThat(result.status()).isEqualTo("SUCCESS");
    assertThat(documents.submit(f.formId(), send, DING).batchId()).isEqualTo(result.batchId());
    verify(oa, times(1)).submit(any());
    var second = submissionMapper.selectById(people.current(task).getFirst().latestSubmissionId());
    assertThat(second.getPreviousSubmissionId()).isEqualTo(first.getId());
    assertThat(second.getTechnicalVersionId()).isNotEqualTo(first.getTechnicalVersionId());
    assertThat(second.getSubmissionRound()).isEqualTo(2);
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var original = mapper.readTree(first.getContentSnapshotJson());
    var resubmitted = mapper.readTree(second.getContentSnapshotJson());
    assertThat(resubmitted.get("supplements")).isEqualTo(original.get("supplements"));
    assertThat(submissionMapper.selectById(first.getId()).getContentSnapshotJson()).isEqualTo(first.getContentSnapshotJson());
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isFalse();
  }

  @Test void aChangedReturnedDraftCannotBePassedOffAsTheOriginalSubmission() {
    var f = submittedFixture(1, false);
    long task = f.taskIds().getFirst();
    assertThat(returns.submit(returnRequest(task, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    var product = repository.findProducts(task).getFirst();
    var request = request(f.formId(), DING);
    clearInvocations(oa);
    // 模拟已打开页面后草稿被改动，模块仍标为退回。未通过保存校验前不得沿用。
    assertThat(jdbc.update("""
        UPDATE lp_quote_tech_data_version SET product_property='标准品'
        WHERE id=? AND version_status='DRAFT' AND product_property='非标品'
        """, product.getCurrentEditVersionId())).isOne();
    var changed = documents.workbench(f.formId(), DING);
    assertThat(changed.canSubmit()).isFalse();
    assertThat(changed.progress().pendingInputs().get(task)).extracting(input -> input.moduleType()).containsExactly("PROFILE");
    assertThatThrownBy(() -> documents.submit(f.formId(), request, DING)).hasMessageContaining("保存");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, task)).isOne();
    verifyNoInteractions(oa);
  }

  @Test void returnedProductsStayReturnedForOaViewersAndCanBeEditedAndResubmitted() {
    var f=submittedFixture(1,false);long task=f.taskIds().getFirst();
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL").put("reason","请调整金额");
    notices.receive(new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL")),notice.toString());
    var viewer=new TechnicalDataActor(1L,"OA查看人",DING.authorities(),f.formId());
    assertThat(documents.workbench(f.formId(),DING).lastSubmission().status()).isEqualTo("RETURNED");
    assertThat(views.detail(task,viewer).taskStatus()).isEqualTo("PARTIALLY_RETURNED");
    assertThat(views.detail(task,viewer).products().getFirst().productStatus()).isEqualTo("RETURNED");
    assertThat(views.detail(task,DING).taskStatus()).isEqualTo("PARTIALLY_RETURNED");
    save(task,DING,"4.25");
    assertThat(documents.submit(f.formId(),request(f.formId(),DING),DING).status()).isEqualTo("SUCCESS");
  }

  @Test void publicSourceChangingWhileAnotherProductIsPreparedCannotFreezeAnEarlierCheck() {
    var fixture=dispatched(2,false);
    fixture.taskIds().forEach(id->save(id,DING,"2.50"));
    var request=request(fixture.formId(),DING);
    long first=repository.findProducts(fixture.taskIds().getFirst()).getFirst().getId();
    long secondTask=fixture.taskIds().getLast();
    var changed=new java.util.concurrent.atomic.AtomicBoolean();
    doAnswer(call->{
      call.callRealMethod();
      if(Objects.equals(call.getArgument(0),secondTask)) changed.set(true);
      return null;
    }).when(sharedPriceInputs).prepareSharedReference(anyLong(),any());
    when(sourceInspection.preview(any(),any(),any())).thenAnswer(call->{
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest input=call.getArgument(1);
      boolean missing=changed.get() && Objects.equals(input.productId(),first);
      var modules=java.util.Arrays.stream(TechnicalDataModuleType.values()).map(type->
          new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Module(type,
              missing && type==TechnicalDataModuleType.SALARY
                ?com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State.MISSING
                :com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.State.AVAILABLE,
              "CURRENT_SOURCE",missing?"工资来源在准备期间失效":"来源齐全",null,false)).toList();
      return new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse(null,"current","current","current","current",null,modules,List.of(),
          com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Readiness.INCOMPLETE,
          com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Readiness.UNCONFIRMED);
    });
    var before=jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version ORDER BY id");
    clearInvocations(oa);
    assertThatThrownBy(()->documents.submit(fixture.formId(),request,DING)).isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("工资来源在准备期间失效");
    assertThat(changed).isTrue();
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version ORDER BY id")).isEqualTo(before);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I03'",Integer.class,fixture.formId())).isZero();
    verifyNoInteractions(oa);
  }

  @Test void simultaneousClicksSendOnlyOneOaRequest() throws Exception {
    var fixture=dispatched(1,false);
    save(fixture.taskIds().getFirst(),DING,"2.50");
    clearInvocations(oa);
    var entered=new CountDownLatch(1);
    var release=new CountDownLatch(1);
    doAnswer(call -> {
      ObjectNode body=call.getArgument(0);
      entered.countDown();
      if (!release.await(10,TimeUnit.SECONDS)) throw new AssertionError("并发提交未完成");
      return new OaWorkflowResult("test",OaWorkflowResult.Status.SUCCESS,200,"0","成功",body.path("requestId").asText(),null,1);
    }).when(oa).submit(any());
    var request=request(fixture.formId(),DING);
    try (var executor=Executors.newFixedThreadPool(2)) {
      var first=executor.submit(() -> documents.submit(fixture.formId(),request,DING));
      try {
        assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
        var repeated=executor.submit(() -> documents.submit(fixture.formId(),request,DING));
        assertThat(repeated.get(10,TimeUnit.SECONDS).status()).isEqualTo("SENDING");
      } finally {
        release.countDown();
      }
      assertThat(first.get(10,TimeUnit.SECONDS).status()).isEqualTo("SUCCESS");
    }
    verify(oa,times(1)).submit(any());
    assertThat(documents.submit(fixture.formId(),request,DING).status()).isEqualTo("SUCCESS");
    verify(oa,times(1)).submit(any());
  }

  @Test void aReceiptForAnArchivedLineIsRecordedWithoutPublishingThatLineAgain() {
    var f = dispatched(2, false);
    long archived = f.taskIds().getFirst();
    long current = f.taskIds().getLast();
    for (long task : f.taskIds()) save(task, DING, "2.50");
    var prepared = request(f.formId(), DING);
    doAnswer(call -> {
      var body = (ObjectNode) call.getArgument(0);
      jdbc.update("""
          UPDATE lp_quote_tech_product SET active_flag=0,active_lock_key=NULL WHERE task_id=?
          """, archived);
      jdbc.update("""
          UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL,task_status='CANCELLED' WHERE id=?
          """, archived);
      return new OaWorkflowResult("archive-check", OaWorkflowResult.Status.SUCCESS, 200, "0",
          "成功", body.path("requestId").asText(), null, 1);
    }).when(oa).submit(any());
    assertThat(documents.submit(f.formId(), prepared, DING).status()).isEqualTo("SUCCESS");
    assertThat(taskMapper.selectById(archived).getTaskStatus()).isEqualTo("CANCELLED");
    assertThat(taskMapper.selectById(current).getTaskStatus()).isEqualTo("SUBMITTED");
    assertThat(jdbc.queryForObject("""
        SELECT submission_status FROM lp_quote_tech_submission WHERE task_id=?
        """, String.class, archived)).isEqualTo("SENT");
    assertThat(jdbc.queryForObject("""
        SELECT effective_version_id FROM lp_quote_tech_product WHERE task_id=?
        """, Long.class, archived)).isNull();
  }

  @Test void incompleteProductPreventsWholeDocumentSubmission() {
    var f=dispatched(2,false);clearInvocations(oa);save(f.taskIds().getFirst(),DING,"1");
    assertThatThrownBy(() -> documents.submit(f.formId(),request(f.formId(),DING),DING)).hasMessageContaining("版本");
    verifyNoInteractions(oa);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I03'",Long.class,f.formId())).isZero();
  }

  @Test void rejectedSubmissionKeepsOneDraftAndNoVisibleSubmission() {
    var f=dispatched(1,false);save(f.taskIds().getFirst(),DING,"1");clearInvocations(oa);
    doReturn(new OaWorkflowResult("test",OaWorkflowResult.Status.REJECTED,200,"1200302","requestId数据错误","FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var req=request(f.formId(),DING);
    assertThat(documents.submit(f.formId(),req,DING).status()).isEqualTo("REJECTED");
    assertThat(documents.submit(f.formId(),req,DING).status()).isEqualTo("REJECTED");
    verify(oa,times(1)).submit(any());
    assertThat(documents.workbench(f.formId(),DING).canSubmit()).isTrue();
    assertThat(views.detail(f.taskIds().getFirst(),ADMIN).taskStatus()).isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id=(SELECT id FROM lp_quote_tech_product WHERE task_id=?) AND version_status='DRAFT'",Long.class,f.taskIds().getFirst())).isEqualTo(1);
  }

  @Test void unknownResultKeepsFrozenAndNeverResends() {
    var f=dispatched(1,false);save(f.taskIds().getFirst(),DING,"1");clearInvocations(oa);
    doReturn(new OaWorkflowResult("test",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","结果未确认","FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var req=request(f.formId(),DING);
    assertThat(documents.submit(f.formId(),req,DING).status()).isEqualTo("UNKNOWN");
    assertThat(documents.submit(f.formId(),req,DING).status()).isEqualTo("UNKNOWN");
    verify(oa,times(1)).submit(any());
    assertThat(documents.workbench(f.formId(),DING).canSubmit()).isFalse();
    assertThatThrownBy(() -> save(f.taskIds().getFirst(),DING,"99")).hasMessageContaining("未分派给本人");
    assertThat(views.detail(f.taskIds().getFirst(),ADMIN).taskStatus()).isEqualTo("PENDING");
  }

  protected void materialActor() {
    jdbc.update("UPDATE sys_user SET employee_no='11101516' WHERE user_id=1");
    String username=jdbc.queryForObject("SELECT user_name FROM sys_user WHERE user_id=1",String.class);
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
        new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(username,"unused",List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("*:*:*"))));
  }
  @AfterEach void clearActor() { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }

  protected Fixture submittedFixture(int count,boolean extraModule) {
    var fixture=dispatched(count,false,extraModule);
    for(long id:fixture.taskIds()) { save(id,DING,"2.50"); if(extraModule) saveRate(id,"0.3"); }
    assertThat(documents.submit(fixture.formId(),request(fixture.formId(),DING),DING).status()).isEqualTo("SUCCESS");
    enterCostingNode(fixture);
    materialActor(); clearInvocations(oa);
    return fixture;
  }
  private void enterCostingNode(Fixture fixture) {
    jdbc.update("INSERT INTO lp_oa_workflow_state(source_system,environment,workflow_request_id,applied_version,form_version,observed_form_version,state,active_work_items_json) VALUES('HZ_KG_OA_TST','TEST',?,1,1,1,'COSTING',?)",
        "FLOW-"+fixture.formId(),"[{\"workItemId\":\"MATERIAL-1\",\"nodeRole\":\"COSTING\",\"employeeNo\":\"11101516\"}]");
  }

  protected void saveRate(long taskId,String percent) {
    var product=repository.findProducts(taskId).getFirst();
    var req=new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataNetLossSaveRequest();
    req.setExpectedVersion(product.getRowVersion());req.setEntryMode("MANUAL");req.setPercent(percent);
    netLoss.save(product.getId(),req,DING);
  }
  private TechnicalDataReturnService.Request returnRequest(long taskId,String... modules) {
    return new TechnicalDataReturnService.Request(UUID.randomUUID().toString(),List.of(new TechnicalDataReturnService.Target(
        taskId,taskMapper.selectById(taskId).getTaskVersion(),List.of(modules),"请调整填写金额")));
  }

  @Autowired com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService costingSubmissions;

  @Autowired com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationService notices;


  @org.springframework.boot.test.mock.mockito.SpyBean TechnicalBomAbsenceQuery bomAbsence;
  @org.springframework.boot.test.mock.mockito.SpyBean TechnicalDataPublicSourceCheck publicSources;
  @Autowired TechnicalDataCostingSources costingSources;
  @Autowired TechnicalDataAuxiliaryApplicationService auxiliary;
  @Autowired TechnicalDataSolderApplicationService solder;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "true,true"})
  void galleryMaterialsJoinOriginalReturnAndResubmission(boolean rechecked, boolean manualAuxiliary) throws Exception {
    var fixture = dispatched(1,false);
    long form = fixture.formId(), taskId = fixture.taskIds().getFirst();
    var product = repository.findProducts(taskId).getFirst();
    long productId = product.getId();
    String code = product.getMaterialNo(), weld = code + "-W";
    jdbc.update("UPDATE oa_form SET source_business_division='商用部品事业部' WHERE id=?",form);
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,organization_code,material_name,unit,
          shape_attr,main_category_code,active_flag,source_type,import_batch_id)
        VALUES(?,'COMMERCIAL','图库裸品','只','制造件','111001008',1,'EXCEL',?),
              (?,'COMMERCIAL','焊丝','千克','采购件','181811432',1,'EXCEL',?)
        """,code,code,weld,code);
    jdbc.update("UPDATE lp_quote_tech_module SET requirement_reason_code='BARE_BODY_MATERIALS' WHERE product_id=? AND module_type IN ('AUXILIARY','SOLDER')",productId);
    doReturn(new TechnicalBomAbsenceQuery.Result("GALLERY","DRAWING:103","已有电子图库明细")).when(bomAbsence).read(any());
    var context = costingSources.context(product.getOaFormItemId(),accountingMonth());
    var sourceFacts = publicSources.previewDataSources(context, Set.of(TechnicalDataModuleType.AUXILIARY,
        TechnicalDataModuleType.SOLDER, TechnicalDataModuleType.PACKAGE, TechnicalDataModuleType.SALARY));
    assertThat(sourceFacts).hasSize(4).allSatisfy(fact -> assertThat(fact.availability()).as(fact.toString()).isEqualTo(TechnicalDataAvailability.MISSING));
    var required = new TechnicalDataModuleRequirementEvaluator().evaluate(sourceFacts).stream()
        .filter(row -> TechnicalDataGalleryReturnMaterials.MISSING.equals(row.reasonCode())).toList();
    assertThat(required).hasSize(2);
    save(taskId,DING,"2.5");
    assertThat(documents.submit(form,request(form,DING),DING).status()).isEqualTo("SUCCESS");
    jdbc.update("INSERT INTO lp_oa_workflow_state(source_system,environment,workflow_request_id,applied_version,form_version,observed_form_version,state,active_work_items_json) VALUES('HZ_KG_OA_TST','TEST',?,1,1,1,'COSTING',?)",
        "FLOW-"+form,"[{\"workItemId\":\"MATERIAL-1\",\"nodeRole\":\"COSTING\",\"employeeNo\":\"11101516\"}]");
    materialActor();
    if (rechecked) new TransactionTemplate(manager).executeWithoutResult(tx -> requirementRefresh.reconcile(
        product.getOaFormItemId(),accountingMonth(),"210",required));
    var candidates = returns.candidates(List.of(taskId),ADMIN).getFirst();
    assertThat(candidates.modules()).extracting(TechnicalDataReturnService.Module::moduleType)
        .containsExactlyInAnyOrder("PROFILE","AUXILIARY","SOLDER");
    assertThat(people.current(taskId).getFirst().modules()).containsExactly("PROFILE");
    var cmd = returnRequest(taskId,"PROFILE","AUXILIARY","SOLDER");
    assertThat(returns.submit(cmd,ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(returns.submit(cmd,ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(taskId).getFirst().processingModules()).containsExactlyInAnyOrder("PROFILE","AUXILIARY","SOLDER");
    assertThat(auxiliary.get(productId,null,DING).editable()).isTrue();
    assertThat(solder.get(productId,null,DING).editable()).isTrue();
    assertThat(documents.workbench(form,DING).canSubmit()).isFalse();
    var aux = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliarySaveRequest();
    aux.setExpectedVersion(auxiliary.get(productId,null,DING).expectedVersion());
    if (manualAuxiliary) {
      var item = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryItemRequest();
      item.setItemKey("MANUAL_AUXILIARY");
      item.setAmount(new java.math.BigDecimal("0.317"));
      aux.setEntryMode("MANUAL");
      aux.setItems(List.of(item));
    } else {
      var raw = new org.springframework.core.io.ClassPathResource("templates/technical-data/auxiliary.xlsx").getContentAsByteArray();
      var parsed = auxiliary.preview(productId, "辅料.xlsx",raw,DING);
      aux.setEntryMode("UPLOAD"); aux.setFileSha256(parsed.fileSha256());
      aux.setItems(parsed.items().stream().map(row -> {
        var value = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryItemRequest();
        value.setItemKey(row.itemKey()); value.setAmount(row.amountPerProduct()); return value;
      }).toList());
    }
    assertThat(auxiliary.save(productId,aux,DING).issues()).isEmpty();
    assertThat(documents.workbench(form,DING).canSubmit()).isFalse();
    var input = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSolderSaveRequest();
    input.setExpectedVersion(solder.get(productId,null,DING).expectedVersion()); input.setEntryMode("MANUAL");
    var line = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSolderSaveRequest.Item();
    line.setMaterialNo(weld); line.setMaterialFingerprint(solder.material(productId,weld,DING).material().fingerprint());
    line.setQuantityPerProduct(new java.math.BigDecimal("0.001")); input.setItems(List.of(line));
    assertThat(solder.save(productId,input,DING).issues()).isEmpty();
    assertThat(documents.submit(form,request(form,DING),DING).status()).isEqualTo("SUCCESS");
    var submitted = submissionMapper.selectById(people.current(taskId).getFirst().latestSubmissionId());
    assertThat(submitted.getModuleTypesJson()).contains("PROFILE","AUXILIARY","SOLDER");
  }

  @Test void aReturnedTaskDoesNotAcceptConfirmationFromAnEarlierRound() {
    var f = dispatched(1, false);
    long task = f.taskIds().getFirst();
    save(task, DING, "2.5");
    var oldConfirmation = request(f.formId(), DING);
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    enterCostingNode(f);
    materialActor();
    assertThat(returns.submit(returnRequest(task, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    save(task, DING, "4.5");
    assertThatThrownBy(() -> documents.submit(f.formId(), oldConfirmation, DING)).hasMessageContaining("待办范围");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
  }

  @Test void submittingUsesLastSavedContentEvenWhenWorkIsCheckedOrSavedAgain() {
    var fixture = dispatched(1, false);
    long task = fixture.taskIds().getFirst(), form = fixture.formId();
    save(task, DING, "2.5");
    var displayed = request(form, DING);
    save(task, DING, "4.5");
    jdbc.update("UPDATE lp_quote_tech_task SET task_version=task_version+1 WHERE id=?", task);
    assertThat(documents.submit(form, displayed, DING).status()).isEqualTo("SUCCESS");
    assertThat(documents.submit(form, displayed, DING).status()).isEqualTo("SUCCESS");
    assertThat(views.detail(task, ADMIN).products().getFirst().profile().unitToolingFee()).isEqualTo("4.5");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, task)).isOne();
  }

  @Autowired TechnicalDataSharedModules sharedModules;

  @Test void firstEffectiveSubmissionWinsAndAlreadySavedOtherQuoteCanStillSubmit() {
    String code = "SAME-" + IDS.incrementAndGet();
    java.util.function.Consumer<QuoteTechProduct> product = row -> {
      row.setMaterialNo(code);
      jdbc.update("UPDATE oa_form_item SET material_no=? WHERE id=?",code,row.getOaFormItemId());
    };
    var a = dispatched(1,false,false,product);
    long older = a.taskIds().getFirst();
    save(older,DING,"2.5");
    var b = dispatched(1,false,false,product);
    long newer = b.taskIds().getFirst();
    save(newer,DING,"4.5");
    var third = new TechnicalDataSharedModules.Scope(code, IDS.incrementAndGet(), "COMMERCIAL","210",accountingMonth());
    assertThat(sharedModules.find(third,"PROFILE")).isNull();
    assertThat(documents.submit(b.formId(),request(b.formId(),DING),DING).status()).isEqualTo("SUCCESS");
    assertThat(sharedModules.find(third,"PROFILE")).isNull();
    materialActor();
    var tx = new TransactionTemplate(manager);
    notifyWithoutEmployees(b, "COSTING", "本单审批通过");
    tx.executeWithoutResult(status -> costingSubmissions.accept(b.formId(),1L));
    assertThat(sharedModules.find(third,"PROFILE").taskId()).isEqualTo(newer);
    assertThat(views.detail(older,DING).products().getFirst().profile().unitToolingFee()).isEqualTo("2.5");
    save(older,DING,"3.5");
    assertThat(documents.submit(a.formId(),request(a.formId(),DING),DING).status()).isEqualTo("SUCCESS");
    notifyWithoutEmployees(a, "COSTING", "本单审批通过");
    tx.executeWithoutResult(status -> costingSubmissions.accept(a.formId(),1L));
    assertThat(sharedModules.find(third,"PROFILE").taskId()).isEqualTo(newer);
    var olderProduct = views.detail(older,ADMIN).products().getFirst();
    assertThat(olderProduct.profile().unitToolingFee()).isEqualTo("3.5");
    assertThat(views.detail(newer,ADMIN).products().getFirst().profile().unitToolingFee()).isEqualTo("4.5");
    var own = new TechnicalDataSharedModules.Scope(code,olderProduct.oaFormItemId(),"COMMERCIAL","210",accountingMonth());
    assertThat(sharedModules.find(own,"PROFILE").taskId()).isEqualTo(newer);
    assertThat(sharedModules.find(new TechnicalDataSharedModules.Scope(code,third.itemId(),"COMMERCIAL","220",accountingMonth()),"PROFILE")).isNull();
    assertThat(olderProduct.modules()).filteredOn(m->"PROFILE".equals(m.moduleType())).singleElement().satisfies(m->{
      assertThat(m.requirementReason()).contains("先前生效","本单提交已保留");
      assertThat(m.moduleStatus()).isEqualTo("SUBMITTED");
    });
  }

  @Test void freshMissingMaterialIsReturnedToOriginalRecipientInsteadOfAnotherDispatch() {
    var f = submittedFixture(1,false);
    long task = f.taskIds().getFirst();
    var tx=new TransactionTemplate(manager);
    var item = repository.findProducts(task).getFirst().getOaFormItemId();
    tx.executeWithoutResult(status -> requirementRefresh.reconcile(item,accountingMonth(),"210",List.of(
        new TechnicalDataModuleRequirement("PACKAGE", true, "PACKAGE_MISSING","待补包装",
            TechnicalDataAvailability.MISSING,null,java.time.LocalDateTime.now()))));
    assertThatThrownBy(() -> tx.execute(status -> dispatch.prepare(List.of(taskMapper.selectByIdForUpdate(task)),
        102L,Map.of(),UUID.randomUUID().toString(),"c".repeat(64),ADMIN))).hasMessageContaining("退回原技术员");
    assertThat(people.current(task)).singleElement().satisfies(person -> {
      assertThat(person.userId()).isEqualTo(DING.userId());
      assertThat(person.assignmentVersion()).isEqualTo(1);
    });
    verify(oa,never()).submit(any());
  }

  @Autowired TechnicalDataGalleryReturnMaterials materialGaps;
  @Autowired TechnicalDataPackageApplicationService packages;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void openDraftDropsOnlyObsoleteGalleryRecipeAndPreservesRealManufacturingGaps(boolean saved) {
    var f = dispatched(1, false);
    long task = f.taskIds().getFirst();
    var original = people.current(task).getFirst();
    var product = repository.findProducts(task).getFirst();
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1,source_availability='MISSING',
          requirement_reason_code='DRAWING_RECIPE_NEEDED',module_status='PENDING',entry_mode='NONE',
          assignee_user_id=?,assignee_name=?,oa_edit_allowed=1
        WHERE product_id=? AND module_type='MANUFACTURING'
        """, DING.userId(), DING.name(), product.getId());
    people.extendOpenScope(task, DING.userId(), List.of("MANUFACTURING"));
    org.mockito.Mockito.clearInvocations(oa);
    var type = TechnicalDataModuleType.MANUFACTURING;
    var now = java.time.LocalDateTime.now();
    var reason = saved ? "MANUFACTURING_SOURCE_AVAILABLE" : "MANUFACTURING_WAIT_FINANCE";
    doReturn(List.of(new TechnicalDataSourceFact(type, TechnicalDataAvailability.MISSING,
        "MANUFACTURING_RAW_MISSING", "制造件缺料", "DRAWING:307", now)),
        List.of(new TechnicalDataSourceFact(type, TechnicalDataAvailability.ERROR,
        "MANUFACTURING_SOURCE_ERROR", "来源待核实", "DRAWING:307", now)),
        List.of(new TechnicalDataSourceFact(type, saved ? TechnicalDataAvailability.AVAILABLE : TechnicalDataAvailability.UNCONFIRMED,
        reason, "图库由报价核对配方", "DRAWING:307", now)))
        .when(publicSources).previewDataSources(any(), eq(Set.of(type)));
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    assertThat(people.current(task).getFirst().modules()).contains("MANUFACTURING");
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).containsExactly("MANUFACTURING");
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    assertThat(people.current(task).getFirst().modules()).isEqualTo(original.modules());
    var module = repository.findModules(product.getId()).stream()
        .filter(row -> "MANUFACTURING".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(module.getRequiredFlag()).isZero();
    assertThat(module.getAssigneeUserId()).isNull();
    assertThat(module.getRequirementReasonCode()).isEqualTo(reason);
    assertThat(module.getModuleStatus()).isEqualTo(saved ? "NOT_REQUIRED" : "PENDING");
    verify(oa, never()).submit(any());
  }

  @Test void openDraftDropsOnlyTheSupersededSolderAndFreezesItsRemainingScope() {
    var f = dispatched(1, false);
    long task = f.taskIds().getFirst();
    var original = people.current(task).getFirst();
    save(task, DING, "2.50");
    var product = repository.findProducts(task).getFirst();
    long draft = product.getCurrentEditVersionId();
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1,source_availability='MISSING',
          requirement_reason_code='BARE_GALLERY_MATERIAL_MISSING',module_status='READY',current_version_id=?,
          assignee_user_id=?,assignee_name=?,oa_edit_allowed=1
        WHERE product_id=? AND module_type='SOLDER'
        """, draft, DING.userId(), DING.name(), product.getId());
    jdbc.update("UPDATE lp_quote_tech_data_version SET solder_items_json=JSON_OBJECT('entryMode','MANUAL','items',JSON_ARRAY()) WHERE id=?", draft);
    people.extendOpenScope(task, DING.userId(), List.of("SOLDER"));
    var type = TechnicalDataModuleType.SOLDER;
    var now = java.time.LocalDateTime.now();
    doReturn(List.of(new TechnicalDataSourceFact(type, TechnicalDataAvailability.MISSING,
        "BARE_GALLERY_MATERIAL_MISSING", "没有焊料", "DRAWING:313", now)),
        List.of(new TechnicalDataSourceFact(type, TechnicalDataAvailability.ERROR,
        "SOLDER_SOURCE_ERROR", "用量未核实", "DRAWING:313", now)),
        List.of(new TechnicalDataSourceFact(type, TechnicalDataAvailability.AVAILABLE,
        "BOM_SOLDER_AVAILABLE", "已带出焊料", "DRAWING:313", now)))
        .when(publicSources).previewDataSources(any(), eq(Set.of(type)));
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    assertThat(people.current(task).getFirst().modules()).contains("SOLDER");
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).containsExactly("SOLDER");
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    var active = people.current(task).getFirst();
    assertThat(active.id()).isEqualTo(original.id());
    assertThat(active.modules()).isEqualTo(original.modules());
    var module = repository.findModules(product.getId()).stream()
        .filter(row -> "SOLDER".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(module.getRequiredFlag()).isZero();
    assertThat(module.getCurrentVersionId()).isNull();
    assertThat(module.getModuleStatus()).isEqualTo("NOT_REQUIRED");
    assertThat(module.getAssigneeUserId()).isNull();
    assertThat(module.getRequirementReasonCode()).isEqualTo("BOM_SOLDER_AVAILABLE");
    assertThat(jdbc.queryForObject("SELECT solder_items_json FROM lp_quote_tech_data_version WHERE id=?", String.class, draft)).contains("MANUAL");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    var submitted = repository.findProducts(task).getFirst().getLatestSubmittedVersionId();
    assertThat(jdbc.queryForObject("SELECT solder_items_json FROM lp_quote_tech_data_version WHERE id=?", String.class, submitted)).isNull();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"OPEN", "RETURN", "RECHECK", "ALREADY_RETURNED"})
  void existingLinkKeepsTheSameTechnicianAndAllowsPreviouslyHiddenModules(String route) {
    var fixture = dispatched(1, false);
    long task = fixture.taskIds().getFirst(), form = fixture.formId();
    var product = repository.findProducts(task).getFirst();
    long id = product.getId();
    var original = people.current(task).getFirst();
    save(task, DING, "2.50");
    Runnable legacyCheck = () ->jdbc.update("""
        UPDATE lp_quote_tech_module SET requirement_reason_code='SHARED_MODULE_SAVED',
          module_status='PENDING',source_reference='TECH_SHARED:60::',source_availability='UNCONFIRMED'
        WHERE product_id=? AND module_type IN ('PACKAGE','NET_LOSS')
        """, id);
    if (!"ALREADY_RETURNED".equals(route)) legacyCheck.run();
    if (!"OPEN".equals(route)) {
      assertThat(documents.submit(form, request(form, DING), DING).status()).isEqualTo("SUCCESS");
      enterCostingNode(fixture);
      materialActor();
      if ("ALREADY_RETURNED".equals(route)) {
        assertThat(returns.submit(returnRequest(task, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
        legacyCheck.run();
      }
    }
    var context = costingSources.context(product.getOaFormItemId(), accountingMonth());
    var facts = publicSources.previewDataSources(context,
        Set.of(TechnicalDataModuleType.PACKAGE, TechnicalDataModuleType.NET_LOSS));
    assertThat(facts).hasSize(2).allSatisfy(fact ->
        assertThat(fact.availability()).as(fact.toString()).isEqualTo(TechnicalDataAvailability.MISSING));
    if ("RECHECK".equals(route)) {
      new TransactionTemplate(manager).executeWithoutResult(tx -> requirementRefresh.reconcile(
          product.getOaFormItemId(), accountingMonth(), "210", new TechnicalDataModuleRequirementEvaluator().evaluate(facts)));
    }
    if ("RECHECK".equals(route) || "RETURN".equals(route)) {
      assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
      assertThat(returns.candidates(List.of(task), ADMIN).getFirst().modules())
          .extracting(TechnicalDataReturnService.Module::moduleType).containsExactlyInAnyOrder("PROFILE", "PACKAGE", "NET_LOSS");
      assertThat(people.current(task).getFirst().modules()).containsExactly("PROFILE");
      assertThat(returns.submit(returnRequest(task, "PROFILE", "PACKAGE", "NET_LOSS"), ADMIN).status()).isEqualTo("SUCCESS");
    } else {
      assertThat(materialGaps.reconcileOpenDraft(task, DING)).containsExactlyInAnyOrder("PACKAGE", "NET_LOSS");
    }
    assertThat(materialGaps.reconcileOpenDraft(task, DING)).isEmpty();
    var reopened = people.current(task).getFirst();
    assertThat(reopened.id()).isEqualTo(original.id());
    assertThat(reopened.userId()).isEqualTo(DING.userId());
    assertThat(reopened.assignmentVersion()).isEqualTo(original.assignmentVersion());
    assertThat(reopened.processingModules()).containsExactlyInAnyOrder("PROFILE", "PACKAGE", "NET_LOSS");
    assertThat(views.detail(task, DING).products().getFirst().profile().unitToolingFee()).isEqualTo("2.5");
    assertThat(packages.get(id, null, DING).editable()).isTrue();
    assertThat(netLoss.get(id, null, DING).editable()).isTrue();
    assertThatThrownBy(() -> save(task, PAN, "77")).isInstanceOf(TechnicalDataTaskException.class);
    save(task, DING, "3.50");
    var input = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageSaveRequest();
    input.setExpectedVersion(packages.get(id, null, DING).expectedVersion());
    input.setEntryMode(TechnicalDataPackageRules.DIRECT_AMOUNT);
    input.setItems(List.of());
    input.setDirectAmount(new java.math.BigDecimal("2.375"));
    packages.save(id, input, DING);
    saveRate(task, "0.3");
    assertThat(documents.workbench(form, DING).canSubmit()).isTrue();
    assertThat(documents.submit(form, request(form, DING), DING).status()).isEqualTo("SUCCESS");
    var latest = submissionMapper.selectById(people.current(task).getFirst().latestSubmissionId());
    assertThat(latest.getModuleTypesJson()).contains("PROFILE", "PACKAGE", "NET_LOSS");
    assertThat(views.detail(task, ADMIN).products().getFirst().profile().unitToolingFee()).isEqualTo("3.5");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_oa_recipient WHERE task_id=?", Integer.class, task)).isOne();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I02'", Integer.class, form)).isOne();
  }

  @Test void initialAndReturnedTechnicalSubmissionsBothRequireTheirOwnCostingNotice() {
    var f=dispatched(1,false,true);
    long task=f.taskIds().getFirst();save(task,DING,"2.50");saveRate(task,"0.3");
    assertThat(documents.submit(f.formId(),request(f.formId(),DING),DING).status()).isEqualTo("SUCCESS");
    materialActor();
    assertThat(access.quoterNode(f.formId()).workItemId()).startsWith("LOCAL-INITIAL:");
    var tx = new TransactionTemplate(manager);
    assertThatThrownBy(() -> tx.executeWithoutResult(t -> costingSubmissions.beginReview(f.formId(),1L)))
        .hasMessageContaining("待领导审批");
    notifyWithoutEmployees(f, "COSTING", "首次审批通过");
    tx.executeWithoutResult(t -> costingSubmissions.beginReview(f.formId(),1L));
    assertThat(jdbc.queryForObject("SELECT finance_user_id FROM lp_oa_technical_flow WHERE oa_form_id=?",Long.class,f.formId())).isEqualTo(1L);
    assertThat(jdbc.queryForObject("SELECT finance_confirmed_fingerprint FROM lp_oa_technical_flow WHERE oa_form_id=?",String.class,f.formId())).isNull();
    assertThatThrownBy(()->access.requireCostPublication(f.formId())).hasMessageContaining("检查补录内容后点击核算");
    tx.executeWithoutResult(t -> costingSubmissions.accept(f.formId(),1L));
    access.requireCostPublication(f.formId());
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL").put("reason","请核对单件费用");
    notice.putArray("employeeNos").add("12211470");
    notices.receive(new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL")),notice.toString());
    assertThatThrownBy(()->access.requireCostPublication(f.formId())).hasMessageContaining("尚未全部成功提交");
    long item = repository.findProducts(task).getFirst().getOaFormItemId();
    assertThat(gapStatus.forForm(f.formId(),item,"2026-09").getFirst().pendingModules()).containsExactly("PROFILE","NET_LOSS");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    save(task,DING,"4.50");
    assertThat(gapStatus.forForm(f.formId(),item,"2026-09").getFirst().pendingModules()).hasSize(2);
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    assertThat(documents.submit(f.formId(),request(f.formId(),DING),DING).status()).isEqualTo("SUCCESS");
    assertThat(access.quoterNode(f.formId()).workItemId()).startsWith("LOCAL-TECHNICAL:");
    assertThat(gapStatus.forForm(f.formId(),item,"2026-09").getFirst().status()).isEqualTo("WAIT_APPROVAL");
    assertThatThrownBy(() -> tx.executeWithoutResult(t -> costingSubmissions.accept(f.formId(),1L,item)))
        .hasMessageContaining("待领导审批");
    assertThatThrownBy(() -> access.requireCostPublication(f.formId(),item)).hasMessageContaining("待领导审批");
    notifyWithoutEmployees(f, "COSTING", "再次审批通过");
    tx.executeWithoutResult(t -> costingSubmissions.accept(f.formId(),1L));
    access.requireCostPublication(f.formId());
    assertThat(taskMapper.selectById(task).getTaskStatus()).isEqualTo("SUBMITTED");
    assertThat(gapStatus.forForm(f.formId(),item,"2026-09").getFirst().pendingModules()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_workflow_notification WHERE flow_id=(SELECT id FROM lp_oa_workflow_state WHERE workflow_request_id=?)",Long.class,"FLOW-"+f.formId())).isEqualTo(3);
  }

  @Test void restartingFailedReturnShowsTheNewlyRequiredGalleryModulesBeforeSending() {
    var fixture = submittedFixture(1, false);
    long task = fixture.taskIds().getFirst();
    var product = repository.findProducts(task).getFirst();
    doReturn(new OaWorkflowResult("reject", OaWorkflowResult.Status.REJECTED, 200, "1200308",
        "节点不可选", "FLOW-" + fixture.formId(), null, 1)).when(oa).reject(any());
    var failed = returns.submit(returnRequest(task, "PROFILE"), ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    assertThat(failed.canRetry()).isTrue();
    jdbc.update("UPDATE oa_form SET source_business_division='商用部品事业部' WHERE id=?", fixture.formId());
    jdbc.update("UPDATE lp_quote_tech_module SET requirement_reason_code='BARE_BODY_MATERIALS' WHERE product_id=? AND module_type IN ('AUXILIARY','SOLDER')",
        product.getId());
    doReturn(new TechnicalBomAbsenceQuery.Result("GALLERY","DRAWING:103","已有电子图库明细")).when(bomAbsence).read(any());
    var preview = returns.candidates(List.of(task), ADMIN).getFirst();
    assertThat(preview.lastReturn().canRetry()).isFalse();
    var selection = preview.modules().stream().map(TechnicalDataReturnService.Module::moduleType).toList();
    assertThat(selection).containsExactlyInAnyOrder("PROFILE", "AUXILIARY", "SOLDER");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    success();
    assertThat(returns.submit(returnRequest(task, selection.toArray(String[]::new)), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(task).getFirst().processingModules()).containsExactlyInAnyOrder("PROFILE", "AUXILIARY", "SOLDER");
  }

  @Test void failedReturnKeepsSubmittedMaterialsAndOriginalCostAcceptance() {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    notifyWithoutEmployees(f, "COSTING", "本轮已到核算员");
    new TransactionTemplate(manager).executeWithoutResult(tx->costingSubmissions.accept(f.formId(),1L));
    var original=jdbc.queryForMap("SELECT finance_confirmed_fingerprint,finance_confirmed_by,finance_confirmed_at FROM lp_oa_technical_flow WHERE oa_form_id=?",f.formId());
    var versions=jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version ORDER BY id");
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200308","节点不可选","FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    assertThat(costingSubmissions.hasPendingSubmissions(f.formId())).isFalse();
    access.requireCostPublication(f.formId());
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("requestId","FLOW-"+f.formId()).put("eventType","COSTING").put("reason","人工干预");
    notices.receive(new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL")),notice.toString());
    access.requireCostPublication(f.formId());
    assertThat(jdbc.queryForMap("SELECT finance_confirmed_fingerprint,finance_confirmed_by,finance_confirmed_at FROM lp_oa_technical_flow WHERE oa_form_id=?",f.formId())).isEqualTo(original);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version ORDER BY id")).isEqualTo(versions);
    assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
    success();
    assertThat(returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(costingSubmissions.hasPendingSubmissions(f.formId())).isTrue();
    assertThatThrownBy(()->access.requireCostPublication(f.formId())).hasMessageContaining("尚未全部成功提交");
  }

  @Test void unknownReturnPreservesMaterialsButBlocksConcurrentCostPublication() {
    var f=submittedFixture(1,false);
    notifyWithoutEmployees(f, "COSTING", "本轮已到核算员");
    new TransactionTemplate(manager).executeWithoutResult(tx->costingSubmissions.accept(f.formId(),1L));
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","待核实","FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    assertThat(returns.submit(returnRequest(f.taskIds().getFirst(),"PROFILE"),ADMIN).status()).isEqualTo("UNKNOWN");
    assertThat(costingSubmissions.hasPendingSubmissions(f.formId())).isFalse();
    assertThatThrownBy(()->access.requireCostPublication(f.formId())).hasMessageContaining("退回结果尚未确认");
    assertThat(jdbc.queryForObject("SELECT finance_confirmed_fingerprint FROM lp_oa_technical_flow WHERE oa_form_id=?",String.class,f.formId())).isNotBlank();
  }

  @Test void locallyAcceptedDataCanStillBeReturnedBeforeFinalCostSubmission() {
    var f=submittedFixture(1,false);
    notifyWithoutEmployees(f, "COSTING", "本轮已到核算员");
    new TransactionTemplate(manager).executeWithoutResult(tx->costingSubmissions.accept(f.formId(),1L));
    access.requireCostPublication(f.formId());
    verifyNoInteractions(oa);
    assertThat(returns.submit(returnRequest(f.taskIds().getFirst(),"PROFILE"),ADMIN).status()).isEqualTo("SUCCESS");
    assertThatThrownBy(()->access.requireCostPublication(f.formId())).hasMessageContaining("尚未全部成功提交");
    assertThat(jdbc.queryForObject("SELECT finance_confirmed_fingerprint FROM lp_oa_technical_flow WHERE oa_form_id=?",String.class,f.formId())).isNull();
    verify(oa,times(1)).submit(any());
  }

  @Test void costingKeepsOnlyTheUnchangedProductAcceptedAcrossAnActualReturnAndResubmission() {
    var f = submittedFixture(2,true);
    notifyWithoutEmployees(f, "COSTING", "本轮已到核算员");
    long task = f.taskIds().getFirst();
    long first = taskMapper.selectById(task).getOaFormItemId();
    long other = taskMapper.selectById(f.taskIds().getLast()).getOaFormItemId();
    var tx = new TransactionTemplate(manager);
    tx.executeWithoutResult(status -> costingSubmissions.accept(f.formId(),1L,first));
    tx.executeWithoutResult(status -> costingSubmissions.accept(f.formId(),1L,other));
    costingSubmissions.requireAccepted(f.formId());
    var open = Set.of(first, other);
    assertThat(costingSubmissions.publicationIssues(f.formId(),open)).isEmpty();
    assertThat(returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN).status()).isEqualTo("SUCCESS");
    costingSubmissions.requireAccepted(f.formId(),other);
    assertThat(costingSubmissions.publicationIssues(f.formId(),open)).isEqualTo(Map.of(first, PublicationIssue.NOT_SUBMITTED));
    assertThatThrownBy(() -> costingSubmissions.requireAccepted(f.formId(),first)).hasMessageContaining("尚未全部成功提交");
    assertThatThrownBy(() -> costingSubmissions.requireAccepted(f.formId())).hasMessageContaining("尚未全部成功提交");
    saveRate(task,"0.9");
    save(task,DING,"9.99");
    assertThat(documents.submit(f.formId(),request(f.formId(),DING),DING).status()).isEqualTo("SUCCESS");
    costingSubmissions.requireAccepted(f.formId(),other);
    assertThat(costingSubmissions.publicationIssues(f.formId(),open)).isEqualTo(Map.of(first, PublicationIssue.AWAITING_APPROVAL));
    assertThatThrownBy(() -> costingSubmissions.requireAccepted(f.formId(),first)).hasMessageContaining("待领导审批");
    notifyWithoutEmployees(f, "COSTING", "退回款再次通过");
    assertThat(costingSubmissions.publicationIssues(f.formId(),open)).isEqualTo(Map.of(first, PublicationIssue.CHANGED));
    assertThatThrownBy(() -> costingSubmissions.requireAccepted(f.formId(),first)).hasMessageContaining("点击核算");
    tx.executeWithoutResult(status -> costingSubmissions.accept(f.formId(),1L,first));
    costingSubmissions.requireAccepted(f.formId());
    assertThat(costingSubmissions.publicationIssues(f.formId(),open)).isEmpty();
  }

  @Test void returnEntireProductThenResubmitAndPreserveOtherProductAndHistory() {
    var f=submittedFixture(2,true);long task=f.taskIds().getFirst();
    notifyWithoutEmployees(f, "COSTING", "初次审批");
    var before=repository.findProducts(task).getFirst();
    long oldProfile=repository.findModules(before.getId()).stream().filter(m->"PROFILE".equals(m.getModuleType())).findFirst().orElseThrow().getCurrentVersionId();
    assertThat(gapStatus.forForm(f.formId(), before.getOaFormItemId(), "2026-09").getFirst().pendingModules()).isEmpty();
    assertThatThrownBy(() -> returns.submit(returnRequest(task,"PROFILE"), ADMIN)).hasMessageContaining("按产品退回全部");
    verifyNoInteractions(oa);
    var req=returnRequest(task,"PROFILE","NET_LOSS");
    var result=returns.submit(req,ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    assertThat(returns.submit(req,ADMIN).batchId()).isEqualTo(result.batchId());
    assertThat(returns.status(result.batchId(),ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa,times(1)).submit(argThat(body->body.path("remark").asText().contains("退回修改")
        && body.path("userid").asText().equals("11101516")
        && body.at("/formData/dataDetails/0/dataOptions/0/optionId").asText().equals("12211470")));
    assertThat(people.current(task).getFirst().processingModules()).containsExactly("PROFILE","NET_LOSS");
    assertThat(repository.findProducts(task).getFirst().getCurrentEditVersionId()).isEqualTo(before.getCurrentEditVersionId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id=? AND version_status IN ('DRAFT','VOIDED')",Long.class,before.getId())).isEqualTo(1);

    assertThat(people.current(f.taskIds().getLast()).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(DING.canEditModule(taskMapper.selectById(task),repository.findModules(before.getId()).stream().filter(m->"PROFILE".equals(m.getModuleType())).findFirst().orElseThrow())).isTrue();
    assertThat(netLoss.get(before.getId(),null,DING).editable()).isTrue();
    assertThat(gapStatus.forForm(f.formId(), before.getOaFormItemId(), "2026-09").getFirst().pendingModules()).containsExactly("PROFILE","NET_LOSS");
    var untouched = repository.findProducts(f.taskIds().getLast()).getFirst();
    assertThat(gapStatus.forForm(f.formId(), untouched.getOaFormItemId(), "2026-09").getFirst().pendingModules()).isEmpty();
    saveRate(task,"0.9");
    assertThat(jdbc.queryForObject("SELECT version_status FROM lp_quote_tech_data_version WHERE id=?",String.class,oldProfile)).isEqualTo("SUBMITTED");
    save(task,DING,"9.99");
    assertThat(views.detail(task,ADMIN).products().getFirst().profile().unitToolingFee()).isEqualTo("9.99");
    assertThat(jdbc.queryForObject("SELECT product_fees_json FROM lp_quote_tech_data_version WHERE id=?",String.class,oldProfile)).contains("2.5");
    assertThat(documents.workbench(f.formId(),DING).canSubmit()).isTrue();
    var resubmit=documents.submit(f.formId(),request(f.formId(),DING),DING);
    assertThat(resubmit.status()).isEqualTo("SUCCESS");
    assertThat(documents.submitted(f.formId(),resubmit.batchId(),ADMIN).tasks()).hasSize(1);
    var current=people.current(task).getFirst();
    assertThat(submissionMapper.selectById(current.latestSubmissionId()).getModuleTypesJson()).contains("PROFILE","NET_LOSS");
    assertThat(gapStatus.forForm(f.formId(), before.getOaFormItemId(), "2026-09").getFirst().status()).isEqualTo("WAIT_APPROVAL");
    assertThat(gapStatus.forForm(f.formId(), untouched.getOaFormItemId(), "2026-09").getFirst().pendingModules()).isEmpty();
    notifyWithoutEmployees(f, "COSTING", "退回后审批");
    assertThat(gapStatus.forForm(f.formId(), before.getOaFormItemId(), "2026-09").getFirst().pendingModules()).isEmpty();
    assertThat(returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(gapStatus.forForm(f.formId(), before.getOaFormItemId(), "2026-09").getFirst().pendingModules()).hasSize(2);
    saveRate(task,"0.8");
    assertThat(documents.submit(f.formId(),request(f.formId(),DING),DING).status()).isEqualTo("SUCCESS");
  }

  @Test void rejectedReturnPreservesSubmissionAndOnlyNewExplicitRequestRetries() {
    var f=submittedFixture(1,false);long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("test",OaWorkflowResult.Status.REJECTED,200,"200031","没有查询到对应人员信息","FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var req=returnRequest(task,"PROFILE");
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("REJECTED");
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("REJECTED");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(taskMapper.selectById(task).getTaskStatus()).isEqualTo("SUBMITTED");
    assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
    verify(oa,times(1)).submit(any());
    success();assertThat(returns.submit(returnRequest(task,"PROFILE"),ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa,times(2)).submit(any());
  }

  @Test void unknownReturnNeverReopensOrResendsEvenWithNewKey() {
    var f=submittedFixture(1,false);long task=f.taskIds().getFirst();
    notifyWithoutEmployees(f, "COSTING", "本轮已到核算员");
    doReturn(new OaWorkflowResult("test",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","结果未确认","FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var req=returnRequest(task,"PROFILE");
    var result=returns.submit(req,ADMIN);assertThat(result.status()).isEqualTo("UNKNOWN");
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("UNKNOWN");
    assertThat(returns.status(result.batchId(),ADMIN).status()).isEqualTo("UNKNOWN");
    assertThatThrownBy(()->returns.submit(returnRequest(task,"PROFILE"),ADMIN)).hasMessageContaining("结果尚未确认");
    assertThat(views.detail(task,ADMIN).taskStatus()).isEqualTo("RETURN_PENDING");
    assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
    assertThatThrownBy(()->access.requireCostPublication(f.formId())).hasMessageContaining("退回结果尚未确认");
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL").put("reason","不能确认第一步未知结果");
    notice.putArray("employeeNos").add("12211470");
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    assertThatThrownBy(()->notices.receive(peer,notice.toString())).hasMessageContaining("退回人员尚未确认成功");
    assertThat(returns.status(result.batchId(),ADMIN).status()).isEqualTo("UNKNOWN");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    verify(oa,times(1)).submit(any());
    verify(oa,never()).reject(any());
  }

  @Test void originalQuoterCanConfirmUnknownPeopleOnceAndOnlyDeliverTheSecondStep() {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("people-unknown",OaWorkflowResult.Status.UNKNOWN,200,"MISSING_REQUEST_ID",
        "回执缺少requestId","FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var result=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    assertThatThrownBy(()->returns.confirmPeople(result.batchId(),result.attempt(),"已核实",DING)).hasMessageContaining("原报价员");
    assertThatThrownBy(()->returns.confirmPeople(result.batchId(),result.attempt()," ",ADMIN)).hasMessageContaining("依据");
    assertThatThrownBy(()->returns.confirmPeople(result.batchId(),result.attempt()+1,"已核实",ADMIN)).hasMessageContaining("请刷新");
    verify(oa,never()).reject(any());
    var confirmed=returns.confirmPeople(result.batchId(),result.attempt(),"在OA核对丁云龙工号更新成功",ADMIN);
    assertThat(confirmed.status()).isEqualTo("SUCCESS");
    assertThat(returns.confirmPeople(result.batchId(),result.attempt(),"重复点击",ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(task).getFirst().processingModules()).containsExactly("PROFILE","NET_LOSS");
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
    var saved=jdbc.queryForObject("SELECT people_result_json FROM lp_oa_technical_batch WHERE id=?",String.class,result.batchId());
    assertThat(saved).contains("MANUAL_CONFIRMED", "MISSING_REQUEST_ID", "manualConfirmation", "在OA核对丁云龙工号更新成功");
    save(task,DING,"9.99");
  }

  @Test void manualConfirmationStillRequiresAnUnchangedOriginalQuoterNode() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("unknown",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","未确认",
        "FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var result=returns.submit(returnRequest(task,"PROFILE"),ADMIN);
    jdbc.update("UPDATE lp_oa_quote_document SET source_version=source_version+1 WHERE oa_form_id=?",f.formId());
    assertThatThrownBy(()->returns.confirmPeople(result.batchId(),result.attempt(),"核实成功",ADMIN)).hasMessageContaining("暂停办理");
    verify(oa,never()).reject(any());
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
  }

  @Test void staleVersionCrossDocumentAndTechnicalActorCannotReturn() {
    var first=submittedFixture(1,false);var second=submittedFixture(1,false);
    var req=returnRequest(first.taskIds().getFirst(),"PROFILE");
    assertThatThrownBy(()->returns.submit(req,DING)).hasMessageContaining("无权");
    jdbc.update("UPDATE lp_quote_tech_task SET task_version=task_version+1 WHERE id=?",first.taskIds().getFirst());
    assertThatThrownBy(()->returns.submit(req,ADMIN)).hasMessageContaining("已变化");
    var a=returnRequest(first.taskIds().getFirst(),"PROFILE").targets().getFirst();
    var b=returnRequest(second.taskIds().getFirst(),"PROFILE").targets().getFirst();
    assertThatThrownBy(()->returns.submit(new TechnicalDataReturnService.Request("mixed",List.of(a,b)),ADMIN)).hasMessageContaining("同一张");
    assertThat(people.current(first.taskIds().getFirst()).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    verifyNoInteractions(oa);
  }

  @Test void simultaneousReturnClicksKeepPendingReadonlyAndSendOnlyOnce() throws Exception {
    var f=submittedFixture(1,false);long task=f.taskIds().getFirst();var req=returnRequest(task,"PROFILE");
    var entered=new CountDownLatch(1);var finish=new CountDownLatch(1);
    doAnswer(call->{entered.countDown();assertThat(finish.await(10,TimeUnit.SECONDS)).isTrue();
      return new OaWorkflowResult("test",OaWorkflowResult.Status.SUCCESS,200,"0","success","FLOW-"+f.formId(),null,1);
    }).when(oa).submit(any());
    try(var executor=Executors.newSingleThreadExecutor()) {
      var first=executor.submit(()->{materialActor();try{return returns.submit(req,ADMIN);}finally{clearActor();}});
      assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
      try {
        assertThat(returns.submit(req,ADMIN).status()).isEqualTo("SENDING");
        assertThat(views.detail(task,ADMIN).taskStatus()).isEqualTo("RETURN_PENDING");
        assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
      } finally {finish.countDown();}
      assertThat(first.get(10,TimeUnit.SECONDS).status()).isEqualTo("SUCCESS");
    }
    verify(oa,times(1)).submit(any());
  }

  @Test void successfulReceiptCannotReopenClosedWorkflow() {
    var f=submittedFixture(1,false);long task=f.taskIds().getFirst();
    doAnswer(call->{jdbc.update("UPDATE lp_oa_workflow_state SET state='CANCELLED' WHERE workflow_request_id=?","FLOW-"+f.formId());
      return new OaWorkflowResult("test",OaWorkflowResult.Status.SUCCESS,200,"0","success","FLOW-"+f.formId(),null,1);
    }).when(oa).reject(any());
    assertThatThrownBy(()->returns.submit(returnRequest(task,"PROFILE"),ADMIN)).hasMessageContaining("尚未开放编辑");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
  }

  @Test void originalMainDataNodeAllowsHistoricalQuotationReturnWithoutRepush() {
    var f = submittedFixture(1, false);
    long form = f.formId();
    var payload = new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode().put("requestId", "FLOW-" + form)
        .put("formNo", "FI-SC-005-CHAIN-" + form).put("processCode", "FI-SC-005");
    payload.withObject("/mainData").put("rejectNodeid", "1313853632869564681");
    jdbc.update("""
        INSERT INTO lp_oa_integration_message
          (source_system,environment,direction,request_id,interface_type,schema_version,
           occurred_at,raw_payload,payload_hash,allowed_business_units,status,result_json)
        VALUES ('HZ_KG_OA_TST','TEST','INBOUND',?,'QUOTE_REQUEST',3,NOW(),?,SHA2(?,256),'COMMERCIAL',
          'PROCESSED',JSON_OBJECT('data',JSON_OBJECT('quoteId',?,'status','SUCCEEDED')))
        """, "FLOW-" + form, payload.toString(), payload.toString(), Long.toString(form));
    jdbc.update("""
        UPDATE lp_oa_quote_document SET reject_to_node_id=NULL,latest_message_id=(
          SELECT id FROM lp_oa_integration_message WHERE source_system='HZ_KG_OA_TST'
            AND environment='TEST' AND direction='INBOUND' AND request_id=?)
        WHERE oa_form_id=?
        """, "FLOW-" + form, form);
    var result = returns.submit(returnRequest(f.taskIds().getFirst(), "PROFILE"), ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    var order = inOrder(oa);
    order.verify(oa).submit(argThat(body -> "save".equals(body.at("/otherParams/src").asText())));
    order.verify(oa).reject(argThat(body -> body.path("RejectToNodeid").asText().equals("1313853632869564681")
        && body.path("requestId").asText().equals("FLOW-" + form)));
  }

  @Test void missingSourceRejectionNodeStopsBeforeAnyOaCallOrTaskFreeze() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    jdbc.update("UPDATE lp_oa_quote_document SET reject_to_node_id=NULL WHERE oa_form_id=?",f.formId());
    assertThatThrownBy(()->returns.submit(returnRequest(task,"PROFILE"),ADMIN)).hasMessageContaining("rejectNodeid");
    verifyNoInteractions(oa);
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I05'",Long.class,f.formId())).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "批量品,1334220389403738114", "新品,000012345", "衍生品,NODE-FROM-REQUEST",
      "批量品,000012345", "新品,NODE-FROM-REQUEST", "衍生品,1334220389403738114"})
  void srReturnUsesSavedDemandNodeRegardlessOfBusinessType(String businessType, String expectedNode) {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    jdbc.update("UPDATE oa_form SET process_code='FI-SR-005' WHERE id=?",f.formId());
    jdbc.update("UPDATE lp_oa_quote_document SET reject_to_node_id=? WHERE oa_form_id=?",expectedNode,f.formId());
    jdbc.update("INSERT INTO lp_oa_form_header_extra_field(oa_form_id,business_unit_type,field_code,field_name,field_value,value_type,source_field_path) VALUES(?,'COMMERCIAL','ywlx','业务类型',?,'TEXT','mainData.ywlx')",f.formId(),businessType);
    var request=returnRequest(task,"PROFILE");
    var result=returns.submit(request,ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    var order=inOrder(oa);
    order.verify(oa).submit(argThat(body->body.at("/otherParams/src").asText().equals("save")));
    order.verify(oa).reject(argThat(body->body.path("RejectToNodeid").asText().equals(expectedNode)
        && body.path("RejectToType").asText().equals("0")
        && body.path("requestId").asText().equals("FLOW-"+f.formId())
        && !body.has("rejectNodeid")));
    verifyNoMoreInteractions(oa);
    assertThat(views.detail(task,DING).products().getFirst().productStatus()).isEqualTo("RETURNED");
    assertThat(jdbc.queryForObject("SELECT reject_to_node_id FROM lp_oa_quote_document WHERE oa_form_id=?",String.class,f.formId())).isEqualTo(expectedNode);
    assertThat(returns.submit(request,ADMIN).batchId()).isEqualTo(result.batchId());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.NullAndEmptySource
  @org.junit.jupiter.params.provider.ValueSource(strings={"批量品", "新品"})
  void srReturnCannotGuessNodeWhenDemandDidNotProvideIt(String businessType) {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    jdbc.update("UPDATE oa_form SET process_code='FI-SR-005' WHERE id=?",f.formId());
    jdbc.update("UPDATE lp_oa_quote_document SET reject_to_node_id=NULL WHERE oa_form_id=?",f.formId());
    if (businessType != null) {
      jdbc.update("INSERT INTO lp_oa_form_header_extra_field(oa_form_id,business_unit_type,field_code,field_name,field_value) VALUES(?,'COMMERCIAL','ywlx','业务类型',?)",f.formId(),businessType);
    }
    assertThatThrownBy(()->returns.submit(returnRequest(task,"PROFILE"),ADMIN)).hasMessageContaining("rejectNodeid");
    verifyNoInteractions(oa);
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I05'",Long.class,f.formId())).isZero();
  }

  @org.springframework.boot.test.mock.mockito.SpyBean TechnicalDataQuoteSourceReader returnSources;

  private long omittedProduct(Fixture f) {
    long item = IDS.incrementAndGet();
    jdbc.update("""
        INSERT INTO oa_form_item(id,oa_form_id,seq,material_no,product_name,sunl_model,business_unit_type,deleted)
        VALUES(?,?,?,?,'追加产品',?,'COMMERCIAL',0)
        """, item, f.formId(), item, "P" + item, "PMM-NATIVE-" + item);
    stubReturnSource(f.formId(), item, true);
    return item;
  }

  private void stubReturnSource(long form, long item, boolean gap) {
    stubReturnSource(form, item, gap, accountingMonth());
  }

  private void stubReturnSource(long form, long item, boolean gap, String month) {
    var product = new TechnicalDataProductSource(form, "FI-SC-005-CHAIN-" + form, item, "line-" + item, 1,
        "P" + item, "追加产品", "PMM-NATIVE-" + item, null, null, false, java.math.BigDecimal.TEN,
        "只", "大包装", "COMMERCIAL", "210", "COMMERCIAL");
    var now = java.time.LocalDateTime.now();
    var facts = TechnicalDataModuleType.orderedCodes().stream().map(code -> new TechnicalDataSourceFact(
        TechnicalDataModuleType.valueOf(code), gap && "PROFILE".equals(code)
            ? TechnicalDataAvailability.MISSING : TechnicalDataAvailability.AVAILABLE,
        "TEST", "测试来源", null, now)).toList();
    var check = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse(
        item, month, "e".repeat(64), now, new TechnicalDataModuleRequirementEvaluator().evaluate(facts),
        null, List.of());
    doReturn(new TechnicalDataQuoteSourceReader.Source(product, facts, check))
        .when(returnSources).lockAndRead(item, month);
  }

  private TechnicalDataReturnService.Request appendRequest(long task, boolean returnOriginal, long... items) {
    var owner = people.current(task).getFirst();
    Map<Long, String> checks = new TreeMap<>();
    for (long item : items) checks.put(item, "e".repeat(64));
    return new TechnicalDataReturnService.Request(UUID.randomUUID().toString(),
        returnOriginal ? returnRequest(task, "PROFILE").targets() : List.of(),
        new TechnicalDataReturnAdditions.Selection(owner.id(), owner.latestSubmissionId(), checks, "请补漏选产品"));
  }

  private long taskForProduct(long item) {
    return jdbc.queryForObject("SELECT id FROM lp_quote_tech_task WHERE oa_form_item_id=? AND active_flag=1",
        Long.class, item);
  }

  private void notifyDing(Fixture f) {
    var event = JsonNodeFactory.instance.objectNode().put("requestId", "FLOW-" + f.formId())
        .put("eventType", "TECHNICAL").put("reason", "办理技术资料");
    event.putArray("employeeNos").add("12211470");
    var peer = new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST", "TEST", Set.of("COMMERCIAL"));
    assertThat(notices.receive(peer, event.toString()).path("code").asText()).isEqualTo("0");
  }

  @Test void onlyAppendedProductsOpenOnceOnOriginalFormForTheChosenTechnician() {
    var f = dispatched(2, true);
    long a = f.taskIds().getFirst(), other = f.taskIds().getLast();
    save(a, DING, "1"); save(f.taskIds().get(1), DING, "2"); save(other, PAN, "3");
    documents.submit(f.formId(), request(f.formId(), DING), DING);
    documents.submit(f.formId(), request(f.formId(), PAN), PAN);
    enterCostingNode(f);
    materialActor(); clearInvocations(oa);
    var original = f.taskIds().stream().map(people::current).toList();
    long c = omittedProduct(f), d = omittedProduct(f);
    var req = appendRequest(a, false, c, d);
    var wrong = new TechnicalDataReturnService.Request(UUID.randomUUID().toString(),
        returnRequest(other, "PROFILE").targets(), req.addition());
    assertThatThrownBy(() -> returns.submit(wrong, ADMIN)).hasMessageContaining("同一位原技术员");
    verifyNoInteractions(oa);
    var result = returns.submit(req, ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    var newTasks = List.of(taskForProduct(c), taskForProduct(d));
    assertThat(returns.submit(req, ADMIN).batchId()).isEqualTo(result.batchId());
    var changed = new TechnicalDataReturnService.Request(req.requestKey(), List.of(), appendRequest(a, false, c).addition());
    assertThatThrownBy(() -> returns.submit(changed, ADMIN)).hasMessageContaining("同一退回编号");
    verify(oa).submit(argThat(body -> body.at("/otherParams/src").asText().equals("save")
        && body.at("/formData/dataDetails/0/dataOptions").size() == 1));
    verify(oa).reject(argThat(body -> body.path("requestId").asText().equals("FLOW-" + f.formId())));
    verifyNoMoreInteractions(oa);
    notifyDing(f);
    assertThat(f.taskIds().stream().map(people::current).toList()).isEqualTo(original);
    assertThat(documents.workbench(f.formId(), DING).tasks()).extracting(row -> row.id())
        .containsExactlyInAnyOrder(a, f.taskIds().get(1), newTasks.getFirst(), newTasks.getLast());
    assertThatThrownBy(() -> save(a, DING, "99")).hasMessageContaining("未分派");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isFalse();
    assertThatThrownBy(() -> save(newTasks.getFirst(), PAN, "99")).hasMessageContaining("未分派");
    for (long added : newTasks) save(added, DING, "5.00");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    notifyDing(f);
    assertThat(f.taskIds().stream().map(people::current).toList()).isEqualTo(original);
    for (long added : newTasks) assertThat(people.current(added).getFirst().todoStatus()).isEqualTo("SUBMITTED");
  }

  @Test void unchangedReturnedProductMayAccompanyNewDataWithoutResavingAnyOriginalModule() throws Exception {
    var f = submittedFixture(2, false);
    long a = f.taskIds().getFirst(), b = f.taskIds().getLast();
    var bBefore = people.current(b);
    var prior = submissionMapper.selectById(people.current(a).getFirst().latestSubmissionId());
    long c = omittedProduct(f);
    var result = returns.submit(appendRequest(a, true, c), ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    notifyDing(f);
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isFalse();
    save(taskForProduct(c), DING, "4.50");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    var current = submissionMapper.selectById(people.current(a).getFirst().latestSubmissionId());
    assertThat(current.getId()).isNotEqualTo(prior.getId());
    assertThat(current.getPreviousSubmissionId()).isEqualTo(prior.getId());
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var before = mapper.readTree(prior.getContentSnapshotJson());
    var after = mapper.readTree(current.getContentSnapshotJson());
    assertThat(after.at("/supplements/productFees/unitToolingFee").asDouble()).isEqualTo(2.5);
    ((ObjectNode) after.at("/details/modules/0")).set("moduleStatus", before.at("/details/modules/0/moduleStatus"));
    assertThat(after).isEqualTo(before);
    assertThat(submissionMapper.selectById(prior.getId()).getContentSnapshotJson()).isEqualTo(prior.getContentSnapshotJson());
    assertThat(people.current(b)).isEqualTo(bBefore);
  }

  private OaWorkflowResult returnReceipt(Fixture f, String status) {
    return new OaWorkflowResult("return-test", OaWorkflowResult.Status.valueOf(status),
        200, "SUCCESS".equals(status) ? "0" : "1200504", "隔离退回回执", "FLOW-" + f.formId(), null, 1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"SUCCESS", "REJECTED", "UNKNOWN"})
  void earlyTechnicalNoticeCannotOpenOriginalProductsDuringAnAddition(String receipt) {
    var f = submittedFixture(2, false);
    long a = f.taskIds().getFirst(), c = omittedProduct(f);
    var original = f.taskIds().stream().map(people::current).toList();
    var req = appendRequest(a, false, c);
    doAnswer(invocation -> {
      notifyDing(f);
      notifyDing(f);
      assertThat(people.current(taskForProduct(c))).isEmpty();
      assertThat(f.taskIds().stream().map(people::current).toList()).isEqualTo(original);
      return returnReceipt(f, receipt);
    }).when(oa).reject(any());
    var result = returns.submit(req, ADMIN);
    String status = "REJECTED".equals(receipt) ? "RETURN_FAILED" : receipt;
    assertThat(result.status()).isEqualTo(status);
    assertThat(returns.submit(req, ADMIN).status()).isEqualTo(status);
    assertThat(f.taskIds().stream().map(people::current).toList()).isEqualTo(original);
    long added = taskForProduct(c);
    if ("SUCCESS".equals(receipt)) {
      assertThat(people.current(added).getFirst().todoStatus()).isEqualTo("OPEN");
      save(added, DING, "8");
    } else {
      assertThat(people.current(added)).isEmpty();
      var pending = returns.candidates(List.of(a), ADMIN).getFirst().lastReturn();
      assertThat(pending.batchId()).isEqualTo(result.batchId());
      assertThat(pending.added()).extracting(TechnicalDataReturnAdditions.Added::taskId).containsExactly(added);
      assertThat(pending.canRetry()).isEqualTo("REJECTED".equals(receipt));
    }
    verify(oa).submit(any()); verify(oa).reject(any());
    assertThat(jdbc.queryForList("""
        SELECT status FROM lp_oa_integration_message WHERE technical_batch_id=? AND direction='INBOUND'
        """, String.class, result.batchId())).containsExactly(switch (receipt) {
          case "SUCCESS" -> "PROCESSED"; case "REJECTED" -> "REJECTED"; default -> "WAITING_HANDLER";
        });
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void failedAdditionContinuesOnlyOnceAndSupportsChangingReason(boolean revise) {
    var f = submittedFixture(1, false);
    long a = f.taskIds().getFirst(), c = omittedProduct(f);
    var original = people.current(a);
    doReturn(returnReceipt(f, "REJECTED")).when(oa).reject(any());
    var failed = returns.submit(appendRequest(a, false, c), ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    long added = taskForProduct(c);
    var retry = returns.candidates(List.of(a), ADMIN).getFirst();
    assertThat(retry.returnReason()).isNull();
    assertThat(retry.lastReturn().added().getFirst().anchorRecipientId()).isEqualTo(original.getFirst().id());
    assertThat(people.current(added)).isEmpty();
    assertThatThrownBy(() -> returns.retryRejection(failed.batchId(), 2,
        List.of(new TechnicalDataReturnService.Reason(a, "换掉本次产品")), ADMIN)).hasMessageContaining("不能更换产品");
    success();
    String reason = revise ? "请补资料，新说明" : "请补漏选产品";
    var edits = List.of(new TechnicalDataReturnService.Reason(added, reason));
    var retried = returns.retryRejection(failed.batchId(), 2, edits, ADMIN);
    assertThat(retried.status()).isEqualTo("SUCCESS");
    assertThat(returns.retryRejection(failed.batchId(), 2, edits, ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(added).getFirst().returnReason()).isEqualTo(reason);
    assertThat(people.current(a)).isEqualTo(original);
    verify(oa, times(revise ? 2 : 1)).submit(any());
    verify(oa, times(2)).reject(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void failedAdditionCanBeReplacedWithoutLosingOrDuplicatingTheProduct(boolean peopleStep) {
    var f = submittedFixture(1, false);
    long a = f.taskIds().getFirst(), c = omittedProduct(f);
    var original = people.current(a);
    if (peopleStep) doReturn(returnReceipt(f, "REJECTED")).when(oa).submit(any());
    else doReturn(returnReceipt(f, "REJECTED")).when(oa).reject(any());
    var failed = returns.submit(appendRequest(a, false, c), ADMIN);
    assertThat(failed.status()).isEqualTo(peopleStep ? "REJECTED" : "RETURN_FAILED");
    long task = taskForProduct(c);
    assertThat(people.current(task)).isEmpty();
    if (peopleStep) assertThat(taskMapper.selectById(task).getTaskStatus()).isEqualTo("UNASSIGNED");
    success();
    var next = returns.submit(appendRequest(a, false, c), ADMIN);
    assertThat(next.status()).isEqualTo("SUCCESS");
    assertThat(next.batchId()).isNotEqualTo(failed.batchId());
    assertThat(taskForProduct(c)).isEqualTo(task);
    assertThat(returns.status(failed.batchId(), ADMIN).status()).isEqualTo("REJECTED");
    assertThat(people.current(task)).hasSize(1);
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(people.current(a)).isEqualTo(original);
    verify(oa, times(2)).submit(any()); verify(oa, times(peopleStep ? 1 : 2)).reject(any());
  }

  @Test void additionsRejectOtherFormsChangedChecksAlreadyAssignedAndInvalidVersionsBeforeSending() {
    var f = submittedFixture(2, false);
    long a = f.taskIds().getFirst(), c = omittedProduct(f), d = omittedProduct(f);
    long bItem = taskMapper.selectById(f.taskIds().getLast()).getOaFormItemId();
    var req = appendRequest(a, true, c);
    var old = req.addition();
    var stale = new TechnicalDataReturnAdditions.Selection(old.recipientId(), old.submissionId() + 1,
        old.checkFingerprints(), old.reason());
    assertThatThrownBy(() -> returns.submit(new TechnicalDataReturnService.Request(req.requestKey(), req.targets(), stale),
        ADMIN)).hasMessageContaining("提交版本");
    var checks = new TechnicalDataReturnAdditions.Selection(old.recipientId(), old.submissionId(),
        Map.of(c, "a".repeat(64)), old.reason());
    assertThatThrownBy(() -> returns.submit(new TechnicalDataReturnService.Request(req.requestKey(), req.targets(), checks),
        ADMIN)).hasMessageContaining("缺口已变化");
    stubReturnSource(f.formId() + 1, d, true);
    assertThatThrownBy(() -> returns.submit(appendRequest(a, true, c, d), ADMIN)).hasMessageContaining("同一张 OA 单");
    stubReturnSource(f.formId(), d, false);
    assertThatThrownBy(() -> returns.submit(appendRequest(a, false, d), ADMIN)).hasMessageContaining("没有已确认");
    stubReturnSource(f.formId(), bItem, true);
    assertThatThrownBy(() -> returns.submit(appendRequest(a, false, bItem), ADMIN)).hasMessageContaining("尚未分派");
    assertThat(jdbc.queryForList("SELECT id FROM lp_quote_tech_task WHERE oa_form_item_id IN (?,?)", c, d)).isEmpty();
    assertThat(people.current(a).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    verifyNoInteractions(oa);
  }

  @Test void openingAnyReturnedProductRecoversWholeFailedAdditionAndItsSeparateReasons() {
    var f = submittedFixture(3, false);
    long a = f.taskIds().getFirst(), b = f.taskIds().get(1), untouched = f.taskIds().getLast();
    long c = omittedProduct(f);
    var append = appendRequest(a, true, c);
    var second = new TechnicalDataReturnService.Target(b, taskMapper.selectById(b).getTaskVersion(),
        List.of("PROFILE"), "核实第二个产品");
    var req = new TechnicalDataReturnService.Request(append.requestKey(),
        List.of(append.targets().getFirst(), second), append.addition());
    doReturn(returnReceipt(f, "REJECTED")).when(oa).reject(any());
    var failed = returns.submit(req, ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    var rows = returns.candidates(List.of(b), ADMIN);
    assertThat(rows).extracting(TechnicalDataReturnService.Candidate::taskId).containsExactly(a, b);
    assertThat(rows).extracting(TechnicalDataReturnService.Candidate::returnReason)
        .containsExactly("请调整填写金额", "核实第二个产品");
    assertThat(returns.candidates(List.of(untouched), ADMIN)).hasSize(1);
    var reasons = new ArrayList<TechnicalDataReturnService.Reason>();
    for (var row : rows) reasons.add(new TechnicalDataReturnService.Reason(row.taskId(), row.returnReason()));
    var added = rows.getFirst().lastReturn().added().getFirst();
    assertThat(added.reason()).isEqualTo("请补漏选产品");
    reasons.add(new TechnicalDataReturnService.Reason(added.taskId(), added.reason()));
    success();
    assertThat(returns.retryRejection(failed.batchId(), failed.attempt(), reasons, ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa).submit(any()); verify(oa, times(2)).reject(any());
    assertThat(people.current(untouched).getFirst().todoStatus()).isEqualTo("SUBMITTED");
  }

  @Test void restartingWithADifferentOmittedProductReleasesPreviousAndKeepsEditedOriginal() throws Exception {
    var f = submittedFixture(2, false);
    long a = f.taskIds().getFirst(), b = f.taskIds().getLast(), c = omittedProduct(f), d = omittedProduct(f);
    var original = people.current(b);
    var previous = submissionMapper.selectById(people.current(a).getFirst().latestSubmissionId());
    doReturn(returnReceipt(f, "REJECTED")).when(oa).reject(any());
    assertThat(returns.submit(appendRequest(a, true, c), ADMIN).status()).isEqualTo("RETURN_FAILED");
    success();
    assertThat(returns.submit(appendRequest(a, true, d), ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(taskForProduct(c))).isEmpty();
    assertThat(taskMapper.selectById(taskForProduct(c)).getTaskStatus()).isEqualTo("UNASSIGNED");
    save(taskForProduct(d), DING, "4.5");
    save(a, DING, "3.08");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    var current = submissionMapper.selectById(people.current(a).getFirst().latestSubmissionId());
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    assertThat(mapper.readTree(current.getContentSnapshotJson()).at("/supplements/productFees/unitToolingFee").asDouble())
        .isEqualTo(3.08);
    assertThat(current.getPreviousSubmissionId()).isEqualTo(previous.getId());
    assertThat(people.current(b)).isEqualTo(original);
  }

  @Test void subsequentOrdinaryReturnUsesItsOwnReceiptEvenIfTheTechnicalNotificationIsIdentical() {
    var f = submittedFixture(1, false);
    long a = f.taskIds().getFirst(), c = omittedProduct(f);
    var original = people.current(a);
    assertThat(returns.submit(appendRequest(a, false, c), ADMIN).status()).isEqualTo("SUCCESS");
    notifyDing(f);
    long task = taskForProduct(c);
    save(task, DING, "5.00");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    var peer = new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST", "TEST", Set.of("COMMERCIAL"));
    var costing = JsonNodeFactory.instance.objectNode().put("requestId", "FLOW-" + f.formId()).put("eventType", "COSTING");
    notices.receive(peer, costing.toString());
    notifyDing(f); // 上一轮迟到的重发仍应去重
    String query = "SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?";
    assertThat(jdbc.queryForObject(query, String.class, "FLOW-" + f.formId())).isEqualTo("COSTING");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    materialActor();
    doAnswer(invocation -> {
      notifyDing(f);
      assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
      assertThat(jdbc.queryForObject(query, String.class, "FLOW-" + f.formId())).isEqualTo("COSTING");
      return returnReceipt(f, "SUCCESS");
    }).when(oa).reject(any());
    var result = returns.submit(returnRequest(task, "PROFILE"), ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject(query, String.class, "FLOW-" + f.formId())).isEqualTo("TECHNICAL");
    assertThat(people.current(a)).isEqualTo(original);
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(documents.workbench(f.formId(), DING).canSubmit()).isTrue();
    save(task, DING, "5.50");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
  }

  @Test void aSeparateExplicitReturnUsesTheActualOaDecisionAndDoesNotReopenOtherTasks() {
    var f = submittedFixture(2, false);
    var first = f.taskIds().getFirst();
    var second = f.taskIds().getLast();
    var firstRequest = returnRequest(first, "PROFILE");
    var separate = returnRequest(second, "PROFILE");
    var saved = people.current(second);
    var accepted = returns.submit(firstRequest, ADMIN);
    assertThat(accepted.status()).isEqualTo("SUCCESS");
    assertThat(returns.submit(firstRequest, ADMIN).batchId()).isEqualTo(accepted.batchId());
    doReturn(new OaWorkflowResult("test", OaWorkflowResult.Status.REJECTED, 200, "120036",
        "流程已被申请退回，请重新打开获取最新数据", null, null, 1)).when(oa).reject(any());
    var failed = returns.submit(separate, ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    assertThat(failed.oaResult().errorCode()).isEqualTo("120036");
    assertThat(returns.submit(separate, ADMIN).batchId()).isEqualTo(failed.batchId());
    assertThat(people.current(second).getFirst().latestSubmissionId()).isEqualTo(saved.getFirst().latestSubmissionId());
    assertThat(people.current(second).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("OPEN");
    verify(oa, times(2)).reject(any());
    save(first, DING, "6.20");
    var workbench = documents.workbench(f.formId(), DING);
    assertThat(workbench.canSubmit()).isFalse();
    assertThat(workbench.progress().readyTaskIds()).containsExactly(first);
    assertThatThrownBy(() -> documents.submit(f.formId(), request(f.formId(), DING), DING))
        .hasMessageContaining("待确认");
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(people.current(second).getFirst().latestSubmissionId()).isEqualTo(saved.getFirst().latestSubmissionId());
  }

  @Test void anotherReturnAfterTheNewCostingNotificationIsIndependentOfThePreviousRound() {
    var f = submittedFixture(2, false);
    var first = f.taskIds().getFirst();
    var second = f.taskIds().getLast();
    var saved = people.current(second);
    assertThat(returns.submit(returnRequest(first, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    notifyDing(f);
    save(first, DING, "7.50");
    assertThat(documents.submit(f.formId(), request(f.formId(), DING), DING).status()).isEqualTo("SUCCESS");
    assertThat(people.current(second)).isEqualTo(saved);
    verify(oa).reject(any());
    var peer = new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST", "TEST", Set.of("COMMERCIAL"));
    var costing = JsonNodeFactory.instance.objectNode().put("requestId", "FLOW-" + f.formId()).put("eventType", "COSTING");
    notices.receive(peer, costing.toString());
    assertThat(returns.submit(returnRequest(second, "PROFILE"), ADMIN).status()).isEqualTo("SUCCESS");
    // 同一条核算通知重发，不代表再回到核算员一次。
    notices.receive(peer, costing.toString());
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(people.current(second).getFirst().todoStatus()).isEqualTo("OPEN");
    verify(oa, times(2)).reject(any());
  }

  @Test void threeProductsAndTwoTechniciansAreReturnedByExactlyTwoCalls() {
    var f=dispatched(2,true);
    save(f.taskIds().get(0),DING,"1"); save(f.taskIds().get(1),DING,"2"); save(f.taskIds().get(2),PAN,"3");
    documents.submit(f.formId(),request(f.formId(),DING),DING);
    documents.submit(f.formId(),request(f.formId(),PAN),PAN);
    jdbc.update("INSERT INTO lp_oa_workflow_state(source_system,environment,workflow_request_id,applied_version,form_version,observed_form_version,state,active_work_items_json) VALUES('HZ_KG_OA_TST','TEST',?,1,1,1,'COSTING',?)",
        "FLOW-"+f.formId(),"[{\"workItemId\":\"MATERIAL-1\",\"nodeRole\":\"COSTING\",\"employeeNo\":\"11101516\"}]");
    materialActor(); clearInvocations(oa);
    var targets=f.taskIds().stream().map(id->returnRequest(id,"PROFILE").targets().getFirst()).toList();
    var req=new TechnicalDataReturnService.Request(UUID.randomUUID().toString(),targets);
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("SUCCESS");
    var order=inOrder(oa);
    order.verify(oa).submit(argThat(body->body.at("/formData/dataDetails/0/dataOptions").size()==2
        && body.at("/otherParams/src").asText().equals("save")));
    order.verify(oa).reject(argThat(body->body.path("RejectToNodeid").asText().equals("00034567890123456789")
        && body.path("userid").asText().equals("11101516") && body.path("requestId").asText().equals("FLOW-"+f.formId())));
    verifyNoMoreInteractions(oa);
    assertThat(documents.workbench(f.formId(),DING).tasks()).hasSize(2);
    assertThat(documents.workbench(f.formId(),PAN).tasks()).hasSize(1);
    assertThatThrownBy(()->save(f.taskIds().getLast(),DING,"99")).hasMessageContaining("未分派");
  }

  @Test void reopeningOneOfThreeReturnedProductsRecoversBothOwnersAndRetriesOnlyOneRejection() {
    var f = byProduct(3, 2);
    for (int i = 0; i < 5; i++) save(f.taskIds().get(i), i < 3 ? DING : PAN, "2.50");
    documents.submit(f.formId(), request(f.formId(), DING), DING);
    documents.submit(f.formId(), request(f.formId(), PAN), PAN);
    enterCostingNode(f);
    materialActor();
    clearInvocations(oa);
    var selected = List.of(f.taskIds().get(1), f.taskIds().get(2), f.taskIds().get(4));
    var otherA = people.current(f.taskIds().getFirst());
    var otherB = people.current(f.taskIds().get(3));
    var targets = selected.stream().map(t -> new TechnicalDataReturnService.Target(t,
        taskMapper.selectById(t).getTaskVersion(), List.of("PROFILE"), "核实单价" + t)).toList();
    doReturn(new OaWorkflowResult("test", OaWorkflowResult.Status.REJECTED, 200, "1200308",
        "退回节点不在可选范围内", null, null, 1)).when(oa).reject(any());
    var failed = returns.submit(new TechnicalDataReturnService.Request(UUID.randomUUID().toString(), targets), ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    assertThat(views.detail(selected.getFirst(), DING).taskStatus()).isEqualTo("RETURN_PENDING");
    assertThat(views.detail(selected.getLast(), PAN).taskStatus()).isEqualTo("RETURN_PENDING");
    assertThat(documents.workbench(f.formId(), DING).tasks().stream()
        .filter(t -> "RETURN_PENDING".equals(t.taskStatus())).map(t -> t.id())).containsExactlyInAnyOrderElementsOf(selected.subList(0, 2));
    var reopened = returns.candidates(List.of(selected.getLast()), ADMIN);
    assertThat(reopened).extracting(TechnicalDataReturnService.Candidate::taskId)
        .containsExactlyInAnyOrderElementsOf(selected);
    assertThat(reopened).allSatisfy(row -> {
      assertThat(row.lastReturn().batchId()).isEqualTo(failed.batchId());
      assertThat(row.returnReason()).isEqualTo("核实单价" + row.taskId());
    });
    success();
    var reasons = reopened.stream().map(row -> new TechnicalDataReturnService.Reason(row.taskId(), row.returnReason())).toList();
    var retried = returns.retryRejection(failed.batchId(), failed.attempt(), reasons, ADMIN);
    assertThat(retried.status()).isEqualTo("SUCCESS");
    verify(oa).submit(argThat(body -> body.at("/formData/dataDetails/0/dataOptions").size() == 2));
    verify(oa, times(2)).reject(any());
    for (var taskId : selected) assertThat(people.current(taskId).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(people.current(f.taskIds().getFirst())).isEqualTo(otherA);
    assertThat(people.current(f.taskIds().get(3))).isEqualTo(otherB);
  }

  @Test void failedSecondStepKeepsReadonlyAndRetryOnlySendsRejectionWithOriginalNode() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200308","退回节点不在可选范围内","FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var req=returnRequest(task,"PROFILE");
    var failed=returns.submit(req,ADMIN);
    assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    assertThat(failed.step()).isEqualTo("REJECT"); assertThat(failed.attempt()).isEqualTo(2);
    assertThat(failed.canRetry()).isTrue();
    var reopened=returns.candidates(List.of(task),ADMIN).getFirst();
    assertThat(reopened.modules()).extracting(TechnicalDataReturnService.Module::moduleType).containsExactly("PROFILE");
    assertThat(reopened.returnReason()).isEqualTo("请调整填写金额");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("RETURN_FAILED");
    assertThat(returns.status(failed.batchId(),ADMIN).status()).isEqualTo("RETURN_FAILED");
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
    assertThatThrownBy(()->returns.retryRejection(failed.batchId(),2,null,DING)).hasMessageContaining("原报价员");
    // 已上线的失败批次仍保存旧字段；重试转换报文，不能改写历史或重新读取其他节点。
    jdbc.update("UPDATE lp_oa_technical_batch SET reject_request_json=JSON_REMOVE(JSON_SET(reject_request_json,'$.rejectNodeid',JSON_EXTRACT(reject_request_json,'$.RejectToNodeid')),'$.RejectToNodeid') WHERE id=?",failed.batchId());
    var savedRejection=jdbc.queryForObject("SELECT reject_request_json FROM lp_oa_technical_batch WHERE id=?",String.class,failed.batchId());
    // 第二次调用只使用发送前固定的原需求节点，不能被发送期间的配置/来源更改替换。
    jdbc.update("UPDATE lp_oa_quote_document SET reject_to_node_id='CHANGED' WHERE oa_form_id=?",f.formId());
    success();
    var retried=returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN);
    assertThat(retried.status()).isEqualTo("SUCCESS"); assertThat(retried.attempt()).isEqualTo(3);
    assertThat(jdbc.queryForObject("SELECT reject_request_json FROM lp_oa_technical_batch WHERE id=?",String.class,failed.batchId())).isEqualTo(savedRejection);
    assertThat(returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa,times(1)).submit(any());
    verify(oa,times(2)).reject(argThat(body->body.path("RejectToNodeid").asText().equals("00034567890123456789")));
    assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(people_result_json->'$.status') FROM lp_oa_technical_batch WHERE id=?",String.class,failed.batchId())).isEqualTo("SUCCESS");
    save(task,DING,"9");
  }

  @Test void unknownSecondStepNeverReopensOrRetries() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","结果未确认","FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var req=returnRequest(task,"PROFILE"); var result=returns.submit(req,ADMIN);
    assertThat(result.status()).isEqualTo("UNKNOWN"); assertThat(result.step()).isEqualTo("REJECT");
    assertThat(result.canRetry()).isFalse();
    assertThat(returns.submit(req,ADMIN).status()).isEqualTo("UNKNOWN");
    assertThat(returns.retryRejection(result.batchId(),result.attempt(),null,ADMIN).status()).isEqualTo("UNKNOWN");
    assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
  }

  @Test void changedReasonReplacesRemarkAndSynchronizesBeforeRejectingAgain() {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200308","节点不可选",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    jdbc.update("UPDATE lp_oa_technical_batch SET request_json=JSON_SET(request_json,'$.otherParams.src','submit') WHERE id=?",failed.batchId());
    String original=jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE technical_batch_id=?",String.class,failed.batchId());
    success(); clearInvocations(oa);
    String reason="请将净损失率修正为1%";
    var retry=returns.retryRejection(failed.batchId(),failed.attempt(),List.of(new TechnicalDataReturnService.Reason(task,reason)),ADMIN);
    assertThat(retry.status()).isEqualTo("SUCCESS");
    var order=inOrder(oa);
    order.verify(oa).submit(argThat(body->body.path("remark").asText().startsWith(
            "<a href=\"http://localhost:5173/collaboration/technical-data/forms/" + f.formId() + "\">补录链接</a>\n")
        && body.path("remark").asText().contains(reason)
        && body.at("/otherParams/src").asText().equals("save")
        && !body.path("remark").asText().contains("请调整填写金额")
        && body.path("requestId").asText().equals("FLOW-"+f.formId())));
    order.verify(oa).reject(any());
    assertThat(people.current(task).getFirst().returnReason()).isEqualTo(reason);
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE technical_batch_id=?",String.class,failed.batchId())).isEqualTo(original);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE request_id=? AND field_name='RETURN_REASON_CHANGED' AND before_value=? AND after_value=?",Integer.class,failed.batchId(),"请调整填写金额",reason)).isEqualTo(1);
    assertThat(returns.retryRejection(failed.batchId(),failed.attempt(),List.of(new TechnicalDataReturnService.Reason(task,"过期页面的其他原因")),ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(task).getFirst().returnReason()).isEqualTo(reason);
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
  }

  @Test void identicalReasonOnlyRetriesRejectionAndInvalidReasonCannotChangeScope() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200308","节点不可选",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE"),ADMIN);clearInvocations(oa);
    for(var reasons:List.of(List.of(new TechnicalDataReturnService.Reason(task," ")),
        List.of(new TechnicalDataReturnService.Reason(task+100,"其他产品")),
        List.of(new TechnicalDataReturnService.Reason(task,"字".repeat(501))))) {
      assertThatThrownBy(()->returns.retryRejection(failed.batchId(),failed.attempt(),reasons,ADMIN)).isInstanceOf(IllegalArgumentException.class);
    }
    verifyNoInteractions(oa);
    success();
    assertThat(returns.retryRejection(failed.batchId(),failed.attempt(),List.of(new TechnicalDataReturnService.Reason(task,"请调整填写金额")),ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa,never()).submit(any());verify(oa,times(1)).reject(any());
  }

  @Test void revisedReasonWaitsForPeopleReceiptBeforeAnyNewRejection() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200308","节点不可选",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE"),ADMIN);clearInvocations(oa);
    doReturn(new OaWorkflowResult("unknown",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","待核实",
        "FLOW-"+f.formId(),null,1)).when(oa).submit(any());
    var revised=returns.retryRejection(failed.batchId(),failed.attempt(),List.of(new TechnicalDataReturnService.Reason(task,"重新填写的原因")),ADMIN);
    assertThat(revised.status()).isEqualTo("UNKNOWN");assertThat(revised.step()).isEqualTo("PEOPLE");
    assertThat(returns.candidates(List.of(task),ADMIN).getFirst().returnReason()).isEqualTo("重新填写的原因");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    verify(oa,times(1)).submit(any());verify(oa,never()).reject(any());
  }

  @Test void originalQuoterCanRetryAfterCostingNotificationRenewsLocalWorkItem() {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200504","已操作",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    String originalNode=access.quoterNode(f.formId()).workItemId();
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","COSTING").put("reason","人工干预");
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
    assertThat(access.quoterNode(f.formId()).workItemId()).isNotEqualTo(originalNode);
    success();
    var retried=returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN);
    assertThat(retried.status()).isEqualTo("SUCCESS");
    assertThat(returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa,times(1)).submit(any());
    verify(oa,times(2)).reject(argThat(body->body.path("requestId").asText().equals("FLOW-"+f.formId())
        && body.path("userid").asText().equals("11101516")
        && body.path("RejectToNodeid").asText().equals("00034567890123456789")));
    assertThat(netLoss.get(repository.findProducts(task).getFirst().getId(),null,DING).editable()).isTrue();
    save(task,DING,"9.99");
  }

  @Test void failedReturnDoesNotBlockAnotherProductAfterOaIntervention() {
    var f=submittedFixture(2,false); long first=f.taskIds().getFirst(),next=f.taskIds().getLast();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200504","成本核算员已经操作",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var original=returnRequest(first,"PROFILE");var failed=returns.submit(original,ADMIN);
    String saved=jdbc.queryForObject("SELECT result_json FROM lp_oa_technical_batch WHERE id=?",String.class,failed.batchId());
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","COSTING").put("reason","人工干预后重新核算");
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
    success();
    var request=returnRequest(next,"PROFILE");var result=returns.submit(request,ADMIN);
    assertThat(result.status()).isEqualTo("SUCCESS");assertThat(result.batchId()).isNotEqualTo(failed.batchId());
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("SUBMITTED");
    assertThat(people.current(next).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThatThrownBy(()->save(first,DING,"99")).hasMessageContaining("未分派");
    assertThat(jdbc.queryForObject("SELECT result_json FROM lp_oa_technical_batch WHERE id=?",String.class,failed.batchId())).isEqualTo(saved);
    assertThat(batches.find(failed.batchId(),false).status()).isEqualTo("REJECTED");
    assertThat(returns.submit(request,ADMIN).batchId()).isEqualTo(result.batchId());
    assertThat(returns.submit(original,ADMIN).oaResult().errorCode()).isEqualTo("1200504");
    verify(oa,times(2)).submit(any());verify(oa,times(2)).reject(any());
  }

  @Test void failedReturnCanBeReplacedForTheSameProductUsingTheDisplayedTaskVersion() {
    var f=submittedFixture(1,false);long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200504","已操作",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE"),ADMIN);
    int displayed=returns.candidates(List.of(task),ADMIN).getFirst().taskVersion();
    success();
    var request=new TechnicalDataReturnService.Request(UUID.randomUUID().toString(),List.of(
        new TechnicalDataReturnService.Target(task,displayed,List.of("PROFILE"),"OA干预后重新退回")));
    assertThat(returns.submit(request,ADMIN).status()).isEqualTo("SUCCESS");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("OPEN");
    assertThat(batches.find(failed.batchId(),false).status()).isEqualTo("REJECTED");
    verify(oa,times(2)).submit(any());verify(oa,times(2)).reject(any());
  }

  @Test void invalidReplacementRollsBackClosingTheOldFailedReturn() {
    var f=submittedFixture(2,false);long first=f.taskIds().getFirst(),next=f.taskIds().getLast();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200504","已操作",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(first,"PROFILE"),ADMIN);clearInvocations(oa);
    var stale=new TechnicalDataReturnService.Request(UUID.randomUUID().toString(),List.of(
        new TechnicalDataReturnService.Target(next,taskMapper.selectById(next).getTaskVersion()-1,List.of("PROFILE"),"新原因")));
    assertThatThrownBy(()->returns.submit(stale,ADMIN)).hasMessageContaining("任务已变化");
    assertThat(batches.find(failed.batchId(),false).status()).isEqualTo("RETURN_FAILED");
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE request_id=?",Long.class,stale.requestKey())).isZero();
    verifyNoInteractions(oa);
  }

  @Test void unknownReturnStillBlocksOtherProductsWithItsActualOaFailure() {
    var f=submittedFixture(2,false);long first=f.taskIds().getFirst(),next=f.taskIds().getLast();
    doReturn(new OaWorkflowResult("unknown",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","调用超时",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var original=returns.submit(returnRequest(first,"PROFILE"),ADMIN);clearInvocations(oa);
    assertThatThrownBy(()->returns.submit(returnRequest(next,"PROFILE"),ADMIN))
        .hasMessageContaining("结果尚未确认").hasMessageContaining("TIMEOUT").hasMessageContaining("调用超时");
    assertThat(batches.find(original.batchId(),false).status()).isEqualTo("UNKNOWN");
    assertThat(people.current(first).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    verifyNoInteractions(oa);
  }

  @Test void renewedLocalWorkItemWhileOaRespondsDoesNotDiscardSuccessfulReturn() {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doAnswer(call->{
      jdbc.update("UPDATE lp_oa_workflow_state SET applied_version=applied_version+1,active_work_items_json=? WHERE workflow_request_id=?",
          "[{\"workItemId\":\"LOCAL-RENEWED\",\"nodeRole\":\"COSTING\",\"employeeNo\":\"11101516\"}]","FLOW-"+f.formId());
      return new OaWorkflowResult("reject",OaWorkflowResult.Status.SUCCESS,200,"0","success","FLOW-"+f.formId(),null,1);
    }).when(oa).reject(any());
    assertThat(returns.submit(returnRequest(task,"PROFILE"),ADMIN).status()).isEqualTo("SUCCESS");
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
    save(task,DING,"9.99");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"REQUEST","EMPLOYEE","FORM_VERSION","SUBMISSION","CLOSED"})
  void retryStillRejectsChangedReturnIdentityOrData(String change) {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200504","已操作",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var failed=returns.submit(returnRequest(task,"PROFILE"),ADMIN);
    switch(change) {
      case "REQUEST" -> jdbc.update("UPDATE lp_oa_quote_document SET external_document_id=? WHERE oa_form_id=?","OTHER-"+f.formId(),f.formId());
      case "EMPLOYEE" -> {
        jdbc.update("UPDATE sys_user SET employee_no='OTHER' WHERE user_id=1");
        jdbc.update("UPDATE lp_oa_workflow_state SET active_work_items_json=? WHERE workflow_request_id=?",
            "[{\"workItemId\":\"MATERIAL-1\",\"nodeRole\":\"COSTING\",\"employeeNo\":\"OTHER\"}]","FLOW-"+f.formId());
      }
      case "FORM_VERSION" -> {
        jdbc.update("UPDATE lp_oa_quote_document SET source_version=2 WHERE oa_form_id=?",f.formId());
        jdbc.update("UPDATE lp_oa_workflow_state SET form_version=2,observed_form_version=2 WHERE workflow_request_id=?","FLOW-"+f.formId());
      }
      case "SUBMISSION" -> jdbc.update("UPDATE lp_quote_tech_oa_recipient SET latest_submission_id=NULL WHERE task_id=? AND active_flag=1",task);
      case "CLOSED" -> jdbc.update("UPDATE lp_oa_workflow_state SET state='CANCELLED' WHERE workflow_request_id=?","FLOW-"+f.formId());
    }
    var result=returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN);
    assertThat(result.status()).isEqualTo("RETURN_FAILED");
    assertThat(result.oaResult().errorCode()).isEqualTo("BUSINESS_STATE_CHANGED");
    assertThat(result.oaResult().status()).isEqualTo(OaWorkflowResult.Status.NOT_SENT);
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"missing","null","empty","blank"})
  void technicalNoticeWithEmptyReasonKeepsUnknownReturnReadonlyWithoutResending(String representation) {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    var product=repository.findProducts(task).getFirst();
    long oldRate=repository.findModules(product.getId()).stream().filter(m->"NET_LOSS".equals(m.getModuleType()))
        .findFirst().orElseThrow().getCurrentVersionId();
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","结果未确认",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var result=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    assertThat(result.status()).isEqualTo("UNKNOWN");
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL");
    switch(representation) {
      case "null" -> notice.putNull("reason");
      case "empty" -> notice.put("reason","");
      case "blank" -> notice.put("reason"," \t\n");
    }
    notice.putArray("employeeNos").add("12211470");
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.clearContext();
    assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
    assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
    assertThat(returns.status(result.batchId(),ADMIN).status()).isEqualTo("UNKNOWN");
    assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
    assertThat(people.current(task).getFirst().returnReason()).isEqualTo("请调整填写金额");
    assertThat(repository.findModules(product.getId()).stream().filter(m->"NET_LOSS".equals(m.getModuleType()))
        .findFirst().orElseThrow().getCurrentVersionId()).isEqualTo(oldRate);
    assertThat(netLoss.get(product.getId(),null,DING).editable()).isFalse();
    assertThatThrownBy(()->save(task,DING,"9.99")).hasMessageContaining("未分派");
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "false,SUCCESS", "false,REJECTED", "false,UNKNOWN", "false,EXCEPTION",
      "true,SUCCESS", "true,REJECTED", "true,UNKNOWN", "true,EXCEPTION"})
  void earlyTechnicalNoticeWaitsForExplicitRejectionResult(boolean retry, String receipt) throws Exception {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    var req=returnRequest(task,"PROFILE","NET_LOSS");
    TechnicalDataReturnService.Result failed;
    if (retry) {
      doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200390","执行失败",
          "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
      failed=returns.submit(req,ADMIN);
      assertThat(failed.status()).isEqualTo("RETURN_FAILED");
    } else failed=null;
    var entered=new CountDownLatch(1); var finish=new CountDownLatch(1);
    doAnswer(call->{
      entered.countDown(); assertThat(finish.await(20,TimeUnit.SECONDS)).isTrue();
      if ("EXCEPTION".equals(receipt)) throw new IllegalStateException("simulated response lost");
      return new OaWorkflowResult("http-receipt",OaWorkflowResult.Status.valueOf(receipt),200,
          "SUCCESS".equals(receipt)?"0":"1200390","接口原始回执","FLOW-"+f.formId(),null,1);
    }).when(oa).reject(any());
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL");
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    long productId=repository.findProducts(task).getFirst().getId();
    String originalFlow=jdbc.queryForObject("SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,"FLOW-"+f.formId());
    var versions=jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id",productId);
    try(var executor=Executors.newSingleThreadExecutor()) {
      var sending=executor.submit(()->{materialActor();try {
        return retry?returns.retryRejection(failed.batchId(),failed.attempt(),null,ADMIN):returns.submit(req,ADMIN);
      } finally {clearActor();}});
      assertThat(entered.await(20,TimeUnit.SECONDS)).isTrue();
      try {
        clearActor();
        assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
        assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
        assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
        assertThat(netLoss.get(productId,null,DING).editable()).isFalse();
        assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id",productId)).isEqualTo(versions);
        assertThat(jdbc.queryForObject("SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,"FLOW-"+f.formId())).isEqualTo(originalFlow);
      } finally {finish.countDown();}
      var result=sending.get(20,TimeUnit.SECONDS);
      boolean accepted="SUCCESS".equals(receipt);
      assertThat(result.status()).isEqualTo(accepted?"SUCCESS":"REJECTED".equals(receipt)?"RETURN_FAILED":"UNKNOWN");
      assertThat(netLoss.get(productId,null,DING).editable()).isEqualTo(accepted);
      assertThat(people.current(task).getFirst().returnReason()).isEqualTo("请调整填写金额");
      assertThat(jdbc.queryForObject("SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,"FLOW-"+f.formId())).isEqualTo(accepted?"TECHNICAL":originalFlow);
      assertThat(jdbc.queryForList("SELECT status FROM lp_oa_integration_message WHERE technical_batch_id=? AND direction='INBOUND'",String.class,result.batchId()))
          .containsExactly(accepted?"PROCESSED":"REJECTED".equals(receipt)?"REJECTED":"WAITING_HANDLER");
      var after=jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id",productId);
      assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
      assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id",productId)).isEqualTo(after);
      assertThat(returns.status(result.batchId(),ADMIN).status()).isEqualTo(result.status());
      if (accepted) {
        assertThat(result.oaResult().callId()).isEqualTo("http-receipt");
        assertThat(result.oaResult().errorCode()).isEqualTo("0");
        assertThat(people.current(task).getFirst().processingModules()).containsExactly("PROFILE","NET_LOSS");
        save(task,DING,"9.99");
      } else {
        assertThat(after).isEqualTo(versions);
        assertThatThrownBy(()->save(task,DING,"9.99")).hasMessageContaining("未分派");
      }
    }
    verify(oa,times(1)).submit(any()); verify(oa,times(retry?2:1)).reject(any());
  }

  @Test void failedEarlyNoticeDoesNotPreventTheSameReturnFromSucceedingOnExplicitRetry() {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    long productId=repository.findProducts(task).getFirst().getId();
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL");
    var peer=new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL"));
    var attempts=new java.util.concurrent.atomic.AtomicInteger();
    doAnswer(call->{
      assertThat(notices.receive(peer,notice.toString()).path("code").asText()).isEqualTo("0");
      assertThat(netLoss.get(productId,null,DING).editable()).isFalse();
      boolean success=attempts.incrementAndGet()==2;
      return new OaWorkflowResult("actual-receipt",success?OaWorkflowResult.Status.SUCCESS:OaWorkflowResult.Status.REJECTED,
          200,success?"0":"1200390",success?"成功":"执行失败","FLOW-"+f.formId(),null,1);
    }).when(oa).reject(any());
    var first=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    assertThat(first.status()).isEqualTo("RETURN_FAILED");
    assertThat(netLoss.get(productId,null,DING).editable()).isFalse();
    var retried=returns.retryRejection(first.batchId(),first.attempt(),null,ADMIN);
    assertThat(retried.status()).isEqualTo("SUCCESS");
    assertThat(retried.oaResult().errorCode()).isEqualTo("0");
    assertThat(netLoss.get(productId,null,DING).editable()).isTrue();
    assertThat(jdbc.queryForList("SELECT status FROM lp_oa_integration_message WHERE technical_batch_id=? AND direction='INBOUND'",String.class,first.batchId()))
        .containsExactly("PROCESSED");
    verify(oa,times(1)).submit(any()); verify(oa,times(2)).reject(any());
  }

  @Test void notificationAfterSuccessfulReceiptBeforeCompletionUsesTheActualReceipt() {
    var f=submittedFixture(1,true); long task=f.taskIds().getFirst();
    doReturn(new OaWorkflowResult("unknown",OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","结果未知",
        "FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var result=returns.submit(returnRequest(task,"PROFILE","NET_LOSS"),ADMIN);
    new TransactionTemplate(manager).executeWithoutResult(tx->{
      jdbc.update("UPDATE lp_oa_technical_batch SET status='SENDING' WHERE id=?",result.batchId());
      batches.receiveReturnStep(batches.find(result.batchId(),true),
          new OaWorkflowResult("actual-success",OaWorkflowResult.Status.SUCCESS,200,"0","成功","FLOW-"+f.formId(),null,1));
    });
    var notice=new com.fasterxml.jackson.databind.ObjectMapper().createObjectNode()
        .put("requestId","FLOW-"+f.formId()).put("eventType","TECHNICAL");
    clearActor();
    assertThat(notices.receive(new com.sanhua.marketingcost.integration.oa.OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL")),notice.toString()).path("code").asText()).isEqualTo("0");
    var completed=returns.status(result.batchId(),ADMIN);
    assertThat(completed.status()).isEqualTo("SUCCESS");
    assertThat(completed.oaResult().callId()).isEqualTo("actual-success");
    assertThat(netLoss.get(repository.findProducts(task).getFirst().getId(),null,DING).editable()).isTrue();
    verify(oa,times(1)).reject(any());
  }

  @Test void repeatedRetryRequestCannotResendAfterAnotherExplicitFailure() {
    var f=submittedFixture(1,false);
    doReturn(new OaWorkflowResult("reject",OaWorkflowResult.Status.REJECTED,200,"1200308","退回节点不可选","FLOW-"+f.formId(),null,1)).when(oa).reject(any());
    var result=returns.submit(returnRequest(f.taskIds().getFirst(),"PROFILE"),ADMIN);
    assertThat(returns.retryRejection(result.batchId(),result.attempt(),null,ADMIN).attempt()).isEqualTo(3);
    assertThat(returns.retryRejection(result.batchId(),result.attempt(),null,ADMIN).attempt()).isEqualTo(3);
    verify(oa,times(1)).submit(any()); verify(oa,times(2)).reject(any());
  }

  @Test void whileSecondStepIsSendingAllProductsStayReadonlyAndDuplicateClickDoesNotSend() throws Exception {
    var f=submittedFixture(1,false); long task=f.taskIds().getFirst(); var req=returnRequest(task,"PROFILE");
    var entered=new CountDownLatch(1); var finish=new CountDownLatch(1);
    doAnswer(call->{entered.countDown();assertThat(finish.await(10,TimeUnit.SECONDS)).isTrue();
      return new OaWorkflowResult("reject",OaWorkflowResult.Status.SUCCESS,200,"0","success","FLOW-"+f.formId(),null,1);
    }).when(oa).reject(any());
    try(var executor=Executors.newSingleThreadExecutor()) {
      var first=executor.submit(()->{materialActor();try{return returns.submit(req,ADMIN);}finally{clearActor();}});
      assertThat(entered.await(10,TimeUnit.SECONDS)).isTrue();
      try {
        assertThat(returns.submit(req,ADMIN).step()).isEqualTo("REJECT");
        assertThat(people.current(task).getFirst().todoStatus()).isEqualTo("RETURN_PENDING");
        assertThatThrownBy(()->save(task,DING,"99")).hasMessageContaining("未分派");
      } finally {finish.countDown();}
      assertThat(first.get(10,TimeUnit.SECONDS).status()).isEqualTo("SUCCESS");
    }
    verify(oa,times(1)).submit(any()); verify(oa,times(1)).reject(any());
  }
}
