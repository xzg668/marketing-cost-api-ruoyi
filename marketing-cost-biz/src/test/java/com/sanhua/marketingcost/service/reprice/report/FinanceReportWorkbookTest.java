package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric;
import java.io.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;

class FinanceReportWorkbookTest {
  static Row sample(Category category,String code,BigDecimal price) {
    var material=new Material(code,"部品","MODEL-1",null,"只");
    var origin=new Origin(3,"OA-TEST",8,LocalDateTime.of(2026,11,9,10,38,29));
    var fact=component(category,material,List.of(new Child("301220018",null),new Child("B","B-02")),2,price,new Basis(new BigDecimal("90"),5,"F4","第一档"));
    return compare(new Selected(fact,origin),new Selected(fact,origin),"SUCCESS","SUCCESS");
  }
  @Test void writesThreeSheetsNumericMoneyAlignedChildrenAndActualBlanks() throws Exception {
    var output=new ByteArrayOutputStream();
    try(var book=new FinanceReportWorkbook("2026-11","2026-12",List.of(Metric.MATERIAL),10)) {
      book.begin(Category.FINISHED,false);
      book.begin(Category.MAKE,false);book.append(sample(Category.MAKE,"201290416",new BigDecimal("0.102142")));
      book.begin(Category.PURCHASE,true);book.append(sample(Category.PURCHASE,"P",BigDecimal.ZERO));
      book.append(sample(Category.OUTSOURCE,"201850113",new BigDecimal("2.876106")));
      book.write(output);
    }
    try(var file=new XSSFWorkbook(new ByteArrayInputStream(output.toByteArray()))) {
      assertThat(file.getNumberOfSheets()).isEqualTo(3);
      assertThat(file.getSheetAt(0).getLastRowNum()).isEqualTo(1);
      var make=file.getSheet("自制件");var row=make.getRow(2);
      assertThat(make.getCTWorksheet().getDimension().getRef()).isEqualTo("A1:U3");
      assertThat(make.getRow(0).getCell(9).getStringCellValue()).isEqualTo("2026年11月");
      assertThat(make.getRow(0).getCell(17).getStringCellValue()).contains("2026-12","2026-11");
      assertThat(row.getCell(4).getStringCellValue()).isEqualTo("301220018\nB");
      assertThat(row.getCell(5).getStringCellValue()).isEqualTo("\nB-02");
      assertThat(row.getCell(7).getLocalDateTimeCellValue()).isEqualTo(LocalDateTime.of(2026,11,9,10,38,29));
      assertThat(row.getCell(10).getNumericCellValue()).isEqualTo(0.102142);
      assertThat(row.getCell(10).getCellStyle().getDataFormatString()).isEqualTo("0.000000");
      assertThat(row.getCell(11).getCellType()).isEqualTo(CellType.BLANK);
      assertThat(row.getCell(19).getCellType()).isEqualTo(CellType.BLANK);
      var combined=file.getSheet("采购件及委外加工件");
      assertThat(combined.getRow(2).getCell(0).getStringCellValue()).isEqualTo("采购件");
      assertThat(combined.getRow(3).getCell(0).getStringCellValue()).isEqualTo("委外加工件");
      assertThat(combined.getRow(3).getCell(8).getNumericCellValue()).isEqualTo(2.876106);
      assertThat(combined.getPaneInformation().isFreezePane()).isTrue();
    }
  }
  @Test void splitsAtExcelLimitAndPreservesAbsentSideAndLargePrecision() throws Exception {
    var output=new ByteArrayOutputStream();
    try(var book=new FinanceReportWorkbook("2026-09","2026-10",List.of(),3)) {
      book.begin(Category.PURCHASE,false);
      var r=sample(Category.PURCHASE,"A",new BigDecimal("9007199254740999.100001"));
      book.append(r);
      var fact=component(Category.PURCHASE,new Material("B",null,null,null,"只"),List.of(),1,BigDecimal.ZERO,null);
      book.append(compare(null,new Selected(fact,r.comparisonSource()),"ABSENT","SUCCESS"));
      book.write(output);
    }
    try(var file=new XSSFWorkbook(new ByteArrayInputStream(output.toByteArray()))) {
      assertThat(file.getNumberOfSheets()).isEqualTo(2);
      assertThat(file.getSheetAt(0).getRow(2).getCell(7).getStringCellValue()).isEqualTo("9007199254740999.100001");
      var row=file.getSheet("采购件_2").getRow(2);
      assertThat(row.getCell(7).getCellType()).isEqualTo(CellType.BLANK);
      assertThat(row.getCell(8).getNumericCellValue()).isZero();
      assertThat(row.getCell(9).getStringCellValue()).isEqualTo("—");
    }
  }
}
