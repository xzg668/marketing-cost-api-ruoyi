package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.dto.MakePartPriceGenerateResponse;
import com.sanhua.marketingcost.dto.priceprepare.NoScrapConfirmResponse;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.BomCostingRowSubRef;
import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.entity.MakePartPriceGapItem;
import com.sanhua.marketingcost.entity.MaterialScrapRef;
import com.sanhua.marketingcost.enums.MaterialFormAttrEnum;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.mapper.BomCostingRowSubRefMapper;
import com.sanhua.marketingcost.mapper.MakePartPriceCalcRowMapper;
import com.sanhua.marketingcost.mapper.MakePartPriceGapItemMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.MakePartNoScrapConfirmationService;
import com.sanhua.marketingcost.service.MakePartPriceCalculator;
import com.sanhua.marketingcost.service.MakePartProcessTypePolicy;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import com.sanhua.marketingcost.service.MakePartSourceDataService;
import com.sanhua.marketingcost.service.MakePartWeightService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

class MakePartPriceGenerationServiceImplTest {

  private MakePartSourceDataService sourceDataService;
  private BomCostingRowSubRefMapper bomCostingRowSubRefMapper;
  private MakePartWeightService weightService;
  private MakePartScrapMappingService scrapMappingService;
  private MakePartMaterialPriceResolveService priceResolveService;
  private MakePartNoScrapConfirmationService noScrapConfirmationService;
  private MakePartPriceCalcRowMapper calcRowMapper;
  private MakePartPriceGapItemMapper gapItemMapper;
  private MakePartPriceGenerationServiceImpl service;
  private com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs
      manufacturingInputs;

  @BeforeEach
  void setUp() {
    sourceDataService = mock(MakePartSourceDataService.class);
    bomCostingRowSubRefMapper = mock(BomCostingRowSubRefMapper.class);
    weightService = mock(MakePartWeightService.class);
    scrapMappingService = mock(MakePartScrapMappingService.class);
    priceResolveService = mock(MakePartMaterialPriceResolveService.class);
    noScrapConfirmationService = mock(MakePartNoScrapConfirmationService.class);
    calcRowMapper = mock(MakePartPriceCalcRowMapper.class);
    gapItemMapper = mock(MakePartPriceGapItemMapper.class);
    when(noScrapConfirmationService.findEffective(any(), any(), any())).thenReturn(null);
    manufacturingInputs =
        mock(com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.class);
    when(manufacturingInputs.completeBomChildrenInPlan(any(), any())).thenReturn(null);
    service =
        new MakePartPriceGenerationServiceImpl(
            sourceDataService,
            bomCostingRowSubRefMapper,
            new MakePartProcessTypePolicy(),
            weightService,
            scrapMappingService,
            priceResolveService,
            new MakePartPriceCalculator(),
            noScrapConfirmationService,
            calcRowMapper,
            gapItemMapper,
            manufacturingInputs, new com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec(new com.fasterxml.jackson.databind.ObjectMapper()));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void technicalNodeUsesApprovedWeightsAndPurchasePriceUnit(boolean blank) {
    var parent = parent("MAKE-TECH");
    parent.setId(501L);
    parent.setOaFormItemId(10L);
    parent.setPeriodMonth("2026-05");
    parent.setBusinessUnitType("COMMERCIAL");
    parent.setPath("/P/MAKE-TECH/");
    var evidence =
        new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent
            .ManufacturingNodeEvidence(
            "制造件",
            "DRAW",
            BigDecimal.ONE,
            new BigDecimal("10"),
            "g",
            "铜棒",
            "铜",
            "MATCHED",
            List.of(
                new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent
                    .ManufacturingScrap("SCRAP", "废料", "克")), false, false, false, blank ? "毛坯加工" : null);
    var raw =
        new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial(
            "RAW:7",
            "7",
            9L,
            "MAKE-TECH",
            "RAW",
            "DRAW-RAW",
            new BigDecimal(".01"),
            blank ? BigDecimal.ONE : new BigDecimal("15"),
            blank ? "件" : "克",
            null,
            new BigDecimal(".015"),
            new BigDecimal("120"),
            evidence);
    when(manufacturingInputs.forParentInPlan(eq(parent), any()))
        .thenReturn(
            new com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.Input(
                84L, parent.getPath(), raw));
    when(sourceDataService.listDedupedChildren(eq("MAKE-TECH"), any(), eq("210")))
        .thenReturn(List.of());
    var scrap = scrap("SCRAP");
    scrap.setScrapUnit("克");
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any())).thenReturn(List.of(scrap));
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("RAW"), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(okPrice("RAW", blank ? "2.00" : ".066"));
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("SCRAP"), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(okPrice("SCRAP", ".005"));

    var result = service.calculateForBomRow(parent, priceAsOf(), null, false).getFirst();

    assertThat(result.getGrossWeightG()).isEqualByComparingTo("15");
    assertThat(result.getNetWeightG()).isEqualByComparingTo("10");
    assertThat(result.getRawUnitPrice()).isEqualByComparingTo(blank ? "2" : "66");
    assertThat(result.getScrapUnitPrice()).isEqualByComparingTo("5");
    assertThat(result.getCostPrice()).isEqualByComparingTo(blank ? "1.975" : ".965");
    assertThat(result.getSourceCostingRowId()).isEqualTo(501L);
    assertThat(result.getRemark()).contains("net_length_mm=120", "version=84", "node=7");
    org.mockito.Mockito.verifyNoInteractions(weightService);
    verify(calcRowMapper, never()).insert(any(MakePartPriceCalcRow.class));
  }

  @Test
  void identicalMaterialAtDifferentNodesKeepsItsOwnRawMaterialAndWeights() {
    var first = parent("MAKE");
    first.setId(501L);
    first.setPath("/P/A/");
    var second = parent("MAKE");
    second.setId(502L);
    second.setPath("/P/B/");
    for (var parent : List.of(first, second)) {
      parent.setOaFormItemId(10L);
      parent.setPeriodMonth("2026-05");
      parent.setBusinessUnitType("COMMERCIAL");
      String rawCode = parent == first ? "RAW-A" : "RAW-B";
      var gross = new BigDecimal(parent == first ? ".015" : ".020");
      var evidence =
          new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent
              .ManufacturingNodeEvidence(
              "制造件",
              "DRAW",
              BigDecimal.ONE,
              new BigDecimal("10"),
              "g",
              "铜棒",
              "铜",
              "MATCHED",
              List.of(
                  new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent
                      .ManufacturingScrap("SCRAP", "废料", "kg")));
      var raw =
          new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial(
              rawCode,
              parent.getId().toString(),
              9L,
              "MAKE",
              rawCode,
              "RAW-DRAW",
              new BigDecimal(".01"),
              gross,
              "kg",
              null,
              gross,
              new BigDecimal("120"),
              evidence);
      when(manufacturingInputs.forParentInPlan(eq(parent), any()))
          .thenReturn(
              new com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.Input(
                  84L, parent.getPath(), raw));
      var scrap = scrap("SCRAP");
      scrap.setScrapUnit("kg");
      when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq(rawCode), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any())).thenReturn(List.of(scrap));
      when(priceResolveService.calculateMaterialUnitPrice(
              eq(rawCode), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
          .thenReturn(okPrice(rawCode, "66"));
    }
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(first, second));
    when(sourceDataService.listDedupedChildren(eq("MAKE"), any(), eq("210"))).thenReturn(List.of());
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("SCRAP"), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(okPrice("SCRAP", "5"));

    var result = service.calculateRowsByOa("OA-001", "COMMERCIAL", "2026-05", priceAsOf(), null);

    assertThat(result)
        .extracting(MakePartPriceCalcRow::getSourceCostingRowId)
        .containsExactly(501L, 502L);
    assertThat(result)
        .extracting(MakePartPriceCalcRow::getChildMaterialNo)
        .containsExactly("RAW-A", "RAW-B");
    assertThat(result.get(0).getParentTotalCostPrice()).isEqualByComparingTo(".965");
    assertThat(result.get(1).getParentTotalCostPrice()).isEqualByComparingTo("1.270");
    org.mockito.Mockito.verifyNoInteractions(weightService);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  @DisplayName("特殊上卷父件第四步只计算第三步冻结的原材料，不把普通兄弟件当作废料原料")
  void specialRollupParentOnlyCalculatesFrozenRawMaterial(boolean completeBom) {
    BomCostingRow parent = parent("2018000671211");
    parent.setId(501L);
    parent.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    BomU9Source normalSibling = child("203240247", "只");
    normalSibling.setQtyPerParent(BigDecimal.ONE);
    BomU9Source rollupRaw = child("301220046", "kg");
    rollupRaw.setQtyPerParent(new BigDecimal("0.008"));
    BomCostingRowSubRef ref = rollupRef(501L, "301220046", "软磁不锈钢棒", "0.00786000");

    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    if (completeBom) {
      when(manufacturingInputs.completeBomChildrenInPlan(eq(parent), any()))
          .thenReturn(List.of(normalSibling, rollupRaw));
    } else {
      when(sourceDataService.listDedupedChildren(eq("2018000671211"), any(), eq("210")))
          .thenReturn(List.of(normalSibling, rollupRaw));
    }
    when(bomCostingRowSubRefMapper.selectSpecialRollupChildren(List.of(501L)))
        .thenReturn(List.of(ref));
    when(weightService.resolveWeights(any(), any(), any(), any(), any(), any(), eq(true)))
        .thenAnswer(call -> weight(call.<BomU9Source>getArgument(1).getChildMaterialNo()));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("301220046"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("301990752")));
    when(weightService.resolveWeights(
            eq("2018000671211"),
            eq(rollupRaw),
            eq("原材料加工"),
            eq("2026-05"),
            eq(LocalDate.of(2026, 5, 31)),
            eq("COMMERCIAL"),
            eq(false)))
        .thenReturn(
            com.sanhua.marketingcost.dto.MakePartWeightResult.of(
                "2018000671211",
                "301220046",
                "原材料加工",
                new BigDecimal("7.86"),
                new BigDecimal("5.50"),
                "OK",
                ""));
    when(priceResolveService.calculateMaterialUnitPrice(
            any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPrice(invocation.getArgument(0), "10"));

    List<MakePartPriceCalcRow> rows =
        service.calculateRowsByOa("OA-001", "COMMERCIAL", "2026-05", priceAsOf(), null);

    assertThat(rows)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getParentMaterialNo()).isEqualTo("2018000671211");
              assertThat(row.getChildMaterialNo()).isEqualTo("301220046");
              assertThat(row.getQtyPerParent()).isEqualByComparingTo("0.00786000");
              assertThat(row.getScrapCode()).isEqualTo("301990752");
            });
    verify(scrapMappingService).listMappings(org.mockito.ArgumentMatchers.eq("301220046"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any());
    verify(scrapMappingService, never()).listMappings(org.mockito.ArgumentMatchers.eq("203240247"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any());
    verify(priceResolveService, never())
        .calculateMaterialUnitPrice(eq("203240247"), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
  }

  @Test
  void technicalPreviewOnlyPricesTheSelectedBlankAndLeavesTheBallIndependent() {
    var parent = parent("CAP");
    parent.setOaFormItemId(7L);
    parent.setPath("/TOP/CAP@TB_1/");
    parent.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    parent.setQtyPerTop(new BigDecimal("3"));
    parent.setCurrentSubRefs(List.of(rollupRef(null, "BLANK", "封盖毛坯", "1", "3")));
    var blank = child("BLANK", "只");
    blank.setQtyPerParent(BigDecimal.ONE);
    var ball = child("BALL", "只");
    var input = new com.sanhua.marketingcost.service.technicaldata.TechnicalBomCalculationInput(
        null, null, null, Map.of(), null);
    var scenario = PricePrepareScenarioContext.oaLocked(7L, "210").withTechnicalInput(input);
    when(manufacturingInputs.completeBomChildren(parent, input)).thenReturn(List.of(ball, blank));
    when(weightService.resolveWeights(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenAnswer(call -> com.sanhua.marketingcost.dto.MakePartWeightResult.of("CAP",
            call.<BomU9Source>getArgument(1).getChildMaterialNo(), "毛坯加工",
            new BigDecimal("2.03"), new BigDecimal("2.00"), "OK", ""));
    when(scrapMappingService.listMappings(any(), any(), any())).thenReturn(List.of(scrap("SCRAP")));
    when(priceResolveService.calculateMaterialUnitPrice(any(), any(), any(), any(), any(), any(), any(),
        any(MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(call -> okPrice(call.getArgument(0), "SCRAP".equals(call.getArgument(0)) ? "7.21238938" : ".13"));

    var rows = service.calculateForBomRow(parent, priceAsOf(), scenario, false);

    assertThat(rows).extracting(MakePartPriceCalcRow::getChildMaterialNo).containsExactly("BLANK");
    assertThat(rows.getFirst().getCostPrice()).isEqualByComparingTo("0.12978363");
    verify(weightService).resolveWeights(eq("CAP"), eq(blank), eq("毛坯加工"), any(), any(), eq("COMMERCIAL"), eq(false));
    verify(scrapMappingService, never()).listMappings(eq("BALL"), any(), any());
    Mockito.verifyNoInteractions(sourceDataService, bomCostingRowSubRefMapper);
  }

  @Test
  @DisplayName("特殊上卷同料号等数量重复时保留祖先倍率且不重复放大单件用量")
  void specialRollupNormalizesEqualRepeatedPathsWithAncestorMultiplier() {
    BomCostingRow parent = parent("1053000301622");
    parent.setId(501L);
    parent.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    // 每个上级挂 2+2 个垫圈，上一级数量为 2，因此累计到顶层共有 8 个垫圈。
    parent.setQtyPerTop(new BigDecimal("8"));
    BomU9Source raw = child("301260124", "kg");
    raw.setQtyPerParent(new BigDecimal("0.0053"));

    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("1053000301622"), any(), eq("210")))
        .thenReturn(List.of(raw));
    when(bomCostingRowSubRefMapper.selectSpecialRollupChildren(List.of(501L)))
        .thenReturn(
            List.of(
                rollupRef(501L, "301260124", "不锈钢板", "0.0053", "0.0212"),
                rollupRef(501L, "301260124", "不锈钢板", "0.0053", "0.0212")));

    List<MakePartPriceCalcRow> rows =
        service.previewStructureByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(rows)
        .singleElement()
        .satisfies(row -> assertThat(row.getQtyPerParent()).isEqualByComparingTo("0.0053"));
  }

  @Test
  @DisplayName("特殊上卷同料号1加2不等数量重复时还原真实单件用量")
  void specialRollupNormalizesUnequalRepeatedPaths() {
    BomCostingRow parent = parent("1053000301690");
    parent.setId(502L);
    parent.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    parent.setQtyPerTop(new BigDecimal("3"));
    BomU9Source raw = child("301070047", "kg");
    raw.setQtyPerParent(new BigDecimal("0.0056"));

    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("1053000301690"), any(), eq("210")))
        .thenReturn(List.of(raw));
    when(bomCostingRowSubRefMapper.selectSpecialRollupChildren(List.of(502L)))
        .thenReturn(
            List.of(
                rollupRef(502L, "301070047", "铜箔", "0.0056", "0.0056"),
                rollupRef(502L, "301070047", "铜箔", "0.0056", "0.0112")));

    List<MakePartPriceCalcRow> rows =
        service.previewStructureByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(rows)
        .singleElement()
        .satisfies(row -> assertThat(row.getQtyPerParent()).isEqualByComparingTo("0.0056"));
  }

  @Test
  @DisplayName("特殊上卷同一父件下不同子件分别还原用量互不聚合")
  void specialRollupKeepsDifferentChildrenIndependent() {
    BomCostingRow parent = parent("1053000301687");
    parent.setId(503L);
    parent.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    parent.setQtyPerTop(new BigDecimal("30"));
    BomU9Source steel = child("301240299", "kg");
    steel.setQtyPerParent(new BigDecimal("0.0379"));
    BomU9Source copper = child("301070047", "kg");
    copper.setQtyPerParent(new BigDecimal("0.0056"));

    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("1053000301687"), any(), eq("210")))
        .thenReturn(List.of(steel, copper));
    when(bomCostingRowSubRefMapper.selectSpecialRollupChildren(List.of(503L)))
        .thenReturn(
            List.of(
                rollupRef(503L, "301240299", "不锈钢卷", "0.0379", "1.137"),
                rollupRef(503L, "301070047", "铜箔", "0.0056", "0.168")));

    List<MakePartPriceCalcRow> rows =
        service.previewStructureByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(rows)
        .extracting(MakePartPriceCalcRow::getChildMaterialNo, MakePartPriceCalcRow::getQtyPerParent)
        .containsExactly(
            org.assertj.core.groups.Tuple.tuple("301240299", new BigDecimal("0.0379")),
            org.assertj.core.groups.Tuple.tuple("301070047", new BigDecimal("0.0056")));
  }

  @Test
  @DisplayName("按单个制造件生成成功并落库")
  void generateByMaterial() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));

    MakePartPriceGenerateResponse response =
        service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    assertThat(response.getParentCount()).isEqualTo(1);
    assertThat(response.getRowCount()).isEqualTo(1);
    assertThat(response.getOkCount()).isEqualTo(1);
    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    MakePartPriceCalcRow row = captor.getValue();
    assertThat(row.getCalcBatchId()).startsWith("MPPG-");
    assertThat(row.getPricingMonth()).isEqualTo("2026-05");
    assertThat(row.getPriceAsOfTime()).isEqualTo(LocalDateTime.of(2026, 5, 31, 23, 59, 59));
    assertThat(row.getPriceComplete()).isTrue();
    assertThat(row.getParentMaterialNo()).isEqualTo("MAKE-001");
    assertThat(row.getCostPrice()).isEqualByComparingTo("4.74450000");
    verify(gapItemMapper, never()).insert(any(MakePartPriceGapItem.class));
  }

  @Test
  @DisplayName("T21：自制件月度生成固化并传递 price_as_of_time")
  void monthlyGeneratePassesPriceAsOfTimeToChildPricing() {
    LocalDateTime priceAsOfTime = LocalDateTime.of(2026, 5, 26, 10, 30);
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05", priceAsOfTime);

    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    assertThat(captor.getValue().getPricingMonth()).isEqualTo("2026-05");
    assertThat(captor.getValue().getPriceAsOfTime()).isEqualTo(priceAsOfTime);
    verify(priceResolveService)
        .calculateMaterialUnitPrice(
            eq("RAW-001"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-26")),
            eq(priceAsOfTime),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(c -> c != null && "210".equals(c.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
    verify(priceResolveService)
        .calculateMaterialUnitPrice(
            eq("SCRAP-001"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-26")),
            eq(priceAsOfTime),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(c -> c != null && "210".equals(c.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
  }

  @Test
  @DisplayName("按 OA 生成成功")
  void generateByOa() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));

    MakePartPriceGenerateResponse response =
        service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(response.getParentCount()).isEqualTo(1);
    assertThat(response.getTotalCount()).isEqualTo(1);
    assertThat(response.getStatusSummary()).containsEntry("OK", 1);
    verify(sourceDataService).listManufacturedParents("OA-001", "COMMERCIAL", null);
  }

  @Test
  @DisplayName("价格准备按单个自制件生成，不重复计算同 OA 的其他自制件")
  void generateByOaMaterialScopesOneParent() {
    BomCostingRow selected = parent("MAKE-001");
    BomCostingRow other = parent("MAKE-002");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(selected, other));
    when(sourceDataService.listDedupedChildren(eq("MAKE-001"), any(), eq("210")))
        .thenReturn(List.of(child("RAW-001", "kg")));
    when(weightService.resolveWeights(
            eq("MAKE-001"),
            any(BomU9Source.class),
            eq("原材料加工"),
            any(),
            any(),
            eq("COMMERCIAL"),
            anyBoolean()))
        .thenReturn(weight("RAW-001"));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-001"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-001")));
    when(priceResolveService.calculateMaterialUnitPrice(
            any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPriceByCode(invocation.getArgument(0)));

    MakePartPriceGenerateResponse response =
        service.generateByOaMaterial(
            "OA-001", "MAKE-001", "COMMERCIAL", "2026-05", priceAsOf(), null);

    assertThat(response.getParentCount()).isEqualTo(1);
    assertThat(response.getTotalCount()).isEqualTo(1);
    verify(sourceDataService, never()).listDedupedChildren(eq("MAKE-002"), any(), any());
    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    assertThat(captor.getValue().getParentMaterialNo()).isEqualTo("MAKE-001");
  }

  @Test
  @DisplayName("价格类型页面只读预览制造件结构，不取价也不写计算行和缺口")
  void previewStructureByOaDoesNotPersistOrResolvePrices() {
    BomCostingRow parent = parent("MAKE-001");
    BomU9Source child = child("RAW-001", "kg");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("MAKE-001"), any(), eq("210")))
        .thenReturn(List.of(child));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-001"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-001")));

    List<MakePartPriceCalcRow> rows =
        service.previewStructureByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(rows)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getParentMaterialNo()).isEqualTo("MAKE-001");
              assertThat(row.getChildMaterialNo()).isEqualTo("RAW-001");
              assertThat(row.getScrapCode()).isEqualTo("SCRAP-001");
            });
    verify(calcRowMapper, never()).insert(any(MakePartPriceCalcRow.class));
    verify(calcRowMapper, never()).updateById(any(MakePartPriceCalcRow.class));
    verify(gapItemMapper, never()).insert(any(MakePartPriceGapItem.class));
    verify(gapItemMapper, never()).updateById(any(MakePartPriceGapItem.class));
    verify(weightService, never())
        .resolveWeights(any(), any(), any(), any(), any(), any(), anyBoolean());
    verify(priceResolveService, never())
        .calculateMaterialUnitPrice(any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
  }

  @Test
  @DisplayName("第四步自制件完整试算返回价格，但不写计算行、缺口或联动价")
  void calculateRowsByOaDoesNotPersist() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));
    when(priceResolveService.calculateMaterialUnitPrice(
            any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPriceByCode(invocation.getArgument(0)));

    List<MakePartPriceCalcRow> rows =
        service.calculateRowsByOa("OA-001", "COMMERCIAL", "2026-05", priceAsOf(), null);

    assertThat(rows)
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getStatus()).isEqualTo("OK");
              assertThat(row.getPriceComplete()).isTrue();
              assertThat(row.getParentTotalCostPrice()).isNotNull();
              assertThat(row.getId()).isNull();
            });
    verify(calcRowMapper, never()).insert(any(MakePartPriceCalcRow.class));
    verify(calcRowMapper, never()).updateById(any(MakePartPriceCalcRow.class));
    verify(gapItemMapper, never()).insert(any(MakePartPriceGapItem.class));
    verify(gapItemMapper, never()).updateById(any(MakePartPriceGapItem.class));

  }

  @Test
  @DisplayName("自制件直接子项按成本行上游 U9 组织查询，不按业务单元猜组织")
  void generateByOaPassesParentPriceOrgToU9ChildrenQuery() {
    BomCostingRow plateParent = parent("MAKE-PLATE");
    plateParent.setPriceOrgCode("220");
    plateParent.setMaterialOrganizationCode("PLATE");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(plateParent));
    when(sourceDataService.listDedupedChildren(eq("MAKE-PLATE"), any(), eq("220")))
        .thenReturn(List.of());

    MakePartPriceGenerateResponse response =
        service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(response.getStatusSummary()).containsEntry("MISSING_BOM", 1);
    verify(sourceDataService).listDedupedChildren(eq("MAKE-PLATE"), any(), eq("220"));
  }

  @Test
  @DisplayName("按 OA 生成时只取当前月份父项且同父项去重，避免历史 BOM 批次重复累计")
  void generateByOaScopesAndDeduplicatesManufacturedParents() {
    BomCostingRow oldParent = parent("MAKE-001");
    oldParent.setPeriodMonth("2026-04");
    BomCostingRow currentParent = parent("MAKE-001");
    currentParent.setPeriodMonth("2026-05");
    BomCostingRow duplicateCurrentParent = parent("MAKE-001");
    duplicateCurrentParent.setPeriodMonth("2026-05");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(oldParent, currentParent, duplicateCurrentParent));
    BomU9Source child = child("RAW-001", "kg");
    when(sourceDataService.listDedupedChildren(eq("MAKE-001"), any(), eq("210")))
        .thenReturn(List.of(child));
    when(weightService.resolveWeights(
            "MAKE-001", child, "原材料加工", "2026-05", LocalDate.of(2026, 5, 31), "COMMERCIAL", false))
        .thenReturn(weight("RAW-001"));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-001"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-001")));
    when(priceResolveService.calculateMaterialUnitPrice(
            any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPriceByCode(invocation.getArgument(0)));

    MakePartPriceGenerateResponse response =
        service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(response.getParentCount()).isEqualTo(1);
    assertThat(response.getRowCount()).isEqualTo(1);
    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    MakePartPriceCalcRow row = captor.getValue();
    assertThat(row.getPricingMonth()).isEqualTo("2026-05");
    assertThat(row.getParentMaterialNo()).isEqualTo("MAKE-001");
    assertThat(row.getCostPrice()).isEqualByComparingTo("4.74450000");
    assertThat(row.getParentTotalCostPrice()).isEqualByComparingTo("4.74450000");
    verify(sourceDataService, times(1)).listDedupedChildren(eq("MAKE-001"), any(), eq("210"));
  }

  @Test
  @DisplayName("期间为空时按当前 yyyy-MM 写入价格月份")
  void blankPeriodUsesCurrentMonth() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));

    service.generateByMaterial("MAKE-001", "COMMERCIAL", null);

    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    assertThat(captor.getValue().getPricingMonth()).isEqualTo(YearMonth.now().toString());
  }

  @Test
  @DisplayName("多 child、多 scrap 能生成多行并汇总")
  void generateMultipleChildrenAndScraps() {
    BomCostingRow parent = parent("MAKE-001");
    BomU9Source rawA = child("RAW-A", "kg");
    BomU9Source rawB = child("RAW-B", "千克");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("MAKE-001"), any(), eq("210")))
        .thenReturn(List.of(rawA, rawB));
    when(weightService.resolveWeights(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(weight("RAW-A"), weight("RAW-B"));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-A"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-A1"), scrap("SCRAP-A2")));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-B"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-B1")));
    when(priceResolveService.calculateMaterialUnitPrice(
            any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPriceByCode(invocation.getArgument(0)));

    MakePartPriceGenerateResponse response =
        service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(response.getRowCount()).isEqualTo(3);
    assertThat(response.getOkCount()).isEqualTo(3);
    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper, times(3)).insert(captor.capture());
    assertThat(captor.getAllValues())
        .extracting(MakePartPriceCalcRow::getScrapCode)
        .containsExactly("SCRAP-A1", "SCRAP-A2", "SCRAP-B1");
    assertThat(captor.getAllValues())
        .allSatisfy(
            row -> assertThat(row.getParentTotalCostPrice()).isEqualByComparingTo("14.23350000"));
    verify(weightService)
        .resolveWeights(
            "MAKE-001", rawA, "原材料加工", "2026-05", LocalDate.of(2026, 5, 31), "COMMERCIAL", true);
    verify(weightService)
        .resolveWeights(
            "MAKE-001", rawB, "原材料加工", "2026-05", LocalDate.of(2026, 5, 31), "COMMERCIAL", true);
  }

  @Test
  @DisplayName("FCQ-05：财务场景多子原材料、净毛重和Cu废料独立重算")
  void financeScenarioRecalculatesMultiChildAndScrapWithSameWeights() {
    BomCostingRow parent = parent("MAKE-001");
    BomU9Source rawA = child("RAW-CU-A", "kg");
    BomU9Source rawB = child("RAW-CU-B", "kg");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("MAKE-001"), any(), eq("210")))
        .thenReturn(List.of(rawA, rawB));
    when(weightService.resolveWeights(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(weight("RAW-CU-A"), weight("RAW-CU-B"));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-CU-A"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-CU-A")));
    when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("RAW-CU-B"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
        .thenReturn(List.of(scrap("SCRAP-CU-B")));
    PricePrepareScenarioContext context =
        new PricePrepareScenarioContext(
            QuotePriceScenarioType.FINANCE_QUOTE_BASE,
            "GROUP-1",
            "PPR-OA-1",
            Map.of("Cu", new BigDecimal("90")));
    when(priceResolveService.calculateMaterialUnitPrice(
            any(),
            any(),
            any(),
            any(),
            any(),
            any(),
            argThat(
                c ->
                    c != null
                        && "210".equals(c.supplierReviews().priceOrgCode())
                        && c.variableOverrides().equals(context.variableOverrides())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPriceByCode(invocation.getArgument(0)));

    MakePartPriceGenerateResponse response =
        service.generateByOa("OA-001", "COMMERCIAL", "2026-05", priceAsOf(), context);

    assertThat(response.getRowCount()).isEqualTo(2);
    ArgumentCaptor<MakePartPriceCalcRow> rows = ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper, times(2)).insert(rows.capture());
    assertThat(rows.getAllValues())
        .allSatisfy(
            row -> {
              assertThat(row.getPriceScenarioType()).isEqualTo("FINANCE_QUOTE_BASE");
              assertThat(row.getGrossWeightG()).isEqualByComparingTo("80");
              assertThat(row.getNetWeightG()).isEqualByComparingTo("55");
            });
    verify(priceResolveService)
        .calculateMaterialUnitPrice(
            eq("RAW-CU-A"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-31")),
            eq(priceAsOf()),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(
                c ->
                    c != null
                        && "210".equals(c.supplierReviews().priceOrgCode())
                        && c.variableOverrides().equals(context.variableOverrides())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
    verify(priceResolveService)
        .calculateMaterialUnitPrice(
            eq("SCRAP-CU-A"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-31")),
            eq(priceAsOf()),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(
                c ->
                    c != null
                        && "210".equals(c.supplierReviews().priceOrgCode())
                        && c.variableOverrides().equals(context.variableOverrides())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
  }

  @Test
  @DisplayName("异常场景能写入状态和备注")
  void writesErrorRows() {
    BomCostingRow parent = parent("MAKE-ERR");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq("MAKE-ERR"), any(), eq("210")))
        .thenReturn(List.of());

    MakePartPriceGenerateResponse response =
        service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(response.getErrorCount()).isEqualTo(1);
    assertThat(response.getStatusSummary()).containsEntry("MISSING_BOM", 1);
    ArgumentCaptor<MakePartPriceCalcRow> captor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    assertThat(captor.getValue().getStatus()).isEqualTo("MISSING_BOM");
    assertThat(captor.getValue().getItemProcessType()).isEqualTo("UNKNOWN");
    assertThat(captor.getValue().getPriceComplete()).isFalse();
    assertThat(captor.getValue().getRemark()).contains("缺 U9 直接子项", "上游异常");
    verify(gapItemMapper, never()).insert(any(MakePartPriceGapItem.class));
  }

  @Test
  @DisplayName("缺原材料价：主表保留原材料和废料关系，并生成 RAW 缺价清单")
  void missingRawPriceWritesRawGapItem() {
    stubHappyPath("MAKE-001", List.of(child("RAW-MISS", "kg")), List.of(scrap("SCRAP-001")));
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("RAW-MISS"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-31")),
            eq(priceAsOf()),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(c -> c != null && "210".equals(c.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(
            MakePartMaterialPriceResolveResult.miss("RAW-MISS", "MISSING_PRICE", "缺原材料价格", "固定价"));

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    ArgumentCaptor<MakePartPriceCalcRow> rowCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(rowCaptor.capture());
    assertThat(rowCaptor.getValue().getChildMaterialNo()).isEqualTo("RAW-MISS");
    assertThat(rowCaptor.getValue().getScrapCode()).isEqualTo("SCRAP-001");
    assertThat(rowCaptor.getValue().getPriceComplete()).isFalse();

    ArgumentCaptor<MakePartPriceGapItem> gapCaptor =
        ArgumentCaptor.forClass(MakePartPriceGapItem.class);
    verify(gapItemMapper).insert(gapCaptor.capture());
    MakePartPriceGapItem gap = gapCaptor.getValue();
    assertThat(gap.getPricingMonth()).isEqualTo("2026-05");
    assertThat(gap.getParentMaterialNo()).isEqualTo("MAKE-001");
    assertThat(gap.getChildMaterialNo()).isEqualTo("RAW-MISS");
    assertThat(gap.getScrapCode()).isEqualTo("SCRAP-001");
    assertThat(gap.getMissingPriceRole()).isEqualTo("RAW");
    assertThat(gap.getMissingMaterialNo()).isEqualTo("RAW-MISS");
    assertThat(gap.getOaPushStatus()).isEqualTo("NOT_PUSHED");
    assertThat(gap.getReason()).contains("原材料价缺失");
  }

  @Test
  @DisplayName("缺废料价：主表保留原材料和废料关系，并生成 SCRAP 缺价清单")
  void missingScrapPriceWritesScrapGapItem() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-MISS")));
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("SCRAP-MISS"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-31")),
            eq(priceAsOf()),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(c -> c != null && "210".equals(c.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(
            MakePartMaterialPriceResolveResult.miss("SCRAP-MISS", "MISSING_PRICE", "缺废料价格", "固定价"));

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    ArgumentCaptor<MakePartPriceCalcRow> rowCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(rowCaptor.capture());
    assertThat(rowCaptor.getValue().getChildMaterialNo()).isEqualTo("RAW-001");
    assertThat(rowCaptor.getValue().getScrapCode()).isEqualTo("SCRAP-MISS");
    assertThat(rowCaptor.getValue().getPriceComplete()).isFalse();

    ArgumentCaptor<MakePartPriceGapItem> gapCaptor =
        ArgumentCaptor.forClass(MakePartPriceGapItem.class);
    verify(gapItemMapper).insert(gapCaptor.capture());
    MakePartPriceGapItem gap = gapCaptor.getValue();
    assertThat(gap.getMissingPriceRole()).isEqualTo("SCRAP");
    assertThat(gap.getMissingMaterialNo()).isEqualTo("SCRAP-MISS");
    assertThat(gap.getChildMaterialNo()).isEqualTo("RAW-001");
    assertThat(gap.getScrapCode()).isEqualTo("SCRAP-MISS");
    assertThat(gap.getReason()).contains("废料价缺失");
  }

  @Test
  @DisplayName("原材料价和废料价都缺：同一明细生成 RAW 与 SCRAP 两条缺价清单")
  void missingRawAndScrapPriceWritesTwoGapItems() {
    stubHappyPath("MAKE-001", List.of(child("RAW-MISS", "kg")), List.of(scrap("SCRAP-MISS")));
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("RAW-MISS"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-31")),
            eq(priceAsOf()),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(c -> c != null && "210".equals(c.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(
            MakePartMaterialPriceResolveResult.miss("RAW-MISS", "MISSING_PRICE", "缺原材料价格", null));
    when(priceResolveService.calculateMaterialUnitPrice(
            eq("SCRAP-MISS"),
            eq("2026-05"),
            eq(LocalDate.parse("2026-05-31")),
            eq(priceAsOf()),
            eq("OA-001"),
            eq("COMMERCIAL"),
            argThat(c -> c != null && "210".equals(c.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(
            MakePartMaterialPriceResolveResult.miss("SCRAP-MISS", "MISSING_PRICE", "缺废料价格", null));

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    ArgumentCaptor<MakePartPriceGapItem> gapCaptor =
        ArgumentCaptor.forClass(MakePartPriceGapItem.class);
    verify(gapItemMapper, times(2)).insert(gapCaptor.capture());
    assertThat(gapCaptor.getAllValues())
        .extracting(MakePartPriceGapItem::getMissingPriceRole)
        .containsExactly("RAW", "SCRAP");
    assertThat(gapCaptor.getAllValues())
        .extracting(MakePartPriceGapItem::getMissingMaterialNo)
        .containsExactly("RAW-MISS", "SCRAP-MISS");
  }

  @Test
  @DisplayName("缺废料映射：主表保留原材料，不生成 SCRAP 补价行")
  void missingScrapMappingDoesNotCreateScrapGapWithoutScrapCode() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of());

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    ArgumentCaptor<MakePartPriceCalcRow> rowCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(rowCaptor.capture());
    assertThat(rowCaptor.getValue().getChildMaterialNo()).isEqualTo("RAW-001");
    assertThat(rowCaptor.getValue().getScrapCode()).isEmpty();
    assertThat(rowCaptor.getValue().getStatus())
        .isEqualTo(MakePartPriceCalculator.STATUS_MISSING_SCRAP_MAPPING);
    verify(gapItemMapper, never()).insert(any(MakePartPriceGapItem.class));
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"true,lp_material_scrap_ref", "false,MakePartWeightService"})
  void workbenchIdentifiesTheInputBlockingPlateMaterialNetWeight(boolean hasByproducts, String source) {
    var parent = parent("1053000306305");
    parent.setId(501L);
    parent.setOaFormItemId(686L);
    parent.setPriceOrgCode("220");
    parent.setPeriodMonth("2026-12");
    var stainless = child("9810000083521", "千克");
    stainless.setQtyPerParent(new BigDecimal("0.621"));
    var copper = child("9810000083569", "千克");
    for (var child : List.of(stainless, copper)) {
      child.setParentMaterialNo(parent.getMaterialCode());
      child.setPriceOrgCode("220");
      child.setBomVersion("F001");
    }
    when(sourceDataService.listDedupedChildren(eq(parent.getMaterialCode()), any(), eq("220")))
        .thenReturn(List.of(stainless, copper));
    when(priceResolveService.calculateMaterialUnitPrice(any(), any(), any(), any(), any(), any(), any(), any()))
        .thenAnswer(call -> okPrice(call.getArgument(0), "10"));
    var byproducts = mock(com.sanhua.marketingcost.mapper.U9BomByproductMasterMapper.class);
    when(byproducts.selectList(any())).thenReturn(hasByproducts
        ? List.of(byproduct("301991071", "0.008"), byproduct("301990315", "0.001")) : List.of());
    var weights = new MakePartWeightServiceImpl(mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class),
        mock(com.sanhua.marketingcost.mapper.MakePartChildNetWeightMapper.class), scrapMappingService, byproducts,
        org.mockito.Mockito.mock(com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights.class));
    var json = new com.fasterxml.jackson.databind.ObjectMapper();
    var generation = new MakePartPriceGenerationServiceImpl(sourceDataService, bomCostingRowSubRefMapper,
        new MakePartProcessTypePolicy(), weights, scrapMappingService, priceResolveService,
        new MakePartPriceCalculator(), noScrapConfirmationService, calcRowMapper, gapItemMapper,
        manufacturingInputs, new com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec(json));
    var preparation = new MakePartPricePrepareStrategyImpl(generation, json);
    var item = new com.sanhua.marketingcost.dto.priceprepare.PricePreparePlanItem();
    item.setBomRow(parent);
    item.setMaterialCode(parent.getMaterialCode());
    var date = LocalDateTime.of(2026, 12, 5, 10, 0);
    var result = preparation.calculate(parent.getOaNo(), "COMMERCIAL", "2026-12", date, null, item);
    assertThat(result.getGaps()).extracting(gap -> gap.getGapMaterialCode())
        .containsExactly("9810000083521", "9810000083569");
    assertThat(result.getGaps()).allSatisfy(gap -> {
      assertThat(gap.getSourceTable()).isEqualTo(source);
      assertThat(gap.getMessage()).contains(hasByproducts ? "废料料号" : "缺少净重");
    });
    if (hasByproducts) {
      when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("9810000083521"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any())).thenReturn(List.of(scrap("301991071")));
      when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq("9810000083569"), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any())).thenReturn(List.of(scrap("301990315")));
      var rows = generation.calculateForBomRow(parent, date, null, false);
      assertThat(rows).extracting(MakePartPriceCalcRow::getStatus).containsExactly("OK", "OK");
      assertThat(rows.get(0).getNetWeightG()).isEqualByComparingTo("613");
      assertThat(rows.get(1).getNetWeightG()).isEqualByComparingTo("79");
    }
    verify(calcRowMapper, never()).insert(any(MakePartPriceCalcRow.class));
  }

  private com.sanhua.marketingcost.entity.U9BomByproductMaster byproduct(String code, String weightKg) {
    var row = new com.sanhua.marketingcost.entity.U9BomByproductMaster();
    row.setByproductMaterialNo(code);
    row.setOutputQty(new BigDecimal(weightKg));
    row.setUnit("千克");
    return row;
  }

  @Test
  @DisplayName("301300339 无映射但有有效无废料确认：生成 OK 明细并按0抵扣")
  void noScrapConfirmedGeneratesOkRow() {
    stubHappyPath("MAKE-001", List.of(child("301300339", "kg")), List.of());
    when(noScrapConfirmationService.findEffective("301300339", "2026-05", "COMMERCIAL"))
        .thenReturn(noScrapConfirmation());

    MakePartPriceGenerateResponse response =
        service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    assertThat(response.getOkCount()).isEqualTo(1);
    ArgumentCaptor<MakePartPriceCalcRow> rowCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(rowCaptor.capture());
    MakePartPriceCalcRow row = rowCaptor.getValue();
    assertThat(row.getChildMaterialNo()).isEqualTo("301300339");
    assertThat(row.getScrapCode()).isEmpty();
    assertThat(row.getScrapName()).isEqualTo("人工确认无废料");
    assertThat(row.getScrapUnitPrice()).isEqualByComparingTo("0");
    assertThat(row.getNoScrapConfirmed()).isTrue();
    assertThat(row.getNoScrapConfirmationId()).isEqualTo(1001L);
    assertThat(row.getStatus()).isEqualTo(MakePartPriceCalculator.STATUS_OK);
    assertThat(row.getRemark()).contains("人工确认无废料", "confirmation_id=1001", "confirmed_by=alice");
    verify(gapItemMapper, never()).insert(any(MakePartPriceGapItem.class));
  }

  @Test
  @DisplayName("有无废料确认但价格月份不在有效期：服务不命中时仍返回缺废料映射")
  void noScrapConfirmationOutOfPeriodStillMissingMapping() {
    stubHappyPath("MAKE-001", List.of(child("301300339", "kg")), List.of());
    when(noScrapConfirmationService.findEffective("301300339", "2026-04", "COMMERCIAL"))
        .thenReturn(null);

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-04");

    ArgumentCaptor<MakePartPriceCalcRow> rowCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(rowCaptor.capture());
    assertThat(rowCaptor.getValue().getStatus())
        .isEqualTo(MakePartPriceCalculator.STATUS_MISSING_SCRAP_MAPPING);
    assertThat(rowCaptor.getValue().getRemark()).contains("缺废料映射");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"55", "0"})
  @DisplayName("件数毛坯保留已生效人工无废料确认：本件净重加明确0废料重反算毛重")
  void countedBlankWithConfirmedNoScrapCanReconstructGross(String net) {
    var bom = child("301300339", "只"); bom.setQtyPerParent(BigDecimal.ONE);
    stubHappyPath("MAKE-001", List.of(bom), List.of());
    when(weightService.resolveWeights(any(), any(), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(com.sanhua.marketingcost.dto.MakePartWeightResult.of(
            "MAKE-001", "301300339", "毛坯加工", null, new BigDecimal(net),
            "MISSING_WEIGHT", "缺有效副产品废料重，无法反算毛重"));
    when(noScrapConfirmationService.findEffective("301300339", "2026-05", "COMMERCIAL"))
        .thenReturn(noScrapConfirmation());
    var response = service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");
    assertThat(response.getOkCount()).isEqualTo(1);
    var captor = ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(captor.capture());
    var saved = captor.getValue();
    assertThat(saved.getGrossWeightG()).isEqualByComparingTo(net);
    assertThat(saved.getNetWeightG()).isEqualByComparingTo(net);
    assertThat(saved.getCostPrice()).isEqualByComparingTo("82.95");
    assertThat(saved.getNoScrapConfirmationId()).isEqualTo(1001L);
  }

  @Test
  @DisplayName("有正常 CMS 废料映射时优先走映射，不读取无废料确认")
  void normalScrapMappingDoesNotReadNoScrapConfirmation() {
    stubHappyPath("MAKE-001", List.of(child("301300339", "kg")), List.of(scrap("SCRAP-001")));

    service.generateByMaterial("MAKE-001", "COMMERCIAL", "2026-05");

    ArgumentCaptor<MakePartPriceCalcRow> rowCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(rowCaptor.capture());
    assertThat(rowCaptor.getValue().getScrapCode()).isEqualTo("SCRAP-001");
    assertThat(rowCaptor.getValue().getNoScrapConfirmed()).isFalse();
    verify(noScrapConfirmationService, never()).findEffective(any(), any(), any());
  }

  @Test
  @DisplayName("同料号和回收代码重复生成：存在则更新，不存在才新增")
  void repeatedGenerationUpdatesExistingRowsByParentAndScrapCode() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));
    MakePartPriceCalcRow existing = new MakePartPriceCalcRow();
    existing.setId(99L);
    when(calcRowMapper.selectList(any())).thenReturn(List.of(), List.of(existing));

    MakePartPriceGenerateResponse first = service.generateByOa("OA-001", "COMMERCIAL", "2026-05");
    MakePartPriceGenerateResponse second = service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    assertThat(first.getCalcBatchId()).isNotEqualTo(second.getCalcBatchId());
    verify(calcRowMapper).insert(any(MakePartPriceCalcRow.class));
    ArgumentCaptor<MakePartPriceCalcRow> updateCaptor =
        ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).updateById(updateCaptor.capture());
    assertThat(updateCaptor.getValue().getId()).isEqualTo(99L);
  }

  @Test
  @DisplayName("映射废料进入独立价源，不预热普通联动价")
  void mappedScrapIsReadWithExplicitScrapPurpose() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));
    service.generateByOa("OA-001", "COMMERCIAL", "2026-05");

    verify(priceResolveService).calculateMaterialUnitPrice(eq("SCRAP-001"), any(), any(), any(), any(), any(), any(),
        eq(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.SCRAP));
  }

  @Test
  @DisplayName("查询最新批次委托 Mapper 返回最新一次结果")
  void findLatestBatchId() {
    when(calcRowMapper.selectLatestBatchId("OA-001", "COMMERCIAL", "MAKE-001"))
        .thenReturn("MPPG-latest");

    String latest = service.findLatestBatchId("OA-001", "COMMERCIAL", "MAKE-001");

    assertThat(latest).isEqualTo("MPPG-latest");
  }

  @Test
  void keepsManufacturingPriceInputsInEachParentsOrganization() {
    var raw = child("RAW-001", "kg");
    stubHappyPath("MAKE-001", List.of(raw), List.of(scrap("SCRAP-001")));
    var other = parent("MAKE-002");
    other.setPriceOrgCode("220");
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent("MAKE-001"), other));
    when(sourceDataService.listDedupedChildren(eq("MAKE-002"), any(), eq("220")))
        .thenReturn(List.of(raw));
    when(weightService.resolveWeights(
            eq("MAKE-002"), eq(raw), any(), any(), any(), any(), anyBoolean()))
        .thenReturn(weight("RAW-001"));
    service.generateByOa("OA-001", "COMMERCIAL", "2026-05");
    var contexts = ArgumentCaptor.forClass(PricePrepareScenarioContext.class);
    verify(priceResolveService, times(4)).calculateMaterialUnitPrice(any(), any(), any(), any(),
        eq("OA-001"), eq("COMMERCIAL"), contexts.capture(), any(MakePartMaterialPriceResolveService.Purpose.class));
    assertThat(contexts.getAllValues().stream().map(value -> value.supplierReviews().priceOrgCode()).distinct())
        .containsExactly("210", "220");
  }

  @Test
  void storesFinancialManufacturingPriceWhileReturningUnchangedCustomerCalculation() {
    stubHappyPath("MAKE-001", List.of(child("RAW-001", "kg")), List.of(scrap("SCRAP-001")));
    var parent = parent("MAKE-001"); parent.setId(501L); parent.setOaFormItemId(10L);
    when(priceResolveService.calculateMaterialUnitPrice(any(), any(), any(), any(), any(), any(), any(),
        any(MakePartMaterialPriceResolveService.Purpose.class))).thenAnswer(invocation -> {
      String code = invocation.getArgument(0);
      String p0 = code.startsWith("SCRAP") ? "10" : "50";
      String p1 = code.startsWith("SCRAP") ? "75.66" : "82.95";
      var result = okPrice(code, p1);
      result.setEvidence(new com.sanhua.marketingcost.service.pricing.PriceResolveEvidence(null,null,null,null,
          null,null,null,null,false,null,com.sanhua.marketingcost.service.MakePartFinancialPricesTest.price(code,p0,p1,"2026-05","1")));
      return result;
    });
    when(calcRowMapper.insert(any(MakePartPriceCalcRow.class))).thenAnswer(invocation -> {
      ((MakePartPriceCalcRow) invocation.getArgument(0)).setId(123L); return 1;
    });
    var result = service.calculateForBomRow(parent, priceAsOf(),
        PricePrepareScenarioContext.oaLocked(10L,"210"), true).getFirst();
    var saved = ArgumentCaptor.forClass(MakePartPriceCalcRow.class);
    verify(calcRowMapper).insert(saved.capture());
    assertThat(saved.getValue().getCostPrice()).isEqualByComparingTo("3.75");
    assertThat(saved.getValue().getPriceScenarioType()).isEqualTo("FINANCE_QUOTE_BASE");
    assertThat(result.getCostPrice()).isEqualByComparingTo("4.7445");
    assertThat(result.getPriceScenarioType()).isEqualTo("OA_LOCKED");
    assertThat(result.getId()).isEqualTo(123L);
    assertThat(saved.getValue().getRawInputSnapshotJson()).isEqualTo(result.getRawInputSnapshotJson());
  }

  private void stubHappyPath(
      String parentCode, List<BomU9Source> children, List<MaterialScrapRef> scraps) {
    BomCostingRow parent = parent(parentCode);
    when(sourceDataService.listManufacturedParents(null, "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listManufacturedParents("OA-001", "COMMERCIAL", null))
        .thenReturn(List.of(parent));
    when(sourceDataService.listDedupedChildren(eq(parentCode), any(), eq("210")))
        .thenReturn(children);
    for (BomU9Source child : children) {
      when(weightService.resolveWeights(
              eq(parentCode), eq(child), eq("原材料加工"), any(), any(), eq("COMMERCIAL"), anyBoolean()))
          .thenReturn(weight(child.getChildMaterialNo()));
      when(scrapMappingService.listMappings(org.mockito.ArgumentMatchers.eq(child.getChildMaterialNo()), org.mockito.ArgumentMatchers.eq("COMMERCIAL"), org.mockito.ArgumentMatchers.any()))
          .thenReturn(scraps);
    }
    when(priceResolveService.calculateMaterialUnitPrice(
            any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(invocation -> okPriceByCode(invocation.getArgument(0)));
  }

  private BomCostingRow parent(String code) {
    BomCostingRow row = new BomCostingRow();
    row.setOaNo("OA-001");
    row.setBusinessUnitType("COMMERCIAL");
    row.setPriceOrgCode("210");
    row.setMaterialOrganizationCode("COMMERCIAL");
    row.setPeriodMonth("2026-05");
    row.setMaterialCode(code);
    row.setMaterialName("制造件");
    row.setMaterialSpec("DRW-001");
    row.setShapeAttr("制造件");
    return row;
  }

  private BomU9Source child(String code, String stockUnit) {
    BomU9Source row = new BomU9Source();
    row.setParentMaterialNo("MAKE-001");
    row.setChildMaterialNo(code);
    row.setChildMaterialName("原材料" + code);
    row.setChildMaterialSpec("SPEC-" + code);
    row.setStockUnit(stockUnit);
    row.setQtyPerParent(new BigDecimal("0.080"));
    return row;
  }

  private MaterialScrapRef scrap(String code) {
    MaterialScrapRef row = new MaterialScrapRef();
    row.setMaterialCode("RAW");
    row.setScrapCode(code);
    row.setScrapName("废料" + code);
    return row;
  }

  private BomCostingRowSubRef rollupRef(
      Long costingRowId, String materialCode, String materialName, String quantity) {
    BomCostingRowSubRef ref = new BomCostingRowSubRef();
    ref.setCostingRowId(costingRowId);
    ref.setRefType("SPECIAL_ROLLUP_CHILD");
    ref.setSubMaterialCode(materialCode);
    ref.setSubMaterialName(materialName);
    ref.setSubQtyPerParent(new BigDecimal(quantity));
    return ref;
  }

  private BomCostingRowSubRef rollupRef(
      Long costingRowId,
      String materialCode,
      String materialName,
      String quantityPerParent,
      String quantityPerTop) {
    BomCostingRowSubRef ref =
        rollupRef(costingRowId, materialCode, materialName, quantityPerParent);
    ref.setSubQtyPerTop(new BigDecimal(quantityPerTop));
    return ref;
  }

  private com.sanhua.marketingcost.dto.MakePartWeightResult weight(String childCode) {
    return com.sanhua.marketingcost.dto.MakePartWeightResult.of(
        "MAKE-001", childCode, "原材料加工", new BigDecimal("80"), new BigDecimal("55"), "OK", "");
  }

  private MakePartMaterialPriceResolveResult okPrice(String materialCode, String price) {
    return MakePartMaterialPriceResolveResult.ok(
        materialCode, "固定价", new BigDecimal(price), "", "trace@" + LocalDate.parse("2026-05-31"));
  }

  private MakePartMaterialPriceResolveResult okPriceByCode(String materialCode) {
    String price = materialCode != null && materialCode.startsWith("SCRAP") ? "75.66" : "82.95";
    return okPrice(materialCode, price);
  }

  private NoScrapConfirmResponse noScrapConfirmation() {
    NoScrapConfirmResponse response = new NoScrapConfirmResponse();
    response.setId(1001L);
    response.setBusinessUnitType("COMMERCIAL");
    response.setMaterialNo("301300339");
    response.setEffectiveFromMonth("2026-05");
    response.setStatus("ACTIVE");
    response.setConfirmedBy("alice");
    response.setConfirmedAt(LocalDateTime.of(2026, 5, 20, 10, 0));
    response.setConfirmReason("确认该料号确实无废料产生");
    return response;
  }

  private LocalDateTime priceAsOf() {
    return LocalDateTime.of(2026, 5, 31, 23, 59, 59);
  }




}
