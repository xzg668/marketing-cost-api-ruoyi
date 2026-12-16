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
      for (int column : new int[]{0, 1, 2, 3}) {
        var label = (XSSFRichTextString) header.getCell(column).getRichStringCellValue();
        assertThat(label.getString()).isEqualTo(HEADERS.get(column) + " *");
        assertThat(label.getFontOfFormattingRun(label.numFormattingRuns() - 1).getColor())
            .isEqualTo(IndexedColors.RED.getIndex());
      }
      assertThat(header.getCell(8).getStringCellValue()).isEqualTo("备注");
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
  @Test void numericHierarchyIsRejectedBeforeItCanCollapseOnePointTen() throws Exception {
    var bytes = mutate(filled(), book -> book.getSheet("BOM填写").getRow(2).getCell(0).setCellValue(1.10));
    assertThat(workbook.parse("BOM.xlsx", bytes).issues()).anySatisfy(issue -> {
      assertThat(issue.lineNo()).isEqualTo(3); assertThat(issue.message()).contains("序号须按文本");
    });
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
