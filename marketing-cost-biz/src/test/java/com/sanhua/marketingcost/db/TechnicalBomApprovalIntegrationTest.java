package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.entity.SysUser;
import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.workflow.*;
import com.sanhua.marketingcost.service.SysUserService;
import com.sanhua.marketingcost.service.costing.QuoteCostingPreparationService;
import com.sanhua.marketingcost.service.technicaldata.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;

/** 隔离 OA 通信及人员目录，实际走分派、原待办保存、提交、回执、审批通知和第一次核算。 */
@Tag("integration")
class TechnicalBomApprovalIntegrationTest extends TechnicalCompleteBomFixture {
  static final TechnicalDataActor TECH = new TechnicalDataActor(101L,"补录技术员",
      Set.of("technical:data:task:list","technical:data:task:edit"));
  @MockBean OaWorkflowClient wire;
  @MockBean SysUserService users;
  @Autowired OaIntegrationProperties properties;
  @Autowired TechnicalDataDocumentSubmissionService documents;
  @Autowired OaWorkflowNotificationService notices;
  @Autowired com.sanhua.marketingcost.service.QuoteCostingWorkbenchService workbench;
  @Autowired QuoteCostingPreparationService costing;

  @Override void openTask() {
    properties.getOutbound().setFrontendBaseUrl("http://localhost:5173");
    for (long id:List.of(1L,101L)) {
      String name=id==1?"admin":"technical-101";
      var user=new SysUser();user.setUserId(id);user.setUserName(name);user.setNickName(id==1?"报价员":"补录员");
      user.setStatus("0");user.setDelFlag("0");user.setEmployeeNo(id==1?"11101516":"12211470");
      jdbc.update("""
          INSERT IGNORE INTO sys_user(user_id,user_name,nick_name,employee_no,status,del_flag,password,create_time) VALUES(?,?,?,?,'0','0','!not-for-login',NOW())
          ON DUPLICATE KEY UPDATE employee_no=VALUES(employee_no),user_name=VALUES(user_name)
          """,id,name,user.getNickName(),user.getEmployeeNo());
      when(users.findIdentityById(id)).thenReturn(user); when(users.getById(id)).thenReturn(user);
      when(users.findPermissionsByUserId(id)).thenReturn(Set.of("technical:data:task:edit"));
      if (id!=1) jdbc.update("""
          INSERT INTO lp_oa_person_directory(source_system,environment,oa_user_id,employee_no,person_name,
              target_department_paths,actual_department_paths,oa_department_ids,target_department_ids,
              match_types,system_user_id,sync_batch_id)
          VALUES('HZ_KG_OA_TST','TEST',?,?,?,'测试','测试','TEST','TEST','TEST',?,?)
          ON DUPLICATE KEY UPDATE system_user_id=VALUES(system_user_id),active_flag=1,selectable_flag=1
          ""","TECH-"+id,user.getEmployeeNo(),user.getNickName(),id,UUID.randomUUID().toString());
    }
    when(wire.submit(any())).thenAnswer(call -> {
      ObjectNode body=call.getArgument(0);
      return new OaWorkflowResult("local",OaWorkflowResult.Status.SUCCESS,200,"0","成功",body.path("requestId").asText(),null,1);
    });
    jdbc.update("""
        INSERT INTO lp_oa_quote_document(source_system,environment,external_document_id,oa_form_id,source_version,reject_to_node_id)
        VALUES('HZ_KG_OA_TST','TEST',?,?,1,'00034567890123456789')
        ""","FLOW-"+form,form);
    var state=entrySources.recheck(item,month);
    var input=new TechnicalDataTaskPublishRequest();
    input.setRequestId(UUID.randomUUID().toString());input.setAssigneeUserId(TECH.userId());
    input.setAccountingMonth(month);input.setOaFormItemIds(List.of(item));
    input.setCheckFingerprints(Map.of(item,state.fingerprint()));
    var assigned=tasks.publish(input,ADMIN).items().getFirst().task();
    task=assigned.id();product=assigned.products().getFirst().id();
    assertThat(assigned.externalTaskStatus()).isEqualTo("PUBLISHED");
  }

  private void saveTree(String mode) throws Exception {
    var request=new TechnicalBomSaveRequest();request.setExpectedVersion(version());request.setEntryMode(mode);
    if ("REFERENCE".equals(mode)) {
      var source=boms.reference(product,sample,TECH);
      request.setReferenceCode(sample);
      request.setReferenceFingerprint(source.reference().fingerprint());
      var quantities=new LinkedHashMap<String,BigDecimal>();
      source.rows().forEach(row->quantities.put(row.hierarchy(),row.materialCode().equals(material)?new BigDecimal("6"):BigDecimal.ONE));
      request.setQuantities(quantities);
    } else {
      var source=boms.preview(product,"配置清单.xlsx",upload("4"),TECH);
      request.setFileSha256(source.upload().sha256());
    }
    boms.save(product,request,TECH);
    priceCheck.afterSaved(product,TECH);
  }

  private void restoreNewProfileGap() {
    var original = jdbc.queryForObject("SELECT effective_version_id FROM lp_quote_tech_product WHERE id=?", Long.class, product);
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL WHERE material_code=?", code);
    entrySources.recheck(item, month);
    assertThat(costing.state(code, item).canCost()).isFalse();
    assertThatThrownBy(() -> costing.prepareAndCost(code,
        new QuoteCostingPreparationService.Request(item, month, false), "admin"))
        .isInstanceOf(IllegalArgumentException.class);
    jdbc.update("UPDATE lp_material_master_raw SET product_attr='标准品' WHERE material_code=?", code);
    String assign = "UPDATE lp_quote_tech_module SET assignee_user_id=?,assignee_name=? WHERE product_id=? AND module_type='PROFILE'";
    assertThat(jdbc.update(assign, TECH.userId(), "技术员", product)).isOne();
    assertThat(costing.state(code, item).canRecheckSupplement()).as("已有办理人的任务仍须提交").isFalse();
    assertThatThrownBy(() -> costing.prepareAndCost(code,
        new QuoteCostingPreparationService.Request(item, month, false), "admin"))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(jdbc.update(assign, null, null, product)).isOne();
    var restored = costing.state(code, item);
    assertThat(restored.canCost()).as("公共资料已补齐，可点击核算复查").isTrue();
    assertThat(restored.canRecheckSupplement()).isTrue();
    // GET 允许复查，只有用户发起核算才可刷新已无缺口的空板块。
    assertThat(jdbc.queryForObject("SELECT task_status FROM lp_quote_tech_task WHERE id=?", String.class, task))
        .isEqualTo("PENDING");
    assertThat(jdbc.queryForObject("SELECT effective_version_id FROM lp_quote_tech_product WHERE id=?", Long.class, product))
        .isEqualTo(original);
  }

  private void submitInitialBom(String mode) throws Exception {
    saveTree(mode);
    fillRelatedModules();
    submitCompletedTask();
  }

  private void fillRelatedModules() {
    var required=taskRepository.findModules(product).stream().filter(m->Integer.valueOf(1).equals(m.getRequiredFlag())).toList();
    assertThat(required).extracting(m->m.getModuleType()).contains("DRAWING_BOM","AUXILIARY","SOLDER");
    assertThat(required).allSatisfy(m->assertThat(m.getAssigneeUserId()).as(m.getModuleType()).isEqualTo(TECH.userId()));
    assertThat(trees.getEffectiveBom(code,item).nodes()).isEmpty();
    if (required.stream().anyMatch(m->m.getModuleType().equals("PACKAGE") && !"READY".equals(m.getModuleStatus()))) {
      var source=packages.references(product,sample,TECH).components().getFirst().sources().getFirst();
      var child=source.children().getFirst();var pack=new TechnicalDataPackageSaveRequest();pack.setExpectedVersion(version());
      pack.setEntryMode("MANUAL");pack.setParentBaseQuantity(BigDecimal.ONE);
      var row=new TechnicalDataPackageItemRequest();row.setSourceParentNodeId(source.evidence().parentNodeId());row.setSourceNodeId(child.sourceNodeId());
      row.setSourceFingerprint(source.evidence().fingerprint());row.setQuantity(BigDecimal.ONE);row.setUnit(child.unit());
      pack.setItems(List.of(row));packages.save(product,pack,TECH);
    }
    saveRequiredMaterialFees(true,TECH);
  }

  private void submitCompletedTask() {
    assertThat(priceCheck.check(product,TECH).issues()).isEmpty();
    assertThat(currentSubmission.validate(task,TECH.userId(),TECH).issues()).isEmpty();
    var submitRequest=new TechnicalDataDocumentSubmissionService.Request(UUID.randomUUID().toString(),
        documents.workbench(form,TECH).fingerprint());
    assertThat(documents.submit(form,submitRequest,TECH).status()).isEqualTo("SUCCESS");
  }

  @org.junit.jupiter.api.Test
  void noCatalogOrParentBomCollectsUsageAndPriceFromTheAssignedTechnicianBeforeOneApproval() throws Exception {
    byte[] file;
    try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(upload("1")));
        var bytes = new java.io.ByteArrayOutputStream()) {
      var row = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(1);
      row.getCell(1).setCellValue("/");
      row.getCell(2).setCellValue("金丝");
      row.getCell(4).setCellValue(code + "-Au");
      book.write(bytes);
      file = bytes.toByteArray();
    }
    var preview = boms.preview(product, "金丝.xlsx", file, TECH);
    var input = new TechnicalBomSaveRequest();
    input.setEntryMode("UPLOAD");
    input.setFileSha256(preview.upload().sha256());
    input.setExpectedVersion(version());
    input.setSelections(Map.of("1", new TechnicalBomSelection(null, "PURCHASE", null, "卷", null)));
    var incomplete = boms.save(product, input, TECH).bom().nodes().getFirst();
    assertThat(incomplete.pending().kind()).isEqualTo("USAGE");
    assertThat(incomplete.quantityPerTop()).isNull();
    input.setExpectedVersion(version());
    input.setSelections(Map.of("1", new TechnicalBomSelection(null, "PURCHASE", null, "卷", new BigDecimal("0.000037"))));
    var gold = boms.save(product, input, TECH).bom().nodes().getFirst();
    assertThat(gold.quantityPerTop()).isEqualByComparingTo("0.000037");
    priceCheck.afterSaved(product, TECH);
    fillRelatedModules();
    priceCheck.afterSaved(product, TECH);
    var price = priceEditor.get(product, null, TECH);
    var gaps = price.requirements().items().stream().filter(TechnicalDataPriceRequirement::requiresEntry).toList();
    assertThat(gaps).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo(gold.resolvedMaterialCode());
      assertThat(row.unit()).isEqualTo("卷");
    });
    assertThat(documents.workbench(form, TECH).canSubmit()).isFalse();
    var prices = new TechnicalDataPriceSaveRequest();
    prices.setExpectedVersion(version());
    prices.setRequirementsFingerprint(price.requirements().fingerprint());
    var fixed = new TechnicalDataPriceSaveRequest.Item();
    fixed.setItemKey(gaps.getFirst().itemKey());
    fixed.setEntryMode("FIXED");
    fixed.setUnitPrice(new BigDecimal("6466.270844"));
    prices.setItems(List.of(fixed));
    priceEditor.save(product, prices, TECH);
    submitCompletedTask();
    assertThat(costing.state(code, item).canCost()).isFalse();
    var notice = JsonNodeFactory.instance.objectNode().put("requestId","FLOW-" + form).put("eventType","COSTING");
    notices.receive(new OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL")),notice.toString());
    var result = costing.prepareAndCost(code, new QuoteCostingPreparationService.Request(item, month, false), "admin");
    assertThat(result.product()).as(result.checks().toString()).isNotNull();
    assertThat(result.product().getPipelineStatus()).as(result.product().getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, task)).isOne();
    assertThat(jdbc.queryForObject("SELECT amount FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",
        BigDecimal.class, result.product().getCostVersionId(), gold.resolvedMaterialCode())).isEqualByComparingTo("0.239252");
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"UPLOAD", "REFERENCE"})
  void unchangedReturnedBomCanBeSubmittedDirectlyAndStillRequiresApproval(String mode) throws Exception {
    submitInitialBom(mode);
    var notice = JsonNodeFactory.instance.objectNode().put("requestId", "FLOW-" + form)
        .put("eventType", "TECHNICAL").put("reason", "请核对原资料");
    notices.receive(new OaPeer("HZ_KG_OA_TST", "TEST", Set.of("COMMERCIAL")), notice.toString());
    var view = documents.workbench(form, TECH);
    var request = new TechnicalDataDocumentSubmissionService.Request(UUID.randomUUID().toString(), view.fingerprint());
    assertThat(documents.submit(form, request, TECH).status()).isEqualTo("SUCCESS");
    assertThat(view.canSubmit()).isTrue();
    assertThat(trees.getEffectiveBom(code, item).nodes()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, task)).isEqualTo(2);
  }

  @ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"UPLOAD", "REFERENCE"})
  void returnedCompleteBomStillPricesUneditedInputsWhenOnlyAnAuxiliaryAmountChanges(String mode) throws Exception {
    submitInitialBom(mode);
    var notice = JsonNodeFactory.instance.objectNode().put("requestId", "FLOW-" + form)
        .put("eventType", "TECHNICAL").put("reason", "只需调整辅料金额");
    notices.receive(new OaPeer("HZ_KG_OA_TST", "TEST", Set.of("COMMERCIAL")), notice.toString());
    assertThat(documents.workbench(form, TECH).lastSubmission().status()).isEqualTo("RETURNED");
    assertThat(documents.workbench(form, TECH).canSubmit()).isTrue();
    var row = new TechnicalDataAuxiliaryItemRequest();
    row.setItemKey(TechnicalDataAuxiliaryContent.MANUAL_SOURCE);
    row.setAmount(new BigDecimal("0.18"));
    var request = new TechnicalDataAuxiliarySaveRequest();
    request.setEntryMode("MANUAL");
    request.setExpectedVersion(version());
    request.setItems(List.of(row));
    assertThat(auxiliaryEntries.save(product, request, TECH).issues()).isEmpty();
    // 旧单曾经查价失败。列表进度与正式提交校验一致，自动重查成功即可送审。
    assertThat(jdbc.update("""
        UPDATE lp_quote_tech_module SET requirement_reason_code='TECHNICAL_BOM_PRICE_FAILED',
          requirement_reason='上次检查未完成',module_status='PENDING',required_flag=0,source_availability='ERROR'
        WHERE product_id=? AND module_type='PRICE'
        """, product)).isOne();
    assertThat(currentSubmission.validate(task, TECH.userId(), TECH).issues())
        .anyMatch(issue -> "PRICE".equals(issue.moduleType()));
    assertThat(documents.workbench(form, TECH).canSubmit()).isFalse();
    priceCheck.afterAuxiliarySaved(product, TECH);
    var current = currentSubmission.validate(task, TECH.userId(), TECH);
    assertThat(current.issues()).isEmpty();
    var view = documents.workbench(form, TECH);
    assertThat(view.canSubmit()).isTrue();
    var next = new TechnicalDataDocumentSubmissionService.Request(UUID.randomUUID().toString(), view.fingerprint());
    assertThat(documents.submit(form, next, TECH).status()).isEqualTo("SUCCESS");
    assertThat(trees.getEffectiveBom(code, item).nodes()).isEmpty();
  }

  @ParameterizedTest
  @CsvSource({"UPLOAD,CURRENT", "REFERENCE,CURRENT", "UPLOAD,OLDER_FLOW", "REFERENCE,OLDER_FLOW", "UPLOAD,RESTORED"})
  void newlyAssignedProductNeedsOnlyOneDispatchAndOneApproval(String mode, String scenario) throws Exception {
    if ("OLDER_FLOW".equals(scenario)) {
      // 旧单沿用原 OA 流程。办理人、产品、当前提交版和核算通知仍须完全一致。
      assertThat(jdbc.update("UPDATE lp_oa_technical_flow SET accounting_month=? WHERE oa_form_id=?",
          java.time.YearMonth.parse(month).minusMonths(1).toString(), form)).isOne();
    }
    submitInitialBom(mode);
    verify(wire,times(2)).submit(any());
    var pending=trees.getEffectiveBom(code,item);
    assertThat(pending.nodes()).isEmpty();
    assertThat(pending.blockIssues()).anyMatch(issue->"TECHNICAL_BOM_WAIT_APPROVAL".equals(issue.issueCode()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_bom_monthly_snapshot WHERE source_oa_form_item_id=? AND bom_source LIKE 'TECH_%'",Integer.class,item)).isZero();
    var approvalPending = costing.state(code, item);
    assertThat(approvalPending.canCost()).as(approvalPending.message()).isFalse();
    assertThat(approvalPending.message()).contains("领导审批");
    var request = new QuoteCostingPreparationService.Request(item, month, false);
    assertThatThrownBy(() -> costing.prepareAndCost(code, request, "admin"))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("领导审批");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?",
        Integer.class, item)).isZero();
    var notice=JsonNodeFactory.instance.objectNode().put("requestId","FLOW-"+form).put("eventType","COSTING");
    notices.receive(new OaPeer("HZ_KG_OA_TST","TEST",Set.of("COMMERCIAL")),notice.toString());
    var tree=trees.getEffectiveBom(code,item);
    assertThat(tree.nodes()).as(tree.blockIssues().toString()).isNotEmpty();
    assertThat(tree.nodes().getFirst().sourceBomType()).isEqualTo("TECH_" + mode);
    var materials=formalBoms.prepareCurrent(code,item);
    assertThat(materials.buildBatchId()).isNotBlank();
    var page=workbench.getWorkbench(code,item);
    assertThat(page.getBomRows()).isNotEmpty();
    assertThat(page.getBuildBatchId()).isEqualTo(materials.buildBatchId());
    assertThat(page.getLatestPriceTypeRecognition().getBomBuildBatchId()).isEqualTo(materials.buildBatchId());
    var priceRequest=new com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest();
    priceRequest.setPeriodMonth(month);
    priceRequest.setIncludeFinanceComparison(true);
    var preview=currentPrices.checkPriceSources(code,item,priceRequest);
    assertThat(preview.getReadiness().getStatus()).as(preview.getReadiness().getMessage()).isEqualTo("READY");
    assertThat(preview.getItems().getRecords()).isNotEmpty();
    assertThat(preview.getOaScenario().getItems().getRecords()).hasSameSizeAs(preview.getItems().getRecords());
    assertThat(preview.getFinanceScenario().getItems().getRecords()).hasSameSizeAs(preview.getItems().getRecords());
    assertThat(preview.getFinanceScenario().getBatch()).isNull();
    assertThat(preview.getOaScenario().getBatch()).isNull();
    assertThat(preview.getFinanceScenario().getItems().getRecords()).anySatisfy(row -> {
      assertThat(row.getMaterialCode()).isEqualTo(material);
      assertThat(row.getAmount()).isEqualByComparingTo(mode.equals("UPLOAD")?"8":"12");
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?",Integer.class,item)).isZero();
    if ("RESTORED".equals(scenario)) restoreNewProfileGap();
    var result=costing.prepareAndCost(code,new QuoteCostingPreparationService.Request(item,month,false),"admin");
    if ("RESTORED".equals(scenario)) {
      assertThat(jdbc.queryForObject("SELECT task_status FROM lp_quote_tech_task WHERE id=?", String.class, task))
          .isEqualTo("SUBMITTED");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, task))
          .isOne();
      verify(wire, times(2)).submit(any());
    }
    assertThat(result.product()).as(result.checks().toString()).isNotNull();
    assertThat(result.product().getPipelineStatus()).as(result.product().getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",
        BigDecimal.class,result.product().getCostVersionId(),material)).isEqualByComparingTo(mode.equals("UPLOAD")?"8":"12");
  }
}
