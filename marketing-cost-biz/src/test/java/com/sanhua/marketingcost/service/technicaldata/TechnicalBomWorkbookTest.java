package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static com.sanhua.marketingcost.service.technicaldata.TechnicalBomRows.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.List;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.usermodel.XSSFRichTextString;
import org.junit.jupiter.api.Test;

class TechnicalBomWorkbookTest {
  private final TechnicalBomWorkbook workbook = new TechnicalBomWorkbook();
  private final Product sample = new Product("001000", "已有成品", "EXAMPLE", "规格");
  private Row row(int line, String level, String code, String qty) {
    return new Row(line, level, code, "子件", "", "", new BigDecimal(qty), "只", "采购件", "铜", null, "");
  }
  private byte[] filled() throws Exception {
    byte[] template = workbook.template(sample, List.of(row(2, "1", "000123", "2"), row(3, "1.10", "000456", "3")));
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(template)); var out = new ByteArrayOutputStream()) {
      var entry = book.getSheet(TechnicalBomWorkbook.ENTRY);
      var original = book.getSheet(TechnicalBomWorkbook.EXAMPLE);
      for (int index = 1; index <= 2; index++) {
        var added = entry.createRow(index);
        for (int col = 0; col < HEADERS.size(); col++) added.createCell(col, CellType.STRING).setCellValue(original.getRow(index).getCell(col).getStringCellValue());
        added.getCell(7).setCellValue("1");
        added.getCell(8).setCellValue("按图");

      }
      book.write(out); return out.toByteArray();
    }
  }
  private byte[] mutate(byte[] bytes, java.util.function.Consumer<org.apache.poi.ss.usermodel.Workbook> mutation) throws Exception {
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(bytes)); var out = new ByteArrayOutputStream()) {
      mutation.accept(book); book.write(out); return out.toByteArray();
    }
  }
  @Test void templateMatchesElectronicDrawingTable() throws Exception {
    var template = workbook.template(sample, List.of(row(2, "1", "001", "1")));
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(template))) {
      var header = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(0);
      assertThat(header.getLastCellNum()).isEqualTo((short)9);
      assertThat(java.util.stream.IntStream.range(0,9)
          .mapToObj(i -> TechnicalWorkbookRequiredHeaders.unmarked(header.getCell(i).getStringCellValue())).toList())
          .containsExactly("序号", "图号", "名称", "数量", "材料", "重要性", "风险", "单重（g）", "备注");
    }
  }
  @Test void blankEntryNeverImportsTheExample() throws Exception {
    var template = workbook.template(sample, List.of(row(2, "1", "001", "1")));
    var parsed = workbook.parse("BOM.xlsx", template);
    assertThat(parsed.rows()).isEmpty(); assertThat(parsed.issues()).isNotEmpty();
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(template))) {
      assertThat(book.getNumberOfSheets()).isEqualTo(2);
      assertThat(book.getSheet("BOM填写").getLastRowNum()).isZero();
      assertThat(book.getSheet("BOM填写").getColumnStyle(4).getDataFormatString()).isEqualTo("@");
      var header = book.getSheet("BOM填写").getRow(0);
      for (int column : new int[]{0, 1, 2, 3, 4, 7}) {
        var label = (XSSFRichTextString) header.getCell(column).getRichStringCellValue();
        assertThat(label.getString()).isEqualTo(HEADERS.get(column) + " *");
        assertThat(label.getFontOfFormattingRun(label.numFormattingRuns() - 1).getColor())
            .isEqualTo(IndexedColors.RED.getIndex());
      }
      assertThat(header.getCell(5).getStringCellValue()).isEqualTo("重要性");
      assertThat(header.getCell(6).getStringCellValue()).isEqualTo("风险");
      assertThat(header.getCell(8).getStringCellValue()).isEqualTo("备注");
      assertThat(book.getSheet(TechnicalBomWorkbook.EXAMPLE).getRow(0).getCell(8).getStringCellValue()).isEqualTo("备注");
      assertThat(header.getCell(0).getCellComment().getString().getString()).contains("备注可留空");
      assertThat(header.getCell(7).getCellComment().getString().getString()).contains("总重 5.8g");
    }
  }
  @Test void savedPartWithoutDrawingKeepsItsNameMaterialAndPosition() throws Exception {
    var file = mutate(filled(), book -> {
      var row = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2);
      row.getCell(1).setBlank();
      row.getCell(2).setCellValue("金丝");
      row.getCell(4).setCellValue("HD2-30");
    });
    var result = workbook.parse("BOM.xlsx", file, true);
    assertThat(result.issues()).isEmpty();
    var gold = result.rows().getLast();
    assertThat(gold.hierarchy()).isEqualTo("1.10");
    assertThat(gold.name()).isEqualTo("金丝");
    assertThat(gold.material()).isEqualTo("HD2-30");
    assertThat(gold.drawing().code()).isNullOrEmpty();
  }

  @Test void savedMaterialAloneIsUsableButAnEntirelyAnonymousLineHasNoPricingIdentity() throws Exception {
    var file = mutate(filled(), book -> {
      var row = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2);
      row.getCell(1).setCellValue("／");
      row.getCell(2).setBlank();
      row.getCell(4).setCellValue("HD2-30");
    });
    var result = workbook.parse("BOM.xlsx", file, true);
    assertThat(result.issues()).isEmpty();
    assertThat(result.rows().getLast().name()).isEqualTo("HD2-30");
    var empty = mutate(file, book -> book.getSheet("BOM填写").getRow(2).getCell(4).setCellValue("-"));
    assertThat(workbook.parse("空.xlsx",empty,true).issues()).singleElement()
        .satisfies(issue -> assertThat(issue.message()).contains("名称", "材料"));
  }

  @Test void acceptsMissingOrBlankNotesAndKeepsProvidedNotesEvenWithOldRequiredMarker() throws Exception {
    var file = mutate(filled(), book -> {
      var sheet = book.getSheet(TechnicalBomWorkbook.ENTRY);
      sheet.getRow(0).getCell(8).setCellValue("备注 *");
      var first = sheet.getRow(1);
      first.removeCell(first.getCell(8));
    });
    var parsed = workbook.parse("旧模板.xlsx", file);
    assertThat(parsed.issues()).isEmpty();
    assertThat(parsed.rows()).extracting(row -> row.drawing().note()).containsExactly("", "按图");

    var blank = mutate(filled(), book -> book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2).getCell(8).setCellValue("  "));
    assertThat(workbook.parse("新模板.xlsx", blank).issues()).isEmpty();
  }

  @Test void requiresSixFieldsEvenWithLegacyHeadersAndReportsEveryGap() throws Exception {
    var file = mutate(filled(), book -> {
      var sheet = book.getSheet(TechnicalBomWorkbook.ENTRY);
      for (int column = 0; column < HEADERS.size(); column++) {
        sheet.getRow(0).getCell(column).setCellValue(HEADERS.get(column));
        sheet.getRow(2).getCell(column).setCellValue(column == 5 ? "重要" : " ");
      }
    });
    assertThat(workbook.parse("旧模板.xlsx", file).issues()).extracting(Issue::field)
        .containsExactly("序号", "图号", "名称", "数量", "材料", "单重（g）");
    var legacy = mutate(filled(), book -> {
      var child = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2);
      for (int column : new int[]{4, 7, 8}) child.getCell(column).setBlank();
    });
    assertThat(workbook.parse("已存.xlsx", legacy, true).issues()).isEmpty();
    assertThat(workbook.parse("新上传.xlsx", legacy).issues()).extracting(Issue::field)
        .containsExactly("材料", "单重（g）");
  }

  @Test void parsesTotalWeightSeparatelyFromSingleWeightAndRejectsAmbiguousText() throws Exception {
    for (String input : List.of("总重 5.8g", "总重5.8", "总重：5.8 克", "总重 5.8 G")) {
      var file = mutate(filled(), book -> {
        var row = book.getSheet("BOM填写").getRow(1);
        row.getCell(3).setCellValue(6);
        row.getCell(7).setCellValue(input);
      });
      var parsed = workbook.parse("绕组.xlsx", file);
      assertThat(parsed.issues()).isEmpty();
      var row = parsed.rows().getFirst();
      assertThat(row.drawing().totalWeightG()).isEqualByComparingTo("5.8");
      assertThat(row.netWeight()).isEqualByComparingTo("0.9666666666666667");
    }
    for (String invalid : List.of("总重 5.8kg", "总重", "总重 0", "总重 -2g", "总重 5.8g x6")) {
      var file = mutate(filled(), book -> book.getSheet("BOM填写").getRow(2).getCell(7).setCellValue(invalid));
      assertThat(workbook.parse("错误.xlsx", file).issues()).singleElement().satisfies(issue -> {
        assertThat(issue.lineNo()).isEqualTo(3);
        assertThat(issue.field()).isEqualTo("单重（g）");
      });
    }
  }

  @Test void originalHeadersStillImport() throws Exception {
    var legacy = mutate(filled(), book -> {
      var header = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(0);
      for (int column = 0; column < HEADERS.size(); column++) header.getCell(column).setCellValue(HEADERS.get(column));
    });
    assertThat(workbook.parse("BOM.xlsx", legacy).issues()).isEmpty();
  }
  @Test void refusesOldUploadWithoutTouchingHistoricalDownloads() throws Exception {
    var old = mutate(filled(), book -> book.getSheet("BOM填写").getRow(0).createCell(14).setCellValue("子件净重单位"));
    assertThatThrownBy(() -> workbook.parse("BOM.xlsx", old)).hasMessageContaining("新版");
  }
  @Test void ownProductWithoutCodeAndTextHierarchyAndLeadingZeroSurviveRoundtrip() throws Exception {
    var parsed = workbook.parse("BOM.xlsx", filled());
    assertThat(parsed.issues()).isEmpty(); assertThat(parsed.product()).isNull();
    assertThat(parsed.rows()).extracting(Row::hierarchy).containsExactly("1", "1.10");
    assertThat(parsed.rows()).extracting(r -> r.drawing().code()).containsExactly("000123", "000456");
    assertThat(cumulativeQuantities(parsed.rows()).get("1.10")).isEqualByComparingTo("6");
  }
  @Test void pastedNumbersInTemplateKeepDirectQuantitiesAndFullDrawingCodes() throws Exception {
    var bytes = mutate(filled(), book -> {
      var sheet = book.getSheet(TechnicalBomWorkbook.ENTRY);
      var parent = sheet.getRow(1);
      parent.getCell(0).setCellValue(1);
      parent.getCell(0).setCellStyle(sheet.getColumnStyle(0)); // 改成文本格式后底层仍可能是数字
      parent.getCell(1).setCellValue(9990000055118L);
      var child = sheet.getRow(2);
      child.getCell(0).setCellValue(1.1);
      child.getCell(1).setCellValue(9990000055198L);
      var scientific = book.createCellStyle();
      scientific.setDataFormat(book.createDataFormat().getFormat("0.00E+00"));
      child.getCell(1).setCellStyle(scientific);
    });
    var result = workbook.parse("BOM填写模板.xlsx", bytes);
    assertThat(result.issues()).isEmpty();
    assertThat(result.rows()).extracting(Row::hierarchy).containsExactly("1", "1.1");
    assertThat(result.rows()).extracting(r -> r.drawing().code()).containsExactly("9990000055118", "9990000055198");
    assertThat(cumulativeQuantities(result.rows()).get("1.1")).isEqualByComparingTo("6");
  }
  @Test void explicitZeroPaddingKeepsTheDisplayedIdentity() throws Exception {
    var bytes = mutate(filled(), book -> {
      var child = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2);
      var hierarchy = book.createCellStyle();
      hierarchy.setDataFormat(book.createDataFormat().getFormat("0.00"));
      child.getCell(0).setCellValue(1.1);
      child.getCell(0).setCellStyle(hierarchy);
      var drawing = book.createCellStyle();
      drawing.setDataFormat(book.createDataFormat().getFormat("000000"));
      child.getCell(1).setCellValue(456);
      child.getCell(1).setCellStyle(drawing);
    });
    var result = workbook.parse("BOM.xlsx", bytes);
    assertThat(result.issues()).isEmpty();
    assertThat(result.rows().getLast().hierarchy()).isEqualTo("1.10");
    assertThat(result.rows().getLast().drawing().code()).isEqualTo("000456");
  }
  @Test void aTextTenthChildAndANumericFirstChildRemainSeparateButCollapsedNumbersConflict() throws Exception {
    var bytes = mutate(filled(), book -> {
      var extra = book.getSheet(TechnicalBomWorkbook.ENTRY).createRow(3);
      extra.createCell(0).setCellValue(1.1);
      extra.createCell(1).setCellValue("000456");
      extra.createCell(2).setCellValue("同料不同位置");
      extra.createCell(3).setCellValue(1);
      extra.createCell(4).setCellValue("铜");
      extra.createCell(7).setCellValue("1");
      extra.createCell(8).setCellValue("按图");
    });
    var valid = workbook.parse("BOM.xlsx", bytes);
    assertThat(valid.issues()).isEmpty();
    assertThat(valid.rows()).extracting(Row::hierarchy).containsExactly("1", "1.10", "1.1");
    var collapsed = mutate(bytes, book -> book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2).getCell(0).setCellValue(1.1));
    assertThat(workbook.parse("BOM.xlsx", collapsed).issues()).singleElement().satisfies(issue -> {
      assertThat(issue.lineNo()).isEqualTo(4);
      assertThat(issue.message()).contains("重复", "第3行", "1.10", "文本");
    });
  }
  @Test void invalidOrImpreciseNumericIdentifiersPointToTheAffectedCell() throws Exception {
    for (int column : new int[]{0, 1}) {
      for (double input : new double[]{0, -1, 1234567890123456d}) {
        var bytes = mutate(filled(), book -> book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2).getCell(column).setCellValue(input));
        assertThat(workbook.parse("BOM.xlsx", bytes).issues()).singleElement().satisfies(issue -> {
          assertThat(issue.lineNo()).isEqualTo(3);
          assertThat(issue.field()).isEqualTo(HEADERS.get(column));
          assertThat(issue.message()).contains("文本");
        });
      }
      for (String pattern : new String[]{"yyyy-mm-dd", "0%"}) {
        var bytes = mutate(filled(), book -> {
          var cell = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2).getCell(column);
          cell.setCellValue(45000);
          var style = book.createCellStyle();
          style.setDataFormat(book.createDataFormat().getFormat(pattern));
          cell.setCellStyle(style);
        });
        assertThat(workbook.parse("BOM.xlsx", bytes).issues()).singleElement()
            .satisfies(issue -> assertThat(issue.field()).isEqualTo(HEADERS.get(column)));
      }
    }
    var fractional = mutate(filled(), book -> book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(2).getCell(1).setCellValue(123.45));
    assertThat(workbook.parse("BOM.xlsx", fractional).issues()).singleElement()
        .satisfies(issue -> assertThat(issue.message()).contains("整数", "文本"));
  }
  @Test void missingParentAndDuplicateNodeAreSpecificButRepeatedMaterialIsAllowed() {
    var repeated = List.of(row(2, "1", "001", "2"), row(3, "2", "001", "4"), row(4, "2.10", "001", "3"));
    assertThat(validate(sample, repeated)).isEmpty();
    assertThat(cumulativeQuantities(repeated).get("2.10")).isEqualByComparingTo("12");
    assertThat(validate(sample, List.of(row(2, "1.10", "001", "1")))).anySatisfy(issue -> assertThat(issue.message()).contains("缺少直接父节点：1"));
    assertThat(validate(sample, List.of(row(2, "1", "001", "1"), row(3, "1", "002", "1")))).anySatisfy(issue -> assertThat(issue.message()).contains("重复"));
  }
  @Test void orderDoesNotChangeDirectParentMultiplicationAndGapsAreLegal() {
    var rows = List.of(row(2, "2.10.3", "001", "0.5"), row(3, "2", "002", "4"), row(4, "2.10", "003", "3"));
    assertThat(validate(sample, rows)).isEmpty();
    assertThat(cumulativeQuantities(rows).get("2.10.3")).isEqualByComparingTo("6");
  }
  @Test void exampleEditsAreIgnoredButEntryFormulasAreRejected() throws Exception {
    var modified = mutate(filled(), book -> book.getSheet("填写示例").getRow(1).getCell(3).setCellFormula("1+1"));
    assertThat(workbook.parse("BOM.xlsx", modified).issues()).isEmpty();
    modified = mutate(modified, book -> book.getSheet("BOM填写").getRow(1).getCell(3).setCellFormula("1+1"));
    assertThat(workbook.parse("BOM.xlsx", modified).issues()).anySatisfy(issue -> assertThat(issue.message()).contains("不使用公式"));
  }
  @Test void preservesNineFieldsWithoutTreatingDrawingCodeAsResolved() throws Exception {
    var bytes = mutate(filled(), book -> {
      var entry = book.getSheet("BOM填写").getRow(1);
      entry.getCell(5).setCellValue("A"); entry.getCell(6).setCellValue("低");
      entry.getCell(7).setCellValue("0.5"); entry.getCell(8).setCellValue("钢球");
    });
    var parsed = workbook.parse("BOM.xlsx", bytes);
    assertThat(parsed.issues()).isEmpty();
    var row = parsed.rows().getFirst();
    assertThat(row.materialCode()).isNull();
    assertThat(row.drawing()).isEqualTo(new Drawing("000123", new BigDecimal("2"), "A", "低", "钢球", null));
    assertThat(row.material()).isEqualTo("铜");
    assertThat(row.netWeight()).isEqualByComparingTo("0.5");
    assertThat(row.netWeightUnit()).isEqualTo("g");
  }
  @Test void invalidCellTypesIdentifyTheActualColumnForEveryInputField() throws Exception {
    for (int column = 0; column < HEADERS.size(); column++) {
      final int selected = column;
      var bytes = mutate(filled(), book -> book.getSheet("BOM填写").getRow(1).getCell(selected).setCellFormula("1+1"));
      assertThat(workbook.parse("BOM.xlsx", bytes).issues()).anySatisfy(issue -> {
        assertThat(issue.lineNo()).isEqualTo(2);
        assertThat(issue.field()).isEqualTo(HEADERS.get(selected));
      });
    }
  }
  @Test void invalidNumericTextIdentifiesQuantityOrWeightWithoutChangingOtherRows() throws Exception {
    for (int column : new int[]{3, 7}) {
      var bytes = mutate(filled(), book -> book.getSheet("BOM填写").getRow(1).getCell(column).setCellValue("不是数字"));
      var result = workbook.parse("BOM.xlsx", bytes);
      assertThat(result.issues()).anySatisfy(issue -> {
        assertThat(issue.lineNo()).isEqualTo(2);
        assertThat(issue.field()).isEqualTo(HEADERS.get(column));
      });
      assertThat(result.rows()).hasSize(1);
      assertThat(result.rows().getFirst().drawing().code()).isEqualTo("000456");
    }
  }
  @Test void absentWeightStaysAbsentAndZeroWeightIsExplicit() {
    var missing = row(2, "1", "001", "1");
    assertThat(validate(sample, List.of(missing))).isEmpty(); assertThat(missing.netWeight()).isNull();
    var zero = new Row(2, "1", "001", "子件", "", "", BigDecimal.ONE, "只", "采购件", "铜", BigDecimal.ZERO, "g");
    assertThat(validate(sample, List.of(zero))).isEmpty();
    var noUnit = new Row(2, "1", "001", "子件", "", "", BigDecimal.ONE, "只", "采购件", "铜", BigDecimal.ONE, "");
    assertThat(validate(sample, List.of(noUnit))).anySatisfy(issue -> assertThat(issue.field()).isEqualTo("子件净重单位"));
  }
}
