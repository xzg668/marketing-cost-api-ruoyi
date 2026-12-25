package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageReferenceResponse.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import java.math.BigDecimal;
import java.time.LocalDate;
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
class TechnicalDataPackageApplicationIntegrationTest extends OriginalPricingIntegrationTestBase {
  @org.springframework.boot.test.mock.mockito.MockBean
  private TechnicalDataPreviewService externalCurrentInspection;
  @org.junit.jupiter.api.BeforeEach void currentSourceBoundary() {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(externalCurrentInspection);
  }

  private static final TechnicalDataActor WANG = new TechnicalDataActor(101L, "王工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor LI = new TechnicalDataActor(102L, "李工", Set.of("technical:data:task:edit"));
  private static final TechnicalDataActor ADMIN = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired private TechnicalDataPackageApplicationService service;
  @Autowired private TechnicalDataPackageSourceQuery sources;
  @Autowired private QuoteTechnicalDataPersistenceService persistence;
  @Autowired private QuoteTechnicalDataRepository repository;
  @Autowired private TechnicalDataSubmissionValidationService validation;
  @Autowired private TechnicalDataParticipantVersions versions;
  @Autowired private TechnicalDataSubmissionSummary summaries;
  @Autowired private TechnicalDataVersionContentCodec codec;
  @Autowired private EffectiveTechnicalDataQueryServiceImpl effectiveInputs;
  @Autowired private BomRawHierarchyMapper hierarchy;
  @Autowired private MaterialMasterRawMapper materials;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private org.apache.ibatis.session.SqlSession sqlSession;
  protected Long taskId, productId, parent1, parent2, child1, child2;
  protected String key;
  protected String accountingMonth() { return "2026-09"; }

  @BeforeEach void fixture() {
    key = "TW10-" + UUID.randomUUID().toString().substring(0, 8);
    var task = new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(10L); task.setOaFormItemId(System.nanoTime());
    task.setOaNo(key); task.setAccountingMonth(accountingMonth()); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210");
    task.setAssigneeUserId(101L); task.setAssigneeName("王工"); taskId = persistence.createTask(task).getId();
    var product = new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(task.getOaFormItemId()); product.setQuoteNo(key);
    product.setAccountingMonth(accountingMonth()); product.setContentSchemaVersion(2); product.setMaterialNo(key);
    product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{\"sourceModel\":\"OA-MODEL\"}");
    productId = persistence.createProduct(product).getId();
    for (String type : TechnicalDataModuleType.orderedCodes()) {
      boolean required = Set.of("PACKAGE", "PROFILE").contains(type);
      var module = new QuoteTechModule(); module.setProductId(productId); module.setModuleType(type);
      module.setRequiredFlag(required ? 1 : 0); module.setModuleStatus(required ? "PENDING" : "NOT_REQUIRED");
      module.setSourceAvailability(required ? "MISSING" : "AVAILABLE"); module.setSourceReference("TEST-U9-PACKAGE-MISSING");
      module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("缺包装关系");
      module.setEntryMode(required ? "MANUAL" : "NONE"); module.setAssigneeUserId("PROFILE".equals(type) ? 102L : 101L);
      module.setAssigneeName("PROFILE".equals(type) ? "李工" : "王工"); persistence.createModule(module);
    }
    material("T1", "成品一", "成品", "只"); material("T2", "成品二", "成品", "只");
    material("P", "测试包装", "包装组件", "套"); material("C", "纸箱", "包装材料", "张");
    node("T1", "T1", "T1", 0, "/" + key + "-T1/", "1", "1");
    node("T2", "T2", "T2", 0, "/" + key + "-T2/", "1", "1");
    parent1 = node("T1", "T1", "P", 1, "/" + key + "-T1/" + key + "-P/", "1", "1");
    parent2 = node("T2", "T2", "P", 1, "/" + key + "-T2/" + key + "-P/", "2", "2");
    child1 = node("T1", "P", "C", 2, "/" + key + "-T1/" + key + "-P/" + key + "-C/", "0.5", "0.5");
    child2 = node("T2", "P", "C", 2, "/" + key + "-T2/" + key + "-P/" + key + "-C/", "0.5", "1");
  }

  @Test void aSharedPackageCodeBypassesTheLimitOnBroadFinishedProductSearches() {
    for (int i = 0; i < 100; i++) {
      String top = "Z" + i;
      String rootPath = "/" + key + "-" + top + "/";
      node(top, top, top, 0, rootPath, "1", "1");
      node(top, top, "P", 1, rootPath + key + "-P/", "1", "1");
    }
    assertThatThrownBy(() -> service.references(productId, key, WANG)).hasMessageContaining("结果较多");
    assertThat(service.references(productId, key + "-P", WANG).components()).singleElement()
        .satisfies(row -> assertThat(row.sources()).singleElement()
            .satisfies(source -> assertThat(source.evidence().parentNodeId()).isEqualTo(parent1)));
  }

  @Test void exactPackageCodeSelectsOneUsableSourceAndOnlyItsDirectChildren() {
    var code = key + "-P";
    var component = service.references(productId, " " + code + " ", WANG).components();
    assertThat(component).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo(code);
      assertThat(row.sources()).singleElement().satisfies(source -> {
        assertThat(source.evidence().parentNodeId()).isEqualTo(parent1);
        assertThat(source.children()).singleElement().satisfies(child -> {
          assertThat(child.materialNo()).isEqualTo(key + "-C");
          assertThat(child.quantity()).isEqualByComparingTo("0.5");
        });
      });
    });
    var child = hierarchy.selectById(child1); child.setEffectiveTo(LocalDate.of(2026, 8, 31)); hierarchy.updateById(child);
    var alternate = service.references(productId, code, WANG).components().getFirst().sources();
    assertThat(alternate).singleElement().satisfies(source -> assertThat(source.evidence().parentNodeId()).isEqualTo(parent2));
    assertThat(service.save(productId, reference(alternate.getFirst(), "2"), WANG).issues()).isEmpty();
  }

  @Test void finishedProductCodeAndSharedExactModelSelectOneProductsPackaging() {
    String model = key + "-SHARED";
    jdbc.update("UPDATE lp_material_master_raw SET material_model=? WHERE material_code IN (?,?)",
        model, key + "-T1", key + "-T2");
    for (var query : List.of(key + "-T2", (key + "-T2").toLowerCase(java.util.Locale.ROOT), model)) {
      var row = service.references(productId, query, WANG).components().getFirst();
      assertThat(row.materialNo()).isEqualTo(key + "-P");
      assertThat(row.sources()).singleElement().satisfies(source -> {
        assertThat(source.evidence().parentNodeId()).isEqualTo(query.equals(model) ? parent1 : parent2);
        assertThat(source.children()).singleElement().satisfies(child -> assertThat(child.materialNo()).isEqualTo(key + "-C"));
      });
    }
    var child = hierarchy.selectById(child1);
    child.setEffectiveTo(LocalDate.of(2026, 8, 31)); hierarchy.updateById(child);
    assertThat(service.references(productId, model, WANG).components().getFirst().sources()).singleElement()
        .satisfies(source -> assertThat(source.evidence().parentNodeId()).isEqualTo(parent2));
    assertThat(service.references(productId, key + "-T1", WANG).components()).isEmpty();
  }

  @Test void exactFinishedProductWithoutPackagingCannotBorrowAPartialModelMatch() {
    String model = key + "-ABC";
    material("EMPTY", "待补成品", "成品", "只");
    jdbc.update("UPDATE lp_material_master_raw SET material_model=?, main_category_code='1001' WHERE material_code=?",
        model, key + "-EMPTY");
    jdbc.update("UPDATE lp_material_master_raw SET material_model=? WHERE material_code=?", model + "-B", key + "-T2");
    assertThat(service.references(productId, model, WANG).components()).isEmpty();
    assertThat(service.references(productId, model + "-B", WANG).components()).hasSize(1);
    jdbc.update("UPDATE lp_material_master_raw SET material_model=? WHERE material_code=?", key + "-EMPTY", key + "-T2");
    assertThat(service.references(productId, key + "-EMPTY", WANG).components()).isEmpty();
  }

  @Test void realBomGroupsComponentButPreservesEachProductQuantityAndIgnoresExpiredOrOtherOrganization() {
    var components = service.references(productId, key, WANG).components();
    assertThat(components).hasSize(1);
    assertThat(components.getFirst().sources()).hasSize(2).extracting(s -> s.evidence().parentQuantity())
        .usingComparatorForType(BigDecimal::compareTo, BigDecimal.class).containsExactly(new BigDecimal("1"), new BigDecimal("2"));
    assertThat(service.references(productId, key + "-T2", WANG).components().getFirst().sources()).hasSize(1);
    assertThat(service.references(productId, key + "-SPEC-T2", WANG).components().getFirst().sources()).hasSize(1);
    var children = service.children(productId, key + "-C", WANG);
    assertThat(children).hasSize(2).allSatisfy(row -> assertThat(row.source().parentMaterialNo()).isEqualTo(key + "-P"));
    assertThat(service.children(productId, key + "-T1", WANG)).isEmpty();
    var parent = hierarchy.selectById(parent2); parent.setEffectiveTo(LocalDate.of(2026, 8, 31)); hierarchy.updateById(parent);
    assertThat(service.references(productId, key, WANG).components().getFirst().sources()).hasSize(1);
    assertThatThrownBy(() -> service.save(productId, reference(components.getFirst().sources().get(1), "2"), WANG)).hasMessageContaining("失效");
    var foreign = hierarchy.selectById(parent1); foreign.setPriceOrgCode("220"); hierarchy.updateById(foreign);
    assertThatThrownBy(() -> service.save(productId, reference(components.getFirst().sources().get(0), "1"), WANG)).hasMessageContaining("不属于本次组织");
  }

  @Test void selfEnteredPackagingFindsAndSavesAnActiveMaterialWithoutAnyBom() {
    material("BOARD", "垫板", "包装材料", "块");
    var code = key + "-BOARD";
    var master = materials.selectByLatestBatchAndCodes(List.of(code), null, "COMMERCIAL").getFirst();
    materials.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.<MaterialMasterRaw>lambdaUpdate()
        .eq(MaterialMasterRaw::getId, master.getId())
        .set(MaterialMasterRaw::getMaterialModel, null)
        .set(MaterialMasterRaw::getDrawingNo, "FDF2A-027901"));
    assertThat(service.children(productId, code, WANG)).isEmpty();
    assertThat(service.materials(productId, " " + code + " ", WANG)).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo(code);
      assertThat(row.name()).isEqualTo("垫板");
      assertThat(row.model()).isEqualTo("FDF2A-027901");
      assertThat(row.unit()).isEqualTo("块");
    });
    assertThatThrownBy(() -> service.materials(productId, code, LI))
        .isInstanceOfSatisfying(TechnicalDataTaskException.class,
            failure -> assertThat(failure.code()).isEqualTo(TechnicalDataTaskErrorCode.FORBIDDEN));
    var input = manual("前端传入型号", "150");
    var item = input.getItems().getFirst();
    item.setComponentMaterialNo(code);
    item.setQuantity(new BigDecimal("3"));
    item.setUnit("块");
    var saved = service.save(productId, input, WANG);
    assertThat(saved.packaging().source()).isNull();
    assertThat(saved.issues()).isEmpty();
    var reopened = service.get(productId, null, WANG).items().getFirst();
    assertThat(reopened.componentMaterialNo()).isEqualTo(code);
    assertThat(reopened.componentModel()).isEqualTo("FDF2A-027901");
    assertThat(reopened.componentName()).isEqualTo("垫板");
    assertThat(reopened.quantityPerProduct()).isEqualByComparingTo("0.02");
    assertThat(reopened.evidence().kind()).isEqualTo("MATERIAL_MASTER");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.draftVersionId()).orElseThrow())).isEmpty();

    materials.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.<MaterialMasterRaw>lambdaUpdate()
        .eq(MaterialMasterRaw::getId, master.getId())
        .set(MaterialMasterRaw::getOrganizationCode, "PLATE"));
    assertThat(service.materials(productId, code, WANG)).singleElement()
        .satisfies(row -> assertThat(row.name()).isEqualTo("垫板"));
    input.setExpectedVersion(saved.expectedVersion());
    assertThat(service.save(productId, input, WANG).items().getFirst().componentMaterialNo()).isEqualTo(code);
    material("BOARD", "本组织垫板", "包装材料", "块");
    assertThat(service.materials(productId, code, WANG)).singleElement()
        .satisfies(row -> assertThat(row.name()).isEqualTo("本组织垫板"));
    materials.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.<MaterialMasterRaw>lambdaUpdate()
        .eq(MaterialMasterRaw::getMaterialCode, code)
        .set(MaterialMasterRaw::getActiveFlag, 0));
    assertThat(service.materials(productId, code, WANG)).isEmpty();
  }

  @Test void samePackageOwnBomGroupsDespiteDifferentFinishedProductVersions() {
    var parent = hierarchy.selectById(parent2);
    parent.setBomVersion("F004"); hierarchy.updateById(parent);
    var components = service.references(productId, key, WANG).components();
    assertThat(components).hasSize(1);
    assertThat(components.getFirst().sources()).hasSize(2)
        .extracting(row -> row.evidence().bomVersion()).containsExactly("V1", "F004");
    // The source chosen for saving still identifies its actual finished-product BOM.
    var source = components.getFirst().sources().get(1);
    assertThat(service.save(productId, reference(source, "2"), WANG).issues()).isEmpty();
    assertThat(hierarchy.selectById(parent2).getBomVersion()).isEqualTo("F004");
  }

  @Test void differentPackageOwnVersionsOrQuantitiesRemainSeparateChoices() {
    var child = hierarchy.selectById(child2);
    child.setBomVersion("PACKAGE-V2"); hierarchy.updateById(child);
    assertThat(service.references(productId, key, WANG).components()).hasSize(2);
    child.setBomVersion("V1"); child.setQtyPerParent(new BigDecimal("0.75")); hierarchy.updateById(child);
    assertThat(service.references(productId, key, WANG).components()).hasSize(2);
  }

  @Test void referenceOnlyUsesNodesInsideEffectiveRangeIncludingBoundaries() {
    var child = hierarchy.selectById(child2);
    child.setEffectiveFrom(LocalDate.of(2026, 9, 2)); hierarchy.updateById(child);
    assertThat(service.references(productId, key, WANG).components().getFirst().sources())
        .extracting(row -> row.evidence().parentNodeId()).containsExactly(parent1);
    child.setEffectiveFrom(LocalDate.of(2026, 9, 1)); child.setEffectiveTo(LocalDate.of(2026, 9, 1)); hierarchy.updateById(child);
    assertThat(service.references(productId, key, WANG).components().getFirst().sources()).hasSize(2);
    child.setEffectiveFrom(LocalDate.of(2026, 8, 1)); child.setEffectiveTo(LocalDate.of(2026, 8, 31)); hierarchy.updateById(child);
    assertThat(service.references(productId, key, WANG).components().getFirst().sources())
        .extracting(row -> row.evidence().parentNodeId()).containsExactly(parent1);
  }

  @Test void legacyU9WithoutBusinessUnitUsesItsExplicitPriceOrganization() {
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET business_unit_type=NULL WHERE top_product_code=?", key + "-T2");
    var source = service.references(productId, key + "-T2", WANG).components().getFirst().sources().getFirst();
    assertThat(source.evidence().parentQuantity()).isEqualByComparingTo("2");
    assertThat(service.save(productId, reference(source, "2"), WANG).issues()).isEmpty();
    assertThat(service.children(productId, key + "-C", WANG)).hasSize(2);
    hierarchy.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.<BomRawHierarchy>lambdaUpdate()
        .eq(BomRawHierarchy::getTopProductCode, key + "-T2").set(BomRawHierarchy::getBusinessUnitType, "PLATE"));
    assertThat(service.references(productId, key + "-T2", WANG).components()).isEmpty();
    assertThatThrownBy(() -> sources.require(repository.findTask(taskId).orElseThrow(),
        repository.findProduct(productId).orElseThrow(), parent2, source.evidence().fingerprint()))
        .hasMessageContaining("不属于本次组织");
  }

  @Test void referenceKeepsThePackageBomBaseFor150Products() {
    var parent = hierarchy.selectById(parent1);
    parent.setEffectiveTo(LocalDate.of(9999, 12, 31)); hierarchy.updateById(parent);
    jdbc.update("""
        INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,
          parent_material_no,child_material_no,bom_purpose,bom_version,child_seq,
          qty_per_parent,parent_base_qty,effective_from,effective_to)
        VALUES(?,'EXCEL',NOW(),'210',?,?,'主制造','V1',1,1,150,'2026-09-01','9999-12-31')
        """, key, key + "-T1", key + "-P");
    var child = hierarchy.selectById(child1);
    child.setQtyPerParent(new BigDecimal("150")); child.setQtyPerTop(new BigDecimal("150")); hierarchy.updateById(child);
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var tree = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(source.evidence());
    assertThat(tree.path("parentBaseQuantity").decimalValue()).isEqualByComparingTo("150");
    var saved = service.save(productId, reference(source, "1"), WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.packaging().parentQuantity()).isNull();
    assertThat(saved.packaging().quantityBasis()).isEqualTo("PACKAGE_PARENT");
    assertThat(saved.packaging().parentBaseQuantity()).isEqualByComparingTo("150");
    assertThat(saved.items().getFirst().quantity()).isEqualByComparingTo("150");
    assertThat(saved.items().getFirst().quantityPerProduct()).isEqualByComparingTo("1");
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    var reopened = service.get(productId, frozen.getId(), WANG);
    assertThat(reopened.packaging().parentBaseQuantity()).isEqualByComparingTo("150");
    assertThat(reopened.items().getFirst().quantityPerProduct()).isEqualByComparingTo("1");
    jdbc.update("UPDATE lp_bom_u9_source SET parent_base_qty=100 WHERE import_batch_id=?", key);
    assertThat(service.get(productId, frozen.getId(), WANG).items().getFirst().quantityPerProduct()).isEqualByComparingTo("1");
    assertThatThrownBy(() -> sources.require(repository.findTask(taskId).orElseThrow(),
        repository.findProduct(productId).orElseThrow(), parent1, source.evidence().fingerprint())).hasMessageContaining("已变化");
    assertThatThrownBy(() -> sources.requireSaved(repository.findTask(taskId).orElseThrow(),
        repository.findProduct(productId).orElseThrow(), source.evidence())).hasMessageContaining("已变化");
  }

  @Test void directAmountReplacesDraftRowsAndFreezesWithoutPackagingMaterials() {
    var detail = service.save(productId, manual("BOX-MODEL", "150"), WANG);
    var input = new TechnicalDataPackageSaveRequest();
    input.setExpectedVersion(detail.expectedVersion());
    input.setEntryMode(TechnicalDataPackageRules.DIRECT_AMOUNT);
    input.setItems(List.of());
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("请填写");
    input.setDirectAmount(new BigDecimal("-0.1"));
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("不能小于 0");
    input.setDirectAmount(new BigDecimal("0.0000001"));
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("6 位小数");
    input.setDirectAmount(BigDecimal.ZERO);
    input.setParentBaseQuantity(BigDecimal.ONE);
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("只需填写包装费用");
    assertThat(service.get(productId, null, WANG).items()).hasSize(1);
    input.setParentBaseQuantity(null);
    var zero = service.save(productId, input, WANG);
    assertThat(zero.packaging().directAmount()).isEqualByComparingTo("0");
    assertThat(zero.draftVersionId()).isEqualTo(detail.draftVersionId());
    assertThat(zero.items()).isEmpty();
    input.setExpectedVersion(zero.expectedVersion());
    input.setDirectAmount(new BigDecimal("2.375"));
    var saved = service.save(productId, input, WANG);
    assertThat(saved.moduleStatus()).isEqualTo("READY");
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    var reopened = service.get(productId, frozen.getId(), WANG);
    assertThat(reopened.packaging().directAmount()).isEqualByComparingTo("2.375");
    assertThat(reopened.editable()).isFalse();
    assertThat(effectiveInputs.packageMaterials(reopened.packaging(), List.of(), frozen.getId())).isEmpty();
  }

  @Test void baseAndChildAreSavedSeparatelyAndSubmittedSnapshotSurvivesBaseOnlyReturn() throws Exception {
    var source = service.references(productId, key + "-T2", WANG).components().getFirst().sources().getFirst();
    var saved = service.save(productId, reference(source, "2"), WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.items().getFirst().quantity()).isEqualByComparingTo("0.5");
    assertThat(saved.items().getFirst().quantityPerProduct()).isEqualByComparingTo("0.25");
    var persisted = repository.findPackageItems(saved.draftVersionId()).getFirst();
    assertThat(persisted.getStandardQuantity()).isEqualByComparingTo("0.5");
    assertThat(persisted.getPriceBasisType()).isNull(); assertThat(persisted.getReferenceUnitPrice()).isNull(); assertThat(persisted.getAmount()).isNull();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    var person = recipient();
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, saved.expectedVersion(), 101L);
    String firstContent = content(first);
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, first.getId(), 101L);
    var changed = reference(source, "4"); changed.setExpectedVersion(service.get(productId, null, WANG).expectedVersion());
    var resaved = service.save(productId, changed, WANG);
    assertThat(resaved.packaging().sourceParentQuantity()).isEqualByComparingTo("2");
    assertThat(resaved.items().getFirst().quantityPerProduct()).isEqualByComparingTo("0.125");
    var second = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, resaved.expectedVersion(), 101L);
    assertThat(content(repository.findVersion(first.getId()).orElseThrow())).isEqualTo(firstContent);
    var diff = new com.fasterxml.jackson.databind.ObjectMapper().readTree(summaries.summarize(content(second), firstContent));
    var changes = diff.get(0).get("changes"); assertThat(changes.size()).isOne();
    assertThat(changes.get(0).get("field").asText()).isEqualTo("packaging.parentBaseQuantity");
    assertThat(hierarchy.selectById(parent2).getQtyPerTop()).isEqualByComparingTo("2");
  }

  @Test void emptyBaseRemainsDraftAndManualModelGeneratesSkuWithoutInventingPriceOrReference() {
    var input = manual("BOX-MODEL", null);
    var draft = service.save(productId, input, WANG);
    assertThat(draft.moduleStatus()).isEqualTo("EDITING"); assertThat(draft.packaging().parentBaseQuantity()).isNull();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    assertThatThrownBy(() -> versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), draft.expectedVersion(), 101L)).hasMessageContaining("校验");
    var zero = manual("BOX-MODEL", "0"); zero.setExpectedVersion(draft.expectedVersion());
    assertThatThrownBy(() -> service.save(productId, zero, WANG)).hasMessageContaining("母件底数必须大于 0");
    var complete = manual("BOX-CHANGED", "2"); complete.setExpectedVersion(draft.expectedVersion());
    var saved = service.save(productId, complete, WANG);
    assertThat(saved.items().getFirst().componentMaterialNo()).isEqualTo("BOX-CHANGED");
    assertThat(saved.items().getFirst().componentModel()).isEqualTo("BOX-CHANGED");
    assertThat(saved.items().getFirst().quantity()).isEqualByComparingTo("0.5");
    assertThat(saved.items().getFirst().quantityPerProduct()).isEqualByComparingTo("0.25");
    assertThat(saved.packaging().source()).isNull(); assertThat(saved.issues()).isEmpty();
  }

  @Test void missingOrInvalidBaseCannotBecomeReadyAndEditingBaseRecalculatesQuantity() {
    var input = manual("BOX-BASE", "1"); input.setParentBaseQuantity(null);
    var saved = service.save(productId, input, WANG);
    assertThat(saved.moduleStatus()).isEqualTo("EDITING");
    assertThat(saved.issues()).anyMatch(value -> value.contains("母件底数"));
    assertThat(saved.items().getFirst().quantityPerProduct()).isNull();
    for (String invalid : List.of("0", "-1")) {
      input.setExpectedVersion(saved.expectedVersion()); input.setParentBaseQuantity(new BigDecimal(invalid));
      assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("母件底数必须大于 0");
    }
    input.setParentBaseQuantity(new BigDecimal("6"));
    input.getItems().getFirst().setQuantity(new BigDecimal("2"));
    var complete = service.save(productId, input, WANG);
    assertThat(complete.issues()).isEmpty();
    assertThat(complete.items().getFirst().quantityPerProduct()).isEqualByComparingTo("0.33333333");
    assertThat(repository.findPackageItems(complete.draftVersionId()).getFirst().getQuantity()).isEqualByComparingTo("2");
  }

  private void quoteForPackagePricing() {
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type) VALUES(?,'COMMERCIAL')", key);
    long itemId = repository.findProduct(productId).orElseThrow().getOaFormItemId();
    jdbc.update("""
        INSERT INTO oa_form_item(id,oa_form_id,material_no,product_name,business_unit_type)
        SELECT ?,id,?,'包装试算','COMMERCIAL' FROM oa_form WHERE oa_no=?
        """, itemId, key, key);
  }

  @Test void uploadCannotReplaceAnAvailableSystemPriceEvenWhenAnOlderWindowSendsIt() {
    quoteForPackagePricing();
    var input = manual(key + "-BOX", "10");
    input.setEntryMode("UPLOAD");
    var child = input.getItems().getFirst();
    child.setConfirmedUnitPrice(new BigDecimal("12"));
    var saved = service.save(productId, input, WANG);
    input.setExpectedVersion(saved.expectedVersion());
    jdbc.update("""
        INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,
          supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at)
        VALUES('210',?,'纸箱','张',10,0,'TEST','2026-01-01','2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())
        """, key + "-BOX");
    child.setConfirmedUnitPrice(new BigDecimal("13"));
    assertThatThrownBy(() -> service.save(productId, input, WANG))
        .isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("系统价").hasMessageContaining(key + "-BOX");
    var original = service.get(productId, null, WANG);
    assertThat(original.expectedVersion()).isEqualTo(saved.expectedVersion());
    assertThat(original.items().getFirst().evidence().confirmedUnitPrice()).isEqualByComparingTo("12");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.draftVersionId()).orElseThrow())).anyMatch(s -> s.contains("系统价"));
    child.setConfirmedUnitPrice(null);
    child.setQuantity(new BigDecimal("3"));
    var corrected = service.save(productId, input, WANG).items().getFirst();
    assertThat(corrected.quantityPerProduct()).isEqualByComparingTo("0.3");
    assertThat(corrected.evidence().confirmedUnitPrice()).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",
        Integer.class, key + "-BOX")).isZero();
  }

  @Test void returnedPackagingAndPriceUseTheLastSavedUploadWithoutWritingThePriorSubmission() {
    quoteForPackagePricing();
    String code = key + "-BOX";
    var input = manual(code, "10");
    input.setEntryMode("UPLOAD");
    var saved = service.save(productId, input, WANG);
    var previous = new TechnicalDataSupplementContent.PriceItem(key, code, "210", "张", "CNY", "FIXED",
        new BigDecimal("1.2974"), null, null, "原价格项", null, null, null);
    var original = codec.pricesJson(new TechnicalDataSupplementContent.Prices(List.of(previous)));
    jdbc.update("UPDATE lp_quote_tech_data_version SET price_items_json=? WHERE id=?", original, saved.draftVersionId());
    jdbc.update("""
        INSERT INTO lp_quote_tech_data_version(product_id,version_no,version_status,content_schema_version,price_items_json,
          content_fingerprint,reference_snapshot_json,source_facts_json)
        VALUES(?,2,'RETURNED',2,?,REPEAT('a',64),'{}','{}')
        """, productId, original);
    long submitted = jdbc.queryForObject("SELECT id FROM lp_quote_tech_data_version WHERE product_id=? AND version_no=2", Long.class, productId);
    jdbc.update("UPDATE lp_quote_tech_product SET latest_submitted_version_id=? WHERE id=?", submitted, productId);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1,source_availability='MISSING',module_status='READY',current_version_id=?
        WHERE product_id=? AND module_type='PRICE'
        """, saved.draftVersionId(), productId);
    jdbc.update("""
        INSERT INTO lp_quote_tech_price_claim(material_code,owner_module_id,organization_code,business_unit_type,price_unit,currency)
        SELECT ?,id,'210','COMMERCIAL','张','CNY' FROM lp_quote_tech_module WHERE product_id=? AND module_type='PRICE'
        """, code, productId);
    // 同一测试事务内用 JDBC 模拟退回和改派，清除前一次保存的 MyBatis 查询缓存。
    sqlSession.clearCache();
    input.setExpectedVersion(saved.expectedVersion());
    for (String next : List.of("3.25", "2.9212")) {
      input.getItems().getFirst().setUploadedUnitPrice(new BigDecimal(next));
      var changed = service.save(productId, input, WANG);
      input.setExpectedVersion(changed.expectedVersion());
      var current = repository.findVersion(saved.draftVersionId()).orElseThrow();
      assertThat(TechnicalDataSavedModuleInput.matches(input, current, repository, codec)).isTrue();
      assertThat(codec.prices(current).items().getFirst().unitPrice()).isEqualByComparingTo(next);
      assertThat(service.get(productId, null, WANG).items().getFirst().uploadedUnitPrice()).isEqualByComparingTo(next);
    }
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=102 WHERE product_id=? AND module_type='PRICE'", productId);
    sqlSession.clearCache();
    input.getItems().getFirst().setUploadedUnitPrice(new BigDecimal("4"));
    service.save(productId, input, WANG);
    var unchanged = repository.findVersion(saved.draftVersionId()).orElseThrow();
    assertThat(codec.prices(unchanged).items().getFirst().unitPrice()).isEqualByComparingTo("2.9212");
    assertThat(codec.prices(repository.findVersion(submitted).orElseThrow()).items().getFirst().unitPrice()).isEqualByComparingTo("1.2974");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, code)).isZero();
  }

  @Test void reuploadedPublicPriceIsSavedForPreviewOnlyAndCanBeReplacedOrCleared() throws Exception {
    quoteForPackagePricing();
    var input = manual(key + "-BOX", "10");
    input.setEntryMode("UPLOAD");
    var child = input.getItems().getFirst();
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    jdbc.update("""
        INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,
          supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at)
        VALUES('210',?,'纸箱','张',1.2974,0,'TEST','2026-01-01','2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())
        """, key + "-BOX");
    for (var price : List.of("2.9212", "3.25", "null")) {
      json.readerForUpdating(child).readValue("{\"uploadedUnitPrice\":" + price + "}");
      var saved = service.save(productId, input, WANG);
      input.setExpectedVersion(saved.expectedVersion());
      var row = service.get(productId, null, WANG).items().getFirst();
      var value = json.valueToTree(row).path("uploadedUnitPrice");
      if ("null".equals(price)) assertThat(value.isMissingNode() || value.isNull()).isTrue();
      else assertThat(new BigDecimal(value.asText())).isEqualByComparingTo(price);
      assertThat(row.evidence().confirmedUnitPrice()).isNull();
      var stored = repository.findPackageItems(saved.draftVersionId()).getFirst();
      assertThat(stored.getSourceSnapshotJson()).doesNotContain("confirmedUnitPrice");
      assertThat(stored.getAmount()).isNull();
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",
        Integer.class, key + "-BOX")).isZero();
  }

  @Test void uploadedPriceSurvivesReopenAndCanBeClearedWithoutChangingTheChildOrTheBase() {
    quoteForPackagePricing();
    var input = manual("BOX-MODEL", "10");
    input.setEntryMode("UPLOAD");
    var child = input.getItems().getFirst();
    child.setConfirmedUnitPrice(new BigDecimal("12.01234567"));
    var saved = service.save(productId, input, WANG);
    var reopened = service.get(productId, null, WANG);
    assertThat(reopened.items().getFirst().evidence().confirmedUnitPrice()).isEqualByComparingTo("12.01234567");
    assertThat(reopened.items().getFirst().quantity()).isEqualByComparingTo("0.5");
    assertThat(reopened.packaging().parentBaseQuantity()).isEqualByComparingTo("10");
    input.setExpectedVersion(saved.expectedVersion());
    child.setConfirmedUnitPrice(null);
    service.save(productId, input, WANG);
    assertThat(service.get(productId, null, WANG).items().getFirst().evidence().confirmedUnitPrice()).isNull();
    assertThat(repository.findPackageItems(saved.draftVersionId()).getFirst().getSourceSnapshotJson())
        .doesNotContain("confirmedUnitPrice");
  }

  @Test void onlyAnUploadCanCarryAValidExplicitPrice() {
    var input = manual("BOX-MODEL", "10");
    var child = input.getItems().getFirst();
    child.setConfirmedUnitPrice(BigDecimal.TEN);
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("仅上传包装表");
    input.setEntryMode("UPLOAD");
    for (var invalid : List.of("0", "-1", "0.123456789", "1000000000000")) {
      child.setConfirmedUnitPrice(new BigDecimal(invalid));
      assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("包装子件单价");
    }
  }

  @Test void slashAndExplicitDrawingReopenAsTheSameBoxWithItsSubmittedUnitPrice() {
    quoteForPackagePricing();
    String drawing = key + "-02-109";
    var input = manual(drawing, "1");
    input.setEntryMode("UPLOAD");
    var box = input.getItems().getFirst();
    box.setConfirmedUnitPrice(new BigDecimal("2.933"));
    for (String code : List.of(" / ", "／", drawing)) {
      box.setComponentMaterialNo(code);
      var saved = service.save(productId, input, WANG);
      assertThat(saved.issues()).isEmpty();
      input.setExpectedVersion(saved.expectedVersion());
      var reopened = service.get(productId, null, WANG).items();
      assertThat(reopened).hasSize(1);
      var row = reopened.getFirst();
      assertThat(row.componentMaterialNo()).isEqualTo(drawing);
      assertThat(row.componentModel()).isEqualTo(drawing);
      assertThat(row.evidence().confirmedUnitPrice()).isEqualByComparingTo("2.933");
      assertThat(row.quantity()).isEqualByComparingTo("0.5");
    }
    box.setComponentMaterialNo("/");
    box.setComponentModel(" ");
    assertThatThrownBy(() -> service.save(productId, input, WANG)).hasMessageContaining("图号");
    assertThat(service.get(productId, null, WANG).items().getFirst().componentMaterialNo()).isEqualTo(drawing);
  }

  @Test void uploadedCodeTakesPrecedenceOverItsModelWithNoMaster() {
    var input = manual("BZ-DRAWING", "10");
    input.setEntryMode("UPLOAD");
    String code = key + "-UNCATALOGUED";
    input.getItems().getFirst().setComponentMaterialNo(code);
    var saved = service.save(productId, input, WANG);
    assertThat(saved.issues()).isEmpty();
    var item = service.get(productId, null, WANG).items().getFirst();
    assertThat(item.componentMaterialNo()).isEqualTo(code);
    assertThat(item.componentModel()).isEqualTo("BZ-DRAWING");
    assertThat(item.unit()).isEqualTo("张");
    var lines = repository.findPackageItems(saved.draftVersionId());
    assertThat(TechnicalDataPackageRules.declaredCode(lines.getFirst(), codec.packageEvidence(lines.getFirst()))).isTrue();
  }

  @Test void manualSpecificationsKeepSeparateRowsAndTheirActualPriceIdentityAfterReopen() {
    var first = manual(key + "-BOX", "150");
    first.getItems().getFirst().setComponentSpec("100x200");
    var second = manual(key + "-BOX", "150").getItems().getFirst();
    second.setComponentSpec("200x300"); second.setQuantity(new BigDecimal("3"));
    first.setItems(List.of(first.getItems().getFirst(), second));
    var saved = service.save(productId, first, WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(service.get(productId, null, WANG).items()).extracting(TechnicalDataPackageResponse.Item::componentSpec)
        .containsExactly("100x200", "200x300");
    var inputs = effectiveInputs.packageMaterials(saved.packaging(), repository.findPackageItems(saved.draftVersionId()), saved.draftVersionId());
    assertThat(inputs).extracting(com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.MaterialLine::specification)
        .containsExactly("100x200", "200x300");
    assertThat(inputs).allSatisfy(row -> { assertThat(row.materialNo()).isEqualTo(key + "-BOX"); assertThat(row.manualIdentity()).isFalse(); assertThat(row.unit()).isEqualTo("张"); });
    assertThat(inputs.get(1).quantityPerProduct()).isEqualByComparingTo("0.02");
    second.setComponentSpec("100x200");first.setExpectedVersion(saved.expectedVersion());
    assertThatThrownBy(() -> service.save(productId, first, WANG)).hasMessageContaining("重复选择同一子件来源");
    assertThat(service.get(productId, null, WANG).items()).hasSize(2);
  }

  @Test void returnedPackageKeepsItsQuantitiesWhenBomRebuildReusesTheOldNodeIds() {
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var saved = service.save(productId, reference(source, "150"), WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    String frozenContent = content(frozen);
    versions.restore(repository.lockProduct(productId).orElseThrow(), recipient(), frozen.getId(), 101L);
    rebuildReferenceSource();

    var reopened = service.get(productId, null, WANG);
    var draft = repository.findVersion(reopened.draftVersionId()).orElseThrow();
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(), draft))
        .as("unchanged returned packaging remains valid after a source-node rebuild").isEmpty();
    var unchanged = reference(source, "150"); unchanged.setExpectedVersion(reopened.expectedVersion());
    var resaved = service.save(productId, unchanged, WANG);
    assertThat(resaved.issues()).isEmpty();
    assertThat(resaved.packaging().parentBaseQuantity()).isEqualByComparingTo(saved.packaging().parentBaseQuantity());
    assertThat(resaved.items().getFirst().quantity()).isEqualByComparingTo(saved.items().getFirst().quantity());
    assertThat(resaved.items().getFirst().quantityPerProduct()).isEqualByComparingTo(saved.items().getFirst().quantityPerProduct());
    assertThat(resaved.packaging().source().parentNodeId()).isEqualTo(source.evidence().parentNodeId());
    assertThat(resaved.items().getFirst().evidence().sourceNodeId()).isEqualTo(source.children().getFirst().sourceNodeId());
    assertThat(resaved.items().getFirst().evidence().parentNodeId()).isEqualTo(resaved.packaging().source().parentNodeId());
    assertThat(content(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(frozenContent);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    assertThat(versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), resaved.expectedVersion(), 101L)).isNotNull();
  }

  @Test void rebuiltReferenceStillRejectsAnActualPackageQuantityChange() {
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var saved = service.save(productId, reference(source, "150"), WANG);
    rebuildReferenceSource();
    var current = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var child = hierarchy.selectById(current.children().getFirst().sourceNodeId());
    child.setQtyPerParent(new BigDecimal("0.75")); hierarchy.updateById(child);
    var unchanged = reference(source, "150"); unchanged.setExpectedVersion(saved.expectedVersion());
    assertThatThrownBy(() -> service.save(productId, unchanged, WANG)).hasMessageContaining("已变化");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.draftVersionId()).orElseThrow())).anyMatch(issue -> issue.contains("已变化"));
    assertThat(service.get(productId, null, WANG).items().getFirst().quantity()).isEqualByComparingTo("0.5");
  }

  @Test void singleChildFromBomKeepsLastSavedQuantityAfterSourceRebuild() {
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var original = source.children().getFirst();
    var request = manual("", "150");
    var item = request.getItems().getFirst();
    item.setSourceParentNodeId(source.evidence().parentNodeId());
    item.setSourceNodeId(original.sourceNodeId());
    item.setSourceFingerprint(source.evidence().fingerprint());
    item.setQuantity(new BigDecimal("3"));
    item.setUnit(original.unit());
    var saved = service.save(productId, request, WANG);
    rebuildReferenceSource();

    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), recipient(), saved.expectedVersion(), 101L);
    assertThat(repository.findPackageItems(frozen.getId()).getFirst().getQuantity()).isEqualByComparingTo("3");
  }

  @Test void rebuiltReferenceCannotAcceptAnUnrelatedChildOrForgedFingerprint() {
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var saved = service.save(productId, reference(source, "150"), WANG);
    rebuildReferenceSource();
    var forgedChild = reference(source, "150"); forgedChild.setExpectedVersion(saved.expectedVersion());
    forgedChild.getItems().getFirst().setSourceNodeId(child2);
    assertThatThrownBy(() -> service.save(productId, forgedChild, WANG)).hasMessageContaining("已变化");
    var forgedFingerprint = reference(source, "150"); forgedFingerprint.setExpectedVersion(saved.expectedVersion());
    forgedFingerprint.setReferenceFingerprint("f".repeat(64));
    assertThatThrownBy(() -> service.save(productId, forgedFingerprint, WANG)).hasMessageContaining("失效");
    var actual = service.get(productId, null, WANG);
    assertThat(actual.expectedVersion()).isEqualTo(saved.expectedVersion());
    assertThat(actual.packaging().source()).isEqualTo(saved.packaging().source());
  }

  @Test void savedReferenceCanStillAddChildrenAfterAnIncompleteDraft() {
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    var empty = reference(source, "150"); empty.setItems(List.of());
    var draft = service.save(productId, empty, WANG);
    var complete = reference(source, "150"); complete.setExpectedVersion(draft.expectedVersion());
    assertThat(service.save(productId, complete, WANG).issues()).isEmpty();
  }

  /** An owned fixture simulates a U9 rebuild; no formal database is touched. */
  protected void rebuildReferenceSource() {
    var parent = hierarchy.selectById(parent1);
    var child = hierarchy.selectById(child1);
    var oldParent = new BomRawHierarchy();
    org.springframework.beans.BeanUtils.copyProperties(parent, oldParent);
    oldParent.setTopProductCode(key + "-T2"); oldParent.setMaterialCode(key + "-C");
    oldParent.setParentCode(key + "-T2"); oldParent.setPath("/" + key + "-T2/REUSED/");
    hierarchy.updateById(oldParent);
    hierarchy.deleteById(child1);
    parent.setId(null); parent.setBuildBatchId(key + "-REBUILT"); hierarchy.insert(parent);
    child.setId(null); child.setBuildBatchId(key + "-REBUILT"); hierarchy.insert(child);
  }

  @Test void sourcesAndPermissionsAreCheckedAgainAtSaveAndSubmission() {
    var source = service.references(productId, key + "-T1", WANG).components().getFirst().sources().getFirst();
    assertThat(service.get(productId, null, LI).editable()).isFalse();
    assertThatThrownBy(() -> service.save(productId, reference(source, "1"), LI)).hasMessageContaining("未分派给本人");
    var forged = reference(source, "1"); forged.getItems().getFirst().addUnknownField("priceBasisType", "PENDING_INQUIRY");
    assertThatThrownBy(() -> service.save(productId, forged, WANG)).hasMessageContaining("未知字段");
    assertThatThrownBy(() -> service.save(productId, reference(source, "1"), ADMIN)).hasMessageContaining("未分派");
    var saved = service.save(productId, reference(source, "1"), WANG);
    assertThat(repository.findVersion(saved.draftVersionId()).orElseThrow().getUpdatedBy()).isEqualTo(101L);
    assertThat(repository.lockModules(productId).stream().filter(m -> "PACKAGE".equals(m.getModuleType())).findFirst().orElseThrow().getAssigneeUserId()).isEqualTo(101L);
    var child = hierarchy.selectById(child1); child.setQtyPerParent(new BigDecimal("0.75")); hierarchy.updateById(child);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    var stale = reference(source, "1"); stale.setExpectedVersion(saved.expectedVersion());
    assertThatThrownBy(() -> service.save(productId, stale, WANG)).hasMessageContaining("已变化");
    assertThat(service.get(productId, null, WANG).items().getFirst().quantity()).isEqualByComparingTo("0.5");
  }

  private TechnicalDataPackageSaveRequest reference(Source source, String base) {
    var input = new TechnicalDataPackageSaveRequest(); input.setExpectedVersion(0); input.setEntryMode("REFERENCE");
    input.setParentBaseQuantity(source.evidence().parentBaseQuantity() == null ? new BigDecimal(base) : source.evidence().parentBaseQuantity()); input.setReferenceParentNodeId(source.evidence().parentNodeId()); input.setReferenceFingerprint(source.evidence().fingerprint());
    var child = source.children().getFirst(); var row = new TechnicalDataPackageItemRequest(); row.setSourceParentNodeId(source.evidence().parentNodeId());
    row.setSourceNodeId(child.sourceNodeId()); row.setSourceFingerprint(source.evidence().fingerprint()); row.setQuantity(child.quantity()); input.setItems(List.of(row)); return input;
  }
  private TechnicalDataPackageSaveRequest manual(String model, String base) {
    var input = new TechnicalDataPackageSaveRequest(); input.setExpectedVersion(0); input.setEntryMode("MANUAL"); input.setParentBaseQuantity(base == null ? null : new BigDecimal(base));
    var row = new TechnicalDataPackageItemRequest(); row.setComponentModel(model); row.setComponentName("新纸箱"); row.setQuantity(new BigDecimal("0.5")); row.setUnit("张"); input.setItems(List.of(row)); return input;
  }
private Recipient recipient() { return new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("PACKAGE"), 1L, "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null); }
  private String content(QuoteTechDataVersion version) { return codec.versionContentJson(version, codec.readReferenceSnapshot(version.getReferenceSnapshotJson()), repository.findPackageItems(version.getId()), List.of(), List.of()); }
  private void material(String suffix, String name, String category, String unit) {
    var material = new MaterialMasterRaw(); material.setMaterialCode(key + "-" + suffix); material.setMaterialName(name); material.setMaterialModel(key + "-MODEL-" + suffix);
    material.setMaterialSpec(key + "-SPEC-" + suffix); material.setDrawingNo(key + "-DRAWING-" + suffix); material.setShapeAttr(category.equals("包装组件") ? "虚拟件" : "采购件"); material.setMainCategoryName(category);
    material.setUnit(unit); material.setOrganizationCode("COMMERCIAL"); material.setActiveFlag(1); material.setImportBatchId(key); material.setSourceType("EXCEL"); materials.insert(material);
  }
  private Long node(String top, String parent, String suffix, int level, String path, String quantity, String total) {
    var row = new BomRawHierarchy(); row.setTopProductCode(key + "-" + top); row.setParentCode(key + "-" + parent); row.setMaterialCode(key + "-" + suffix);
    row.setLevel(level); row.setPath(path); row.setSortSeq(1); row.setQtyPerParent(new BigDecimal(quantity)); row.setQtyPerTop(new BigDecimal(total));
    row.setPriceOrgCode("210"); row.setBusinessUnitType("COMMERCIAL"); row.setSourceType("U9"); row.setBomPurpose("主制造"); row.setBomVersion("V1");
    row.setEffectiveFrom(LocalDate.of(2026, 9, 1)); row.setEffectiveTo(LocalDate.of(9999, 12, 31)); row.setBuildBatchId(key); row.setBuiltAt(LocalDateTime.now()); row.setSourceImportBatchId(key); hierarchy.insert(row); return row.getId();
  }
}
