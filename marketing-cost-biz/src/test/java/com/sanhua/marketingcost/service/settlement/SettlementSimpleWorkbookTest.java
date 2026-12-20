package com.sanhua.marketingcost.service.settlement;

import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayOutputStream;
import java.util.function.Consumer;
import org.apache.poi.ss.usermodel.Sheet;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class SettlementSimpleWorkbookTest {
  private final SettlementWorkbookParser parser = new SettlementWorkbookParser();

  @Test void fourFieldsSufficeForAFixedPriceAndKeepTheActualGivenPrice() throws Exception {
    var book = parser.parse(sheet(s -> {}), "固定价.xlsx");
    assertThat(book.rules()).singleElement().satisfies(rule -> {
      assertThat(rule.materialCode()).isEqualTo("0012");
      assertThat(rule.givenPrice()).isEqualByComparingTo("0.24504");
      assertThat(rule.formula().plannedPrice()).isNull();
      assertThat(rule.formula().budgetCu()).isNull();
      assertThat(rule.sources().getFirst().row()).isEqualTo(7);
    });
  }

  @Test void linkedUsesTheRowsMultiplierWithoutAnExcelFormulaAndDoesNotOverwriteGivenPrice() throws Exception {
    var book = parser.parse(sheet(this::linked), "混合.xlsx");
    assertThat(book.rules()).hasSize(2);
    var rule = book.rules().getLast();
    assertThat(rule.givenPrice()).isEqualByComparingTo("8.7763");
    assertThat(rule.formula().markupRatio()).isEqualByComparingTo("1.2");
    assertThat(rule.formula().baseSettlePrice()).isEqualByComparingTo("8.4");
    assertThat(rule.formula().taxDivisor()).isEqualByComparingTo("1.13");
    assertThat(rule.formula().version()).isEqualTo(SettlementFormula.ROUNDED_VERSION);
    assertThat(rule.weights().originalCopperG()).isEqualByComparingTo("7.8");
    assertThat(rule.weights().originalZincG()).isNull();
    assertThat(rule.remark()).isEqualTo("按原表");
  }

  @Test void rejectsAMissingWeightOrZeroMultiplierAtTheInputCell() throws Exception {
    var missing = sheet(s -> { linked(s); s.getRow(7).removeCell(s.getRow(7).getCell(7)); });
    assertThatThrownBy(() -> parser.parse(missing, "缺铜重.xlsx")).hasMessageContaining("H8").hasMessageContaining("铜重");
    var zero = sheet(s -> { linked(s); s.getRow(7).getCell(6).setCellValue(0); });
    assertThatThrownBy(() -> parser.parse(zero, "零倍率.xlsx")).hasMessageContaining("G8").hasMessageContaining("倍率");
  }

  @Test void rejectsIncompleteInputAndConflictingDuplicates() throws Exception {
    byte[] invalid = sheet(s -> s.getRow(6).getCell(0).setCellValue(""));
    assertThatThrownBy(() -> parser.parse(invalid, "缺料号.xlsx")).hasMessageContaining("A7").hasMessageContaining("料号");
    byte[] conflict = sheet(s -> row(s,8,"0012","限位环","结算固定价",3));
    assertThatThrownBy(() -> parser.parse(conflict, "冲突.xlsx")).hasMessageContaining("第 7 行冲突");
  }

  @Test void actualTemplateSeparatesExamplesAndReadsOnlyEnteredRows() throws Exception {
    byte[] bytes = SettlementSimpleWorkbook.template();
    assertThatThrownBy(() -> parser.parse(bytes, "空白.xlsx")).hasMessageContaining("没有结算价格明细");
    try (var book = new XSSFWorkbook(new java.io.ByteArrayInputStream(bytes)); var out = new ByteArrayOutputStream()) {
      assertThat(book.getNumberOfSheets()).isEqualTo(2);
      var sheet = book.getSheetAt(0);
      assertThat(sheet.getDataValidations()).hasSize(1);
      var first = sheet.getRow(6);
      first.getCell(0).setCellValue("0012");
      first.getCell(1).setCellValue("限位环");
      first.getCell(2).setCellValue("结算固定价");
      first.getCell(3).setCellValue(0.24504);
      book.write(out);
      var actual = parser.parse(out.toByteArray(), "已填.xlsx");
      assertThat(actual.rules()).singleElement().satisfies(rule -> {
        assertThat(rule.materialCode()).isEqualTo("0012");
        assertThat(rule.givenPrice()).isEqualByComparingTo("0.24504");
      });
    }
  }

  @Test void referenceDoesNotImportItselfOrTurnMaterialTextIntoFormulas() throws Exception {
    var row = new SettlementPriceRecord();
    row.setMaterialCode("0000301"); row.setMaterialName("=1+2");
    row.setPriceMonth("2026-12"); row.setPriceType(com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceType.SETTLE_FIXED);
    row.setGivenPrice(new java.math.BigDecimal("0.245040000000000000"));
    row.setPlannedPrice(new java.math.BigDecimal("1.23456789012345678"));
    var bytes = SettlementSimpleWorkbook.reference(java.util.List.of(row));
    try (var book = new XSSFWorkbook(new java.io.ByteArrayInputStream(bytes))) {
      var data = book.getSheetAt(0).getRow(6);
      assertThat(data.getCell(0).getStringCellValue()).isEqualTo("0000301");
      assertThat(data.getCell(1).getStringCellValue()).isEqualTo("=1+2");
      assertThat(data.getCell(3).getNumericCellValue()).isEqualTo(0.24504);
      assertThat(data.getCell(5).getStringCellValue()).isEqualTo("1.23456789012345678");
    }
    assertThatThrownBy(() -> parser.parse(bytes, "参考稿.xlsx")).hasMessageContaining("参考稿");
  }

  @Test void pointsToTheMissingMetalPriceAndExplainsTheOldMultiplierConflict() throws Exception {
    byte[] missing = sheet(s -> { linked(s); s.getRow(2).getCell(1).setBlank(); });
    assertThatThrownBy(() -> parser.parse(missing, "缺基价.xlsx")).hasMessageContaining("B3").hasMessageContaining("铜预算价");
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var s = book.createSheet("结算价格");
      row(s,2,"铜（元/公斤）",90,95);
      row(s,3,"锌（元/公斤）",20,22);
      row(s,4,"料号","料品名称","型号","计划价","上浮倍率","基准结算价","铜重","锌重","联动结算价","备注","价格类型","联动公式");
      row(s,5,"0012","阀体",null,10,1.2,12,20,5,12.3,null,"结算联动价");
      s.getRow(4).createCell(11).setCellFormula("ROUND(F5+(($C$2-$B$2)*G5+($C$3-$B$3)*H5)/1000/1.13*1.05,4)");
      book.write(out);
      assertThatThrownBy(() -> parser.parse(out.toByteArray(), "旧版.xlsx"))
          .hasMessageContaining("L5").hasMessageContaining("E5").hasMessageContaining("1.05").hasMessageContaining("1.2");
    }
  }

  private void linked(Sheet s) {
    row(s,3,"铜（元/公斤）",78,108.352,1.13);
    row(s,4,"锌（元/公斤）",22,25.597);
    row(s,8,"101303761","阀体","结算联动价",8.7763,"A1",7,1.2,7.8,null,"按原表");
  }

  private byte[] sheet(Consumer<Sheet> edit) throws Exception {
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var s = book.createSheet("结算价简表");
      row(s,6,"料号","料品名称","价格类型","给定价","型号","计划价","上浮倍率","铜重（克）","锌重（克）","备注");
      row(s,7,"0012","限位环","结算固定价",0.24504);
      edit.accept(s);
      book.write(out);
      return out.toByteArray();
    }
  }

  private static void row(Sheet sheet, int number, Object... values) {
    var row = sheet.createRow(number-1);
    for (int i = 0; i < values.length; i++) {
      if (values[i] instanceof Number n) row.createCell(i).setCellValue(n.doubleValue());
      else if (values[i] != null) row.createCell(i).setCellValue(values[i].toString());
    }
  }
}
