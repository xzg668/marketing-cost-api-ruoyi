package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileUpdateRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import com.sanhua.marketingcost.entity.SysUser;
import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import com.sanhua.marketingcost.service.SysUserService;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@Tag("integration")
@org.springframework.test.context.TestPropertySource(properties = "monthly.reprice.go-live-months.COMMERCIAL=2026-11")
@DisplayName("TW-01 批量分派的产品隔离与并发唯一性（真实 MySQL）")
class TechnicalDataTaskApplicationIntegrationTest extends OriginalPricingIntegrationTestBase {
  private static final AtomicLong IDS = new AtomicLong(8_100_000);
  private static final TechnicalDataActor ADMIN = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired private TechnicalDataTaskApplicationService service;
  @Autowired private TechnicalDataProfileApplicationService profiles;
  @Autowired private JdbcTemplate jdbc;
  @org.springframework.boot.test.mock.mockito.SpyBean private TechnicalDataQuoteSourceReader sources;
  @Autowired private com.sanhua.marketingcost.mapper.QuoteTechModuleMapper modules;
  @Autowired private com.sanhua.marketingcost.mapper.QuoteTechTaskMapper taskMapper;
  @Autowired private TechnicalDataRequirementRefreshService refresh;
  @Autowired private org.springframework.transaction.PlatformTransactionManager transactions;
  @MockBean private SysUserService users;
  @MockBean private com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy access;
  @MockBean private com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowClient oa;
  @MockBean private com.sanhua.marketingcost.integration.oa.directory.OaPersonDirectoryRepository directory;
  @Autowired private com.sanhua.marketingcost.integration.oa.OaIntegrationProperties oaProperties;
  @MockBean private com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway u9;

  @MockBean private com.sanhua.marketingcost.service.NetLossRateQuery netLoss;
  @org.springframework.boot.test.mock.mockito.SpyBean private TechnicalBomAbsenceQuery entry;
  @MockBean private TechnicalDataPackageSourceCheck packaging;
  @MockBean private com.sanhua.marketingcost.service.PricePrepareService pricePreparation;
  @Autowired private com.sanhua.marketingcost.mapper.MaterialMasterRawMapper materials;

  @BeforeEach void prepareUsers() {
    // 任务身份测试明确提供相邻模块的公共来源；实际包装和取率由各模块集成测试覆盖。
    when(netLoss.lookup(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
        org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.any()))
        .thenReturn(new com.sanhua.marketingcost.service.NetLossRateQuery.Source("AVAILABLE", "PUBLIC", "公共费率可用",
            1L, "PUBLIC", "公共成品", "MODEL", "BARE", "210", 2026, "COMMERCIAL", 1L, new java.math.BigDecimal("0.00475")));
    when(packaging.check(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
      var availability = call.getArgument(1) == TechnicalDataAvailability.AVAILABLE
          ? TechnicalDataAvailability.AVAILABLE : TechnicalDataAvailability.UNCONFIRMED;
      return new TechnicalDataSourceFact(TechnicalDataModuleType.PACKAGE, availability, "PACKAGE_FIXTURE",
          "任务测试包装来源", null, java.time.LocalDateTime.now());
    });
    when(u9.read(org.mockito.ArgumentMatchers.any())).thenReturn(
        com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult.notFound("无原始 BOM").withMonthlySnapshot(11L,false));
    for (long id : List.of(101L, 102L)) {
      SysUser user = new SysUser();
      user.setUserId(id); user.setUserName("tech-" + id); user.setNickName("技术员" + id);
      user.setStatus("0"); user.setDelFlag("0");
      when(users.getById(id)).thenReturn(user);
      when(users.findPermissionsByUserId(id)).thenReturn(Set.of("technical:data:task:edit"));
    }
    var operator=new SysUser();operator.setUserId(1L);operator.setStatus("0");operator.setDelFlag("0");operator.setEmployeeNo("11101516");
    when(users.findIdentityById(1L)).thenReturn(operator);
    for (long id:List.of(101L,102L)) when(directory.findActiveBySystemUserId(id)).thenReturn(
        new com.sanhua.marketingcost.integration.oa.directory.OaPersonDirectoryIdentity(id,"TEST"+id));
    oaProperties.getOutbound().setFrontendBaseUrl("http://localhost:5173");
    when(oa.submit(org.mockito.ArgumentMatchers.any())).thenAnswer(call -> {
      com.fasterxml.jackson.databind.node.ObjectNode body=call.getArgument(0);
      return new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("test",
          com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.SUCCESS,200,"0","成功",body.path("requestId").asText(),null,1);
    });
    authenticate(true, "COMMERCIAL");
  }
  @AfterEach void clearContext() { SecurityContextHolder.clearContext(); }

  @Autowired private TechnicalDataSalaryApplicationService salaries;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"S95BH-160HZ-01,", ",板换规格160HZ", "S95BH-160HZ-01,板换规格160HZ"})
  void productWithoutMaterialNumberCanBeDispatchedUsingModelOrSpecification(String model, String specification) {
    var ids = products(1);
    long item = ids.getFirst();
    jdbc.update("UPDATE oa_form_item SET material_no=NULL,sunl_model=?,spec=? WHERE id=?", model, specification, item);
    var published = service.publish(request(ids, 101L), ADMIN);
    assertThat(published.items()).hasSize(1);
    var product = published.items().getFirst().task().products().getFirst();
    assertThat(product.materialNo()).isNull();
    var body = org.mockito.ArgumentCaptor.forClass(com.fasterxml.jackson.databind.node.ObjectNode.class);
    org.mockito.Mockito.verify(oa).submit(body.capture());
    String remark = body.getValue().path("remark").asText();
    if (model != null) assertThat(remark).contains("型号：" + model);
    if (specification != null) assertThat(remark).contains("规格：" + specification);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?", Integer.class, item)).isZero();
  }

  @Test void salaryWithoutAnEffectiveRecordCanBeAssignedAndOpenedByItsTechnician() {
    var ids = products(1);
    long item = ids.getFirst();
    String code = jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?", String.class, item);
    jdbc.update("INSERT INTO cms_workshop_labor_raw(import_batch_id,row_no,period,parent_code,source_row_id,business_unit_type) VALUES(1,1,'2026-08',?,?,'COMMERCIAL')", code, code);
    jdbc.update("INSERT INTO cms_sync_publish_signal(batch_no,cost_year,business_unit_type,status) VALUES(?,2026,'COMMERCIAL','SUCCESS')", UUID.randomUUID().toString());
    var checked = sources.recheck(item,"2026-09");
    assertThat(checked.modules()).filteredOn(m -> "SALARY".equals(m.moduleType()))
        .allSatisfy(m -> {
          assertThat(m.required()).isTrue();
          assertThat(m.availability()).isEqualTo(TechnicalDataAvailability.MISSING);
          assertThat(m.reasonCode()).isEqualTo("SALARY_SOURCE_MISSING");
        });
    var assigned = service.publish(request(ids,101L),ADMIN).items().getFirst().task();
    var product = assigned.products().getFirst();
    assertThat(product.modules()).filteredOn(m -> "SALARY".equals(m.moduleType()))
        .allSatisfy(m -> assertThat(m.assigneeUserId()).isEqualTo(101L));
    var tech = new TechnicalDataActor(101L,"技术员",Set.of("technical:data:task:edit"));
    assertThat(salaries.get(product.id(),null,tech).editable()).isTrue();
    assertThat(salaries.get(product.id(),null,tech).items()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?",Integer.class,item)).isZero();
  }

  @Test void openingAdminEntryUsesSavedChecksEvenWhenPublicRecheckIsUnavailable() {
    var ids = products(1);
    sources.recheck(ids.getFirst(), "2026-09");
    org.mockito.Mockito.doThrow(new IllegalStateException("public sources unavailable"))
        .when(sources).lockAndRead(ids.getFirst(), "2026-09");
    clearInvocations(oa);
    var started = service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN);
    assertThat(started.taskStatus()).isEqualTo("UNASSIGNED");
    assertThat(started.products()).hasSize(1);
    assertThat(service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN).id()).isEqualTo(started.id());
    verifyNoInteractions(oa);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id=?", Integer.class,
        started.products().getFirst().id())).isZero();
  }

  @Test void adminStartsUnassignedProductWithoutOaAndCannotEnterAssignedProducts() {
    var ids = products(1);
    sources.recheck(ids.getFirst(), "2026-09");
    var tech = new TechnicalDataActor(101L, "技术员", Set.of("technical:data:task:edit"));
    assertThatThrownBy(() -> service.startAdminEntry(ids.getFirst(), "2026-09", tech)).hasMessageContaining("只有管理员");
    clearInvocations(oa);
    var started = service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN);
    assertThat(started.taskStatus()).isEqualTo("UNASSIGNED");
    assertThat(started.assigneeUserId()).isNull();
    assertThat(service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN).id()).isEqualTo(started.id());
    verifyNoInteractions(oa);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_oa_recipient WHERE task_id=?", Integer.class, started.id())).isZero();
    service.publish(request(ids, 101L), ADMIN);
    assertThatThrownBy(() -> service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN)).hasMessageContaining("已分派");
  }

  @Test void productSnapshotReadsAnnualVolumeUnitFromCurrentItemExtensionTable() {
    var ids = products(1);
    Long itemId = ids.getFirst();
    jdbc.update("UPDATE oa_form_item SET annual_volume=0.4 WHERE id=?", itemId);
    jdbc.update("""
        INSERT INTO lp_oa_form_item_extra_field(oa_form_id,oa_form_item_id,business_unit_type,field_code,field_name,field_value,value_type)
        SELECT oa_form_id,id,business_unit_type,'ANNUAL_VOLUME_UNIT','预计年用量单位','TEN_THOUSAND_PIECES','TEXT'
          FROM oa_form_item WHERE id=?
        """, itemId);
    var product = service.publish(request(ids, 101L), ADMIN).items().getFirst().task().products().getFirst();
    assertThat(product.annualVolume()).isEqualByComparingTo("0.4");
    assertThat(product.annualVolumeUnit()).isEqualTo("TEN_THOUSAND_PIECES");
    assertThat(product.sourceSnapshotJson()).contains("TEN_THOUSAND_PIECES");
  }

  @Test void independentQuoteCanSaveItsOwnProfileWhileAnotherQuoteHasADraft() {
    org.mockito.Mockito.doReturn(new TechnicalBomAbsenceQuery.Result("MISSING", "NO_MATCHED_DRAWING", "无图库"))
        .when(entry).read(org.mockito.Mockito.any());
    var ids = List.of(products(1).getFirst(), products(1).getFirst());
    String material = jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?", String.class, ids.getFirst());
    jdbc.update("UPDATE oa_form_item SET material_no=? WHERE id=?", material, ids.getLast());
    jdbc.update("UPDATE lp_quote_costing_workspace SET product_code=? WHERE oa_form_item_id=?", material, ids.getLast());
    sources.recheck(ids.getFirst(), "2026-09");
    var original = service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN).products().getFirst();
    var input = new TechnicalDataProfileUpdateRequest();
    input.setExpectedVersion(original.rowVersion()); input.setProductProperty("标准品");
    input.setExpectedPlateMaterialRevision(original.profile().plateMaterial().revision());
    var saved = profiles.save(original.id(), input, ADMIN);
    sources.recheck(ids.getLast(), "2026-09");
    var consumer = service.startAdminEntry(ids.getLast(), "2026-09", ADMIN).products().getFirst();
    assertThat(consumer.modules()).filteredOn(row -> "PROFILE".equals(row.moduleType())).singleElement().satisfies(row -> {
      assertThat(row.required()).isTrue();
      assertThat(row.requirementReasonCode()).doesNotStartWith("SHARED_MODULE_");
      assertThat(row.currentVersionId()).isNull();
    });
    assertThat(consumer.modules()).filteredOn(com.sanhua.marketingcost.dto.technicaldata.TechnicalDataModuleResponse::required)
        .extracting(com.sanhua.marketingcost.dto.technicaldata.TechnicalDataModuleResponse::moduleType)
        .contains("DRAWING_BOM", "SALARY");
    // Complete-BOM entry now carries auxiliaries and solder; they await that BOM.
    assertThat(consumer.modules()).filteredOn(row -> Set.of("AUXILIARY", "SOLDER").contains(row.moduleType()))
        .hasSize(2).allSatisfy(row -> {
          assertThat(row.required()).isFalse();
          assertThat(row.requirementReasonCode()).isEqualTo("TECH_BOM_WAITING");
        });
    var other = new TechnicalDataProfileUpdateRequest();
    other.setExpectedVersion(consumer.rowVersion());
    other.setExpectedPlateMaterialRevision(consumer.profile().plateMaterial().revision());
    other.setProductProperty("非标品");
    var own = profiles.save(consumer.id(), other, ADMIN);
    assertThat(own.versionId()).isNotEqualTo(saved.versionId());
    assertThat(service.startAdminEntry(ids.getFirst(), "2026-09", ADMIN).products().getFirst()
        .profile().productProperty()).isEqualTo("标准品");
    assertThat(service.startAdminEntry(ids.getLast(), "2026-09", ADMIN).products().getFirst()
        .profile().productProperty()).isEqualTo("非标品");
    assertThat(jdbc.queryForObject("SELECT version_status FROM lp_quote_tech_data_version WHERE id=?", String.class, saved.versionId())).isEqualTo("DRAFT");
    verifyNoInteractions(oa);
  }
  @Test void uncostedProductHasOneWorkbenchRowAndOneTaskAcrossCheckedMonths() {
    long item = products(1).getFirst();
    String oaNo = jdbc.queryForObject("SELECT oa_no FROM lp_quote_costing_workspace WHERE oa_form_item_id=?", String.class, item);
    jdbc.update("""
        INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,business_unit_type,
          workspace_status,gap_count,last_checked_at,last_error_code)
        SELECT oa_no,oa_form_item_id,product_code,'2026-10',business_unit_type,workspace_status,gap_count,
          last_checked_at,last_error_code FROM lp_quote_costing_workspace WHERE oa_form_item_id=?
        """, item);
    sources.recheck(item, "2026-09");
    sources.recheck(item, "2026-10");
    assertThat(service.workbench(1,20,null,null,null,oaNo,ADMIN).total()).isOne();
    var first = service.startAdminEntry(item, "2026-09", ADMIN);
    jdbc.update("""
        INSERT INTO lp_monthly_reprice_batch(reprice_no,pricing_month,price_as_of_time,business_unit_type,status,contract_version,
          go_live_month,result_revision,check_status,checked_revision,checked_at,check_result_json)
        VALUES('TECH-CROSS-MONTH','2026-10',NOW(),'COMMERCIAL','WAIT_CONFIRM',1,'2026-09',1,'PASSED',1,NOW(),'{}')
        """);
    try {
      assertThat(service.detail(first.id(), ADMIN).accountingMonth()).isEqualTo("2026-09");
      jdbc.update("UPDATE lp_monthly_reprice_batch SET confirmed_at=NOW(),confirmed_by='test',status='CONFIRMED' WHERE reprice_no='TECH-CROSS-MONTH'");
      assertThat(service.detail(first.id(), ADMIN).accountingMonth()).isEqualTo("2026-10");
      assertThat(service.detail(first.id(), ADMIN).products().getFirst().accountingMonth()).isEqualTo("2026-10");
      assertThat(service.workbench(1,20,null,"2026-09",null,oaNo,item,ADMIN).total()).isZero();
      assertThatThrownBy(() -> service.startAdminEntry(item,"2026-09",ADMIN)).isInstanceOf(RuntimeException.class);
      assertThat(service.workbench(1,20,null,"2026-10",null,oaNo,item,ADMIN).records())
          .singleElement().satisfies(row -> assertThat(row.taskId()).isEqualTo(first.id()));
      assertThat(service.startAdminEntry(item, "2026-10", ADMIN).id()).isEqualTo(first.id());
      var dispatch = new TechnicalDataTaskPublishRequest();
      dispatch.setRequestId(UUID.randomUUID().toString());
      dispatch.setOaFormItemIds(List.of(item));
      dispatch.setAssigneeUserId(101L);
      dispatch.setAccountingMonth("2026-10");
      dispatch.setCheckFingerprints(Map.of(item,sources.lockAndRead(item,"2026-10").check().fingerprint()));
      assertThat(service.publish(dispatch,ADMIN).items().getFirst().task().id()).isEqualTo(first.id());
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_task WHERE oa_form_item_id=?", Integer.class,item)).isOne();
      var page = service.workbench(1,20,null,null,null,oaNo,ADMIN);
      assertThat(page.total()).isOne();
      assertThat(page.records()).singleElement().satisfies(row -> assertThat(row.assigneeUserId()).isEqualTo(101L));
      org.mockito.Mockito.verify(oa).submit(org.mockito.ArgumentMatchers.any());
    } finally {
      jdbc.update("DELETE FROM lp_monthly_reprice_batch WHERE reprice_no='TECH-CROSS-MONTH'");
    }
  }
  @Test void sameProductInAnotherMonthCannotStartAnotherSupplement() {
    List<Long> ids = products(2);
    var september = service.publish(request(ids, 101L), ADMIN);
    jdbc.update("INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,business_unit_type,workspace_status,gap_count,last_checked_at,last_error_code) "
        + "SELECT oa_no,oa_form_item_id,product_code,'2026-10',business_unit_type,workspace_status,gap_count,last_checked_at,last_error_code "
        + "FROM lp_quote_costing_workspace WHERE oa_form_item_id=? AND period_month='2026-09'", ids.get(0));
    var next = request(List.of(ids.get(0)), 101L); next.setAccountingMonth("2026-10");
    next.setCheckFingerprints(Map.of(ids.getFirst(), sources.lockAndRead(ids.getFirst(), "2026-10").check().fingerprint()));
    assertThatThrownBy(() -> service.publish(next, ADMIN)).hasMessageContaining("原技术员尚有未完成办理");
    assertThatThrownBy(() -> service.startAdminEntry(ids.getFirst(), "2026-10", ADMIN)).hasMessageContaining("管理员不能直接补录");
    assertThat(service.detail(september.items().getFirst().task().id(), ADMIN).assigneeUserId()).isEqualTo(101L);
    org.mockito.Mockito.verify(oa).submit(org.mockito.ArgumentMatchers.any());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_task WHERE oa_form_item_id=?", Integer.class, ids.getFirst())).isEqualTo(1);
  }
  @Test void uncheckedNoGapForgedFieldsAndCrossBusinessUnitAreRejected() {
    List<Long> ids = products(1);
    var request = request(ids, 101L);
    request.captureUnknownField("validPackageSource", true);
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("未知字段");
    when(u9.read(org.mockito.ArgumentMatchers.any())).thenReturn(
        com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult.available("U9","V1","B1",2));
    // 分派按 U9 料品档案检查产品属性。无缺项产品也需要同组织的有效公共资料。
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,organization_code,product_attr,unit,active_flag,import_batch_id,source_type)
        SELECT material_no,'COMMERCIAL','标准品','只',1,material_no,'EXCEL' FROM oa_form_item WHERE id=?
        """, ids.getFirst());
    // U9 alone does not imply an effective salary. Supply the actual public source
    // required by the current rule before asserting that this product has no gaps.
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,subject_name,
          source_table,source_row_ids,amount_yuan,business_unit_type)
        SELECT 2026,'SALARY_DIRECT',material_no,'2026-01','0301','直接人工工资',
          'cms_workshop_labor_raw','1',1,'COMMERCIAL' FROM oa_form_item WHERE id=?
        """, ids.getFirst());
    // 非包装辅料也是独立的公共缺口。只有明确有科目、金额后才是无缺项产品。
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,subject_name,
          source_table,source_row_ids,amount_yuan,business_unit_type)
        SELECT 2026,'AUX_SUBJECT',material_no,'2026-01','0201','工艺辅料',
          'cms_product_subject_cost_raw','1',0,'COMMERCIAL' FROM oa_form_item WHERE id=?
        """, ids.getFirst());
    assertThatThrownBy(() -> service.publish(request(ids, 101L), ADMIN)).hasMessageContaining("无需分派");
    jdbc.update("UPDATE lp_quote_costing_workspace SET gap_count=1,last_checked_at=NULL WHERE oa_form_item_id=?", ids.getFirst());
    assertThatThrownBy(() -> service.publish(request(ids, 101L), ADMIN)).hasMessageContaining("尚未执行");
    authenticate(false, "HOUSEHOLD");
    assertThatThrownBy(() -> service.publish(request(ids, 101L), ADMIN)).hasMessageContaining("业务单元");
  }
  @Test void taskReadDoesNotLeakAnotherTechniciansProduct() {
    var first = service.publish(request(products(1), 101L), ADMIN).items().getFirst();
    var unrelated = new TechnicalDataActor(102L, "其他技术员", Set.of("technical:data:task:list"));
    assertThatThrownBy(() -> service.detail(first.task().id(), unrelated))
        .isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("只能查看");
    assertThat(service.detail(first.task().id(), ADMIN).id()).isEqualTo(first.task().id());
  }
  @Test void sourceChangedAfterPreviewRejectsStaleBatchWithoutCreatingAnyTask() {
    var ids = products(2);
    var preview = request(ids,101L);
    when(u9.read(org.mockito.ArgumentMatchers.any())).thenReturn(
        com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult.available("U9","V2","B2",3));
    assertThatThrownBy(() -> service.publish(preview,ADMIN)).hasMessageContaining("来源或缺口已变化");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_task WHERE oa_form_item_id IN (?,?)",
        Integer.class, ids.get(0),ids.get(1))).isZero();
  }
  private TechnicalDataTaskPublishRequest split(List<Long> ids) {
    var command = request(ids, 101L);
    command.setAssigneeUserId(null);
    command.setAssigneeUserIds(List.of(101L, 102L));
    command.setProductAssignees(ids.stream().collect(java.util.stream.Collectors.toMap(
        id -> id, id -> ids.indexOf(id) < 3 ? 101L : 102L)));
    return command;
  }

  @Test void fiveProductsGoToTwoNamedOwnersInOneDispatchAndReplayCannotChangeAllocation() {
    var ids = products(5);
    var request = split(ids);
    var result = service.publish(request, ADMIN);
    assertThat(result.items()).hasSize(5).allSatisfy(item -> {
      long owner = request.getProductAssignees().get(item.oaFormItemId());
      assertThat(item.task().assigneeUserId()).isEqualTo(owner);
      assertThat(item.task().products().getFirst().modules()).filteredOn(module -> module.required())
          .isNotEmpty().allSatisfy(module -> assertThat(module.assigneeUserId()).isEqualTo(owner));
      assertThat(jdbc.queryForList("SELECT assignee_user_id FROM lp_quote_tech_oa_recipient WHERE task_id=? AND active_flag=1",
          Long.class, item.task().id())).containsExactly(owner);
    });
    assertThat(service.publish(request, ADMIN).batchId()).isEqualTo(result.batchId());
    request.getProductAssignees().put(ids.get(1), 102L);
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("不能更换");
    org.mockito.Mockito.verify(oa).submit(org.mockito.ArgumentMatchers.argThat(body ->
        body.at("/formData/dataDetails/0/dataKey").asText().equals("jsy")
        && body.at("/formData/dataDetails/0/dataOptions").size() == 2
        && body.at("/formData/dataDetails/0/dataOptions/0/optionId").asText().equals("TEST101")
        && body.at("/formData/dataDetails/0/dataOptions/1/optionId").asText().equals("TEST102")
        && body.path("remark").asText().contains("/collaboration/technical-data/forms/")));
  }

  @Test void secondExplicitDispatchUsesTheActualOaReplyAndPreservesTheFirstProduct() {
    var ids = products(2);
    var first = request(List.of(ids.getFirst()), 101L);
    var other = request(List.of(ids.getLast()), 102L);
    var batch = service.publish(first, ADMIN);
    assertThat(service.publish(first, ADMIN).batchId()).isEqualTo(batch.batchId());
    org.mockito.Mockito.doReturn(new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("test",
        com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.REJECTED, 200, "1200504",
        "无流程提交权限，请检查核算员是否已经操作", null, null, 1)).when(oa).submit(org.mockito.ArgumentMatchers.any());
    var rejected = service.publish(other, ADMIN);
    assertThat(rejected.oaResult().errorCode()).isEqualTo("1200504");
    assertThat(rejected.items().getFirst().task().taskStatus()).isEqualTo("UNASSIGNED");
    assertThat(service.detail(batch.items().getFirst().task().id(), ADMIN).assigneeUserId()).isEqualTo(101L);
    assertThat(service.publish(other, ADMIN).batchId()).isEqualTo(rejected.batchId());
    org.mockito.Mockito.verify(oa, org.mockito.Mockito.times(2)).submit(org.mockito.ArgumentMatchers.any());
  }

  @Test void partialOrAmbiguousProductAssignmentsFailBeforeSendingOrCreatingAnyTask() {
    var ids = products(5);
    var request = split(ids);
    var owners = request.getProductAssignees();
    owners.remove(ids.getLast());
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("产品");
    owners.put(123456789L, 102L);
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("产品");
    owners.remove(123456789L);
    owners.put(ids.getLast(), 103L);
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("技术员");
    owners.put(ids.getLast(), 102L);
    request.setAssigneeUserIds(List.of(101L, 102L, 103L));
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("技术员");
    request.setAssigneeUserIds(List.of(101L, 102L, 102L));
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("技术员");
    request.setAssigneeUserIds(List.of(101L, 102L));
    request.setAssigneeUserId(101L);
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("分工");
    request.setAssigneeUserId(null);
    request.setModuleAssignees(Map.of("PROFILE", 102L));
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("分工");
    request.setModuleAssignees(null);
    when(users.findPermissionsByUserId(102L)).thenReturn(Set.of());
    assertThatThrownBy(() -> service.publish(request, ADMIN)).hasMessageContaining("办理权限");
    verifyNoInteractions(oa);
    for (var id : ids) assertThat(jdbc.queryForObject(
        "SELECT COUNT(*) FROM lp_quote_tech_task WHERE oa_form_item_id=?", Integer.class, id)).isZero();
  }

  @Test void sameDispatchRequestIsReplayedWithoutCallingOaAgain() {
    var ids=products(2);var command=request(ids,101L);
    var first=service.publish(command,ADMIN);var replay=service.publish(command,ADMIN);
    assertThat(first.oaResult().status().name()).isEqualTo("SUCCESS");
    assertThat(replay.batchId()).isEqualTo(first.batchId());
    assertThat(replay.items()).hasSize(2).allSatisfy(item -> assertThat(item.action()).isEqualTo("REPLAY"));
    org.mockito.Mockito.verify(oa,org.mockito.Mockito.times(1)).submit(org.mockito.ArgumentMatchers.any());
    command.setAssigneeUserId(102L);
    assertThatThrownBy(() -> service.publish(command,ADMIN)).hasMessageContaining("不能更换");
  }

  @Test void recheckNeverChangesAnAlreadyDispatchedScope() {
    var task=service.publish(request(products(1),101L),ADMIN).items().getFirst().task();
    var before=modules.selectByTaskId(task.id()).stream().filter(m -> m.getRequiredFlag()==1).map(m -> m.getModuleType()).toList();
    new org.springframework.transaction.support.TransactionTemplate(transactions).executeWithoutResult(status -> {
      var loaded = taskMapper.selectByIdForUpdate(task.id());
      assertThat(loaded.getOaAssignmentVersion()).isPositive();
      assertThat(loaded.getExternalTaskStatus()).isEqualTo("PUBLISHED");
      refresh.refresh(loaded,List.of(new TechnicalDataModuleRequirement("PROFILE",false,"AVAILABLE","新来源",
          TechnicalDataAvailability.AVAILABLE,"new",java.time.LocalDateTime.now())));
    });
    assertThat(modules.selectByTaskId(task.id()).stream().filter(m -> m.getRequiredFlag()==1).map(m -> m.getModuleType()).toList()).isEqualTo(before);
    org.mockito.Mockito.verify(oa,org.mockito.Mockito.times(1)).submit(org.mockito.ArgumentMatchers.any());
  }

  @Test void rejectedDispatchReturnsToUnassignedAndCanBeExplicitlyAssignedAgain() {
    var ids=products(1);
    var command=request(ids,101L);
    org.mockito.Mockito.doReturn(new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("test",
        com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.REJECTED,200,"1200302",
        "requestId数据错误",null,null,1)).when(oa).submit(org.mockito.ArgumentMatchers.any());
    var rejected=service.publish(command,ADMIN);
    var task=service.detail(rejected.items().getFirst().task().id(),ADMIN);
    assertThat(task.taskStatus()).isEqualTo("UNASSIGNED");
    assertThat(task.assigneeUserId()).isNull();
    assertThat(service.publish(command,ADMIN).batchId()).isEqualTo(rejected.batchId());
    org.mockito.Mockito.verify(oa,org.mockito.Mockito.times(1)).submit(org.mockito.ArgumentMatchers.any());
    org.mockito.Mockito.doAnswer(call -> {
      com.fasterxml.jackson.databind.node.ObjectNode body=call.getArgument(0);
      return new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("test",
          com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.SUCCESS,200,"0","成功",
          body.path("requestId").asText(),null,1);
    }).when(oa).submit(org.mockito.ArgumentMatchers.any());
    var accepted=service.publish(request(ids,102L),ADMIN);
    assertThat(accepted.oaResult().status().name()).isEqualTo("SUCCESS");
    assertThat(accepted.items().getFirst().task().assigneeUserId()).isEqualTo(102L);
    assertThat(accepted.items().getFirst().task().id()).isEqualTo(task.id());
    org.mockito.Mockito.verify(oa,org.mockito.Mockito.times(2)).submit(org.mockito.ArgumentMatchers.any());
  }

  @Test void threeMissingPricesCanBeRedispatchedFromTheSameUnassignedTask() {
    var ids = products(1);
    var prepared = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult();
    var summary = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateResult();
    summary.setStatus("PARTIAL"); prepared.setSummary(summary);
    for (int i = 1; i <= 3; i++) {
      String code = "DISPATCH-PRICE-" + ids.getFirst() + "-" + i;
      var material = new com.sanhua.marketingcost.entity.MaterialMasterRaw();
      material.setMaterialCode(code); material.setOrganizationCode("COMMERCIAL"); material.setUnit("只");
      material.setActiveFlag(1); material.setImportBatchId(code); material.setSourceType("EXCEL");
      materials.insert(material);
      var gap = new com.sanhua.marketingcost.entity.PricePrepareGap();
      gap.setGapMaterialCode(code); gap.setGapType("MISSING_PRICE"); gap.setReasonCode("MISSING");
      prepared.getGaps().add(gap);
    }
    when(pricePreparation.calculate(org.mockito.ArgumentMatchers.any())).thenReturn(prepared);
    when(pricePreparation.calculateForTechnical(org.mockito.ArgumentMatchers.any())).thenReturn(prepared);
    jdbc.update("UPDATE lp_quote_costing_workspace SET current_bom_build_batch_id='price-dispatch-test' WHERE oa_form_item_id=?", ids.getFirst());
    org.mockito.Mockito.doReturn(new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("test",
        com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.REJECTED,200,"test",
        "受控拒绝",null,null,1)).when(oa).submit(org.mockito.ArgumentMatchers.any());
    var first = service.publish(request(ids, 101L), ADMIN);
    Long taskId = first.items().getFirst().task().id();
    assertThat(service.detail(taskId, ADMIN).taskStatus()).isEqualTo("UNASSIGNED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_price_claim c JOIN lp_quote_tech_module m ON m.id=c.owner_module_id JOIN lp_quote_tech_product p ON p.id=m.product_id WHERE p.task_id=?", Integer.class, taskId)).isEqualTo(3);
    org.mockito.Mockito.doAnswer(call -> {
      com.fasterxml.jackson.databind.node.ObjectNode body = call.getArgument(0);
      return new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("test",
          com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.SUCCESS,200,"0","成功",
          body.path("requestId").asText(),null,1);
    }).when(oa).submit(org.mockito.ArgumentMatchers.any());
    var second = service.publish(request(ids, 102L), ADMIN);
    assertThat(second.oaResult().status().name()).isEqualTo("SUCCESS");
    assertThat(second.items().getFirst().task().id()).isEqualTo(taskId);
    assertThat(modules.selectByTaskId(taskId)).filteredOn(row -> "PRICE".equals(row.getModuleType()))
        .singleElement().satisfies(row -> assertThat(row.getAssigneeUserId()).isEqualTo(102L));
    org.mockito.Mockito.verify(oa, org.mockito.Mockito.times(2)).submit(org.mockito.ArgumentMatchers.any());
  }

  private List<Long> products(int count) {
    long formId = IDS.incrementAndGet(); String oaNo = "FI-SC-005-20260925-TW01-" + formId;
    jdbc.update("INSERT INTO oa_form(id,oa_no,process_code,business_unit_type,deleted) VALUES(?,?,'FI-SC-005','COMMERCIAL',0)", formId, oaNo);
    jdbc.update("INSERT INTO lp_oa_quote_document(source_system,environment,external_document_id,oa_form_id,source_version) VALUES('HZ_KG_OA_TST','TEST',?,?,1)","FLOW-"+formId,formId);
    return java.util.stream.IntStream.range(0, count).mapToObj(i -> {
      long itemId = IDS.incrementAndGet();
      jdbc.update("INSERT INTO oa_form_item(id,oa_form_id,seq,material_no,product_name,sunl_model,spec,product_attr,business_unit_type,deleted) "
          + "VALUES(?,?,?,?,'演练产品','TW01-MODEL','SPEC','标准品','COMMERCIAL',0)", itemId, formId, i + 1, "TW01-MATERIAL-" + itemId);
      jdbc.update("INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,business_unit_type,workspace_status,gap_count,last_checked_at,last_error_code,last_error_message) "
          + "VALUES(?,?,?,'2026-09','COMMERCIAL','WAIT_BOM',1,NOW(),'BOM_MISSING','目标组织未找到有效BOM')", oaNo, itemId, "TW01-MATERIAL-" + itemId);
      return itemId;
    }).toList();
  }
  private TechnicalDataTaskPublishRequest request(List<Long> ids, long assignee) {
    var request = new TechnicalDataTaskPublishRequest(); request.setRequestId(UUID.randomUUID().toString());
    request.setOaFormItemIds(ids); request.setAccountingMonth("2026-09"); request.setAssigneeUserId(assignee);
    request.setCheckFingerprints(ids.stream().collect(java.util.stream.Collectors.toMap(
        id -> id, id -> sources.lockAndRead(id,"2026-09").check().fingerprint())));
    return request;
  }
  private static void authenticate(boolean admin, String businessUnit) {
    var auth = new UsernamePasswordAuthenticationToken("tester", "unused", List.of(new SimpleGrantedAuthority(
        admin ? "*:*:*" : "ingest:quote:cost-run:execute")));
    auth.setDetails(Map.of("businessUnitType", businessUnit));
    SecurityContextHolder.getContext().setAuthentication(auth);
  }
}
