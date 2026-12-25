package com.sanhua.marketingcost.service.electronicdrawing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

class ElectronicDrawingBomScopeTest {
  private final MaterialMasterRawMapper materials = mock(MaterialMasterRawMapper.class);
  private final ElectronicDrawingU9SubBomPort u9 = mock(ElectronicDrawingU9SubBomPort.class);
  private final ElectronicDrawingBomScope scope = ElectronicDrawingTestScope.create(materials, u9);
  private final ElectronicDrawingWorkContext context = new ElectronicDrawingWorkContext(11L, 2, 21L, 31L,
      10L, 11L, "TASK", "OA", "TOP", null, null, null, null, null, "FULL_BOM", "2026-10",
      "210", "COMMERCIAL", "COMMERCIAL", "210", true, true, "EDITING", "MATERIALS_MATCHED", null, null, null);

  @Test void valveAssemblyInSavedDrawingMustNotPutTheProductUnderItself() {
    var assembly = node(1, "TOP", null);
    assembly.setSourceName("阀体总成");
    assembly.setMatchStatus(ElectronicDrawingSourceNode.MATCH_AUTO);
    var reducer = node(2, "REDUCER", null);
    var gear = node(3, "GEAR", "2");
    gear.setQty(new BigDecimal("4"));
    var product = material("TOP", "制造件");
    var part = material("REDUCER", "制造件");
    var input = material("GEAR", "采购件");
    for (var row : List.of(product, part, input)) row.setUnit("只");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(product, part, input));
    when(u9.query(any())).thenAnswer(call -> SubBomResult.failure(
        Status.NOT_FOUND, call.getArgument(0, SubBomQuery.class).parentMaterialCode(), "无 U9 下级"));
    var day = LocalDate.of(2026, 10, 1);
    var plan = scope.inspect(context, List.of(assembly, reducer, gear), day);
    var root = new ElectronicDrawingHybridBomAssembler.MaterialSnapshot(
        "TOP", "电子膨胀阀", null, null, "DRAW-1", "制造件", null, null, null, "只");
    var command = new ElectronicDrawingHybridBomAssembler.AssembleCommand(
        "OA", 11L, root, "2026-10", "210", "COMMERCIAL", "COMMERCIAL", "主制造", day, plan.nodes(), List.of());
    var assembler = new ElectronicDrawingHybridBomAssembler(u9,
        mock(com.sanhua.marketingcost.service.PackageComponentIdentifyService.class));
    assertThat(assembler.preview(command).issues()).isEmpty();
    var built = assembler.assemble(command);
    assertThat(built.nodes()).extracting(n -> n.materialCode()).containsExactly("TOP", "REDUCER", "GEAR");
    assertThat(built.nodes().getLast().qtyPerTop()).isEqualByComparingTo("4");
    assertThat(plan.pendingIds()).isEmpty();
    assertThat(plan.nodes()).extracting(n -> n.sourceNodeId()).containsExactly(2L, 3L);
    assertThat(plan.branches().get(1L).state()).isEqualTo(ElectronicDrawingBomScope.State.EXCLUDED);
    assertThat(assembly.getResolvedMaterialCode()).isEqualTo("TOP");
    verify(materials).selectByLatestBatchAndCodes(argThat(codes -> !codes.contains("TOP")), isNull(), eq("COMMERCIAL"));
    verify(u9, never()).query(argThat(q -> "TOP".equals(q.parentMaterialCode())));
  }

  @Test void excludesOnlyExactDrawingNamesBeforeResolvingAmbiguousOrNestedRows() {
    var assembly = node(1, null, null);
    assembly.setSourceName("　阀体\\n总 成 ");
    assembly.setMatchStatus(ElectronicDrawingSourceNode.MATCH_AMBIGUOUS);
    var nested = node(3, "OTHER", "2");
    nested.setSourceName("阀体总成");
    var parent = node(2, null, null);
    parent.setSourceName("转子总成");
    var part = node(4, "P", "2");
    part.setSourceName("阀体部件");
    var blank = node(5, "P", null);
    blank.setSourceName("阀体总成毛坯");
    var raw = material("P", "采购件");
    raw.setMaterialName("阀体总成");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(raw));
    var plan = scope.inspect(context, List.of(node(6, null, "1"), assembly, nested, parent, part, blank),
        LocalDate.of(2026, 12, 1));
    assertThat(plan.pendingIds()).isEmpty();
    assertThat(plan.nodes()).extracting(n -> n.sourceNodeId()).containsExactly(2L, 4L, 5L);
    assertThat(plan.nodes().get(1).parentSourceSequence()).isEqualTo("2");
    for (long id : List.of(1L, 3L, 6L))
      assertThat(plan.branches().get(id).state()).isEqualTo(ElectronicDrawingBomScope.State.EXCLUDED);
    verifyNoInteractions(u9);
  }

  @Test void doesNotAcceptAnEmptyBomAfterExclusion() {
    var assembly = node(1, "TOP", null);
    assembly.setSourceName("阀体总成");
    assertThatThrownBy(() -> scope.inspect(context, List.of(assembly), LocalDate.of(2026, 12, 1)))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("没有可核算的明细");
    verifyNoInteractions(materials, u9);
  }

  @Test void doesNotBorrowAnotherParentsWeightAndKeepsExplicitInputs() {
    var usage = mock(ElectronicDrawingU9UsageMapper.class);
    var catalog = material("332010053", "采购件");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(catalog));
    var first = node(1, "332010053", null);
    first.setReferenceWeight(null);
    first.setQty(new BigDecimal("2"));
    var second = node(2, "332010053", null);
    second.setReferenceWeight(BigDecimal.ZERO);
    var explicit = node(3, "332010053", null);
    explicit.setReferenceWeight(null);
    explicit.setQuantityUnit("kg");
    var drawn = node(4, "332010053", null);
    var plan = ElectronicDrawingTestScope.create(materials, u9, usage)
        .inspect(context, List.of(first, second, explicit, drawn), LocalDate.of(2026, 12, 1));
    assertThat(plan.nodes().get(0).referenceWeight()).isNull();
    assertThat(plan.nodes().get(0).quantity()).isEqualByComparingTo("2");
    assertThat(plan.nodes().get(0).referenceWeightUnit()).isEqualTo("g");
    assertThat(plan.nodes().get(1).referenceWeight()).isZero();
    assertThat(plan.nodes().get(2).referenceWeight()).isNull();
    assertThat(plan.nodes().get(2).quantityUnit()).isEqualTo("kg");
    assertThat(plan.nodes().get(3).referenceWeight()).isEqualByComparingTo("10");
    assertThat(first.getReferenceWeight()).isNull();
    verifyNoInteractions(usage);
  }

  @Test void sameParentAndChildIssueScalesByAllFourDrawingOccurrences() {
    var usage = mock(ElectronicDrawingU9UsageMapper.class);
    var base = material("201850157", "制造件");
    base.setUnit("只");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(
        base, material("1145000300486", "采购件")));
    when(usage.directIssues(eq(Set.of("201850157")), eq("210"), any(), any())).thenReturn(List.of(
         new ElectronicDrawingU9UsageMapper.DirectIssue("201850157", "1145000300486", "导针", null, null,
             "kg", "g", "kg", new BigDecimal("0.260"), new BigDecimal("2"), LocalDate.of(2026, 12, 4), 50L)));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.NOT_FOUND, "201850157", "无可用子树"));
    var pin = node(2, "1145000300486", "1");
    pin.setQty(new BigDecimal("4"));
    pin.setReferenceWeight(null);
    var plan = ElectronicDrawingTestScope.create(materials, u9, usage)
        .inspect(context, List.of(node(1, "201850157", null), pin), LocalDate.of(2026, 12, 5));
    var used = plan.nodes().get(1);
    assertThat(pin.getQty()).isEqualByComparingTo("4");
    assertThat(used.quantity()).isEqualByComparingTo("0.000520");
    assertThat(ElectronicDrawingHybridBomAssembler.electronicQuantity(used)).isEqualByComparingTo("0.000520");
  }

  @Test void onlyNamedUnresolvedResinsUseTheTwoModelsBeforeEquals() {
    var row = node(1, null, null);
    row.setDrawingCode("/"); row.setSourceName("环氧树脂");
    row.setMaterial("EP119-B：EP119-\nA＝图纸说明");
    assertThat(ElectronicDrawingRecipe.models(row)).containsExactly("EP119-B", "EP119-A");
    row.setMaterial("EP119-B:EP119-A");
    assertThat(ElectronicDrawingRecipe.models(row)).containsExactly("EP119-B", "EP119-A");
    row.setSourceName("环氧密封圈");
    assertThat(ElectronicDrawingRecipe.models(row)).isEmpty();
    row.setSourceName("环氧"); row.setResolvedMaterialCode("CORRECTED");
    assertThat(ElectronicDrawingRecipe.models(row)).isEmpty();
  }

  @Test void savedRecipeHasOneVirtualGroupAndOnlyItsTwoActualPurchaseLeaves() {
    var parent = node(1, null, null);
    parent.setDrawingCode("/"); parent.setSourceName("环氧"); parent.setMaterial("EP119-B:EP119-A=25%"); parent.setMatchStatus("AMBIGUOUS");
    parent.setQty(new BigDecimal("2"));
    var b = node(2, "301300031", "1"); b.setDrawingCode("EP119-B"); b.setSourceSequence("RECIPE:1:1");
    b.setQty(new BigDecimal("0.012")); b.setQuantityUnit("kg"); b.setMatchStatus("TECH_PURCHASE");
    var a = node(3, "301300030", "1"); a.setDrawingCode("EP119-A"); a.setSourceSequence("RECIPE:1:2");
    a.setQty(new BigDecimal("0.037")); a.setQuantityUnit("kg"); a.setMatchStatus("TECH_PURCHASE");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(
        material("301300031", "采购件"), material("301300030", "采购件")));
    var plan = scope.inspect(context, List.of(parent, b, a), LocalDate.of(2026, 10, 1));
    assertThat(plan.pendingIds()).isEmpty();
    assertThat(plan.nodes()).hasSize(3);
    assertThat(plan.nodes().getFirst().material().shapeAttr()).isEqualTo("虚拟件");
    var top = new ElectronicDrawingHybridBomAssembler.MaterialSnapshot("TOP", null, null, null, "ROOT", "制造件", null, null, null, "件");
    var built = new ElectronicDrawingHybridBomAssembler(u9, mock(com.sanhua.marketingcost.service.PackageComponentIdentifyService.class)).assemble(new ElectronicDrawingHybridBomAssembler.AssembleCommand(
        "OA", 11L, top, "2026-10", "210", "COMMERCIAL", "COMMERCIAL", "主制造", LocalDate.of(2026,10,1), plan.nodes(), List.of()));
    assertThat(built.nodes()).filteredOn(row -> "采购件".equals(row.shapeAttr())).hasSize(2)
        .extracting(row -> row.qtyPerTop().stripTrailingZeros()).containsExactly(new BigDecimal("0.024"), new BigDecimal("0.074"));
    verifyNoInteractions(u9);
  }

  @Test void unmatchedStructureFollowsDrawingChildrenWithoutInventingU9Code() {
    var parent = node(1, null, null);
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("RAW", "采购件")));
    var result = scope.inspect(context, List.of(parent, node(2, "RAW", "1")), LocalDate.of(2026, 10, 1));
    assertThat(result.pendingIds()).isEmpty();
    assertThat(result.nodes()).hasSize(2);
    assertThat(result.branches().get(1L).state()).isEqualTo(ElectronicDrawingBomScope.State.DRAWING_READY);
    assertThat(parent.getResolvedMaterialCode()).isNull();
    assertThat(result.nodes().getFirst().material().drawingNo()).isEqualTo("DRAW-1");
    verifyNoInteractions(u9);
  }

  @Test void ambiguousParentStillRequiresFinanceEvenWithDrawingChildren() {
    var parent = node(1, null, null); parent.setMatchStatus(ElectronicDrawingSourceNode.MATCH_AMBIGUOUS);
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("RAW", "采购件")));
    var result = scope.inspect(context, List.of(parent, node(2, "RAW", "1")), LocalDate.of(2026, 10, 1));
    assertThat(result.pendingIds()).containsExactly(1L);
    assertThat(result.nodes()).isEmpty();
    verifyNoInteractions(u9);
  }

  @ParameterizedTest
  @ValueSource(strings = {ElectronicDrawingSourceNode.MATCH_AUTO, ElectronicDrawingSourceNode.MATCH_MANUAL})
  void matchedValveCoverUsesU9BarOnceInsteadOfItsDrawingBlank(String status) {
    var cover = node(1, "201290557", null);
    cover.setMatchStatus(status);
    cover.setQty(new BigDecimal("2"));
    var part = material("201290557", "制造件");
    part.setUnit("只");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(
        part, material("1001000300085", "采购件")));
    var bar = new U9Node("BAR", null, 1L, null, "301220152", "不锈钢六角棒", null, null, null,
        "采购件", null, null, null, "主制造", "F007", new BigDecimal("0.06962"), BigDecimal.ONE, "千克", 1);
    when(u9.query(any())).thenReturn(SubBomResult.available("201290557", "210", "COMMERCIAL", List.of(bar)));
    var day = LocalDate.of(2026, 12, 25);
    var plan = scope.inspect(context, List.of(cover, node(2, "1001000300085", "1"), node(3, null, "2")), day);
    assertThat(plan.pendingIds()).isEmpty();
    assertThat(plan.branches().get(1L).state()).isEqualTo(ElectronicDrawingBomScope.State.U9_READY);
    assertThat(plan.branches().get(2L).state()).isEqualTo(ElectronicDrawingBomScope.State.EXCLUDED);
    assertThat(plan.nodes()).hasSize(1);
    var root = new ElectronicDrawingHybridBomAssembler.MaterialSnapshot(
        "TOP", null, null, null, "ROOT", null, null, null, null, null);
    var command = new ElectronicDrawingHybridBomAssembler.AssembleCommand(
        "OA", 11L, root, "2026-12", "210", "COMMERCIAL", "COMMERCIAL", null, day, plan.nodes(), List.of());
    var assembler = new ElectronicDrawingHybridBomAssembler(u9,
        mock(com.sanhua.marketingcost.service.PackageComponentIdentifyService.class));
    var bom = assembler.assemble(command);
    assertThat(bom.nodes()).extracting(n -> n.materialCode()).containsExactly("TOP", "201290557", "301220152");
    assertThat(bom.nodes().getLast().qtyPerTop()).isEqualByComparingTo("0.13924");
    assertThat(assembler.preview(command).bom().nodes()).isEqualTo(bom.nodes());
    verify(u9).query(any());
  }

  @ParameterizedTest
  @EnumSource(value = Status.class,
      names = {"TIMEOUT", "ORGANIZATION_MISMATCH", "MULTIPLE", "ERROR"})
  void drawingBlankCannotHideAnIndeterminateU9Result(Status status) {
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("M", "制造件")));
    when(u9.query(any())).thenReturn(SubBomResult.failure(status, "M", "查询未确定"));
    var plan = scope.inspect(context, List.of(node(1, "M", null), node(2, null, "1")), LocalDate.of(2026, 12, 1));
    assertThat(plan.branches().get(1L).state()).isEqualTo(ElectronicDrawingBomScope.State.ERROR);
    assertThat(plan.pendingIds()).isEmpty();
  }

  @Test void uploadedChildrenStillRequireMatchingWhenU9DoesNotHaveThePackagingPair() {
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(material("M", "制造件")));
    when(u9.query(any())).thenReturn(SubBomResult.available("M", "210", "COMMERCIAL", List.of(
        new U9Node("RAW", null, 1L, null, "RAW", "铜棒", null, null, null, "采购件", null, null, null,
            "主制造", "1", BigDecimal.ONE, BigDecimal.ONE, "kg", 1))));
    var result = scope.inspect(context, List.of(node(1, "M", null), node(2, null, "1")), LocalDate.of(2026, 10, 1),
        ElectronicDrawingBomScope.Source.TECHNICAL_UPLOAD);
    assertThat(result.pendingIds()).containsExactly(2L);
    assertThat(result.nodes()).hasSize(1);
    assertThat(result.branches().get(1L).state()).isEqualTo(ElectronicDrawingBomScope.State.DRAWING_READY);
    assertThat(result.branches().get(2L).state()).isEqualTo(ElectronicDrawingBomScope.State.SUPPLY_NEEDED);
    verify(u9).query(any());
  }

  @Test void drawingStructureRemainsWhenParentHasNoU9AndItsManufacturedLeafCanExpand() {
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(
        material("SWITCH", "制造件"), material("DIAPHRAGM", "制造件"), material("PLATE", "采购件")));
    when(u9.query(any())).thenAnswer(call -> {
      SubBomQuery request = call.getArgument(0);
      if ("SWITCH".equals(request.parentMaterialCode()))
        return SubBomResult.failure(Status.NOT_FOUND, "SWITCH", null);
      assertThat(request.parentMaterialCode()).isEqualTo("DIAPHRAGM");
      return SubBomResult.available("DIAPHRAGM", "210", "COMMERCIAL", List.of(
          new U9Node("RAW", null, 1L, null, "301240123", "不锈钢带", null, null, null, "采购件",
              null, null, null, "主制造", "1", new BigDecimal("0.000701"), BigDecimal.ONE, "千克", 1)));
    });
    var part = node(2, "DIAPHRAGM", "1"); part.setQty(new BigDecimal("7"));
    var result = scope.inspect(context, List.of(node(1, "SWITCH", null), part, node(3, "PLATE", "1")),
        LocalDate.of(2026, 10, 1));
    assertThat(result.nodes()).hasSize(3);
    assertThat(result.branches().get(1L).state()).isEqualTo(ElectronicDrawingBomScope.State.DRAWING_READY);
    assertThat(result.branches().get(2L).state()).isEqualTo(ElectronicDrawingBomScope.State.U9_READY);
    assertThat(result.nodes().get(1).quantity()).isEqualByComparingTo("7");
    assertThat(result.branches().get(3L).state()).isEqualTo(ElectronicDrawingBomScope.State.PURCHASE);
    verify(u9, times(2)).query(any());
  }

  @Test void purchaseStopsUnmatchedChildrenAndTimeoutDoesNotBecomeRawSupplement() {
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenReturn(List.of(
        material("P", "采购件"), material("M", "制造件")));
    when(u9.query(any())).thenReturn(SubBomResult.failure(Status.TIMEOUT, "M", "U9超时"));
    var result = scope.inspect(context, List.of(node(1, "P", null), node(2, null, "1"), node(3, "M", null)),
        LocalDate.of(2026, 10, 1));
    assertThat(result.pendingIds()).isEmpty();
    assertThat(result.branches().get(2L).state()).isEqualTo(ElectronicDrawingBomScope.State.EXCLUDED);
    assertThat(result.branches().get(3L).state()).isEqualTo(ElectronicDrawingBomScope.State.ERROR);
    verify(u9, times(1)).query(any());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void matchedManufacturingParentUsesSingleU9PartAndSkipsPackagingAndDrawingChildren(boolean manufacturedChild) {
    var parent = material("1079900030443", "制造件");
    parent.setUnit("只");
    var packaging = material("9830000029241", "虚拟");
    packaging.setMainCategoryCode("151551519");
    when(materials.selectByLatestBatchAndCodes(any(), any(), any())).thenAnswer(call -> {
      java.util.Collection<String> codes = call.getArgument(0);
      return List.of(parent, material("1079000300394", "采购件"), packaging).stream()
          .filter(row -> codes.contains(row.getMaterialCode())).toList();
    });
    var u9Rows = new java.util.ArrayList<>(List.of(
        u9Child("203259905", null, manufacturedChild ? "制造件" : "采购件", BigDecimal.ONE),
        u9Child("9830000029241", null, "虚拟", new BigDecimal("312")),
        u9Child("PACKAGE-DETAIL", "9830000029241", "采购件", BigDecimal.ONE)));
    if (manufacturedChild) u9Rows.add(u9Child("RAW", "203259905", "采购件", new BigDecimal("2")));
    when(u9.query(any())).thenReturn(SubBomResult.available("1079900030443", "210", "COMMERCIAL", u9Rows));
    var result = scope.inspect(context, List.of(
        node(1, "1079900030443", null), node(2, "1079000300394", "1"), node(3, null, "1")),
        LocalDate.of(2026, 12, 1));

    assertThat(result.pendingIds()).isEmpty();
    assertThat(result.branches().get(2L).state()).isEqualTo(ElectronicDrawingBomScope.State.EXCLUDED);
    assertThat(result.branches().get(3L).state()).isEqualTo(ElectronicDrawingBomScope.State.EXCLUDED);
    var expectedChildren = manufacturedChild ? List.of("203259905", "RAW") : List.of("203259905");
    assertThat(result.branches().get(1L).subBom().nodes()).extracting(U9Node::materialCode)
        .containsExactlyElementsOf(expectedChildren);
    var top = new ElectronicDrawingHybridBomAssembler.MaterialSnapshot(
        "TOP", null, null, null, "ROOT", null, null, null, null, null);
    var command = new ElectronicDrawingHybridBomAssembler.AssembleCommand(
        "OA", 11L, top, "2026-10", "210", "COMMERCIAL", "COMMERCIAL", null,
        LocalDate.of(2026, 12, 1), result.nodes(), List.of());
    var assembler = new ElectronicDrawingHybridBomAssembler(u9, mock(com.sanhua.marketingcost.service.PackageComponentIdentifyService.class));
    var built = assembler.assemble(command).nodes();
    assertThat(built.subList(2, built.size())).extracting(ElectronicDrawingHybridBomAssembler.Node::materialCode)
        .containsExactlyElementsOf(expectedChildren);
    assertThat(assembler.preview(command).bom().nodes().getLast().qtyPerTop())
        .isEqualByComparingTo(manufacturedChild ? "0.5" : "1");
    verify(u9, times(1)).query(any());
  }

  private U9Node u9Child(String code, String parent, String shape, BigDecimal base) {
    return new U9Node(code, parent, 1L, null, code, code, null, null, null, shape, null, null, null,
        "主制造", "F001", BigDecimal.ONE, base, "只", 1);
  }

  private ElectronicDrawingSourceNode node(long id, String code, String parent) {
    var row = new ElectronicDrawingSourceNode(); row.setId(id); row.setSourceSequence(Long.toString(id));
    row.setSourceRowNo((int) id + 1); row.setParentSourceSequence(parent); row.setDrawingCode("DRAW-" + id);
    row.setSourceName("图库物料" + id); row.setQty(BigDecimal.ONE); row.setReferenceWeight(BigDecimal.TEN);
    row.setReferenceWeightUnit("g"); row.setResolvedMaterialCode(code);
    row.setMatchStatus(code == null ? ElectronicDrawingSourceNode.MATCH_UNMATCHED : ElectronicDrawingSourceNode.MATCH_MANUAL);
    return row;
  }
  private MaterialMasterRaw material(String code, String shape) {
    var row = new MaterialMasterRaw(); row.setMaterialCode(code); row.setShapeAttr(shape); row.setUnit("kg"); return row;
  }
}
