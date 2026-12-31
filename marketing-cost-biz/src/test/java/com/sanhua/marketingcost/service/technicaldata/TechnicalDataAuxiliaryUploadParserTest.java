package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import java.io.ByteArrayOutputStream;
import org.apache.poi.ss.usermodel.Workbook;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.Test;

class TechnicalDataAuxiliaryUploadParserTest {
  private final TechnicalDataAuxiliaryUploadParser parser = new TechnicalDataAuxiliaryUploadParser();

  @Test void markedDownloadKeepsOriginalInputsAndFormulas() throws Exception {
    var data = TechnicalWorkbookRequiredHeaders.auxiliaryTemplate();
    try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(data))) {
      var header = book.getSheetAt(0).getRow(2);
      for (int column : new int[]{2, 5, 9}) {
        var label = header.getCell(column).getRichStringCellValue();
        assertThat(label.getString()).endsWith(" *");
        assertThat(label.getFontAtIndex(label.length() - 1).getColor())
            .isEqualTo(org.apache.poi.ss.usermodel.IndexedColors.RED.getIndex());
      }
    }
    var parsed = parser.parse("带必填标识.xlsx", data);
    assertThat(parsed.issues()).isEmpty();
    assertThat(parsed.items()).hasSize(3);
  }

  @Test void actualTemplateEvaluatesAllocationAndKeepsCategorySeparateFromOptionalSubject() throws Exception {
    try (var input = getClass().getResourceAsStream("/templates/technical-data/auxiliary.xlsx")) {
      assertThat(input).isNotNull();
      var parsed = parser.parse("辅料模板.xlsx", input.readAllBytes());
      assertThat(parsed.issues()).isEmpty(); assertThat(parsed.items()).hasSize(3);
      assertThat(parsed.items()).extracting(row -> row.materialNo()).containsExactly("311034325", "337120955", "311020150");
      assertThat(parsed.fileSha256()).matches("[a-f0-9]{64}");
      assertThat(parsed.items()).allSatisfy(row -> assertThat(row.secondarySubjectName()).isNull());
      assertThat(parsed.items().get(0).category()).isEqualTo("清洗类");
      assertThat(parsed.items().get(0).amountPerProduct()).isEqualByComparingTo("0.08157002");
      assertThat(parsed.items().get(1).amountPerProduct()).isEqualByComparingTo("0.25");
      assertThat(parsed.items().get(2).amountPerProduct()).isEqualByComparingTo("0.00673167");
      assertThat(parsed.items().get(0).sheetRow()).isEqualTo(4);
    }
  }

  @Test void badFormulaHalfFilledRowAndDuplicateSequenceAreLocatedWithoutPretendingImportSucceeded() throws Exception {
    try (var workbook = template()) {
      var sheet = workbook.getSheetAt(0);
      sheet.getRow(3).getCell(9).setCellFormula("G4/0");
      sheet.getRow(5).getCell(2).setCellValue(2);
      sheet.getRow(6).createCell(6).setCellValue(15);
      var parsed = parser.parse("辅料.xlsx", bytes(workbook));
      assertThat(parsed.issues()).hasSize(3).extracting(row -> row.row()).containsExactly(4, 6, 7);
      assertThat(parsed.issues()).allSatisfy(row -> assertThat(row.sheetName()).isEqualTo("辅料一览表"));
      assertThat(parsed.issues().get(0).message()).contains("分摊费用", "Excel 错误");
      assertThat(parsed.issues().get(1).message()).contains("序号");
      assertThat(parsed.issues().get(2).message()).contains("辅料名称");
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void allocationWithoutNameCannotDisappearAmongValidRowsAndCanBeCorrected(boolean formula) throws Exception {
    try (var workbook = WorkbookFactory.create(new java.io.ByteArrayInputStream(TechnicalWorkbookRequiredHeaders.auxiliaryTemplate()))) {
      var sheet = workbook.getSheetAt(0);
      var row = sheet.createRow(3);
      row.createCell(2).setCellValue(1);
      if (formula) row.createCell(9).setCellFormula("27/100");
      else row.createCell(9).setCellValue(0.27);
      var partial = parser.parse("辅料.xlsx", bytes(workbook));
      assertThat(partial.items()).hasSize(2);
      assertThat(partial.issues()).singleElement().satisfies(issue -> {
        assertThat(issue.sheetName()).isEqualTo("辅料一览表");
        assertThat(issue.row()).isEqualTo(4);
        assertThat(issue.message()).contains("辅料名称");
      });
      row.createCell(5).setCellValue("防锈液");
      var corrected = parser.parse("辅料.xlsx", bytes(workbook));
      assertThat(corrected.issues()).isEmpty();
      assertThat(corrected.items()).hasSize(3);
      assertThat(corrected.items().getFirst().amountPerProduct()).isEqualByComparingTo("0.27");
    }
  }

  @Test void zeroAllocationNeedsANameButEmptyFormulasAndPastedTotalsAreNotDetails() throws Exception {
    try (var workbook = template()) {
      var sheet = workbook.getSheetAt(0);
      var row = sheet.createRow(3);
      row.createCell(9).setCellValue(0);
      // 只清空样例值，保留 J5 定义的共享公式及后续预留行。
      for (int index : new int[]{4, 5}) {
        for (var cell : sheet.getRow(index)) {
          if (cell.getCellType() != org.apache.poi.ss.usermodel.CellType.FORMULA) cell.setBlank();
        }
      }
      sheet.getRow(6).createCell(2).setCellValue(4);
      sheet.getRow(18).createCell(9).setCellValue(0);
      var parsed = parser.parse("辅料.xlsx", bytes(workbook));
      assertThat(parsed.items()).isEmpty();
      assertThat(parsed.issues()).singleElement().satisfies(issue -> {
        assertThat(issue.row()).isEqualTo(4);
        assertThat(issue.message()).contains("辅料名称");
      });
      row.createCell(2).setCellValue(1);
      row.createCell(5).setCellValue("零金额辅料");
      var corrected = parser.parse("辅料.xlsx", bytes(workbook));
      assertThat(corrected.issues()).isEmpty();
      assertThat(corrected.items()).singleElement().satisfies(item -> assertThat(item.amountPerProduct()).isZero());
    }
  }

  @Test void oldTemplateIsAcceptedButWrongHeadersAndWrongFileTypeAreRejected() throws Exception {
    try (var workbook = template()) {
      var sheet = workbook.getSheetAt(0); sheet.getRow(2).removeCell(sheet.getRow(2).getCell(12));
      assertThat(parser.parse("原辅料模板.xlsx", bytes(workbook)).issues()).isEmpty();
      sheet.getRow(2).getCell(9).setCellValue("单价");
      var parsed = parser.parse("错误表头.xlsx", bytes(workbook));
      assertThat(parsed.issues()).hasSize(1); assertThat(parsed.issues().getFirst().row()).isEqualTo(3);
      assertThat(parsed.items()).isEmpty();
    }
    assertThatThrownBy(() -> parser.parse("辅料.xls", new byte[]{1})).hasMessageContaining("xlsx");
  }

  @Test void categoryAndSubjectAliasesKeepTheirOwnValuesInACompletedTemplate() throws Exception {
    try (var workbook = template()) {
      var sheet = workbook.getSheetAt(0);
      var header = sheet.getRow(2);
      header.getCell(2).setCellValue("序号　＊");
      header.getCell(10).setCellValue("原归类");
      header.getCell(12).setCellValue("二级名称");
      sheet.getRow(3).createCell(12).setCellValue("油类");
      var parsed = parser.parse("已填写辅料模板.xlsx", bytes(workbook));
      assertThat(parsed.issues()).isEmpty();
      assertThat(parsed.items().getFirst().category()).isEqualTo("清洗类");
      assertThat(parsed.items().getFirst().secondarySubjectName()).isEqualTo("油类");
      assertThat(parsed.items().getFirst().amountPerProduct()).isEqualByComparingTo("0.08157002");
    }
  }

  @Test void pointsToMissingOrRepeatedCategoryWithoutUsingTheSubjectColumn() throws Exception {
    try (var workbook = template()) {
      var sheet = workbook.getSheetAt(0);
      var header = sheet.getRow(2);
      header.removeCell(header.getCell(10));
      var missing = parser.parse("缺少原归类.xlsx", bytes(workbook));
      assertThat(missing.items()).isEmpty();
      assertThat(missing.issues()).singleElement().satisfies(issue -> {
        assertThat(issue.sheetName()).isEqualTo(sheet.getSheetName());
        assertThat(issue.row()).isEqualTo(3);
        assertThat(issue.message()).contains("缺少列", "归类（原归类）");
      });
      header.createCell(10).setCellValue("归类");
      header.createCell(13).setCellValue("原归类");
      assertThat(parser.parse("重复列名.xlsx", bytes(workbook)).issues().getFirst().message())
          .contains("列名重复", "归类");
      header.removeCell(header.getCell(13));
      var duplicateSheet = workbook.cloneSheet(0);
      assertThat(parser.parse("重复工作表.xlsx", bytes(workbook)).issues().getFirst().message())
          .contains("多张辅料明细表", sheet.getSheetName(), duplicateSheet.getSheetName());
    }
  }

  @Test void materialIdentifiersIgnoreNumericDisplayFormattingAndPreserveTextLeadingZeros() throws Exception {
    try (var workbook = template()) {
      var cell = workbook.getSheetAt(0).getRow(3).getCell(4);
      cell.setCellValue("00123456");
      assertThat(parser.parse("辅料.xlsx", bytes(workbook)).items().getFirst().materialNo()).isEqualTo("00123456");
      cell.setCellValue(123.5);
      assertThat(parser.parse("辅料.xlsx", bytes(workbook)).issues().getFirst().message()).contains("数字料号须为正整数");
    }
  }

  private Workbook template() throws Exception {
    return WorkbookFactory.create(getClass().getResourceAsStream("/templates/technical-data/auxiliary.xlsx"));
  }
  private byte[] bytes(Workbook workbook) throws Exception {
    var output = new ByteArrayOutputStream(); workbook.write(output); return output.toByteArray();
  }
}
