package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
@org.springframework.test.context.TestPropertySource(properties={
    "quote.technical-data.attachments-root=${java.io.tmpdir}/technical-salary-${random.uuid}",
    "quote.technical-data.salary-pdf-root=${java.io.tmpdir}/technical-salary-pdf-${random.uuid}"})
class TechnicalDataSalaryApplicationIntegrationTest extends BomMapperTestBase {
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataPreviewService externalCurrentInspection;
  @org.junit.jupiter.api.BeforeEach void currentSourceBoundary() {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(externalCurrentInspection);
  }

  private static final TechnicalDataActor WANG = new TechnicalDataActor(101L, "王工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor LI = new TechnicalDataActor(102L, "李工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor ADMIN = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired TechnicalDataSalaryApplicationService service;
  @Autowired QuoteTechnicalDataPersistenceService persistence;
  @Autowired QuoteTechnicalDataRepository repository;
  @Autowired TechnicalDataSubmissionValidationService validation;
  @Autowired TechnicalDataParticipantVersions versions;
  @Autowired TechnicalDataVersionContentCodec codec;
  @Autowired CmsCostSourceEffectiveMapper cms;
  private Long taskId, productId;
  private String key;
  private CmsCostSourceEffective direct;

  @BeforeEach void fixture() {
    key = "TW13-" + UUID.randomUUID().toString().substring(0, 8);
    var task = new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(10L); task.setOaFormItemId(System.nanoTime());
    task.setOaNo(key); task.setAccountingMonth("2026-09"); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210");
    task.setAssigneeUserId(101L); task.setAssigneeName("王工"); taskId = persistence.createTask(task).getId();
    var product = new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(task.getOaFormItemId()); product.setQuoteNo(key);
    product.setAccountingMonth("2026-09"); product.setContentSchemaVersion(2); product.setMaterialNo(key);
    product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{}");
    productId = persistence.createProduct(product).getId();
    for (String type : TechnicalDataModuleType.orderedCodes()) {
      boolean required = Set.of("SALARY", "PROFILE").contains(type);
      var module = new QuoteTechModule(); module.setProductId(productId); module.setModuleType(type);
      module.setRequiredFlag(required ? 1 : 0); module.setModuleStatus(required ? "PENDING" : "NOT_REQUIRED");
      module.setSourceAvailability(required ? "MISSING" : "AVAILABLE"); module.setSourceReference("TEST-CMS-CONFIRMED");
      module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("本产品缺工资");
      module.setEntryMode(required ? "REFERENCE" : "NONE"); module.setAssigneeUserId("PROFILE".equals(type) ? 102L : 101L);
      module.setAssigneeName("PROFILE".equals(type) ? "李工" : "王工"); persistence.createModule(module);
    }
    direct = source("DIRECT", "4.050877", "2026-11"); source("INDIRECT", "0.099600", "2026-01");
  }

  @Test void sourceAmountsAreSavedWithoutFakeHoursAndOnlyOwnersCompleteTheirModules() {
    var saved = service.save(productId, request(0), WANG);
    assertThat(saved.totalAmount()).isEqualByComparingTo("4.150477");
    assertThat(saved.moduleStatus()).isEqualTo("READY"); assertThat(saved.issues()).isEmpty();
    assertThat(saved.items()).extracting(row -> row.source().cmsItem().sourcePeriod()).containsExactly("2026-11", "2026-01");
    assertThat(repository.findSalaryItems(saved.draftVersionId())).hasSize(2).allSatisfy(row -> {
      assertThat(row.getWorkingHours()).isNull(); assertThat(row.getWageRate()).isNull();
      assertThat(row.getHourlyRate()).isNull(); assertThat(row.getPersonCoefficient()).isNull();
    });
    assertThat(service.get(productId, null, WANG).totalAmount()).isEqualByComparingTo("4.150477");
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    assertThat(validation.validate(taskId, 102L, LI).valid()).isFalse();
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
  }

  @Autowired ApprovedReferenceWages approvedWages;

  @Test void rawRowRenumberingBetweenLookupAndSavePreservesTheReferenceButTakesCurrentEvidence() {
    var input = request(0);
    direct.setSourceRowIds("98765,98766");
    cms.updateById(direct);
    var saved = service.save(productId, input, WANG);
    assertThat(saved.items().getFirst().source().cmsItem().sourceRowIds()).isEqualTo("98765,98766");
    assertThat(saved.totalAmount()).isEqualByComparingTo("4.150477");
    input.setExpectedVersion(saved.expectedVersion());
    direct.setPeriod("2026-12");
    cms.updateById(direct);
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("已变化");
    assertThat(service.get(productId, null, WANG).expectedVersion()).isEqualTo(saved.expectedVersion());
  }

  @Test void refreshedCmsEvidenceKeepsLastSavedWageAmountsAndAllowsSubmission() {
    var saved = service.save(productId, request(0), WANG);
    direct.setSourceRowIds("98765");
    cms.updateById(direct);

    assertThat(request(saved.expectedVersion()).getReferenceFingerprint())
        .isEqualTo(saved.items().getFirst().source().reference().fingerprint());
    assertThat(saved.items().getFirst().source().cmsItem().sourceRowIds()).isEqualTo("11,12");
    assertThat(validation.validate(taskId, WANG.userId(), WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), WANG.userId());
    assertThat(frozen.getSalaryTotalAmount()).isEqualByComparingTo("4.150477");
  }

  @Test void assignedTechnicianSavesManualReasonAndAmountAndFreezesBothWages() {
    var req=new TechnicalDataSalarySaveRequest();
    req.setExpectedVersion(0); req.setEntryMode("MANUAL"); req.setHasIndirectSalary(false);
    req.setManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("7.199122"),"按试制工时复核"));
    assertThat(service.get(productId,null,WANG).manualEntryAllowed()).isTrue();
    var viewer = new TechnicalDataActor(WANG.userId(), "只读技术员", Set.of("technical:data:task:list"));
    assertThatThrownBy(() -> service.save(productId, req, viewer))
        .isInstanceOfSatisfying(TechnicalDataTaskException.class,
            failure -> assertThat(failure.code()).isEqualTo(TechnicalDataTaskErrorCode.FORBIDDEN));
    assertThatThrownBy(() -> service.save(productId,req,LI)).hasMessageContaining("未分派");
    var saved=service.save(productId,req,WANG);
    assertThat(saved.entryMode()).isEqualTo("MANUAL");
    assertThat(saved.totalAmount()).isEqualByComparingTo("7.199122");
    assertThat(saved.items().getFirst().source().manual().note()).isEqualTo("按试制工时复核");
    assertThat(validation.validate(taskId,101L,WANG).valid()).isTrue();
    req.setExpectedVersion(saved.expectedVersion());req.setHasIndirectSalary(true);
    var ref=service.references(productId,key+"-REF","UPLOAD",true,WANG).getFirst();
    req.setReferenceMaterialNo(ref.materialNo());req.setReferenceFingerprint(ref.fingerprint());
    var withIndirect=service.save(productId,req,WANG);
    assertThat(withIndirect.totalAmount()).isEqualByComparingTo("7.298722");
    assertThat(validation.validate(taskId,101L,WANG).valid()).isTrue();
    var frozen=versions.freeze(repository.lockProduct(productId).orElseThrow(),recipient(),withIndirect.expectedVersion(),101L);
    var history=service.get(productId,frozen.getId(),WANG);
    assertThat(history.manualEntryAllowed()).isFalse();
    assertThat(history.items().getFirst().source().manual().note()).isEqualTo("按试制工时复核");
    assertThatThrownBy(() -> new TechnicalDataSalaryContent.Manual(BigDecimal.ZERO,"   ")).hasMessageContaining("说明");
  }

  @Test void manualIndirectKeepsTheAdjustedDirectReferenceAndCanReturnToItsDefault() {
    var input = request(0);
    input.setDirectAdjustment(new TechnicalDataSalaryContent.DirectAdjustment("FACTOR", new BigDecimal("1.1")));
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("0.123456"), "  试制辅助工时  "));
    var saved = service.save(productId, input, WANG);
    assertThat(saved.entryMode()).isEqualTo("REFERENCE");
    assertThat(saved.items().getFirst().source().reference().materialNo()).isEqualTo(input.getReferenceMaterialNo());
    assertThat(saved.items().getFirst().amount()).isEqualByComparingTo("4.455965");
    assertThat(saved.items().getLast().source().reference()).isNull();
    assertThat(saved.items().getLast().source().manual().note()).isEqualTo("试制辅助工时");
    assertThat(saved.totalAmount()).isEqualByComparingTo("4.579421");
    assertThat(validation.validate(taskId, WANG.userId(), WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), WANG.userId());
    assertThat(service.get(productId, frozen.getId(), WANG).totalAmount()).isEqualByComparingTo("4.579421");
    var original = content(frozen);
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), WANG.userId());
    input.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(BigDecimal.ZERO, "单独确认为零"));
    var zero = service.save(productId, input, WANG);
    assertThat(zero.totalAmount()).isEqualByComparingTo("4.455965");
    assertThat(zero.items().getLast().source().noIndirectSalary()).isNull();
    input.setExpectedVersion(zero.expectedVersion());
    input.setIndirectManual(null);
    var follow = service.save(productId, input, WANG);
    assertThat(follow.items().getLast().amount()).isEqualByComparingTo("0.099600");
    assertThat(follow.items().getLast().source().manual()).isNull();
    assertThat(follow.totalAmount()).isEqualByComparingTo("4.555565");
    assertThat(content(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(original);
  }

  @Test void manualIndirectDoesNotTurnATimeSheetIntoManualDirectAndDoesNotChangeTheFile() throws Exception {
    byte[] original = TechnicalDataSalaryUploadParserTest.original();
    var upload = service.preview(productId, "工时.xlsx", original, WANG);
    var input = new TechnicalDataSalarySaveRequest();
    input.setExpectedVersion(0);
    input.setEntryMode("UPLOAD");
    input.setFileSha256(upload.fileSha256());
    input.setHasIndirectSalary(true);
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("0.2"), "辅助装配"));
    var saved = service.save(productId, input, WANG);
    assertThat(saved.entryMode()).isEqualTo("UPLOAD");
    assertThat(saved.totalAmount()).isEqualByComparingTo("0.726034");
    assertThat(validation.validate(taskId, WANG.userId(), WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), WANG.userId());
    assertThat(service.file(productId, frozen.getId(), WANG).bytes()).isEqualTo(original);
    var history = service.get(productId, frozen.getId(), WANG);
    assertThat(history.entryMode()).isEqualTo("UPLOAD");
    assertThat(history.items().getLast().source().manual()).isEqualTo(input.getIndirectManual());
  }

  @Test void bothManualWagesHaveIndependentNotesAndCannotMixWithAnIndirectReferenceOrNoSalary() {
    var input = new TechnicalDataSalarySaveRequest();
    input.setEntryMode("MANUAL");
    input.setExpectedVersion(0);
    input.setManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("2.50"), "直接工时"));
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("0.01"), "辅助工时"));
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("请选择有辅助人员工资");
    input.setHasIndirectSalary(false);
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("请选择有辅助人员工资");
    input.setHasIndirectSalary(true);
    input.setReferenceMaterialNo(key + "-REF");
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("同时手填");
    input.setReferenceMaterialNo(null);
    assertThatThrownBy(() -> service.save(productId, input, LI)).hasMessageContaining("未分派");
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isNull();
    var saved = service.save(productId, input, WANG);
    assertThat(saved.entryMode()).isEqualTo("MANUAL");
    assertThat(saved.totalAmount()).isEqualByComparingTo("2.51");
    assertThat(repository.findSalaryItems(saved.draftVersionId())).extracting(QuoteTechSalaryItem::getRemark)
        .containsExactly("直接工时", "辅助工时");
    assertThat(validation.validate(taskId, WANG.userId(), WANG).issues()).isEmpty();
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("其他会话");
  }

  @Test void manualIndirectCannotBypassTheDirectReferenceFingerprintOrPermissions() {
    var input = request(0);
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("0.12"), "辅助检验"));
    input.setReferenceFingerprint("stale");
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("工资来源已变化");
    var viewer = new TechnicalDataActor(WANG.userId(), "只读", Set.of("technical:data:task:list"));
    assertThatThrownBy(() -> service.checkManualRequest(input, viewer)).hasMessageContaining("未开放");
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isNull();
  }

  @Test void manualWageTotalMustFitTheDraftBeforeAnyWrite() {
    var input = new TechnicalDataSalarySaveRequest();
    input.setEntryMode("MANUAL");
    input.setExpectedVersion(0);
    input.setManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("999999999999.999999"), "合计上限"));
    input.setHasIndirectSalary(true);
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("0.000001"), "超出整数位数"));
    assertThatThrownBy(() -> service.save(productId, input, WANG))
        .isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("工资合计超出范围");
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isNull();
    input.setIndirectManual(new TechnicalDataSalaryContent.Manual(BigDecimal.ZERO, "仍在上限内"));
    assertThat(service.save(productId, input, WANG).totalAmount()).isEqualByComparingTo("999999999999.999999");
  }

  @Test void adjustedDirectSalaryIsRecomputedValidatedAndFrozenWithoutPublishingTheDraft() {
    var req = request(0);
    req.setDirectAdjustment(new TechnicalDataSalaryContent.DirectAdjustment("FACTOR",new BigDecimal("1.10")));
    var saved = service.save(productId,req,WANG);
    assertThat(saved.items().getFirst().sourceAmount()).isEqualByComparingTo("4.050877");
    assertThat(saved.items().getFirst().amount()).isEqualByComparingTo("4.455965");
    assertThat(saved.items().getLast().amount()).isEqualByComparingTo("0.099600");
    assertThat(validation.validate(taskId,101L,WANG).valid()).isTrue();
    assertThat(approvedWages.find(List.of(key+"-REF"),2026,"COMMERCIAL")).isEmpty();
    var next = request(saved.expectedVersion());
    next.setDirectAdjustment(new TechnicalDataSalaryContent.DirectAdjustment("AMOUNT",new BigDecimal("8")));
    var changed = service.save(productId,next,WANG);
    assertThat(changed.totalAmount()).isEqualByComparingTo("8.099600");
    assertThat(validation.validate(taskId,101L,WANG).valid()).isTrue();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(),recipient(),changed.expectedVersion(),101L);
    assertThat(repository.findSalaryItems(frozen.getId()).getFirst().getAmount()).isEqualByComparingTo("8");
    assertThat(approvedWages.find(List.of(key+"-REF"),2026,"COMMERCIAL")).isEmpty();
  }

  @Test void freezeReturnAndNewReferenceKeepOldPeriodAmountsAndFingerprint() {
    var saved = service.save(productId, request(0), WANG);
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String original = content(first);
    assertThat(service.get(productId, null, WANG).editable()).isFalse();
    direct.setAmountYuan(new BigDecimal("7")); cms.updateById(direct);
    assertThat(repository.findVersion(first.getId()).orElseThrow().getSalaryTotalAmount()).isEqualByComparingTo("4.150477");
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), first.getId(), 101L);
    var current = service.get(productId, null, WANG);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    var updated = service.save(productId, request(current.expectedVersion()), WANG);
    assertThat(updated.totalAmount()).isEqualByComparingTo("7.099600");
    var second = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), updated.expectedVersion(), 101L);
    assertThat(second.getId()).isNotEqualTo(first.getId());
    assertThat(content(repository.findVersion(first.getId()).orElseThrow())).isEqualTo(original);
    assertThat(repository.findVersion(first.getId()).orElseThrow().getSalaryTotalAmount()).isEqualByComparingTo("4.150477");
  }

  @Test void permissionsUnknownFieldsAndConcurrentVersionsCannotReplaceSavedSalary() throws Exception {
    var input = request(0);
    assertThatThrownBy(() -> service.save(productId, input, LI)).hasMessageContaining("未分派");
    var forged = new ObjectMapper().readValue("{\"entryMode\":\"REFERENCE\",\"expectedVersion\":0,\"amount\":null}", TechnicalDataSalarySaveRequest.class);
    assertThatThrownBy(() -> service.save(productId, forged, WANG)).hasMessageContaining("不支持的字段");
    var saved = service.save(productId, input, WANG);
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("其他会话");
    assertThat(service.get(productId, null, WANG).draftVersionId()).isEqualTo(saved.draftVersionId());
    input.setExpectedVersion(saved.expectedVersion()); input.setReferenceFingerprint("forged");
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("已变化");
  }

  @Test void zeroIsValidButMissingOrNegativeSalaryCannotBeApproved() {
    direct.setAmountYuan(BigDecimal.ZERO); cms.updateById(direct);
    var zero = service.save(productId, request(0), WANG);
    assertThat(zero.items().getFirst().amount()).isZero(); assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    direct.setAmountYuan(new BigDecimal("-1")); cms.updateById(direct);
    assertThatThrownBy(() -> service.save(productId, request(zero.expectedVersion()), WANG)).hasMessageContaining("小于零");
    cms.deleteById(direct.getId());
    assertThatThrownBy(() -> service.save(productId, request(zero.expectedVersion()), WANG)).hasMessageContaining("缺少直接人工");
    assertThat(service.get(productId, null, WANG).totalAmount()).isEqualByComparingTo("0.099600");
  }

  @Test void directOnlyReferenceUsesZeroWithTheReferenceFingerprintAndRechecksAtSubmission() {
    var old = request(0);
    var refs = cms.selectSalarySources(2026, "COMMERCIAL", List.of(key + "-REF"));
    cms.deleteById(refs.stream().filter(row -> "SALARY_INDIRECT".equals(row.getSourceType())).findFirst().orElseThrow().getId());
    assertThatThrownBy(() -> service.save(productId, old, WANG)).hasMessageContaining("来源已变化");
    var saved = service.save(productId, request(0), WANG);
    assertThat(saved.moduleStatus()).isEqualTo("READY");
    assertThat(saved.totalAmount()).isEqualByComparingTo("4.050877");
    assertThat(saved.items().getLast().amount()).isZero();
    assertThat(saved.items().getLast().source().noIndirectSalary()).isTrue();
    assertThat(saved.items().getLast().source().reference().indirect()).isNull();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    source("INDIRECT", "0.17", "2026-01");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.draftVersionId()).orElseThrow())).isNotEmpty();
    var changed = service.save(productId, request(saved.expectedVersion()), WANG);
    assertThat(changed.draftVersionId()).isEqualTo(saved.draftVersionId());
    assertThat(changed.totalAmount()).isEqualByComparingTo("4.220877");
  }

  @Test void uploadedTimeSheetCanExplicitlyHaveNoIndirectSalaryAndChangeTheSameDraftBothWays() throws Exception {
    var upload = service.preview(productId, "工时.xlsx", TechnicalDataSalaryUploadParserTest.original(), WANG);
    var no = new TechnicalDataSalarySaveRequest();
    no.setEntryMode("UPLOAD"); no.setExpectedVersion(0); no.setFileSha256(upload.fileSha256());
    assertThatThrownBy(() -> service.save(productId, no, WANG)).hasMessageContaining("是否有辅助人员工资");
    no.setHasIndirectSalary(false);
    var saved = service.save(productId, no, WANG);
    assertThat(saved.totalAmount()).isEqualByComparingTo(upload.amountYuan());
    var indirect = saved.items().getLast();
    assertThat(indirect.amount()).isZero();
    assertThat(indirect.source().reference()).isNull();
    assertThat(indirect.source().noIndirectSalary()).isTrue();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    var yes = uploadRequest(saved.expectedVersion(), upload.fileSha256());
    yes.setHasIndirectSalary(false);
    assertThatThrownBy(() -> service.save(productId, yes, WANG)).hasMessageContaining("清除工资参考料号");
    yes.setHasIndirectSalary(true);
    var both = service.save(productId, yes, WANG);
    assertThat(both.totalAmount()).isEqualByComparingTo("0.625634");
    assertThat(both.draftVersionId()).isEqualTo(saved.draftVersionId());
    no.setExpectedVersion(both.expectedVersion());
    var last = service.save(productId, no, WANG);
    assertThat(last.draftVersionId()).isEqualTo(saved.draftVersionId());
    assertThat(last.items()).hasSize(2);
    assertThat(last.items().getLast().source().noIndirectSalary()).isTrue();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
  }

  @Test void uploadUsesOnlyIndirectCmsAndRetainsOriginalForTheFrozenVersion() throws Exception {
    byte[] original = TechnicalDataSalaryUploadParserTest.original();
    var uploaded = service.preview(productId, "工时.xlsx", original, WANG);
    assertThat(uploaded.issues()).isEmpty();
    cms.deleteById(direct.getId()); // 上传直接工资不要求参考成品也有直接工资。
    var saved = service.save(productId, uploadRequest(0, uploaded.fileSha256()), WANG);
    assertThat(saved.totalAmount()).isEqualByComparingTo("0.625634");
    assertThat(saved.items().getFirst().sourceAmount()).isEqualByComparingTo("0.526034");
    assertThat(saved.entryMode()).isEqualTo("UPLOAD");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(), repository.findVersion(saved.draftVersionId()).orElseThrow())).isEmpty();
    var checked = validation.validate(taskId, 101L, WANG);
    assertThat(checked.valid()).as("%s", checked).isTrue();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String firstContent = content(frozen);
    assertThat(service.file(productId, frozen.getId(), WANG).bytes()).isEqualTo(original);
    assertThat(service.get(productId, frozen.getId(), WANG).entryMode()).isEqualTo("UPLOAD");
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    try (var workbook = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(original))) {
      workbook.getSheetAt(0).getRow(2).getCell(7).setCellValue(46);
      var next = service.preview(productId, "工时修订.xlsx", TechnicalDataSalaryUploadParserTest.bytes(workbook), WANG);
      var current = service.get(productId, null, WANG);
      var changed = service.save(productId, uploadRequest(current.expectedVersion(), next.fileSha256()), WANG);
      assertThat(changed.items().getFirst().amount()).isEqualByComparingTo("0.601240");
      assertThat(changed.totalAmount()).isEqualByComparingTo("0.700840");
      assertThatThrownBy(() -> service.file(productId, frozen.getId(), WANG)).hasMessageContaining("已提交");
      assertThat(codec.salaryEvidence(repository.findSalaryItems(frozen.getId()).getFirst()).upload().fileSha256()).isEqualTo(uploaded.fileSha256());
      assertThat(content(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(firstContent);
      assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    }
  }

  @Test void uploadRequiresOwnModuleValidFileAndCompleteIndirectReference() throws Exception {
    var original = TechnicalDataSalaryUploadParserTest.original();
    assertThatThrownBy(() -> service.preview(productId, "工资.xlsx", original, LI)).hasMessageContaining("未分派");
    var uploaded = service.preview(productId, "工资.xlsx", original, WANG);
    var wrong = uploadRequest(0, "0".repeat(64));
    assertThatThrownBy(() -> service.save(productId, wrong, WANG)).hasMessageContaining("原表不存在");
    var withoutIndirect = new TechnicalDataSalarySaveRequest(); withoutIndirect.setExpectedVersion(0); withoutIndirect.setEntryMode("UPLOAD");
    withoutIndirect.setFileSha256(uploaded.fileSha256());
    assertThatThrownBy(() -> service.save(productId, withoutIndirect, WANG)).hasMessageContaining("是否有辅助人员工资");
    var reference = request(0); reference.setFileSha256(uploaded.fileSha256());
    assertThatThrownBy(() -> service.save(productId, reference, WANG)).hasMessageContaining("不能带入上传");
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isNull();
  }

  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Test void adminCannotFillAnUnpublishedAssignment() {
    assertThat(service.get(productId,null,ADMIN).editable()).isFalse();
  }

  private void publishAssignment() {
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='IN_PROGRESS', oa_assignment_version=1, external_task_status='PUBLISHED' WHERE id=?",taskId);
  }

  @Test void adminUploadsAndSavesAssignedSalaryAndTechnicianCanReadIt() throws Exception {
    publishAssignment();
    assertThat(service.get(productId, null, ADMIN).editable()).isTrue();
    var original = TechnicalDataSalaryUploadParserTest.original();
    var upload = service.preview(productId, "工时.xlsx", original, ADMIN);
    var saved = service.save(productId, uploadRequest(0, upload.fileSha256()), ADMIN);
    assertThat(service.get(productId, null, ADMIN).draftVersionId()).isEqualTo(saved.draftVersionId());
    assertThat(service.get(productId, null, WANG).totalAmount()).isEqualByComparingTo("0.625634");
    assertThat(service.file(productId, null, ADMIN).bytes()).isEqualTo(original);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(service.get(productId, null, ADMIN).editable()).isFalse();
    assertThatThrownBy(() -> service.save(productId, uploadRequest(saved.expectedVersion(), upload.fileSha256()), ADMIN)).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(repository.findVersion(frozen.getId()).orElseThrow().getSalaryTotalAmount()).isEqualByComparingTo("0.625634");
  }

  @Test void pdfIsSavedIndependentlyWithProductNameAndNeverCompletesOrPricesSalary() throws Exception {
    publishAssignment();
    byte[] pdf = TechnicalDataSalaryPdfStoreTest.pdf(1);
    assertThat(service.pdf(productId, ADMIN)).isNull();
    assertThatThrownBy(() -> service.savePdf(productId, 0, null, pdf, LI)).hasMessageContaining("不可编辑");
    var saved = service.savePdf(productId, 0, null, pdf, ADMIN);
    assertThat(saved.fileName()).matches(java.util.regex.Pattern.quote(key) + "工时_\\d{14}(?:_\\d+)?\\.pdf");
    assertThat(service.pdfFile(productId, WANG).bytes()).isEqualTo(pdf);
    assertThat(service.pdf(productId, ADMIN)).isEqualTo(saved);
    var salary = service.get(productId, null, ADMIN);
    assertThat(salary.items()).isEmpty(); assertThat(salary.totalAmount()).isNull();
    assertThat(salary.moduleStatus()).isEqualTo("PENDING"); assertThat(salary.expectedVersion()).isZero();
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isNull();
    assertThatThrownBy(() -> service.savePdf(productId, 0, null, pdf, WANG)).hasMessageContaining("其他会话");
    assertThat(service.savePdf(productId, 0, saved.sha256(), pdf, WANG)).isEqualTo(saved);
  }

  @Test void returnedUnchangedSalaryPreservesOriginalAmountsEvenWhenReferenceIsRemoved() {
    var input = request(0);
    var saved = service.save(productId, input, WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String original = content(frozen);
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    cms.deleteById(direct.getId());
    input.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    var unchanged = service.save(productId, input, WANG);
    assertThat(unchanged.totalAmount()).isEqualByComparingTo(saved.totalAmount());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), unchanged.expectedVersion(), 101L);
    assertThat(content(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(original);
  }

  private TechnicalDataSalarySaveRequest uploadRequest(int expected, String hash) {
    var source = service.references(productId, key + "-REF", "UPLOAD", true, WANG).getFirst();
    var input = new TechnicalDataSalarySaveRequest(); input.setExpectedVersion(expected); input.setEntryMode("UPLOAD");
    input.setFileSha256(hash); input.setReferenceMaterialNo(source.materialNo()); input.setReferenceFingerprint(source.fingerprint());
    return input;
  }

  private TechnicalDataSalarySaveRequest request(int expected) {
    var source = service.references(productId, key + "-REF", "REFERENCE", true, WANG).getFirst();
    var input = new TechnicalDataSalarySaveRequest(); input.setExpectedVersion(expected); input.setEntryMode("REFERENCE");
    input.setReferenceMaterialNo(source.materialNo()); input.setReferenceFingerprint(source.fingerprint()); return input;
  }
private Recipient recipient() { return new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("SALARY"), 1L, "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null); }
  private String content(QuoteTechDataVersion version) { return codec.versionContentJson(version, codec.readReferenceSnapshot(version.getReferenceSnapshotJson()), List.of(), List.of(), repository.findSalaryItems(version.getId())); }
  private CmsCostSourceEffective source(String type, String amount, String period) {
    var row = new CmsCostSourceEffective(); row.setCostYear(2026); row.setBusinessUnitType("COMMERCIAL"); row.setSourceType("SALARY_" + type);
    row.setParentCode(key + "-REF"); row.setPeriod(period); row.setSubjectCode(type); row.setSubjectName("DIRECT".equals(type) ? "直接人工工资" : "辅助人员工资");
    row.setAmountYuan(new BigDecimal(amount)); row.setSourceTable("cms_workshop_labor_raw"); row.setSourceRowIds("11,12"); cms.insert(row); return row;
  }
}
