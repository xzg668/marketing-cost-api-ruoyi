package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.entity.BomCostingRow;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class BomCostingRowAggregationTest {

  @Test
  void technicalRollupsKeepSeparateInputsForEachEditedOccurrence() {
    var date = LocalDate.of(2026, 12, 1);
    var first = row("/P/CAP@TB_1/", "CAP", "1", date);
    var second = row("/P/CAP@TB_2/", "CAP", "2", date);
    var u9First = row("/P/AS1/A/", "A", "2", date);
    var u9Second = row("/P/AS2/A/", "A", "3", date);
    for (var part : List.of(first, second, u9First, u9Second)) {
      part.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    }
    first.setBomVersion("TB-403");
    second.setBomVersion("TB-403");
    var result = BomCostingRowAggregation.aggregate(List.of(first, second, u9First, u9Second));
    assertThat(result.rows()).containsExactly(first, second, u9First);
    assertThat(result.pathAliases()).containsEntry(second.getPath(), second.getPath());
    assertThat(first.getQtyPerTop()).isEqualByComparingTo("1");
    assertThat(second.getQtyPerTop()).isEqualByComparingTo("2");
    assertThat(u9First.getQtyPerTop()).isEqualByComparingTo("5");
  }

  @Test
  void preservesSameMaterialOccurrencesForElectronicDrawingStructure() {
    BomCostingRow first = row(
        "/TOP/ED:1/U9:11/", "MAT-1", "1.5", LocalDate.of(2026, 8, 1));
    BomCostingRow second = row(
        "/TOP/ED:2/U9:21/", "MAT-1", "2.5", LocalDate.of(2026, 8, 1));

    BomCostingRowAggregation.Result result =
        BomCostingRowAggregation.preserveOccurrences(List.of(first, second));

    assertThat(result.rows()).containsExactly(first, second);
    assertThat(result.pathAliases())
        .containsEntry(first.getPath(), first.getPath())
        .containsEntry(second.getPath(), second.getPath());
  }

  @Test
  void keepsHouseholdOccurrencesWhileOrdinaryMaterialsStillAggregate() {
    BomCostingRow first = row("/P/H@1/", "H", "1.25", LocalDate.of(2026, 8, 1));
    BomCostingRow second = row("/P/H@2/", "H", "2.5", LocalDate.of(2026, 8, 1));
    first.setSettlementRowType("HOUSEHOLD_INQUIRY");
    second.setSettlementRowType("HOUSEHOLD_INQUIRY");
    BomCostingRow ordinaryFirst = row("/P/N@1/", "N", "1", LocalDate.of(2026, 8, 1));
    BomCostingRow ordinarySecond = row("/P/N@2/", "N", "2", LocalDate.of(2026, 8, 1));

    var result = BomCostingRowAggregation.aggregate(
        List.of(first, ordinaryFirst, second, ordinarySecond));

    assertThat(result.rows()).containsExactly(first, ordinaryFirst, second);
    assertThat(first.getQtyPerTop()).isEqualByComparingTo("1.25");
    assertThat(second.getQtyPerTop()).isEqualByComparingTo("2.5");
    assertThat(ordinaryFirst.getQtyPerTop()).isEqualByComparingTo("3");
    assertThat(result.pathAliases())
        .containsEntry(first.getPath(), first.getPath())
        .containsEntry(second.getPath(), second.getPath())
        .containsEntry(ordinarySecond.getPath(), ordinaryFirst.getPath());
  }

  @Test
  void doesNotMergeHouseholdAndOrdinaryOccurrencesOfTheSameMaterial() {
    BomCostingRow household = row("/P/H@1/", "H", "1.25", LocalDate.of(2026, 8, 1));
    household.setSettlementRowType("HOUSEHOLD_INQUIRY");
    BomCostingRow ordinary = row("/P/H@2/", "H", "2.5", LocalDate.of(2026, 8, 1));

    assertThat(BomCostingRowAggregation.aggregate(List.of(household, ordinary)).rows())
        .containsExactly(household, ordinary);
  }

  @Test
  @DisplayName("同一报价料号下同一结算料号多路径出现时按用量累加")
  void aggregatesSameMaterialAcrossBomPaths() {
    BomCostingRow first = row(
        "/1053900000062/1053000303292@30/1053000301622@30/",
        "1053000301622",
        "2",
        LocalDate.of(2026, 4, 24));
    BomCostingRow second = row(
        "/1053900000062/1053000303292@40/1053000301622@40/",
        "1053000301622",
        "2",
        LocalDate.of(2026, 6, 1));

    BomCostingRowAggregation.Result result =
        BomCostingRowAggregation.aggregate(List.of(first, second));

    assertThat(result.rows()).hasSize(1);
    BomCostingRow merged = result.rows().getFirst();
    assertThat(merged.getMaterialCode()).isEqualTo("1053000301622");
    assertThat(merged.getQtyPerParent()).isEqualByComparingTo("4");
    assertThat(merged.getQtyPerTop()).isEqualByComparingTo("4");
    assertThat(result.pathAliases())
        .containsEntry(second.getPath(), first.getPath());
  }

  @Test
  @DisplayName("不同报价产品明细行的同料号不跨行合并")
  void doesNotAggregateAcrossQuoteItems() {
    BomCostingRow first = row("/P/A/", "A", "2", LocalDate.of(2026, 4, 24));
    BomCostingRow second = row("/P/B/", "A", "2", LocalDate.of(2026, 4, 24));
    second.setOaFormItemId(188L);

    BomCostingRowAggregation.Result result =
        BomCostingRowAggregation.aggregate(List.of(first, second));

    assertThat(result.rows()).hasSize(2);
  }

  private static BomCostingRow row(
      String path, String materialCode, String qty, LocalDate rawVersionEffectiveFrom) {
    BomCostingRow row = new BomCostingRow();
    row.setOaNo("FI-SC-020-20260327-037");
    row.setOaFormItemId(187L);
    row.setTopProductCode("1053900000062");
    row.setMaterialCode(materialCode);
    row.setPath(path);
    row.setQtyPerParent(new BigDecimal(qty));
    row.setQtyPerTop(new BigDecimal(qty));
    row.setPeriodMonth("2026-06");
    row.setAsOfDate(LocalDate.of(2026, 6, 17));
    row.setRawVersionEffectiveFrom(rawVersionEffectiveFrom);
    row.setIsCostingRow(1);
    row.setSubtreeCostRequired(0);
    row.setManualModified(0);
    row.setLevel(3);
    return row;
  }
}
