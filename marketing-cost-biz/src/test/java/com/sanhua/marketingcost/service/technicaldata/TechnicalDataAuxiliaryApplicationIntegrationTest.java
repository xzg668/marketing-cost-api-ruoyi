package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class TechnicalDataAuxiliaryApplicationIntegrationTest extends BomMapperTestBase {
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataPreviewService externalCurrentInspection;
  // 本测试只建立技术任务，报价及其 CMS 来源由边界替身提供。
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataCostingSources costingSources;
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataPublicSourceCheck publicSources;
  @org.springframework.boot.test.mock.mockito.MockBean
  private com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository recipients;
  @Autowired private TechnicalDataGalleryReturnMaterials gaps;
  @org.junit.jupiter.api.BeforeEach void currentSourceBoundary() {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(externalCurrentInspection);
  }

  private static final TechnicalDataActor WANG = new TechnicalDataActor(101L, "王工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor LI = new TechnicalDataActor(102L, "李工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor ADMIN = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired private TechnicalFurnaceCatalog furnaceCatalog;
  @Autowired private TechnicalDataSharedModuleRepository furnaceRepository;
  @Autowired private TechnicalDataAuxiliaryApplicationService service;
  @Autowired private TechnicalDataSavedInputPreviewService preview;
  @Autowired private QuoteTechnicalDataPersistenceService persistence;
  @Autowired private QuoteTechnicalDataRepository repository;
  @Autowired private TechnicalDataSubmissionValidationService validation;
  @Autowired private TechnicalDataParticipantVersions versions;
  @Autowired private TechnicalVacuumPublication vacuum;
  @Autowired private TechnicalDataSubmissionSummary summaries;
  @Autowired private TechnicalDataVersionContentCodec codec;
  @Autowired private CmsCostSourceEffectiveMapper cms;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private org.mybatis.spring.SqlSessionTemplate sqlSession;
  private Long taskId, productId;
  private String key;

  @BeforeEach void fixture(TestInfo test) {
    boolean plate = test.getTags().contains("plate");
    key = "TW11-" + UUID.randomUUID().toString().substring(0, 8);
    var task = new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(10L); task.setOaFormItemId(System.nanoTime());
    task.setOaNo(key); task.setAccountingMonth("2026-09"); task.setBusinessUnitType("COMMERCIAL");
    task.setApplicableOrgCode(plate ? "220" : "210");
    if (plate) task.setExternalTaskStatus("PUBLISHED");
    task.setAssigneeUserId(101L); task.setAssigneeName("王工"); taskId = persistence.createTask(task).getId();
    var product = new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(task.getOaFormItemId()); product.setQuoteNo(key);
    product.setAccountingMonth("2026-09"); product.setContentSchemaVersion(2); product.setMaterialNo(key);
    product.setSourceModel("OA-MODEL"); product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{\"sourceModel\":\"OA-MODEL\"}");
    productId = persistence.createProduct(product).getId();
    for (String type : TechnicalDataModuleType.orderedCodes()) {
      boolean required = Set.of("AUXILIARY", "PROFILE").contains(type);
      var module = new QuoteTechModule(); module.setProductId(productId); module.setModuleType(type);
      module.setRequiredFlag(required ? 1 : 0); module.setModuleStatus(required ? "PENDING" : "NOT_REQUIRED");
      module.setSourceAvailability(required ? "MISSING" : "AVAILABLE"); module.setSourceReference("TEST-U9-ORIGINAL-MISSING");
      module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("原始 U9 BOM 不存在，需补辅料");
      module.setEntryMode(required ? "MANUAL" : "NONE"); module.setAssigneeUserId("PROFILE".equals(type) ? 102L : 101L);
      module.setAssigneeName("PROFILE".equals(type) ? "李工" : "王工"); persistence.createModule(module);
    }
    cmsSource("01", "清洗类", "10", "2026-08");
    cmsSource("02", "刀具类", "0.25", "2026-09");
  }

  @Test void oldPlateReturnAddsPowerToTheReturnedAuxiliaryOnly() {
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    var saved = service.save(productId, reference(source, "12", 0), WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    var product = repository.lockProduct(productId).orElseThrow();
    versions.restore(product, recipient(), frozen.getId(), 101L);
    var task = repository.findTask(taskId).orElseThrow();
    task.setApplicableOrgCode("220");
    vacuum.returned(task, product);
    var view = service.get(productId, null, WANG);
    assertThat(view.vacuumOnly()).isTrue();
    assertThat(view.items()).hasSize(2);
    assertThat(view.totalAmount()).isEqualByComparingTo("12.25");
    assertThat(view.issues()).anyMatch(i -> i.contains("真空炉用电"));
    var input = new TechnicalDataAuxiliarySaveRequest();
    input.setExpectedVersion(view.expectedVersion());
    input.setEntryMode(TechnicalVacuumPower.ONLY);
    input.setItems(List.of());
    input.setVacuumChoice("YES");
    input.setVacuumQuantity(BigDecimal.valueOf(240));
    var edited = service.save(productId, input, WANG);
    assertThat(edited.items()).isEqualTo(view.items());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var second = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), edited.expectedVersion(), 101L);
    assertThat(codec.frozenVacuum(versions.verified(frozen.getId(), productId))).isNull();
    assertThat(codec.frozenVacuum(versions.verified(second.getId(), productId)).quantity()).isEqualTo(240);
  }

  @Test void openPowerTaskUsesCmsReferenceWithoutWaivingTheModelOrLosingTheAssignee() {
    requirePower(TechnicalVacuumPower.ONLY);
    var product = repository.lockProduct(productId).orElseThrow();
    var module = repository.lockModules(productId).stream()
        .filter(row -> "AUXILIARY".equals(row.getModuleType())).findFirst().orElseThrow();
    var fact = new TechnicalDataSourceFact(TechnicalDataModuleType.AUXILIARY, TechnicalDataAvailability.AVAILABLE,
        TechnicalVacuumPower.CMS_INCLUDED, "已有 CMS 辅料电费", "CMS_AUX:" + key + ":2026-09", LocalDateTime.now());
    var id = product.getOaFormItemId();
    org.mockito.Mockito.when(costingSources.cmsElectricity(id, "2026-09")).thenReturn(java.util.Optional.of(fact));
    assertThat(service.coverOpenVacuum(product, module, WANG, fact, null)).isTrue();
    var view = service.get(productId, null, WANG);
    assertThat(view.editable()).isFalse();
    assertThat(view.vacuumModel()).isNull();
    assertThat(view.issues()).isEmpty();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    org.mockito.Mockito.when(costingSources.cmsElectricity(id, "2026-09")).thenReturn(java.util.Optional.empty());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isNotEmpty();
    org.mockito.Mockito.when(costingSources.cmsElectricity(id, "2026-09")).thenReturn(java.util.Optional.of(fact));
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), view.expectedVersion(), 101L);
    assertThat(codec.frozenVacuum(frozen)).isNull();
    assertThat(repository.findAuxItems(frozen.getId())).isEmpty();
  }

  @Test @Tag("plate") void assignedPowerFollowsTheNewCmsProductWithoutRewritingEarlierSubmissions() {
    var first = openCmsPower();
    var view = service.get(productId, null, WANG);
    assertThat(gaps.reconcileOpenDraft(taskId, WANG)).isEmpty();
    assertThat(service.get(productId, null, WANG).expectedVersion()).isEqualTo(view.expectedVersion());
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), view.expectedVersion(), 101L);
    var next = powerSource("-B");
    assertThat(gaps.reconcileOpenDraft(taskId, WANG)).isEmpty();
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isNotEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, LI)).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG)).containsExactly("AUXILIARY");
    var changed = service.get(productId, null, WANG);
    assertThat(changed.editable()).isFalse();
    assertThat(changed.issues()).isEmpty();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var resubmitted = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), changed.expectedVersion(), 101L);
    assertThat(resubmitted.getReferenceSnapshotJson()).contains(next.sourceReference());
    assertThat(versions.verified(frozen.getId(), productId).getReferenceSnapshotJson()).contains(first.sourceReference());
    assertThat(repository.findAuxItems(resubmitted.getId())).isEmpty();
    assertThat(codec.frozenVacuum(resubmitted)).isNull();
  }

  @Test @Tag("plate") void losingCmsPowerReopensOnlyPowerWhenTheNewProductHasAuxiliary() {
    openCmsPower();
    var ordinary = ordinaryAuxiliary();
    // 模拟成品选择尚未提交。独立预览事务仍读到旧料号，应采用本次选择事务核实的新依据。
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, List.of(ordinary))).containsExactly("AUXILIARY");
    var view = service.get(productId, null, WANG);
    assertThat(view.editable()).isTrue();
    assertThat(view.vacuumOnly()).isTrue();
    assertThat(view.issues()).anyMatch(i -> i.contains("真空炉用电"));
    var input = new TechnicalDataAuxiliarySaveRequest();
    input.setEntryMode(TechnicalVacuumPower.ONLY);
    input.setExpectedVersion(view.expectedVersion());
    input.setItems(List.of());
    input.setVacuumChoice("YES");
    input.setVacuumQuantity(BigDecimal.valueOf(240));
    assertThat(service.save(productId, input, WANG).issues()).isEmpty();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
  }

  @Test @Tag("plate") void losingAllCmsItemsReopensBothAuxiliaryAndPower() {
    openCmsPower();
    var missing = missingAuxiliary();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, List.of(missing))).containsExactly("AUXILIARY");
    var view = service.get(productId, null, WANG);
    assertThat(view.editable()).isTrue();
    assertThat(view.vacuumOnly()).isFalse();
    assertThat(view.vacuumModel()).isEqualTo("OA-MODEL");
    var input = reference(service.references(productId, key + "-REF", true, WANG).getFirst(), "12", view.expectedVersion());
    input.setVacuumChoice("NO");
    assertThat(service.save(productId, input, WANG).issues()).isEmpty();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
  }

  @Test @Tag("plate") void existingModelSuppliesPowerWhenCmsStopsProvidingElectricity() {
    openCmsPower();
    jdbc.update("""
        INSERT INTO lp_plate_vacuum_model (model,requires_power,quantity,updated_by_name,updated_at)
        VALUES ('OA-MODEL',1,240,'测试',NOW())
        """);
    var ordinary = ordinaryAuxiliary();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, List.of(ordinary))).containsExactly("AUXILIARY");
    var view = service.get(productId, null, WANG);
    assertThat(view.editable()).isFalse();
    assertThat(view.vacuum().quantity()).isEqualTo(240);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, List.of(ordinary))).isEmpty();
    jdbc.update("UPDATE lp_plate_vacuum_model SET quantity=450 WHERE model='OA-MODEL'");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isNotEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, List.of(ordinary))).containsExactly("AUXILIARY");
    var latest = service.get(productId, null, WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), latest.expectedVersion(), 101L);
    assertThat(codec.frozenVacuum(frozen).quantity()).isEqualTo(450);
    assertThat(repository.findAuxItems(frozen.getId())).isEmpty();
  }

  @Test @Tag("plate") void restoringTheSameCmsCodeRepairsTheLegacyReopenedPowerTask() {
    openCmsPower();
    var product = repository.lockProduct(productId).orElseThrow();
    var row = repository.lockModules(productId).stream()
        .filter(m -> "AUXILIARY".equals(m.getModuleType())).findFirst().orElseThrow();
    // 旧版撤销电费时仅刷新缺口，保留了旧 CMS 引用。之后同一个成品重新提供 0216。
    assertThat(vacuum.addToOpenModule(row, product)).isTrue();
    assertThat(service.get(productId, null, WANG).issues()).isNotEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG)).containsExactly("AUXILIARY");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG)).isEmpty();
  }

  private TechnicalDataSourceFact ordinaryAuxiliary() {
    return new TechnicalDataSourceFact(TechnicalDataModuleType.AUXILIARY, TechnicalDataAvailability.AVAILABLE,
        "CMS_AUXILIARY_AVAILABLE", "已有辅料", "CMS_AUX:" + key + "-B:2026-09", LocalDateTime.now());
  }

  private TechnicalDataSourceFact missingAuxiliary() {
    return new TechnicalDataSourceFact(TechnicalDataModuleType.AUXILIARY, TechnicalDataAvailability.MISSING,
        TechnicalDataGalleryReturnMaterials.MISSING, "没有辅料", key + "-C", LocalDateTime.now());
  }

  @Test @Tag("plate") void losingOrdinaryAuxiliaryAfterPowerWasAlreadyReopenedMustShowBothFields() {
    openCmsPower();
    var ordinary = List.of(ordinaryAuxiliary());
    var missing = List.of(missingAuxiliary());
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).containsExactly("AUXILIARY");
    assertThat(service.get(productId, null, WANG).vacuumOnly()).isTrue();
    assertThat(gaps.reconcileOpenDraft(taskId, LI, missing)).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, missing)).containsExactly("AUXILIARY");
    var both = service.get(productId, null, WANG);
    assertThat(both.vacuumOnly()).isFalse();
    assertThat(both.editable()).isTrue();
    assertThat(both.vacuumModel()).isEqualTo("OA-MODEL");
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, missing)).isEmpty();
    var input = reference(service.references(productId, key + "-REF", true, WANG).getFirst(), "12", both.expectedVersion());
    input.setVacuumChoice("NO");
    var saved = service.save(productId, input, WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.items()).hasSize(2);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).isEmpty();
    assertThat(service.get(productId, null, WANG).items()).isEqualTo(saved.items());
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).isEmpty();
    assertThat(repository.findAuxItems(frozen.getId())).hasSize(2);
    assertThat(codec.frozenVacuum(frozen).required()).isFalse();
  }

  @Test @Tag("plate") void ordinaryAuxiliaryReturnsAfterAllCmsDisappearedMustOnlyAskForPower() {
    openCmsPower();
    var ordinary = List.of(ordinaryAuxiliary());
    var missing = List.of(missingAuxiliary());
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, missing)).containsExactly("AUXILIARY");
    assertThat(service.get(productId, null, WANG).vacuumOnly()).isFalse();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).containsExactly("AUXILIARY");
    var view = service.get(productId, null, WANG);
    assertThat(view.vacuumOnly()).isTrue();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).isEmpty();
    var input = new TechnicalDataAuxiliarySaveRequest();
    input.setExpectedVersion(view.expectedVersion());
    input.setEntryMode(TechnicalVacuumPower.ONLY);
    input.setItems(List.of());
    input.setVacuumChoice("YES");
    input.setVacuumQuantity(BigDecimal.valueOf(240));
    assertThat(service.save(productId, input, WANG).issues()).isEmpty();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, missing)).containsExactly("AUXILIARY");
    var both = service.get(productId, null, WANG);
    assertThat(both.vacuumOnly()).isFalse();
    assertThat(both.vacuum().quantity()).isEqualTo(240);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isNotEmpty();
  }

  @Test @Tag("plate") void existingModelStillCoversPowerWhenTheOrdinaryAuxiliaryChangesAgain() {
    openCmsPower();
    jdbc.update("""
        INSERT INTO lp_plate_vacuum_model (model,requires_power,quantity,updated_by_name,updated_at)
        VALUES ('OA-MODEL',1,450,'测试',NOW())
        """);
    var missing = List.of(missingAuxiliary());
    var ordinary = List.of(ordinaryAuxiliary());
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, missing)).containsExactly("AUXILIARY");
    var view = service.get(productId, null, WANG);
    assertThat(view.editable()).isTrue();
    assertThat(view.vacuumModel()).isNull();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, missing)).isEmpty();
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).containsExactly("AUXILIARY");
    var restored = service.get(productId, null, WANG);
    assertThat(restored.editable()).isFalse();
    assertThat(restored.vacuum().quantity()).isEqualTo(450);
    assertThat(gaps.reconcileOpenDraft(taskId, WANG, ordinary)).isEmpty();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
  }

  private TechnicalDataSourceFact openCmsPower() {
    requirePower(TechnicalVacuumPower.ONLY);
    org.mockito.Mockito.when(recipients.current(taskId)).thenReturn(List.of(recipient()));
    var fact = powerSource("-A");
    assertThat(gaps.reconcileOpenDraft(taskId, WANG)).containsExactly("AUXILIARY");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    return fact;
  }

  private TechnicalDataSourceFact powerSource(String suffix) {
    var product = repository.lockProduct(productId).orElseThrow();
    var id = product.getOaFormItemId();
    var context = new com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext(
        10L, id, key, "2026-09", "COMMERCIAL", key, null, null, "OA-MODEL", "220", "PLATE",
        java.time.LocalDate.now(), LocalDateTime.now());
    var fact = new TechnicalDataSourceFact(TechnicalDataModuleType.AUXILIARY, TechnicalDataAvailability.AVAILABLE,
        TechnicalVacuumPower.CMS_INCLUDED, "已有 CMS 辅料电费", "CMS_AUX:" + key + suffix + ":2026-09", LocalDateTime.now());
    org.mockito.Mockito.when(costingSources.context(id, "2026-09")).thenReturn(context);
    org.mockito.Mockito.when(costingSources.cmsElectricity(id, "2026-09")).thenReturn(java.util.Optional.of(fact));
    org.mockito.Mockito.when(publicSources.previewDataSources(context, Set.of(TechnicalDataModuleType.AUXILIARY)))
        .thenReturn(List.of(fact));
    return fact;
  }

  private void requirePower(String reason) {
    jdbc.update("UPDATE lp_quote_tech_module SET requirement_reason_code=? WHERE product_id=? AND module_type='AUXILIARY'",
        reason, productId);
    sqlSession.clearCache();
  }

  @Test void powerOnlyHasNoAuxiliaryItemAndFreezesTheDecisionWithTheOwnersModule() {
    requirePower(TechnicalVacuumPower.ONLY);
    var view = service.get(productId, null, WANG);
    assertThat(view.vacuumModel()).isEqualTo("OA-MODEL");
    assertThat(view.vacuumOnly()).isTrue();
    var request = new TechnicalDataAuxiliarySaveRequest();
    request.setExpectedVersion(view.expectedVersion());
    request.setEntryMode(TechnicalVacuumPower.ONLY);
    request.setItems(List.of());
    assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("请选择是否需要真空炉用电");
    request.setVacuumChoice("YES");
    request.setVacuumQuantity(new BigDecimal("1.25"));
    assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("正整数");
    request.setVacuumQuantity(new BigDecimal("240"));
    assertThatThrownBy(() -> service.save(productId, request, LI)).isInstanceOf(TechnicalDataTaskException.class);
    var saved = service.save(productId, request, WANG);
    assertThat(saved.items()).isEmpty();
    assertThat(saved.furnace()).isNull();
    assertThat(saved.totalAmount()).isEqualByComparingTo("0");
    assertThat(saved.vacuum().quantity()).isEqualTo(240);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(codec.frozenVacuum(frozen)).isEqualTo(saved.vacuum());
    assertThat(codec.solder(frozen)).isNull();
    assertThat(repository.findAuxItems(frozen.getId())).isEmpty();
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    request.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    request.setVacuumChoice("NO");
    assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("不能填写");
    request.setVacuumQuantity(null);
    var edited = service.save(productId, request, WANG);
    assertThat(edited.vacuum().required()).isFalse();
    assertThat(edited.vacuum().quantity()).isNull();
    assertThat(codec.frozenVacuum(versions.verified(frozen.getId(), productId)).quantity()).isEqualTo(240);
  }

  @Test void auxiliaryAndVacuumFreezeSeparatelyAndReturnDoesNotRepriceTheOriginalAuxiliary() {
    requirePower(TechnicalVacuumPower.AUX_BOTH);
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    var input = reference(source, "12", 0);
    input.setVacuumChoice("NO");
    var saved = service.save(productId, input, WANG);
    assertThat(saved.vacuumOnly()).isFalse();
    assertThat(saved.vacuum().required()).isFalse();
    assertThat(saved.totalAmount()).isEqualByComparingTo("12.25");
    assertThat(saved.items()).hasSize(2);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    requirePower(TechnicalVacuumPower.AUX_RETAINED);
    var restored = service.get(productId, null, WANG);
    var keep = new TechnicalDataAuxiliarySaveRequest();
    keep.setExpectedVersion(restored.expectedVersion());
    keep.setEntryMode(TechnicalVacuumPower.ONLY);
    keep.setVacuumChoice("YES");
    keep.setVacuumQuantity(new BigDecimal("240"));
    keep.setItems(List.of(input("MANUAL_AUXILIARY", BigDecimal.ZERO)));
    assertThatThrownBy(() -> service.save(productId, keep, WANG)).hasMessageContaining("保留原辅料");
    keep.setItems(List.of());
    var edited = service.save(productId, keep, WANG);
    assertThat(edited.vacuum().quantity()).isEqualTo(240);
    assertThat(edited.items()).isEqualTo(restored.items());
    assertThat(edited.totalAmount()).isEqualByComparingTo("12.25");
    assertThat(codec.frozenVacuum(versions.verified(frozen.getId(), productId)).required()).isFalse();
  }

  private final com.sanhua.marketingcost.dto.FurnaceCostSheet.Part weld =
      new com.sanhua.marketingcost.dto.FurnaceCostSheet.Part("接管", "001", "炉焊", "1");

  private void reprice(String number, String month, boolean confirmed) {
    jdbc.update("""
        INSERT INTO lp_monthly_reprice_batch(reprice_no,pricing_month,price_as_of_time,business_unit_type,status,
          contract_version,go_live_month,result_revision,check_status,checked_revision,checked_at,check_result_json,
          confirmed_by,confirmed_at)
        VALUES (?, ?,NOW(),'COMMERCIAL',?,1,'2026-12',1,'PASSED',1,NOW(),JSON_OBJECT(),?,?)
        """, number, month, confirmed ? "CONFIRMED" : "WAIT_CONFIRM",
        confirmed ? "director" : null, confirmed ? LocalDateTime.now() : null);
  }

  private void furnaceRate() {
    reprice(key, "2026-12", true);
    jdbc.update("""
        INSERT INTO lp_material_master(material_code,material_name,item_model,business_unit_type,biz_unit,created_at,updated_at)
        VALUES (?, '成品', 'OA-MODEL','COMMERCIAL','商用四通阀事业部',NOW(),NOW())
        """, key);
  }

  @Test void 首次核算尚未同步成品档案时按当前有效组织料号识别四通阀且不跨型号借炉() {
    reprice(key, "2026-12", true);
    jdbc.update("""
      INSERT INTO lp_material_master_raw(material_code,material_name,material_model,production_division,
        organization_code,import_batch_id,active_flag,unit)
      VALUES(?, '成品', 'OA-MODEL','商用四通阀事业部','COMMERCIAL',?,1,'件'),
            (?, '成品', 'OA-MODEL','商用部品事业部','COMMERCIAL',?,1,'件')
      """,key,key,key+"-OTHER",key);
    assertThat(service.get(productId, null, WANG).furnaceDivision().name()).isEqualTo("VALVE");
    var part = new com.sanhua.marketingcost.dto.FurnaceCostSheet.Part("接管","图号19","炉焊","19.5");
    var result = service.calculateFurnace(productId,
        new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(null, null, List.of(part)), WANG);
    assertThat(result.total()).isEqualTo("0.4517");
    jdbc.update("UPDATE lp_material_master_raw SET active_flag=0 WHERE material_code=?", key);
    assertThat(service.get(productId, null, WANG).furnaceDivision().name()).isEqualTo("UNKNOWN");
  }

  @Test void 已生效工艺只认报价料号且仅在无料号时按型号匹配() {
    furnaceRate();
    var published = furnaceCatalog.processes();
    var request = reference(service.references(productId, key + "-REF", true, WANG).getFirst(), "12", 0);
    var estimate = service.calculateFurnace(productId,
        new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(null, null, List.of(weld)), WANG);
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", estimate.versions(), List.of(weld)));
    var saved = service.save(productId, request, WANG);
    assertThat(furnaceCatalog.processes()).as("未提交的草稿不改变工艺表").isEqualTo(published);
    var version = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,source_availability='AVAILABLE',module_status='NOT_REQUIRED' WHERE product_id=? AND module_type='PROFILE'", productId);
    var product = repository.lockProduct(productId).orElseThrow();
    versions.transition(version, "SUBMITTED", 101L);
    versions.state(product, recipient(), version.getId(), "SUBMITTED");
    assertThat(versions.activate(product, 101L)).isNotNull();
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='SUBMITTED',source_system='QUOTE_ADMIN_DIRECT' WHERE id=?", taskId);
    sqlSession.clearCache();
    assertThat(furnaceRepository.furnaces("210", null)).filteredOn(row -> row.owner().productId() == productId).hasSize(1);
    assertThat(furnaceCatalog.processes()).containsAll(published).containsAll(estimate.parts()).hasSize(published.size() + 1);
    long quote = System.nanoTime();
    jdbc.update("INSERT INTO oa_form_item(id,oa_form_id,material_no,sunl_model,product_name,business_unit_type) VALUES(?,10,?,'OA-MODEL','测试成品','COMMERCIAL')",quote,key);
    assertThat(furnaceRepository.furnaces("210",quote)).hasSize(1);
    assertThat(furnaceRepository.furnaces("220",quote)).isEmpty();
    jdbc.update("UPDATE oa_form_item SET material_no='其他料号' WHERE id=?", quote);
    assertThat(furnaceRepository.furnaces("210",quote)).isEmpty();
    jdbc.update("UPDATE oa_form_item SET material_no=NULL WHERE id=?", quote);
    assertThat(furnaceRepository.furnaces("210",quote)).hasSize(1);
  }

  @Test void 部品混合明细保存后再读仍保留各行的炉型和金额() {
    furnaceRate();
    jdbc.update("UPDATE lp_material_master SET biz_unit='商用部品事业部' WHERE material_code=?", key);
    var form = service.get(productId, null, WANG);
    assertThat(form.furnaceDivision().name()).isEqualTo("PARTS");
    assertThat(form.noFurnace()).isNull();
    var rows = List.of(weld.withType(com.sanhua.marketingcost.dto.FurnaceType.PART_BRASS),
        new com.sanhua.marketingcost.dto.FurnaceCostSheet.Part("阀体", "002", "退火", "2",
          com.sanhua.marketingcost.dto.FurnaceType.PART_STAINLESS));
    var preview = service.calculateFurnace(productId,
        new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(null, null, rows), WANG);
    var request = reference(service.references(productId, key + "-REF", true, WANG).getFirst(), "12", 0);
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", preview.versions(), rows));
    assertThat(service.save(productId, request, WANG).furnace().total()).isEqualTo("0.0532");
    assertThat(service.get(productId, null, WANG).furnace()).isEqualTo(preview);
  }

  @Test
  void januaryDraftDoesNotSwitchRatesButConfirmationDoesEvenWithSameRevision() {
    furnaceRate();
    jdbc.update("DELETE FROM lp_furnace_shift_quota WHERE quota_year=2027");
    jdbc.update("""
        INSERT INTO lp_furnace_shift_quota(quota_year,furnace_type,effective_month,ammonia_shift,electricity_shift,
          uplift_percent,created_by,created_at,updated_by,updated_at,updated_by_name) VALUES
        (2027,'VALVE_STAINLESS',1,228,360,5,1,NOW(),1,NOW(),'测试')
        """);
    reprice(key+"-JAN", "2027-01", false);
    var before = new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", java.util.Map.of(com.sanhua.marketingcost.dto.FurnaceType.VALVE_STAINLESS,"2026-01/1"), List.of(weld));
    var request = new TechnicalDataAuxiliarySaveRequest();
    request.setEntryMode("MANUAL");
    request.setExpectedVersion(0);
    request.setItems(List.of(input("MANUAL_AUXILIARY", new BigDecimal("0.317"))));
    request.setFurnace(before);
    var december = service.calculateFurnace(productId, before, WANG);
    assertThat(december.year()).isEqualTo("2026");
    assertThat(december.total()).isEqualTo("0.0231");
    jdbc.update("UPDATE lp_monthly_reprice_batch SET status='CONFIRMED',confirmed_by='director',confirmed_at=NOW() WHERE reprice_no=?",key+"-JAN");
    // 本测试在同一回滚事务里用 JDBC 模拟另一请求的确认，下一次读取应使用新请求的会话。
    sqlSession.clearCache();
    var january = service.calculateFurnace(productId, before, WANG);
    assertThat(january.year()).isEqualTo("2027");
    assertThat(january.total()).isEqualTo("0.0245");
    assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("年度定额已更新");
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2027", java.util.Map.of(com.sanhua.marketingcost.dto.FurnaceType.VALVE_STAINLESS,"2027-01/1"), List.of(weld)));
    assertThat(service.save(productId, request, WANG).furnace()).isEqualTo(january);
  }

  @Test
  void furnaceFreezesWithoutChangingAuxiliaryAndAChangeAlonePreventsReuse() {
    furnaceRate();
    var ref = service.references(productId, key + "-REF", true, WANG).getFirst();
    var request = reference(ref, "12", 0);
    var input = new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", java.util.Map.of(com.sanhua.marketingcost.dto.FurnaceType.VALVE_STAINLESS,"2026-01/1"), List.of(weld));
    assertThatThrownBy(() -> service.calculateFurnace(productId, input, LI)).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(service.calculateFurnace(productId, input, WANG).total()).isEqualTo("0.0231");
    request.setFurnace(input);
    var saved = service.save(productId, request, WANG);
    assertThat(saved.totalAmount()).isEqualByComparingTo("12.25");
    assertThat(saved.furnace().total()).isEqualTo("0.0231");
    assertThat(saved.items()).hasSize(2);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String content = content(first);
    jdbc.update("update lp_furnace_shift_quota set revision=2,electricity_shift=360 where quota_year=2026 and furnace_type='VALVE_STAINLESS'");
    assertThat(service.get(productId, first.getId(), WANG).furnace()).isEqualTo(saved.furnace());
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), first.getId(), 101L);
    request.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", java.util.Map.of(com.sanhua.marketingcost.dto.FurnaceType.VALVE_STAINLESS,"2026-01/1"), List.of(weld, weld)));
    assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("重新计算");
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", java.util.Map.of(com.sanhua.marketingcost.dto.FurnaceType.VALVE_STAINLESS,"2026-01/2"), List.of(weld, weld)));
    var next = service.save(productId, request, WANG);
    assertThat(next.furnace().total()).isEqualTo("0.0490");
    assertThat(next.totalAmount()).isEqualByComparingTo(saved.totalAmount());
    assertThat(content(repository.findVersion(first.getId()).orElseThrow())).isEqualTo(content);
    request.setExpectedVersion(next.expectedVersion());
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(null, null, List.of()));
    assertThat(service.save(productId, request, WANG).furnace()).isNull();
  }

  @Test
  void uploadAndManualHaveNoExtraSubjectAndOnlyEnabledFeesRequireARate() throws Exception {
    furnaceRate();
    var input = new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input("2026", java.util.Map.of(com.sanhua.marketingcost.dto.FurnaceType.VALVE_STAINLESS,"2026-01/1"), List.of(weld));
    byte[] bytes = auxiliaryWorkbook(false);
    var parsed = service.preview(productId, "原始辅料.xlsx", bytes, WANG);
    var uploaded = upload(parsed, 0);
    uploaded.setFurnace(input);
    var saved = service.save(productId, uploaded, WANG);
    assertThat(saved.items()).hasSize(3);
    assertThat(saved.furnace().total()).isEqualTo("0.0231");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    assertThat(service.file(productId, null, WANG).bytes()).containsExactly(bytes);
    var manual = new TechnicalDataAuxiliarySaveRequest();
    manual.setEntryMode("MANUAL");
    manual.setExpectedVersion(saved.expectedVersion());
    manual.setItems(List.of(input("MANUAL_AUXILIARY", BigDecimal.ZERO)));
    var oldClient = service.save(productId, manual, WANG);
    assertThat(oldClient.furnace()).isEqualTo(saved.furnace());
    assertThat(oldClient.totalAmount()).isEqualByComparingTo("0");
    jdbc.update("delete from lp_furnace_shift_quota where quota_year=2026");
    manual.setExpectedVersion(oldClient.expectedVersion());
    manual.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(null, null, List.of()));
    var off = service.save(productId, manual, WANG);
    assertThat(off.furnace()).isNull();
    assertThat(off.noFurnace()).isTrue();
    manual.setExpectedVersion(off.expectedVersion());
    manual.setFurnace(input);
    assertThatThrownBy(() -> service.save(productId, manual, WANG)).hasMessageContaining("缺少 2026 年");
    assertThat(service.get(productId, null, WANG).furnace()).isNull();
  }

  @Test void directlyEditedAmountAndOriginalRemainDistinctAcrossFreezeAndTargetedReturn() throws Exception {
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    var saved = service.save(productId, reference(source, "12", 0), WANG);
    assertThat(saved.moduleStatus()).isEqualTo("READY");
    assertThat(saved.totalAmount()).isEqualByComparingTo("12.25");
    assertThat(saved.items().getFirst().sourceAmount()).isEqualByComparingTo("10");
    assertThat(saved.items().getFirst().amount()).isEqualByComparingTo("12");
    var row = repository.findAuxItems(saved.draftVersionId()).getFirst();
    assertThat(row.getQuantity()).isNull(); assertThat(row.getReferenceUnitPrice()).isNull(); assertThat(row.getAuxiliaryMaterialNo()).isNull();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String content = content(first);
    assertThat(service.get(productId, null, WANG).editable()).isFalse();
    assertThatThrownBy(() -> service.save(productId, reference(source, "15", service.get(productId, null, WANG).expectedVersion()), WANG)).hasMessageContaining("已送审");
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), first.getId(), 101L);
    var second = service.save(productId, reference(source, "15", service.get(productId, null, WANG).expectedVersion()), WANG);
    assertThat(second.items().getFirst().sourceAmount()).isEqualByComparingTo("10");
    assertThat(content(repository.findVersion(first.getId()).orElseThrow())).isEqualTo(content);
    assertThat(repository.findAuxItems(first.getId()).getFirst().getAmount()).isEqualByComparingTo("12");
    assertThat(repository.lockModules(productId).stream().filter(m -> "PROFILE".equals(m.getModuleType())).findFirst().orElseThrow().getModuleStatus()).isEqualTo("PENDING");
    assertThat(cms.selectById(source.items().getFirst().sourceId()).getAmountYuan()).isEqualByComparingTo("10");
  }

  @Test void retainedRowsOnlyCountAsCompleteAfterTheReopenedModuleIsSaved() {
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    var saved = service.save(productId, reference(source, "12", 0), WANG);
    var identity = new TechnicalDataPreviewResponse.Identity(null, 10L, "2026-09", "COMMERCIAL",
        "210", null, key, productId, saved.expectedVersion(), WANG.userId());
    var needed = Set.of(TechnicalDataModuleType.AUXILIARY);
    var context = new TechnicalDataPreviewContext.Context(null, identity, needed, List.of());
    jdbc.update("UPDATE lp_quote_tech_module SET module_status='EDITING' WHERE product_id=? AND module_type='AUXILIARY'", productId);
    sqlSession.clearCache();
    var reopened = preview.inspect(context, WANG, needed).getFirst();
    assertThat(reopened.state()).isEqualTo(TechnicalDataPreviewResponse.State.MISSING);
    assertThat(reopened.reasonCode()).isEqualTo("SAVED_INPUT_NEEDS_SAVE");
    assertThat(reopened.editable()).isTrue();
    var confirmed = service.save(productId, reference(source, "12", saved.expectedVersion()), WANG);
    assertThat(confirmed.totalAmount()).isEqualByComparingTo(saved.totalAmount());
    assertThat(preview.inspect(context, WANG, needed).getFirst().state()).isEqualTo(TechnicalDataPreviewResponse.State.INPUT_COMPLETE);
  }

  @Test void missingAmountSavesOnlyDraftAndZeroCanBeExplicitlyConfirmed() {
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    var incomplete = service.save(productId, reference(source, null, 0), WANG);
    assertThat(incomplete.totalAmount()).isNull(); assertThat(incomplete.moduleStatus()).isEqualTo("EDITING");
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    assertThatThrownBy(() -> versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), incomplete.expectedVersion(), 101L)).hasMessageContaining("尚未全部完成");
    var zero = service.save(productId, reference(source, "0", incomplete.expectedVersion()), WANG);
    assertThat(zero.items().getFirst().amount()).isEqualByComparingTo("0");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
  }

  @Test void rejectsCrossPersonWriteStaleSourcesUnknownFieldsAndPartialSourceWithoutMutation() {
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    assertThatThrownBy(() -> service.save(productId, reference(source, "12", 0), LI)).hasMessageContaining("未分派给本人");
    var forged = reference(source, "12", 0); forged.getItems().getFirst().addUnknownField("multiplier", 2);
    assertThatThrownBy(() -> service.save(productId, forged, WANG)).hasMessageContaining("不支持");
    var omitted = reference(source, "12", 0); omitted.setItems(omitted.getItems().subList(0, 1));
    assertThatThrownBy(() -> service.save(productId, omitted, WANG)).hasMessageContaining("完整明细");
    assertThatThrownBy(() -> service.save(productId, reference(source, "-1", 0), WANG)).hasMessageContaining("大于等于 0");
    assertThatThrownBy(() -> service.save(productId, reference(source, "12", 0), ADMIN)).hasMessageContaining("未分派");
    var saved = service.save(productId, reference(source, "12", 0), WANG);
    assertThat(repository.findVersion(saved.draftVersionId()).orElseThrow().getUpdatedBy()).isEqualTo(101L);
    assertThatThrownBy(() -> service.save(productId, reference(source, "15", 0), WANG)).hasMessageContaining("其他会话");
    var changed = cms.selectById(source.items().getFirst().sourceId()); changed.setAmountYuan(new BigDecimal("20")); cms.updateById(changed);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    assertThatThrownBy(() -> service.save(productId, reference(source, "15", saved.expectedVersion()), WANG)).hasMessageContaining("已变化");
    assertThat(service.get(productId, null, WANG).items().getFirst().amount()).isEqualByComparingTo("12");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void uploadRetainsOriginalFormAndKeepsFinanceClassificationIndependent(boolean editedHeaders) throws Exception {
    byte[] bytes = auxiliaryWorkbook(editedHeaders);
    var parsed = service.preview(productId, "原始辅料.xlsx", bytes, WANG);
    assertThat(parsed.issues()).isEmpty(); assertThat(parsed.items()).hasSize(3);
    var request = upload(parsed, 0); request.getItems().get(1).setAmount(new BigDecimal("0.5"));
    var saved = service.save(productId, request, WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.items().get(1).sourceAmount()).isEqualByComparingTo("0.25");
    assertThat(saved.totalAmount()).isEqualByComparingTo("0.58830169");
    var rows = repository.findAuxItems(saved.draftVersionId());
    assertThat(rows).allSatisfy(row -> assertThat(row.getSubjectCode()).isNull());
    assertThat(codec.auxiliaryEvidence(rows.getFirst()).upload().item().category()).isEqualTo("清洗类");
    assertThat(codec.auxiliaryEvidence(rows.getFirst()).upload().item().secondarySubjectName())
        .isEqualTo(editedHeaders ? "油类" : null);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(service.file(productId, frozen.getId(), WANG).bytes()).containsExactly(bytes);
    assertThat(service.get(productId, frozen.getId(), WANG).items().get(1).amount()).isEqualByComparingTo("0.5");
    assertThatThrownBy(() -> service.preview(productId, "again.xlsx", bytes, LI)).hasMessageContaining("未分派给本人");
  }

  private byte[] auxiliaryWorkbook(boolean editedHeaders) throws Exception {
    if (!editedHeaders) return new org.springframework.core.io.ClassPathResource("templates/technical-data/auxiliary.xlsx").getContentAsByteArray();
    try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(
        new java.io.ByteArrayInputStream(TechnicalWorkbookRequiredHeaders.auxiliaryTemplate()));
        var output = new java.io.ByteArrayOutputStream()) {
      var sheet = book.getSheetAt(0);
      sheet.getRow(2).getCell(10).setCellValue("原归类");
      sheet.getRow(2).getCell(12).setCellValue("二级名称");
      sheet.getRow(3).createCell(12).setCellValue("油类");
      book.write(output);
      return output.toByteArray();
    }
  }

  @Test void returnedUnchangedAuxiliaryKeepsSubmittedAmountsAfterPublicSourceChanges() {
    var source = service.references(productId, key + "-REF", true, WANG).getFirst();
    var input = reference(source, "12", 0);
    var saved = service.save(productId, input, WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String original = content(frozen);
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    var changed = cms.selectById(source.items().getFirst().sourceId()); changed.setAmountYuan(new BigDecimal("20")); cms.updateById(changed);
    input.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    input.getItems().getFirst().setAmount(new BigDecimal("13"));
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("已变化");
    input.getItems().getFirst().setAmount(new BigDecimal("12"));
    var unchanged = service.save(productId, input, WANG);
    assertThat(unchanged.totalAmount()).isEqualByComparingTo(saved.totalAmount());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), unchanged.expectedVersion(), 101L);
    assertThat(content(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(original);
  }

  @Test void renamedCmsSubjectKeepsLastSavedAuxiliaryAmountsAndAllowsSubmission() {
    var original = service.references(productId, key + "-REF", true, WANG).getFirst();
    var saved = service.save(productId, reference(original, "12", 0), WANG);
    var row = cms.selectById(original.items().getFirst().sourceId());
    row.setSubjectName("原科目新显示名称");
    cms.updateById(row);

    assertThat(service.references(productId, key + "-REF", true, WANG).getFirst().fingerprint()).isNotEqualTo(original.fingerprint());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(repository.findAuxItems(frozen.getId()).getFirst().getAmount()).isEqualByComparingTo("12");
  }

  @Test void manualTotalCanBeFrozenAndReadAfterDisablingEntry() {
    var request = new TechnicalDataAuxiliarySaveRequest();
    request.setEntryMode("MANUAL");
    request.setExpectedVersion(0);
    request.setItems(List.of(input("MANUAL_AUXILIARY", null)));
    assertThat(service.get(productId, null, WANG).manualEntryAllowed()).isTrue();
    assertThat(service.get(productId, null, LI).manualEntryAllowed()).isFalse();
    assertThatThrownBy(() -> service.save(productId, request, LI)).isInstanceOf(TechnicalDataTaskException.class);
    var incomplete = service.save(productId, request, WANG);
    assertThat(incomplete.issues()).isNotEmpty();
    request.setExpectedVersion(incomplete.expectedVersion());
    request.getItems().getFirst().setAmount(BigDecimal.ZERO);
    var zero = service.save(productId, request, WANG);
    assertThat(zero.totalAmount()).isEqualByComparingTo("0");
    request.setExpectedVersion(zero.expectedVersion());
    request.getItems().getFirst().setAmount(new BigDecimal("0.317"));
    request.setFileSha256("forged");
    assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("只需填写辅料合计");
    request.setFileSha256(null);
    var saved = service.save(productId, request, WANG);
    assertThat(saved.entryMode()).isEqualTo("MANUAL");
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.items()).singleElement().satisfies(row -> {
      assertThat(row.amount()).isEqualByComparingTo("0.317");
      assertThat(row.sourceAmount()).isNull();
    });
    org.springframework.test.util.ReflectionTestUtils.setField(service, "manualEntryEnabled", false);
    try {
      var read = service.get(productId, null, WANG);
      assertThat(read.manualEntryAllowed()).isFalse();
      assertThat(read.totalAmount()).isEqualByComparingTo("0.317");
      request.setExpectedVersion(saved.expectedVersion());
      assertThatThrownBy(() -> service.save(productId, request, WANG)).hasMessageContaining("未开放直接填写辅料");
      assertThatThrownBy(() -> service.checkManualRequest(request, WANG)).hasMessageContaining("未开放直接填写辅料");
      assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
      var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
      assertThat(service.get(productId, frozen.getId(), WANG).totalAmount()).isEqualByComparingTo("0.317");
      var rows = repository.findAuxItems(frozen.getId());
      assertThat(classifications.costingLines(frozen, rows, "COMMERCIAL", 1L, "2026-09"))
          .singleElement().satisfies(row -> {
            assertThat(row.amount()).isEqualByComparingTo("0.317");
            assertThat(row.subjectCode()).isNull();
          });
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(service, "manualEntryEnabled", true);
    }
  }

  @org.springframework.beans.factory.annotation.Autowired private TechnicalDataAuxiliaryClassificationService classifications;

  private TechnicalDataAuxiliarySaveRequest reference(TechnicalDataAuxiliaryCmsSource source, String amount, int expected) {
    var request = new TechnicalDataAuxiliarySaveRequest(); request.setExpectedVersion(expected); request.setEntryMode("REFERENCE");
    request.setReferenceMaterialNo(source.materialNo()); request.setReferenceFingerprint(source.fingerprint());
    request.setItems(source.items().stream().map(row -> input("CMS:" + row.sourceId(), row.sourceAmount())).toList());
    request.getItems().getFirst().setAmount(amount == null ? null : new BigDecimal(amount)); return request;
  }
  private TechnicalDataAuxiliarySaveRequest upload(TechnicalDataAuxiliaryUploadResponse source, int expected) {
    var request = new TechnicalDataAuxiliarySaveRequest(); request.setExpectedVersion(expected); request.setEntryMode("UPLOAD"); request.setFileSha256(source.fileSha256());
    request.setItems(source.items().stream().map(row -> input(row.itemKey(), row.amountPerProduct())).toList()); return request;
  }
  private TechnicalDataAuxiliaryItemRequest input(String key, BigDecimal amount) {
    var item = new TechnicalDataAuxiliaryItemRequest(); item.setItemKey(key); item.setAmount(amount); return item;
  }
  private void cmsSource(String subject, String name, String amount, String period) {
    var row = new CmsCostSourceEffective(); row.setCostYear(2026); row.setSourceType("AUX_SUBJECT"); row.setParentCode(key + "-REF");
    row.setPeriod(period); row.setSubjectCode(subject); row.setSubjectName(name); row.setAmountYuan(new BigDecimal(amount));
    row.setSourceTable("cms_aux_material_cost"); row.setSourceRowIds("[1]"); row.setDefaultFlag(0); row.setConfirmedBy("TW11"); row.setBusinessUnitType("COMMERCIAL"); cms.insert(row);
  }
private Recipient recipient() { return new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("AUXILIARY"), 1L, "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null); }
  private String content(QuoteTechDataVersion version) { return codec.versionContentJson(version, codec.readReferenceSnapshot(version.getReferenceSnapshotJson()), List.of(), repository.findAuxItems(version.getId()), List.of()); }
}
