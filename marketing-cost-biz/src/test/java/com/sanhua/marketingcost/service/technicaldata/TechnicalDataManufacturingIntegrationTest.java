package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.MakePartWeightResult;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingBomCorrectionRequest;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingRecipeUsageRequest;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Entry;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataDrawingRecheckRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.MakePartPriceCalculator;
import com.sanhua.marketingcost.service.MakePartWeightService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.*;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.time.LocalDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class TechnicalDataManufacturingIntegrationTest extends com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase {
  private static final TechnicalDataActor WANG = new TechnicalDataActor(101L, "王工", Set.of("technical:data:task:list", "technical:data:task:edit"));
  private static final TechnicalDataActor LI = new TechnicalDataActor(102L, "李工", Set.of("technical:data:task:list", "technical:data:task:edit"));
  private static final TechnicalDataActor ADMIN = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired private TechnicalDataManufacturingApplicationService service;
  @Autowired private QuoteTechnicalDataPersistenceService persistence;
  @Autowired private QuoteTechnicalDataRepository repository;
  @Autowired private TechnicalDataSubmissionValidationService validation;
  @Autowired private TechnicalDataParticipantVersions versions;
  @Autowired private TechnicalDataAdminDirectSave adminDirect;
  @Autowired private TechnicalDataCostingSources costingSources;
  @Autowired private TechnicalDataSharedModuleRepository sharedSources;
  @Autowired private com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService costingSubmissions;
  @Autowired private TechnicalDataVersionContentCodec codec;
  @Autowired private QuoteBomPreparationRecordMapper preparations;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private org.mybatis.spring.SqlSessionTemplate sqlSession;
  @Autowired private com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSourceNodeRepository sourceNodes;
  @Autowired private com.sanhua.marketingcost.mapper.QuoteTechModuleMapper moduleMapper;
  @Autowired private com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort contexts;
  @Autowired private TechnicalDataManufacturingBomSource manufacturingBom;
  @Autowired private com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper drawingVersions;
  @Autowired private com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionService resolution;
  @Autowired private com.sanhua.marketingcost.service.MakePartPricePrepareStrategy monthlyManufacturing;
  @Autowired private com.sanhua.marketingcost.mapper.BomCostingRowMapper costingRows;
  @MockBean private ElectronicDrawingU9SubBomPort u9;
  @MockBean private TechnicalDataPreviewService externalCurrentInspection;
  @Autowired private TechnicalDataActorProvider actors;
  private Long taskId, productId, itemId, sourceId;
  private String key;

  @Autowired private TechnicalDataPriceApplicationService priceEntry;
  @Autowired private TechnicalDataBomPriceCheck bomPriceCheck;
  @Autowired private com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository oaRecipients;

  @Autowired private TechnicalDataManufacturingSourceQuery manufacturingSourceQuery;
  @Autowired private MakePartWeightService partWeights;
  @Autowired private com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomCorrectionService corrections;

  private <T> T httpBoundary(java.util.function.Supplier<T> call) {
    boolean active = org.springframework.test.context.transaction.TestTransaction.isActive();
    if (active) {
      org.springframework.test.context.transaction.TestTransaction.flagForCommit();
      org.springframework.test.context.transaction.TestTransaction.end();
    }
    try { return call.get(); }
    finally { if (active) org.springframework.test.context.transaction.TestTransaction.start(); }
  }

  private TechnicalDataManufacturingResponse saveAndCheck(Long id, TechnicalDataManufacturingSaveRequest input, TechnicalDataActor actor) {
    return httpBoundary(() -> {
      service.save(id, input, actor);
      bomPriceCheck.afterSaved(id, actor);
      return service.read(id, null, actor);
    });
  }

  private TechnicalDataBomPriceCheck.Result checkCommitted(Long id, TechnicalDataActor actor) {
    return httpBoundary(() -> bomPriceCheck.check(id, actor));
  }

  @Test void approvedCompleteTreeKeepsSavedTechnicalInputsWhenCurrentU9CannotBeRead() {
    confirmC();
    saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    var context = contexts.load(itemId, "COMMERCIAL", "210", "2026-09");
    var source = drawingVersions.selectById(context.sourceVersionId());
    assertThat(source.getCompositionFingerprint()).isNotBlank();
    source.setVersionStatus("APPROVED"); drawingVersions.updateById(source);
    var before = jdbc.queryForList("SELECT * FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? ORDER BY id", source.getId());
    var saved = service.read(productId, null, WANG).saved();
    org.mockito.Mockito.reset(u9);
    when(u9.query(any())).thenThrow(new IllegalStateException("current U9 unavailable"));
    var assessment = manufacturingSourceQuery.inspect(context);
    assertThat(assessment.unavailableReason()).isNull();
    assertThat(assessment.hasMissing()).isFalse();
    assertThat(assessment.hasUnresolved()).isFalse();
    assertThat(service.read(productId, null, WANG).saved()).isEqualTo(saved);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? ORDER BY id", source.getId())).isEqualTo(before);
    org.mockito.Mockito.verifyNoInteractions(u9);
  }

  @Test void savingCompleteManufacturingChecksOrdinaryPurchasedBomChildrenBeforeApproval() {
    confirmC();
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", key + "-C");
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    assertThat(saved.bomComposed()).isTrue();
    var result = priceEntry.get(productId, null, WANG);
    assertThat(result.requirements().issues()).isEmpty();
    assertThat(result.requirements().items()).filteredOn(row -> row.requiresEntry())
        .extracting(row -> row.materialNo()).contains(key + "-C").doesNotContain(key, key + "-A", key + "-B");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_costing_workspace WHERE oa_form_item_id=? AND period_month='2026-09' AND current_bom_build_batch_id IS NOT NULL", Integer.class, itemId)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code LIKE ?", Long.class, key + "%")).isZero();
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
    assertThatThrownBy(() -> checkCommitted(productId, LI)).hasMessageContaining("本人正在补录");
  }

  @Test void composedBomWithPublicPricesNeedsNoPriceEntryAndDoesNotAdoptMonthlyPrices() {
    confirmC(); fixedPrice(key + "-RAW", "kg");
    saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    var price = moduleMapper.selectByTaskId(taskId).stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getRequirementReasonCode()).isEqualTo("TECHNICAL_BOM_PRICE_CHECKED");
    assertThat(price.getSourceAvailability()).isEqualTo("AVAILABLE");
    assertThat(price.getRequiredFlag()).isZero();
    assertThat(priceEntry.get(productId, null, WANG).requirements().issues()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code LIKE ?", Long.class, key + "%")).isZero();
  }

  @Test void siblingBomCanSaveItsOwnPriceWhileTheFirstPriceIsStillDraft() throws Exception {
    confirmC();
    saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    completePrice(WANG);
    long original = productId;
    var originalPrice = priceEntry.get(original, null, WANG).content();
    String raw = key + "-RAW";
    createSibling(); fixedPrice(key + "-A", "只");
    var input = request(service.read(productId, null, WANG), true);
    input.getItems().forEach(row -> row.setRawMaterialNo(raw));
    saveAndCheck(productId, input, WANG);
    var checked = priceEntry.get(productId, null, WANG);
    assertThat(checked.requirements().issues()).isEmpty();
    assertThat(checked.requirements().items()).anySatisfy(row -> {
      assertThat(row.materialNo()).isEqualTo(raw); assertThat(row.status()).isEqualTo("MISSING");
    });
    completePrice(WANG);
    var sibling = priceEntry.get(productId, null, WANG);
    assertThat(sibling.moduleStatus()).isEqualTo("READY");
    assertThat(sibling.issues()).isEmpty();
    assertThat(sibling.content().items()).anyMatch(row -> raw.equals(row.materialNo()));
    assertThat(priceEntry.get(original, null, WANG).content()).isEqualTo(originalPrice);
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
  }

  @Test void rawIdentitySearchAndSaveUseTheSameArchiveAndRawCodeScrapMapping() {
    confirmC();
    String code = key + "-RAW", drawing = key + "-DR", model = key + "-MODEL", scrap = key + "-SCRAP";
    jdbc.update("UPDATE lp_material_master_raw SET material_model=? WHERE material_code=?", model, code);
    for (var keyword : List.of(code, drawing.toLowerCase(java.util.Locale.ROOT), model)) {
      assertThat(service.options(productId, keyword, true, true, WANG)).singleElement().satisfies(row -> {
        assertThat(row.materialNo()).isEqualTo(code);
        assertThat(row.drawingNo()).isEqualTo(drawing);
        assertThat(row.model()).isEqualTo(model);
        assertThat(row.manualRaw()).isFalse();
      });
    }
    String manual = key + "-UNLISTED";
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,?,'kg',1,'COMMERCIAL',NOW(),NOW())", manual, scrap);
    assertThat(service.options(productId, manual, true, WANG)).isEmpty();
    assertThat(service.options(productId, manual, true, true, WANG)).singleElement().satisfies(row -> {
      assertThat(row.manualRaw()).isTrue();
      assertThat(row.scrapMappings()).singleElement().satisfies(m -> assertThat(m.materialNo()).isEqualTo(scrap));
    });
    var input = request(service.read(productId, null, WANG), true);
    input.getItems().getFirst().setRawMaterialNo(drawing);
    var second = input.getItems().getLast();
    second.setRawMaterialNo(manual);
    second.setRawUnit("kg");
    second.setRawMaterialDrawingNo("TECH-D");
    second.setRawMaterialModel("TECH-M");
    var saved = httpBoundary(() -> service.save(productId, input, WANG)).saved().items();
    assertThat(saved).anySatisfy(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(code);
      assertThat(row.rawMaterialDrawingNo()).isEqualTo(drawing);
      assertThat(row.evidence().rawMaterialModel()).isEqualTo(model);
    }).anySatisfy(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(manual);
      assertThat(row.rawMaterialDrawingNo()).isEqualTo("TECH-D");
      assertThat(row.evidence().rawMaterialModel()).isEqualTo("TECH-M");
      assertThat(row.evidence().scrapMappings()).singleElement().satisfies(m -> assertThat(m.materialNo()).isEqualTo(scrap));
    });
    // Saving another field from an older form keeps the newer identifiers on the same material.
    input.setExpectedVersion(service.read(productId, null, WANG).expectedVersion());
    input.getItems().getFirst().setRawMaterialNo(code);
    second.setGrossWeightKg(new BigDecimal("0.021"));
    second.setRawMaterialDrawingNo(null);
    second.setRawMaterialModel(null);
    var older = httpBoundary(() -> service.save(productId, input, WANG));
    assertThat(older.saved().items()).anySatisfy(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(manual);
      assertThat(row.rawMaterialDrawingNo()).isEqualTo("TECH-D");
      assertThat(row.evidence().rawMaterialModel()).isEqualTo("TECH-M");
    });
    input.setExpectedVersion(older.expectedVersion());
    second.setRawMaterialDrawingNo("");
    second.setRawMaterialModel("");
    var cleared = httpBoundary(() -> service.save(productId, input, WANG));
    assertThat(cleared.saved().items()).anySatisfy(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(manual);
      assertThat(row.rawMaterialDrawingNo()).isNull();
      assertThat(row.evidence().rawMaterialModel()).isNull();
    });
    material(key + "-SECOND", model, "采购件", "kg");
    assertThat(service.options(productId, model, true, WANG)).extracting(row -> row.materialNo())
        .containsExactlyInAnyOrder(code, key + "-SECOND");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"TYPED","NONE","SELECTED"})
  void technicianDecidesMissingRecoveryOnOriginalManufacturingForm(String mode) {
    String raw = key + "-RAW", scrap = key + "-SCRAP";
    jdbc.update("DELETE FROM lp_make_part_no_scrap_confirmation WHERE material_no=?", raw);
    var state = service.read(productId, null, WANG);
    var input = request(state, true);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, input, WANG))).hasMessageContaining("回收废料");
    if ("SELECTED".equals(mode)) {
      jdbc.update("""
          INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,material_spec,scrap_code,scrap_unit,ratio,business_unit_type)
          VALUES('2026-09','CMS',?,'SUS316L',?,'kg',1,'COMMERCIAL')
          """, key + "-OTHER", scrap);
      assertThat(service.recoveryOptions(productId, "sus 316L", WANG))
          .extracting(TechnicalScrapCatalog.Option::materialNo).contains(scrap);
    }
    for (var line : input.getItems()) {
      line.setProcessType("原材料加工");
      if ("NONE".equals(mode)) line.setNoScrap(true);
      else if ("TYPED".equals(mode)) line.setScrapText(scrap);
      else line.setScrapMaterialNo(scrap);
    }
    var result = saveAndCheck(productId, input, WANG);
    assertThat(result.saved().items()).isNotEmpty().allSatisfy(row -> {
      assertThat(row.evidence().manualScrap()).isTrue();
      if ("NONE".equals(mode)) assertThat(row.evidence().scrapMappings()).isEmpty();
      else assertThat(row.evidence().scrapMappings()).singleElement().satisfies(s -> assertThat(s.materialNo()).isEqualTo(scrap));
    });
    var needed = priceEntry.get(productId, null, WANG).requirements();
    assertThat(needed.issues()).isEmpty();
    assertThat(needed.items()).filteredOn(row -> row.requiresEntry()).extracting(row -> row.materialNo())
        .containsExactlyInAnyOrderElementsOf("NONE".equals(mode) ? List.of(raw) : List.of(raw, scrap));
    assertThat(jdbc.queryForList("SELECT id FROM lp_material_scrap_effective_ref WHERE material_code=?", raw)).isEmpty();
    completePrice(WANG);
    assertThat(priceEntry.get(productId, null, WANG).issues()).isEmpty();
  }

  @Test void confirmedExactMissingMappingIsVisibleToQuotationUntilImportAndNeverSavesAnInvalidInput() {
    confirmC();
    String raw = key + "-RAW", scrap = key + "-SCRAP";
    jdbc.update("DELETE FROM lp_make_part_no_scrap_confirmation WHERE material_no=?", raw);
    var state = service.read(productId, null, WANG);
    var request = request(state, true);
    var node = request.getItems().getFirst().getParentSourceNodeId();
    var gap = new TechnicalDataManufacturingApplicationService.ScrapGapRequest(state.expectedVersion(),
        state.source().sourceVersionId(), state.source().fingerprint(), node, raw, "CODE", null, "NOTIFY", null);
    assertThat(service.quoteScrapGaps(itemId, "2026-09", ADMIN)).isEmpty();
    assertThatThrownBy(() -> httpBoundary(() -> service.reportScrapGap(productId, gap, LI))).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(httpBoundary(() -> service.reportScrapGap(productId, gap, WANG)).missing()).isTrue();
    assertThat(httpBoundary(() -> service.reportScrapGap(productId, gap, WANG)).missing()).isTrue();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE biz_type='DRAWING_SCRAP_NOTICE' AND biz_id=?", Integer.class, productId)).isOne();
    assertThat(service.quoteScrapGaps(itemId, "2026-09", ADMIN)).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo(raw); assertThat(row.sourceNodeId()).isEqualTo(node);
    });
    request.getItems().getFirst().setScrapMaterialNo(scrap);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, request, WANG))).hasMessageContaining("重新选择");
    request.getItems().getFirst().setNoScrap(true);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, request, WANG))).hasMessageContaining("不能同时填写回收废料");
    assertThat(service.read(productId, null, WANG).saved()).isNull();
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,?,'kg',1,'COMMERCIAL',NOW(),NOW())", raw,scrap);
    assertThat(httpBoundary(() -> service.quoteScrapGaps(itemId,"2026-09",ADMIN))).isEmpty();
    assertThat(service.read(productId,null,WANG).scrapMappingGaps()).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo(raw); assertThat(row.missing()).isFalse();
    });
    request.getItems().getFirst().setNoScrap(false);
    var saved = httpBoundary(() -> service.save(productId, request, WANG));
    assertThat(saved.scrapMappingGaps()).isEmpty();
    assertThat(saved.saved().items()).allSatisfy(row -> assertThat(row.evidence().scrapStatus()).isEqualTo("MATCHED"));
  }

  private TechnicalDataManufacturingApplicationService.ScrapGapRequest noticeRequest(TechnicalDataManufacturingResponse state,
      Long node, String raw, String basis, String action, Long expectedId, List<String> rejected) {
    return new TechnicalDataManufacturingApplicationService.ScrapGapRequest(state.expectedVersion(), state.source().sourceVersionId(),
        state.source().fingerprint(), node, raw, basis, rejected, action, expectedId);
  }

  private void oldScrapEvent(TechnicalDataManufacturingSourceQuery.Node node, String raw, String basis, List<String> rejected)
      throws com.fasterxml.jackson.core.JsonProcessingException {
    String value = new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(
        new TechnicalDrawingScrapGapLog.Notice(raw, basis, node.drawingNo(), node.parentMaterialNo(), rejected));
    jdbc.update("""
        INSERT INTO lp_business_change_log(biz_domain,biz_type,biz_id,biz_detail_id,field_name,after_value,change_source)
        VALUES('TECHNICAL_DATA','DRAWING_SCRAP_GAP',?,?,'scrapMappingGap',?,'TECHNICAL_DATA')
        """,productId,node.sourceNodeId(),value);
    sqlSession.clearCache();
  }

  @Test void legacyLookupNeverCreatesReplacesOrWithdrawsAnExplicitNotice() throws Exception {
    confirmC();
    var state = service.read(productId,null,WANG);
    var nodes = state.source().nodes().stream().filter(node -> node.state()==TechnicalDataManufacturingSourceQuery.State.MISSING_RAW).toList();
    var node = nodes.getFirst(); var sibling=nodes.getLast();
    String first=key+"-MISS1", second=key+"-MISS2";
    oldScrapEvent(node,first,"CODE",List.of());
    oldScrapEvent(sibling,sibling.specification(),"SPEC",List.of());
    assertThat(service.quoteScrapGaps(itemId,"2026-09",ADMIN)).isEmpty();
    assertThat(service.read(productId,null,WANG).scrapMappingGaps()).isEmpty();

    var auto = noticeRequest(state,node.sourceNodeId(),first,"CODE",null,null,null);
    assertThat(httpBoundary(() -> service.reportScrapGap(productId,auto,WANG)).missing()).isFalse();
    var notify = noticeRequest(state,node.sourceNodeId(),first,"CODE","NOTIFY",null,null);
    var sent = httpBoundary(() -> service.reportScrapGap(productId,notify,WANG));
    assertThat(sent.missing()).isTrue(); assertThat(sent.noticeId()).isPositive();
    assertThat(httpBoundary(() -> service.reportScrapGap(productId,notify,WANG))).isEqualTo(sent);

    // Even a later event from a concurrently running old server cannot override the new decision.
    oldScrapEvent(node,second,"CODE",List.of());
    var clearFromOldTab = noticeRequest(state,node.sourceNodeId(),"","CLEAR",null,null,null);
    assertThat(httpBoundary(() -> service.reportScrapGap(productId,clearFromOldTab,WANG)).missing()).isFalse();
    var replace = noticeRequest(state,node.sourceNodeId(),second,"CODE","NOTIFY",sent.noticeId(),null);
    var replaced=httpBoundary(() -> service.reportScrapGap(productId,replace,WANG));
    assertThat(replaced.noticeId()).isNotEqualTo(sent.noticeId());
    var stale = noticeRequest(state,node.sourceNodeId(),first,"CODE","WITHDRAW",sent.noticeId(),null);
    assertThatThrownBy(() -> httpBoundary(() -> service.reportScrapGap(productId,stale,WANG))).hasMessageContaining("通知已变化");
    var wrong = noticeRequest(state,node.sourceNodeId(),first,"CODE","WITHDRAW",replaced.noticeId(),null);
    assertThatThrownBy(() -> httpBoundary(() -> service.reportScrapGap(productId,wrong,WANG))).hasMessageContaining("通知已变化");
    // An unrelated already-usable material cannot withdraw the current notice.
    var resolved = noticeRequest(state,node.sourceNodeId(),key+"-RAW","CODE","NOTIFY",replaced.noticeId(),null);
    var unchanged=httpBoundary(() -> service.reportScrapGap(productId,resolved,WANG));
    assertThat(unchanged.missing()).isFalse(); assertThat(unchanged.noticeId()).isEqualTo(replaced.noticeId());
    assertThat(service.quoteScrapGaps(itemId,"2026-09",ADMIN)).singleElement().satisfies(gap -> {
      assertThat(gap.materialNo()).isEqualTo(second); assertThat(gap.noticeId()).isEqualTo(replaced.noticeId());
    });
    var withdraw=noticeRequest(state,node.sourceNodeId(),second,"CODE","WITHDRAW",replaced.noticeId(),null);
    assertThat(httpBoundary(() -> service.reportScrapGap(productId,withdraw,WANG)).noticeId()).isNull();
    assertThat(service.quoteScrapGaps(itemId,"2026-09",ADMIN)).isEmpty();
    assertThat(service.read(productId,null,WANG).scrapMappingGaps()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE biz_type='DRAWING_SCRAP_NOTICE' AND biz_id=?",
        Integer.class,productId)).isEqualTo(3);
  }

  @Test void legacyExplicitRejectedCandidatesSurviveAndOnlyTheSavedNodeIsRetired() throws Exception {
    confirmC();
    var initial = service.read(productId,null,WANG);
    var nodes = initial.source().nodes().stream().filter(node -> node.state()==TechnicalDataManufacturingSourceQuery.State.MISSING_RAW).toList();
    long first=nodes.getFirst().sourceNodeId(), second=nodes.getLast().sourceNodeId();
    String spec="TECH"+first+"X", candidate=key+"-S", raw=key+"-MISS";
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET material=? WHERE id=?",spec,first);
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,material_spec,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,?,?,'kg',1,'COMMERCIAL',NOW(),NOW())",key+"-SOURCE",spec,candidate);
    sqlSession.clearCache();
    var state=service.read(productId,null,WANG);
    var parent=state.source().nodes().stream().filter(node -> node.sourceNodeId().equals(first)).findFirst().orElseThrow();
    oldScrapEvent(parent,spec,"SPEC",List.of(candidate));
    var legacy=service.quoteScrapGaps(itemId,"2026-09",ADMIN).getFirst();
    assertThat(legacy.rejectedCandidates()).containsExactly(candidate);
    var other=noticeRequest(state,second,raw,"CODE","NOTIFY",null,null);
    var sibling=httpBoundary(() -> service.reportScrapGap(productId,other,WANG));
    var input=request(state,true); input.setEditedSourceNodeId(second); input.setEditedNoticeId(sibling.noticeId());
    input.setItems(input.getItems().stream().filter(item -> item.getParentSourceNodeId().equals(second)).toList());
    // Failed saves must roll back any attempted retire, including matching notices.
    input.getItems().getFirst().setRawMaterialNo(raw); input.getItems().getFirst().setRawUnit("kg");
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId,input,WANG))).hasMessageContaining("请选择或手工填写");
    assertThat(service.quoteScrapGaps(itemId,"2026-09",ADMIN)).hasSize(2);
    input.getItems().getFirst().setRawMaterialNo(key+"-RAW");
    var saved=httpBoundary(() -> service.save(productId,input,WANG));
    assertThat(service.quoteScrapGaps(itemId,"2026-09",ADMIN)).containsExactly(legacy);
    var withdraw=noticeRequest(saved,first,spec,"SPEC","WITHDRAW",legacy.noticeId(),null);
    httpBoundary(() -> service.reportScrapGap(productId,withdraw,WANG));
    assertThat(service.read(productId,null,WANG).scrapMappingGaps()).isEmpty();
  }

  @Test void confirmingTheSamePartPreservesItsOriginalDrawingMaterialAndWeight() {
    confirmC();
    var code = "20386" + itemId;
    material(code, key + "-DB", "制造件", "只");
    jdbc.update("UPDATE lp_material_master_raw SET material_spec=drawing_no WHERE material_code=?", code);
    var id = jdbc.queryForObject("SELECT id FROM lp_electronic_drawing_source_node WHERE supplement_version_id=? AND source_sequence='2'",
        Long.class, sourceId);
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET match_status='MANUALLY_SELECTED',resolved_material_code=? WHERE id=?", code, id);
    jdbc.update("INSERT INTO sys_user(user_name,nick_name,password,create_time,update_time) VALUES(?,?,'test',NOW(),NOW())", key, key);
    var login = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(key, null,
        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("*:*:*")));
    login.setDetails(java.util.Map.of("businessUnitType", "COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(login);
    var context = contexts.load(itemId, "COMMERCIAL", "210", "2026-09");
    var request = new ElectronicDrawingBomCorrectionRequest(context.revision(), sourceId, id, "核实数量",
        List.of(new ElectronicDrawingBomCorrectionRequest.Line(code, BigDecimal.ONE, "只")));
    corrections.save(itemId, request, "2026-09");
    var revised = contexts.load(itemId, "COMMERCIAL", "210", "2026-09");
    assertThat(revised.sourceVersionId()).isNotEqualTo(sourceId);
    assertThat(sourceNodes.findByVersionId(revised.sourceVersionId()))
        .filteredOn(row -> id.equals(row.getCorrectedFromSourceNodeId())).singleElement().satisfies(row -> {
          assertThat(row.getResolvedMaterialCode()).isEqualTo(code);
          assertThat(row.getMaterial()).isEqualTo("铜");
          assertThat(row.getQty()).isEqualByComparingTo("1");
          assertThat(row.getReferenceWeight()).isEqualByComparingTo("10");
          assertThat(row.getReferenceWeightUnit()).isEqualTo("g");
        });
  }

  @Test void reopenedLegacyDrawingAsRawStaysPendingAndCannotBeSubmittedUntilCorrected() {
    confirmC();
    var input = request(service.read(productId, null, WANG), true);
    var saved = saveAndCheck(productId, input, WANG);
    completePrice(WANG);
    jdbc.update("""
        UPDATE lp_quote_tech_data_version SET manufacturing_json=JSON_SET(manufacturing_json,
          '$.items[0].evidence.materialBasis','SPEC', '$.items[0].rawMaterialNo',?)
        WHERE id=? AND version_status='DRAFT'
        """, key + "-DB", saved.versionId());
    sqlSession.clearCache();
    var old = service.read(productId, null, WANG);
    assertThat(old.editable()).isTrue();
    assertThat(old.bomComposed()).isFalse();
    assertThat(old.issues()).singleElement().asString().contains(key + "-DB", "原材料料号");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).anySatisfy(issue -> {
      assertThat(issue.code()).isEqualTo("MANUFACTURING_INPUT_INVALID");
      assertThat(issue.message()).contains(key + "-B", key + "-DB", "原材料料号");
    });
    var corrected = saveAndCheck(productId, request(old, true), WANG);
    assertThat(corrected.issues()).isEmpty();
    assertThat(corrected.bomComposed()).isTrue();
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
  }

  @Test void manufacturingCannotUseItsOwnDrawingAsRawEvenWhenThatDrawingHasScrap() {
    confirmC();
    String drawing = key + "-DB", parent = key + "-B", scrap = key + "-CHIPS";
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET material=drawing_code WHERE supplement_version_id=? AND source_sequence='2'", sourceId);
    jdbc.update("UPDATE lp_material_master_raw SET material_model=drawing_no, material_spec=drawing_no WHERE material_code=? AND organization_code='COMMERCIAL'", parent);
    jdbc.update("""
        INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,material_spec,
          scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at)
        VALUES ('2026-09','FINANCE',?,?,?,'kg',1,'COMMERCIAL',NOW(),NOW())
        """, parent, drawing, scrap);
    sqlSession.clearCache();
    var state = service.read(productId, null, WANG);
    var original = repository.findProduct(productId).orElseThrow().getCurrentEditVersionId();
    var node = state.source().nodes().stream().filter(row -> "2".equals(row.sourceSequence())).findFirst().orElseThrow();
    var input = request(state, true);
    var raw = input.getItems().stream().filter(i -> node.sourceNodeId().equals(i.getParentSourceNodeId())).findFirst().orElseThrow();
    raw.setRawMaterialNo(drawing);
    raw.setMaterialBasis("SPEC");
    raw.setRawUnit("g");
    raw.setProcessType("原材料加工");
    raw.setGrossWeightKg(new BigDecimal("0.03907862526"));
    raw.setScrapMaterialNo(scrap);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, input, WANG)))
        .hasMessageContaining(parent).hasMessageContaining(drawing).hasMessageContaining("原材料料号");
    raw.setMaterialBasis(null);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, input, WANG)))
        .hasMessageContaining(parent).hasMessageContaining("原材料料号");
    raw.setRawMaterialNo(parent);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, input, WANG)))
        .hasMessageContaining(parent).hasMessageContaining("原材料料号");
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isEqualTo(original);
    assertThat(service.read(productId, null, WANG).saved()).isNull();

    raw.setRawMaterialNo(key + "-RAW");
    raw.setScrapMaterialNo(null);
    raw.setRawUnit(null);
    raw.setGrossWeightKg(new BigDecimal("0.039"));
    var saved = saveAndCheck(productId, input, WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.saved().items()).hasSize(2).allSatisfy(row ->
        assertThat(row.rawMaterialNo()).isEqualTo(key + "-RAW"));
  }

  @Test void drawingMaterialIsNotAnInputEvenWhenSimilarMaterialHasScrap() {
    confirmC();
    var before = service.read(productId, null, WANG);
    var node = request(before,true).getItems().getFirst().getParentSourceNodeId();
    String spec = "SUS301-CSP EH t0.15", scrap = key + "-S301";
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET material=? WHERE id=?",spec,node);
    sqlSession.clearCache();
    var state = service.read(productId,null,WANG);
    var input = request(state,true);
    var raw = input.getItems().stream().filter(item -> item.getParentSourceNodeId().equals(node)).findFirst().orElseThrow();
    raw.setRawMaterialNo(spec); raw.setRawUnit("kg"); raw.setMaterialBasis("SPEC"); raw.setProcessType("原材料加工");
    raw.setScrapMaterialNo(scrap);
    var gap = new TechnicalDataManufacturingApplicationService.ScrapGapRequest(state.expectedVersion(),
        state.source().sourceVersionId(),state.source().fingerprint(),node,spec,"SPEC",List.of(), "NOTIFY", null);
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,material_spec,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,'SUS301 0.50',?,'kg',1,'COMMERCIAL',NOW(),NOW())",key+"-OTHER",scrap);
    assertThatThrownBy(() -> httpBoundary(() -> service.reportScrapGap(productId,gap,WANG))).hasMessageContaining("原材料料号");
    assertThat(httpBoundary(() -> service.quoteScrapGaps(itemId,"2026-09",ADMIN))).isEmpty();
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId,input,WANG))).hasMessageContaining("原材料料号");
    raw.setMaterialBasis(null);
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId,input,WANG))).hasMessageContaining("原材料料号");
  }

  @Test void preciseKilogramConsumptionCanBePricedAndSubmittedAfterTheBomHasBeenPersisted() {
    confirmC();
    var input = request(service.read(productId, null, WANG), true);
    var gross = new BigDecimal("0.03907862526");
    input.getItems().getFirst().setGrossWeightKg(gross);
    var saved = saveAndCheck(productId, input, WANG);
    assertThat(saved.saved().items()).anySatisfy(row -> assertThat(row.quantityPerParent()).isEqualByComparingTo(gross));
    assertThat(priceEntry.get(productId, null, WANG).requirements().issues()).isEmpty();
    completePrice(WANG);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
  }

  // Before CMS mapping was mandatory, editable drafts could contain an unresolved scrap relationship.
  private void simulateExistingLegacyDraftWithoutScrap(Long versionId) {
    jdbc.update("DELETE FROM lp_make_part_no_scrap_confirmation WHERE material_no=?", key + "-RAW");
    jdbc.update("""
        UPDATE lp_quote_tech_data_version SET manufacturing_json=JSON_SET(manufacturing_json,
          '$.items[0].evidence.scrapStatus','MISSING', '$.items[1].evidence.scrapStatus','MISSING')
        WHERE id=? AND version_status='DRAFT'
        """, versionId);
    sqlSession.clearCache();
  }

  @Test void failedBomPriceCheckKeepsManufacturingDraftAndPreventsSubmission() {
    confirmC();
    var input = request(service.read(productId, null, WANG), true);
    var saved = httpBoundary(() -> service.save(productId,input,WANG));
    simulateExistingLegacyDraftWithoutScrap(saved.versionId());
    httpBoundary(() -> { bomPriceCheck.afterSaved(productId,WANG); return true; });
    assertThat(saved.saved().items()).hasSize(2);
    var price = moduleMapper.selectByTaskId(taskId).stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getSourceAvailability()).isEqualTo("MISSING");
    assertThat(price.getRequiredFlag()).isOne();
    assertThat(price.getAssigneeUserId()).isEqualTo(WANG.userId());
    assertThat(price.getRequirementReasonCode()).isEqualTo("TECHNICAL_BOM_PRICE_FAILED");
    assertThat(price.getRequirementReason()).contains("废料关系");
    var known = priceEntry.get(productId, null, WANG);
    assertThat(known.editable()).isTrue();
    assertThat(known.requirements().items()).filteredOn(row -> row.requiresEntry())
        .extracting(row -> row.materialNo()).contains(key + "-RAW");
    assertThat(known.requirements().issues()).anyMatch(message -> message.contains("废料关系"));
    assertThat(validation.validate(taskId, 101L, WANG).issues()).anySatisfy(issue ->
        assertThat(issue.code()).isEqualTo("BOM_PRICE_CHECK_REQUIRED"));
  }

  @Test void failedPostSavePriceCheckCannotRollBackTheCommittedDraft() {
    confirmC();
    var input = request(service.read(productId, null, WANG), true);
    // An enclosing test transaction hides rollback-only failures until after assertions.
    // Exercise the same commit boundaries as the actual HTTP save.
    org.springframework.test.context.transaction.TestTransaction.flagForCommit();
    org.springframework.test.context.transaction.TestTransaction.end();
    var saved = service.save(productId, input, WANG);
    simulateExistingLegacyDraftWithoutScrap(saved.versionId());
    bomPriceCheck.afterSaved(productId,WANG);
    assertThat(saved.saved().items()).hasSize(2);
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
    assertThat(service.read(productId, null, WANG).saved().items()).hasSize(saved.saved().items().size());
    var price = moduleMapper.selectByTaskId(taskId).stream()
        .filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getSourceAvailability()).isEqualTo("MISSING");
    assertThat(price.getRequiredFlag()).isOne();
    assertThat(price.getRequirementReasonCode()).isEqualTo("TECHNICAL_BOM_PRICE_FAILED");
    assertThat(price.getRequirementReason()).contains("废料关系");
    assertThat(priceEntry.get(productId, null, WANG).requirements().items())
        .filteredOn(row -> row.requiresEntry()).extracting(row -> row.materialNo()).contains(key + "-RAW");
  }

  @Test void oaLinkRetriesFailedCheckWithTheOriginalSavedPriceIntact() {
    confirmC();
    saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    completePrice(WANG);
    var before = codec.prices(repository.findVersion(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).orElseThrow());
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='PENDING',source_availability='ERROR',requirement_reason_code='TECHNICAL_BOM_PRICE_FAILED',requirement_reason='计价检查失败' WHERE product_id=? AND module_type='PRICE'", productId);
    sqlSession.clearCache();
    var actor = actors.current();
    assertThat(actor.userId()).isEqualTo(101L); assertThat(actor.scopedFormId()).isNotNull();
    var retry = checkCommitted(productId, actor);
    assertThat(retry.issues()).isEmpty();
    var price = priceEntry.get(productId, null, actor);
    assertThat(price.moduleStatus()).isEqualTo("READY");
    assertThat(price.content()).isEqualTo(before);
    assertThat(price.issues()).isEmpty();
    var otherForm = new TechnicalDataActor(101L, "王工", actor.authorities(), actor.scopedFormId() + 10000);
    assertThatThrownBy(() -> checkCommitted(productId, otherForm)).hasMessageContaining("本人正在补录");
  }

  private void fixedPrice(String material, String unit) {
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('210',?,'test',?,10,0,'TEST','2026-09-01','2027-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", material, unit);
  }

  @Test void threeRolledUpManufacturingProductsRecoverTheirIndependentDraftPrices() throws Exception {
    // 与正式资料相同：特殊原料上卷为制造母件，取价要穿过制造件计算，不能只测普通采购行。
    String raw = key + "-RAW";
    jdbc.update("UPDATE lp_material_master_raw SET material_name='不锈钢板带' WHERE material_code=?", raw);
    jdbc.update("INSERT INTO lp_bom_settlement_rule(rule_code,rule_name,rule_category,settlement_action,settlement_row_type,sub_ref_type,match_condition_json,mark_subtree_cost_required,priority,enabled,business_unit_type,deleted) VALUES(?,'test raw rollup','SPECIAL_PURCHASE_ROLLUP','ROLLUP_TO_PARENT','SPECIAL_ROLLUP_PARENT','SPECIAL_ROLLUP_CHILD',JSON_OBJECT('nodeConditions',JSON_ARRAY(JSON_OBJECT('field','material_code','op','EQ','value',?)), 'parentConditions',JSON_ARRAY(JSON_OBJECT('field','material_code','op','LIKE','value','-B'))),1,1,1,'COMMERCIAL',0)", key, raw);
    confirmC(); saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    completePrice(WANG);
    long original = productId;
    var ids = new java.util.ArrayList<Long>(); ids.add(original);
    var savedPrice = codec.prices(repository.findVersion(repository.findProduct(original).orElseThrow().getCurrentEditVersionId()).orElseThrow());
    for (int n = 0; n < 2; n++) {
      createSibling(); fixedPrice(key + "-A", "只");
      var input = request(service.read(productId, null, WANG), true);
      input.getItems().forEach(row -> row.setRawMaterialNo(raw));
      saveAndCheck(productId, input, WANG);
      completePrice(WANG);
      ids.add(productId);
    }
    for (long id : ids) jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='PENDING',source_availability='ERROR',requirement_reason_code='TECHNICAL_BOM_PRICE_FAILED',requirement_reason='检查失败' WHERE product_id=? AND module_type='PRICE'", id);
    sqlSession.clearCache();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_bom_costing_row WHERE oa_no=? AND settlement_row_type='SPECIAL_ROLLUP_PARENT'", Long.class, repository.findTask(taskId).orElseThrow().getOaNo())).isZero();
    for (long id : ids) {
      var checked = checkCommitted(id, actors.current());
      assertThat(checked.issues()).as("product=" + id).isEmpty();
      var price = priceEntry.get(id, null, actors.current());
      assertThat(price.moduleStatus()).isEqualTo("READY"); assertThat(price.issues()).isEmpty();
      if (id == original) assertThat(price.content()).isEqualTo(savedPrice);
      else assertThat(price.content().items()).anySatisfy(row -> {
        assertThat(row.materialNo()).isEqualTo(raw); assertThat(row.unitPrice()).isEqualByComparingTo("10");
      });
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Long.class, raw)).isZero();
    var submissions = new java.util.ArrayList<TechnicalDataSubmissionRemark.SubmittedProduct>();
    for (long id : ids) {
      var product = repository.lockProduct(id).orElseThrow();
      var person = new Recipient(id, product.getTaskId(), 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
          "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
      var frozen = versions.freeze(product, person, product.getRowVersion(), 101L);
      var submitted = new QuoteTechSubmission(); submitted.setContentSchemaVersion(2);
      submitted.setModuleTypesJson("[\"DRAWING_BOM\",\"MANUFACTURING\",\"PRICE\"]");
      submitted.setContentSnapshotJson(codec.versionContentJson(frozen, codec.readReferenceSnapshot(frozen.getReferenceSnapshotJson()), List.of(), List.of(), List.of()));
      submissions.add(new TechnicalDataSubmissionRemark.SubmittedProduct(product.getMaterialNo(), submitted));
    }
    var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
    var remark = new TechnicalDataSubmissionRemark(mapper).generateDocument(submissions);
    assertThat(remark).contains("价格");
    var client = new com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalSubmissionClient(mapper, null);
    var payload = client.preview(new com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalSubmissionClient.Request(
        "FLOW-TEST", "101", remark));
    assertThat(payload.path("remark").asText()).isEqualTo(remark);
    assertThat(payload.at("/formData/dataDetails")).isEqualTo(mapper.createArrayNode());
  }

  @Test void returnedManufacturingRebuildsBomFromLatestSavedDataAndResubmitsOnlyTheNewInputs() {
    confirmC(); saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG); completePrice(WANG);
    var person = new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
        "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    var before = codec.manufacturing(first);
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, first.getId(), 101L);
    String nextRaw = key + "-NEW-RAW"; material(nextRaw, nextRaw, "采购件", "kg"); fixedPrice(nextRaw, "kg");
    jdbc.update("INSERT INTO lp_make_part_no_scrap_confirmation(business_unit_type,material_no,effective_from_month,confirm_reason) VALUES('COMMERCIAL',?,'2026-09','test no scrap')", nextRaw);
    var input = request(service.read(productId, null, WANG), true);
    input.getItems().forEach(row -> { row.setRawMaterialNo(nextRaw); row.setGrossWeightKg(new BigDecimal("0.020")); });
    var saved = saveAndCheck(productId, input, WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(checkCommitted(productId, actors.current()).issues()).isEmpty();
    assertThat(jdbc.queryForList("SELECT material_code,qty_per_parent FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND node_source_type='TECH_RAW'", sourceId)).hasSize(2).allSatisfy(row -> {
      assertThat(row.get("material_code")).isEqualTo(nextRaw);
      assertThat((BigDecimal) row.get("qty_per_parent")).isEqualByComparingTo("0.020");
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_bom_costing_row WHERE oa_form_item_id=? AND material_code=?", Long.class, itemId, nextRaw)).isZero();
    var next = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    assertThat(codec.manufacturing(next).items()).allSatisfy(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(nextRaw); assertThat(row.grossWeightKg()).isEqualByComparingTo("0.020");
    });
    assertThat(codec.manufacturing(repository.findVersion(first.getId()).orElseThrow())).isEqualTo(before);
    assertThat(repository.lockModules(productId).stream().filter(row -> "MANUFACTURING".equals(row.getModuleType())).findFirst().orElseThrow().getCurrentVersionId()).isEqualTo(next.getId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id=? AND version_status='DRAFT'", Long.class, productId)).isEqualTo(1);
  }

  @Test void financeDiscoveryAddsManufacturingToTheOriginalOpenRoundOnlyOnExplicitSave() {
    discoveredManufacturingFixture();
    confirmC();
    var before = jdbc.queryForList("SELECT * FROM lp_quote_tech_module WHERE product_id=? ORDER BY id", productId);
    var recipientBefore = oaRecipients.current(taskId).getFirst();
    var read = service.read(productId, null, WANG);
    assertThat(read.editable()).isTrue();
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_module WHERE product_id=? ORDER BY id", productId)).isEqualTo(before);
    assertThat(oaRecipients.current(taskId).getFirst()).isEqualTo(recipientBefore);
    var saved = saveAndCheck(productId, request(read, true), WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.bomComposed()).isTrue();
    assertThat(oaRecipients.current(taskId)).singleElement().satisfies(person -> {
      assertThat(person.id()).isEqualTo(recipientBefore.id());
      assertThat(person.externalTaskId()).isEqualTo("TEST-TODO");
      assertThat(person.modules()).containsExactly("DRAWING_BOM", "MANUFACTURING", "PRICE");
      assertThat(person.latestSubmissionId()).isNull();
    });
    assertThat(jdbc.queryForObject("SELECT assignee_user_id FROM lp_quote_tech_module WHERE product_id=? AND module_type='MANUFACTURING'", Long.class, productId)).isEqualTo(101L);
    completePrice(WANG);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), oaRecipients.current(taskId).getFirst(),
        service.read(productId, null, WANG).expectedVersion(), 101L);
    assertThat(codec.manufacturing(frozen).items()).hasSize(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_integration_message WHERE request_id=?", Integer.class, key)).isEqualTo(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"OTHER_OWNER", "OA_DENIED", "SUBMITTED"})
  void discoveredManufacturingCannotTakeAnotherOwnerOrExtendSubmittedScope(String blocked) {
    discoveredManufacturingFixture();
    confirmC();
    var input = request(service.read(productId, null, WANG), true);
    if ("OTHER_OWNER".equals(blocked)) jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=102 WHERE product_id=? AND module_type='MANUFACTURING'", productId);
    if ("OA_DENIED".equals(blocked)) jdbc.update("UPDATE lp_quote_tech_module SET oa_edit_allowed=0 WHERE product_id=? AND module_type='MANUFACTURING'", productId);
    if ("SUBMITTED".equals(blocked)) jdbc.update("UPDATE lp_quote_tech_oa_recipient SET todo_status='SUBMITTED' WHERE task_id=?", taskId);
    var before = jdbc.queryForList("SELECT * FROM lp_quote_tech_module WHERE product_id=? ORDER BY id", productId);
    var versionsBefore = jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id", productId);
    // Finance/permission changes and the subsequent original form read are separate requests.
    assertThat(httpBoundary(() -> service.read(productId, null, WANG)).editable()).isFalse();
    assertThatThrownBy(() -> httpBoundary(() -> service.save(productId, input, WANG))).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_module WHERE product_id=? ORDER BY id", productId)).isEqualTo(before);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_tech_data_version WHERE product_id=? ORDER BY id", productId)).isEqualTo(versionsBefore);
  }

  private void discoveredManufacturingFixture() {
    jdbc.update("INSERT INTO lp_oa_integration_message(source_system,environment,direction,request_id,interface_type,schema_version,occurred_at,raw_payload,payload_hash,allowed_business_units) VALUES('TEST','UNIT','OUTBOUND',?,'TASK_DISPATCH',1,NOW(3),'{}',REPEAT('b',64),'COMMERCIAL')", key);
    Long messageId = jdbc.queryForObject("SELECT id FROM lp_oa_integration_message WHERE request_id=?", Long.class, key);
    jdbc.update("INSERT INTO lp_quote_tech_oa_recipient(task_id,assignment_version,assignee_user_id,assignee_name,external_user_id,module_types_json,outbound_message_id,external_task_id,dispatch_status,todo_status,active_flag,leader_external_id) VALUES(?,1,101,'王工','oa-tech-1','[\"DRAWING_BOM\"]',?,'TEST-TODO','CONFIRMED','OPEN',1,'oa-leader-1')", taskId, messageId);
    jdbc.update("UPDATE lp_quote_tech_task SET oa_assignment_version=1,external_task_status='PUBLISHED' WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='PENDING',source_availability='UNCONFIRMED',assignee_user_id=NULL,oa_edit_allowed=1 WHERE product_id=? AND module_type='MANUFACTURING'", productId);
  }

  @Test void missingPricesStayInTheManufacturingTechniciansOpenTodoAndCanBeFrozenTogether() {
    jdbc.update("INSERT INTO lp_oa_integration_message(source_system,environment,direction,request_id,interface_type,schema_version,occurred_at,raw_payload,payload_hash,allowed_business_units) VALUES('TEST','UNIT','OUTBOUND',?,'TASK_DISPATCH',1,NOW(3),'{}',REPEAT('b',64),'COMMERCIAL')", key);
    Long messageId = jdbc.queryForObject("SELECT id FROM lp_oa_integration_message WHERE request_id=?", Long.class, key);
    jdbc.update("INSERT INTO lp_quote_tech_oa_recipient(task_id,assignment_version,assignee_user_id,assignee_name,external_user_id,module_types_json,outbound_message_id,external_task_id,dispatch_status,todo_status,active_flag,leader_external_id) VALUES(?,1,101,'王工','oa-tech-1','[\"DRAWING_BOM\",\"MANUFACTURING\"]',?,'TEST-TODO','CONFIRMED','OPEN',1,'oa-leader-1')", taskId, messageId);
    jdbc.update("UPDATE lp_quote_tech_task SET oa_assignment_version=1,external_task_status='PUBLISHED' WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL,oa_edit_allowed=0 WHERE product_id=? AND module_type='PRICE'", productId);
    saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    assertThat(oaRecipients.current(taskId)).singleElement().satisfies(person -> {
      assertThat(person.modules()).containsExactly("DRAWING_BOM", "MANUFACTURING", "PRICE");
      assertThat(person.processingModules()).contains("PRICE");
      assertThat(person.externalTaskId()).isEqualTo("TEST-TODO");
    });
    assertThat(priceEntry.get(productId, null, LI).editable()).isFalse();
    completePrice(WANG);
    confirmC();
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    assertThat(priceEntry.get(productId, null, WANG).moduleStatus()).isEqualTo("READY");
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), oaRecipients.current(taskId).getFirst(), saved.expectedVersion(), 101L);
    assertThat(codec.prices(frozen).items()).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_integration_message WHERE request_id=?", Integer.class, key)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, key + "-RAW")).isZero();
  }

  @Test void savedRawMaterialOpensMissingPriceForTheSameTechnicianBeforeTheWholeBomIsComplete() {
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    assertThat(saved.issues()).isNotEmpty(); // 另一制造件尚待料号确认，不妨碍已知原材料补价。
    var price = repository.lockModules(productId).stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getRequiredFlag()).isEqualTo(1);
    assertThat(price.getAssigneeUserId()).isEqualTo(WANG.userId());
    var response = priceEntry.get(productId, null, WANG);
    assertThat(response.editable()).isTrue();
    assertThat(response.requirements().issues()).isEmpty();
    assertThat(response.requirements().items()).filteredOn(row -> row.requiresEntry())
        .extracting(row -> row.materialNo()).containsExactly(key + "-RAW");
    completePrice(WANG);
    assertThat(priceEntry.get(productId, null, WANG).issues()).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"false,false", "true,false", "false,true", "true,true"})
  void onlyActuallyMissingRawAndScrapPricesNeedEntry(boolean rawPriced, boolean scrapPriced) {
    String raw = key + "-RAW", scrap = key + "-SCRAP";
    material(scrap, key + "-DS", "采购件", "kg");
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,?,'kg',1,'COMMERCIAL',NOW(),NOW())", raw, scrap);
    if (rawPriced) jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('210',?,'raw','kg',66,0,'TEST','2026-09-01','2027-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", raw);
    if (scrapPriced) jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) VALUES('COMMERCIAL','2026-09',?,'scrap','FIXED',5,'{}','IMPORT','2026-09',?,'TEST',NOW(),'TEST',NOW())", scrap, "f".repeat(64));
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    var price = moduleMapper.selectByTaskId(taskId).stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getRequiredFlag()).isEqualTo(rawPriced && scrapPriced ? 0 : 1);
    if (!rawPriced || !scrapPriced) {
      var response = priceEntry.get(productId, null, WANG);
      assertThat(response.requirements().issues()).isEmpty();
      assertThat(response.requirements().items()).filteredOn(row -> row.requiresEntry())
          .extracting(row -> row.materialNo()).containsExactlyInAnyOrderElementsOf(
              java.util.stream.Stream.of(rawPriced ? null : raw, scrapPriced ? null : scrap).filter(java.util.Objects::nonNull).toList());
    }
    assertThat(saved.priceRequirements()).hasSize(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?)", Integer.class, raw, scrap)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, taskId)).isZero();
  }

  private void completePrice(TechnicalDataActor actor) {
    var current = priceEntry.get(productId, null, actor);
    if (!current.editable()) return;
    var request = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceSaveRequest();
    request.setExpectedVersion(current.expectedVersion()); request.setRequirementsFingerprint(current.requirements().fingerprint());
    request.setItems(current.requirements().items().stream().filter(row -> row.requiresEntry()).map(row -> {
      var input = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceSaveRequest.Item();
      input.setItemKey(row.itemKey()); input.setEntryMode("FIXED"); input.setUnitPrice(BigDecimal.TEN); return input;
    }).toList());
    if (!request.getItems().isEmpty()) assertThat(priceEntry.save(productId, request, actor).issues()).isEmpty();
  }

  @Test void adminDirectSubmissionOpensTheDeclaredDrawingsAndRawChildrenToCostingWithoutAnOaApproval() {
    jdbc.update("UPDATE lp_quote_tech_task SET assignee_user_id=NULL,assignee_name=NULL,task_status='UNASSIGNED' WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?", productId);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='NOT_REQUIRED',source_availability='AVAILABLE' WHERE product_id=? AND module_type='PROFILE'", productId);
    var before = service.read(productId,null,ADMIN);
    var target = before.source().nodes().stream().filter(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.SUPPLY_NEEDED)
        .findFirst().orElseThrow();
    var state = service.saveSupply(productId,new TechnicalDataManufacturingApplicationService.SupplyRequest(
        before.expectedVersion(),sourceId,before.source().fingerprint(),target.sourceNodeId(),"MANUFACTURE",target.drawingNo()),ADMIN);
    var saved = saveAndCheck(productId,request(state,true),ADMIN);
    assertThat(saved.bomComposed()).isTrue();
    jdbc.update("INSERT INTO sys_user(user_name,nick_name,password,create_time,update_time) VALUES(?,?,'test',NOW(),NOW())",key,key);
    var login = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(key,null,
        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("*:*:*")));
    login.setDetails(java.util.Map.of("businessUnitType","COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(login);
    var pending = resolution.state(itemId,"2026-09");
    assertThat(pending.supplyStatus()).isEqualTo("EDITING");
    assertThat(pending.items()).allSatisfy(row -> assertThat(row.technicalChildren()).isEmpty());
    completePrice(ADMIN);
    var result = adminDirect.save(taskId,new TechnicalDataAdminDirectSave.Request(repository.findProduct(productId).orElseThrow().getRowVersion()),ADMIN);
    assertThat(result.validation().issues()).isEmpty(); assertThat(result.effectiveVersionId()).isNotNull();
    var accepted = resolution.state(itemId,"2026-09");
    assertThat(accepted.supplyStatus()).isEqualTo("ACCEPTED");
    assertThat(accepted.items()).filteredOn(row -> target.sourceNodeId().equals(row.sourceNodeId())).singleElement()
        .satisfies(row -> assertThat(row.technicalChildren()).singleElement().satisfies(child -> {
          assertThat(child.materialCode()).isEqualTo(key+"-RAW"); assertThat(child.quantity()).isEqualByComparingTo("0.012");
        }));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?",Integer.class,taskId)).isZero();
  }

  private BigDecimal materialCost(MakePartWeightResult weight) {
    var row = new MakePartPriceCalcRow();
    row.setParentMaterialNo(weight.getParentMaterialNo());
    row.setItemProcessType("原材料加工");
    row.setGrossWeightG(weight.getGrossWeightG());
    row.setNetWeightG(weight.getNetWeightG());
    row.setRecoveredScrapWeightG(weight.getRecoveredScrapWeightG());
    row.setRawUnitPrice(BigDecimal.TEN);
    row.setScrapCode(key + "-SCRAP");
    row.setScrapUnitPrice(new BigDecimal("2"));
    return new MakePartPriceCalculator().calculate(List.of(row)).getFirst().getCostPrice();
  }

  @Test void newCalculationsUseOnlyPublishedCorrectionsForTheSamePartAndOrganization() {
    jdbc.update("UPDATE lp_quote_tech_task SET assignee_user_id=NULL,assignee_name=NULL,task_status='UNASSIGNED' WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?", productId);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='NOT_REQUIRED',source_availability='AVAILABLE' WHERE product_id=? AND module_type='PROFILE'", productId);
    confirmC();
    String part = key + "-B";
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET reference_weight=NULL,reference_weight_unit=NULL WHERE supplement_version_id=? AND resolved_material_code=?", sourceId, part);
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight='10.5' WHERE organization_code='COMMERCIAL' AND material_code=?", part);
    var current = service.read(productId, null, ADMIN);
    var changes = request(current, true);
    var id = current.source().nodes().stream().filter(n -> part.equals(n.parentMaterialNo())).findFirst().orElseThrow().sourceNodeId();
    changes.getItems().stream().filter(row -> id.equals(row.getParentSourceNodeId())).findFirst().orElseThrow()
        .setNetWeightG(new BigDecimal("9.25"));
    var saved = saveAndCheck(productId, changes, ADMIN);
    assertThat(saved.issues()).isEmpty();
    var input = new BomU9Source();
    input.setParentMaterialNo(part);
    input.setChildMaterialNo(key + "-RAW");
    input.setPriceOrgCode("210");
    input.setQtyPerParent(new BigDecimal("0.012"));
    input.setStockUnit("kg");
    java.util.function.Supplier<MakePartWeightResult> nextMonth =
        () -> partWeights.resolveWeights(part, input, "原材料加工", "2026-10",
            java.time.LocalDate.of(2026,10,1), "COMMERCIAL", false);
    var draftOnly = nextMonth.get();
    assertThat(draftOnly.getNetWeightG()).isEqualByComparingTo("10.5");
    assertThat(materialCost(draftOnly)).isEqualByComparingTo("0.117");
    completePrice(ADMIN);
    var published = adminDirect.save(taskId, new TechnicalDataAdminDirectSave.Request(
        repository.findProduct(productId).orElseThrow().getRowVersion()), ADMIN);
    assertThat(published.effectiveVersionId()).isNotNull();
    var used = nextMonth.get();
    assertThat(used.getNetWeightG()).isEqualByComparingTo("9.25");
    assertThat(used.getOriginalNetWeightG()).isEqualByComparingTo("10.5");
    assertThat(used.getGrossWeightG()).isEqualByComparingTo("12");
    assertThat(used.getStatus()).isEqualTo("OK");
    assertThat(materialCost(used)).isEqualByComparingTo("0.1145");
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight='11.75' WHERE organization_code='COMMERCIAL' AND material_code=?", part);
    sqlSession.clearCache(); // 模拟下一次请求。上面的 JDBC 更新不会清理 MyBatis 当前会话缓存。
    var refreshed = nextMonth.get();
    assertThat(refreshed.getNetWeightG()).isEqualByComparingTo("9.25");
    assertThat(materialCost(refreshed)).isEqualByComparingTo("0.1145");
    assertThat(partWeights.resolveWeights(part, input, "原材料加工", "2026-10",
        java.time.LocalDate.of(2026,10,1), "HOUSEHOLD", false).getNetWeightG()).isEqualByComparingTo("11.75");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE biz_type='PART_NET_WEIGHT' AND task_id=? AND field_name=? AND changed_by=1",
        Integer.class, taskId, "net_weight_g:" + part)).isEqualTo(1);
    input.setPriceOrgCode("220");
    assertThat(nextMonth.get().getNetWeightG()).isNull();
  }

  @Test void adminDirectSaveValidatesFreezesAndSuppliesCostingWithoutOa() {
    jdbc.update("UPDATE lp_quote_tech_task SET assignee_user_id=NULL,assignee_name=NULL,task_status='UNASSIGNED' WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=NULL,assignee_name=NULL WHERE product_id=?", productId);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=0,module_status='NOT_REQUIRED',source_availability='AVAILABLE' WHERE product_id=? AND module_type='PROFILE'", productId);
    var first = service.read(productId, null, ADMIN);
    assertThat(first.editable()).isTrue();
    assertThatThrownBy(() -> httpBoundary(() -> adminDirect.save(taskId, new TechnicalDataAdminDirectSave.Request(null), ADMIN)))
        .hasMessageContaining("当前产品版本");
    var incomplete = adminDirect.save(taskId, new TechnicalDataAdminDirectSave.Request(first.expectedVersion()), ADMIN);
    assertThat(incomplete.effectiveVersionId()).isNull(); assertThat(incomplete.validation().valid()).isFalse();
    confirmC();
    var saved = saveAndCheck(productId, request(service.read(productId, null, ADMIN), true), ADMIN);
    assertThat(saved.issues()).isEmpty();
    assertThat(service.read(productId, null, ADMIN).saved()).isEqualTo(saved.saved());
    completePrice(ADMIN);
    var result = adminDirect.save(taskId, new TechnicalDataAdminDirectSave.Request(repository.findProduct(productId).orElseThrow().getRowVersion()), ADMIN);
    assertThat(result.effectiveVersionId()).isNotNull();
    var effective = repository.findVersion(result.effectiveVersionId()).orElseThrow();
    assertThat(effective.getVersionStatus()).isEqualTo("SUBMITTED");
    assertThat(effective.getUpdatedBy()).isEqualTo(1L);
    assertThat(codec.manufacturing(effective)).isEqualTo(saved.saved());
    assertThat(service.read(productId, null, ADMIN).editable()).isFalse();
    assertThat(service.read(productId, null, ADMIN).saved()).isEqualTo(saved.saved());
    var product = repository.findProduct(productId).orElseThrow();
    var task = repository.findTask(taskId).orElseThrow();
    assertThat(TechnicalDataAdminDirectSave.isPublished(task)).isTrue();
    assertThat(costingSubmissions.hasPendingSubmissions(task.getOaFormId(), itemId)).isFalse();
    costingSubmissions.requireAccepted(task.getOaFormId(), itemId);
    var now = LocalDateTime.now();
    var context = new com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext(task.getOaFormId(), itemId, key,
        "2026-09", "COMMERCIAL", key, null, null, null, "210", "COMMERCIAL", now.toLocalDate(), now);
    var selected = costingSources.requireSource(context, sharedSources.module(productId, "MANUFACTURING"));
    assertThat(selected.version().getId()).isEqualTo(effective.getId());
    assertThat(manufacturingBom.load(contexts.load(itemId, "COMMERCIAL", "210", "2026-09"))).isNotEmpty()
        .allSatisfy(row -> assertThat(row.technicalVersionId()).isEqualTo(effective.getId()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?", Integer.class, taskId)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_oa_recipient WHERE task_id=?", Integer.class, taskId)).isZero();
    assertThat(adminDirect.save(taskId, new TechnicalDataAdminDirectSave.Request(saved.expectedVersion()), ADMIN).effectiveVersionId()).isEqualTo(effective.getId());
    var later = request(saved, true);
    later.setExpectedVersion(service.read(productId, null, ADMIN).expectedVersion());
    assertThatThrownBy(() -> saveAndCheck(productId, later, ADMIN)).hasMessageContaining("未分派");
  }

  @Test void directSaveRejectsAssignedTasksAndNonAdminWithoutPublishingAnything() {
    var input = new TechnicalDataAdminDirectSave.Request(repository.findProduct(productId).orElseThrow().getRowVersion());
    assertThatThrownBy(() -> adminDirect.save(taskId, input, ADMIN)).isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("分派");
    assertThatThrownBy(() -> adminDirect.save(taskId, input, WANG)).hasMessageContaining("只有管理员");
    assertThatThrownBy(() -> adminDirect.save(taskId, input,
        new TechnicalDataActor(1L, "OA", Set.of("*:*:*"), repository.findTask(taskId).orElseThrow().getOaFormId())))
        .hasMessageContaining("只有管理员");
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE product_id=? AND version_status='SUBMITTED'", Integer.class, productId)).isZero();
  }

  @AfterEach void clearActor() { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }

  @BeforeEach void fixture() throws Exception {
    TechnicalDataModuleInspectionFixture.sourcesAvailable(externalCurrentInspection);
    key = "TW09-" + UUID.randomUUID().toString().substring(0, 8);
    jdbc.update("INSERT INTO oa_form(oa_no,accounting_period_month,business_unit_type) VALUES(?,'2026-09','COMMERCIAL')", key);
    Long formId = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    var principal = new com.sanhua.marketingcost.integration.oa.oauth.OaOAuthPrincipal("oa-tech-1", "王工", 101L, formId);
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
        new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(principal, null,
            List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("technical:data:task:edit"))));
    createProduct(formId, key);
    material(key, key, "制造件", "只"); material(key + "-A", key + "-DA", "制造件", "只");
    material(key + "-B", key + "-DB", "制造件", "只"); material(key + "-RAW", key + "-DR", "采购件", "kg");
    String fixtureKey = key;
    when(u9.query(any())).thenAnswer(call -> {
      SubBomQuery query = call.getArgument(0);
      if (!query.parentMaterialCode().equals(fixtureKey + "-A")) return SubBomResult.failure(Status.NOT_FOUND, query.parentMaterialCode(), "无正式下级");
      return SubBomResult.available(fixtureKey + "-A", "210", "COMMERCIAL", List.of(new U9Node("u1", null, 101L, 1001L,
          fixtureKey + "-RAW", "已有原料", "T2", null, fixtureKey + "-DR", "采购件", "111001008", "RAW", "RAW",
          "主制造", "V1", new BigDecimal("0.015"), BigDecimal.ONE, "kg", 1)));
    });
    sourceId = attachHistoricalDrawing();
    jdbc.update("INSERT INTO lp_make_part_no_scrap_confirmation(business_unit_type,material_no,effective_from_month,confirm_reason) VALUES('COMMERCIAL',?,'2026-09','test confirmed no scrap')", key + "-RAW");
  }

  @Test void partialSaveSurvivesFinanceResolutionAndComposesExactParentsWithoutMultiplyingSingleWeightTwice() {
    var first = service.read(productId, null, WANG);
    assertThat(first.source().nodes()).extracting(node -> node.state().name()).containsExactly("U9_READY", "MISSING_RAW", "MISSING_RAW", "SUPPLY_NEEDED");
    var partial = saveAndCheck(productId, request(first, true), WANG);
    assertThat(partial.priceRequirements()).hasSize(1).allSatisfy(row -> assertThat(row.status()).isEqualTo("MISSING_PRICE"));
    assertThat(partial.issues()).isNotEmpty(); assertThat(partial.bomComposed()).isFalse();
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
    confirmC();
    var current = service.read(productId, null, WANG);
    assertThat(current.saved()).isEqualTo(partial.saved());
    var saved = saveAndCheck(productId, request(current, true), WANG);
    assertThat(saved.source()).as("单纯保存原材料不能改动图库或 U9 来源").isEqualTo(current.source());
    assertThat(saved.issues()).isEmpty(); assertThat(saved.bomComposed()).isTrue();
    assertThat(saved.calculationInputs()).allSatisfy(row -> {
      assertThat(row.grossWeightG()).isEqualByComparingTo("12"); assertThat(row.netWeightG()).isEqualByComparingTo("10");
      assertThat(row.netLengthMm()).isEqualByComparingTo("120"); assertThat(row.purchasingQuantity()).isEqualByComparingTo("0.012");
    });
    var rows = jdbc.queryForList("SELECT parent_code,path,source_electronic_node_id,qty_per_parent,qty_per_top,manual_flag FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND node_source_type='TECH_RAW' ORDER BY line_no", sourceId);
    assertThat(rows).hasSize(2);
    assertThat(rows.get(0).get("qty_per_top").toString()).startsWith("0.048");
    assertThat(rows.get(1).get("qty_per_top").toString()).startsWith("0.036");
    assertThat(rows.get(0).get("path")).isNotEqualTo(rows.get(1).get("path"));
    assertThat(jdbc.queryForObject("SELECT module_status FROM lp_quote_tech_module WHERE product_id=? AND module_type='PROFILE'", String.class, productId)).isEqualTo("PENDING");
    assertThat(validation.validate(taskId, 101L, WANG).issues()).anySatisfy(issue -> assertThat(issue.moduleType()).isEqualTo("PRICE"));
    completePrice(WANG);
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isTrue();
    assertThat(saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG).bomComposed()).isTrue();
  }

  @Test void technicianCanCorrectMatchedU9WeightWithoutOverwritingItsSource() {
    confirmC();
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET reference_weight=NULL,reference_weight_unit=NULL WHERE supplement_version_id=? AND resolved_material_code=?", sourceId, key + "-B");
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight='10.5' WHERE organization_code='COMMERCIAL' AND material_code=?", key + "-B");
    var current = service.read(productId, null, WANG);
    var request = request(current, true);
    var target = current.source().nodes().stream().filter(n -> (key + "-B").equals(n.parentMaterialNo())).findFirst().orElseThrow();
    assertThat(target.sourceNetWeight()).isEqualByComparingTo("10.5");
    request.getItems().stream().filter(row -> target.sourceNodeId().equals(row.getParentSourceNodeId())).findFirst()
        .orElseThrow().setNetWeightG(new BigDecimal("9.125"));
    var saved = saveAndCheck(productId, request, WANG);
    assertThat(saved.issues()).isEmpty();
    var reread = service.read(productId, null, WANG);
    var line = reread.saved().items().stream().filter(r -> target.sourceNodeId().toString().equals(r.parentSourceNodeId())).findFirst().orElseThrow();
    assertThat(line.evidence().sourceNetWeight()).isEqualByComparingTo("10.5");
    assertThat(line.netWeightKg()).isEqualByComparingTo("0.009125");
    assertThat(TechnicalDataManufacturingRules.calculationInput(line).netWeightG()).isEqualByComparingTo("9.125");
    var change = line.evidence().netWeightChange();
    assertThat(change.beforeG()).isEqualByComparingTo("10.5");
    assertThat(change.afterG()).isEqualByComparingTo("9.125");
    assertThat(change.changedBy()).isEqualTo(101L);
    assertThat(change.changedByName()).isEqualTo("王工");
    var again = saveAndCheck(productId, request(reread, true), WANG);
    assertThat(again.saved().items()).filteredOn(r -> r.parentSourceNodeId().equals(line.parentSourceNodeId()))
        .singleElement().satisfies(r -> assertThat(r.evidence().netWeightChange()).isEqualTo(change));
    assertThat(jdbc.queryForObject("SELECT global_seg_3_theoretical_net_weight FROM lp_material_master_raw WHERE organization_code='COMMERCIAL' AND material_code=?", String.class, key + "-B")).isEqualTo("10.5");
  }

  @Test void missingDrawingNetWeightUsesMatchedU9WeightForDisplaySavingAndHistoricalVersion() {
    confirmC();
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET reference_weight=NULL,reference_weight_unit=NULL WHERE supplement_version_id=? AND resolved_material_code=?", sourceId, key + "-B");
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight='10.5' WHERE organization_code='COMMERCIAL' AND material_code=?", key + "-B");
    var current = service.read(productId, null, WANG);
    assertThat(current.source().nodes().stream().filter(row -> (key + "-B").equals(row.parentMaterialNo())))
        .hasSize(2).allSatisfy(row -> {
          assertThat(row.sourceNetWeight()).isEqualByComparingTo("10.5");
          assertThat(row.sourceNetWeightUnit()).isEqualTo("g");
        });
    var saved = saveAndCheck(productId, request(current, true), WANG);
    assertThat(saved.saved().items().stream().filter(row -> (key + "-B").equals(row.parentMaterialNo())))
        .hasSize(2).allSatisfy(row -> {
          var input = TechnicalDataManufacturingRules.calculationInput(row);
          assertThat(input.netWeightG()).isEqualByComparingTo("10.5");
          assertThat(input.grossWeightG()).isEqualByComparingTo("12");
          assertThat(row.netWeightKg()).isEqualByComparingTo("0.0105");
        });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_electronic_drawing_source_node WHERE supplement_version_id=? AND resolved_material_code=? AND reference_weight IS NOT NULL", Long.class, sourceId, key + "-B")).isZero();
    completePrice(WANG);
    var person = new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
        "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight='99' WHERE organization_code='COMMERCIAL' AND material_code=?", key + "-B");
    var historical = service.read(productId, frozen.getId(), WANG);
    assertThat(historical.saved()).isEqualTo(saved.saved());
    assertThat(historical.historical()).isTrue();
  }

  @Test void deletingDraftRawClearsCompositionAndCannotSubmitAnEmptyGapWhileFrozenSnapshotSurvivesReturn() {
    confirmC(); var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    completePrice(WANG);
    var person = new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
        "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    String fingerprint = frozen.getContentFingerprint();
    assertThat(service.read(productId, null, WANG).editable()).isFalse();
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, frozen.getId(), 101L);
    var removed = saveAndCheck(productId, request(service.read(productId, null, WANG), false), WANG);
    assertThat(removed.saved().items()).isEmpty(); assertThat(removed.issues()).isNotEmpty(); assertThat(removed.bomComposed()).isFalse();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=?", Long.class, sourceId)).isZero();
    assertThat(jdbc.queryForObject("SELECT composition_fingerprint FROM lp_quote_bom_supplement_version WHERE id=?", String.class, sourceId)).isNull();
    assertThat(repository.findVersion(frozen.getId()).orElseThrow().getContentFingerprint()).isEqualTo(fingerprint);
    assertThat(codec.manufacturing(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(saved.saved());
    assertThat(validation.validate(taskId, 101L, WANG).valid()).isFalse();
  }

  @Test void returnedUnchangedManufacturingDoesNotRebuildTheDrawingAndKeepsItsOriginalMaterialEvidence() {
    confirmC();
    var input = request(service.read(productId, null, WANG), true);
    var saved = saveAndCheck(productId, input, WANG);
    completePrice(WANG);
    var person = new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
        "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, frozen.getId(), 101L);
    jdbc.update("UPDATE lp_material_master_raw SET import_batch_id=? WHERE material_code=?", key + "-NEXT", key + "-RAW");
    var composition = jdbc.queryForObject("SELECT composition_fingerprint FROM lp_quote_bom_supplement_version WHERE id=?", String.class, sourceId);
    input.setExpectedVersion(repository.findProduct(productId).orElseThrow().getRowVersion());
    var unchanged = saveAndCheck(productId, input, WANG);
    assertThat(unchanged.saved()).isEqualTo(saved.saved());
    assertThat(unchanged.issues()).isEmpty();
    assertThat(jdbc.queryForObject("SELECT composition_fingerprint FROM lp_quote_bom_supplement_version WHERE id=?", String.class, sourceId)).isEqualTo(composition);
    assertThat(validation.validate(taskId, 101L, WANG).issues()).isEmpty();
    versions.freeze(repository.lockProduct(productId).orElseThrow(), person, unchanged.expectedVersion(), 101L);
    assertThat(codec.manufacturing(repository.findVersion(frozen.getId()).orElseThrow())).isEqualTo(saved.saved());
  }

  @Test void authorizationOriginSpoofingAndDuplicateParentAreRejectedAndAdminCannotWrite() {
    var state = service.read(productId, null, WANG);
    assertThat(service.read(productId, null, LI).editable()).isFalse();
    assertThatThrownBy(() -> saveAndCheck(productId, request(state, true), LI)).hasMessageContaining("未分派给本人");
    var duplicate = request(state, true); duplicate.setItems(List.of(duplicate.getItems().getFirst(), duplicate.getItems().getFirst()));
    assertThatThrownBy(() -> saveAndCheck(productId, duplicate, WANG)).hasMessageContaining("只能补一种原材料");
    var forged = request(state, true); forged.getItems().getFirst().unknown("netWeightKg", "0.001");
    assertThatThrownBy(() -> saveAndCheck(productId, forged, WANG)).hasMessageContaining("来源字段");
    assertThatThrownBy(() -> saveAndCheck(productId, request(state, true), ADMIN)).hasMessageContaining("未分派");
    var saved = saveAndCheck(productId, request(state, true), WANG);
    assertThat(repository.findVersion(saved.versionId()).orElseThrow().getUpdatedBy()).isEqualTo(101L);
    assertThat(jdbc.queryForObject("SELECT assignee_user_id FROM lp_quote_tech_module WHERE product_id=? AND module_type='MANUFACTURING'", Long.class, productId)).isEqualTo(101L);
  }

  @Test void quoteViewerCanReadUnassignedManufacturingRowsWithoutCreatingTasksOrVersions() {
    jdbc.update("UPDATE lp_quote_tech_product SET active_flag=0,active_lock_key=NULL WHERE id=?", productId);
    jdbc.update("UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL WHERE id=?", taskId);
    var before = jdbc.queryForMap("SELECT (SELECT COUNT(*) FROM lp_quote_tech_task) tasks, (SELECT COUNT(*) FROM lp_quote_tech_data_version) versions, (SELECT COUNT(*) FROM lp_quote_bom_preparation_record) preparations");
    for (int attempt = 0; attempt < 2; attempt++) {
      var viewed = service.readQuote(itemId, "2026-09", ADMIN);
      assertThat(viewed.productId()).isNull(); assertThat(viewed.saved()).isNull();
      assertThat(viewed.editable()).isFalse(); assertThat(viewed.historical()).isFalse();
      assertThat(viewed.source().sourceVersionId()).isEqualTo(sourceId);
      assertThat(viewed.source().nodes()).extracting(node -> node.state().name())
          .containsExactly("U9_READY", "MISSING_RAW", "MISSING_RAW", "SUPPLY_NEEDED");
      assertThat(viewed.source().nodes().get(1).parentMaterialNo()).isEqualTo(key + "-B");
    }
    assertThat(service.readQuote(itemId, "2026-10", ADMIN).source().sourceVersionId()).isNull();
    assertThat(jdbc.queryForMap("SELECT (SELECT COUNT(*) FROM lp_quote_tech_task) tasks, (SELECT COUNT(*) FROM lp_quote_tech_data_version) versions, (SELECT COUNT(*) FROM lp_quote_bom_preparation_record) preparations")).isEqualTo(before);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void currentPriceCheckDoesNotReadThePreviousSubmissionWhenPriceIsNoLongerAssigned(boolean returned) {
    confirmC();
    saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    completePrice(WANG);
    var person = new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
        "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
    var first = versions.freeze(repository.lockProduct(productId).orElseThrow(), person,
        repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    recordSubmission(first, "[\"DRAWING_BOM\",\"MANUFACTURING\",\"PRICE\"]");
    if (returned) {
      jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='RETURNED' WHERE technical_version_id=?", first.getId());
      jdbc.update("UPDATE lp_quote_tech_data_version SET version_status='RETURNED' WHERE id=?", first.getId());
    }
    versions.restore(repository.lockProduct(productId).orElseThrow(), person, first.getId(), 101L);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=0, module_status='NOT_REQUIRED', source_availability='AVAILABLE', current_version_id=NULL,
          assignee_user_id=NULL, assignee_name=NULL WHERE product_id=? AND module_type='PRICE'
        """, productId);
    sqlSession.clearCache();
    var previous = priceEntry.get(productId, null, WANG);
    assertThat(previous.historical()).isTrue();
    assertThat(previous.requirements()).isNull();
    var result = checkCommitted(productId, WANG);
    if (returned) {
      assertThat(result.issues()).isEmpty();
      assertThat(result.checked()).isTrue();
    } else {
      // 原提交仍在用且未发布的同一原料，必须给出这一行的真实问题。
      assertThat(result.checked()).isFalse();
      assertThat(result.issues()).singleElement().asString().contains(key + "-RAW", "尚未形成可用价格");
    }
    assertThat(priceEntry.get(productId, first.getId(), WANG).content()).isEqualTo(previous.content());
  }

  private void recordSubmission(QuoteTechDataVersion frozen, String modules) {
    var snapshot = codec.versionContentJson(frozen, codec.readReferenceSnapshot(frozen.getReferenceSnapshotJson()), List.of(), List.of(), List.of());
    jdbc.update("""
        INSERT INTO lp_quote_tech_submission(task_id,product_id,technical_version_id,submission_round,request_id,
          expected_task_version,expected_product_version,content_schema_version,content_fingerprint,content_snapshot_json,
          summary_json,assignee_user_id,submitted_by,prepared_at,submission_status,module_types_json)
        VALUES(?,?,?,1,?,0,0,2,?,?,'[]',101,101,NOW(),'PREPARED',?)
        """,taskId,productId,frozen.getId(),key,frozen.getContentFingerprint(),snapshot,modules);
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='SENDING' WHERE technical_version_id=?",frozen.getId());
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='SENT',sent_at=NOW() WHERE technical_version_id=?",frozen.getId());
    jdbc.update("UPDATE lp_quote_tech_data_version SET version_status='SUBMITTED' WHERE id=?",frozen.getId());
  }

  @Test void adminCanInspectSavedManufacturingAndFrozenSubmissionsRemainHistorical() {
    confirmC();
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    completePrice(WANG);
    var inspected = service.readQuote(itemId, "2026-09", ADMIN);
    assertThat(inspected.saved()).isEqualTo(saved.saved());
    assertThat(inspected.editable()).isFalse();
    assertThat(moduleMapper.selectByTaskId(taskId).stream().filter(row -> Set.of("DRAWING_BOM", "MANUFACTURING", "PRICE").contains(row.getModuleType())))
        .allSatisfy(row -> assertThat(row.getModuleStatus()).as(row.getModuleType() + ": " + row.getLastValidationMessage()).isEqualTo("READY"));
    var person = new Recipient(1L, taskId, 1, 101L, "王工", "wang", "FILL", List.of("DRAWING_BOM", "MANUFACTURING", "PRICE"), 1L,
        "todo", "CONFIRMED", "OPEN", null, "工程部", "leader", "王总", null, 0, 0, null, true, null, null, "T-TEST", null);
    var frozen = versions.freeze(repository.lockProduct(productId).orElseThrow(), person, repository.findProduct(productId).orElseThrow().getRowVersion(), 101L);
    recordSubmission(frozen, "[\"DRAWING_BOM\",\"MANUFACTURING\"]");
    var viewed = service.readQuote(itemId, "2026-09", ADMIN);
    assertThat(viewed.versionId()).isEqualTo(frozen.getId());
    assertThat(viewed.editable()).isFalse(); assertThat(viewed.historical()).isTrue();
    assertThat(viewed.saved()).isEqualTo(saved.saved());
    assertThat(viewed.saved().items()).allSatisfy(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(key + "-RAW");
      assertThat(row.netLengthMm()).isEqualByComparingTo("120");
      assertThat(row.grossWeightKg()).isEqualByComparingTo("0.012");
    });
    var deniedSave = request(saved, true); deniedSave.setExpectedVersion(viewed.expectedVersion());
    assertThatThrownBy(() -> saveAndCheck(productId, deniedSave, ADMIN)).hasMessageContaining("未分派");
  }

  @Test void quoteManufacturingReadKeepsActorBusinessUnitAndMonthBoundaries() {
    assertThatThrownBy(() -> service.readQuote(itemId, "2026-09", WANG)).hasMessageContaining("无权");
    assertThatThrownBy(() -> service.readQuote(itemId, "2026-09", new TechnicalDataActor(1L,"OA",Set.of("*:*:*"),1L))).hasMessageContaining("无权");
    assertThatThrownBy(() -> service.readQuote(itemId, "invalid", ADMIN)).hasMessageContaining("YYYY-MM");
    var viewer = new TechnicalDataActor(2L,"报价员",Set.of("ingest:quote:cost-run:execute"));
    assertThatThrownBy(() -> service.readQuote(itemId, "2026-09", viewer)).hasMessageContaining("业务单元");
    var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("viewer","unused",List.of());
    auth.setDetails(java.util.Map.of("businessUnitType","HOUSEHOLD"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    try { assertThatThrownBy(() -> service.readQuote(itemId, "2026-09", viewer)).hasMessageContaining("无权访问"); }
    finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
  }

  @Test void fulfilledFormalRequirementStopsConsumingRetainedTechnicalDraft() {
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    var module = moduleMapper.selectByTaskId(taskId).stream().filter(row -> "MANUFACTURING".equals(row.getModuleType())).findFirst().orElseThrow();
    module.setRequiredFlag(0); module.setSourceAvailability("AVAILABLE"); module.setModuleStatus("NOT_REQUIRED");
    moduleMapper.updateById(module);
    assertThat(manufacturingBom.load(contexts.load(itemId, "COMMERCIAL", "210", "2026-09"))).isEmpty();
    var viewed = service.read(productId, null, WANG);
    assertThat(viewed.editable()).isFalse(); assertThat(viewed.issues()).isEmpty();
    assertThat(viewed.saved()).isEqualTo(saved.saved());
  }

  @Test void monthlyManufacturingPreviewKeepsGramPurchasesAndKilogramScrapInTheirActualUnits() {
    String scrap = key + "-SCRAP";
    jdbc.update("UPDATE lp_material_master_raw SET unit='克' WHERE material_code=? AND organization_code='COMMERCIAL'", key + "-RAW");
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
        + "VALUES('210',?,'gram purchase','克',0.066,0,'MPP12-S','2026-09-01','2027-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",key+"-RAW");
    jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) "
        + "VALUES('COMMERCIAL','2026-09',?,'kg scrap','FIXED',5,'{}','IMPORT','2026-09',?,'MPP12',NOW(),'MPP12',NOW())",scrap,"e".repeat(64));
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,?,'克',1,'COMMERCIAL',NOW(),NOW())",key+"-RAW",scrap);
    confirmC();
    var saved = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    assertThat(saved.issues()).isEmpty();
    var source = jdbc.queryForMap("SELECT path,qty_per_top FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND material_code=? ORDER BY line_no LIMIT 1",sourceId,key+"-B");
    var date = LocalDateTime.of(2026,9,24,12,0);
    var parent = new BomCostingRow(); parent.setOaNo(key); parent.setOaFormItemId(itemId); parent.setTopProductCode(key);
    parent.setMaterialCode(key+"-B"); parent.setMaterialName("technical parent"); parent.setUnit("只"); parent.setPath(source.get("path").toString());
    parent.setQtyPerTop((BigDecimal)source.get("qty_per_top")); parent.setQtyPerParent(parent.getQtyPerTop()); parent.setPriceOrgCode("210");
    parent.setMaterialOrganizationCode("COMMERCIAL"); parent.setBusinessUnitType("COMMERCIAL"); parent.setPeriodMonth("2026-09");
    parent.setBuildBatchId(key); parent.setBuiltAt(date); parent.setAsOfDate(date.toLocalDate()); parent.setBomPurpose("主制造");
    parent.setIsCostingRow(1); parent.setRawVersionEffectiveFrom(date.toLocalDate()); parent.setSubtreeCostRequired(1);
    parent.setSettlementRowType("MAKE_PARENT"); parent.setShapeAttr("制造件"); parent.setLevel(1); costingRows.insert(parent);
    var plan = new com.sanhua.marketingcost.dto.priceprepare.PricePreparePlanItem(); plan.setBomRow(parent);
    plan.setMaterialCode(parent.getMaterialCode()); plan.setItemType("MAKE"); plan.setStatus("READY");
    var scenario = com.sanhua.marketingcost.service.PricePrepareScenarioContext.oaLocked(itemId,"210");
    var calculated = monthlyManufacturing.calculate(key,"COMMERCIAL","2026-09",date,scenario,plan);
    assertThat(calculated.getStatus()).as(calculated.getMessage()).isEqualTo("READY");
    assertThat(calculated.getUnitPrice()).isEqualByComparingTo("0.782");
    assertThat(calculated.getAmount()).isEqualByComparingTo("3.128");
    var uses = scenario.monthlyPrices().get().plan().uses();
    assertThat(uses).hasSize(2);
    var rawUse = uses.stream().filter(use -> use.request().family().materialCode().equals(key+"-RAW")).findFirst().orElseThrow();
    var scrapUse = uses.stream().filter(use -> use.request().family().materialCode().equals(scrap)).findFirst().orElseThrow();
    assertThat(rawUse.request().family().unit()).isEqualTo("克");
    assertThat(rawUse.cumulativeQuantity()).isEqualByComparingTo("48");
    assertThat(scrapUse.request().family().unit()).isEqualTo("KG");
    assertThat(scrapUse.cumulativeQuantity()).isEqualByComparingTo("0.008");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?)",Integer.class,key+"-RAW",scrap)).isZero();
  }

  private void createProduct(Long formId, String oaNo) {
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,customer_drawing,business_unit_type) VALUES(?,?,?,'COMMERCIAL')", formId, key, key);
    itemId = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=? AND material_no=?", Long.class, formId, key);
    var preparation = new QuoteBomPreparationRecord();
    preparation.setOaFormId(formId); preparation.setOaFormItemId(itemId); preparation.setOaNo(oaNo);
    preparation.setQuoteProductCode(key); preparation.setProductType("NON_BARE");
    preparation.setCostPeriodMonth("2026-09"); preparation.setPriceOrgCode("210"); preparation.setMaterialOrganizationCode("COMMERCIAL");
    preparation.setPreparationStatus("NEED_TECH"); preparation.setActiveFlag(1); preparation.setElectronicWorkflowVersion(0);
    preparations.insert(preparation);
    var task = new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(formId); task.setOaFormItemId(itemId);
    task.setOaNo(oaNo); task.setAccountingMonth("2026-09"); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210");
    task.setAssigneeUserId(101L); task.setAssigneeName("王工"); taskId = persistence.createTask(task).getId();
    var product = new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(itemId); product.setQuoteNo(oaNo);
    product.setAccountingMonth("2026-09"); product.setContentSchemaVersion(2); product.setMaterialNo(key);
    product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{\"sourceModel\":\"OA-MODEL\"}");
    productId = persistence.createProduct(product).getId();
    for (String type : TechnicalDataModuleType.orderedCodes()) {
      boolean required = Set.of("DRAWING_BOM", "MANUFACTURING", "PROFILE").contains(type);
      var module = new QuoteTechModule(); module.setProductId(productId); module.setModuleType(type);
      module.setRequiredFlag(required ? 1 : 0); module.setModuleStatus(required ? "PENDING" : "NOT_REQUIRED");
      module.setSourceAvailability(required ? "MISSING" : "AVAILABLE"); module.setSourceReference("TEST-U9-NOT-FOUND");
      module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("实际缺失原料关系");
      module.setEntryMode(required ? "MANUAL" : "NONE"); module.setAssigneeUserId("PROFILE".equals(type) ? 102L : 101L);
      module.setAssigneeName("PROFILE".equals(type) ? "李工" : "王工"); persistence.createModule(module);
    }
  }

  @Test void sameManufacturedComponentIsOfferedFromSiblingWithoutCopyingOtherComponentsOrWritingOnRead() throws Exception {
    confirmC();
    var first = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    long originalProduct = productId;
    String originalKey = key;
    createSibling();
    var before = jdbc.queryForMap("SELECT (SELECT COUNT(*) FROM lp_quote_tech_data_version) versions, (SELECT COUNT(*) FROM lp_quote_bom_supplement_detail) details");
    var response = service.read(productId, null, WANG);
    var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(response);
    assertThat(json.path("reusedItems").size()).as("共同制造件应自动带出，其他制造件仍待填写").isEqualTo(1);
    assertThat(json.path("reusedItems").get(0).path("sourceProductId").asLong()).isEqualTo(originalProduct);
    assertThat(json.path("reusedItems").get(0).path("rawMaterialNo").asText()).isEqualTo(originalKey + "-RAW");
    assertThat(jdbc.queryForMap("SELECT (SELECT COUNT(*) FROM lp_quote_tech_data_version) versions, (SELECT COUNT(*) FROM lp_quote_bom_supplement_detail) details")).isEqualTo(before);
    assertThat(codec.manufacturing(repository.findVersion(first.versionId()).orElseThrow())).isEqualTo(first.saved());
    var reference = response.reusedItems().getFirst();
    var input = new TechnicalDataManufacturingSaveRequest.Item();
    input.setParentSourceNodeId(reference.parentSourceNodeId()); input.setRawMaterialNo(reference.rawMaterialNo());
    input.setGrossWeightKg(reference.grossWeightKg()); input.setNetLengthMm(reference.netLengthMm());
    input.setReuseReference(reference.sourceReference());
    var write = request(response, false); write.setItems(List.of(input));
    var partial = saveAndCheck(productId, write, WANG);
    assertThat(partial.saved().items()).singleElement().satisfies(row -> {
      assertThat(row.sourceVersionId()).isEqualTo(sourceId);
      assertThat(row.sourceReference()).isEqualTo(reference.sourceReference());
      assertThat(row.grossWeightKg()).isEqualByComparingTo("0.012");
    });
    assertThat(partial.reusedItems()).isEmpty();
    assertThat(partial.issues()).isNotEmpty(); // 不同制造件仍须有自己的原料资料。
    input.setReuseReference(null);
    var other = new TechnicalDataManufacturingSaveRequest.Item();
    other.setParentSourceNodeId(response.source().nodes().stream().filter(row -> row.state() == TechnicalDataManufacturingSourceQuery.State.MISSING_RAW
        && !row.sourceNodeId().equals(reference.parentSourceNodeId())).findFirst().orElseThrow().sourceNodeId());
    other.setRawMaterialNo(originalKey + "-RAW"); other.setGrossWeightKg(new BigDecimal("0.013")); other.setNetLengthMm(BigDecimal.TEN);
    var complete = request(partial, false); complete.setItems(List.of(input, other));
    var result = saveAndCheck(productId, complete, WANG);
    assertThat(result.issues()).isEmpty(); assertThat(result.bomComposed()).isTrue();
    assertThat(result.saved().items()).hasSize(2);
    assertThat(result.saved().items().getFirst().sourceReference()).isEqualTo(reference.sourceReference());
    var child = jdbc.queryForMap("SELECT qty_per_top,qty_per_parent FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND node_source_type='TECH_RAW' AND parent_code=?", sourceId, originalKey + "-B");
    assertThat((BigDecimal) child.get("qty_per_parent")).isEqualByComparingTo("0.012");
    assertThat((BigDecimal) child.get("qty_per_top")).isEqualByComparingTo("0.108"); // 本产品 9 件，而原产品为 4/3 件。
    assertThat(codec.manufacturing(repository.findVersion(first.versionId()).orElseThrow())).isEqualTo(first.saved());
    assertThat(repository.findProduct(productId).orElseThrow().getEffectiveVersionId()).isNull();

  }

  @Test void siblingReuseRejectsChangedSourceAndHidesAnotherPersonsDraft() throws Exception {
    confirmC();
    var original = saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    long ownerId = productId;
    createSibling();
    var response = service.read(productId, null, WANG);
    var reference = response.reusedItems().getFirst();
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=102 WHERE product_id=? AND module_type='MANUFACTURING'", ownerId);
    sqlSession.clearCache(); // 下一次 HTTP 读取使用新会话；直接 SQL 造变更不能保留测试会话缓存。
    assertThat(service.read(productId, null, WANG).reusedItems()).isEmpty();
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=101 WHERE product_id=? AND module_type='MANUFACTURING'", ownerId);
    sqlSession.clearCache(); // 下一次 HTTP 读取使用新会话；直接 SQL 造变更不能保留测试会话缓存。
    jdbc.update("UPDATE lp_quote_tech_data_version SET manufacturing_json=JSON_SET(manufacturing_json,'$.items[0].grossWeightKg',0.02,'$.items[0].quantityPerParent',0.02) WHERE id=?", original.versionId());
    sqlSession.clearCache(); // 下一次 HTTP 读取使用新会话；直接 SQL 造变更不能保留测试会话缓存。
    var input = new TechnicalDataManufacturingSaveRequest.Item();
    input.setParentSourceNodeId(reference.parentSourceNodeId()); input.setRawMaterialNo(reference.rawMaterialNo());
    input.setGrossWeightKg(reference.grossWeightKg()); input.setNetLengthMm(reference.netLengthMm()); input.setReuseReference(reference.sourceReference());
    var write = request(response, false); write.setItems(List.of(input));
    assertThatThrownBy(() -> saveAndCheck(productId, write, WANG)).hasMessageContaining("引用的制造件资料已变化");
    assertThat(service.read(productId, null, WANG).saved()).isNull();
    assertThat(service.read(productId, null, WANG).reusedItems()).isEmpty(); // 同一制造件不同用量，不能任取一行。
  }

  @Test void siblingReuseRequiresMatchingNetWeightAndLiveSource() throws Exception {
    confirmC(); saveAndCheck(productId, request(service.read(productId, null, WANG), true), WANG);
    long ownerId = productId, ownerSource = sourceId;
    createSibling();
    assertThat(service.read(productId, null, WANG).reusedItems()).hasSize(1);
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET reference_weight=11 WHERE supplement_version_id=? AND source_sequence='2'", sourceId);
    sqlSession.clearCache(); // 下一次 HTTP 读取使用新会话；直接 SQL 造变更不能保留测试会话缓存。
    assertThat(service.read(productId, null, WANG).reusedItems()).isEmpty();
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET reference_weight=10 WHERE supplement_version_id=? AND source_sequence='2'", sourceId);
    sqlSession.clearCache(); // 下一次 HTTP 读取使用新会话；直接 SQL 造变更不能保留测试会话缓存。
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=99 WHERE supplement_version_id=? AND source_sequence='2'", ownerSource);
    sqlSession.clearCache(); // 下一次 HTTP 读取使用新会话；直接 SQL 造变更不能保留测试会话缓存。
    assertThat(service.read(productId, null, WANG).reusedItems()).isEmpty();
  }


  private void createSibling() throws Exception {
    Long formId = repository.findTask(taskId).orElseThrow().getOaFormId();
    String originalKey = key;
    key += "-NEXT";
    material(key, key, "制造件", "只");
    material(key + "-A", key + "-DA", "采购件", "只");
    material(key + "-B", key + "-DB", "制造件", "只");
    createProduct(formId, jdbc.queryForObject("SELECT oa_no FROM oa_form WHERE id=?", String.class, formId));
    sourceId = attachHistoricalDrawing();
    confirmC();
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET resolved_material_code=?,drawing_code=?,qty=9 WHERE supplement_version_id=? AND source_sequence='2'", originalKey + "-B", originalKey + "-DB", sourceId);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"MANUFACTURE", "OUTSOURCE", "PURCHASE"})
  void technicianClassifiesUnmappedDrawingAndBuildsOnlyItsChosenBranch(String mode) {
    var before = service.read(productId, null, WANG);
    var target = before.source().nodes().stream().filter(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.SUPPLY_NEEDED).findFirst().orElseThrow();
    var input = new TechnicalDataManufacturingApplicationService.SupplyRequest(before.expectedVersion(), sourceId,
        before.source().fingerprint(), target.sourceNodeId(), mode, key + "-NEW");
    var classified = service.saveSupply(productId, input, WANG);
    assertThat(classified.saved().supplies()).singleElement().satisfies(s -> {
      assertThat(s.mode()).isEqualTo(mode); assertThat(s.itemNo()).isEqualTo(key + "-NEW"); assertThat(s.catalogMatched()).isFalse();
    });
    assertThat(jdbc.queryForObject("SELECT resolved_material_code FROM lp_electronic_drawing_source_node WHERE id=?",String.class,target.sourceNodeId())).isNull();
    assertThatThrownBy(() -> httpBoundary(() -> service.saveSupply(productId, input, WANG))).hasMessageContaining("刷新");
    var saved = saveAndCheck(productId, request(classified,true), WANG);
    assertThat(saved.issues()).isEmpty(); assertThat(saved.bomComposed()).isTrue();
    assertThat(saved.saved().supplies()).isEqualTo(classified.saved().supplies());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND node_source_type='TECH_RAW' AND source_electronic_node_id=?",
        Integer.class,sourceId,target.sourceNodeId())).isEqualTo("PURCHASE".equals(mode)?0:1);
    assertThat(costingSubmissions.hasPendingSubmissions(repository.findTask(taskId).orElseThrow().getOaFormId(), itemId)).isTrue();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"MANUFACTURE,原材料加工,KG", "MANUFACTURE,毛坯加工,件",
      "OUTSOURCE,原材料加工,KG", "OUTSOURCE,毛坯加工,件"})
  void drawingChoiceAndManualWeightsSaveTogetherAndRollbackTogether(String mode, String processType, String unit) {
    var before = service.read(productId, null, WANG);
    var target = before.source().nodes().stream().filter(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.SUPPLY_NEEDED)
        .findFirst().orElseThrow();
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET reference_weight=NULL WHERE id=?", target.sourceNodeId());
    sqlSession.clearCache();
    var current = service.read(productId, null, WANG);
    var raw = new TechnicalDataManufacturingSaveRequest.Item();
    raw.setParentSourceNodeId(target.sourceNodeId());
    raw.setRawMaterialDrawingNo(key + "-TECH-D");
    raw.setRawMaterialModel(key + "-TECH-M");
    raw.setRawMaterialNo(key + "-MANUAL-RAW"); raw.setRawUnit(unit); raw.setProcessType(processType);
    raw.setGrossWeightKg(new BigDecimal("0.005")); raw.setNetWeightG(BigDecimal.TEN);
    String scrapCode = key + "-MANUAL-SCRAP";
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-09','FINANCE',?,?,'kg',1,'COMMERCIAL',NOW(),NOW())",raw.getRawMaterialNo(),scrapCode);
    raw.setScrapMaterialNo(scrapCode);
    var input = new TechnicalDataManufacturingApplicationService.SupplyRequest(current.expectedVersion(), sourceId,
        current.source().fingerprint(), target.sourceNodeId(), mode, target.drawingNo(), raw);
    assertThatThrownBy(() -> httpBoundary(() -> service.saveSupply(productId, input, WANG))).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(service.read(productId, null, WANG).source().fingerprint()).isEqualTo(current.source().fingerprint());
    raw.setGrossWeightKg(new BigDecimal("0.012"));
    var saved = httpBoundary(() -> service.saveSupply(productId, input, WANG)).saved();
    assertThat(saved.supplies()).singleElement().satisfies(supply -> assertThat(supply.mode()).isEqualTo(mode));
    assertThat(saved.items()).singleElement().satisfies(row -> {
      assertThat(row.rawMaterialNo()).isEqualTo(key + "-MANUAL-RAW");
      assertThat(row.rawMaterialDrawingNo()).isEqualTo(key + "-TECH-D");
      assertThat(row.evidence().rawMaterialModel()).isEqualTo(key + "-TECH-M");
      assertThat(row.netLengthMm()).isNull();
      assertThat(row.evidence().processType()).isEqualTo(processType);
      assertThat(row.quantityPerParent()).isEqualByComparingTo("毛坯加工".equals(processType) ? "1" : "0.012");
      assertThat(row.netWeightKg()).isEqualByComparingTo("0.010");
      assertThat(row.grossWeightKg()).isEqualByComparingTo("0.012");
      assertThat(row.evidence().manualRaw() && !row.evidence().manualScrap() && row.evidence().manualNetWeight()).isTrue();
      assertThat(row.evidence().scrapMappings()).singleElement().satisfies(scrap -> assertThat(scrap.materialNo()).isEqualTo(key + "-MANUAL-SCRAP"));
    });
  }

  @Test void unnumberedDrawingUsesItsDescriptionOnlyAfterTechnicianChoosesSupply() {
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,material_model,shape_attr,unit,
          organization_code,main_category_code,active_flag,source_type,import_batch_id)
        VALUES(?,'其他零件','金丝 · HD2-30','采购件','件','COMMERCIAL','301',1,'U9_API',?)
        """,key+"-OTHER",key);
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET drawing_code='/',source_name='金丝',material='HD2-30' WHERE supplement_version_id=? AND source_sequence='4'", sourceId);
    sqlSession.clearCache();
    var before = service.read(productId, null, WANG);
    var target = before.source().nodes().stream().filter(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.SUPPLY_NEEDED).findFirst().orElseThrow();
    var input = new TechnicalDataManufacturingApplicationService.SupplyRequest(before.expectedVersion(), sourceId,
        before.source().fingerprint(), target.sourceNodeId(), "PURCHASE", null);
    var classified = service.saveSupply(productId, input, WANG);
    assertThat(classified.saved().supplies()).singleElement().satisfies(s -> {
      assertThat(s.itemNo()).isEqualTo("金丝 · HD2-30");
      assertThat(s.catalogMatched()).isFalse();
    });
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"千克,,0.000728", "克,,0.728", "米,0.125,0.25",
      "升,0.03,0.06", "毫升,0.4,0.8", "平方米,0.0123,0.0246", "卷,0.000037,0.000074"})
  void unlistedDrawingPurchasesUseOnePieceBasisAndKeepTheOriginalCount(String unit, BigDecimal perPiece, String actual) {
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=2,reference_weight=0.364,reference_weight_unit='g' WHERE supplement_version_id=? AND source_sequence='4'", sourceId);
    sqlSession.clearCache();
    var before = service.read(productId, null, WANG);
    var target = before.source().nodes().stream().filter(n -> n.state() == TechnicalDataManufacturingSourceQuery.State.SUPPLY_NEEDED).findFirst().orElseThrow();
    var input = new TechnicalDataManufacturingApplicationService.SupplyRequest(before.expectedVersion(), sourceId,
        before.source().fingerprint(), target.sourceNodeId(), "PURCHASE", key + "-NEW", null, null, unit, perPiece);
    var classified = service.saveSupply(productId, input, WANG);
    var saved = saveAndCheck(productId, request(classified,true), WANG);
    assertThat(saved.issues()).isEmpty();
    assertThat(saved.bomComposed()).isTrue();
    assertThat(service.read(productId, null, WANG).saved().supplies()).singleElement().satisfies(supply -> {
      assertThat(supply.unit()).isEqualTo(unit);
      assertThat(supply.quantityPerParent()).isEqualByComparingTo(actual);
    });
    assertThat(jdbc.queryForObject("SELECT qty_per_parent FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND source_electronic_node_id=? AND unit=?",
        BigDecimal.class, sourceId,target.sourceNodeId(),unit)).isEqualByComparingTo(actual);
    assertThat(jdbc.queryForObject("SELECT qty FROM lp_electronic_drawing_source_node WHERE id=? AND quantity_unit IS NULL",
        BigDecimal.class,target.sourceNodeId())).isEqualByComparingTo("2");
  }

  @Test void galleryQuotationOwnsRecipeIncludingUnlistedModelAndTechnicalCannotOverwriteIt() {
    String first = key.toUpperCase(java.util.Locale.ROOT) + "-B";
    String second = key.toUpperCase(java.util.Locale.ROOT) + "-X";
    String recipe = first + ":" + second + "=25%";
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET source_name='环氧',drawing_code='/',material=?,match_status='AMBIGUOUS',qty=3 WHERE supplement_version_id=? AND source_sequence='4'", recipe, sourceId);
    String code = key + "-RESIN";
    material(code, key + "-RESIN-D", "采购件", "kg");
    jdbc.update("UPDATE lp_material_master_raw SET material_spec=? WHERE material_code=? AND organization_code='COMMERCIAL'", first, code);
    sqlSession.clearCache();
    var before = service.read(productId, null, WANG);
    var recipeRow = before.source().nodes().stream().filter(n -> "4".equals(n.sourceSequence())).findFirst().orElseThrow();
    assertThat(recipeRow.state().name()).isEqualTo("WAIT_FINANCE");
    assertThat(recipeRow.recipeComponents()).isEmpty();
    assertThatThrownBy(() -> httpBoundary(() -> service.recipeTarget(productId, before.expectedVersion(), sourceId,
        before.source().fingerprint(), recipeRow.sourceNodeId(), WANG))).hasMessageContaining("报价员");
    assertThatThrownBy(() -> httpBoundary(() -> service.recipeTarget(productId, before.expectedVersion(), sourceId,
        before.source().fingerprint(), recipeRow.sourceNodeId(), LI))).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> httpBoundary(() -> service.recipeTarget(productId, before.expectedVersion(), sourceId,
        "obsolete", recipeRow.sourceNodeId(), WANG))).hasMessageContaining("刷新");
    var inputs = List.of(new Entry(first, code, new BigDecimal("0.020"), "kg"),
        new Entry(second, null, new BigDecimal("0.007"), "kg"));
    var technical = new TechnicalDataManufacturingApplicationService.SupplyRequest(before.expectedVersion(), sourceId,
        before.source().fingerprint(), recipeRow.sourceNodeId(), "RECIPE", null, null, inputs);
    assertThatThrownBy(() -> httpBoundary(() -> service.saveSupply(productId, technical, WANG))).hasMessageContaining("报价员");

    jdbc.update("INSERT INTO sys_user(user_name,nick_name,password,create_time,update_time) VALUES(?,?,'test',NOW(),NOW())", key, key);
    var login = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(key, null,
        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ingest:quote:cost-run:execute")));
    login.setDetails(java.util.Map.of("businessUnitType", "COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(login);
    var state = resolution.state(itemId, "2026-09");
    var parent = state.items().stream().filter(n -> "4".equals(n.sourceSequence())).findFirst().orElseThrow();
    assertThat(parent.recipeComponents()).extracting(c -> c.materialNo()).containsExactly(code, null);
    assertThat(parent.recipeComponents()).allMatch(c -> c.quantityPerParent() == null);
    var invalid = new ElectronicDrawingRecipeUsageRequest(state.taskVersion(), sourceId, List.of(
        new ElectronicDrawingRecipeUsageRequest.Group(parent.sourceNodeId(),
            List.of(inputs.getFirst(), new Entry(second, null, BigDecimal.ONE)))));
    assertThatThrownBy(() -> httpBoundary(() -> corrections.saveRecipeUsage(itemId, invalid, "2026-09"))).hasMessageContaining("单位");
    var input = new ElectronicDrawingRecipeUsageRequest(state.taskVersion(), sourceId, List.of(
        new ElectronicDrawingRecipeUsageRequest.Group(parent.sourceNodeId(), inputs)));
    var saved = httpBoundary(() -> corrections.saveRecipeUsage(itemId, input, "2026-09"));
    assertThat(saved.sourceVersionId()).isNotEqualTo(sourceId);
    assertThatThrownBy(() -> httpBoundary(() -> corrections.saveRecipeUsage(itemId, input, "2026-09"))).hasMessageContaining("刷新");
    var group = saved.items().stream().filter(n -> "4".equals(n.sourceSequence())).findFirst().orElseThrow();
    assertThat(group.processingState()).isEqualTo("DRAWING_READY");
    assertThat(group.recipeComponents()).extracting(c -> c.priceKey()).containsExactly(code, "DRAW-P:" + second);
    assertThat(group.recipeComponents().getLast().quantityPerParent()).isEqualByComparingTo("0.007");
    var updated = service.read(productId, null, WANG);
    assertThat(updated.source().nodes()).allMatch(row -> row.recipeComponents().isEmpty());
    var complete = saveAndCheck(productId, request(updated, true), WANG);
    assertThat(complete.issues()).isEmpty();
    assertThat(complete.bomComposed()).isTrue();
    assertThat(jdbc.queryForObject("SELECT qty_per_top FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND material_code=?", BigDecimal.class, saved.sourceVersionId(), code)).isEqualByComparingTo("0.060");
    assertThat(jdbc.queryForObject("SELECT qty_per_top FROM lp_quote_bom_supplement_detail WHERE supplement_version_id=? AND material_code=?", BigDecimal.class, saved.sourceVersionId(), "DRAW-P:" + second)).isEqualByComparingTo("0.021");
    assertThat(jdbc.queryForObject("SELECT material FROM lp_electronic_drawing_source_node WHERE id=?", String.class, recipeRow.sourceNodeId())).isEqualTo(recipe);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_electronic_drawing_source_node WHERE supplement_version_id=? AND parent_source_sequence='4'", Integer.class, sourceId)).isZero();
  }

  private void confirmC() {
    material(key + "-C", key + "-DC", "采购件", "只");
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('210',?,'purchased','只',10,0,'TEST','2026-09-01','2027-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", key + "-C");
    Long node = jdbc.queryForObject("SELECT id FROM lp_electronic_drawing_source_node WHERE supplement_version_id=? AND source_sequence='4'", Long.class, sourceId);
    assertThat(sourceNodes.updateResolution(node, "UNMATCHED", "MANUALLY_SELECTED", key + "-C", "FINANCE", LocalDateTime.now())).isTrue();
  }

  private TechnicalDataManufacturingSaveRequest request(TechnicalDataManufacturingResponse state, boolean fill) {
    var request = new TechnicalDataManufacturingSaveRequest(); request.setExpectedVersion(state.expectedVersion());
    request.setSourceVersionId(state.source().sourceVersionId()); request.setSourceFingerprint(state.source().fingerprint());
    request.setItems(fill ? state.source().nodes().stream().filter(row -> row.state() == TechnicalDataManufacturingSourceQuery.State.MISSING_RAW).map(row -> {
      var item = new TechnicalDataManufacturingSaveRequest.Item(); item.setParentSourceNodeId(row.sourceNodeId()); item.setRawMaterialNo(key + "-RAW");
      item.setNetLengthMm(new BigDecimal("120")); item.setGrossWeightKg(new BigDecimal("0.012")); return item;
    }).toList() : List.of());
    return request;
  }

  private void material(String code, String drawing, String shape, String unit) {
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,drawing_no,material_name,shape_attr,unit,organization_code,import_batch_id,source_type,active_flag,main_category_code) VALUES(?,?,?,?,?,'COMMERCIAL',?,'EXCEL',1,'111001008')", code, drawing, code, shape, unit, key);
  }

  private byte[] historicalWorkbook() throws Exception {
    byte[] bytes;
    try (var workbook = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var sheet = workbook.createSheet("明细");
      var headers = List.of("序号", "代号", "名称", "材料", "物料重要性分类", "HSF风险分类", "数量", "单重", "备注");
      var header = sheet.createRow(0); for (int col = 0; col < headers.size(); col++) header.createCell(col).setCellValue(headers.get(col));
      for (int row = 1; row <= 4; row++) {
        var values = List.of(String.valueOf(row), key + (row == 1 ? "-DA" : row == 4 ? "-DC" : "-DB"), "接管" + row, "铜", "B", "B", row == 2 ? "4" : "3", "10", "");
        var target = sheet.createRow(row); for (int col = 0; col < values.size(); col++) target.createCell(col).setCellValue(values.get(col));
      }
      workbook.write(out); bytes = out.toByteArray();
    }
    return bytes;
  }

  /** 已存的旧 g 单位来源仍须可核算；不再通过已经退役的 Excel 获取/解析接口造来源。 */
  private Long attachHistoricalDrawing() throws Exception {
    var context = contexts.load(itemId, "COMMERCIAL", "210", "2026-09");
    byte[] workbook = historicalWorkbook();
    var source = new QuoteBomSupplementVersion();
    source.setPreparationId(context.preparationId()); source.setTaskNo(context.taskNo()); source.setOaNo(key);
    source.setOaFormItemId(itemId); source.setQuoteProductCode(key); source.setProductType("NON_BARE");
    source.setSupplementScope("NON_BARE_FULL_BOM"); source.setBomSource("ELECTRONIC_DRAWING_EXCEL");
    source.setElectronicDrawingNo(key); source.setSourceFileName("historical-drawing.xlsx");
    source.setSourceFileSha256(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(workbook)));
    source.setSourceFileSize((long) workbook.length); source.setSourceSheetName("明细");
    source.setSourceRequestId(key); source.setSourceAcquiredAt(LocalDateTime.of(2026,9,1,0,0));
    source.setMaterialOrgCode("COMMERCIAL"); source.setVersionNo(1); source.setVersionStatus("DRAFT"); source.setActiveFlag(1);
    source.setPeriodMonth("2026-09"); source.setEffectiveFrom(java.time.LocalDate.of(2026,9,1));
    drawingVersions.insert(source);
    var rows = new java.util.ArrayList<ElectronicDrawingSourceNode>();
    for (int row = 1; row <= 4; row++) {
      var node = new ElectronicDrawingSourceNode(); node.setSupplementVersionId(source.getId());
      node.setSourceRowNo(row+1); node.setSourceSequence(Integer.toString(row));
      node.setDrawingCode(key + (row == 1 ? "-DA" : row == 4 ? "-DC" : "-DB"));
      node.setSourceName("接管"+row); node.setMaterial("铜"); node.setImportanceClass("B"); node.setHsfRiskClass("B");
      node.setQty(new BigDecimal(row == 2 ? "4" : "3")); node.setReferenceWeight(BigDecimal.TEN);
      node.setReferenceWeightUnit("g"); node.setSourceRemark(""); node.setMatchStatus("UNMATCHED"); rows.add(node);
    }
    sourceNodes.insertAll(source.getId(), rows);
    context = contexts.attachSourceVersion(context, source.getId(), LocalDateTime.now());
    resolution.autoMatch(itemId,"COMMERCIAL","210","2026-09");
    context = contexts.load(itemId,"COMMERCIAL","210","2026-09");
    context = contexts.updateStage(context,"E_DRAWING_MAPPING_PENDING",1L,"报价员",LocalDateTime.now());
    var drawing = TechnicalDataDrawingSnapshot.from(context,source,sourceNodes.findByVersionId(source.getId()));
    var draft = new QuoteTechDataVersion(); draft.setProductId(productId); draft.setVersionNo(1);
    draft.setVersionStatus("DRAFT"); draft.setContentSchemaVersion(2); draft.setProductModel("OA-MODEL");
    draft.setPackageTotalAmount(BigDecimal.ZERO); draft.setAuxiliaryTotalAmount(BigDecimal.ZERO); draft.setSalaryTotalAmount(BigDecimal.ZERO);
    draft.setDrawingBomJson(codec.drawingBomJson(drawing)); draft.setRowVersion(0); draft.setCreatedBy(101L); draft.setUpdatedBy(101L);
    repository.insertVersion(draft);
    var module = moduleMapper.selectByTaskId(taskId).stream().filter(row -> "DRAWING_BOM".equals(row.getModuleType())).findFirst().orElseThrow();
    module.setCurrentVersionId(draft.getId()); module.setModuleStatus("READY"); module.setReferenceSourceType("ELECTRONIC_DRAWING_EXCEL");
    module.setReferenceSourceId(source.getId().toString()); module.setReferenceFingerprint(source.getSourceFileSha256());
    module.setLastValidationCode("DRAWING_SOURCE_VERIFIED");
    assertThat(repository.updateModule(module,module.getRowVersion(),LocalDateTime.now())).isEqualTo(1);
    var product = repository.lockProduct(productId).orElseThrow(); product.setCurrentEditVersionId(draft.getId()); product.setProductStatus("EDITING");
    assertThat(repository.updateProductPointers(product,product.getRowVersion(),LocalDateTime.now())).isEqualTo(1);
    repository.markTaskInProgress(taskId,101L,LocalDateTime.now());
    return source.getId();
  }
}
