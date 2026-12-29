package com.sanhua.marketingcost.service.jjb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.Row;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class JjbManufacturingLinesTest {
  @Test void eachInputShowsItsOwnFullPrecisionCostTimesAssemblyCountOnScreenAndInExcel() throws Exception {
    var view = read("110", "3660.776381", "23.84497112", "9.43481416");
    var rows = parts(view.sheet());
    assertThat(rows).extracting(Row::displayName).containsExactly("A板片组件\n【不锈钢带】", "A板片组件\n【铜箔】");
    assertThat(rows).extracting(Row::displayCode).containsExactly("ASSEMBLY\n【STEEL】", "ASSEMBLY\n【CU】");
    assertThat(rows).extracting(Row::drawingNo).containsExactly("316L", "T2");
    assertThat(rows).extracting(Row::unitPrice).containsExactly("23.844971", "9.434814");
    assertThat(rows).extracting(Row::amount).containsExactly("2622.946823", "1037.829558");
    assertThat(rows).extracting(Row::key).doesNotHaveDuplicates();
    assertThat(rows).allSatisfy(row -> {
      assertThat(row.code()).isEqualTo("ASSEMBLY");
      assertThat(row.partItemIds()).containsExactly(21L);
      assertThat(row.quantity()).isEqualTo("110");
      assertThat(row.unit()).isEqualTo("只");
      assertThat(row.manufacturing()).hasSize(1);
      // 原料展开行沿用各自底稿，不能点到整件的金额组成。
      assertThat(row.kind()).isEqualTo("EXPLANATION");
    });
    assertThat(view.parts()).singleElement().satisfies(p -> assertThat(p.getAmount()).isEqualByComparingTo("3660.776381"));
    var out = new ByteArrayOutputStream();
    new JjbExcelRenderer().write(view.sheet(), out);
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(out.toByteArray()))) {
      for (int i = 0; i < 2; i++) {
        var line = book.getSheetAt(0).getRow(6 + i);
        assertThat(line.getCell(0).getStringCellValue()).isEqualTo(rows.get(i).displayCode());
        assertThat(line.getCell(4).getNumericCellValue()).isEqualTo(110);
        assertThat(line.getCell(5).getStringCellValue()).isEqualTo("只");
        assertThat(line.getCell(6).getNumericCellValue()).isEqualTo(Double.parseDouble(rows.get(i).amount()));
      }
    }
  }

  @Test void inputAndRecoveryUseOnlyTheirOwnAdoptedPrices() throws Exception {
    var json = new ObjectMapper();
    var input = json.readTree("""
        {"rawSourcePriceRecordId":21,"scrapSourcePriceRecordId":41}
        """);
    assertThat(JjbProjection.componentPriceIds(List.of(21L, 31L, 41L, 51L), input)).containsExactly(21L, 41L);
    assertThat(JjbProjection.componentPriceIds(List.of(31L, 41L), input)).containsExactly(41L);
    assertThat(JjbProjection.componentPriceIds(List.of(21L), json.createObjectNode())).isEmpty();
  }

  @Test void incompleteOrConflictingHistoricalEvidenceKeepsTheSavedAmount() {
    for (String price : List.of("null", "2.01")) {
      var rows = parts(read("2", "6", "1", price).sheet());
      assertThat(rows).extracting(Row::amount).containsExactly("6.000000", null, null);
    }
  }

  @Test void fractionsRoundOnlyAfterMultiplicationAndReconcileToTheSavedSixDecimals() {
    var rows = parts(read("0.5", "0.333333", "0.33333312", "0.33333312").sheet());
    assertThat(rows).extracting(Row::quantity).containsExactly("0.5", "0.5");
    assertThat(rows).extracting(Row::amount).containsExactly("0.166667", "0.166666");
  }

  @Test void anExplicitZeroIsStillAValuedMaterial() {
    var rows = parts(read("26", "46.141165", "0", "1.77466019").sheet());
    assertThat(rows).extracting(Row::amount).containsExactly("0.000000", "46.141165");
  }

  private static List<Row> parts(JjbReadModel sheet) {
    return sheet.rows().stream().filter(r -> r.partItemIds().contains(21L)).toList();
  }

  private static JjbReadService.View read(String quantity, String total, String steel, String copper) {
    var v = new QuoteCostRunVersion();
    v.setId(8L); v.setStatus("SUCCESS"); v.setVersionNo("V1"); v.setPricingMonth("2026-12");
    var part = new CostRunPartItem();
    part.setId(21L); part.setPricePrepareItemId(31L); part.setPartCode("ASSEMBLY"); part.setPartName("A板片组件");
    part.setQty(new BigDecimal(quantity)); part.setAmount(new BigDecimal(total));
    part.setMaterialOrganizationCode("PLATE");
    var prepared = new PricePrepareItem();
    prepared.setId(31L); prepared.setMaterialCode("ASSEMBLY"); prepared.setResultRefType("MAKE_PART_PRICE");
    prepared.setPeriodMonth("2026-12");
    prepared.setInputSnapshotJson("""
        {"calculatorVersion":"MAKE_PART_V1","materialCode":"ASSEMBLY","rows":[
          {"childMaterialNo":"STEEL","childMaterialName":"不锈钢带","childMaterialSpec":"316L","costPrice":%s},
          {"childMaterialNo":"CU","childMaterialName":"铜箔","childMaterialSpec":"T2","costPrice":%s}]}
        """.formatted(steel, copper));
    var materials = mock(MaterialMasterRawMapper.class);
    var unit = new MaterialMasterRaw();
    unit.setOrganizationCode("PLATE"); unit.setMaterialCode("ASSEMBLY"); unit.setUnit("只");
    when(materials.selectByLatestBatchAndCodes(anyCollection(), isNull(), eq("PLATE"))).thenReturn(List.of(unit));
    var access = mock(JjbVersionAccess.class);
    when(access.read("OA", 1L, 8L)).thenReturn(new JjbVersionAccess.Owned(v, new OaForm(), new OaFormItem(), "COMMERCIAL"));
    var versions = mock(MonthlyCostVersionService.class);
    when(versions.read("COMMERCIAL", 8L)).thenReturn(new MonthlyCostVersionService.Stored(v, null, List.of(part), List.of()));
    var prices = mock(PricePrepareItemMapper.class);
    when(prices.selectBatchIds(List.of(31L))).thenReturn(List.of(prepared));
    return new JjbReadService(access, versions, new JjbProjection(new ObjectMapper()),
        mock(CostRunTraceSnapshotMapper.class), prices, new JjbMeasurementUnits(materials), materials, null)
        .read("OA", 1L, 8L);
  }
}
