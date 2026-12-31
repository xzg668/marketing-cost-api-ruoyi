package com.sanhua.marketingcost.service.vacuum;

import static com.sanhua.marketingcost.service.vacuum.PlateVacuumWorkbook.*;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.Config;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumStore.Stored;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class PlateVacuumTest {
  private static final String MODEL = "S11AH-62L-04";
  private static final PlateVacuumEntry SAMPLE = new PlateVacuumEntry(7L, MODEL, true, 240);
  private static final PlateVacuumEntry FREE = new PlateVacuumEntry(8L, "无需用电产品", false, null);
  private static final Config CONFIG = new Config(2026, "2232.7", "0.55", 1, "财务", null);

  @Test void sampleUsesUnroundedIntermediatesAndOnlyOneUplift() {
    var charge = PlateVacuumCatalog.price(SAMPLE, 2026, CONFIG);
    assertThat(charge.amount()).isEqualTo(new BigDecimal("5.3724"));
    assertThat(charge.unitKwh()).isBetween(new BigDecimal("9.30291"), new BigDecimal("9.30292"));
    assertThat(charge.cost()).isBetween(new BigDecimal("5.11660"), new BigDecimal("5.11661"));
    var next = new Config(2027, "2232.7", "0.60", 1, "主管", null);
    assertThat(PlateVacuumCatalog.price(SAMPLE, 2027, next).amount()).isEqualTo(new BigDecimal("5.8608"));
    var halfway = new PlateVacuumEntry(8L, "临界", true, 1000);
    assertThat(PlateVacuumCharge.calculate(halfway, 2027, BigDecimal.ONE, BigDecimal.ONE).amount())
        .isEqualTo(new BigDecimal("0.0011"));
  }

  @Test void exemptionIsNotAMissingYearOrMissingQuantity() {
    assertThat(PlateVacuumCatalog.price(FREE, 2027, null).amount()).isZero();
    assertThatThrownBy(() -> PlateVacuumCatalog.price(SAMPLE, 2027, null))
        .isInstanceOf(PlateVacuumPower.MissingConfig.class).hasMessageContaining("2027");
    assertThatIllegalArgumentException().isThrownBy(() -> new PlateVacuumEntry(1L, MODEL, true, 0));
    assertThatIllegalArgumentException().isThrownBy(() -> new PlateVacuumEntry(1L, MODEL, true, null));
  }

  @Test void templateExplainsBothRequiredColumnsWithoutChangingTheImportOrExportLayout() throws Exception {
    try (var book = fresh()) {
      var sheet = book.getSheetAt(0);
      assertThat(sheet.getLastRowNum()).isEqualTo(2);
      assertThat(sheet.getRow(0).getCell(1).getStringCellValue()).isEqualTo("型号");
      assertThat(sheet.getRow(0).getCell(13).getStringCellValue()).isEqualTo("满炉摆放总数量N");
      assertThat(sheet.getRow(0).getCell(1).getCellComment().getString().getString()).contains("完整产品型号");
      assertThat(sheet.getRow(0).getCell(13).getCellComment().getString().getString()).contains("正整数", "无需用电");
      assertThat(sheet.getDataValidations()).hasSize(2).allSatisfy(prompt -> {
        assertThat(prompt.getPromptBoxTitle()).contains("必填");
        assertThat(prompt.getShowPromptBox()).isTrue();
        assertThat(prompt.getShowErrorBox()).isFalse();
        assertThat(prompt.getValidationConstraint().getValidationType())
            .isEqualTo(org.apache.poi.ss.usermodel.DataValidationConstraint.ValidationType.ANY);
      });
      assertThat(sheet.getDataValidations()).extracting(p -> p.getRegions().getCellRangeAddress(0).formatAsString())
          .containsExactly("B4:B1048576", "N4:N1048576");
      var row = sheet.createRow(3);
      row.createCell(1).setCellValue(MODEL);
      row.createCell(13).setCellValue("无需用电");
      var upload = parseBook(book);
      assertThat(upload.errors()).isEmpty();
      assertThat(upload.lines().getFirst().entry().required()).isFalse();
    }
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(export(List.of(), 2026, CONFIG)))) {
      assertThat(book.getSheetAt(0).getCellComments()).isEmpty();
      assertThat(book.getSheetAt(0).getDataValidations()).isEmpty();
    }
  }

  @Test void fullInputRecalculatesNWithoutTrustingStaleCacheOrPricesAndExportsExactly37Columns() throws Exception {
    Upload upload;
    try (var book = fresh()) {
      var sheet = book.getSheetAt(0);
      var row = sheet.createRow(3);
      row.createCell(0).setCellValue(10);
      row.createCell(1).setCellValue(MODEL);
      row.createCell(2).setCellValue(6);
      row.createCell(3).setCellFormula("0.165*C4+2.4+0.5");
      row.createCell(7).setCellValue(20);
      for (int i = 8; i <= 10; i++) row.createCell(i).setCellValue(4);
      row.createCell(12).setCellFormula("I4+J4+K4");
      row.createCell(13).setCellFormula("H4*M4");
      row.getCell(13).setCellValue(999);
      row.createCell(31).setCellValue("末列工艺");
      row.createCell(32).setCellValue(42);
      row.createCell(34).setCellFormula("1/0");
      row.createCell(36).setCellValue(99);
      upload = parseBook(book);
    }
    assertThat(upload.errors()).isEmpty();
    assertThat(upload.lines().getFirst().entry().quantity()).isEqualTo(240);
    var stored = new Stored(SAMPLE, 1, upload.lines().getFirst().fields());
    var bytes = export(List.of(stored, new Stored(FREE, 1, List.of())), 2026, CONFIG);
    try (var out = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      var sheet = out.getSheet("技术提供的满炉数表格");
      assertThat(sheet.getNumMergedRegions()).isEqualTo(33);
      assertThat(sheet.getRow(0).getLastCellNum()).isEqualTo((short) 37);
      assertThat(sheet.getRow(2).getCell(13).getStringCellValue()).isEqualTo("N=n0*n4");
      var row = sheet.getRow(3);
      assertThat(row.getLastCellNum()).isEqualTo((short) 37);
      assertThat(row.getCell(0).getNumericCellValue()).isEqualTo(10);
      assertThat(row.getCell(1).getStringCellValue()).isEqualTo(MODEL);
      assertThat(row.getCell(3).getNumericCellValue()).isEqualTo(3.89);
      assertThat(row.getCell(31).getStringCellValue()).isEqualTo("末列工艺");
      assertThat(row.getCell(32).getNumericCellValue()).isEqualTo(2232.7);
      assertThat(row.getCell(33).getCellFormula()).isEqualTo("AG4/N4");
      assertThat(row.getCell(35).getCellFormula()).isEqualTo("AH4*AI4");
      assertThat(row.getCell(36).getCellFormula()).isEqualTo("ROUND(AJ4*1.05,4)");
      assertThat(row.getCell(36).getNumericCellValue()).isEqualTo(5.3724);
      assertThat(out.getCreationHelper().createFormulaEvaluator().evaluate(row.getCell(36)).getNumberValue()).isEqualTo(5.3724);
      assertThat(sheet.getRow(4).getCell(13).getStringCellValue()).isEqualTo("无需用电");
    }
    var reloaded = parse("复传.xlsx", bytes);
    assertThat(reloaded.errors()).isEmpty();
    assertThat(reloaded.lines().getFirst()).isEqualTo(upload.lines().getFirst());
    assertThat(reloaded.lines().getLast().entry().required()).isFalse();
  }

  @Test void minimalRowPreservesFullModelAndIgnoresWorkbookInstructions() throws Exception {
    try (var book = fresh()) {
      var sheet = book.getSheetAt(0);
      book.createSheet("技术提供的满炉数表格 (2)");
      sheet.createRow(3).createCell(1).setCellValue("见机表展示：型号+真空炉用量，导入只有型号");
      var row = sheet.createRow(5);
      row.createCell(1).setCellValue(35);
      var style = book.createCellStyle();
      style.setDataFormat(book.createDataFormat().getFormat("00000"));
      row.getCell(1).setCellStyle(style);
      row.createCell(13).setCellValue("240");
      var result = parseBook(book);
      assertThat(result.errors()).isEmpty();
      assertThat(result.lines()).containsExactly(new Line(6, new PlateVacuumEntry(null, "00035", true, 240), List.of()));
    }
  }

  @Test void duplicatesBlankZeroAndFractionalNReportPhysicalRows() throws Exception {
    try (var book = fresh()) {
      var sheet = book.getSheetAt(0);
      for (int i = 3; i <= 7; i++) {
        var row = sheet.createRow(i);
        row.createCell(1).setCellValue(i == 4 ? " X3 " : "X" + i);
        if (i < 7) row.createCell(13).setCellValue(i == 5 ? 0 : i == 6 ? 0.5 : 200);
      }
      var upload = parseBook(book);
      assertThat(upload.errors()).extracting(Problem::row).containsExactly(5,6,7,8);
      assertThat(upload.errors().getFirst().message()).contains("第 4 行");
      sheet.getRow(0).getCell(13).setCellValue("摆放总层数");
      assertThatIllegalArgumentException().isThrownBy(() -> parseBook(book)).withMessageContaining("N 列");
    }
  }

  private XSSFWorkbook fresh() throws IOException {
    return new XSSFWorkbook(new ByteArrayInputStream(template()));
  }

  private Upload parseBook(XSSFWorkbook book) throws IOException {
    try (var bytes = new ByteArrayOutputStream()) {
      book.write(bytes);
      return parse("技术表.xlsx", bytes.toByteArray());
    }
  }
}
