package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QualityLossRateMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.NetLossRateQuery;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class TechnicalDataNetLossApplicationIntegrationTest extends BomMapperTestBase {
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataPreviewService externalCurrentInspection;
  @org.junit.jupiter.api.BeforeEach void currentSourceBoundary() {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(externalCurrentInspection);
  }

  private static final String MISSING_RATE_MESSAGE = "未取到净损失率，无法计算成本。请补齐净损失率后重新核算。";
  private static final TechnicalDataActor WANG = new TechnicalDataActor(101L, "王工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor LI = new TechnicalDataActor(102L, "李工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor ADMIN = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired TechnicalDataNetLossApplicationService service;
  @Autowired QuoteTechnicalDataPersistenceService persistence;
  @Autowired QuoteTechnicalDataRepository repository;
  @Autowired TechnicalDataSubmissionValidationService validation;
  @Autowired TechnicalDataParticipantVersions versions;
  @Autowired TechnicalDataVersionContentCodec codec;
  @Autowired MaterialMasterRawMapper materials;
  @Autowired QualityLossRateMapper rates;
  @Autowired NetLossRateQuery sources;
  @Autowired BomRawHierarchyMapper hierarchy;
  @Autowired TechnicalDataSharedModules sharedModules;
  @Autowired TechnicalDataSharedModuleQuery sharedQuery;
  private Long taskId, productId, rateA;
  private String key;

  @BeforeEach void fixture() {
    key = "TW14-" + UUID.randomUUID().toString().substring(0, 8);
    var task = new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(10L); task.setOaFormItemId(System.nanoTime());
    task.setOaNo(key); task.setAccountingMonth("2026-09"); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210");
    task.setAssigneeUserId(101L); task.setAssigneeName("王工"); taskId = persistence.createTask(task).getId();
    var product = new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(task.getOaFormItemId()); product.setQuoteNo(key);
    product.setAccountingMonth("2026-09"); product.setContentSchemaVersion(2); product.setMaterialNo(key);
    product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{\"sourceModel\":\"OA-MODEL\"}");
    productId = persistence.createProduct(product).getId();
    for (String type : TechnicalDataModuleType.orderedCodes()) {
      boolean required = Set.of("NET_LOSS", "PROFILE").contains(type);
      var module = new QuoteTechModule(); module.setProductId(productId); module.setModuleType(type);
      module.setRequiredFlag(required ? 1 : 0); module.setModuleStatus(required ? "PENDING" : "NOT_REQUIRED");
      module.setSourceAvailability(required ? "MISSING" : "AVAILABLE"); module.setSourceReference("TEST_SOURCE");
      module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("没有本产品的公共净损失率");
      module.setEntryMode(required ? "MANUAL" : "NONE"); module.setAssigneeUserId("PROFILE".equals(type) ? 102L : 101L);
      module.setAssigneeName("PROFILE".equals(type) ? "李工" : "王工"); persistence.createModule(module);
    }
    material("A", "10", "BA", "SAME", "COMMERCIAL");
    material("B", "11", null, "SAME", "COMMERCIAL");
    material("PART", "12", null, "SAME", "COMMERCIAL");
    material("OTHER", "11", null, "SAME", "PLATE");
    material("NOBARE", "10", null, "NOBARE", "COMMERCIAL");
    material("NORATE", "10", "BR", "NORATE", "COMMERCIAL");
    material("ZERO", "11", null, "ZERO", "COMMERCIAL");
    rateA = rate("BA", "0.00475001", 2026, "COMMERCIAL");
    rate("B", "0.008", 2026, "COMMERCIAL");
    rate("ZERO", "0", 2026, "COMMERCIAL");
    rate("BR", "0.02", 2025, "COMMERCIAL");
    rate("BR", "0.03", 2026, "PLATE");
  }

  @Test void completeModelRemainsSelectableAmongMoreThanOneHundredPartialMatches() {
    for (int i = 0; i < 105; i++) material("LIKE" + i, "10", null, "SAME-" + i, "COMMERCIAL");
    assertThat(service.references(productId, "MODEL", key + "-same", WANG))
        .extracting(value -> value.source().materialNo()).containsExactly(key + "-A", key + "-B");
    assertThatThrownBy(() -> service.references(productId, "MODEL", key + "-SAM", WANG))
        .hasMessageContaining("更具体");
  }

  @Test void sameModelRequiresExplicitFinishedProductAndReferenceKeepsFullSourcePrecision() {
    var matches = service.references(productId, "MODEL", key + "-SAME", WANG);
    assertThat(matches).extracting(value -> value.source().materialNo()).containsExactly(key + "-A", key + "-B");
    assertThat(service.get(productId, null, WANG).content()).isNull();
    var saved = service.save(productId, reference(matches.getFirst(), 0), WANG);
    assertThat(saved.content().rate()).isEqualByComparingTo("0.00475001");
    assertThat(saved.content().bareMaterialNo()).isEqualTo(key + "-BA");
    assertThat(saved.content().reference().source().year()).isEqualTo(2026);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    var second = service.save(productId, reference(matches.getLast(), saved.expectedVersion()), WANG);
    assertThat(second.content().rate()).isEqualByComparingTo("0.008");
    assertThat(second.content().bareMaterialNo()).isEqualTo(key + "-B");
  }

  @Test void finishedProductWithoutMasterBareUsesTheOnlyNonPackagingBomChild() {
    String product = key + "-NOBARE";
    directChild(product, key + "-PKG", "151551519", "包装组件", "No101", "210", null);
    directChild(product, key + "-BOX", "15112", "纸箱", "No104", "210", null);
    directChild(product, key + "-B", "11", "产品本体", "No101", "210", null);
    directChild(product, key + "-OLD", "11", "已失效裸品", "No101", "210", LocalDate.of(2024, 12, 31));
    directChild(product, key + "-OTHER", "11", "其他组织裸品", "No101", "220", null);
    rate("NOBARE", "0.02", 2026, "COMMERCIAL");

    var source = sources.lookup(product, null, "COMMERCIAL", 2026, "COMMERCIAL");
    assertThat(source.bareMaterialNo()).isEqualTo(key + "-B");
    assertThat(source.rate()).isEqualByComparingTo("0.008");
    assertThat(sources.search("CODE", product, "COMMERCIAL", 2026, "COMMERCIAL")).containsExactly(source);
    assertThat(sources.lookup(product, null, "COMMERCIAL", 2025, "COMMERCIAL").rate()).isNull();
    assertThat(sources.lookup(product, null, "COMMERCIAL", 2026, "PLATE").rate()).isNull();

    directChild(product, key + "-B2", "11", "另一裸品", "No101", "210", null);
    var ambiguous = sources.lookup(product, null, "COMMERCIAL", 2026, "COMMERCIAL");
    assertThat(ambiguous.bareMaterialNo()).isNull();
    assertThat(ambiguous.rate()).isEqualByComparingTo("0.02");
    var missing = sources.lookup(product, null, "COMMERCIAL", 2025, "COMMERCIAL");
    assertThat(missing.reasonCode()).isEqualTo("NET_LOSS_BOM_BARE_AMBIGUOUS");
    assertThat(missing.message()).isEqualTo(MISSING_RATE_MESSAGE);
  }

  private void directChild(String product, String code, String category, String categoryName,
      String costElement, String priceOrg, LocalDate effectiveTo) {
    var line = new BomRawHierarchy();
    line.setTopProductCode(product);
    line.setParentCode(product);
    line.setMaterialCode(code);
    line.setLevel(1);
    line.setPath("/" + product + "/" + code + "/");
    line.setMaterialCategory1(category);
    line.setMaterialCategory2(categoryName);
    line.setCostElementCode(costElement);
    line.setBomPurpose("主制造");
    line.setBomStatus("已核准");
    line.setSourceType("U9");
    line.setPriceOrgCode(priceOrg);
    line.setEffectiveFrom(LocalDate.of(2020, 1, 1));
    line.setEffectiveTo(effectiveTo);
    line.setSourceImportBatchId(key);
    line.setBuildBatchId(key);
    line.setBuiltAt(LocalDateTime.now());
    hierarchy.insert(line);
  }

  @Test void missingProductBareOrYearlyRateStayMissingAndPublicZeroCanBeReferenced() {
    assertThat(sources.lookup(key, null, "COMMERCIAL", 2026, "COMMERCIAL").reasonCode()).isEqualTo("NET_LOSS_PRODUCT_MISSING");
    assertThat(sources.lookup(key, key + "-SAME", "COMMERCIAL", 2026, "COMMERCIAL").reasonCode()).isEqualTo("NET_LOSS_PRODUCT_AMBIGUOUS");
    assertThat(sources.lookup(key, key + "-ZERO", "COMMERCIAL", 2026, "COMMERCIAL").status()).isEqualTo("AVAILABLE");
    assertThat(source("NOBARE").source().reasonCode()).isEqualTo("NET_LOSS_BARE_MISSING");
    assertThat(source("NOBARE").source().message()).isEqualTo(MISSING_RATE_MESSAGE);
    assertThat(source("NORATE").source().reasonCode()).isEqualTo("NET_LOSS_RATE_MISSING");
    assertThatThrownBy(() -> service.save(productId, reference(source("NORATE"), 0), WANG)).hasMessageContaining(MISSING_RATE_MESSAGE);
    var saved = service.save(productId, reference(source("ZERO"), 0), WANG);
    assertThat(saved.content().rate()).isZero();
    assertThat(saved.moduleStatus()).isEqualTo("READY");
  }

  @Test void manualDoesNotRequireBareOrWritePublicTableAndEmptyDraftCannotSubmit() {
    long before = rates.selectCount(null);
    var empty = service.save(productId, manual(null, 0), WANG);
    assertThat(empty.moduleStatus()).isEqualTo("EDITING"); assertThat(empty.content().rate()).isNull();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    assertThatThrownBy(() -> versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), empty.expectedVersion(), 101L)).hasMessageContaining("校验");
    var saved = service.save(productId, manual("0.475", empty.expectedVersion()), WANG);
    assertThat(saved.content().rate()).isEqualByComparingTo("0.00475");
    assertThat(saved.content().reference()).isNull(); assertThat(saved.content().bareMaterialNo()).isNull();
    assertThat(rates.selectCount(null)).isEqualTo(before);
    var zero = service.save(productId, manual("0", saved.expectedVersion()), WANG);
    assertThat(zero.moduleStatus()).isEqualTo("READY"); assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
  }

  @Test void personCanOnlySaveOwnModuleAndAdminCannotWriteAndAssigneeKeepsConcurrency() {
    assertThatThrownBy(() -> service.save(productId, manual("1", 0), LI)).hasMessageContaining("未分派给本人");
    var forged = manual("1", 0); forged.addUnknownField("rate", null);
    assertThatThrownBy(() -> service.save(productId, forged, WANG)).hasMessageContaining("不支持的字段");
    assertThatThrownBy(() -> service.save(productId, manual("1", 0), ADMIN)).hasMessageContaining("未分派");
    var saved = service.save(productId, manual("1", 0), WANG);
    assertThat(repository.findVersion(saved.draftVersionId()).orElseThrow().getUpdatedBy()).isEqualTo(101L);
    assertThat(repository.lockModules(productId)).filteredOn(module -> module.getModuleType().equals("NET_LOSS"))
        .allSatisfy(module -> assertThat(module.getAssigneeUserId()).isEqualTo(101L));
    assertThatThrownBy(() -> service.save(productId, manual("2", 0), WANG)).hasMessageContaining("其他会话");
  }

  @Test void changedReferenceBlocksSaveAndSubmissionUntilReselectedWithoutOverwritingDraft() {
    var reference = source("A");
    var saved = service.save(productId, reference(reference, 0), WANG);
    var row = rates.selectById(rateA); row.setLossRate(new BigDecimal("0.006")); rates.updateById(row);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).anySatisfy(issue -> assertThat(issue.message()).contains("已变化"));
    assertThatThrownBy(() -> versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L)).hasMessageContaining("净损失率");
    assertThatThrownBy(() -> service.save(productId, reference(reference, saved.expectedVersion()), WANG)).hasMessageContaining("已变化");
    assertThat(service.get(productId, null, WANG).content().rate()).isEqualByComparingTo("0.00475001");
    var next = service.save(productId, reference(source("A"), saved.expectedVersion()), WANG);
    assertThat(next.content().rate()).isEqualByComparingTo("0.006");
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
  }

  @Test void renamedReferenceProductKeepsLastSavedRateAndAllowsSubmission() {
    var original = source("A");
    var saved = service.save(productId, reference(original, 0), WANG);
    var master = materials.selectByLatestBatchAndCodes(List.of(key + "-A"), null, "COMMERCIAL").getFirst();
    master.setMaterialName("参考成品改名");
    materials.updateById(master);

    assertThat(source("A").fingerprint()).isNotEqualTo(original.fingerprint());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(codec.netLoss(frozen)).isEqualTo(saved.content());
  }

  @Test void returnedUnchangedLossKeepsReferenceAndEditingToOnePercentStillWorks() {
    var input = reference(source("A"), 0);
    var saved = service.save(productId, input, WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String original = content(frozen);
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    var row = rates.selectById(rateA); row.setLossRate(new BigDecimal("0.09")); rates.updateById(row);
    input.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    var unchanged = service.save(productId, input, WANG);
    assertThat(unchanged.content().rate()).isEqualByComparingTo(saved.content().rate());
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var next = service.save(productId, manual("1", unchanged.expectedVersion()), WANG);
    assertThat(next.content().rate()).isEqualByComparingTo("0.01");
    versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), next.expectedVersion(), 101L);
    assertThat(content(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(original);
  }

  @Test void personalReturnAndModeSwitchKeepOldSnapshotAndOtherPersonsModule() {
    var saved = service.save(productId, reference(source("A"), 0), WANG);
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    var oldContent = content(first);
    assertThat(service.get(productId, null, WANG).editable()).isFalse();
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), first.getId(), 101L);
    var current = service.get(productId, null, WANG);
    var next = service.save(productId, manual("0.8", current.expectedVersion()), WANG);
    var second = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), next.expectedVersion(), 101L);
    assertThat(service.get(productId, second.getId(), WANG).content().reference()).isNull();
    assertThat(service.get(productId, second.getId(), WANG).content().rate()).isEqualByComparingTo("0.008");
    var row = rates.selectById(rateA); row.setLossRate(new BigDecimal("0.09")); rates.updateById(row);
    assertThat(content(repository.findVersion(first.getId()).orElseThrow())).isEqualTo(oldContent);
    assertThat(codec.netLoss(repository.findVersion(first.getId()).orElseThrow()).rate()).isEqualByComparingTo("0.00475001");
    assertThat(repository.lockModules(productId)).filteredOn(module -> module.getModuleType().equals("PROFILE"))
        .allSatisfy(module -> assertThat(module.getModuleStatus()).isEqualTo("PENDING"));
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
  }

  @Test void inactiveAndWrongOrganizationCannotBeSelectedAndSourceRangeErrorsAreExplicit() {
    var master = materials.selectByLatestBatchAndCodes(List.of(key + "-A"), null, "COMMERCIAL").getFirst();
    master.setActiveFlag(0); materials.updateById(master);
    assertThat(service.references(productId, "CODE", key + "-A", WANG)).isEmpty();
    assertThat(service.references(productId, "CODE", key + "-OTHER", WANG)).isEmpty();
    var row = rates.selectById(rateA); row.setLossRate(BigDecimal.ONE); rates.updateById(row);
    master.setActiveFlag(1); materials.updateById(master);
    assertThat(source("A").source().status()).isEqualTo("ERROR");
    assertThatThrownBy(() -> service.save(productId, reference(source("A"), 0), WANG)).hasMessageContaining("小于 100%");
  }

  @Autowired TechnicalDataPublicSourceCheck publicChecks;
  @Autowired TechnicalDataRequirementRefreshService requirementRefresh;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"true,0.003", "false,0", "false,0.00475001"})
  void assignedProductWithNewPublicRateMustHaveAWayToFinish(boolean savedBeforeImport, String publicRate) {
    if (savedBeforeImport) service.save(productId, manual("0.475", 0), WANG);
    material("OWN", "11", null, "OWN", "COMMERCIAL");
    var master = materials.selectByLatestBatchAndCodes(List.of(key + "-OWN"), null, "COMMERCIAL").getFirst();
    master.setMaterialCode(key); materials.updateById(master);
    var rate = new QualityLossRate(); rate.setBareProductCode(key); rate.setRateYear(2026);
    rate.setBusinessUnitType("COMMERCIAL"); rate.setLossRate(new BigDecimal(publicRate)); rates.insert(rate);

    var task = repository.findTask(taskId).orElseThrow();
    var context = new com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext(
        task.getOaFormId(), task.getOaFormItemId(), key, task.getAccountingMonth(), "COMMERCIAL", key, null, null,
        "OA-MODEL", "210", "COMMERCIAL", LocalDate.now(), LocalDateTime.now());
    var fact = publicChecks.checkDataSources(context, Set.of(TechnicalDataModuleType.NET_LOSS)).stream()
        .filter(f -> f.moduleType() == TechnicalDataModuleType.NET_LOSS).findFirst().orElseThrow();
    assertThat(fact.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    var checked = List.of(new TechnicalDataModuleRequirement("NET_LOSS", false, fact.reasonCode(), fact.reason(),
        fact.availability(), fact.sourceReference(), fact.checkedAt()));
    requirementRefresh.reconcile(task.getOaFormItemId(), task.getAccountingMonth(), "210", checked);
    var current = service.get(productId, null, WANG);
    assertThat(current.publicSource().rate()).isEqualByComparingTo(publicRate);

    assertThat(current.editable()).isTrue();
    assertThat(current.publicFingerprint()).isNotBlank();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    assertThatThrownBy(() -> service.save(productId, manual("1", current.expectedVersion()), WANG))
        .hasMessageContaining("公共净损失率");
    if (savedBeforeImport) assertThat(current.content().rate()).isEqualByComparingTo("0.00475");

    var confirmation = new TechnicalDataNetLossSaveRequest();
    confirmation.setEntryMode("PUBLIC");
    confirmation.setExpectedVersion(current.expectedVersion());
    confirmation.setReferenceFingerprint("old");
    assertThatThrownBy(() -> service.save(productId, confirmation, WANG)).hasMessageContaining("已变化");
    confirmation.setReferenceFingerprint(current.publicFingerprint());
    confirmation.setPercent("5");
    assertThatThrownBy(() -> service.save(productId, confirmation, WANG)).hasMessageContaining("不能手工修改");
    confirmation.setPercent(null);
    var saved = service.save(productId, confirmation, WANG);
    assertThat(saved.moduleStatus()).isEqualTo("READY");
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.content().rate()).isEqualByComparingTo(publicRate);
    assertThat(saved.content().reference().fingerprint()).isEqualTo(current.publicFingerprint());
    assertThat(TechnicalDataNetLossRules.costingInput(saved.content())).isNull();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();

    rate.setLossRate(new BigDecimal("0.01")); rates.updateById(rate);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    rates.deleteById(rate.getId());
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    var reopened = service.save(productId, manual("0.6", saved.expectedVersion()), WANG);
    assertThat(TechnicalDataNetLossRules.costingInput(reopened.content())).isEqualByComparingTo("0.006");
  }

  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Autowired TechnicalDataSharedModuleRepository shareCandidates;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void approvedConfirmationIsEvidenceOnlyWhenPublicRateIsWithdrawn(boolean confirmPublic) {
    var rate = new QualityLossRate();
    TechnicalDataNetLossResponse saved;
    if (confirmPublic) {
      material("OWN", "11", null, "OWN", "COMMERCIAL");
      var master = materials.selectByLatestBatchAndCodes(List.of(key + "-OWN"), null, "COMMERCIAL").getFirst();
      master.setMaterialCode(key); materials.updateById(master);
      rate.setBareProductCode(key); rate.setRateYear(2026);
      rate.setBusinessUnitType("COMMERCIAL"); rate.setLossRate(BigDecimal.ZERO); rates.insert(rate);
      var request = new TechnicalDataNetLossSaveRequest();
      request.setExpectedVersion(0); request.setEntryMode("PUBLIC");
      request.setReferenceFingerprint(service.get(productId, null, WANG).publicFingerprint());
      saved = service.save(productId, request, WANG);
    } else {
      saved = service.save(productId, manual("0", 0), WANG);
    }
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    var approved = versions.transition(versions.transition(frozen, "SUBMITTED", 101L), "APPROVED", 101L);
    versions.state(repository.lockProduct(productId).orElseThrow(), recipient(), approved.getId(), "APPROVED");
    // 构造整款已生效的共享边界，避免因另一个人的产品资料待办而误判为不可共享。
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=0, module_status='NOT_REQUIRED', source_availability='AVAILABLE',
          entry_mode='NONE' WHERE product_id=? AND module_type='PROFILE'
        """, productId);
    jdbc.update("UPDATE lp_quote_tech_product SET product_status='APPROVED', effective_version_id=? WHERE id=?", approved.getId(), productId);
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='APPROVED' WHERE id=?", taskId);
    if (confirmPublic) rates.deleteById(rate.getId());
    var scope = new TechnicalDataSharedModules.Scope(key, 999999L, "COMMERCIAL", "210", "2026-10");
    assertThat(shareCandidates.submitted(scope, "NET_LOSS")).hasSize(confirmPublic ? 0 : 1);
    var current = service.get(productId, null, WANG).applicableRate();
    if (confirmPublic) {
      assertThat(current.status()).isEqualTo("MISSING");
      assertThat(current.rate()).isNull();
    } else {
      assertThat(current.sourceType()).isEqualTo("TECH_SUPPLEMENTAL");
      assertThat(current.rate()).isZero();
    }
    assertThat(service.get(productId, approved.getId(), WANG).content().rate()).isZero();
  }

  @Test void publicRateWinsAfterApprovalAndInvalidPublicRateDoesNotFallBack() {
    var saved = service.save(productId, manual("0.475", 0), WANG);
    assertThat(service.get(productId, null, WANG).applicableRate().status()).isEqualTo("MISSING");
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    var submitted = versions.transition(frozen, "SUBMITTED", 101L);
    var approved = versions.transition(submitted, "APPROVED", 101L);
    versions.state(repository.lockProduct(productId).orElseThrow(), recipient(), approved.getId(), "APPROVED");
    var original = content(approved);
    // Only this participant has approved. The product and task are still in progress.
    assertThat(sharedModules.find(new TechnicalDataSharedModules.Scope(key, 999999L, "COMMERCIAL", "210", "2026-10"),
        "NET_LOSS")).isNull();
    var target = new TechnicalDataProductSource(20L, "OTHER", 999999L, "OTHER", 1, key, "同产品",
        null, null, null, null, null, null, null, "COMMERCIAL", "210", "COMMERCIAL");
    var publicMissing = new TechnicalDataSourceFact(TechnicalDataModuleType.NET_LOSS, TechnicalDataAvailability.MISSING,
        "PUBLIC_MISSING", "公共配置缺失", null, LocalDateTime.now());
    assertThat(sharedQuery.describe(target, "2026-10", List.of(publicMissing))).isEmpty();
    var fallback = service.get(productId, null, WANG);
    assertThat(fallback.applicableRate().sourceType()).isEqualTo("TECH_SUPPLEMENTAL");
    assertThat(fallback.applicableRate().rate()).isEqualByComparingTo("0.00475");

    material("OWN", "11", null, "OWN", "COMMERCIAL");
    var master = materials.selectByLatestBatchAndCodes(List.of(key + "-OWN"), null, "COMMERCIAL").getFirst();
    master.setMaterialCode(key); materials.updateById(master);
    var publicRate = new QualityLossRate(); publicRate.setBareProductCode(key);
    publicRate.setRateYear(2026); publicRate.setBusinessUnitType("COMMERCIAL");
    publicRate.setLossRate(new BigDecimal("0.003")); rates.insert(publicRate);
    var current = service.get(productId, null, WANG);
    assertThat(current.applicableRate().sourceType()).isEqualTo("PUBLIC");
    assertThat(current.applicableRate().rate()).isEqualByComparingTo("0.003");
    assertThat(current.content().rate()).isEqualByComparingTo("0.00475");
    publicRate.setLossRate(BigDecimal.ZERO); rates.updateById(publicRate);
    var zero = service.get(productId, null, WANG);
    assertThat(zero.applicableRate().sourceType()).isEqualTo("PUBLIC");
    assertThat(zero.applicableRate().rate()).isZero();
    publicRate.setLossRate(new BigDecimal("-0.01")); rates.updateById(publicRate);
    var invalid = service.get(productId, null, WANG);
    assertThat(invalid.applicableRate().status()).isEqualTo("ERROR");
    assertThat(invalid.applicableRate().rate()).isNull();
    rates.deleteById(publicRate.getId());
    assertThat(service.get(productId, null, WANG).applicableRate().sourceType()).isEqualTo("TECH_SUPPLEMENTAL");
    assertThat(content(repository.findVersion(approved.getId()).orElseThrow())).isEqualTo(original);
    assertThat(service.get(productId, approved.getId(), WANG).applicableRate()).isNull();
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
  }

  private TechnicalDataNetLossReference source(String suffix) { return service.references(productId, "CODE", key + "-" + suffix, WANG).getFirst(); }
  private TechnicalDataNetLossSaveRequest reference(TechnicalDataNetLossReference source, int expected) {
    var input = new TechnicalDataNetLossSaveRequest(); input.setExpectedVersion(expected); input.setEntryMode("REFERENCE");
    input.setReferenceMaterialNo(source.source().materialNo()); input.setReferenceFingerprint(source.fingerprint()); return input;
  }
  private TechnicalDataNetLossSaveRequest manual(String percent, int expected) {
    var input = new TechnicalDataNetLossSaveRequest(); input.setExpectedVersion(expected); input.setEntryMode("MANUAL"); input.setPercent(percent); return input;
  }
private Recipient recipient() { return new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("NET_LOSS"), 1L, "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null); }
  private String content(QuoteTechDataVersion version) { return codec.versionContentJson(version, codec.readReferenceSnapshot(version.getReferenceSnapshotJson()), List.of(), List.of(), List.of()); }
  private void material(String suffix, String category, String bare, String model, String org) {
    var row = new MaterialMasterRaw(); row.setMaterialCode(key + "-" + suffix); row.setMaterialName("测试成品" + suffix);
    row.setMaterialModel(key + "-" + model); row.setMainCategoryCode(category); row.setBareCode(bare == null ? null : key + "-" + bare);
    row.setUnit("只"); row.setOrganizationCode(org); row.setActiveFlag(1); row.setImportBatchId(key); row.setSourceType("EXCEL"); materials.insert(row);
  }
  private Long rate(String bare, String value, int year, String unit) {
    var row = new QualityLossRate(); row.setBareProductCode(key + "-" + bare); row.setRateYear(year); row.setBusinessUnitType(unit);
    row.setLossRate(new BigDecimal(value)); rates.insert(row); return row.getId();
  }
}
