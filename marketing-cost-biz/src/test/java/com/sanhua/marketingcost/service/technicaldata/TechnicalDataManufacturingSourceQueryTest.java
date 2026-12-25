package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingEvidence;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingMatchRules;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialMatcher;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSourceNodeRepository;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.*;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TechnicalDataManufacturingSourceQueryTest {
  private final ElectronicDrawingSourceNodeRepository sources = mock(ElectronicDrawingSourceNodeRepository.class);
  private final MaterialMasterRawMapper materials = mock(MaterialMasterRawMapper.class);
  private final ElectronicDrawingU9SubBomPort u9 = mock(ElectronicDrawingU9SubBomPort.class);
  private final QuoteBomSupplementVersionMapper versions = mock(QuoteBomSupplementVersionMapper.class);
  private final DrawingMatchRules rules = mock(DrawingMatchRules.class);
  private final com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper details = mock(com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper.class);
  private final TechnicalDataManufacturingSourceQuery query = new TechnicalDataManufacturingSourceQuery(
      sources, com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingTestScope.create(materials, u9),
      new OaMessageCodec(new ObjectMapper().findAndRegisterModules()), versions, materials, mock(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing.class),
      details, new ElectronicDrawingMaterialMatcher(materials, rules));
  private final ElectronicDrawingWorkContext context = new ElectronicDrawingWorkContext(11L, 2, 21L, 31L,
      10L, 11L, "TASK", "OA", "TOP", null, null, null, null, null, "FULL_BOM", "2026-09",
      "210", "COMMERCIAL", "COMMERCIAL", "210", true, true, "EDITING", "MATERIALS_MATCHED", null, null, null);
  private QuoteBomSupplementVersion version;

  @BeforeEach void setup() {
    version = new QuoteBomSupplementVersion(); version.setId(31L); version.setOaFormItemId(11L);
    version.setPeriodMonth("2026-09"); version.setMaterialOrgCode("COMMERCIAL");
    version.setActiveFlag(1); version.setBomSource("ELECTRONIC_DRAWING_EXCEL");
    version.setEffectiveFrom(LocalDate.of(2026, 9, 3));
    when(versions.selectById(31L)).thenReturn(version);
  }

  @Test void draftRefreshUsesCurrentDrawingRuleAndRetainsActualManufacturingGaps() {
    version.setVersionStatus("DRAFT");
    var seal = node(1, "201800067", null);
    seal.setDrawingCode("SHF-000-049204");
    seal.setMatchStatus(ElectronicDrawingSourceNode.MATCH_AUTO);
    var manual = node(2, "MANUAL", null);
    var original = material("201800067"); original.setDrawingNo("SHF-000-049204");
    var preferred = material("203240232"); preferred.setDrawingNo("SHF-000-049204（商用专用）");
    when(sources.findByVersionId(31L)).thenReturn(List.of(seal, manual));
    when(rules.enabledSuffixes("COMMERCIAL")).thenReturn(List.of("(商用专用)"), List.of());
    when(materials.selectByDrawingNumbers(any(), eq("COMMERCIAL"))).thenAnswer(call -> {
      java.util.Set<String> codes = call.getArgument(0);
      return codes.contains(preferred.getDrawingNo()) ? List.of(original, preferred) : List.of(original);
    });
    when(materials.selectByLatestBatchAndCodes(any(), any(), any()))
        .thenReturn(List.of(original, preferred, material("MANUAL")));
    when(u9.query(any())).thenAnswer(call -> {
      SubBomQuery request = call.getArgument(0);
      return "203240232".equals(request.parentMaterialCode()) ? available("203240232")
          : SubBomResult.failure(Status.NOT_FOUND, request.parentMaterialCode(), "没有下级");
    });

    var refreshed = query.inspect(context);
    assertThat(refreshed.nodes()).extracting(TechnicalDataManufacturingSourceQuery.Node::parentMaterialNo)
        .containsExactly("203240232", "MANUAL");
    assertThat(refreshed.nodes()).extracting(TechnicalDataManufacturingSourceQuery.Node::state)
        .containsExactly(TechnicalDataManufacturingSourceQuery.State.U9_READY,
            TechnicalDataManufacturingSourceQuery.State.MISSING_RAW);
    assertThat(refreshed.nodes().getFirst().existingChildren()).isNotEmpty();
    assertThat(seal.getResolvedMaterialCode()).isEqualTo("201800067");
    assertThat(query.inspect(context).nodes().getFirst().state())
        .isEqualTo(TechnicalDataManufacturingSourceQuery.State.MISSING_RAW);
  }

  @Test void galleryRecipesWaitForQuotationWithoutDispatchingAnyTechnicalInput() {
    var polyurethane = node(1, null, null);
    polyurethane.setDrawingCode("/"); polyurethane.setSourceName("聚氨酯");
    polyurethane.setMaterial("UF-110-1AC:UF- 110BC=50%");
    polyurethane.setMatchStatus("AMBIGUOUS");
    var epoxy = node(2, null, null);
    epoxy.setDrawingCode("/"); epoxy.setSourceName("环氧");
    epoxy.setMaterial("ＥＰ１１９－Ｂ：EP119-\\nA＝25％");
    when(sources.findByVersionId(31L)).thenReturn(List.of(polyurethane, epoxy));
    var source = query.inspect(context);
    assertThat(source.nodes()).extracting(row -> row.state().name()).containsExactly("WAIT_FINANCE", "WAIT_FINANCE");
    assertThat(source.nodes()).allMatch(row -> row.recipeComponents().isEmpty() && row.message().contains("报价员"));
    assertThat(source.hasMissing()).isFalse();
    assertThat(source.hasUnresolved()).isTrue();
    assertThat(polyurethane.getMaterial()).isEqualTo("UF-110-1AC:UF- 110BC=50%");
    verifyNoInteractions(u9);
  }

  @Test void existingMissingAndUnmatchedUseActualNodesAndQueryDuplicateMaterialsOnce() {
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "A", null), node(2, "B", null), node(3, null, null), node(4, "B", null)));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("A"), material("B")));
    when(u9.query(any())).thenAnswer(call -> {
      SubBomQuery request = call.getArgument(0);
      assertThat(request.effectiveDate()).isEqualTo(LocalDate.of(2026, 9, 3));
      assertThat(request.periodMonth()).isEqualTo("2026-09");
      return "A".equals(request.parentMaterialCode()) ? available("A") : SubBomResult.failure(Status.NOT_FOUND, "B", "无下级");
    });
    var result = query.inspect(context);
    assertThat(result.nodes()).extracting(row -> row.state().name()).containsExactly("U9_READY", "MISSING_RAW", "SUPPLY_NEEDED", "MISSING_RAW");
    assertThat(result.nodes()).extracting(row -> row.sourceNodeId()).containsExactly(1L, 2L, 3L, 4L);
    assertThat(result.nodes().get(1).sourceNetWeight()).isEqualByComparingTo("10");
    assertThat(result.nodes().get(1).quantityPerParent()).isEqualByComparingTo("2");
    assertThat(result.nodes().get(1).sourceNetWeightUnit()).isEqualTo("g");
    assertThat(result.nodes().get(1).effectiveShape()).isEqualTo("MANUFACTURE");
    assertThat(result.nodes().get(1).catalogShape()).isEqualTo("制造件");
    assertThat(result.nodes().get(2).effectiveShape()).isNull();
    var legacy = new TechnicalDataManufacturingSourceQuery.Assessment(result.sourceVersionId(),
        result.accountingMonth(), null, result.nodes().stream().map(TechnicalDataManufacturingSourceQuery.Node::inputBasis).toList(), null);
    var legacyHash = new OaMessageCodec(new ObjectMapper().findAndRegisterModules()).dataFingerprint(legacy);
    assertThat(result.fingerprint()).isEqualTo(legacyHash);
    assertThat(query.matchesFingerprint(result, legacyHash)).isTrue();
    assertThat(result.hasMissing()).isTrue(); assertThat(result.hasUnresolved()).isTrue();
    verify(u9, times(2)).query(any());
  }

  @Test void catalogOutsourceUsesKnownChildrenAndRequestsOnlyMissingInputs() {
    var material = material("A");
    material.setShapeAttr("委外加工件");
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "A", null)));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material));
    when(u9.query(any())).thenReturn(available("A"), SubBomResult.failure(Status.NOT_FOUND, "A", "无下级"));
    assertThat(query.inspect(context).nodes().getFirst().state().name()).isEqualTo("U9_READY");
    assertThat(query.inspect(context).nodes().getFirst().state().name()).isEqualTo("MISSING_RAW");
  }

  @Test void validU9ChildResolvesTheManufacturingGapEvenWithoutPackaging() {
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "A", null), node(2, null, "1")));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("A")));
    when(u9.query(any())).thenReturn(available("A"));
    var result = query.inspect(context);
    assertThat(result.nodes()).hasSize(1);
    assertThat(result.hasUnresolved()).isFalse();
    assertThat(result.hasMissing()).isFalse();
    assertThat(result.nodes().getFirst().state().name()).isEqualTo("U9_READY");
    assertThat(result.nodes().getFirst().existingChildren()).extracting(U9Node::materialCode).containsExactly("RAW");
    verify(u9).query(any());
  }

  @Test void repeatedGalleryMayReconfirmOnlyIdenticalAutomaticRelationships() {
    version.setPreparationId(21L); version.setDrawingResultId(301L);
    var previous = new QuoteBomSupplementVersion();
    org.springframework.beans.BeanUtils.copyProperties(version, previous);
    previous.setId(30L); previous.setDrawingResultId(299L);
    when(versions.selectById(30L)).thenReturn(previous);
    var savedRow = node(1L, "A", null); savedRow.setMatchStatus("AUTO_MATCHED");
    var current = node(1L, "A", null); current.setMatchStatus("AUTO_MATCHED");
    when(sources.findByVersionId(30L)).thenReturn(List.of(savedRow));
    when(sources.findByVersionId(31L)).thenReturn(List.of(current));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("A")));
    when(u9.query(any())).thenReturn(available("A"));
    var oldContext = new ElectronicDrawingWorkContext(11L, 2, 21L, 30L, 10L, 11L, "TASK", "OA", "TOP",
        null,null,null,null,null,"FULL_BOM","2026-09","210","COMMERCIAL","COMMERCIAL","210",
        true,true,"EDITING","MATERIALS_MATCHED",null,null,null);
    savedRow.setSupplementVersionId(30L);
    var evidence = new ManufacturingEvidence(11L,"2026-09",30L,query.inspect(oldContext).fingerprint(),java.time.LocalDateTime.now());
    var saved = new Manufacturing(List.of(), evidence);
    current.setId(82L);
    assertThat(query.sameAutomaticRelations(context, saved)).isTrue();
    assertThat(query.sameAutomaticRelations(context, new Manufacturing(List.of(raw(1, "3")), evidence))).isFalse();
    current.setQty(BigDecimal.ONE);
    assertThat(query.sameAutomaticRelations(context, saved)).isFalse();
    current.setQty(savedRow.getQty());
    current.setResolvedMaterialCode("B");
    assertThat(query.sameAutomaticRelations(context, saved)).isFalse();
    current.setResolvedMaterialCode("A");
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.NOT_FOUND, "A", "无下级"));
    assertThat(query.sameAutomaticRelations(context, saved)).isFalse();
  }

  @Test void timeoutAndWrongMonthNeverBecomeMissingRawRelationships() {
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "A", null)));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("A")));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.TIMEOUT, "A", "接口超时"));
    var result = query.inspect(context);
    assertThat(result.hasMissing()).isFalse(); assertThat(result.hasUnresolved()).isTrue();
    assertThat(result.nodes().getFirst().message()).contains("超时");
    version.setPeriodMonth("2026-08"); clearInvocations(u9);
    assertThat(query.inspect(context).unavailableReason()).contains("月份");
    verifyNoInteractions(u9);
  }

  @Test void numericScaleChangesAfterRestartPreserveApprovalButDifferentWeightDoesNot() {
    var row = node(1, "A", null);
    row.setReferenceWeight(new BigDecimal("10.0"));
    when(sources.findByVersionId(31L)).thenReturn(List.of(row));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("A")));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.NOT_FOUND, "A", "无下级"));
    var original = query.inspect(context);
    var codec = new OaMessageCodec(new ObjectMapper().findAndRegisterModules());
    String oldFingerprint = codec.canonicalHash(new TechnicalDataManufacturingSourceQuery.Assessment(
        original.sourceVersionId(), original.accountingMonth(), null, original.nodes().stream().map(TechnicalDataManufacturingSourceQuery.Node::inputBasis).toList(),
        original.unavailableReason()));
    row.setReferenceWeight(new BigDecimal("1E+1"));
    var restarted = query.inspect(context);
    assertThat(restarted.fingerprint()).isEqualTo(original.fingerprint());
    assertThat(query.matchesFingerprint(restarted, oldFingerprint)).isTrue();
    row.setReferenceWeight(new BigDecimal("11"));
    assertThat(query.matchesFingerprint(query.inspect(context), oldFingerprint)).isFalse();
  }

  @Test void missingDrawingWeightUsesMatchedManufacturingMaterialsTheoryInGramsWithoutChangingSource() {
    var source = node(1, "A", null);
    source.setReferenceWeight(null); source.setReferenceWeightUnit(null);
    var material = material("A"); material.setGlobalSeg3TheoreticalNetWeight("10.5");
    when(sources.findByVersionId(31L)).thenReturn(List.of(source));
    when(materials.selectByLatestBatchAndCodes(any(), any(), eq("COMMERCIAL"))).thenReturn(List.of(material));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.NOT_FOUND, "A", "无下级"));
    var result = query.inspect(context);
    assertThat(result.nodes().getFirst().sourceNetWeight()).isEqualByComparingTo("10.5");
    assertThat(result.nodes().getFirst().sourceNetWeightUnit()).isEqualTo("g");
    assertThat(result.nodes().getFirst().quantityPerParent()).isEqualByComparingTo("2");
    assertThat(source.getReferenceWeight()).isNull();
    assertThat(source.getReferenceWeightUnit()).isNull();
    material.setGlobalSeg3TheoreticalNetWeight("11");
    assertThat(query.inspect(context).fingerprint()).isNotEqualTo(result.fingerprint());
    material.setGlobalSeg3TheoreticalNetWeight("invalid");
    assertThat(query.inspect(context).nodes().getFirst().sourceNetWeight()).isNull();
    material.setGlobalSeg3TheoreticalNetWeight("0");
    assertThat(query.inspect(context).nodes().getFirst().sourceNetWeight()).isNull();
  }

  @Test void providedDrawingWeightKeepsItsValueAndUnit() {
    var source = node(1, "A", null); source.setReferenceWeight(new BigDecimal("0.010")); source.setReferenceWeightUnit("kg");
    var material = material("A"); material.setGlobalSeg3TheoreticalNetWeight("99");
    when(sources.findByVersionId(31L)).thenReturn(List.of(source));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.NOT_FOUND, "A", "无下级"));
    var result = query.inspect(context);
    assertThat(result.nodes().getFirst().sourceNetWeight()).isEqualByComparingTo("0.010");
    assertThat(result.nodes().getFirst().sourceNetWeightUnit()).isEqualTo("kg");
    verify(materials, times(1)).selectByLatestBatchAndCodes(any(), any(), eq("COMMERCIAL"));
  }

  @Test void editingOwnTechnicalBranchesKeepsDuplicatePositionsSeparateAndLeavesTheAdoptedTreeIntact() {
    version.setVersionStatus("APPROVED"); version.setQuoteProductCode("TOP"); version.setCompositionFingerprint("saved");
    var left = node(10, "M", null); left.setCorrectedFromSourceNodeId(1L);
    var right = node(20, "M", null); right.setCorrectedFromSourceNodeId(2L);
    when(sources.findByVersionId(31L)).thenReturn(List.of(left, right, node(30, "M", null)));
    var first = saved(2, "CU", "M", "/TOP/ED:1/TECH:15:RAW:1/", "采购件", 10L, "TECH_RAW");
    var second = saved(2, "CU", "M", "/TOP/ED:2/TECH:15:RAW:2/", "采购件", 20L, "TECH_RAW");
    when(details.selectList(any())).thenReturn(List.of(
        saved(0, "TOP", null, "/TOP/", null, null, "E_DRAWING"),
        saved(1, "M", "TOP", "/TOP/ED:1/", "制造件", 10L, "E_DRAWING"), first,
        saved(1, "M", "TOP", "/TOP/ED:2/", "制造件", 20L, "E_DRAWING"), second,
        saved(1, "M", "TOP", "/TOP/ED:3/", "制造件", 30L, "E_DRAWING"),
        saved(2, "CU", "M", "/TOP/ED:3/U9:3/", "采购件", 30L, "U9_EXPANDED")));
    var original = new Manufacturing(List.of(raw(2, "2.02"), raw(1, "1.01")),
        new ManufacturingEvidence(11L, "2026-09", 28L, "before", null));
    assertThat(query.inspect(context).hasMissing()).isFalse();
    var edit = query.forEdit(context, 15L, original);
    assertThat(edit.source().nodes()).extracting(n -> n.state().name())
        .containsExactly("MISSING_RAW", "MISSING_RAW", "U9_READY");
    assertThat(edit.saved().items()).extracting(RawMaterial::parentSourceNodeId).containsExactly("20", "10");
    assertThat(edit.saved().items()).extracting(RawMaterial::grossWeightKg)
        .containsExactly(new BigDecimal("2.02"), new BigDecimal("1.01"));
    assertThat(edit.saved().evidence().sourceFingerprint()).isEqualTo(edit.source().fingerprint());
    assertThat(original.evidence().drawingSourceVersionId()).isEqualTo(28L);
    assertThat(query.inspect(context).hasMissing()).isFalse();
    assertThat(query.forEdit(context, 99L, original).source().hasMissing()).isFalse();
    var foreign = new Manufacturing(original.items(), new ManufacturingEvidence(12L, "2026-09", 28L, "foreign", null));
    assertThat(query.forEdit(context, 15L, foreign).source().hasMissing()).isFalse();
    var later = new Manufacturing(original.items(), new ManufacturingEvidence(11L, "2026-10", 28L, "later", null));
    assertThat(query.forEdit(context, 15L, later).source().hasMissing()).isFalse();
    first.setQtyPerParent(BigDecimal.TEN);
    assertThat(query.forEdit(context, 15L, original).source().unavailableReason()).isNotBlank();
    verifyNoInteractions(u9);
  }

  private RawMaterial raw(long id, String gross) {
    return new RawMaterial("RAW:" + id, Long.toString(id), 28L, "M", "CU", null,
        BigDecimal.ONE, BigDecimal.ONE, "只", null, new BigDecimal(gross), null, null);
  }

  @Test void approvedExpandedBranchUsesSavedPurchaseDescendantsDespiteChangedCurrentU9() {
    version.setVersionStatus("APPROVED"); version.setQuoteProductCode("TOP");
    version.setCompositionFingerprint("accepted-tree");
    var core = node(1, "CORE", null);
    var membrane = node(2, "721850074", "1");
    var ambiguous = node(3, null, "1"); ambiguous.setMatchStatus("AMBIGUOUS");
    when(sources.findByVersionId(31L)).thenReturn(List.of(core, membrane, ambiguous));
    when(details.selectList(any())).thenReturn(List.of(
        saved(0, "TOP", null, "/TOP/", null, null, "E_DRAWING"),
        saved(1, "CORE", "TOP", "/TOP/ED:1/", "制造件", 1L, "E_DRAWING"),
        saved(2, "721850074", "CORE", "/TOP/ED:1/U9:2/", "制造件", 1L, "U9_EXPANDED"),
        saved(3, "3012402681163", "721850074", "/TOP/ED:1/U9:2/U9:3/", "制造件", 1L, "U9_EXPANDED"),
        saved(4, "301240268", "3012402681163", "/TOP/ED:1/U9:2/U9:3/U9:4/", "采购件", 1L, "U9_EXPANDED")));
    var result = query.inspect(context);
    assertThat(result.unavailableReason()).isNull();
    assertThat(result.hasMissing()).isFalse(); assertThat(result.hasUnresolved()).isFalse();
    var film = result.nodes().stream().filter(row -> row.sourceNodeId().equals(2L)).findFirst().orElseThrow();
    assertThat(film.state()).isEqualTo(TechnicalDataManufacturingSourceQuery.State.U9_READY);
    assertThat(film.existingChildren()).extracting(U9Node::materialCode).containsExactly("3012402681163", "301240268");
    verifyNoInteractions(u9, materials);
  }

  @Test void savedSameCodeInAnotherBranchDoesNotFillMissingManufacturingLeaf() {
    version.setVersionStatus("APPROVED"); version.setQuoteProductCode("TOP"); version.setCompositionFingerprint("saved");
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "M", null), node(2, "M", null)));
    when(details.selectList(any())).thenReturn(List.of(
        saved(0, "TOP", null, "/TOP/", null, null, "E_DRAWING"),
        saved(1, "M", "TOP", "/TOP/A/", "制造件", 1L, "E_DRAWING"),
        saved(1, "M", "TOP", "/TOP/B/", "制造件", 2L, "E_DRAWING"),
        saved(2, "RAW", "M", "/TOP/B/RAW/", "采购件", 2L, "U9_EXPANDED")));
    var result = query.inspect(context);
    assertThat(result.nodes()).extracting(Node -> Node.state().name()).containsExactly("MISSING_RAW", "U9_READY");
    assertThat(result.hasMissing()).isTrue();
    verifyNoInteractions(u9);
  }

  @Test void approvedEmptyOrForeignTreeIsAnErrorAndNeverRebuiltByRead() {
    version.setVersionStatus("APPROVED"); version.setQuoteProductCode("TOP"); version.setCompositionFingerprint("saved");
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "M", null)));
    assertThat(query.inspect(context).unavailableReason()).contains("明细为空");
    var root = saved(0, "TOP", null, "/TOP/", null, null, "E_DRAWING");
    var child = saved(1, "RAW", "TOP", "/TOP/RAW/", "采购件", 1L, "E_DRAWING");
    child.setOaFormItemId(999L);
    when(details.selectList(any())).thenReturn(List.of(root, child));
    assertThat(query.inspect(context).unavailableReason()).contains("归属");
    verifyNoInteractions(u9);
  }

  @Test void unapprovedTreeCannotOverrideCurrentSourceAndCurrentMissingStillNeedsEntry() {
    version.setVersionStatus("DRAFT"); version.setCompositionFingerprint("composed-draft");
    when(sources.findByVersionId(31L)).thenReturn(List.of(node(1, "A", null)));
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("A")));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.NOT_FOUND, "A", "没有下级"));
    assertThat(query.inspect(context).hasMissing()).isTrue();
    verifyNoInteractions(details);
  }

  private com.sanhua.marketingcost.entity.QuoteBomSupplementDetail saved(int level, String code,
      String parent, String path, String shape, Long source, String kind) {
    var row = new com.sanhua.marketingcost.entity.QuoteBomSupplementDetail();
    row.setId((long) level + 100); row.setSupplementVersionId(31L); row.setOaFormItemId(11L);
    row.setQuoteProductCode("TOP"); row.setLevel(level); row.setMaterialCode(code); row.setParentCode(parent);
    row.setPath(path); row.setShapeAttr(shape); row.setSourceElectronicNodeId(source); row.setNodeSourceType(kind);
    row.setQtyPerParent(BigDecimal.ONE); row.setParentBaseQty(BigDecimal.ONE); row.setUnit("只");
    return row;
  }

  private ElectronicDrawingSourceNode node(long id, String code, String parent) {
    var row = new ElectronicDrawingSourceNode(); row.setId(id); row.setSupplementVersionId(31L);
    row.setSourceSequence(Long.toString(id)); row.setParentSourceSequence(parent); row.setSourceRowNo((int) id + 1);
    row.setSourceName("接管" + id); row.setDrawingCode("DRAW"); row.setMaterial("铜"); row.setQty(new BigDecimal("2"));
    row.setResolvedMaterialCode(code); row.setMatchStatus(code == null ? "UNMATCHED" : "MANUALLY_SELECTED");
    row.setReferenceWeight(BigDecimal.TEN); row.setReferenceWeightUnit("g"); return row;
  }
  private MaterialMasterRaw material(String code) {
    var row = new MaterialMasterRaw(); row.setMaterialCode(code); row.setShapeAttr("制造件"); row.setUnit("只"); return row;
  }
  private SubBomResult available(String parent) {
    return SubBomResult.available(parent, "210", "COMMERCIAL", List.of(new U9Node("RAW:1", null, 55L, null,
        "RAW", "铜管", null, null, "RAW-D", "采购件", null, null, null, "主制造", "V1",
        new BigDecimal("0.012"), BigDecimal.ONE, "kg", 1)));
  }
}
