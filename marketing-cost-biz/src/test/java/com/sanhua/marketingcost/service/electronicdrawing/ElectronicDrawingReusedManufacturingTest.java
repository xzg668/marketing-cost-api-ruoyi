package com.sanhua.marketingcost.service.electronicdrawing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataVersionContentCodec;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ElectronicDrawingReusedManufacturingTest {
  final QuoteBomSupplementVersionMapper versions = mock(QuoteBomSupplementVersionMapper.class);
  final QuoteBomSupplementDetailMapper details = mock(QuoteBomSupplementDetailMapper.class);
  final ElectronicDrawingSourceNodeRepository nodes = mock(ElectronicDrawingSourceNodeRepository.class);
  final QuoteTechDataVersionMapper technical = mock(QuoteTechDataVersionMapper.class);
  final TechnicalDataVersionContentCodec codec = mock(TechnicalDataVersionContentCodec.class);
  final ElectronicDrawingWorkflowContextPort contexts = mock(ElectronicDrawingWorkflowContextPort.class);
  final com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope reprice = mock(com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope.class);
  final com.sanhua.marketingcost.service.technicaldata.ElectronicDrawingManufacturingInputs finance = mock(com.sanhua.marketingcost.service.technicaldata.ElectronicDrawingManufacturingInputs.class);
  final ElectronicDrawingReusedManufacturing service = new ElectronicDrawingReusedManufacturing(versions, details,
      nodes, technical, codec, contexts, reprice, finance, mock(com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights.class));
  final ElectronicDrawingWorkContext context = new ElectronicDrawingWorkContext(2L, 1, 2L, 20L, 2L, 2L,
      "TASK", "OA", "P", null, "Product", null, null, "NON_BARE", "FULL_BOM", "2026-11",
      "210", "COMMERCIAL", "COMMERCIAL", "210", true, true, "NEED_TECH", null, null, null, null);
  QuoteBomSupplementVersion current;
  ElectronicDrawingSourceNode copied;
  QuoteBomSupplementDetail raw;
  RawMaterial input;

  @BeforeEach void fixture() {
    var old = version(10L, null, 1L, "APPROVED");
    current = version(20L, 10L, 2L, "DRAFT");
    when(versions.selectById(10L)).thenReturn(old); when(versions.selectById(20L)).thenReturn(current);
    var original = node(7L, null); copied = node(17L, 7L);
    when(nodes.findByVersionId(10L)).thenReturn(List.of(original)); when(nodes.findByVersionId(20L)).thenReturn(List.of(copied));
    var parent = detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "2", "2", 7L);
    raw = detail("/P/ED:7/TECH:83:RAW:7/", 2, "RAW", "TECH_RAW", ".015", ".030", 7L);
    when(details.selectList(any())).thenReturn(List.of(parent, raw));
    var frozen = new QuoteTechDataVersion(); frozen.setId(83L); frozen.setVersionStatus("SUBMITTED");
    when(technical.selectById(83L)).thenReturn(frozen);
    input = new RawMaterial("RAW:7", "7", 10L, "MAKE", "RAW", "DRAW-R",
        new BigDecimal(".010"), new BigDecimal(".015"), "kg", null, new BigDecimal(".015"), new BigDecimal("120"),
        new ManufacturingNodeEvidence("制造件", "DRAW-M", new BigDecimal("2"), new BigDecimal("10"), "g", "铜棒", null, "NO_SCRAP_CONFIRMED", List.of()));
    when(codec.manufacturing(frozen)).thenReturn(new Manufacturing(List.of(input), null));
    when(contexts.loadForCurrentBusinessUnit(2L, "2026-11")).thenReturn(context);
    when(reprice.costingDrawing(eq(2L), eq("2026-11"), any())).thenReturn(context);
  }

  @Test void preservesOriginalWeightsLengthAndQuantityForTheUnchangedManufacturingNode() {
    var result = service.read(context);
    assertThat(result).hasSize(1);
    assertThat(result.getFirst().nodeId()).isEqualTo(17L);
    assertThat(result.getFirst().technicalVersionId()).isEqualTo(83L);
    assertThat(result.getFirst().input()).isSameAs(input);
    assertThat(result.getFirst().input().grossWeightKg()).isEqualByComparingTo(".015");
    assertThat(result.getFirst().input().netLengthMm()).isEqualByComparingTo("120");
  }

  @Test void newOrChangedNodeCannotBorrowOldRawMaterial() {
    copied.setCorrectedFromSourceNodeId(null);
    assertThat(service.read(context)).isEmpty();
    copied.setCorrectedFromSourceNodeId(7L); copied.setResolvedMaterialCode("OTHER-MAKE");
    assertThat(service.read(context)).isEmpty();
  }

  @Test void changedWeightCannotBorrowOldManufacturingInputs() {
    copied.setReferenceWeight(new BigDecimal("20"));
    assertThat(service.read(context)).isEmpty();
  }

  @Test void inconsistentCurrentTotalCannotBeUsedForCosting() {
    var parent = detail("/P/ED:17/", 1, "MAKE", "E_DRAWING", "3", "3", 17L);
    var nextRaw = detail("/P/ED:17/TECH:83:RAW:7/", 2, "RAW", "TECH_RAW", ".015", ".030", 17L);
    when(details.selectList(any())).thenReturn(List.of(detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "2", "2", 7L), raw), List.of(parent, nextRaw));
    assertThatThrownBy(() -> service.costingInputs(2L, "2026-11")).hasMessageContaining("总用量");
  }

  @Test void subsequentFinanceRevisionStillFollowsTheVerifiedApprovedSource() {
    var intermediate = version(15L, 10L, 2L, "DRAFT"); current.setReusedFromVersionId(15L);
    when(versions.selectById(15L)).thenReturn(intermediate);
    when(nodes.findByVersionId(15L)).thenReturn(List.of(node(12L, 7L)));
    copied.setCorrectedFromSourceNodeId(12L);
    assertThat(service.read(context)).hasSize(1);
  }

  @Test void mismatchedFrozenSupplementIsNotSilentlyAccepted() {
    raw.setQtyPerParent(new BigDecimal(".020"));
    assertThatThrownBy(() -> service.read(context)).hasMessageContaining("补录内容不一致");
  }

  @Test void confirmedWeightSurvivesStorageAndReuseAtAnotherQuantity() {
    var gross = new BigDecimal("0.03907862526");
    var precise = new RawMaterial("RAW:7", "7", 10L, "MAKE", "RAW", "DRAW-R",
        new BigDecimal(".02739"), gross, "kg", null, gross, null, input.evidence());
    when(codec.manufacturing(any())).thenReturn(new Manufacturing(List.of(precise), null));
    raw.setId(7L);
    raw.setQtyPerParent(new BigDecimal(".03907863"));
    raw.setQtyPerTop(new BigDecimal(".07815725"));
    var parent = detail("/P/ED:17/", 1, "MAKE", "E_DRAWING", "3", "3", 17L);
    var child = detail("/P/ED:17/TECH:83:RAW:7/", 2, "RAW", "TECH_RAW", ".03907863", ".11723588", 17L);
    child.setId(8L);
    when(details.selectList(any())).thenReturn(
        List.of(detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "2", "2", 7L), raw), List.of(parent, child));
    assertThat(service.costingInputs(2L, "2026-11").get("/P/ED:17/").material()).isSameAs(precise);
  }

  @Test void currentTreeUsesItsOwnPathForTheRetainedSupplement() {
    var parent = detail("/P/ED:17/", 1, "MAKE", "E_DRAWING", "3", "3", 17L);
    var nextRaw = detail("/P/ED:17/TECH:83:RAW:7/", 2, "RAW", "TECH_RAW", ".015", ".045", 17L);
    when(details.selectList(any())).thenReturn(List.of(detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "2", "2", 7L), raw), List.of(parent, nextRaw));
    var result = service.costingInputs(2L, "2026-11");
    assertThat(result).containsOnlyKeys("/P/ED:17/");
    assertThat(result.get("/P/ED:17/").material()).isSameAs(input);
  }

  @Test void onlyTheCurrentLocalOpenDraftLeavesTheOldBranchForEditingWithoutInheritingItsQuantity() {
    var draft = new QuoteTechDataVersion(); draft.setId(83L); draft.setProductId(9L); draft.setVersionStatus("DRAFT");
    when(technical.selectById(83L)).thenReturn(draft);
    assertThatThrownBy(() -> service.read(context)).hasMessageContaining("有效提交版本");
    when(technical.isOpenManufacturingDraft(83L, 2L, "2026-11")).thenReturn(true);
    assertThat(service.read(context)).isEmpty();
    assertThat(service.costingInputs(2L, "2026-11")).isEmpty();
    versions.selectById(10L).setOaFormItemId(72L);
    assertThatThrownBy(() -> service.read(context)).hasMessageContaining("有效提交版本");
  }

  @Test void approvedCopyOfReferencedDraftIsUsedForTheIdenticalApprovedBomMaterial() {
    var draft = new QuoteTechDataVersion(); draft.setId(83L); draft.setProductId(9L); draft.setVersionStatus("DRAFT");
    var approved = new QuoteTechDataVersion(); approved.setId(84L); approved.setProductId(9L); approved.setVersionStatus("SUBMITTED");
    when(technical.selectById(83L)).thenReturn(draft);
    when(technical.selectSubmittedManufacturingForDraft(83L, 2L, "2026-11")).thenReturn(approved);
    when(codec.manufacturing(approved)).thenReturn(new Manufacturing(List.of(input),
        new ManufacturingEvidence(2L, "2026-11", 10L, "a".repeat(64), java.time.LocalDateTime.now())));

    var result = service.read(context);

    assertThat(result).hasSize(1);
    assertThat(result.getFirst().technicalVersionId()).isEqualTo(84L);
    assertThat(result.getFirst().input()).isSameAs(input);
  }

  @Test void anotherProductCannotSupplyTheApprovedSuccessorOfADraft() {
    var draft = new QuoteTechDataVersion(); draft.setId(83L); draft.setProductId(9L); draft.setVersionStatus("DRAFT");
    var other = new QuoteTechDataVersion(); other.setId(84L); other.setProductId(99L); other.setVersionStatus("SUBMITTED");
    when(technical.selectById(83L)).thenReturn(draft);
    when(technical.selectSubmittedManufacturingForDraft(83L, 2L, "2026-11")).thenReturn(other);

    assertThatThrownBy(() -> service.read(context)).hasMessageContaining("归属");
  }

  @Test void repeatedApprovedCopiesRetainTheSubmittedManufacturingFromTheirVerifiedAncestor() {
    var intermediate = version(15L, 10L, 2L, "APPROVED");
    current.setDrawingResultId(3L); current.setReusedFromVersionId(15L);
    when(versions.selectById(15L)).thenReturn(intermediate);
    when(nodes.findByVersionId(15L)).thenReturn(List.of(node(12L, 7L)));
    copied.setCorrectedFromSourceNodeId(12L);
    var parent = detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "2", "2", 12L);
    var retainedRaw = detail("/P/ED:7/TECH:83:RAW:7/", 2, "RAW", "TECH_RAW", ".015", ".030", 12L);
    when(details.selectList(any())).thenReturn(List.of(parent, retainedRaw));
    var draft = new QuoteTechDataVersion(); draft.setId(83L); draft.setProductId(9L); draft.setVersionStatus("DRAFT");
    var approved = new QuoteTechDataVersion(); approved.setId(84L); approved.setProductId(9L); approved.setVersionStatus("SUBMITTED");
    when(technical.selectById(83L)).thenReturn(draft);
    when(technical.selectSubmittedManufacturingForDraft(83L, 2L, "2026-11")).thenReturn(approved);
    when(codec.manufacturing(approved)).thenReturn(new Manufacturing(List.of(input),
        new ManufacturingEvidence(2L, "2026-11", 10L, "a".repeat(64), java.time.LocalDateTime.now())));

    var result = service.read(context);

    assertThat(result).hasSize(1);
    assertThat(result.getFirst().technicalVersionId()).isEqualTo(84L);
  }

  @Test void approvedBomCopiedWithOriginalNodeIdentityStillUsesItsActualPathAndQuantity() {
    var retainedParent = detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "3", "3", 7L);
    var retainedRaw = detail("/P/ED:7/TECH:83:RAW:7/", 2, "RAW", "TECH_RAW", ".015", ".045", 7L);
    when(details.selectList(any())).thenReturn(List.of(detail("/P/ED:7/", 1, "MAKE", "E_DRAWING", "2", "2", 7L), raw), List.of(retainedParent, retainedRaw));

    var result = service.costingInputs(2L, "2026-11");

    assertThat(result).containsOnlyKeys("/P/ED:7/");
    assertThat(result.get("/P/ED:7/").material()).isSameAs(input);
  }

  private QuoteBomSupplementVersion version(Long id, Long previous, Long result, String status) {
    var row = new QuoteBomSupplementVersion(); row.setId(id); row.setReusedFromVersionId(previous);
    row.setDrawingResultId(result); row.setVersionStatus(status); row.setQuoteProductCode("P"); row.setMaterialOrgCode("COMMERCIAL"); row.setOaFormItemId(2L); row.setPeriodMonth("2026-11"); return row;
  }
  private ElectronicDrawingSourceNode node(Long id, Long previous) {
    var row = new ElectronicDrawingSourceNode(); row.setId(id); row.setCorrectedFromSourceNodeId(previous); row.setResolvedMaterialCode("MAKE"); return row;
  }
  private QuoteBomSupplementDetail detail(String path, int level, String material, String type, String per, String total, Long source) {
    var row = new QuoteBomSupplementDetail(); row.setPath(path); row.setLevel(level); row.setMaterialCode(material);
    row.setNodeSourceType(type); row.setQtyPerParent(new BigDecimal(per)); row.setQtyPerTop(new BigDecimal(total));
    row.setSourceElectronicNodeId(source); row.setUnit("kg"); return row;
  }
}
