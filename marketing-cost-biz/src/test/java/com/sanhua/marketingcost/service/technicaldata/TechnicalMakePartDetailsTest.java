package com.sanhua.marketingcost.service.technicaldata;

import static com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.service.technicaldata.TechnicalMakePartDetails.Change;
import com.sanhua.marketingcost.service.technicaldata.TechnicalMakePartDetails.Line;
import com.sanhua.marketingcost.service.technicaldata.TechnicalMakePartDetails.Sheet;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class TechnicalMakePartDetailsTest {
  private static final String PATH = "/MODEL:P/ED:5/ED:51/U9SRC:1/";
  private static final String FP = "1".repeat(64);
  private final ManufacturingEvidence evidence =
      new ManufacturingEvidence(12L, "2026-12", 316L, FP, LocalDateTime.of(2026, 12, 28, 10, 0));

  private MakePartUsage use(String original, String raw) {
    var node = new ManufacturingNodeEvidence("垫圈", "DRAW", BigDecimal.ONE, new BigDecimal("0.82"),
        "g", "不锈钢带", "316L", "NO_SCRAP_CONFIRMED", List.of(), false, true, true, "原材料加工");
    var material = new RawMaterial(MakePartUsage.key(PATH, original), PATH, 316L, "P", raw, null,
        new BigDecimal("0.00082"), new BigDecimal("0.00125"), "kg", null, new BigDecimal("0.00125"), new BigDecimal("12.75"), node);
    return new MakePartUsage(PATH, original, material);
  }

  private Manufacturing saved(MakePartUsage... rows) {
    return new Manufacturing(List.of(), evidence, List.of(), List.of(rows));
  }

  private static Line line(String path, String code) {
    return new Line(path, "P", "组件", "S01", code, code, "原料", "规格", "型号", "kg",
        new BigDecimal("0.00125"), new BigDecimal("0.00125"), new BigDecimal("0.82"), null, true, List.of(), false);
  }

  private static Change change(int version, String original, String code) {
    var item = new TechnicalDataManufacturingSaveRequest.Item();
    item.setRawMaterialNo(code);
    return new Change(version, 316L, FP, "r", PATH, original, false, item, false);
  }

  @Test void selectRequiresExactPositionAndNeverMergesTwoInputsOfTheSameParent() {
    var target = line(PATH, "A");
    var sheet = new Sheet(2, 316L, FP, "r", List.of(target, line(PATH, "B"), line("/ED:52/", "C")));
    assertThat(TechnicalMakePartDetails.selected(sheet, change(2, "A", "C"))).isSameAs(target);
    assertThatThrownBy(() -> TechnicalMakePartDetails.selected(sheet, change(1, "A", "A")))
        .isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("刷新");
    assertThatThrownBy(() -> TechnicalMakePartDetails.selected(sheet, change(2, "C", "A")))
        .hasMessageContaining("过滤后");
    assertThatThrownBy(() -> TechnicalMakePartDetails.selected(sheet, change(2, "A", " B ")))
        .hasMessageContaining("已有这项原材料");
  }

  @Test void existingDraftFormatIsUnchangedAndNewInputsKeepTheirOwnIdentity() throws Exception {
    var mapper = new ObjectMapper().findAndRegisterModules();
    var legacy = mapper.writeValueAsString(new Manufacturing(List.of(), evidence));
    assertThat(legacy).doesNotContain("makePartUsages", "pricingMaterials");
    assertThat(mapper.readValue(legacy, Manufacturing.class).makePartUsages()).isEmpty();
    var content = saved(use("A", "C"), use("B", "D"));
    var read = mapper.readValue(mapper.writeValueAsBytes(content), Manufacturing.class);
    assertThat(read).isEqualTo(content);
    assertThat(read.items()).isEmpty();
    assertThat(read.pricingMaterials()).extracting(RawMaterial::rawMaterialNo).containsExactly("C", "D");
    var product = new QuoteTechProduct();
    product.setOaFormItemId(12L);
    product.setAccountingMonth("2026-12");
    assertThat(TechnicalDataManufacturingRules.validate(read, product)).isEmpty();
    assertThat(TechnicalDataManufacturingRules.validate(saved(use("A", "C"), use("B", "C")), product))
        .anyMatch(issue -> issue.contains("重复"));
    var input = TechnicalDataManufacturingRules.calculationInput(read.makePartUsages().getFirst().material());
    assertThat(input.grossWeightG()).isEqualByComparingTo("1.25");
    assertThat(input.netWeightG()).isEqualByComparingTo("0.82");
    assertThat(input.netLengthMm()).isEqualByComparingTo("12.75");
    assertThat(input.purchasingQuantity()).isEqualByComparingTo("0.00125");
  }

  @Test void independentRevisionMapsOnlyDrawingNodesAndPreservesTheOriginalRawKey() {
    var content = saved(use("A", "C"));
    var mapped = TechnicalMakePartDetails.revisedUsages(content, 316L, 317L, Map.of(5L, 9L, 51L, 66L));
    var result = mapped.getFirst();
    assertThat(result.parentPath()).isEqualTo("/MODEL:P/ED:9/ED:66/U9SRC:1/");
    assertThat(result.material().sourceVersionId()).isEqualTo(317L);
    assertThat(result.material().netLengthMm()).isEqualByComparingTo("12.75");
    assertThat(result.material().itemKey()).isEqualTo(MakePartUsage.key(result.parentPath(), "A"));
    assertThat(result.material().evidence()).isEqualTo(content.makePartUsages().getFirst().material().evidence());
    assertThat(TechnicalMakePartDetails.revisedUsages(content, 318L, 318L, Map.of())).isEmpty();
    assertThatThrownBy(() -> TechnicalMakePartDetails.revisedUsages(content, 316L, 317L, Map.of(5L, 9L)))
        .hasMessageContaining("位置已变化");
  }

  @Test void onlyOneChildAtOnePositionUsesTheCorrection() {
    var inputs = mock(TechnicalManufacturingInputs.class, CALLS_REAL_METHODS);
    var parent = new BomCostingRow();
    parent.setOaFormItemId(12L);
    parent.setMaterialCode("P");
    parent.setPath(PATH);
    var row = new QuoteBomSupplementDetail();
    row.setPath(PATH);
    row.setMaterialCode("P");
    var content = saved(use("A", "C"));
    var data = inputs.byParentPath(content, 72L, List.of(row));
    var preview = new TechnicalBomCalculationInput(null, null, null, data, null);
    assertThat(inputs.forUsage(parent, "A", preview, null).material().rawMaterialNo()).isEqualTo("C");
    assertThat(inputs.forUsage(parent, "B", preview, null)).isNull();
    parent.setPath("/MODEL:P/ED:55/");
    assertThat(inputs.forUsage(parent, "A", preview, null)).isNull();
    assertThatThrownBy(() -> inputs.byParentPath(content, 72L, List.of())).hasMessageContaining("位置已变化");
  }

  @Test void readBackUsesTheSavedNoScrapDecisionDespitePreviousDefault() {
    var parent = new BomCostingRow();
    parent.setPath(PATH);
    parent.setMaterialCode("P");
    var row = new MakePartPriceCalcRow();
    row.setChildMaterialNo("C");
    row.setGrossWeightG(new BigDecimal("1.25"));
    row.setNetWeightG(new BigDecimal("0.82"));
    row.setNoScrapConfirmed(true);
    row.setScrapCode("OLD");
    var saved = TechnicalMakePartDetails.line(parent, "A", List.of(row), use("A", "C"), null);
    assertThat(saved.scraps()).isEmpty();
    assertThat(saved.noScrap()).isTrue();
    assertThat(saved.originalMaterialNo()).isEqualTo("A");
    assertThat(saved.rawMaterialNo()).isEqualTo("C");
    assertThat(saved.grossWeightKg()).isEqualByComparingTo("0.00125");
    assertThat(saved.netLengthMm()).isEqualByComparingTo("12.75");
    assertThat(TechnicalMakePartDetails.line(parent, "A", List.of(row), null, null).netLengthMm()).isNull();
  }

  @Test void lengthCanBeEditedOrClearedWithoutLosingItFromAnOlderWindow() throws Exception {
    var json = new ObjectMapper();
    var old = json.readValue("{\"material\":{\"rawMaterialNo\":\"A\"}}", Change.class);
    var prior = new BigDecimal("12.75");
    assertThat(old.netLengthFor(prior)).isEqualByComparingTo(prior);
    assertThat(old.netLengthFor(null)).isNull();
    var clear = json.readValue("{\"material\":{\"netLengthMm\":null},\"clearNetLength\":true}", Change.class);
    assertThat(clear.netLengthFor(prior)).isNull();
    var edited = change(2, "A", "A");
    edited.material().setNetLengthMm(new BigDecimal("0.000125"));
    assertThat(edited.netLengthFor(prior)).isEqualByComparingTo("0.000125");
    for (var bad : List.of(BigDecimal.ZERO, BigDecimal.ONE.negate())) {
      edited.material().setNetLengthMm(bad);
      assertThatThrownBy(() -> edited.netLengthFor(prior)).isInstanceOf(IllegalArgumentException.class)
          .hasMessageContaining("净长");
    }
  }
}
