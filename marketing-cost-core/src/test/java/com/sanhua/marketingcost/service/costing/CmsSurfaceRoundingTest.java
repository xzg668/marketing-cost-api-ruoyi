package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.jdbc.core.JdbcTemplate;

class CmsSurfaceRoundingTest {
  private static final String BASE = "P(×1)→BASE(×1)→GOLD(×1)→0202(自身)";
  private static final String BUY = "P(×1)→BUY(×2)→0202(自身)";
  private static final String CHILD = "P(×1)→BUY(×2)→KEEP(×1)→0202(自身)";

  @ParameterizedTest
  @CsvSource({
      "100.000000, 200.000000, 2.000000, 1.000000, 1.000000",
      "100.000040, 200.000080, 2.000001, 1.000000, 1.000001",
      "100.000050, 200.000100, 2.000001, 1.000001, 1.000000",
      "100.000060, 200.000120, 2.000001, 1.000001, 1.000000"
  })
  void twoDeductionsInOneSourceConsumeExactlyItsOriginalPrice(
      String part, String cents, String yuan, String base, String shape) {
    var row = calculate(yuan, List.of(detail(91, cents, BASE + "(" + part + ");" + BUY + "(" + part + ")")));
    assertThat(row.getUnitPrice()).isZero();
    assertThat(row.getExcludedSurfaceAmount()).isEqualByComparingTo(base);
    assertThat(row.getShapeExcludedAmount()).isEqualByComparingTo(shape);
    var saved = CmsCostCompositions.auxiliary(row);
    assertThat(saved.sourceAmount()).isEqualTo(yuan);
    assertThat(saved.excludedAmount()).isEqualTo(yuan);
    assertThat(row.getShapeExclusionRows()).singleElement().satisfies(line -> assertThat(line)
        .containsEntry("sourceId", "91").containsEntry("excludedAmountYuan", shape)
        .containsEntry("path", BUY + "(" + part + ")"));
  }

  @Test void keepsTheChildsFeeAndRoundsEachOriginalRowBeforeAdding() {
    var row = calculate("4.500002", List.of(
        detail(92, "250.000120", BASE + "(100.000060)；" + BUY + "(100.000060)；" + CHILD + "(50)"),
        detail(93, "200.000060", BUY + "(100.000030);" + BASE + "(100.000030)")));
    assertThat(row.getUnitPrice()).isEqualByComparingTo("0.500000");
    assertThat(row.getExcludedSurfaceAmount()).isEqualByComparingTo("2.000001");
    assertThat(row.getShapeExcludedAmount()).isEqualByComparingTo("2.000001");
    assertThat(row.getShapeExclusionRows()).extracting(line -> line.get("excludedAmountYuan"))
        .containsExactly("1.000000", "1.000001");
    assertThat(CmsCostCompositions.auxiliary(row).excludedAmount()).isEqualTo("4.000002");
  }

  @Test void mixedRowWithDifferentPathTotalStillUsesThePublishedAmountForAllocation() {
    var row = calculate("5.000000", List.of(
        detail(97, "500", BASE + "(100);" + BUY + "(100);" + CHILD + "(200)")));
    assertThat(row.getExcludedSurfaceAmount()).isEqualByComparingTo("1.000000");
    assertThat(row.getShapeExcludedAmount()).isEqualByComparingTo("1.250000");
    assertThat(row.getUnitPrice()).isEqualByComparingTo("2.750000");
  }

  @Test void aBaseRoundingToZeroStillContributesToItsOwnRowWithoutChangingTheSavedSchema() {
    String paths = "P(×1)→BASE(×1)→0202(自身)(0.000040);" + BUY + "(0.000040);" + CHILD + "(100)";
    var row = calculate("1.000001", List.of(detail(98, "100.000080", paths)));
    assertThat(row.getUnitPrice()).isEqualByComparingTo("1");
    assertThat(row.getShapeExcludedAmount()).isEqualByComparingTo("0.000001");
    var saved = new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(row);
    assertThat(saved.has("excludedSurfacePaths")).isFalse();
  }

  @Test void realExcessOfOneMillionthStillFails() {
    assertThatThrownBy(() -> calculate("1.999999", List.of(
        detail(94, "199.999900", BASE + "(100);" + BUY + "(100);" + CHILD + "(-0.000100)"))))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("应扣金额超过");
  }

  @Test void shapeOnlyRowRetainsItsOriginalAllocationEvenWithABaseOnAnotherRow() {
    var row = calculate("4.000001", List.of(
        detail(95, "100.000050", BASE + "(100.000050)"),
        detail(96, "300", BUY + "(40);" + CHILD + "(60)")));
    assertThat(row.getUnitPrice()).isEqualByComparingTo("1.8");
    assertThat(row.getShapeExcludedAmount()).isEqualByComparingTo("1.2");
  }

  private Map<String,Object> detail(long id, String cents, String path) {
    return Map.of("id", id, "parent_code", "P", "period", "2026-02", "subject_code", "0202",
        "cents", new BigDecimal(cents), "path", path);
  }

  private AuxCostItemDto calculate(String yuan, List<Map<String,Object>> rows) {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString(), any(Object[].class))).thenReturn(rows);
    var mapper = mock(AuxCostItemMapper.class);
    when(mapper.surfaceBom("COMMERCIAL", 1893L, "2026-12", null))
        .thenReturn(List.of(new AuxCostItemMapper.BomMaterial("BASE", "烧结基座组件")));
    var item = new AuxCostItemDto();
    item.setMaterialCode("P");
    item.setSource("CMS_EFFECTIVE");
    item.setSourcePeriod("2026-02");
    item.setSourceRowIds(rows.size() == 1 ? "1" : "1,2");
    item.setSourceTable("cms_product_subject_cost_raw");
    item.setAuxSubjectCode("0202");
    item.setUnitPrice(new BigDecimal(yuan));
    SinteredBaseSurfaceCosts.apply(List.of(item), "COMMERCIAL", mapper, new CmsCompositionReader(jdbc),
        new SinteredBaseSurfaceCosts.BomScope(1893L, "2026-12", null));
    // GOLD 已在烧结基座下剔除，只能再扣 BUY 自身，不能重复扣 GOLD 或扣 BUY 下级。
    return new CmsShapeCostAdjustment(jdbc).auxiliary(item, "COMMERCIAL",
        Map.of("BUY", BigDecimal.valueOf(2), "GOLD", BigDecimal.ONE));
  }
}
