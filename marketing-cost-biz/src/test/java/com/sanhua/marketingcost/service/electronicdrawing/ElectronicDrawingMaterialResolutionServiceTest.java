package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.service.electronicdrawing.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionRequest;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@ExtendWith(MockitoExtension.class)
@DisplayName("电子图库严格自动匹配与财务人工选料")
class ElectronicDrawingMaterialResolutionServiceTest {
  @Mock private ElectronicDrawingWorkflowContextPort contextPort;
  @Mock private QuoteBomSupplementVersionMapper versionMapper;
  @Mock private ElectronicDrawingSourceNodeRepository sourceNodeRepository;
  @Mock private ElectronicDrawingMaterialMatcher matcher;
  @Mock private MaterialMasterRawMapper materialMapper;
  @Mock private ElectronicDrawingActorProvider actorProvider;
  @Mock private ElectronicDrawingU9SubBomPort u9;

  private ElectronicDrawingMaterialResolutionService service;
  private ElectronicDrawingWorkContext context;
  private QuoteBomSupplementVersion version;
  private ElectronicDrawingActor finance;

  @BeforeEach
  void setUp() {
    service = new ElectronicDrawingMaterialResolutionService(
        contextPort, versionMapper, sourceNodeRepository,
        matcher, materialMapper, actorProvider,
        ElectronicDrawingTestScope.create(materialMapper, u9));
    context = context(4);
    version = version();
    finance = new ElectronicDrawingActor(8801L, "报价员甲");
    authentication("COMMERCIAL");
  }

  @AfterEach
  void clearAuthentication() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void quotationShowsBothRecipesBeforeCostingWithoutTreatingOnePortionAsOneKilo() {
    var pu = node(28L, "G1:R29", "/", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    pu.setSourceName("聚氨酯");
    pu.setMaterial("UF-110-1AC:UF-110BC=50%");
    var ep = node(29L, "G1:R30", "/", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ep.setSourceName("环氧");
    ep.setMaterial("EP119-B:EP119-A =25%");
    arrangeUserTarget(List.of(pu, ep));
    var components = List.of(resin("301300030", "EP119-A"), resin("301300031", "EP119-B"),
        resin("741300023", "UF-110BC"), resin("301300203", "UF-110-1AC"));
    when(materialMapper.selectDrawingRecipeCandidates(anyCollection(), eq("COMMERCIAL"))).thenReturn(components);

    var response = service.state(101L, "2026-08");
    var items = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(response).path("items");
    assertThat(items.path(0).path("recipeComponents").size()).isEqualTo(2);
    assertThat(items.path(1).path("recipeComponents").size()).isEqualTo(2);
    var expected = List.of("301300203", "741300023", "301300031", "301300030");
    for (int i = 0; i < 4; i++) {
      var item = items.path(i / 2);
      var component = item.path("recipeComponents").path(i % 2);
      assertThat(component.path("materialNo").asText()).isEqualTo(expected.get(i));
      assertThat(component.path("unit").asText()).isEqualTo("千克");
      assertThat(component.path("quantityPerParent").isNumber()).isFalse();
      assertThat(item.path("requiresAction").asBoolean()).isTrue();
    }
    assertThat(response.complete()).isFalse();
    assertThat(response.totalCount()).isEqualTo(2);
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
    verify(contextPort, never()).touch(any(), any(), any(), any(), any());
  }

  @Test
  void quotationUsesExactCandidatesOnlyAndRejectsOrdinarySelectionForARecipe() {
    var epoxy = node(29L, "G1:R30", "/", ElectronicDrawingSourceNode.MATCH_AMBIGUOUS);
    epoxy.setSourceName("环氧");
    epoxy.setMaterial("ＥＰ１１９－Ｂ：EP119-\\nA＝25％");
    arrangeUserTarget(List.of(epoxy));
    var nameOnly = resin("X", "OTHER");
    nameOnly.setMaterialName("EP119-A");
    when(materialMapper.selectDrawingRecipeCandidates(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(resin("301300031", "EP119-B"), resin("ALT", "EP119-B"), nameOnly));
    var state = service.state(101L, "2026-08");
    var parts = state.items().getFirst().recipeComponents();
    assertThat(parts).extracting(ElectronicDrawingRecipe.Component::model).containsExactly("EP119-B", "EP119-A");
    assertThat(parts).allMatch(row -> row.materialNo() == null && row.quantityPerParent() == null);
    assertThat(parts.getFirst().candidates()).hasSize(2);
    assertThat(parts.getLast().candidates()).isEmpty();
    var request = new ElectronicDrawingMaterialResolutionRequest(state.taskVersion(), state.sourceVersionId(),
        List.of(new ElectronicDrawingMaterialResolutionRequest.Selection(29L, "301300031")));
    assertThatThrownBy(() -> service.apply(101L, request, "2026-08")).hasMessageContaining("配方");
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
  }

  private MaterialMasterRaw resin(String code, String model) {
    var row = material(code);
    row.setMaterialSpec(model);
    row.setUnit("千克");
    return row;
  }

  @Test
  void readIncludesActualU9ChildrenWithoutChangingDrawingSourceOrRequiringComposition() {
    var diaphragm = copy(node(240L, "G1:R5", "MPS5A-02004", ElectronicDrawingSourceNode.MATCH_AUTO),
        ElectronicDrawingSourceNode.MATCH_AUTO, "1064000300093", "SYSTEM");
    arrangeUserTarget(List.of(diaphragm));
    var material = material("1064000300093");
    material.setShapeAttr("制造件");
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material));
    var raw = new ElectronicDrawingU9SubBomPort.U9Node("U9SRC:272522", null, null, 272522L,
        "301240123", "不锈钢带", "SUS301,H,t0.15×21", null, null, "采购件", null, null, null,
        "主制造", "F001", new BigDecimal("0.000701"), BigDecimal.ONE, "千克", 10);
    when(u9.query(any())).thenReturn(ElectronicDrawingU9SubBomPort.SubBomResult.available(
        "1064000300093", "210", "COMMERCIAL", List.of(raw)));

    for (int read = 0; read < 2; read++) {
      var response = service.state(101L, "2026-08");
      assertThat(response.totalCount()).isOne();
      assertThat(response.bomComposed()).isFalse();
      assertThat(response.items().getFirst().processingState()).isEqualTo("U9_READY");
      var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().valueToTree(response);
      var child = json.path("items").get(0).path("u9Children").path(0);
      assertThat(child.path("materialCode").asText()).isEqualTo("301240123");
      assertThat(child.path("quantity").decimalValue()).isEqualByComparingTo("0.000701");
      assertThat(child.path("parentBaseQty").decimalValue()).isEqualByComparingTo("1");
      assertThat(child.path("unit").asText()).isEqualTo("千克");
      assertThat(child.path("sourceU9BomId").asLong()).isEqualTo(272522L);
    }
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
    verify(contextPort, never()).touch(any(), any(), any(), any(), any());
    verify(matcher, times(2)).changedAutomaticMatches(eq("COMMERCIAL"), anyList());
  }

  @Test
  void resolvedRowsReportThePricingQuantityOrTheSpecificMissingConversion() {
    var ball = copy(node(24L, "24", "BALL", ElectronicDrawingSourceNode.MATCH_AUTO),
        ElectronicDrawingSourceNode.MATCH_AUTO, "332010053", "SYSTEM");
    ball.setQty(new BigDecimal("3"));
    var catalog = material("332010053");
    catalog.setUnit("千克");
    arrangeUserTarget(List.of(ball));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(catalog));

    var mapper = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var missing = mapper.valueToTree(service.state(101L, "2026-08")).path("items").get(0).path("pricingUsage");
    assertThat(missing.path("issue").asText()).contains("缺少有效单重");
    assertThat(missing.path("quantity").isNumber()).isFalse();
    ball.setReferenceWeight(new BigDecimal("0.134"));
    ball.setReferenceWeightUnit("g");
    var resolved = mapper.valueToTree(service.state(101L, "2026-08")).path("items").get(0);
    assertThat(resolved.path("quantity").decimalValue()).isEqualByComparingTo("3");
    assertThat(resolved.path("pricingUsage").path("quantity").decimalValue()).isEqualByComparingTo("0.000402");
    assertThat(resolved.path("pricingUsage").path("unit").asText()).isEqualTo("千克");
  }

  @Test
  void automaticMatchingPersistsUniqueOnlyAndNeverChoosesAmbiguousFirst() {
    ElectronicDrawingSourceNode unique = node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ElectronicDrawingSourceNode ambiguous = node(2L, "2", "D-2", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ElectronicDrawingSourceNode missing = node(3L, "3", "D-3", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ElectronicDrawingSourceNode matched = copy(unique, ElectronicDrawingSourceNode.MATCH_AUTO, "1001", "SYSTEM");
    ElectronicDrawingSourceNode ambiguity = copy(ambiguous, ElectronicDrawingSourceNode.MATCH_AMBIGUOUS, null, null);
    arrangeSystemTarget(List.of(unique, ambiguous, missing), List.of(unique, ambiguous, missing),
        List.of(matched, ambiguity, missing));
    when(matcher.match(eq("COMMERCIAL"), any())).thenReturn(List.of(
        match(unique, ElectronicDrawingMaterialMatcher.Status.AUTO_MATCHED, "1001"),
        match(ambiguous, ElectronicDrawingMaterialMatcher.Status.AMBIGUOUS, null),
        match(missing, ElectronicDrawingMaterialMatcher.Status.UNMATCHED, null)));
    when(contextPort.touch(eq(context), eq(501L), eq(0L), eq("SYSTEM"), any()))
        .thenReturn(context(5));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1001")));

    var response = service.autoMatch(101L, "COMMERCIAL", "210", "2026-08");

    assertThat(response.autoMatchedCount()).isOne();
    assertThat(response.ambiguousCount()).isOne();
    assertThat(response.unmatchedCount()).isOne();
    assertThat(response.complete()).isFalse();
    verify(sourceNodeRepository).updateResolution(
        eq(1L), eq(ElectronicDrawingSourceNode.MATCH_UNMATCHED),
        eq(ElectronicDrawingSourceNode.MATCH_AUTO), eq("1001"), eq("SYSTEM"), any());
    verify(sourceNodeRepository).updateResolution(
        2L, ElectronicDrawingSourceNode.MATCH_UNMATCHED, ElectronicDrawingSourceNode.MATCH_AMBIGUOUS,
        null, null, null);
    verify(sourceNodeRepository, never()).updateResolution(
        eq(3L), any(), any(), any(), any(), any());
  }

  @Test
  void appliesSpecToPendingDraftWithItsActualPreviousStatusAndHonorsConcurrentSelections() {
    var row = node(26L, "G1:R26", "B-JG-H0015", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    var replacement = match(row, ElectronicDrawingMaterialMatcher.Status.AUTO_MATCHED, "205687496");
    when(versionMapper.selectById(501L)).thenReturn(version);
    when(sourceNodeRepository.findByVersionId(501L)).thenReturn(List.of(row));
    when(matcher.changedAutomaticMatches("COMMERCIAL", List.of(row)))
        .thenReturn(Map.of(row.getId(), replacement));
    when(sourceNodeRepository.updateResolution(eq(26L), eq("UNMATCHED"), eq("AUTO_MATCHED"),
        eq("205687496"), eq("SYSTEM"), any())).thenReturn(true, false);

    assertThat(service.applyCurrentRulesForCosting(context)).isTrue();
    assertThatThrownBy(() -> service.applyCurrentRulesForCosting(context))
        .isInstanceOfSatisfying(ElectronicDrawingMaterialResolutionException.class,
            error -> assertThat(error.code()).isEqualTo(
                ElectronicDrawingMaterialResolutionException.TASK_VERSION_CONFLICT));
    verify(contextPort).touch(eq(context), eq(501L), eq(0L), eq("SYSTEM"), any());
  }

  @Test
  void publishedDrawingUsesTheAdoptedSubtreeEvenAfterU9Changes() {
    context = new ElectronicDrawingWorkContext(
        101L, 4, 301L, 501L, 100L, 201L, "QCPT-101", "OA-101",
        "1053100052030", null, "产品", null, null, null, "FULL_BOM", "2026-08",
        "210", "COMMERCIAL", "COMMERCIAL", "210", true, true,
        "READY_FOR_COSTING", ElectronicDrawingWorkflowStage.MAPPING_PENDING,
        8801L, "报价员甲", "saved");
    version.setVersionStatus("APPROVED");
    version.setCompositionFingerprint("saved");
    var cap = copy(node(16L, "16", "CAP", ElectronicDrawingSourceNode.MATCH_AUTO),
        ElectronicDrawingSourceNode.MATCH_AUTO, "201290557", "SYSTEM");
    var blank = node(17L, "17", "BLANK", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    blank.setParentSourceSequence("16");
    arrangeUserTarget(List.of(cap, blank));
    var details = mock(QuoteBomSupplementDetailMapper.class);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "details", details);
    var root = savedRow(0, "/p/", null, null, "1053100052030", "ROOT", null);
    var anchor = savedRow(1, "/p/c/", 16L, "1053100052030", "201290557", "E_DRAWING", "制造件");
    var steel = savedRow(2, "/p/c/s/", 16L, "201290557", "301220152", "U9_EXPANDED", "采购件");
    steel.setQtyPerParent(new BigDecimal("0.06962"));
    when(details.selectList(any())).thenReturn(List.of(root, anchor, steel));

    var result = service.state(101L, "2026-08");

    var first = result.items().getFirst();
    assertThat(first.processingState()).isEqualTo("U9_READY");
    assertThat(first.u9Children()).singleElement().satisfies(child -> {
      assertThat(child.parentNodeKey()).isNull();
      assertThat(child.materialCode()).isEqualTo("301220152");
      assertThat(child.quantity()).isEqualByComparingTo("0.06962");
    });
    assertThat(result.items().getLast().processingState()).isEqualTo("EXCLUDED");
    verifyNoInteractions(u9, matcher);
  }

  private QuoteBomSupplementDetail savedRow(int level, String path, Long sourceId, String parent,
      String code, String type, String shape) {
    var row = new QuoteBomSupplementDetail();
    row.setSupplementVersionId(501L);
    row.setOaFormItemId(201L);
    row.setQuoteProductCode("1053100052030");
    row.setLevel(level);
    row.setPath(path);
    row.setSourceElectronicNodeId(sourceId);
    row.setParentCode(parent);
    row.setMaterialCode(code);
    row.setNodeSourceType(type);
    row.setShapeAttr(shape);
    row.setQtyPerParent(BigDecimal.ONE);
    row.setParentBaseQty(BigDecimal.ONE);
    return row;
  }

  @Test
  void approvedVersionDoesNotProjectOrApplyNewMatches() {
    version.setVersionStatus("APPROVED");
    arrangeUserTarget(List.of(node(26L, "G1:R26", "B-JG-H0015", ElectronicDrawingSourceNode.MATCH_UNMATCHED)));

    assertThat(service.state(101L, "2026-08").items().getFirst().resolvedMaterialCode()).isNull();
    assertThat(service.applyCurrentRulesForCosting(context)).isFalse();
    verifyNoInteractions(matcher);
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
  }

  @Test
  void completeMappingsCanRetryCompositionWithoutRewritingSelections() {
    ElectronicDrawingSourceNode selected = copy(
        node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED),
        ElectronicDrawingSourceNode.MATCH_MANUAL, "1001", "报价员甲");
    arrangeUserTarget(List.of(selected));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1001")));

    var result = service.apply(101L,
        new ElectronicDrawingMaterialResolutionRequest(4, 501L, List.of()), "2026-08");

    assertThat(result.complete()).isTrue();
    assertThat(result.manuallySelectedCount()).isOne();
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
    verify(contextPort, never()).touch(any(), any(), any(), any(), any());
  }

  @Test
  void emptySaveCannotSkipPendingMappings() {
    arrangeUserTarget(List.of(node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED)));
    assertThatThrownBy(() -> service.apply(101L,
        new ElectronicDrawingMaterialResolutionRequest(4, 501L, List.of()), "2026-08"))
        .isInstanceOf(ElectronicDrawingMaterialResolutionException.class)
        .hasMessageContaining("仍有待确认物料");
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
  }

  @Test
  void threeExplicitSearchTypesUseOnlyCurrentTaskOrganization() {
    arrangeUserTarget(List.of(node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED)));
    when(materialMapper.selectElectronicDrawingOptions(
        any(), any(), eq(null), eq("COMMERCIAL"), eq(30)))
        .thenReturn(List.of(material("1001")));

    assertThat(service.search(101L, 501L, "DRAWING_NO", "D-1", null, "2026-08").options()).hasSize(1);
    assertThat(service.search(101L, 501L, "MATERIAL_CODE", "1001", null, "2026-08").options()).hasSize(1);
    assertThat(service.search(101L, 501L, "MATERIAL_NAME", "六角螺母", null, "2026-08").options()).hasSize(1);

    verify(materialMapper).selectElectronicDrawingOptions(
        "DRAWING_NO", "D-1", null, "COMMERCIAL", 30);
    verify(materialMapper).selectElectronicDrawingOptions(
        "MATERIAL_CODE", "1001", null, "COMMERCIAL", 30);
    verify(materialMapper).selectElectronicDrawingOptions(
        "MATERIAL_NAME", "六角螺母", null, "COMMERCIAL", 30);
  }

  @Test
  void blankKeywordReturnsNoCandidatesWithoutQueryingMaterialMaster() {
    arrangeUserTarget(List.of(node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED)));

    var response = service.search(101L, 501L, "DRAWING_NO", "  ", null, "2026-08");

    assertThat(response.options()).isEmpty();
    verify(materialMapper, never()).selectElectronicDrawingOptions(any(), any(), any(), any(), anyInt());
  }

  @Test
  void oneRequestCanPersistMultipleSelectionsWithActualFinanceUserAndShanghaiTime() {
    ElectronicDrawingSourceNode first = node(1L, "1", "S040A-08213", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ElectronicDrawingSourceNode second = node(2L, "2", "M8-A2-70-钝化-GB/T6170", ElectronicDrawingSourceNode.MATCH_AMBIGUOUS);
    ElectronicDrawingSourceNode savedFirst = copy(first, ElectronicDrawingSourceNode.MATCH_MANUAL, "1001", "USER:8801:报价员甲");
    ElectronicDrawingSourceNode savedSecond = copy(second, ElectronicDrawingSourceNode.MATCH_MANUAL, "9990000053986", "USER:8801:报价员甲");
    arrangeApply(List.of(first, second), List.of(savedFirst, savedSecond));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1001"), material("9990000053986")));
    when(sourceNodeRepository.updateResolution(any(), any(), any(), any(), any(), any()))
        .thenReturn(true);
    when(contextPort.touch(eq(context), eq(501L), eq(8801L), eq("报价员甲"), any()))
        .thenReturn(context(5));
    LocalDateTime before = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).minusSeconds(1);

    var response = service.apply(101L, new ElectronicDrawingMaterialResolutionRequest(
        4, 501L, List.of(
            new ElectronicDrawingMaterialResolutionRequest.Selection(1L, "1001"),
            new ElectronicDrawingMaterialResolutionRequest.Selection(2L, "9990000053986"))), "2026-08");

    LocalDateTime after = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).plusSeconds(1);
    assertThat(response.manuallySelectedCount()).isEqualTo(2);
    assertThat(response.complete()).isTrue();
    ArgumentCaptor<LocalDateTime> resolvedAt = ArgumentCaptor.forClass(LocalDateTime.class);
    verify(sourceNodeRepository).updateResolution(
        eq(1L), eq(ElectronicDrawingSourceNode.MATCH_UNMATCHED),
        eq(ElectronicDrawingSourceNode.MATCH_MANUAL), eq("1001"),
        eq("USER:8801:报价员甲"), resolvedAt.capture());
    assertThat(resolvedAt.getValue()).isBetween(before, after);
    assertThat(response.items().getFirst().drawingCode()).isEqualTo("S040A-08213");
    assertThat(response.items().getFirst().resolvedMaterialCode()).isEqualTo("1001");
  }

  @Test
  void partialSaveSurvivesReturnReentryAndRefreshAsOneRemainingItem() {
    ElectronicDrawingSourceNode selected = node(1L, "1", "S040A-08213", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ElectronicDrawingSourceNode remaining = node(2L, "2", "M8-A2-70-钝化-GB/T6170", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    ElectronicDrawingSourceNode saved = copy(selected, ElectronicDrawingSourceNode.MATCH_MANUAL, "1001", "USER:8801:报价员甲");
    arrangeApply(List.of(selected, remaining), List.of(saved, remaining));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1001")));
    when(sourceNodeRepository.updateResolution(any(), any(), any(), any(), any(), any()))
        .thenReturn(true);
    when(contextPort.touch(any(), any(), any(), any(), any())).thenReturn(context(5));

    var savedResponse = service.apply(101L, new ElectronicDrawingMaterialResolutionRequest(
        4, 501L, List.of(new ElectronicDrawingMaterialResolutionRequest.Selection(1L, "1001"))), "2026-08");
    assertThat(savedResponse.complete()).isFalse();
    assertThat(savedResponse.unmatchedCount()).isOne();

    when(contextPort.loadForCurrentBusinessUnit(101L, "2026-08")).thenReturn(context(5));
    when(sourceNodeRepository.findByVersionId(501L)).thenReturn(List.of(saved, remaining));
    var reentered = service.state(101L, "2026-08");
    var refreshed = service.state(101L, "2026-08");
    assertThat(reentered.items()).usingRecursiveComparison().isEqualTo(refreshed.items());
    assertThat(refreshed.items()).filteredOn(item -> item.requiresAction()).singleElement()
        .extracting(item -> item.drawingCode()).isEqualTo("M8-A2-70-钝化-GB/T6170");
  }

  @Test
  void rejectsCrossOrganizationInactiveOrMissingMaterialBecauseCurrentOrgQueryReturnsNone() {
    ElectronicDrawingSourceNode pending = node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    arrangeUserTarget(List.of(pending));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of());

    assertThatThrownBy(() -> service.apply(101L, request(4, 501L, 1L, "CROSS-ORG"), "2026-08"))
        .isInstanceOfSatisfying(ElectronicDrawingMaterialResolutionException.class,
            error -> assertThat(error.code()).isEqualTo(
                ElectronicDrawingMaterialResolutionException.MATERIAL_NOT_FOUND));
    verify(sourceNodeRepository, never()).updateResolution(any(), any(), any(), any(), any(), any());
  }

  @Test
  void changingAnAlreadyConfirmedCodeInvalidatesTheDraftComposition() {
    var before = copy(node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED),
        ElectronicDrawingSourceNode.MATCH_MANUAL, "1001", "报价员甲");
    var after = copy(before, ElectronicDrawingSourceNode.MATCH_MANUAL, "1002", "报价员甲");
    arrangeApply(List.of(before), List.of(after));
    version.setCompositionFingerprint("old-composition");
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1002")));
    when(sourceNodeRepository.updateResolution(any(), any(), any(), any(), any(), any())).thenReturn(true);
    when(versionMapper.updateElectronicDrawingCompositionFingerprint(eq(501L), eq("old-composition"),
        eq(null), eq("COMMERCIAL"), any())).thenReturn(1);
    when(contextPort.touch(any(), any(), any(), any(), any())).thenReturn(context(5));

    var result = service.apply(101L, request(4, 501L, 1L, "1002"), "2026-08");

    assertThat(result.items().getFirst().resolvedMaterialCode()).isEqualTo("1002");
    assertThat(version.getCompositionFingerprint()).isNull();
    verify(sourceNodeRepository).updateResolution(eq(1L), eq(ElectronicDrawingSourceNode.MATCH_MANUAL),
        eq(ElectronicDrawingSourceNode.MATCH_MANUAL), eq("1002"), any(), any());
  }

  @Test
  void rejectsStaleTaskVersionBeforeAnyNodeOrMaterialMutation() {
    when(actorProvider.current()).thenReturn(finance);
    when(contextPort.loadForCurrentBusinessUnit(101L, "2026-08")).thenReturn(context);

    assertThatThrownBy(() -> service.apply(101L, request(3, 501L, 1L, "1001"), "2026-08"))
        .isInstanceOfSatisfying(ElectronicDrawingMaterialResolutionException.class,
            error -> assertThat(error.code()).isEqualTo(
                ElectronicDrawingMaterialResolutionException.TASK_VERSION_CONFLICT));
    verifyNoInteractions(versionMapper, sourceNodeRepository, materialMapper);
    verify(contextPort, never()).touch(any(), any(), any(), any(), any());
  }

  @Test
  void optimisticConflictAfterNodeUpdatesFailsTheWholeTransactionalCommand() {
    ElectronicDrawingSourceNode pending = node(1L, "1", "D-1", ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    arrangeUserTarget(List.of(pending));
    when(materialMapper.selectByLatestBatchAndCodes(anyCollection(), eq(null), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1001")));
    when(sourceNodeRepository.updateResolution(any(), any(), any(), any(), any(), any()))
        .thenReturn(true);
    when(contextPort.touch(any(), any(), any(), any(), any()))
        .thenThrow(new ElectronicDrawingWorkflowRetryException("conflict"));

    assertThatThrownBy(() -> service.apply(101L, request(4, 501L, 1L, "1001"), "2026-08"))
        .isInstanceOfSatisfying(ElectronicDrawingMaterialResolutionException.class,
            error -> assertThat(error.code()).isEqualTo(
                ElectronicDrawingMaterialResolutionException.TASK_VERSION_CONFLICT));
    verify(sourceNodeRepository).updateResolution(any(), any(), any(), any(), any(), any());
  }

  @Test
  void rejectsUnauthorizedFinanceRoleBeforeReadingTask() {
    when(actorProvider.current()).thenThrow(new IllegalStateException("无报价权限"));

    assertThatThrownBy(() -> service.state(101L, "2026-08"))
        .isInstanceOf(IllegalStateException.class);
    verifyNoInteractions(contextPort, versionMapper, sourceNodeRepository, materialMapper);
  }

  @Test
  void crossBusinessUnitTaskIsNotVisibleToCurrentQuotationUser() {
    authentication("PLATE");
    when(actorProvider.current()).thenReturn(finance);
    when(contextPort.loadForCurrentBusinessUnit(101L, "2026-08"))
        .thenThrow(new IllegalArgumentException("不存在"));

    assertThatThrownBy(() -> service.state(101L, "2026-08"))
        .isInstanceOfSatisfying(ElectronicDrawingMaterialResolutionException.class,
            error -> assertThat(error.code()).isEqualTo(
                ElectronicDrawingMaterialResolutionException.TASK_NOT_FOUND));
    verifyNoInteractions(versionMapper, sourceNodeRepository, materialMapper);
  }

  private void arrangeSystemTarget(
      List<ElectronicDrawingSourceNode> initial,
      List<ElectronicDrawingSourceNode> pending,
      List<ElectronicDrawingSourceNode> after) {
    when(contextPort.load(101L, "COMMERCIAL", "210", "2026-08")).thenReturn(context);
    when(versionMapper.selectById(501L)).thenReturn(version);
    when(sourceNodeRepository.findByVersionId(501L)).thenReturn(initial, after);
    when(sourceNodeRepository.findPendingByVersionId(501L)).thenReturn(pending);
    when(sourceNodeRepository.updateResolution(any(), any(), any(), any(), any(), any()))
        .thenReturn(true);
  }

  private void arrangeUserTarget(List<ElectronicDrawingSourceNode> nodes) {
    when(actorProvider.current()).thenReturn(finance);
    when(contextPort.loadForCurrentBusinessUnit(101L, "2026-08")).thenReturn(context);
    when(versionMapper.selectById(501L)).thenReturn(version);
    when(sourceNodeRepository.findByVersionId(501L)).thenReturn(nodes);
  }

  private void arrangeApply(
      List<ElectronicDrawingSourceNode> before, List<ElectronicDrawingSourceNode> after) {
    arrangeUserTarget(before);
    when(sourceNodeRepository.findByVersionId(501L)).thenReturn(before, after);
    when(contextPort.load(101L, "COMMERCIAL", "210", "2026-08")).thenReturn(context(5));
  }

  private ElectronicDrawingMaterialResolutionRequest request(
      int expectedVersion, long sourceVersionId, long nodeId, String materialCode) {
    return new ElectronicDrawingMaterialResolutionRequest(
        expectedVersion, sourceVersionId,
        List.of(new ElectronicDrawingMaterialResolutionRequest.Selection(nodeId, materialCode)));
  }

  private ElectronicDrawingMaterialMatcher.Match match(
      ElectronicDrawingSourceNode node,
      ElectronicDrawingMaterialMatcher.Status status,
      String selectedCode) {
    return new ElectronicDrawingMaterialMatcher.Match(
        node.getSourceSequence(), node.getSourceRowNo(), node.getDrawingCode(),
        node.getSourceName(), status, selectedCode, List.of());
  }

  private ElectronicDrawingWorkContext context(int revision) {
    return new ElectronicDrawingWorkContext(
        101L, revision, 301L, 501L, 100L, 201L, "QCPT-101", "OA-101",
        "1053100052030", null, "产品", null, null, null, "FULL_BOM", "2026-08",
        "210", "COMMERCIAL", "COMMERCIAL", "210", true, true,
        "BOM_IN_PROGRESS", ElectronicDrawingWorkflowStage.MAPPING_PENDING,
        8801L, "报价员甲", null);
  }

  private QuoteBomSupplementVersion version() {
    QuoteBomSupplementVersion value = new QuoteBomSupplementVersion();
    value.setId(501L);
    value.setPreparationId(301L);
    value.setTaskNo("QCPT-101");
    value.setQuoteProductCode("1053100052030");
    value.setPeriodMonth("2026-08");
    value.setMaterialOrgCode("COMMERCIAL");
    value.setBomSource("ELECTRONIC_DRAWING_EXCEL");
    value.setElectronicDrawingNo("J40AH-40HY-03");
    value.setVersionNo(1);
    value.setVersionStatus("DRAFT");
    value.setActiveFlag(1);
    return value;
  }

  private ElectronicDrawingSourceNode node(Long id, String sequence, String drawing, String status) {
    ElectronicDrawingSourceNode value = new ElectronicDrawingSourceNode();
    value.setId(id);
    value.setSupplementVersionId(501L);
    value.setSourceRowNo(id.intValue() + 1);
    value.setSourceSequence(sequence);
    value.setDrawingCode(drawing);
    value.setSourceName("物料" + sequence);
    value.setQty(BigDecimal.ONE);
    value.setMatchStatus(status);
    return value;
  }

  private ElectronicDrawingSourceNode copy(
      ElectronicDrawingSourceNode source, String status, String materialCode, String resolvedBy) {
    ElectronicDrawingSourceNode value = node(
        source.getId(), source.getSourceSequence(), source.getDrawingCode(), status);
    value.setResolvedMaterialCode(materialCode);
    value.setResolvedBy(resolvedBy);
    if (materialCode != null) value.setResolvedAt(LocalDateTime.of(2026, 8, 30, 9, 0));
    return value;
  }

  private MaterialMasterRaw material(String code) {
    MaterialMasterRaw value = new MaterialMasterRaw();
    value.setMaterialCode(code);
    value.setOrganizationCode("COMMERCIAL");
    value.setMaterialName("名称" + code);
    value.setMaterialSpec("规格" + code);
    value.setMaterialModel("型号" + code);
    value.setDrawingNo("图号" + code);
    value.setShapeAttr("采购件");
    value.setUnit("件");
    value.setActiveFlag(1);
    return value;
  }

  private void authentication(String businessUnit) {
    UsernamePasswordAuthenticationToken authentication = new UsernamePasswordAuthenticationToken(
        "报价员甲", "N/A", List.of(new SimpleGrantedAuthority("ROLE_BU_STAFF")));
    authentication.setDetails(Map.of(BusinessUnitContext.KEY_BUSINESS_UNIT_TYPE, businessUnit));
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }
}
