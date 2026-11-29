package com.sanhua.marketingcost.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.formula.workbook.OriginalQuoteWeightColumns;
import java.io.ByteArrayOutputStream;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class OriginalQuoteWeightColumnsTest {
  @Test void unitsAndIdentityAreRequiredAndDuplicateColumnsAreRejected() throws Exception {
    try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
      var sheet = book.createSheet("明细");
      var headings = sheet.createRow(0);
      headings.createCell(0).setCellValue("物料代码");
      headings.createCell(1).setCellValue("供应商代码");
      headings.createCell(2).setCellValue("净重");
      headings.createCell(3).setCellValue("下料重(kg)");
      var row = sheet.createRow(1);
      row.createCell(0).setCellValue("M1");
      row.createCell(1).setCellValue("S1");
      row.createCell(2).setCellValue(85.3);
      row.createCell(3).setCellValue("0.11867");
      book.write(bytes);
      var weights = OriginalQuoteWeightColumns.index(bytes.toByteArray()).get("明细", 2, "M1", "S1");
      assertThat(weights.net()).isNull();
      assertThat(weights.blank().grams()).isEqualByComparingTo("118.67");

      headings.getCell(2).setCellValue("净重(g)");
      headings.createCell(4).setCellValue("产品净重(kg)");
      row.createCell(4).setCellValue(0.0853);
      bytes.reset();
      book.write(bytes);
      var duplicate = OriginalQuoteWeightColumns.index(bytes.toByteArray());
      assertThat(duplicate.get("明细", 2, "M1", "S1").net()).isNull();
      assertThat(duplicate.get("明细", 2, "M1", "S2").blank()).isNull();
      assertThat(duplicate.get("明细", 2, "M2", "S1").blank()).isNull();
    }
  }

  @Test void onlyVerifiedFormulaInTheWeightColumnSuppliesWeight() throws Exception {
    try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
      var sheet = book.createSheet("明细");
      var headings = sheet.createRow(0);
      headings.createCell(0).setCellValue("物料代码");
      headings.createCell(2).setCellValue("净重(g)");
      var row = sheet.createRow(1);
      row.createCell(0).setCellValue("M1");
      row.createCell(1).setCellValue(85.3);
      var weight = row.createCell(2);
      weight.setCellFormula("B2+0");
      book.getCreationHelper().createFormulaEvaluator().evaluateFormulaCell(weight);
      book.write(bytes);
      var valid = OriginalQuoteWeightColumns.index(bytes.toByteArray()).get("明细", 2, "M1", "").net();
      assertThat(valid.grams()).isEqualByComparingTo("85.3");
      assertThat(valid.reference()).isEqualTo("明细!C2");
      row.getCell(1).setCellValue(92);
      bytes.reset();
      book.write(bytes);
      assertThat(OriginalQuoteWeightColumns.index(bytes.toByteArray()).get("明细", 2, "M1", "").net()).isNull();
    }
  }
}
