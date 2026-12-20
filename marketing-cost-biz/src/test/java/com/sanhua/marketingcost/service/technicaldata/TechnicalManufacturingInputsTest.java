package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingEvidence;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingNodeEvidence;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TechnicalManufacturingInputsTest {
  private final TechnicalDataCostingSources sources = mock(TechnicalDataCostingSources.class);
  private final TechnicalDataVersionContentCodec codec =
      mock(TechnicalDataVersionContentCodec.class);
  private final QuoteBomSupplementDetailMapper details = mock(QuoteBomSupplementDetailMapper.class);
  private final TechnicalNetWeights weights = mock(TechnicalNetWeights.class);
  private final TechnicalManufacturingInputs service =
      new TechnicalManufacturingInputs(sources, codec, details, mock(ElectronicDrawingManufacturingInputs.class),
          mock(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing.class),
          mock(TechnicalBomCostingInputs.class), weights);
  private final List<QuoteBomSupplementDetail> rows = new ArrayList<>();
  private QuoteBomSupplementDetail raw;

  @BeforeEach
  void prepareSharedManufacturingSource() {
    var product = new QuoteTechProduct();
    product.setOaFormItemId(11L);
    product.setAccountingMonth("2026-09");
    var version = new QuoteTechDataVersion();
    version.setId(84L);
    var task = new com.sanhua.marketingcost.entity.QuoteTechTask();
    task.setBusinessUnitType("COMMERCIAL");
    task.setApplicableOrgCode("210");
    var source =
        new TechnicalDataCostingSources.Source("MANUFACTURING", task, product, version, 83L);
    when(sources.preparationSources(99L, "2026-10", Set.of("DRAWING_BOM", "MANUFACTURING"))).thenReturn(Map.of("MANUFACTURING", source));
    var evidence =
        new ManufacturingNodeEvidence(
            "制造件",
            "DRAW-M",
            new BigDecimal("2"),
            new BigDecimal("10"),
            "g",
            "铜棒",
            null,
            "NO_SCRAP_CONFIRMED",
            List.of());
    var material =
        new RawMaterial(
            "RAW:7",
            "7",
            31L,
            "MAKE",
            "RAW",
            "DRAW-R",
            new BigDecimal(".010"),
            new BigDecimal(".015"),
            "kg",
            null,
            new BigDecimal(".015"),
            new BigDecimal("120"),
            evidence);
    when(codec.manufacturing(version))
        .thenReturn(
            new Manufacturing(
                List.of(material),
                new ManufacturingEvidence(
                    11L, "2026-09", 31L, "a".repeat(64), LocalDateTime.now())));
    var parent = detail("MAKE", "PRODUCT", "/PRODUCT/ED:7/", 1, "2", "2", "只");
    parent.setSourceElectronicNodeId(7L);
    raw = detail("RAW", "MAKE", "/PRODUCT/ED:7/TECH:83:RAW:7/", 2, ".01500000", ".03000000", "kg");
    rows.add(parent);
    rows.add(raw);
    when(details.selectList(any())).thenReturn(rows);
  }

  @Test void anotherApprovedCorrectionAppliesToTheNewCalculationWithoutEditingItsDrawingOrQuantity() {
    var original = service.byParentPath(99L, "2026-10").get("/PRODUCT/ED:7/").material();
    var change = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange(
        new BigDecimal("10.5"), new BigDecimal("9.25"), 7L, "技术甲", LocalDateTime.now());
    when(weights.findAll("COMMERCIAL", "210", List.of("MAKE"))).thenReturn(Map.of("MAKE", change));
    var used = service.byParentPath(99L, "2026-10").get("/PRODUCT/ED:7/").material();
    assertThat(TechnicalDataManufacturingRules.calculationInput(used).netWeightG()).isEqualByComparingTo("9.25");
    assertThat(used.evidence().sourceNetWeight()).isEqualByComparingTo("10");
    assertThat(used.grossWeightKg()).isEqualTo(original.grossWeightKg());
    assertThat(used.quantityPerParent()).isEqualTo(original.quantityPerParent());
    assertThat(original.netWeightKg()).isEqualByComparingTo("0.010");
    assertThat(original.evidence().netWeightChange()).isNull();
  }

  @Test void persistedRawUsesIndependentDecimalRoundingWithoutChangingTheConfirmedWeight() {
    var gross = new BigDecimal("0.03907862526");
    var material = new RawMaterial("RAW:7", "7", 31L, "MAKE", "RAW", "DRAW-R",
        new BigDecimal(".02739"), gross, "kg", null, gross, null, null);
    var content = new Manufacturing(List.of(material), null);
    raw.setNodeSourceType("TECH_RAW");
    raw.setQtyPerParent(new BigDecimal(".03907863"));
    raw.setQtyPerTop(new BigDecimal(".07815725"));
    assertThatThrownBy(() -> service.byParentPath(content, 84L, rows)).hasMessageContaining("单件用量");
    raw.setId(6L);
    var inputs = service.byParentPath(content, 84L, rows);
    assertThat(inputs.get("/PRODUCT/ED:7/").material().grossWeightKg()).isEqualByComparingTo(gross);
    raw.setQtyPerTop(new BigDecimal(".07815726"));
    assertThatThrownBy(() -> service.byParentPath(content, 84L, rows)).hasMessageContaining("总用量");
    raw.setQtyPerParent(new BigDecimal(".03907862"));
    assertThatThrownBy(() -> service.byParentPath(content, 84L, rows)).hasMessageContaining("单件用量");
    raw.setQtyPerParent(new BigDecimal(".03907863"));
    raw.setNodeSourceType("U9");
    assertThatThrownBy(() -> service.byParentPath(content, 84L, rows)).hasMessageContaining("单件用量");
  }

  @Test void planLoadsPathsOncePerProductAndReadsSubmittedChangesInTheNextPlan() {
    var parent = new com.sanhua.marketingcost.entity.BomCostingRow();
    parent.setOaFormItemId(99L);
    parent.setPeriodMonth("2026-10");
    parent.setMaterialCode("MAKE");
    parent.setPath("/PRODUCT/ED:7/");
    var plan = new TechnicalManufacturingInputs.Read();
    assertThat(service.forParentInPlan(parent, plan)).isNotNull();
    parent.setPath("/PRODUCT/OTHER/");
    assertThat(service.forParentInPlan(parent, plan)).isNull();
    service.completeBomChildrenInPlan(parent, plan);
    service.completeBomChildrenInPlan(parent, plan);
    verify(sources).preparationSources(99L, "2026-10", Set.of("DRAWING_BOM"));
    verify(sources).preparationSources(99L, "2026-10", Set.of("DRAWING_BOM", "MANUFACTURING"));
    parent.setOaFormItemId(100L);
    parent.setPath("/PRODUCT/ED:7/");
    assertThat(service.forParentInPlan(parent, plan)).isNull();
    parent.setOaFormItemId(99L);
    when(sources.preparationSources(99L,"2026-10",Set.of("DRAWING_BOM","MANUFACTURING"))).thenReturn(Map.of());
    assertThat(service.forParentInPlan(parent, new TechnicalManufacturingInputs.Read())).isNull();
  }

  @Test
  void byproductsDoNotRequireUnsubmittedPackaging() {
    var itemId = 650L;
    var month = "2026-11";
    when(sources.preparationSources(itemId, month)).thenThrow(
        new EffectiveTechnicalDataException(
            "TECH_DATA_TASK_NOT_SUBMITTED", itemId, month, List.of("PACKAGE"), "原补录尚未全部提交：包装"));
    var publicResult = new BomByproductSettlementReadResult(
        List.of(), List.of(), List.of());
    assertThat(service.byproducts(itemId, month, "COMMERCIAL", List.of(), publicResult)).isEqualTo(publicResult);
    verify(sources).preparationSources(itemId, month, Set.of("DRAWING_BOM", "MANUFACTURING"));
  }

  @Test
  void acceptsEquivalentDecimalQuantitiesAndKeepsOriginalApprovedVersion() {
    var result = service.byParentPath(99L, "2026-10");
    assertThat(result).hasSize(1);
    var input = result.get("/PRODUCT/ED:7/");
    assertThat(input.versionId()).isEqualTo(84L);
    assertThat(input.material().quantityPerParent()).isEqualByComparingTo(".015");
  }

  @Test
  void onlyAnExplicitlyDeferredBranchCanWaitForSiblingRawMaterialsInAPreview() {
    var visible = sources.preparationSources(99L, "2026-10", Set.of("DRAWING_BOM", "MANUFACTURING"));
    var other = detail("MAKE", "PRODUCT", "/PRODUCT/ED:8/", 1, "2", "2", "只");
    other.setSourceElectronicNodeId(8L);
    assertThat(service.previewInputs(99L, "2026-10", visible, List.of(other), Set.of(7L))).isEmpty();
    assertThatThrownBy(() -> service.byParentPath(99L, "2026-10", visible, List.of(other)))
        .hasMessageContaining("唯一图库节点");
    other.setSourceElectronicNodeId(7L);
    other.setMaterialCode("CHANGED");
    assertThatThrownBy(() -> service.previewInputs(99L, "2026-10", visible, List.of(other), Set.of(7L)))
        .hasMessageContaining("唯一图库节点");
    assertThatThrownBy(() -> service.previewInputs(99L, "2026-10", visible, List.of(rows.getFirst()), Set.of(7L)))
        .hasMessageContaining("唯一原材料节点");
    assertThat(service.byParentPath(99L, "2026-10", visible, rows)).containsOnlyKeys("/PRODUCT/ED:7/");
  }

  @Test
  void partialPreviewUsesItsOwnRowsAndRetainsExactParentAndChildChecks() {
    var visible = sources.preparationSources(99L, "2026-10", Set.of("DRAWING_BOM", "MANUFACTURING"));
    when(details.selectList(any())).thenReturn(List.of());
    assertThat(service.byParentPath(99L,"2026-10",visible,rows)).containsOnlyKeys("/PRODUCT/ED:7/");
    assertThatThrownBy(()->service.byParentPath(99L,"2026-10",visible))
        .hasMessageContaining("唯一图库节点");
    rows.add(rows.getFirst());
    assertThatThrownBy(()->service.byParentPath(99L,"2026-10",visible,rows))
        .hasMessageContaining("唯一图库节点");
  }

  @ParameterizedTest
  @ValueSource(strings = {"RAW", "OTHER-RAW"})
  void rejectsDuplicateOrAdditionalRawChildren(String material) {
    rows.add(detail(material, "MAKE", "/PRODUCT/ED:7/EXTRA/", 2, ".015", ".030", "kg"));
    assertThatThrownBy(() -> service.byParentPath(99L, "2026-10")).hasMessageContaining("唯一原材料节点");
  }

  @Test
  void rejectsChangedQuantityDespiteUnchangedMaterialCode() {
    raw.setQtyPerParent(new BigDecimal(".020"));
    assertThatThrownBy(() -> service.byParentPath(99L, "2026-10"))
        .hasMessageContaining("单件用量与已确认补录不一致");
  }

  @Test
  void rejectsChangedUnit() {
    raw.setUnit("g");
    assertThatThrownBy(() -> service.byParentPath(99L, "2026-10")).hasMessageContaining("单位或单件用量");
  }

  @Test
  void rejectsInconsistentExtendedQuantity() {
    raw.setQtyPerTop(new BigDecimal(".015"));
    assertThatThrownBy(() -> service.byParentPath(99L, "2026-10"))
        .hasMessageContaining("总用量与父件数量不一致");
  }

  @Test
  void doesNotBorrowRawChildFromAnotherOccurrenceOfTheSameMaterial() {
    raw.setPath("/PRODUCT/ED:70/TECH:83:RAW:70/");
    assertThatThrownBy(() -> service.byParentPath(99L, "2026-10")).hasMessageContaining("唯一原材料节点");
  }

  private static QuoteBomSupplementDetail detail(
      String code,
      String parent,
      String path,
      int level,
      String perParent,
      String perTop,
      String unit) {
    var row = new QuoteBomSupplementDetail();
    row.setMaterialCode(code);
    row.setParentCode(parent);
    row.setPath(path);
    row.setLevel(level);
    row.setQtyPerParent(new BigDecimal(perParent));
    row.setQtyPerTop(new BigDecimal(perTop));
    row.setUnit(unit);
    return row;
  }
}
