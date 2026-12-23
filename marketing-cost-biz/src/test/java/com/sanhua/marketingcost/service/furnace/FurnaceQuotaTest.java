package com.sanhua.marketingcost.service.furnace;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FurnaceQuotaTest {
  @TempDir Path dir;

  static FurnaceQuota.Input input(String year, String price, String percent, String shifts) {
    return new FurnaceQuota.Input(year, "不锈钢", "140", "75", "1577", price, percent, "195", "3.5044", shifts,
        "0001", "0002", "单班耗用按三班制核算");
  }

  @Test void divideActualDailyCostBeforeDisplayRounding() {
    var q = FurnaceQuota.calculate(input("2027", "0.54", "+15.61", "3"));
    assertThat(q.electricityDay()).isEqualTo("984.511638");
    assertThat(q.electricityShift()).isEqualTo("328.170546");
    assertThat(q.ammoniaYuan()).isEqualByComparingTo("228");
    assertThat(q.electricityYuan()).isEqualByComparingTo("328");
    assertThat(q.ammoniaDay()).isEqualTo("683.358");
    assertThat(q.ammoniaShift()).isEqualTo("227.786");
    assertThat(q.input().adjustmentPercent()).isEqualTo("15.61");
    var prior = FurnaceQuota.calculate(input("2026", "0.55", "-5.13", "3"));
    assertThat(prior.electricityDay()).isEqualTo("822.854945");
    assertThat(prior.electricityShift()).isEqualTo("274.284981666667");
    assertThat(prior.electricityYuan()).isEqualByComparingTo("274");
    assertThat(prior.ammoniaShift()).isEqualTo(q.ammoniaShift());
  }

  @Test void zeroIsNotMissingAndFormattingCannotChangeQuota() {
    var value = FurnaceQuota.calculate(input("2028", "0.5000000", "0", "2"));
    assertThat(value.electricityShift()).isEqualTo("394.25");
    assertThat(value).isEqualTo(FurnaceQuota.calculate(input("2028", "0.5", "0.00", "2")));
    assertThat(FurnaceQuota.calculate(input("2028", "0", "0", "2")).electricityShift()).isEqualTo("0");
  }

  @Test void rejectInvalidYearsShiftsPricesAndPercentages() {
    for (var bad : new FurnaceQuota.Input[] {input("26", "1", "0", "3"), input("2027", "1", "0", "0"),
        input("2027", "1", "0", "2.5"), input("2027", "", "0", "3"), input("2027", "-1", "0", "3"),
        input("2027", "0.1234567", "0", "3"), input("2027", "1", "-101", "3"), input("2027", "1", null, "3")}) {
      assertThatIllegalArgumentException().isThrownBy(() -> FurnaceQuota.calculate(bad));
    }
  }

  @Test void templateRoundTripAndDuplicateYears() throws IOException {
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(FurnaceQuotaWorkbook.template()))) {
      var sheet = book.getSheetAt(0);
      var values = new String[]{"2027", "不锈钢", "140", "75", "1577", "0.54", "15.61%", "195",
          "3.5044", "3", "0001", "0002", "单班耗用按三班制核算"};
      for (int n : new int[]{1, 3}) {
        var row = sheet.createRow(n);
        for (int i = 0; i < values.length; i++) row.createCell(i).setCellValue(values[i]);
        row.getCell(0).setCellValue(2027);
        if (n == 1) assertThat(parse(book).lines().getFirst().quota())
            .isEqualTo(FurnaceQuota.calculate(input("2027", "0.54", "15.61", "3")));
        else assertThatIllegalArgumentException().isThrownBy(() -> parse(book)).withMessageContaining("第 2 行和第 4 行");
      }
    }
  }

  @Test void locateNamedSheetAndReadYearFromTitleEvenWhenFormulaCachesAreEmpty() throws IOException {
    try (var book = new XSSFWorkbook()) {
      book.createSheet("汇总").createRow(0).createCell(0).setCellValue("2027年");
      var sheet = book.createSheet("炉焊日耗定额");
      for (int row : new int[]{4, 17}) {
        boolean current = row == 4;
        sheet.createRow(row - 4).createCell(0).setCellValue("商用四通阀事业部" + (current ? 2027 : 2026) + "年炉焊液氨、电费单班耗用定额");
        var h = sheet.createRow(row - 2);
        h.createCell(1).setCellValue("隧道炉功率"); h.createCell(2).setCellValue("氨分解炉功率");
        h.createCell(3).setCellValue("日耗用电"); h.createCell(5).setCellValue("液氨日用量");
        h.createCell(7).setCellValue("日电费单班耗用"); h.createCell(8).setCellValue("液氨单班日耗用");
        var r = sheet.createRow(row - 1);
        r.createCell(0).setCellValue("不锈钢"); r.createCell(1).setCellValue(140);
        r.createCell(2).setCellValue(75); r.createCell(3).setCellValue(1577); r.createCell(5).setCellValue(195);
        r.createCell(4).setCellFormula(current ? "D4*0.54*(1+15.61%)" : "D17*0.55*(1-5.13%)");
        r.createCell(6).setCellFormula("F" + row + "*3.5044");
        r.createCell(7).setCellFormula("E" + row + "/3"); r.createCell(8).setCellFormula("G" + row + "/3");
      }
      var rows = parse(book).lines();
      assertThat(rows).extracting(line -> line.quota().electricityShift()).containsExactly("328.170546", "274.284981666667");
      sheet.getRow(16).getCell(8).setCellFormula("G4/3");
      assertThatIllegalArgumentException().isThrownBy(() -> parse(book)).withMessageContaining("I17");
    }
  }

  private FurnaceQuotaWorkbook.Upload parse(XSSFWorkbook workbook) throws IOException {
    var path = dir.resolve("测试.xlsx");
    try (var output = Files.newOutputStream(path)) { workbook.write(output); }
    return FurnaceQuotaWorkbook.parse(path, "测试.xlsx");
  }
}
