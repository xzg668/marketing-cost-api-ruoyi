package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceType;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class FurnaceCostsTest {
  private final Part weld = new Part("接管", "0012", "炉焊", "1", VALVE_STAINLESS);
  private final Part anneal = new Part("阀体", "φ28", "退火", "2.5", VALVE_STAINLESS);
  private final FurnaceQuotaStore.Entry rate = rate("2026", VALVE_STAINLESS, "228", "328");

  static FurnaceQuotaStore.Entry rate(String year, FurnaceType type, String ammonia, String power) {
    return new FurnaceQuotaStore.Entry(new FurnaceQuota(year, type, 1, ammonia, power, "5", null), 2, "核算员", null);
  }

  @Test void 同一产品的两个炉分开算价且只合计一次() {
    var parts = List.of(new Part("接管","一","炉焊","1",PART_BRASS),new Part("阀体","二","退火","2",PART_STAINLESS));
    var prices = Map.of(PART_BRASS,rate("2026",PART_BRASS,"161","211"),
        PART_STAINLESS,rate("2026",PART_STAINLESS,"161","291"));
    var sheet = FurnaceCosts.calculate(parts, prices);
    assertThat(sheet.total()).isEqualTo("0.0532");
    assertThat(sheet.composition().rows().getFirst()).containsEntry("electricityShift","211").containsEntry("after","0.0155");
    assertThat(sheet.composition().rows().getLast()).containsEntry("electricityShift","291").containsEntry("after","0.0377");
  }

  @Test void matchesFirstTableAndAddsRoundedRowsOnly() {
    var sheet = FurnaceCosts.calculate(List.of(weld, weld, weld, weld), Map.of(VALVE_STAINLESS, rate));
    assertThat(sheet.year()).isEqualTo("2026");
    assertThat(sheet.rate(weld).revision()).isEqualTo(2);
    assertThat(sheet.rate(weld).ammoniaShift()).isEqualTo("228");
    assertThat(sheet.rate(weld).electricityShift()).isEqualTo("328");
    assertThat(sheet.distanceCm()).isEqualTo("1380");
    assertThat(sheet.lines().getFirst()).isEqualTo(new FurnaceCostSheet.Line(weld, "25200", "0.0090", "0.0130", "0.0220", "0.0231"));
    assertThat(sheet.total()).isEqualTo("0.0924");
    assertThat(sheet.composition().rows()).hasSize(4);
    assertThat(sheet.composition().rows().getFirst()).containsEntry("paste", "0").containsEntry("after","0.0231");
  }

  @Test void 有节拍和炉型就能试算但缺少零件信息不能保存下载或用于正式核算() {
    var store = org.mockito.Mockito.mock(FurnaceQuotaStore.class);
    var month = YearMonth.of(2026, 1);
    org.mockito.Mockito.when(store.effective(VALVE_STAINLESS, month, false)).thenReturn(rate);
    org.mockito.Mockito.when(store.effective(VALVE_STAINLESS, month, true)).thenReturn(rate);
    var periods = org.mockito.Mockito.mock(com.sanhua.marketingcost.service.QuotePricingPeriod.class);
    org.mockito.Mockito.when(periods.currentMonth("COMMERCIAL")).thenReturn(month.toString());
    var costs = new FurnaceCosts(store, periods);
    var incomplete = List.of(new Part("", "", "", "1", VALVE_STAINLESS));
    var preview = costs.preview("COMMERCIAL", incomplete);
    assertThat(preview.total()).isEqualTo("0.0231");
    assertThat(preview.lines().getFirst().output()).isEqualTo("25200");
    var input = new FurnaceCosts.Input(preview.year(),preview.versions(),incomplete);
    assertThatThrownBy(() -> costs.resolve("COMMERCIAL", input, null, true)).hasMessageContaining("零部名称必填");
    assertThatThrownBy(() -> costs.forCost(month.toString(), incomplete)).hasMessageContaining("零部名称必填");
    assertThatThrownBy(() -> FurnaceCostWorkbook.detail(preview)).hasMessageContaining("零部名称必填");
  }

  @Test void onlyConfirmedPricingPeriodSwitchesOrdinaryQuotations() {
    var store = org.mockito.Mockito.mock(FurnaceQuotaStore.class);
    var previous = rate("2026", VALVE_STAINLESS, "228", "328");
    var nextRate = rate("2027", VALVE_STAINLESS, "228", "360");
    org.mockito.Mockito.when(store.effective(VALVE_STAINLESS, YearMonth.parse("2026-12"), false)).thenReturn(previous);
    org.mockito.Mockito.when(store.effective(VALVE_STAINLESS, YearMonth.parse("2027-01"), false)).thenReturn(nextRate);
    var months = org.mockito.Mockito.mock(com.sanhua.marketingcost.mapper.QuotePricingPeriodMapper.class);
    var period = new com.sanhua.marketingcost.service.reprice.ConfirmedQuotePricingPeriod(months, null);
    var costs = new FurnaceCosts(store, period);
    org.mockito.Mockito.when(months.confirmedMonth("COMMERCIAL")).thenReturn("2026-12");
    var old = costs.preview("COMMERCIAL", List.of(weld));
    assertThat(old.total()).isEqualTo("0.0231");
    assertThatThrownBy(() -> period.requireActiveMonth("2027-01", "COMMERCIAL")).hasMessageContaining("调价确认");
    org.mockito.Mockito.when(months.confirmedMonth("COMMERCIAL")).thenReturn("2027-01");
    var next = costs.preview("COMMERCIAL", old.parts());
    assertThat(next.rate(weld).electricityShift()).isEqualTo("360");
    assertThat(next.total()).isEqualTo("0.0245");
    assertThat(old.rate(weld).electricityShift()).isEqualTo("328");
    assertThatThrownBy(() -> costs.forCost("2028-01", old.parts())).hasMessageContaining("缺少 2028 年");
  }

  @Test void fractionalBeatAndRoundingDoNotRoundCapacityBeforeDividing() {
    var sheet = FurnaceCosts.calculate(List.of(anneal, new Part("甲", "A", "退火", "1.111", VALVE_STAINLESS)), Map.of(VALVE_STAINLESS, rate));
    assertThat(sheet.lines().getFirst().output()).isEqualTo("10080");
    assertThat(sheet.lines().getFirst().after()).isEqualTo("0.0579");
    assertThat(sheet.lines().getLast().output()).contains(".");
    assertThat(sheet.total()).isEqualTo("0.0837");
  }

  @Test void rejectsBlankInvalidAndNonPositiveFields() {
    for (String seconds : List.of("0", "", "-2", "0.0000001", "1s", "=1+1")) {
      assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(new Part("a", "b", "炉焊", seconds)), Map.of(VALVE_STAINLESS, rate))).hasMessageContaining("节拍");
    }
    assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(new Part("a", "b", "焊接", "2")), Map.of(VALVE_STAINLESS, rate))).hasMessageContaining("工序");
    assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(new Part("a", " ", "退火", "2")), Map.of(VALVE_STAINLESS, rate))).hasMessageContaining("规格");
    assertThatThrownBy(() -> FurnaceCosts.calculate(List.of(), Map.of(VALVE_STAINLESS, rate))).hasMessageContaining("填写或上传");
  }

  @Test void blankFourColumnWorkbookRoundTripsAndNeverAcceptsFormulaInputs() throws Exception {
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(FurnaceCostWorkbook.template(false)))) {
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
      assertThat(FurnaceCostWorkbook.read(bytes.toByteArray())).containsExactly(new Part("接管", "0012", "炉焊", "1"));
      row.getCell(3).setCellFormula("10/2");
      bytes.reset(); book.write(bytes);
      assertThatThrownBy(() -> FurnaceCostWorkbook.read(bytes.toByteArray())).hasMessageContaining("公式");
    }
  }

  @Test void detailKeepsGroupedHeadersZeroPasteCachedFormulasAndEditableInputs() throws Exception {
    var data = FurnaceCosts.calculate(List.of(weld, anneal), Map.of(VALVE_STAINLESS, rate));
    var bytes = FurnaceCostWorkbook.detail(data);
    assertThat(FurnaceCostWorkbook.read(bytes)).containsExactly(weld.withType(null), anneal.withType(null));
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      var sheet = book.getSheetAt(0);
      var row = sheet.getRow(4);
      assertThat(sheet.getRow(1).getCell(1).getStringCellValue()).isEqualTo("技术员提供");
      assertThat(sheet.getRow(1).getCell(11).getStringCellValue()).contains("炉焊材料成本");
      assertThat(sheet.getRow(2).getCell(14).getStringCellValue()).isEqualTo("报价成本");
      assertThat(row.getCell(13).getNumericCellValue()).isZero();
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
  @Test void 两种部品炉型明细可下载再导入且财务仅导出原表十六列() throws Exception {
    var brass = rate("2026", PART_BRASS, "161", "211");
    var steel = rate("2026", PART_STAINLESS, "161", "291");
    var data = FurnaceCosts.calculate(List.of(weld.withType(PART_BRASS), anneal.withType(PART_STAINLESS)),
        Map.of(PART_BRASS, brass, PART_STAINLESS, steel));
    assertThat(FurnaceCostWorkbook.read(FurnaceCostWorkbook.detail(data))).isEqualTo(data.parts());
    var single = FurnaceCosts.calculate(List.of(weld.withType(PART_BRASS)), Map.of(PART_BRASS, brass));
    var export = FurnaceCostWorkbook.processes("部品黄铜炉", single);
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(export))) {
      var sheet = book.getSheetAt(0);
      book.getCreationHelper().createFormulaEvaluator().evaluateAll();
      assertThat(sheet.getRow(4).getLastCellNum()).isEqualTo((short) 16);
      assertThat(sheet.getRow(4).getCell(0).getStringCellValue()).isEqualTo(weld.name());
      assertThat(sheet.getRow(4).getCell(1).getStringCellValue()).isEqualTo(weld.specification());
      assertThat(sheet.getRow(5).getCell(15).getNumericCellValue()).isEqualTo(0.0155);
    }
  }
}
