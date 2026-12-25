package com.sanhua.marketingcost.service.electronicdrawing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

@DisplayName("电子图库图号与当前组织 U9 料号匹配")
class ElectronicDrawingMaterialMatcherTest {
  private final MaterialMasterRawMapper mapper = mock(MaterialMasterRawMapper.class);
  private final DrawingMatchRules rules = mock(DrawingMatchRules.class);
  private final ElectronicDrawingMaterialMatcher matcher =
      new ElectronicDrawingMaterialMatcher(mapper, rules);

  @Test
  void placeholderIsNotAnIdentityEvenWhenTheCatalogHasMatchingDrawingsOrCodes() {
    when(mapper.selectByLatestBatchAndCodes(anyCollection(), org.mockito.ArgumentMatchers.isNull(), eq("COMMERCIAL")))
        .thenReturn(List.of(material("－", null, null, null, "采购件")));
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(material("230000016", "/", null, null, "采购件"),
            material("719980009", "/", null, null, "采购件"), material("wrong", "／", null, null, "制造件"),
            material("none", "-", null, null, "制造件"), material("good", "A/B-2", null, null, "采购件")));
    var matches = matcher.match("COMMERCIAL", List.of(node("1", " / "), node("2", "／"), node("3", "-"),
        node("4", "－"), node("5", "A/B-2")));
    assertThat(matches.subList(0, 4)).allSatisfy(match -> {
      assertThat(match.status()).isEqualTo(ElectronicDrawingMaterialMatcher.Status.UNMATCHED);
      assertThat(match.options()).isEmpty();
    });
    assertThat(matches.getFirst().drawingCode()).isEqualTo(" / ");
    assertThat(matches.getLast().selectedMaterialCode()).isEqualTo("good");
  }

  @Test
  void exactItemInDrawingColumnUsesCurrentOrganizationEvenWithBlankDrawing() {
    var code = "9990000055118";
    when(mapper.selectByLatestBatchAndCodes(anyCollection(), org.mockito.ArgumentMatchers.isNull(), eq("COMMERCIAL")))
        .thenReturn(List.of(material(code, null, "M5", "螺母", "采购件")));
    var result = matcher.match("COMMERCIAL", List.of(node("1", code), node("2", "9990000055198")));
    assertThat(result.getFirst().selectedMaterialCode()).isEqualTo(code);
    assertThat(result.getFirst().options().getFirst().matchedBy()).isEqualTo("MATERIAL_CODE");
    assertThat(result.get(1).status()).isEqualTo(ElectronicDrawingMaterialMatcher.Status.UNMATCHED);
  }

  @Test
  void prefersConfiguredSuffixAndLooksUpOnlyFullDrawingNumbers() {
    when(rules.enabledSuffixes("COMMERCIAL")).thenReturn(List.of("(商用专用)", "-YZ5"));
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(
            material("201800067", "SHF-000-049204", null, null, "制造件"),
            material("203240232", "SHF-000-049204（商用专用）", null, null, "制造件"),
            material("1079500011009", "SHF-000-049204-YZ5", null, null, "制造件"),
            material("PARTIAL", "SHF-000-049204（商用专用）-A", null, null, "制造件")));

    var result = matcher.match("COMMERCIAL", List.of(node("9", "SHF-000-049204")));

    assertThat(result.getFirst().selectedMaterialCode()).isEqualTo("203240232");
    assertThat(result.getFirst().drawingCode()).isEqualTo("SHF-000-049204");
    verify(mapper).selectByDrawingNumbers(
        java.util.Set.of("SHF-000-049204", "SHF-000-049204(商用专用)",
            "SHF-000-049204（商用专用）", "SHF-000-049204-YZ5"), "COMMERCIAL");
  }

  @Test
  void refreshProjectsTheNewRuleWithoutChangingSavedOrManualChoices() {
    var saved = new com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode();
    saved.setId(9L);
    saved.setSourceRowNo(9);
    saved.setSourceSequence("G1:R9");
    saved.setDrawingCode("SHF-000-049204");
    saved.setMatchStatus("AUTO_MATCHED");
    saved.setResolvedMaterialCode("201800067");
    var manual = new com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode();
    org.springframework.beans.BeanUtils.copyProperties(saved, manual);
    manual.setId(10L);
    manual.setMatchStatus("MANUALLY_SELECTED");
    when(rules.enabledSuffixes("COMMERCIAL")).thenReturn(List.of("(商用专用)"));
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(material("203240232", "SHF-000-049204（商用专用）", null, null, "制造件")));

    var sources = List.of(saved, manual);
    var changes = matcher.changedAutomaticMatches("COMMERCIAL", sources);
    var preview = ElectronicDrawingMaterialMatcher.project(sources, changes);

    assertThat(changes).containsOnlyKeys(9L);
    assertThat(preview.getFirst().getResolvedMaterialCode()).isEqualTo("203240232");
    assertThat(preview.get(1)).isSameAs(manual);
    assertThat(saved.getResolvedMaterialCode()).isEqualTo("201800067");
  }

  @Test
  void keepsSameRuleAmbiguityAndFallsBackToOriginalDrawingOnOtherRows() {
    when(rules.enabledSuffixes("COMMERCIAL")).thenReturn(List.of("(商用专用)", "-YZ5"));
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(
            material("A", "A", null, null, "制造件"),
            material("A2", "A(商用专用)", null, null, "制造件"),
            material("A3", "A（商用专用）", null, null, "制造件"),
            material("B", "B", null, null, "采购件"),
            material("C2", "C-YZ5", null, null, "采购件")));

    var results = matcher.match("COMMERCIAL", List.of(node("1", "A"), node("2", "B"), node("3", "C")));

    assertThat(results.getFirst().status()).isEqualTo(ElectronicDrawingMaterialMatcher.Status.AMBIGUOUS);
    assertThat(results.getFirst().options()).extracting(ElectronicDrawingMaterialMatcher.Option::materialCode)
        .containsExactly("A2", "A3");
    assertThat(results.get(1).selectedMaterialCode()).isEqualTo("B");
    assertThat(results.get(2).selectedMaterialCode()).isEqualTo("C2");
  }

  @Test
  void autoSelectsOnlyWhenDrawingHasOneCandidate() {
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(material("1001", "D-1", null, null, "采购件")));

    var result = matcher.match("COMMERCIAL", List.of(node("1", "D-1")));

    assertThat(result.getFirst().status())
        .isEqualTo(ElectronicDrawingMaterialMatcher.Status.AUTO_MATCHED);
    assertThat(result.getFirst().selectedMaterialCode()).isEqualTo("1001");
    assertThat(result.getFirst().options().getFirst().matchedBy()).isEqualTo("DRAWING_NO");
    verify(mapper).selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL"));
  }

  @Test
  void neverSilentlyChoosesFirstWhenDrawingHasMultipleCandidates() {
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(
            List.of(
                material("1001", "D-1", null, null, "制造件"),
                material("1002", "D-1", null, null, "采购件")));

    var result = matcher.match("COMMERCIAL", List.of(node("1", "D-1")));

    assertThat(result.getFirst().status())
        .isEqualTo(ElectronicDrawingMaterialMatcher.Status.AMBIGUOUS);
    assertThat(result.getFirst().selectedMaterialCode()).isNull();
    assertThat(result.getFirst().options())
        .extracting(ElectronicDrawingMaterialMatcher.Option::materialCode)
        .containsExactly("1001", "1002");
  }

  @Test
  void onlyDrawingNumberMatchesRegardlessOfOtherFields() {
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(
            List.of(
                material("DRAWING", "D-1", null, null, "采购件"),
                material("SPEC", null, "D-1", null, "采购件"),
                material("MODEL", null, null, "D-1", "采购件")));

    var result = matcher.match("COMMERCIAL", List.of(node("1", "D-1")));

    assertThat(result.getFirst().status())
        .isEqualTo(ElectronicDrawingMaterialMatcher.Status.AUTO_MATCHED);
    assertThat(result.getFirst().selectedMaterialCode()).isEqualTo("DRAWING");
  }

  @Test
  void returnsUnmatchedInsteadOfCrossOrganizationFallback() {
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("PLATE"))).thenReturn(List.of());
    var result = matcher.match("PLATE", List.of(node("1", "D-1")));
    assertThat(result.getFirst().status())
        .isEqualTo(ElectronicDrawingMaterialMatcher.Status.UNMATCHED);
    assertThat(result.getFirst().options()).isEmpty();
  }

  @Test
  void dashUnderscoreAndSpaceDifferencesNeverBecomeAnAutomaticMatch() {
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(
            List.of(material("9990000053986", null, "不锈钢_M8_A2-70_钝化_GB/T 6170", null, "采购件")));

    var result = matcher.match("COMMERCIAL", List.of(node("40", "M8-A2-70-钝化-GB/T6170")));

    assertThat(result.getFirst().status())
        .isEqualTo(ElectronicDrawingMaterialMatcher.Status.UNMATCHED);
    assertThat(result.getFirst().selectedMaterialCode()).isNull();
  }

  @Test
  void looksUpOnlyRemainingOriginalSpecificationsOnceAndSkipsPlaceholdersAndModels() {
    when(rules.enabledSuffixes("PLATE")).thenReturn(List.of("-A"));
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("PLATE")))
        .thenReturn(List.of(material("P1", "D-1-A", null, null, "采购件"),
            material("P2", "D-2", null, null, "采购件"), material("P3", "D-2", null, null, "采购件")));
    when(mapper.selectDrawingSpecificationCandidates(anyCollection(), eq("PLATE")))
        .thenReturn(List.of(material("205687496", null, " B-JG-H0015 ", null, "采购件"),
            material("P4", null, "EXTRA", "MODEL-ONLY", "采购件")));

    var matches = matcher.match("PLATE", List.of(node("1", "D-1"), node("2", "D-2"),
        node("3", "B-JG-H0015"), node("4", "b-jg-h0015"), node("5", "/"), node("6", "-"),
        node("7", "MODEL-ONLY"), node("8", null)));

    verify(mapper).selectDrawingSpecificationCandidates(Set.of("B-JG-H0015", "MODEL-ONLY"), "PLATE");
    assertThat(matches).extracting(ElectronicDrawingMaterialMatcher.Match::selectedMaterialCode)
        .containsExactly("P1", null, "205687496", "205687496", null, null, null, null);
    assertThat(matches.get(1).status()).isEqualTo(ElectronicDrawingMaterialMatcher.Status.AMBIGUOUS);
    assertThat(matches.get(2).options().getFirst().matchedBy()).isEqualTo("MATERIAL_SPEC");
  }

  @Test
  void refreshesTheThreeUnmatchedPipesWithoutEditingSourcesSupplyOrRecipe() {
    var first = pending(26, "B-JG-H0015");
    var second = pending(27, "B-JG-H0005");
    var third = pending(28, "B-JG-H0001");
    third.setQty(java.math.BigDecimal.valueOf(2));
    var selected = pending(29, "B-JG-H0001");
    selected.setMatchStatus(ElectronicDrawingSourceNode.MATCH_MANUAL);
    selected.setResolvedMaterialCode("MANUAL");
    var supply = pending(30, "B-JG-H0005");
    supply.setMatchStatus("TECH_PURCHASE");
    var recipe = pending(31, "/");
    recipe.setSourceName("环氧树脂");
    recipe.setMaterial("A-1:B-2=50%:50%");
    var rows = List.of(first, second, third, selected, supply, recipe);
    when(mapper.selectDrawingSpecificationCandidates(anyCollection(), eq("PLATE"))).thenReturn(List.of(
        material("205687496", null, "B-JG-H0015", null, "采购件"),
        material("205686764", null, "B-JG-H0005", null, "采购件"),
        material("205686658", null, "B-JG-H0001", null, "采购件")));

    var changes = matcher.changedAutomaticMatches("PLATE", rows);
    var preview = ElectronicDrawingMaterialMatcher.project(rows, changes);

    assertThat(changes).containsOnlyKeys(26L, 27L, 28L);
    assertThat(preview).extracting(ElectronicDrawingSourceNode::getResolvedMaterialCode)
        .containsExactly("205687496", "205686764", "205686658", "MANUAL", null, null);
    assertThat(preview.get(2).getQty()).isEqualByComparingTo("2");
    assertThat(first.getMatchStatus()).isEqualTo("UNMATCHED");
    assertThat(first.getResolvedMaterialCode()).isNull();
    assertThat(matcher.changedAutomaticMatches("PLATE", preview)).isEmpty();
    verify(mapper, never()).selectByDrawingNumbers(org.mockito.ArgumentMatchers.argThat(c -> c.contains("/")), eq("PLATE"));
  }

  private ElectronicDrawingSourceNode pending(int row, String drawing) {
    var source = new ElectronicDrawingSourceNode();
    source.setId((long) row);
    source.setSourceRowNo(row);
    source.setSourceSequence("G1:R" + row);
    source.setDrawingCode(drawing);
    source.setMatchStatus(ElectronicDrawingSourceNode.MATCH_UNMATCHED);
    return source;
  }

  @Test
  void retainsEveryRowEvenWhenDrawingAndPrintedSequenceRepeat() {
    when(mapper.selectByDrawingNumbers(anyCollection(), eq("COMMERCIAL")))
        .thenReturn(List.of(material("P1", "D-1", null, null, "采购件")));
    var rows =
        List.of(
            new ElectronicDrawingMaterialMatcher.Input("group1:1", 1, "D-1", "first"),
            new ElectronicDrawingMaterialMatcher.Input("group1:2", 2, "D-1", "second"),
            new ElectronicDrawingMaterialMatcher.Input("group2:1", 1, "D-1", "third"));
    var matches = matcher.match("COMMERCIAL", rows);
    assertThat(matches)
        .extracting(ElectronicDrawingMaterialMatcher.Match::sourceSequence)
        .containsExactly("group1:1", "group1:2", "group2:1");
    assertThat(matches)
        .extracting(ElectronicDrawingMaterialMatcher.Match::selectedMaterialCode)
        .containsExactly("P1", "P1", "P1");
  }

  private ElectronicDrawingMaterialMatcher.Input node(String sequence, String drawing) {
    return new ElectronicDrawingMaterialMatcher.Input(sequence, 2, drawing, "名称");
  }

  private MaterialMasterRaw material(
      String code, String drawing, String spec, String model, String nature) {
    MaterialMasterRaw row = new MaterialMasterRaw();
    row.setMaterialCode(code);
    row.setMaterialName("名称" + code);
    row.setDrawingNo(drawing);
    row.setMaterialSpec(spec);
    row.setMaterialModel(model);
    row.setShapeAttr(nature);
    row.setUnit("件");
    return row;
  }
}
