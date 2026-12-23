package com.sanhua.marketingcost.service.furnace;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.List;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class FurnaceCostsTest {
  private final Part weld = new Part("接管", "0012", "炉焊", "1");
  private final Part anneal = new Part("阀体", "φ28", "退火", "2.5");
  private final FurnaceQuotaStore.Entry rate = new FurnaceQuotaStore.Entry(
      FurnaceQuota.calculate(FurnaceQuotaTest.input("2027", "0.54", "15.61", "3")), 2, "报价员", null);

  @Test void matchesFirstTableAndAddsRoundedRowsOnly() {
    var sheet = FurnaceCosts.calculate(List.of(weld, weld, weld, weld), rate);
    assertThat(sheet.year()).isEqualTo("2027");
    assertThat(sheet.revision()).isEqualTo(2);
    assertThat(sheet.ammoniaShift()).isEqualTo("228");
    assertThat(sheet.electricityShift()).isEqualTo("328");
    assertThat(sheet.distanceCm()).isEqualTo("1380");
    assertThat(sheet.lines().getFirst()).isEqualTo(new FurnaceCostSheet.Line(weld, "25200", "0.0090", "0.0130", "0.0220", "0.0231"));
    assertThat(sheet.total()).isEqualTo("0.0924");
    assertThat(sheet.composition().rows()).hasSize(4);
    assertThat(sheet.composition().rows().getFirst()).containsEntry("paste", "").containsEntry("after","0.0231");
  }

  @Test void onlyConfirmedPricingPeriodSwitchesOrdinaryQuotations() {
    var store = org.mockito.Mockito.mock(FurnaceQuotaStore.class);
    var previous = new FurnaceQuotaStore.Entry(
        FurnaceQuota.calculate(FurnaceQuotaTest.input("2026", "0.55", "-5.13", "3")), 1, "报价员", null);
    org.mockito.Mockito.when(store.find("2026", false)).thenReturn(previous);
    org.mockito.Mockito.when(store.find("2027", false)).thenReturn(rate);
    var months = org.mockito.Mockito.mock(com.sanhua.marketingcost.mapper.QuotePricingPeriodMapper.class);
    var period = new com.sanhua.marketingcost.service.reprice.ConfirmedQuotePricingPeriod(months, null);
    var costs = new FurnaceCosts(store, period);
    org.mockito.Mockito.when(months.confirmedMonth("COMMERCIAL")).thenReturn("2026-12");
    var old = costs.preview("COMMERCIAL", List.of(weld));
    assertThat(old.total()).isEqualTo("0.0209");
    assertThatThrownBy(() -> period.requireActiveMonth("2027-01", "COMMERCIAL")).hasMessageContaining("调价确认");
    org.mockito.Mockito.when(months.confirmedMonth("COMMERCIAL")).thenReturn("2027-01");
    var next = costs.preview("COMMERCIAL", old.parts());
    assertThat(next.electricityShift()).isEqualTo("328");
    assertThat(next.total()).isEqualTo("0.0231");
    assertThat(old.electricityShift()).isEqualTo("274");
    assertThatThrownBy(() -> costs.forCost("2028-01", old.parts())).hasMessageContaining("缺少 2028 年");
  }

  @Test void fractionalBeatAndRoundingDoNotRoundCapacityBeforeDividing() {
    var sheet = FurnaceCosts.calculate(List.of(anneal, new Part("甲", "A", "退火", "1.111")), rate);
    assertThat(sheet.lines().getFirst().output()).isEqualTo("10080");
    assertThat(sheet.lines().getFirst().after()).isEqualTo("0.0579");
    assertThat(sheet.lines().getLast().output()).contains(".");
    assertThat(sheet.total()).isEqualTo("0.0837");
  }

  @Test void rejectsBlankInvalidAndNonPositiveFields() {
    for (String seconds : List.of("0", "", "-2", "0.0000001", "1s", "=1+1")) {
      assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(new Part("a", "b", "炉焊", seconds)), rate)).hasMessageContaining("节拍");
    }
    assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(new Part("a", "b", "焊接", "2")), rate)).hasMessageContaining("工序");
    assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(new Part("a", " ", "退火", "2")), rate)).hasMessageContaining("规格");
    assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(), rate)).hasMessageContaining("填写或上传");
  }

  @Test void blankFourColumnWorkbookRoundTripsAndNeverAcceptsFormulaInputs() throws Exception {
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(FurnaceCostWorkbook.template()))) {
      var sheet = book.getSheetAt(0);
      assertThat(sheet.getRow(0).getLastCellNum()).isEqualTo((short) 4);
      assertThat(sheet.getDataValidations()).hasSize(2);
      var row = sheet.createRow(1);
      row.createCell(0).setCellValue(weld.name());
      row.createCell(1).setCellValue(weld.specification());
      row.createCell(2).setCellValue(weld.process());
      row.createCell(3).setCellValue(1d);
      var bytes = new ByteArrayOutputStream();
      book.write(bytes);
      assertThat(FurnaceCostWorkbook.read(bytes.toByteArray())).containsExactly(weld);
      row.getCell(3).setCellFormula("10/2");
      bytes.reset(); book.write(bytes);
      assertThatThrownBy(() -> FurnaceCostWorkbook.read(bytes.toByteArray())).hasMessageContaining("公式");
    }
  }

  @Test void detailKeepsGroupedHeadersBlankPasteCachedFormulasAndEditableInputs() throws Exception {
    var data = FurnaceCosts.calculate(List.of(weld, anneal), rate);
    var bytes = FurnaceCostWorkbook.detail(data);
    assertThat(FurnaceCostWorkbook.read(bytes)).containsExactly(weld, anneal);
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      var sheet = book.getSheetAt(0);
      var row = sheet.getRow(4);
      assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("技术员提供");
      assertThat(sheet.getRow(1).getCell(11).getStringCellValue()).contains("炉焊材料成本");
      assertThat(sheet.getRow(2).getCell(14).getStringCellValue()).isEqualTo("报价成本");
      assertThat(row.getCell(13).getCellType()).isEqualTo(CellType.BLANK);
      assertThat(row.getCell(5).getCellFormula()).isEqualTo("69/3*60*E5/28");
      assertThat(row.getCell(8).getNumericCellValue()).isEqualTo(25200);
      assertThat(row.getCell(16).getNumericCellValue()).isEqualTo(0.0231);
      assertThat(sheet.getRow(6).getCell(16).getNumericCellValue()).isEqualTo(0.0810);
      var evaluator = book.getCreationHelper().createFormulaEvaluator();
      evaluator.evaluateAll();
      assertThat(row.getCell(5).getNumericCellValue()).isEqualTo(1380);
      assertThat(sheet.getRow(6).getCell(16).getNumericCellValue()).isEqualTo(0.0810);
      row.getCell(6).setCellValue(2.5);
      evaluator.clearAllCachedResultValues(); evaluator.evaluateAll();
      assertThat(row.getCell(8).getNumericCellValue()).isEqualTo(10080);
      assertThat(sheet.getRow(6).getCell(16).getNumericCellValue()).isEqualTo(0.1158);
    }
  }
}
