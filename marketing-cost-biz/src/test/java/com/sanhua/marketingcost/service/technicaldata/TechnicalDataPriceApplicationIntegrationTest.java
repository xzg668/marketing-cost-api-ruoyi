package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration") @Transactional
@org.springframework.test.context.TestPropertySource(properties =
    "quote.technical-data.attachments-root=${java.io.tmpdir}/technical-price-slips-${random.uuid}")
class TechnicalDataPriceApplicationIntegrationTest extends OriginalPricingIntegrationTestBase {
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataPreviewService externalCurrentInspection;
  @org.junit.jupiter.api.BeforeEach void currentSourceBoundary() {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(externalCurrentInspection);
  }

  private static final TechnicalDataActor WANG = new TechnicalDataActor(101L, "王工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor LI = new TechnicalDataActor(102L, "李工", Set.of("technical:data:task:edit"));
  @Autowired TechnicalDataPriceApplicationService service;
  @Autowired TechnicalPriceSlips slips;
  @Autowired QuoteTechnicalDataPersistenceService persistence;
  @Autowired QuoteTechnicalDataRepository repository;
  @Autowired TechnicalDataPriceOwnership ownership;
  @Autowired TechnicalDataVersionContentCodec codec;
  @Autowired TechnicalDataParticipantVersions versions;
  @Autowired TechnicalDataSubmissionValidationService validation;
  @Autowired TechnicalDataPricePublication publication;
  @Autowired TechnicalDataAdminDirectSave adminDirect;
  @Autowired com.sanhua.marketingcost.service.impl.TechnicalPriceSourceResolverImpl priceCalculator;
  @Autowired com.sanhua.marketingcost.mapper.PriceFixedItemMapper fixed;
  @Autowired com.sanhua.marketingcost.mapper.PriceLinkedItemMapper linked;
  @Autowired com.sanhua.marketingcost.mapper.PriceVariableBindingMapper bindings;
  @Autowired com.sanhua.marketingcost.integration.oa.OaMessageCodec messages;
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Autowired org.mybatis.spring.SqlSessionTemplate sqlSession;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  @Autowired com.sanhua.marketingcost.mapper.MaterialMasterRawMapper materials;
  @Autowired com.sanhua.marketingcost.service.MaterialPriceRouterService router;
  @Autowired com.sanhua.marketingcost.service.pricing.FixedPriceResolver fixedResolver;
  @MockBean TechnicalDataPriceRequirements requirements;
  @MockBean TechnicalDataPriceReferences references;
  private Long productId;
  @Autowired com.sanhua.marketingcost.service.financefactor.FinanceFactorPublicationService finance;
  private String material;

  @BeforeEach void fixture() throws Exception {
    try (var input = getClass().getResourceAsStream("/finance-factor/commercial-original.xlsx")) {
      byte[] bytes = Objects.requireNonNull(input).readAllBytes();
      var scope = new com.sanhua.marketingcost.dto.FinanceFactorImportContext("COMMERCIAL","210","2026-09",null,"CU_90000");
      var preview = finance.preview(bytes,"财务.xlsx",scope);
      finance.publish(bytes,"财务.xlsx",scope,preview.previewFingerprint(),"integration");
    }
    material = "TW15-" + UUID.randomUUID().toString().substring(0,8);
    productId = product(101L, "王工", "2026-09");
    when(requirements.check(any(), any())).thenReturn(check("MISSING", "basis"));
  }

  @Test void specificationOnlyPricesKeepSeparateClaimsAndPublishActualBlankCodeSpecification() {
    var admin=new TechnicalDataActor(1L,"管理员",Set.of("ROLE_admin", "*:*:*"), null, "admin");
    var task=repository.findProduct(productId).orElseThrow().getTaskId();
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='UNASSIGNED',assignee_user_id=NULL,assignee_name=NULL WHERE id=?",task);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?",productId);
    var a=new TechnicalDataPriceRequirement("spec-a","","包装A","同型号","210","只","CNY",List.of("PACKAGE"),"MISSING",null,"缺价",material+"-A");
    var b=new TechnicalDataPriceRequirement("spec-b","","包装B","同型号","210","只","CNY",List.of("PACKAGE"),"MISSING",null,"缺价",material+"-B");
    when(requirements.check(any(),any())).thenReturn(new TechnicalDataPriceRequirementsResponse(List.of(a,b),List.of(),"basis"));
    var request=input("FIXED",0);var first=request.getItems().getFirst();first.setItemKey("spec-a");first.setUnitPrice(new BigDecimal("2.75"));
    var other=new TechnicalDataPriceSaveRequest.Item();other.setItemKey("spec-b");other.setEntryMode("FIXED");other.setUnitPrice(new BigDecimal("4.5"));request.setItems(List.of(first,other));
    var saved=service.save(productId,request,admin);assertThat(saved.issues()).isEmpty();
    assertThat(saved.content().items()).extracting(row->row.specification()).containsExactly(material+"-A",material+"-B");
    assertThat(saved.content().items()).extracting(row->row.itemKey()).containsExactly("spec-a","spec-b");
    assertThat(personal(productId,a.claimKey("COMMERCIAL")).productId()).isEqualTo(productId);
    assertThat(personal(productId,b.claimKey("COMMERCIAL")).productId()).isEqualTo(productId);
    assertThat(ownership.find("")).isNull();
    var result=adminDirect.save(task,new TechnicalDataAdminDirectSave.Request(saved.expectedVersion()),admin);assertThat(result.effectiveVersionId()).isNotNull();
    var rows=jdbc.queryForList("SELECT material_code,spec_model,unit,fixed_price FROM lp_price_fixed_item WHERE technical_version_id=? ORDER BY technical_item_key",result.effectiveVersionId());
    assertThat(rows).hasSize(2);assertThat(rows).extracting(row->row.get("material_code")).containsOnly("");
    assertThat(rows).extracting(row->row.get("spec_model")).containsExactly(material+"-A",material+"-B");
  }

  @Test void priceSlipsRemainIndependentOfPricesAndCannotBeUploadedAfterSubmission() throws Exception {
    byte[] pdf = TechnicalDataSalaryPdfStoreTest.pdf(1);
    var first = slips.upload(productId, 0, "本产品批单.pdf", pdf, WANG);
    var second = slips.upload(productId, 0, "追加批单.pdf", TechnicalDataSalaryPdfStoreTest.pdf(2), WANG);
    assertThat(slips.list(productId, null, WANG).files()).containsExactlyInAnyOrder(first, second);
    assertThat(slips.download(productId, null, first.sha256(), WANG).bytes()).isEqualTo(pdf);
    var product = repository.findProduct(productId).orElseThrow();
    assertThat(product.getCurrentEditVersionId()).isNull();
    assertThat(product.getRowVersion()).isZero();
    assertThat(repository.maxVersionNo(productId)).isZero();
    verifyNoInteractions(requirements, references);
    var input = input("FIXED", 0);
    input.getItems().getFirst().setUnitPrice(new BigDecimal("12.123456789"));
    var saved = service.save(productId, input, WANG);
    assertThat(slips.upload(productId, saved.expectedVersion(), "重试.pdf", pdf, WANG)).isEqualTo(first);
    assertThat(service.get(productId, null, WANG).content()).isEqualTo(saved.content());
    assertThatThrownBy(() -> slips.upload(productId, 0, "过期.pdf", pdf, WANG)).hasMessageContaining("其他会话修改");
    var approved = approve(saved);
    assertThat(slips.list(productId, approved.getId(), WANG).editable()).isFalse();
    assertThat(slips.list(productId, approved.getId(), WANG).files()).containsExactlyInAnyOrder(first, second);
    assertThat(slips.download(productId, approved.getId(), first.sha256(), WANG).bytes()).isEqualTo(pdf);
    var locked = repository.findProduct(productId).orElseThrow();
    assertThatThrownBy(() -> slips.upload(productId, locked.getRowVersion(), "锁定.pdf", pdf, WANG))
        .isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("无权");
    assertThat(codec.prices(repository.findVersion(approved.getId()).orElseThrow())).isEqualTo(saved.content());
  }

  @Test void slipsCheckOwnerProductAndOaScopeOnEveryOperation() throws Exception {
    byte[] pdf = TechnicalDataSalaryPdfStoreTest.pdf(1);
    var first = slips.upload(productId, 0, "批单.pdf", pdf, WANG);
    var another = product(101L, "王工", "2026-09");
    assertThat(slips.list(another, null, WANG).files()).isEmpty();
    assertThatThrownBy(() -> slips.download(another, null, first.sha256(), WANG)).hasMessageContaining("无权");
    var wrongForm = new TechnicalDataActor(101L, "王工", WANG.authorities(), 999L);
    for (var actor : List.of(LI, wrongForm)) {
      assertThatThrownBy(() -> slips.list(productId, null, actor)).hasMessageContaining("无权");
      assertThatThrownBy(() -> slips.download(productId, null, first.sha256(), actor)).hasMessageContaining("无权");
      assertThatThrownBy(() -> slips.upload(productId, 0, "其他人.pdf", pdf, actor)).hasMessageContaining("无权");
    }
    assertThatThrownBy(() -> slips.upload(productId, null, "无版本.pdf", pdf, WANG)).hasMessageContaining("刷新");
    assertThat(jdbc.update("UPDATE lp_quote_tech_module SET oa_edit_allowed=0 WHERE product_id=? AND module_type='PRICE'", productId)).isOne();
    // 模拟下一次 HTTP 请求，不能沿用本测试事务中 JDBC 更新前的 MyBatis 查询缓存。
    sqlSession.clearCache();
    assertThat(slips.list(productId, null, WANG).editable()).isFalse();
    assertThatThrownBy(() -> slips.upload(productId, 0, "暂停.pdf", pdf, WANG)).hasMessageContaining("无权");
  }

  @Test void optionalSlipsDoNotCreateAPriceRequirementOrExposeADraftToOtherParticipants() throws Exception {
    requireSalaryOnly();
    var taskId = repository.findProduct(productId).orElseThrow().getTaskId();
    var formId = repository.findTask(taskId).orElseThrow().getOaFormId();
    var owner = new TechnicalDataActor(101L, "王工", WANG.authorities(), formId);
    byte[] pdf = TechnicalDataSalaryPdfStoreTest.pdf(1);
    var saved = slips.upload(productId, 0, "价格已齐.pdf", pdf, owner);
    assertThat(slips.list(productId, null, owner).files()).containsExactly(saved);
    assertThat(repository.maxVersionNo(productId)).isZero();
    var price = repository.lockModules(productId).stream().filter(m -> "PRICE".equals(m.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getRequiredFlag()).isZero();
    assertThat(price.getModuleStatus()).isEqualTo("NOT_REQUIRED");
    assertThat(price.getCurrentVersionId()).isNull();
    verifyNoInteractions(requirements, references);

    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1, module_status='PENDING',assignee_user_id=102,
          entry_mode='MANUAL',source_availability='MISSING' WHERE product_id=? AND module_type='AUXILIARY'
        """, productId);
    sqlSession.clearCache();
    assertThat(slips.list(productId, null, LI).files()).isEmpty();
    assertThatThrownBy(() -> slips.upload(productId, 0, "其他办理人.pdf", pdf, LI)).hasMessageContaining("无权");
    assertThatThrownBy(() -> slips.download(productId, null, saved.sha256(), LI)).hasMessageContaining("无权");
  }

  private void requireSalaryOnly() {
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=0, module_status='NOT_REQUIRED',
          entry_mode='NONE',source_availability='AVAILABLE',assignee_user_id=NULL
        WHERE product_id=? AND module_type='PRICE'
        """, productId);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1, module_status='PENDING',
          entry_mode='MANUAL',source_availability='MISSING' WHERE product_id=? AND module_type='SALARY'
        """, productId);
    sqlSession.clearCache();
  }

  @Test void returnedSubmissionWithoutPriceKeepsOnlyItsOriginalSlipsWhenPriceBecomesRequired() throws Exception {
    requireSalaryOnly();
    var pdf = TechnicalDataSalaryPdfStoreTest.pdf(1);
    var first = slips.upload(productId, 0, "原批单.pdf", pdf, WANG);
    var original = new QuoteTechDataVersion();
    original.setProductId(productId);
    original.setVersionNo(1);
    original.setCreatedBy(WANG.userId());
    var modules = repository.lockModules(productId).stream()
        .filter(module -> "SALARY".equals(module.getModuleType())).toList();
    var snapshot = codec.moduleSnapshots(modules);
    original.setReferenceSnapshotJson(codec.referenceSnapshotJson(snapshot));
    var product = repository.findProduct(productId).orElseThrow();
    original.setSourceFactsJson(codec.sourceFactsJson(product.getSourceSnapshotJson(), modules));
    persistence.createVersion(original);
    var copy = repository.findVersion(original.getId()).orElseThrow();
    copy.setContentFingerprint(codec.fingerprint(copy, snapshot, List.of(), List.of(), List.of()));
    var frozen = versions.transition(copy, "FROZEN", WANG.userId());
    var sent = versions.transition(frozen, "SUBMITTED", WANG.userId());
    var returned = versions.transition(sent, "RETURNED", WANG.userId());
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1, module_status='PENDING',assignee_user_id=101,
          entry_mode='MANUAL',source_availability='MISSING' WHERE product_id=? AND module_type='PRICE'
        """, productId);
    sqlSession.clearCache();
    var later = slips.upload(productId, 0, "退回后.pdf", TechnicalDataSalaryPdfStoreTest.pdf(2), WANG);
    assertThat(slips.list(productId, null, WANG).files()).containsExactlyInAnyOrder(first, later);
    assertThat(slips.list(productId, returned.getId(), WANG).files()).containsExactly(first);
    assertThat(slips.download(productId, returned.getId(), first.sha256(), WANG).bytes()).isEqualTo(pdf);
    assertThatThrownBy(() -> slips.download(productId, returned.getId(), later.sha256(), WANG)).hasMessageContaining("无权");
  }

  @Test void fixedDraftKeepsExactPriceAndDiscardsOtherModes() {
    var request = input("FIXED", 0); var item = request.getItems().getFirst();
    item.setUnitPrice(new BigDecimal("12.123456789")); item.setFormula("old formula"); item.setReferenceId(999L);
    item.setParameters(new TechnicalDataSupplementContent.PriceParameters(BigDecimal.ONE,null,"克",null,null,null));
    var saved = service.save(productId, request, WANG);
    var value = saved.content().items().getFirst();
    assertThat(saved.issues()).isEmpty(); assertThat(saved.moduleStatus()).isEqualTo("READY");
    assertThat(value.unitPrice()).isEqualByComparingTo("12.123456789");
    assertThat(value.formula()).isNull(); assertThat(value.reference()).isNull(); assertThat(value.parameters()).isNull();
    assertThat(personal(productId,material).productId()).isEqualTo(productId);
    assertThat(codec.prices(repository.findVersion(saved.versionId()).orElseThrow())).isEqualTo(saved.content());
    verifyNoInteractions(references);
  }

  @Test void adminDirectSavePublishesValidatedFixedPriceWithoutOaSubmission() {
    var admin = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
    var taskId = repository.findProduct(productId).orElseThrow().getTaskId();
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='UNASSIGNED',assignee_user_id=NULL,assignee_name=NULL WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?", productId);
    var request = input("FIXED", 0);
    request.getItems().getFirst().setUnitPrice(new BigDecimal("83.715929"));
    var saved = service.save(productId, request, admin);
    var result = adminDirect.save(taskId, new TechnicalDataAdminDirectSave.Request(saved.expectedVersion()), admin);
    assertThat(result.effectiveVersionId()).isNotNull();
    assertThat(jdbc.queryForObject("SELECT fixed_price FROM lp_price_fixed_item WHERE technical_version_id=? AND material_code=? AND technical_publication_status='AVAILABLE'", BigDecimal.class,
        result.effectiveVersionId(), material)).isEqualByComparingTo("83.715929");
    assertThat(ownership.source(material,"210","COMMERCIAL","只","CNY").versionId()).isEqualTo(result.effectiveVersionId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, taskId)).isZero();
    assertThat(service.get(productId, null, admin).editable()).isFalse();
  }

  @Test void incompleteDraftPersistsButCannotPassSubmissionValidation() {
    var saved = service.save(productId, input("FIXED", 0), WANG);
    assertThat(saved.moduleStatus()).isEqualTo("EDITING");
    assertThat(saved.content().items().getFirst().unitPrice()).isNull();
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(), repository.findVersion(saved.versionId()).orElseThrow()))
        .anyMatch(message -> message.contains("必须大于 0"));
  }

  @Test void bothSubmittedPricesKeepTheirDeclarationAndFirstEffectivePriceWins() {
    var admin=new TechnicalDataActor(1L,"管理员",Set.of("ROLE_admin","*:*:*"),null,"admin");
    long second=product(102L,"李工","2026-12");
    for (long id:List.of(productId,second)) {
      jdbc.update("UPDATE lp_quote_tech_task SET task_status='UNASSIGNED',assignee_user_id=NULL,assignee_name=NULL WHERE id=?",
          repository.findProduct(id).orElseThrow().getTaskId());
      jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?",id);
    }
    var firstInput=input("FIXED",0);firstInput.getItems().getFirst().setUnitPrice(new BigDecimal("2.5"));
    var secondInput=input("FIXED",0);secondInput.getItems().getFirst().setUnitPrice(new BigDecimal("1.8"));
    var first=service.save(productId,firstInput,admin);
    var later=service.save(second,secondInput,admin);
    assertThat(ownership.source(material,"210","COMMERCIAL","只","CNY")).isNull();
    var winner=adminDirect.save(later.taskId(),new TechnicalDataAdminDirectSave.Request(later.expectedVersion()),admin);
    assertThat(winner.effectiveVersionId()).isNotNull();
    var loser=adminDirect.save(first.taskId(),new TechnicalDataAdminDirectSave.Request(first.expectedVersion()),admin);
    assertThat(loser.effectiveVersionId()).isNotNull();
    assertThat(ownership.source(material,"210","COMMERCIAL","只","CNY").productId()).isEqualTo(second);
    assertThat(ownership.source(material,"220","COMMERCIAL","只","CNY")).isNull();
    assertThat(ownership.source(material,"210","COMMERCIAL","克","CNY")).isNull();
    var laterApproved=repository.findVersion(loser.effectiveVersionId()).orElseThrow();
    assertThat(codec.prices(laterApproved).items().getFirst().unitPrice()).isEqualByComparingTo("2.5");
    assertThat(publication.statuses(laterApproved).getFirst().message()).contains("财务","1.8");
    assertThat(publication.confirmProduct(productId)).isFalse();
    assertThat(jdbc.queryForList("SELECT fixed_price FROM lp_price_fixed_item WHERE material_code=? AND technical_publication_status='AVAILABLE'",BigDecimal.class,material)).singleElement().satisfies(v->assertThat(v).isEqualByComparingTo("1.8"));
  }

  @Test void priceBecomingAvailableOnlyRemovesItsOwnDraftRowAtSubmission() {
    var filled=input("FIXED",0);filled.getItems().getFirst().setUnitPrice(new BigDecimal("2"));
    var saved=service.save(productId,filled,WANG);
    when(requirements.check(any(),any())).thenReturn(check("AVAILABLE","effective"));
    var product=repository.findProduct(productId).orElseThrow();var draft=repository.findVersion(saved.versionId()).orElseThrow();
    assertThat(service.submissionContent(product,draft).items()).isEmpty();
    assertThat(codec.prices(draft).items()).hasSize(1);
    service.prepareSharedReference(product.getTaskId(),WANG);
    assertThat(service.get(productId,null,WANG).moduleStatus()).isEqualTo("READY");
  }

  @Test
  @Transactional(propagation=org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  void concurrentApprovalsKeepBothDeclarationsAndOneEffectivePrice() throws Exception {
    var admin=new TechnicalDataActor(1L,"管理员",Set.of("ROLE_admin","*:*:*"),null,"admin");
    var second=product(102L,"李工","2026-12");
    var drafts=new ArrayList<TechnicalDataPriceResponse>();
    for(long id:List.of(productId,second)) {
      long task=repository.findProduct(id).orElseThrow().getTaskId();
      jdbc.update("UPDATE lp_quote_tech_task SET task_status='UNASSIGNED',assignee_user_id=NULL,assignee_name=NULL WHERE id=?",task);
      jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?",id);
      var request=input("FIXED",0);request.getItems().getFirst().setUnitPrice(BigDecimal.TEN);
      drafts.add(service.save(id,request,admin));
    }
    var start=new java.util.concurrent.CyclicBarrier(2);
    try(var pool=java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var jobs=drafts.stream().map(d->pool.submit(()->{
        start.await(10,java.util.concurrent.TimeUnit.SECONDS);
        return adminDirect.save(d.taskId(),new TechnicalDataAdminDirectSave.Request(d.expectedVersion()),admin);
      })).toList();
      for(var job:jobs) assertThat(job.get(20,java.util.concurrent.TimeUnit.SECONDS).effectiveVersionId()).isNotNull();
    }
    assertThat(jdbc.queryForList("SELECT technical_publication_status FROM lp_price_fixed_item WHERE material_code=?",String.class,material))
        .containsExactlyInAnyOrder("AVAILABLE","REUSED");
  }

  @Test void twoPreservedRowsAreReadyWhenThirdMissingPriceBecomesEffective() {
    var a=check("MISSING","basis").items().getFirst();
    var b=new TechnicalDataPriceRequirement("b",material+"B","B","","210","只","CNY",List.of("BOM"),"MISSING",null,"缺价");
    var c=new TechnicalDataPriceRequirement("c",material+"C","C","","210","只","CNY",List.of("BOM"),"MISSING",null,"缺价");
    when(requirements.check(any(),any())).thenReturn(new TechnicalDataPriceRequirementsResponse(List.of(a,b,c),List.of(),"basis"));
    var request=input("FIXED",0);var first=request.getItems().getFirst();first.setUnitPrice(BigDecimal.ONE);
    var second=new TechnicalDataPriceSaveRequest.Item();second.setItemKey("b");second.setEntryMode("FIXED");second.setUnitPrice(BigDecimal.TEN);request.setItems(List.of(first,second));
    var saved=service.save(productId,request,WANG);assertThat(saved.moduleStatus()).isEqualTo("EDITING");
    var cc=new TechnicalDataPriceRequirement("c",material+"C","C","","210","只","CNY",List.of("BOM"),"AVAILABLE",BigDecimal.ONE,"已生效");
    when(requirements.check(any(),any())).thenReturn(new TechnicalDataPriceRequirementsResponse(List.of(a,b,cc),List.of(),"next"));
    service.prepareSharedReference(saved.taskId(),WANG);
    var current=service.get(productId,null,WANG);assertThat(current.moduleStatus()).isEqualTo("READY");
    assertThat(current.content()).isEqualTo(saved.content());
    assertThat(service.submissionContent(repository.findProduct(productId).orElseThrow(),repository.findVersion(saved.versionId()).orElseThrow())).isEqualTo(saved.content());
  }

  private TechnicalDataPriceOwner personal(long product,String materialKey) {
    return ownership.find(TechnicalDataPriceIdentity.personal(product,materialKey,"210","COMMERCIAL","只","CNY"));
  }

  @Test void manualFormulaRemainsTextAndDoesNotCarryOldFixedOrReference() {
    var request = input("MANUAL",0); var item = request.getItems().getFirst();
    item.setFormula("铜价 + 加工费"); item.setUnitPrice(new BigDecimal("12")); item.setReferenceId(999L);
    var saved = service.save(productId,request,WANG);
    var value = saved.content().items().getFirst();
    assertThat(value.formula()).isEqualTo("铜价 + 加工费"); assertThat(value.unitPrice()).isNull(); assertThat(value.reference()).isNull();
    assertThat(saved.versionStatus()).isEqualTo("DRAFT"); verifyNoInteractions(references);
  }

  @Test void referenceCopiesServerSnapshotAndOnlyCurrentParameters() {
    var original = new TechnicalDataPriceReference(123L,"OTHER","原料","型号","只","210","COMMERCIAL","2026-08",
        "PROCESS_FEE", "加工费", null, 0, "原供应商", null, "ref", List.of());
    when(references.require(any(),eq(123L),eq("ref"))).thenReturn(original);
    var request = input("REFERENCE",0); var item = request.getItems().getFirst();
    item.setReferenceId(123L); item.setReferenceFingerprint("ref");
    item.setParameters(new TechnicalDataSupplementContent.PriceParameters(null,null,null,new BigDecimal("12"),null,"元/只"));
    var saved = service.save(productId,request,WANG);
    assertThat(saved.content().items().getFirst().reference()).isEqualTo(original);
    assertThat(saved.content().items().getFirst().parameters().processFee()).isEqualByComparingTo("12");
    assertThat(saved.content().items().getFirst().formula()).isEqualTo("PROCESS_FEE");
  }

  @Test void dispatchAndSaveRemainIndependentEvenWithAnOldUnfilledClaim() {
    var module=jdbc.queryForObject("SELECT id FROM lp_quote_tech_module WHERE product_id=? AND module_type='PRICE'",Long.class,productId);
    jdbc.update("INSERT INTO lp_quote_tech_price_claim(material_code,owner_module_id,organization_code,business_unit_type,price_unit,currency) VALUES(?,?,'210','COMMERCIAL','只','CNY')",material,module);
    long second=product(102L,"李工","2026-12");
    service.claimForDispatch(second);
    var input=input("FIXED",0);input.getItems().getFirst().setUnitPrice(BigDecimal.TEN);
    assertThat(service.save(second,input,LI).issues()).isEmpty();
    assertThat(personal(second,material).productId()).isEqualTo(second);
    assertThat(ownership.find(material).productId()).isEqualTo(productId);
  }

  @Test void publicPriceAndChangedRequirementsRejectStaleSaveWithoutClaim() {
    when(requirements.check(any(),any())).thenReturn(check("AVAILABLE","changed"));
    assertThatThrownBy(() -> service.save(productId,input("FIXED",0),WANG)).hasMessageContaining("需求或来源已变化");
    var current = input("FIXED",0); current.setRequirementsFingerprint("changed");
    assertThatThrownBy(() -> service.save(productId,current,WANG)).hasMessageContaining("已无缺价");
    assertThat(ownership.find(material)).isNull();
  }

  @Test void wrongActorUnknownMaterialAndStaleVersionCannotWrite() {
    assertThatThrownBy(() -> service.save(productId,input("FIXED",0),LI)).isInstanceOf(TechnicalDataTaskException.class);
    var wrong = input("FIXED",0); wrong.getItems().getFirst().setItemKey("fabricated");
    assertThatThrownBy(() -> service.save(productId,wrong,WANG)).hasMessageContaining("不属于当前缺价需求");
    var saved = service.save(productId,input("FIXED",0),WANG);
    assertThatThrownBy(() -> service.save(productId,input("FIXED",0),WANG)).hasMessageContaining("其他会话修改");
    assertThat(repository.findVersion(saved.versionId()).orElseThrow().getVersionStatus()).isEqualTo("DRAFT");
  }

  @Test void returnedUnchangedPricesKeepTheirSnapshotButStillRequireOwnershipAndValidateEdits() {
    var input = input("FIXED", 0); input.getItems().getFirst().setUnitPrice(new BigDecimal("12"));
    var saved = service.save(productId, input, WANG);
    var product = repository.lockProduct(productId).orElseThrow();
    var person = new com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient(1L,product.getTaskId(),1,101L,"王工","wang","FILL",List.of("PRICE"),1L,"todo","CONFIRMED","OPEN",null,"工程部","leader","王总",null,0,0,null,true,null,null,"T-TEST", null);
    var frozen = versions.freeze(product, person, saved.expectedVersion(), 101L);
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, frozen.getId(), 101L);
    when(requirements.check(any(),any())).thenReturn(check("REVISION", "source-refreshed"));
    input.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    input.getItems().getFirst().setUnitPrice(new BigDecimal("13"));
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("需求或来源已变化");
    input.getItems().getFirst().setUnitPrice(new BigDecimal("12"));
    var unchanged = service.save(productId, input, WANG);
    assertThat(unchanged.content()).isEqualTo(saved.content());
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(), repository.findVersion(unchanged.versionId()).orElseThrow())).isEmpty();
    versions.freeze(repository.lockProduct(productId).orElseThrow(), person, unchanged.expectedVersion(), 101L);
    assertThat(codec.prices(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(saved.content());
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, frozen.getId(), 101L);
    jdbc.update("UPDATE lp_quote_tech_price_claim SET price_unit='kg' WHERE owner_module_id=?", personal(productId,material).moduleId());
    input.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("原补价归属或适用范围");
  }

  @Test void approvedFixedPriceIsSharedAcrossMonthsAndPublicFixedPriceTakesPriority() {
    var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("test", "unused", List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("*:*:*")));
    auth.setDetails(Map.of("businessUnitType","COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    try {
      var master=new MaterialMasterRaw(); master.setMaterialCode(material); master.setMaterialName("缺价料件"); master.setUnit("只");
      master.setOrganizationCode("COMMERCIAL"); master.setActiveFlag(1); master.setImportBatchId(material); master.setSourceType("EXCEL"); materials.insert(master);
      var request=input("FIXED",0); request.getItems().getFirst().setUnitPrice(new BigDecimal("12.123456789"));
      var admin=new TechnicalDataActor(1L,"管理员",Set.of("ROLE_admin","*:*:*"),null,"admin");
      var taskId=repository.findProduct(productId).orElseThrow().getTaskId();
      jdbc.update("UPDATE lp_quote_tech_task SET task_status='UNASSIGNED',assignee_user_id=NULL,assignee_name=NULL WHERE id=?",taskId);
      jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?",productId);
      var saved=service.save(productId,request,admin);
      var accepted=adminDirect.save(taskId,new TechnicalDataAdminDirectSave.Request(saved.expectedVersion()),admin);
      var approved=repository.findVersion(accepted.effectiveVersionId()).orElseThrow();
      var routes=router.listCandidates(material,"2027-12",java.time.LocalDate.of(2027,12,1), "210", "COMMERCIAL");
      assertThat(routes).hasSize(1); assertThat(routes.getFirst().supplemental()).isTrue();
      var item=new com.sanhua.marketingcost.dto.CostRunPartItemDto(); item.setPartCode(material); item.setPriceOrgCode("210");
      var context=new com.sanhua.marketingcost.dto.CostRunContext(); context.setBusinessUnitType("COMMERCIAL"); context.setPriceOrgCode("210"); context.setPricingMonth("2027-12");
      assertThat(fixedResolver.resolve("OTHER-QUOTE",item,routes.getFirst(),context).unitPrice()).isEqualByComparingTo("12.123456789");
      context.setPriceOrgCode("220");
      assertThat(fixedResolver.resolve("OTHER-QUOTE",item,routes.getFirst(),context).unitPrice()).isNull();
      context.setPriceOrgCode("210");
      var publicPrice=new PriceFixedItem(); publicPrice.setMaterialCode(material); publicPrice.setSourceKind("PUBLIC"); publicPrice.setBusinessUnitType("COMMERCIAL"); publicPrice.setOrgCode("210"); publicPrice.setFixedPrice(BigDecimal.TEN); publicPrice.setSourceType("PURCHASE_FIXED");
      publicPrice.setSupplierCode("TEST-SUP");publicPrice.setEffectiveFrom(java.time.LocalDate.of(2027,1,1));
      publicPrice.setEffectiveTo(java.time.LocalDate.of(2028,1,1));
      context.setPriceAsOfTime(LocalDateTime.of(2027,12,1,12,0));fixed.insert(publicPrice);
      var preferred=router.listCandidates(material,"2027-12",java.time.LocalDate.of(2027,12,1), "210", "COMMERCIAL");
      assertThat(preferred).hasSize(3); assertThat(preferred.getFirst().supplemental()).isFalse();
      assertThat(fixedResolver.resolve("OTHER-QUOTE",item,preferred.getFirst(),context).unitPrice()).isEqualByComparingTo("10");
      assertThat(codec.prices(repository.findVersion(approved.getId()).orElseThrow()).items().getFirst().unitPrice()).isEqualByComparingTo("12.123456789");
      assertThat(fixed.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(PriceFixedItem.class).eq(PriceFixedItem::getTechnicalVersionId,approved.getId()))).hasSize(1);
    } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
  }

  @Test void ownedSourceRevisionSavesNewInputWithoutPublishingOrTakingAnotherClaim() {
    var initial=input("FIXED",0); initial.getItems().getFirst().setUnitPrice(new BigDecimal("13.75"));
    var saved=service.save(productId,initial,WANG);
    var owner=personal(productId,material);
    when(requirements.check(any(),any())).thenReturn(check("REVISION","revision"));
    var revised=input("FIXED",saved.expectedVersion()); revised.setRequirementsFingerprint("revision");
    revised.getItems().getFirst().setUnitPrice(new BigDecimal("18.25"));
    var reopened=service.save(productId,revised,WANG);
    assertThat(reopened.content().items().getFirst().unitPrice()).isEqualByComparingTo("18.25");
    assertThat(reopened.issues()).isEmpty();
    assertThat(personal(productId,material).moduleId()).isEqualTo(owner.moduleId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_fixed_item WHERE material_code=?",Integer.class,material)).isZero();
    assertThatThrownBy(()->service.save(productId,revised,LI)).isInstanceOf(TechnicalDataTaskException.class);
  }

  @Test void approvedManualFormulaWaitsForFinanceAndDoesNotPublishPrice() {
    var request=input("MANUAL",0); request.getItems().getFirst().setFormula("铜价 + 加工费");
    request.getItems().getFirst().setParameters(new TechnicalDataSupplementContent.PriceParameters(null,null,null,new BigDecimal("2"),null,"元/只"));
    var approved=approve(service.save(productId,request,WANG));
    assertThat(publication.statuses(approved).getFirst().status()).isEqualTo("WAIT_FINANCE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_fixed_item WHERE technical_version_id=?",Integer.class,approved.getId())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_linked_item WHERE technical_version_id=?",Integer.class,approved.getId())).isZero();
  }

  @Test void openingApprovedPriceWithoutExplicitVersionDoesNotRecalculateItsOldMonth() {
    var request = input("FIXED", 0);
    request.getItems().getFirst().setUnitPrice(new BigDecimal("12.123456789"));
    var approved = approve(service.save(productId, request, WANG));
    clearInvocations(requirements);
    when(requirements.check(any(), any()))
        .thenThrow(new IllegalArgumentException("当前重算核算月已变化"));

    var displayed = service.get(productId, null, WANG);
    var explicit = service.get(productId, approved.getId(), WANG);

    assertThat(displayed.historical()).isTrue();
    assertThat(displayed.editable()).isFalse();
    assertThat(displayed.versionId()).isEqualTo(approved.getId());
    assertThat(displayed.content()).isEqualTo(explicit.content());
    assertThat(displayed.content().items().getFirst().unitPrice())
        .isEqualByComparingTo("12.123456789");
    verifyNoInteractions(requirements);
  }

  @Test void formulaReferencesReadOnlyCurrentBindingsInOneBatch() {
    var task = repository.findTask(repository.findProduct(productId).orElseThrow().getTaskId()).orElseThrow();
    String code = "REF-" + material;
    for (int i = 1; i <= 4; i++) {
      var row = new PriceLinkedItem();
      row.setMaterialCode(code); row.setBusinessUnitType("COMMERCIAL"); row.setPricingMonth("2026-0" + i);
      row.setFormulaExpr("[price]"); row.setEffectiveFrom(java.time.LocalDate.of(2026, i, 1));
      row.setTaxIncluded(0); row.setUnit("只"); row.setSupplierName("测试"); row.setDeleted(0);
      row.setRuleStatus("ACTIVE"); row.setOrgCode("210"); linked.insert(row);
      jdbc.update("""
          INSERT INTO lp_price_variable_binding(linked_item_id,token_name,factor_code,effective_date,expiry_date,source,deleted)
          VALUES(?, 'price', ?, '2026-01-01', NULL, 'MANUAL', 0),
                (?, 'expired', 'OLD', '2025-01-01', '2025-12-31', 'MANUAL', 0),
                (?, 'deleted', 'VOID', '2025-01-01', NULL, 'MANUAL', 1)
          """, row.getId(), "M" + i, row.getId(), row.getId());
    }
    var query = new TechnicalDataPriceReferences(linked, messages, bindings);
    long before = selects();
    var results = query.search(task, "CODE", code);
    assertThat(selects() - before).isEqualTo(2L);
    assertThat(results).extracting(r -> r.bindings().getFirst().factorCode()).containsExactly("M4", "M3", "M2", "M1");
    for (var ref : results) {
      assertThat(ref.bindings()).hasSize(1);
      assertThat(query.require(task, ref.id(), ref.fingerprint())).isEqualTo(ref);
    }
  }

  private long selects() {
    return Long.parseLong(jdbc.queryForMap("SHOW SESSION STATUS LIKE 'Com_select'").get("Value").toString());
  }

  @Test void approvedReferenceRunsActualFormulaAndRetainsOriginalSource() {
    var product=repository.findProduct(productId).orElseThrow(); var task=repository.findTask(product.getTaskId()).orElseThrow();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type) VALUES(?,?)",task.getOaNo(),"COMMERCIAL");
    var original=new PriceLinkedItem(); original.setMaterialCode("REFERENCE-"+material); original.setBusinessUnitType("COMMERCIAL");
    original.setPricingMonth("2026-09"); original.setFormulaExpr("[process_fee]"); original.setProcessFee(new BigDecimal("99"));
    original.setEffectiveFrom(java.time.LocalDate.of(2026,9,1)); original.setTaxIncluded(0); original.setUnit("只"); original.setSupplierName("原供应商"); original.setDeleted(0);
    original.setRuleStatus("ACTIVE"); original.setOrgCode("210"); linked.insert(original);
    var actualReferences = new TechnicalDataPriceReferences(linked, messages, bindings);
    var reference = actualReferences.search(task, "CODE", original.getMaterialCode()).getFirst();
    when(references.require(any(), eq(original.getId()), eq(reference.fingerprint()))).thenAnswer(call ->
        actualReferences.require(task, original.getId(), reference.fingerprint()));
    doAnswer(call -> { actualReferences.verifySaved(task, call.getArgument(1)); return null; })
        .when(references).verifySaved(any(), any());
    var request=input("REFERENCE",0); var input=request.getItems().getFirst();
    input.setReferenceId(original.getId()); input.setReferenceFingerprint(reference.fingerprint());
    input.setParameters(new TechnicalDataSupplementContent.PriceParameters(null,null,null,new BigDecimal("12"),null,"元/只"));
    var saved=service.save(productId,request,WANG);
    var draft = repository.findVersion(saved.versionId()).orElseThrow();
    original.setMaterialName("原料显示名已更新"); linked.updateById(original);
    assertThatThrownBy(() -> actualReferences.require(task, original.getId(), reference.fingerprint())).hasMessageContaining("已变化");
    assertThat(service.validateCurrent(product, draft)).isEmpty();
    original.setFormulaExpr("[process_fee] + 1"); linked.updateById(original);
    assertThat(service.validateCurrent(product, draft)).anyMatch(issue -> issue.contains("参考公式已变化"));
    original.setFormulaExpr("[process_fee]"); linked.updateById(original);
    var approved=approve(saved);
    var status=publication.statuses(approved).getFirst();
    assertThat(status.status()).withFailMessage(status.message()).isEqualTo("WAIT_FINANCE");
    var published=linked.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(PriceLinkedItem.class).eq(PriceLinkedItem::getTechnicalVersionId,approved.getId())).getFirst();
    assertThat(published.getProcessFee()).isEqualByComparingTo("12"); assertThat(published.getSupplierName()).isNull();
    assertThat(linked.selectById(original.getId()).getProcessFee()).isEqualByComparingTo("99");
  }

  @Test void referenceCalculationFailureRemainsVisibleAndRetryDoesNotDuplicateSource() {
    var reference=new TechnicalDataPriceReference(999L,"REF","原料","型号","只","210","COMMERCIAL","2026-09",
        "[process_fee]","加工费",null,0,null,null,"reference",List.of());
    when(references.require(any(),eq(999L),eq("reference"))).thenReturn(reference);
    var request=input("REFERENCE",0); var input=request.getItems().getFirst();
    input.setReferenceId(999L); input.setReferenceFingerprint("reference");
    input.setParameters(new TechnicalDataSupplementContent.PriceParameters(null,null,null,new BigDecimal("12"),null,"元/只"));
    var approved=approve(service.save(productId,request,WANG));
    assertThat(publication.statuses(approved).getFirst().status()).isEqualTo("FAILED");
    var product=repository.findProduct(productId).orElseThrow(); var task=repository.findTask(product.getTaskId()).orElseThrow();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type) VALUES(?,?)",task.getOaNo(),"COMMERCIAL");
    publication.publish(task,product,approved);
    var status=publication.statuses(approved).getFirst();
    assertThat(status.status()).withFailMessage(status.message()).isEqualTo("WAIT_FINANCE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_linked_item WHERE technical_version_id=?",Integer.class,approved.getId())).isEqualTo(1);
  }

  @Test
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.NOT_SUPPORTED)
  void concurrentDraftClaimsRemainIndependent() throws Exception {
    Long second = product(102L, "李工", "2026-12");
    Long firstModule = jdbc.queryForObject("SELECT id FROM lp_quote_tech_module WHERE product_id=? AND module_type='PRICE'", Long.class, productId);
    Long secondModule = jdbc.queryForObject("SELECT id FROM lp_quote_tech_module WHERE product_id=? AND module_type='PRICE'", Long.class, second);
    var start = new java.util.concurrent.CountDownLatch(1);
    var transaction = new org.springframework.transaction.support.TransactionTemplate(transactions);
    try (var pool = java.util.concurrent.Executors.newFixedThreadPool(2)) {
      var futures = List.of(firstModule, secondModule).stream().map(module -> pool.submit(() -> {
        start.await();
        try {
          transaction.executeWithoutResult(status -> ownership.require(module, "COMMERCIAL", check("MISSING", "basis").items()));
          return "SUCCESS";
        } catch (TechnicalDataTaskException conflict) {
          assertThat(conflict.getMessage()).contains("不能重复补价");
          return "CONFLICT";
        }
      })).toList();
      start.countDown();
      assertThat(List.of(futures.get(0).get(10, java.util.concurrent.TimeUnit.SECONDS), futures.get(1).get(10, java.util.concurrent.TimeUnit.SECONDS)))
          .containsExactly("SUCCESS", "SUCCESS");
      assertThat(personal(productId,material).moduleId()).isEqualTo(firstModule);
      assertThat(personal(second,material).moduleId()).isEqualTo(secondModule);
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_price_claim WHERE material_code=?", Integer.class, material)).isZero();
    }
  }

  @Test void monthlyReferenceCalculationUsesMonthlyFactorsAcrossMonthsWithoutOaLock() {
    var source=new PriceLinkedItem(); source.setId(999L); source.setMaterialCode(material); source.setBusinessUnitType("COMMERCIAL");
    source.setPricingMonth("2026-09"); source.setFormulaExpr("[process_fee]"); source.setProcessFee(new BigDecimal("12"));
    source.setTaxIncluded(0); source.setUnit("只"); source.setTechnicalVersionId(1L);
    var context=new com.sanhua.marketingcost.dto.CostRunContext();
    context.setScene(com.sanhua.marketingcost.dto.CostRunContext.SCENE_MONTHLY_REPRICE);
    context.setBusinessUnitType("COMMERCIAL"); context.setPricingMonth("2027-12");
    context.setPriceAsOfTime(LocalDateTime.of(2027,12,1,9,0));
    var result=priceCalculator.calculate(source,context);
    assertThat(result.getCalcStatus()).withFailMessage("计算结果：%s", result.getCalcMessage()).isEqualTo("OK");
    assertThat(result.getPartUnitPrice()).isPositive();
    assertThat(result.getCalcScene()).isEqualTo("MONTHLY_ADJUST");
    assertThat(result.getFactorSource()).isEqualTo("MONTHLY_FACTOR");
    assertThat(result.getPricingMonth()).isEqualTo("2027-12");
  }

  private QuoteTechDataVersion approve(TechnicalDataPriceResponse saved) {
    var product=repository.lockProduct(productId).orElseThrow(); var task=repository.findTask(product.getTaskId()).orElseThrow();
    var person=new com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient(1L,task.getId(),1,101L,"王工","wang","FILL",List.of("PRICE"),1L,"todo","CONFIRMED","OPEN",null,"工程部","leader","王总",null,0,0,null,true,null,null,"T-TEST", null);
    var frozen=versions.freeze(product,person,saved.expectedVersion(),101L);
    var approved=versions.transition(versions.transition(frozen,"SUBMITTED",101L),"APPROVED",101L);
    versions.state(repository.lockProduct(productId).orElseThrow(),person,approved.getId(),"APPROVED");
    publication.publish(task,product,approved);
    return approved;
  }

  private TechnicalDataPriceRequirementsResponse check(String status,String fingerprint) {
    return new TechnicalDataPriceRequirementsResponse(List.of(new TechnicalDataPriceRequirement("key",material,"料件","型号","210","只","CNY",List.of("BOM"),status,
        "AVAILABLE".equals(status) ? BigDecimal.TEN : null,"检查结果")),List.of(),fingerprint);
  }
  private TechnicalDataPriceSaveRequest input(String mode,int expected) {
    var request = new TechnicalDataPriceSaveRequest(); request.setExpectedVersion(expected); request.setRequirementsFingerprint("basis");
    var item = new TechnicalDataPriceSaveRequest.Item(); item.setItemKey("key"); item.setEntryMode(mode); request.setItems(List.of(item)); return request;
  }
  private Long product(long assignee,String name,String month) {
    var key = "TW15-" + UUID.randomUUID();
    // 此夹具不绑定 OA 流程。固定使用 10 会命中前一组流程测试的真实待办。
    var task = new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(System.nanoTime()); task.setOaFormItemId(System.nanoTime());
    task.setOaNo(key); task.setAccountingMonth(month); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210");
    task.setAssigneeUserId(assignee); task.setAssigneeName(name); var taskId = persistence.createTask(task).getId();
    var product = new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(task.getOaFormItemId()); product.setQuoteNo(key);
    product.setAccountingMonth(month); product.setContentSchemaVersion(2); product.setMaterialNo(key);
    product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{}");
    Long id = persistence.createProduct(product).getId();
    for (String type : TechnicalDataModuleType.orderedCodes()) {
      boolean required = "PRICE".equals(type); var module = new QuoteTechModule(); module.setProductId(id); module.setModuleType(type);
      module.setRequiredFlag(required?1:0); module.setModuleStatus(required?"PENDING":"NOT_REQUIRED"); module.setSourceAvailability(required?"MISSING":"AVAILABLE");
      module.setSourceReference("PACKAGE".equals(type) ? "包装来源".repeat(200) : "TEST_SOURCE"); module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("实际缺价");
      module.setEntryMode(required?"MANUAL":"NONE"); module.setAssigneeUserId(assignee); module.setAssigneeName(name); persistence.createModule(module);
    }
    return id;
  }
}
