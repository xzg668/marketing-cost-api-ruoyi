package com.sanhua.marketingcost.service.effectivebom;

import static com.sanhua.marketingcost.service.effectivebom.EffectiveBomTestSupport.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ElectronicDrawingPurchaseDuplicatesTest {
  private static BomRawHierarchy row(long id,String code,String parent,int level,String path,
      String quantity,String shape,String origin) {
    var row=node(id,code,parent,level,path,quantity,shape);
    row.setSourceType("E_DRAWING");
    row.setSourceLineKey(origin+"|107|"+id);
    return row;
  }

  private static List<BomRawHierarchy> tree(String material) {
    return new ArrayList<>(List.of(
        row(1,"P","P",0,"/P/","1","制造件","E_DRAWING"),
        row(36,material,"P",1,"/P/ED:2236/","1","采购件","E_DRAWING"),
        row(2,"202052280","P",1,"/P/ED:2214/","1","制造件","E_DRAWING"),
        row(5,"202052277","202052280",2,"/P/ED:2214/ED:2216/","1","制造件","E_DRAWING"),
        row(6,material,"202052277",3,"/P/ED:2214/ED:2216/U9SRC:X/","1.000","采购件","U9_EXPANDED")));
  }

  private static EffectiveBomBuildResult build(List<BomRawHierarchy> rows) {
    var decisions=rows.stream().map(r->shape(r.getMaterialCode(),QuoteMaterialShape.fromU9(r.getShapeAttr())))
        .toArray(EffectiveBomShapeDecision[]::new);
    var result=builder().build(request(rows,decisions));
    assertThat(result.blockIssues()).isEmpty();
    return result;
  }

  private static EffectiveBomBuildResult review(List<BomRawHierarchy> rows, String... removed) {
    var choices = rows.stream().map(row -> shape(row.getMaterialCode(), QuoteMaterialShape.fromU9(row.getShapeAttr())))
        .toArray(EffectiveBomShapeDecision[]::new);
    var base = request(rows, choices);
    var result = builder().build(new EffectiveBomBuildRequest(rows, base.alternativeGroups(),
        base.selectedMaterialCodeByGroupKey(), base.shapeDecisionByMaterialCode(), base.maxDepth(), true, Set.of(removed)));
    assertThat(result.blockIssues()).isEmpty();
    return result;
  }

  @ParameterizedTest @ValueSource(strings = {"阀体(半成品)", "阀体（半成品）"})
  void quoterCanRemoveTheDirectBlankButKeepTheValveInputWhenIdentifiersDiffer(String nestedName) {
    var rows = tree("205000002");
    var direct = rows.get(1);
    direct.setMaterialCode("DRAW-P:TF34H-815001");
    direct.setMaterialName("阀体毛坯");
    direct.setMaterialSpec("整件采购价 · TF34H-815001");
    var nested = rows.getLast();
    nested.setMaterialName(nestedName);
    nested.setMaterialSpec("YTF34H-815001");

    var initial = review(rows);
    assertThat(initial.drawingPurchaseReviewPaths()).containsExactly(direct.getPath());
    assertThat(initial.nodes()).hasSize(5);
    assertThat(initial.exclusions()).isEmpty();
    var updated = review(rows, direct.getPath());
    assertThat(updated.drawingPurchaseReviewPaths()).isEmpty();
    assertThat(updated.nodes()).extracting(EffectiveBomNodeDraft::sourceNodePath)
        .contains(nested.getPath()).doesNotContain(direct.getPath());
    assertThat(build(rows).nodes()).as("未经报价员选择不能按名称自动排除").hasSize(5);
  }

  @ParameterizedTest @ValueSource(strings = {"密封圈", "阀体（半成品）"})
  void sameNameWithDifferentCodesOnlyOffersTheDirectRowForManualReview(String name) {
    var rows = tree("LOWER");
    rows.get(1).setMaterialCode("UPPER");
    rows.get(1).setMaterialName(" " + name + " ");
    rows.getLast().setMaterialName(name);
    assertThat(review(rows).drawingPurchaseReviewPaths()).containsExactly(rows.get(1).getPath());
    assertThat(build(rows).exclusions()).isEmpty();
    rows.get(2).setQtyPerParent(new java.math.BigDecimal("2"));
    assertThat(review(rows).drawingPurchaseReviewPaths()).isEmpty();
    rows.get(2).setQtyPerParent(java.math.BigDecimal.ONE);
    rows.getLast().setPriceOrgCode("220");
    assertThat(review(rows).drawingPurchaseReviewPaths()).isEmpty();
  }

  @Test void exactCodeGetsTheOnlyNestedUseBeforeAnEarlierSameNameRow() {
    var rows = tree("LOWER");
    rows.get(1).setMaterialCode("OTHER");
    var exact = row(43, "LOWER", "P", 1, "/P/ED:exact/", "1", "采购件", "E_DRAWING");
    exact.setMaterialName("名称已变更");
    rows.add(exact);
    assertThat(review(rows).drawingPurchaseReviewPaths()).containsExactly(exact.getPath());
    assertThat(review(rows, exact.getPath()).drawingPurchaseReviewPaths()).isEmpty();
    exact.setMaterialCode("ANOTHER");
    exact.setMaterialName(rows.get(1).getMaterialName());
    var chosen = review(rows).drawingPurchaseReviewPaths();
    assertThat(chosen).hasSize(1);
    assertThat(review(rows, chosen.iterator().next()).drawingPurchaseReviewPaths()).isEmpty();
  }

  @ParameterizedTest @ValueSource(strings = {"", " ", "-", "/", "—"})
  void placeholdersAreNotAName(String name) {
    var rows = tree("A");
    rows.get(1).setMaterialCode("B");
    rows.get(1).setMaterialName(name);
    rows.getLast().setMaterialName(name);
    assertThat(review(rows).drawingPurchaseReviewPaths()).isEmpty();
  }

  @ParameterizedTest @ValueSource(strings = {"阀体", "阀体毛坯二型", "阀座(半成品)"})
  void similarNamesDoNotMatch(String name) {
    var rows = tree("A");
    rows.get(1).setMaterialCode("B");
    rows.get(1).setMaterialName("阀体毛坯");
    rows.getLast().setMaterialName(name);
    assertThat(review(rows).drawingPurchaseReviewPaths()).isEmpty();
  }

  @Test void aNameMatchMustBeInsideAnActiveManufacturingBranch() {
    var rows = tree("A");
    rows.get(1).setMaterialCode("B");
    rows.get(2).setShapeAttr("采购件");
    assertThat(review(rows).drawingPurchaseReviewPaths()).isEmpty();
    rows.get(2).setShapeAttr("制造件");
    rows.get(1).setShapeAttr("委外加工件");
    assertThat(review(rows).drawingPurchaseReviewPaths()).isEmpty();
  }

  @ParameterizedTest @ValueSource(strings={"202052303","O-RING-001"})
  void onlyNestedOccurrenceIsChargedRegardlessOfMaterialNameOrOrder(String code) {
    var rows=tree(code);
    Collections.reverse(rows);
    var result=build(rows);
    assertThat(result.nodes()).filteredOn(n->n.materialCode().equals(code))
        .singleElement().extracting(EffectiveBomNodeDraft::parentNodeKey).isEqualTo("SOURCE:E_DRAWING|107|5");
    assertThat(result.exclusions()).singleElement().satisfies(x->{
      assertThat(x.excludedRootSourcePath()).isEqualTo("/P/ED:2236/");
      assertThat(x.triggerSourcePath()).isEqualTo("/P/ED:2214/ED:2216/U9SRC:X/");
    });
    assertThat(rows).hasSize(5);
  }

  @ParameterizedTest @ValueSource(strings={"202052303", "DRAW-P:3.175 G100"})
  void financeCanKeepBothOccurrencesOrRemoveOnlyTheDrawingRow(String code) {
    var rows = tree(code);
    var upper = "/P/ED:2236/";
    var lower = "/P/ED:2214/ED:2216/U9SRC:X/";
    var decisions = rows.stream().map(r -> shape(r.getMaterialCode(), QuoteMaterialShape.fromU9(r.getShapeAttr())))
        .toArray(EffectiveBomShapeDecision[]::new);
    var base = request(rows, decisions);
    var shown = builder().build(new EffectiveBomBuildRequest(rows, base.alternativeGroups(),
        base.selectedMaterialCodeByGroupKey(), base.shapeDecisionByMaterialCode(), base.maxDepth(), true, Set.of()));
    assertThat(shown.drawingPurchaseReviewPaths()).containsExactly(upper);
    assertThat(shown.nodes()).hasSize(5);
    assertThat(shown.exclusions()).isEmpty();

    var result = builder().build(new EffectiveBomBuildRequest(rows, base.alternativeGroups(),
        base.selectedMaterialCodeByGroupKey(), base.shapeDecisionByMaterialCode(), base.maxDepth(), true, Set.of(upper)));
    assertThat(result.drawingPurchaseReviewPaths()).isEmpty();
    assertThat(result.nodes()).filteredOn(n -> n.materialCode().equals(code)).singleElement()
        .extracting(EffectiveBomNodeDraft::sourceNodePath).isEqualTo(lower);
    assertThat(result.exclusions()).singleElement().extracting(EffectiveBomExclusion::excludedRootSourcePath)
        .isEqualTo(upper);
    assertThat(rows).hasSize(5);
  }

  @ParameterizedTest @ValueSource(strings={"U9","TECH_UPLOAD","TECH_REFERENCE"})
  void preservesIdenticalStructureFromOtherSources(String origin) {
    var rows=tree("A");
    rows.forEach(r->r.setSourceType(origin));
    assertThat(build(rows).nodes()).hasSize(5);
  }

  @Test void twoIndependentManufacturingBranchesKeepTheirOwnPurchases() {
    var rows=tree("A");
    rows.add(row(40,"B","P",1,"/P/B/","1","制造件","E_DRAWING"));
    rows.add(row(41,"A","B",2,"/P/B/inner/","1","采购件","E_DRAWING"));
    assertThat(build(rows).nodes()).filteredOn(n->n.materialCode().equals("A"))
        .extracting(EffectiveBomNodeDraft::parentNodeKey)
        .containsExactlyInAnyOrder("SOURCE:E_DRAWING|107|5","SOURCE:E_DRAWING|107|40");
  }

  @Test void unmatchedQuantityOrIdentityDoesNotRemoveUpperUse() {
    var rows=tree("A");
    rows.get(2).setQtyPerParent(java.math.BigDecimal.valueOf(2));
    assertThat(build(rows).nodes()).hasSize(5);
    rows.get(1).setMaterialCode("B");
    rows.get(2).setQtyPerParent(java.math.BigDecimal.ONE);
    assertThat(build(rows).nodes()).hasSize(5);
  }

  @Test void onlyOneOfTwoIdenticalDirectRowsCanMatchOneManufacturedOccurrence() {
    var rows=tree("A");
    rows.add(row(39,"A","P",1,"/P/ED:extra/","1","采购件","E_DRAWING"));
    assertThat(build(rows).nodes()).filteredOn(n->n.materialCode().equals("A")).hasSize(2);
  }

  @Test void cutManufactureBranchCannotSuppressDirectUse() {
    var rows=tree("A"); rows.get(2).setShapeAttr("采购件");
    assertThat(build(rows).nodes()).filteredOn(n->n.materialCode().equals("A"))
        .singleElement().extracting(EffectiveBomNodeDraft::sourceNodePath).isEqualTo("/P/ED:2236/");
  }

  @Test void distinctDrawingOnlySupplyWithoutMaterialCodeIsNotMerged() {
    assertThat(build(tree("DRAW-P:STEEL-BALL")).nodes()).hasSize(5);
  }

  @Test void directPurchaseInAnotherSubassemblyIsNotAnAncestorDuplicate() {
    var rows=tree("A");rows.remove(1);
    rows.add(row(42,"B","P",1,"/P/B/","1","制造件","E_DRAWING"));
    rows.add(row(43,"A","B",2,"/P/B/ED:outside/","1","采购件","E_DRAWING"));
    assertThat(build(rows).nodes()).filteredOn(n->n.materialCode().equals("A")).hasSize(2);
  }

  @Test void duplicateValveIsRemovedWithItsCopperBranchAfterDrawingAssemblyExpansion() {
    var result = build(valveAssembly("0.1138"));
    assertThat(result.nodes()).filteredOn(n -> n.materialCode().equals("202050027"))
        .singleElement().extracting(EffectiveBomNodeDraft::parentNodeKey)
        .isEqualTo("SOURCE:E_DRAWING|107|2");
    assertThat(result.nodes()).filteredOn(n -> n.materialCode().equals("301110013"))
        .singleElement().extracting(EffectiveBomNodeDraft::qtyPerTop)
        .satisfies(qty -> assertThat(qty).isEqualByComparingTo("0.1138"));
    assertThat(result.exclusions()).singleElement().satisfies(excluded ->
        assertThat(excluded.excludedRootSourcePath()).isEqualTo("/P/ED:valve/"));
  }

  @Test void distinctCopperQuantityPreservesBothManufacturingBranches() {
    assertThat(build(valveAssembly("0.1140")).exclusions()).isEmpty();
  }

  @ParameterizedTest @ValueSource(strings={"U9","TECH_UPLOAD","TECH_REFERENCE"})
  void manufactureOverlapDoesNotChangeOtherBomSources(String origin) {
    var rows = valveAssembly("0.1138");
    rows.forEach(row -> row.setSourceType(origin));
    assertThat(build(rows).nodes()).hasSize(6);
  }

  @Test void matchingValvesInIndependentAssembliesBothRemain() {
    var rows = valveAssembly("0.1138");
    rows.removeIf(row -> row.getId() == 5 || row.getId() == 6);
    rows.add(row(7,"second","P",1,"/P/ED:second/","1","制造件","E_DRAWING"));
    rows.add(row(8,"202050027","second",2,"/P/ED:second/U9SRC:valve/","1","制造件","U9_EXPANDED"));
    rows.add(row(9,"301110013","202050027",3,"/P/ED:second/U9SRC:valve/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"));
    assertThat(build(rows).nodes()).filteredOn(n -> n.materialCode().equals("202050027")).hasSize(2);
  }

  @Test void separateDrawingBranchesUseTheirOwnValveAndOnlyOneDirectUseCanMatch() {
    var rows = valveAssembly("0.1138");
    rows.add(row(7,"202050027","P",1,"/P/ED:extra/","1","制造件","E_DRAWING"));
    rows.add(row(8,"301110013","202050027",2,"/P/ED:extra/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"));
    var result = build(rows);
    assertThat(result.exclusions()).hasSize(1);
    assertThat(result.nodes()).filteredOn(n -> n.materialCode().equals("202050027")).hasSize(2);
    assertThat(result.nodes()).filteredOn(n -> n.materialCode().equals("301110013")).hasSize(2);
  }

  @Test void matchingAnIntermediateDrawingAlsoAccountsForItsOwnManufacturedPartOnce() {
    var rows = nestedValve();
    var result = review(rows);
    assertThat(result.exclusions()).extracting(EffectiveBomExclusion::excludedRootSourcePath)
        .containsExactlyInAnyOrder("/P/ED:valve/", "/P/ED:blank/");
    assertThat(result.nodes()).filteredOn(n -> n.materialCode().equals("blank"))
        .singleElement().extracting(EffectiveBomNodeDraft::sourceNodePath)
        .isEqualTo("/P/ED:assembly/U9SRC:valve/U9SRC:blank/");
    rows.add(row(11,"blank","P",1,"/P/ED:extra/","1","制造件","E_DRAWING"));
    rows.add(row(12,"301110013","blank",2,"/P/ED:extra/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"));
    assertThat(review(rows).nodes()).filteredOn(n -> n.materialCode().equals("blank")).hasSize(2);
  }

  @Test void aDifferentInputOrNoMatchingIntermediateBranchKeepsTheDirectPart() {
    var rows = nestedValve();
    rows.removeIf(row -> List.of(5L,6L,8L).contains(row.getId()));
    assertThat(review(rows).exclusions()).isEmpty();
    var changed = nestedValve();
    changed.getLast().setQtyPerParent(new java.math.BigDecimal("0.114"));
    assertThat(review(changed).nodes()).filteredOn(n -> n.materialCode().equals("blank")).hasSize(2);
  }

  private static List<BomRawHierarchy> nestedValve() {
    var rows = valveAssembly("0.1138");
    rows.removeIf(row -> row.getId() == 4 || row.getId() == 6);
    rows.add(row(4,"blank","202050027",3,"/P/ED:assembly/U9SRC:valve/U9SRC:blank/","1","制造件","U9_EXPANDED"));
    rows.add(row(7,"301110013","blank",4,"/P/ED:assembly/U9SRC:valve/U9SRC:blank/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"));
    rows.add(row(6,"blank","202050027",2,"/P/ED:valve/U9SRC:blank/","1","制造件","U9_EXPANDED"));
    rows.add(row(8,"301110013","blank",3,"/P/ED:valve/U9SRC:blank/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"));
    rows.add(row(9,"blank","P",1,"/P/ED:blank/","1","制造件","E_DRAWING"));
    rows.add(row(10,"301110013","blank",2,"/P/ED:blank/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"));
    return rows;
  }

  private static List<BomRawHierarchy> valveAssembly(String directCopperQty) {
    return new ArrayList<>(List.of(
        row(1,"P","P",0,"/P/","1","制造件","E_DRAWING"),
        row(2,"202050031","P",1,"/P/ED:assembly/","1","制造件","E_DRAWING"),
        row(3,"202050027","202050031",2,"/P/ED:assembly/U9SRC:valve/","1","制造件","U9_EXPANDED"),
        row(4,"301110013","202050027",3,"/P/ED:assembly/U9SRC:valve/U9SRC:copper/","0.1138","采购件","U9_EXPANDED"),
        row(5,"202050027","P",1,"/P/ED:valve/","1","制造件","E_DRAWING"),
        row(6,"301110013","202050027",2,"/P/ED:valve/U9SRC:copper/",directCopperQty,"采购件","U9_EXPANDED")));
  }
}
