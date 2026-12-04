package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportColumns.*;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.Category;
import java.io.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;

final class FinanceReportWorkbook implements AutoCloseable {
  static final int MAX_ROWS=SpreadsheetVersion.EXCEL2007.getMaxRows();
  private final SXSSFWorkbook workbook;
  private final CellStyle header;
  private final Map<Format,CellStyle> styles=new EnumMap<>(Format.class);
  private final String baseline,comparison;
  private final List<Metric> metrics;
  private final int maxRows;
  private List<Column> columns;
  private Category category;
  private boolean combined;
  private Sheet sheet;
  private int nextRow,part;
  private String title;

  FinanceReportWorkbook(String baseline,String comparison,List<Metric> metrics,int maxRows) {
    if(maxRows<3 || maxRows>MAX_ROWS) throw new IllegalArgumentException("工作表至少需要两行表头及一行明细");
    this.baseline=baseline;
    this.comparison=comparison;
    this.metrics=List.copyOf(metrics);
    this.maxRows=maxRows;
    workbook=new SXSSFWorkbook(100);
    workbook.setCompressTempFiles(true);
    header=workbook.createCellStyle();
    var bold=workbook.createFont();
    bold.setBold(true);
    header.setFont(bold);
    header.setWrapText(true);
    header.setAlignment(HorizontalAlignment.CENTER);
    header.setVerticalAlignment(VerticalAlignment.CENTER);
    header.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex());
    header.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    var dataFormat=workbook.createDataFormat();
    for(var format:Format.values()) {
      var style=workbook.createCellStyle();
      style.setVerticalAlignment(VerticalAlignment.CENTER);
      style.setWrapText(format==Format.TEXT);
      String pattern=switch(format) {
        case MONEY -> "0.000000";
        case RATE -> "0.00%";
        case DATE -> "yyyy-mm-dd hh:mm:ss";
        case TEXT -> "@";
      };
      style.setDataFormat(dataFormat.getFormat(pattern));
      styles.put(format,style);
    }
  }

  void begin(Category category,boolean combined) {
    finishSheet();
    this.category=category;
    this.combined=combined;
    this.title=combined?"采购件及委外加工件":FinanceReportColumns.label(category);
    columns=FinanceReportColumns.forSheet(category,combined,metrics);
    part=0;
    nextSheet();
  }

  private void nextSheet() {
    part++;
    sheet=workbook.createSheet(part==1?title:title+"_"+part);
    var groups=sheet.createRow(0);
    var names=sheet.createRow(1);
    groups.setHeightInPoints(26);
    names.setHeightInPoints(32);
    for(int i=0;i<columns.size();i++) {
      var field=columns.get(i);
      var top=groups.createCell(i);top.setCellStyle(header);
      var name=names.createCell(i);name.setCellStyle(header);
      if(field.group()==Group.FIXED) {
        top.setCellValue(field.label());
        sheet.addMergedRegion(new CellRangeAddress(0,1,i,i));
      } else {
        name.setCellValue(field.label());
        if(i==0 || columns.get(i-1).group()!=field.group()) {
          top.setCellValue(switch(field.group()) {
            case BASELINE -> month(baseline);
            case COMPARISON -> month(comparison);
            case DIFFERENCE -> "差异 · "+comparison+" 减 "+baseline;
            default -> throw new IllegalStateException();
          });
          int last=i;
          while(last+1<columns.size() && columns.get(last+1).group()==field.group()) last++;
          if(last>i) sheet.addMergedRegion(new CellRangeAddress(0,0,i,last));
        }
      }
      sheet.setColumnWidth(i,field.width()*256);
    }
    sheet.createFreezePane(combined?3:2,2);
    sheet.setRepeatingRows(new CellRangeAddress(0,1,-1,-1));
    nextRow=2;
  }

  void append(FinanceReportRows.Row row) {
    if(row.category()!=category && !(combined && row.category()==Category.OUTSOURCE))
      throw new IllegalArgumentException("报表分类与工作表不符");
    if(nextRow>=maxRows) {
      finishSheet();
      nextSheet();
    }
    var line=sheet.createRow(nextRow++);
    int lines=1;
    for(int i=0;i<columns.size();i++) {
      var column=columns.get(i);
      var cell=line.createCell(i);
      cell.setCellStyle(styles.get(column.format()));
      Object value=column.read().apply(row);
      if(value instanceof BigDecimal n) {
        // Excel only retains 15 significant digits. Preserve larger values as exact decimal text.
        if(n.stripTrailingZeros().precision()<=15) cell.setCellValue(n.doubleValue());
        else {
          cell.setCellStyle(styles.get(Format.TEXT));
          cell.setCellValue(column.format()==Format.RATE?n.movePointRight(2).toPlainString()+"%":n.toPlainString());
        }
      } else if(value instanceof LocalDateTime date) cell.setCellValue(date);
      else if(value instanceof String text && !text.isEmpty()) {
        cell.setCellValue(text);
        lines=Math.max(lines,(int)text.chars().filter(c->c=='\n').count()+1);
      }
    }
    if(lines>1) line.setHeightInPoints(Math.min(409,lines*16));
  }

  private static String month(String value) {
    var m=YearMonth.parse(value);
    return m.getYear()+"年"+m.getMonthValue()+"月";
  }
  private void finishSheet() {
    if(sheet==null) return;
    // POI 4 writes SXSSF rows outside the XSSF sheet. Supply the final used range for streaming readers.
    var xml=workbook.getXSSFWorkbook().getSheet(sheet.getSheetName()).getCTWorksheet();
    var dimension=xml.isSetDimension()?xml.getDimension():xml.addNewDimension();
    dimension.setRef(new CellRangeAddress(0,nextRow-1,0,columns.size()-1).formatAsString());
  }
  void write(OutputStream out) throws IOException {
    finishSheet();
    workbook.write(out);
  }
  @Override public void close() throws IOException {
    try {workbook.close();} finally {workbook.dispose();}
  }
}
