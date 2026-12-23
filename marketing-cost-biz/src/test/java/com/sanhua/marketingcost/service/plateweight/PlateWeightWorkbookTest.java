package com.sanhua.marketingcost.service.plateweight;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.function.Consumer;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class PlateWeightWorkbookTest {

  @Test void newLayoutRecomputesAllFiveFormulaColumnsWithoutCachedResults() throws Exception {
    var upload = parse(sheet -> {
      fill(sheet.getRow(4), "AX", null);
      var other = sheet.getRow(5);
      fill(other, "BX", null);
      other.getCell(8).setCellValue(191.67);
      other.getCell(10).setCellValue(94);
      other.getCell(17).setCellValue(25.087049);
      other.getCell(18).setCellFormula("1+1");
    });
    assertThat(upload.lines()).extracting(PlateWeightWorkbook.Line::row).containsExactly(5, 6);
    assertThat(upload.errors()).isEmpty();
    var first = upload.lines().getFirst().weight();
    assertThat(first.grossVolume()).isEqualTo("263.68");
    assertThat(first.grossWeight()).isEqualTo("2.0909824");
    assertThat(first.netWeight()).isEqualTo("1.9205761367");
    assertThat(first.scrapVolume()).isEqualTo("21.48881");
    assertThat(first.scrapWeight()).isEqualTo("0.1704062633");
    var second = upload.lines().getLast().weight();
    assertThat(second.grossWeight()).isEqualTo("0.2857493028");
    assertThat(second.netWeight()).isEqualTo("0.19894029857");
    assertThat(second.scrapWeight()).isEqualTo("0.08680900423");
  }

  @Test void formulaSerialUsesOnlyItsOriginalResultAndNeverGuessesFromTheRowNumber() throws Exception {
    var file = parse(sheet -> {
      var first = sheet.getRow(5);
      var last = sheet.getRow(8);
      fill(first, "A", null);
      fill(last, "B", null);
      first.getCell(0).setCellFormula("ROW()+100");
      sheet.getWorkbook().getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(first.getCell(0));
      XSSFCell uncached = (XSSFCell) last.createCell(0);
      uncached.setCellFormula("ROW()+100");
      uncached.getCTCell().unsetV(); // POI 默认写入 0.0，主动去掉缓存才是未计算的 Excel。
    });
    assertThat(file.lines().getFirst().weight().input().sequenceNo()).isEqualTo("106");
    assertThat(file.lines().getLast().weight().input().sequenceNo()).isNull();
  }

  @Test void numericAndTextCodesPreserveLeadingZerosAndOverrideModel() throws Exception {
    var file = parse(sheet -> {
      fill(sheet.getRow(5), "A", "00123");
      fill(sheet.getRow(6), "A", "123");
      fill(sheet.getRow(7), "B", null);
      var cell = sheet.getRow(7).createCell(6);
      cell.setCellValue(123);
      var style = sheet.getWorkbook().createCellStyle();
      style.setDataFormat(sheet.getWorkbook().createDataFormat().getFormat("00000"));
      cell.setCellStyle(style);
      fill(sheet.getRow(8), "00123", null);
    });
    assertThat(file.lines()).extracting(l -> l.weight().key()).containsExactly("C:00123", "C:123", "M:00123");
    assertThat(file.errors()).hasSize(1);
    assertThat(file.errors().getFirst().row()).isEqualTo(8);
    assertThat(file.errors().getFirst().message()).contains("00123", "第 6 行");
  }

  @Test void absentCodeUsesUniqueModelAndOneOfTheTwoIdentifiersIsRequired() throws Exception {
    var file = parse(sheet -> {
      fill(sheet.getRow(5), " Ab-1 ", null);
      fill(sheet.getRow(7), "ab-1", " ");
      fill(sheet.getRow(8), null, null);
      fill(sheet.getRow(9), null, "0123");
    });
    assertThat(file.lines()).extracting(l -> l.weight().key()).containsExactly("M:AB-1", "C:0123");
    assertThat(file.errors()).extracting(PlateWeightWorkbook.Problem::row).containsExactly(8, 9);
    assertThat(file.errors().get(0).message()).contains("第 6 行");
    assertThat(file.errors().get(1).message()).contains("至少填一项");
  }

  @Test void zeroScrapIsValidAndOptionalProcessingFieldsDoNotChangeTemplateMath() throws Exception {
    var result = parse(sheet -> {
      var row = sheet.getRow(5);
      fill(row, "A", null);
      row.createCell(9).setCellValue(0.5);
      row.createCell(12).setCellValue(0);
      row.createCell(14).setCellValue(2);
      row.getCell(17).setCellValue(263.68);
      row.createCell(21).setCellValue("试验");
    }).lines().getFirst().weight();
    assertThat(result.netWeight()).isEqualTo(result.grossWeight());
    assertThat(result.scrapWeight()).isEqualTo("0");
    assertThat(result.input().allowance()).isEqualTo("0.5");
    assertThat(result.input().radius()).isEqualTo("0");
    assertThat(result.input().pieces()).isEqualTo("2");
    assertThat(result.input().remark()).isEqualTo("试验");
  }

  @Test void invalidInputReportsOriginalExcelRowsAndSpecificFields() throws Exception {
    var file = parse(sheet -> {
      for (int i = 5; i <= 12; i++) fill(sheet.getRow(i), "S" + i, null);
      sheet.getRow(5).getCell(15).setCellValue(0);
      sheet.getRow(6).getCell(17).setCellValue(264);
      sheet.getRow(7).getCell(11).setCellValue("非数字");
      sheet.getRow(8).createCell(14).setCellValue(1.5);
      sheet.getRow(9).getCell(17).setBlank();
      sheet.getRow(10).createCell(6).setCellValue(1234567890123456L);
      sheet.getRow(11).getCell(8).setCellValue(-1);
      sheet.getRow(12).getCell(10).setCellValue("1.1234567");
    });
    assertThat(file.lines()).isEmpty();
    assertThat(file.errors()).extracting(PlateWeightWorkbook.Problem::row).containsExactly(6,7,8,9,10,11,12,13);
    assertThat(file.errors().toString()).contains("密度", "毛体积", "厚度", "一出几", "净体积必填", "文本格式", "长度", "宽度");
  }

  @Test void processAndPartNumberAreDataOnlyAndNeverDecideIdentity() throws Exception {
    var upload = parse(sheet -> {
      for (int i = 4; i < 10; i++) {
        var row = sheet.getRow(i);
        fill(row, i == 9 ? null : "S-09", i == 4 || i == 5 || i == 9 ? null : i == 8 ? "M-2" : "M-1");
        row.createCell(2).setCellValue(i % 2 == 0 ? " 冲压 " : "机加工");
        row.createCell(3).setCellValue(i % 2 == 0 ? "00001" : "00002");
      }
    });
    assertThat(upload.lines()).extracting(l -> l.weight().key()).containsExactly("M:S-09", "C:M-1", "C:M-2");
    assertThat(upload.lines()).allSatisfy(line -> {
      assertThat(line.weight().input().processType()).isEqualTo("冲压");
      assertThat(line.weight().input().partNo()).isEqualTo("00001");
    });
    assertThat(upload.errors()).extracting(PlateWeightWorkbook.Problem::row).containsExactly(6, 8, 10);
    assertThat(upload.errors().get(0).message()).contains("零部件型号", "第 5 行");
    assertThat(upload.errors().get(1).message()).contains("原材料料号", "第 7 行");
    assertThat(upload.errors().get(2).message()).contains("至少填一项");
  }

  @Test void newTemplateKeepsAllThreeIdentifiersAsTextAndReferencesCurrentColumns() throws Exception {
    var file = parse(sheet -> {
      assertThat(sheet.getRow(0).getCell(0).getStringCellValue()).isEqualTo("序号");
      assertThat(sheet.getRow(1).getCell(2).getStringCellValue()).isEqualTo("加工类型");
      assertThat(sheet.getRow(1).getCell(3).getStringCellValue()).isEqualTo("零件料号");
      assertThat(sheet.getRow(1).getCell(6).getStringCellValue()).isEqualTo("原材料料号");
      assertThat(sheet.getRow(0).getCell(21).getStringCellValue()).isEqualTo("备注");
      var row = sheet.getRow(4);
      fill(row, null, null);
      var style = sheet.getWorkbook().createCellStyle();
      style.setDataFormat(sheet.getWorkbook().createDataFormat().getFormat("00000"));
      for (int col : new int[]{3, 5, 6}) {
        assertThat(sheet.getColumnStyle(col).getDataFormatString()).isEqualTo("@");
        var id = row.createCell(col);
        id.setCellStyle(style);
        id.setCellValue(col);
      }
      assertThat(row.getCell(13).getCellFormula()).contains("I5*K5*L5/1000");
      assertThat(row.getCell(16).getCellFormula()).contains("N5*P5/1000");
      assertThat(row.getCell(18).getCellFormula()).contains("P5*R5/1000");
      assertThat(row.getCell(19).getCellFormula()).contains("N5-R5");
      assertThat(row.getCell(20).getCellFormula()).contains("P5*T5/1000");
    });
    var weight = file.lines().getFirst().weight();
    assertThat(weight.input().partNo()).isEqualTo("00003");
    assertThat(weight.input().partModel()).isEqualTo("00005");
    assertThat(weight.input().materialNo()).isEqualTo("00006");
    assertThat(weight.key()).isEqualTo("C:00006");
  }

  @Test void blankTemplateBadFileAndChangedColumnDoNotImport() {
    assertThatThrownBy(() -> parse(s -> s.getRow(0).getCell(0).setCellValue("原版标题"))).hasMessageContaining("新版 22 列");
    assertThatThrownBy(() -> parse(s -> {})).hasMessageContaining("第 5 行");
    assertThatThrownBy(() -> parse(s -> s.getRow(1).getCell(15).setCellValue("单价"))).hasMessageContaining("P 列");
    assertThatThrownBy(() -> PlateWeightWorkbook.parse("a.xlsx", new byte[] {4,5,6}))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("无法读取");
  }

  private static PlateWeightWorkbook.Upload parse(Consumer<Sheet> changes) throws IOException {
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(PlateWeightWorkbook.template()));
         var bytes = new ByteArrayOutputStream()) {
      changes.accept(book.getSheetAt(0));
      book.write(bytes);
      return PlateWeightWorkbook.parse("重量清单.xlsx", bytes.toByteArray());
    }
  }

  private static void fill(Row row, String model, String code) {
    row.createCell(1).setCellValue("演示系列");
    row.createCell(4).setCellValue("端板");
    if (model != null) row.createCell(5).setCellValue(model);
    if (code != null) row.createCell(6).setCellValue(code);
    row.createCell(7).setCellValue("板材");
    row.createCell(8).setCellValue(640);
    row.createCell(10).setCellValue(206);
    row.createCell(11).setCellValue(2);
    row.createCell(15).setCellValue(7.93);
    row.createCell(17).setCellValue(242.19119);
  }
}
