package com.sanhua.marketingcost.service.vacuum;

import java.util.Locale;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.*;

/** 只采用技术原表 A 至 AK。年度由页面选择，原稿 AM 的图例不进入导入导出列。 */
final class PlateVacuumLayout {
  static final String SHEET = "技术提供的满炉数表格";
  private static final String[] HEADERS = {
      "序号","型号","板片数","单只产品毛重（含连接）（kg）","单只单品理论高度（mm）","工艺板高度（mm）",
      "工件盘高度（mm）","单层摆放数量（只）","高度方向摆放方式","","","连接层数","摆放总层数",
      "满炉摆放总数量N","满炉高度","工艺板数量","工艺板重量","端板工艺垫片数量","端板工艺垫片重量",
      "底板工艺垫片数量","底板工艺垫片重量","连接板数量n","单只连接板重量","配重块数量n","单只配重块重量",
      "工件盘重量×2","满炉重量","炉膛高度（mm）","炉膛限高高度（mm）","进炉时顶区工件盘抬升限高高度(mm)",
      "进炉时中部工件盘抬升限高高度(mm)","最终进炉时工件盘抬升限高高度（mm）",
      "整炉耗电量（度数）","单台耗电\n（度数）","电费/元","单只耗电费用（元）","上浮5%"};
  private static final String[] LAYERS = {"底层层","中间层","顶层"};
  private static final String[] LABELS = {
      "n","G0=0.165*n+2.4+0.5","H0","h","n5","n0","n1","n2","n3","n7","n4=n1+n2+n3","N=n0*n4",
      "H1=n5+n1*（H0+h）+（h+10）+n2*（H0+h）+（h+10）+n3*（H0+h）+（h+10）+3*20",
      "n6=N+n0*n7","G1=2.5","n8=N","G2=0.7","n9=N","G3=0.45","n10=n7*10","G4","n11","G5","G6",
      "G=G6+N*G0+G1*n6+n8*G2+n9*G3+n10*G4+n11*G5","H","H2","H3=（H-30）-H1","H4=100","H5=Min（H3，H4）"};
  private static final int[] WIDTHS = {
      9,35,10,13,12,10,10,10,9,9,9,10,11,13,27,11,10,11,10,11,10,11,10,10,11,11,17,9,12,11,11,11,15,15,14,15,14};

  private PlateVacuumLayout() {}

  static void verify(Sheet sheet) {
    var format = new DataFormatter(Locale.CHINA);
    if (sheet.getRow(0) == null || sheet.getRow(1) == null || sheet.getRow(2) == null) {
      throw new IllegalArgumentException("请保留模板前三行表头");
    }
    for (int col = 0; col < HEADERS.length; col++) {
      String value = format.formatCellValue(sheet.getRow(0).getCell(col));
      if (!normalize(value).equals(normalize(HEADERS[col]))) {
        throw new IllegalArgumentException("请按技术提供的满炉数表格 A～AK 列导入，检查 "
            + CellReference.convertNumToColString(col) + " 列表头 " + HEADERS[col]);
      }
    }
    for (int i = 0; i < LAYERS.length; i++) {
      if (!format.formatCellValue(sheet.getRow(1).getCell(i + 8)).strip().equals(LAYERS[i])) {
        throw new IllegalArgumentException("请保留模板第二行底层、中间层和顶层表头");
      }
    }
  }

  private static String normalize(String text) {
    return text.replaceAll("\\s+", "").replace('（', '(').replace('）', ')');
  }

  static Sheet create(XSSFWorkbook book) {
    var sheet = book.createSheet(SHEET);
    var green = header(book, 0x75BD42);
    var yellow = header(book, 0xFFFF00);
    var blue = header(book, 0x00B0F0);
    var normal = header(book, 0xFFFFFF);
    for (int r = 0; r < 3; r++) {
      var row = sheet.createRow(r);
      row.setHeightInPoints(r == 0 ? 69 : r == 1 ? 68 : 73);
      for (int c = 0; c < HEADERS.length; c++) {
        var cell = row.createCell(c);
        cell.setCellStyle(switch (c) {
          case 1, 13 -> green;
          case 32, 34 -> yellow;
          case 33, 35, 36 -> blue;
          default -> normal;
        });
      }
    }
    for (int c = 0; c < HEADERS.length; c++) {
      sheet.setColumnWidth(c, WIDTHS[c] * 256);
      if (!HEADERS[c].isEmpty()) sheet.getRow(0).getCell(c).setCellValue(HEADERS[c]);
      if (c < 2 || c >= 32) sheet.addMergedRegion(new CellRangeAddress(0, 2, c, c));
      else if (c != 27 && c != 28 && (c < 8 || c > 10)) sheet.addMergedRegion(new CellRangeAddress(0, 1, c, c));
    }
    sheet.addMergedRegion(new CellRangeAddress(0, 0, 8, 10));
    for (int i = 0; i < LAYERS.length; i++) sheet.getRow(1).getCell(i + 8).setCellValue(LAYERS[i]);
    sheet.getRow(1).getCell(27).setCellValue(1150);
    sheet.getRow(1).getCell(28).setCellValue("应＜1100");
    for (int i = 0; i < LABELS.length; i++) sheet.getRow(2).getCell(i + 2).setCellValue(LABELS[i]);
    var model = book.createCellStyle();
    model.setDataFormat(book.createDataFormat().getFormat("@"));
    sheet.setDefaultColumnStyle(1, model);
    sheet.createFreezePane(2, 3);
    return sheet;
  }

  static CellStyle style(XSSFWorkbook book, String format) {
    var style = book.createCellStyle();
    style.setBorderLeft(BorderStyle.THIN);
    style.setBorderRight(BorderStyle.THIN);
    style.setBorderTop(BorderStyle.THIN);
    style.setBorderBottom(BorderStyle.THIN);
    style.setAlignment(HorizontalAlignment.CENTER);
    style.setVerticalAlignment(VerticalAlignment.CENTER);
    style.setDataFormat(book.createDataFormat().getFormat(format));
    return style;
  }

  private static CellStyle header(XSSFWorkbook book, int color) {
    var style = (XSSFCellStyle) style(book, "General");
    var font = book.createFont();
    font.setBold(true);
    font.setFontName("宋体");
    font.setFontHeightInPoints((short) 11);
    style.setFont(font);
    style.setWrapText(true);
    style.setFillForegroundColor(new XSSFColor(new java.awt.Color(color), new DefaultIndexedColorMap()));
    style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    return style;
  }
}
