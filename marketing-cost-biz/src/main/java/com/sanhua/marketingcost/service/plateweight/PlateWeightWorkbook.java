package com.sanhua.marketingcost.service.plateweight;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import org.apache.poi.UnsupportedFileFormatException;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFCell;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 对应四行合并表头。只读取填报列，N、Q、S、T、U 的公式缓存不作为重量来源。 */
public final class PlateWeightWorkbook {
  private static final String SHEET = "板换自制件毛重 净重核算清单";
  private static final int HEADER_ROWS = 4;
  private static final String[] HEADERS = {"序号", "大类", "加工类型", "零件料号",
      "零部件名称", "零部件型号", "原材料料号", "原材料规格",
      "L（mm）", "加工余量", "W（mm）", "t（mm）", "R（mm）", "毛体积（cm³）V=L*W*t", "一出几",
      "材料密度ρ（g/cm³）", "毛重（kg）", "产品净体积V0（cm³）", "单只产品净重（kg）",
      "废料体积（cm³）V1=V-V0", "废料净重（kg）", "备注"};
  private static final int[] INPUTS = {0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 14, 15, 17, 21};

  private PlateWeightWorkbook() {}

  public record Line(int row, PlateMakeWeight weight) {}
  public record Problem(int row, String message) {}
  public record Upload(String filename, List<Line> lines, List<Problem> errors) {}

  public static Upload parse(String filename, byte[] bytes) {
    if (filename == null || !filename.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
      throw new IllegalArgumentException("请上传 .xlsx 格式的板换自制件重量表");
    }
    String safeName = filename.replace('\\', '/');
    safeName = safeName.substring(safeName.lastIndexOf('/') + 1);
    if (safeName.length() > 255) throw new IllegalArgumentException("请缩短文件名至 255 个字符以内");
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      Sheet sheet = book.getNumberOfSheets() == 1 ? book.getSheetAt(0) : book.getSheet(SHEET);
      if (sheet == null) throw new IllegalArgumentException("找不到工作表「" + SHEET + "」");
      var formatter = new DataFormatter(Locale.CHINA);
      for (int col = 0; col < HEADERS.length; col++) {
        Row header = sheet.getRow(headerRow(col));
        if (header == null || !HEADERS[col].equals(formatter.formatCellValue(header.getCell(col)).strip())) {
          if (col == 0) throw new IllegalArgumentException("请下载新版 22 列模板，保留加工类型、零件料号两列，从第 5 行开始填写");
          throw new IllegalArgumentException("请使用板换自制件重量模板，检查 " + (char) ('A' + col)
              + " 列表头「" + HEADERS[col] + "」");
        }
      }
      var lines = new ArrayList<Line>();
      var errors = new ArrayList<Problem>();
      var firstRows = new HashMap<String, Integer>();
      for (Row row : sheet) {
        if (row.getRowNum() < HEADER_ROWS) continue;
        int number = row.getRowNum() + 1;
        try {
          var weight = read(row, formatter);
          if (weight == null) continue;
          Integer first = firstRows.putIfAbsent(weight.key(), number);
          if (first != null) {
            var input = weight.input();
            String key = input.materialNo() == null ? "零部件型号 " + input.partModel() : "原材料料号 " + input.materialNo();
            errors.add(new Problem(number, key + " 与第 " + first + " 行重复"));
          } else {
            lines.add(new Line(number, weight));
          }
        } catch (IllegalArgumentException ex) {
          errors.add(new Problem(number, ex.getMessage()));
        }
      }
      if (lines.isEmpty() && errors.isEmpty()) throw new IllegalArgumentException("请从第 5 行开始填写自制件数据");
      return new Upload(safeName, List.copyOf(lines), List.copyOf(errors));
    } catch (IOException | POIXMLException | UnsupportedFileFormatException e) {
      throw new IllegalArgumentException("无法读取工作簿，请使用未加密的 .xlsx 文件", e);
    }
  }

  private static PlateMakeWeight read(Row row, DataFormatter formatter) {
    String[] s = new String[HEADERS.length];
    boolean populated = false;
    for (int col : INPUTS) {
      Cell cell = row.getCell(col);
      if (cell == null || cell.getCellType() == CellType.BLANK) continue;
      s[col] = switch (cell.getCellType()) {
        case STRING -> cell.getStringCellValue().strip();
        case NUMERIC -> numeric(cell, col, formatter);
        case FORMULA -> {
          if (col != 0) throw new IllegalArgumentException(HEADERS[col] + "请填实际值，不要填公式");
          // 序号只留原表的实际值。公式没有缓存时留空，不能用物理行号猜测。
          String cached = ((XSSFCell) cell).getRawValue();
          if (cached == null || cached.isBlank()) yield "";
          yield switch (cell.getCachedFormulaResultType()) {
            case NUMERIC -> NumberToTextConverter.toText(cell.getNumericCellValue());
            case STRING -> cell.getStringCellValue().strip();
            default -> throw new IllegalArgumentException("请检查序号公式");
          };
        }
        default -> throw new IllegalArgumentException("请检查 " + HEADERS[col] + " 的单元格内容");
      };
      if (col != 0 && !s[col].isBlank()) populated = true;
    }
    if (!populated) return null;
    return PlateMakeWeight.calculate(new PlateMakeWeight.Input(s[0], s[1], s[2], s[3], s[4],
        s[5], s[6], s[7], s[8], s[9], s[10], s[11], s[12], s[14], s[15], s[17], s[21]));
  }

  private static String numeric(Cell cell, int col, DataFormatter formatter) {
    if (DateUtil.isCellDateFormatted(cell)) throw new IllegalArgumentException(HEADERS[col] + "不能为日期");
    double value = cell.getNumericCellValue();
    if (identifier(col)) {
      if (value != Math.rint(value) || Math.abs(value) >= 1e15) {
        throw new IllegalArgumentException(HEADERS[col] + "请使用文本格式，避免 Excel 改写编号");
      }
      String display = formatter.formatCellValue(cell);
      if (display.matches("[0-9]+")) return display;
      return Long.toString((long) value);
    }
    return NumberToTextConverter.toText(value);
  }

  private static boolean identifier(int col) {
    return col == 3 || col == 5 || col == 6;
  }

  private static int headerRow(int col) {
    return col == 0 || col == HEADERS.length - 1 ? 0 : 1;
  }

  public static byte[] template() throws IOException {
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var sheet = book.createSheet(SHEET);
      for (int row = 0; row < HEADER_ROWS; row++) sheet.createRow(row).setHeightInPoints(row == 0 ? 32 : 20);
      var title = style(book, IndexedColors.DARK_TEAL, IndexedColors.WHITE);
      var field = style(book, IndexedColors.LIGHT_GREEN, IndexedColors.BLACK);
      var calculated = style(book, IndexedColors.PALE_BLUE, IndexedColors.BLACK);
      label(sheet, 0, 1, 4, "零部件名称", title);
      label(sheet, 0, 5, 5, "零部件", title);
      label(sheet, 0, 6, 7, "原材料", title);
      label(sheet, 0, 8, 16, "落料", title);
      label(sheet, 0, 17, 18, "产品", title);
      label(sheet, 0, 19, 20, "废料回收", title);
      var code = book.createCellStyle();
      code.setDataFormat(book.createDataFormat().getFormat("@"));
      int[] widths = {9, 15, 16, 21, 24, 25, 21, 32, 13, 12, 13, 12, 12, 21, 10, 16, 21, 20, 21, 21, 21, 32};
      for (int col = 0; col < HEADERS.length; col++) {
        sheet.setColumnWidth(col, widths[col] * 256);
        if (identifier(col)) sheet.setDefaultColumnStyle(col, code);
        int top = headerRow(col);
        var cell = sheet.getRow(top).createCell(col);
        cell.setCellValue(HEADERS[col]);
        cell.setCellStyle(switch (col) {
          case 13, 16, 18, 19, 20 -> calculated;
          default -> field;
        });
        sheet.addMergedRegion(new CellRangeAddress(top, HEADER_ROWS - 1, col, col));
      }
      for (int i = 0; i < 100; i++) {
        var row = sheet.createRow(HEADER_ROWS + i);
        row.createCell(0).setCellValue(i + 1);
        formula(row, 13, "COUNT(I#,K#,L#)=3", "I#*K#*L#/1000");
        formula(row, 16, "COUNT(N#,P#)=2", "N#*P#/1000");
        formula(row, 18, "COUNT(P#,R#)=2", "P#*R#/1000");
        formula(row, 19, "COUNT(N#,R#)=2", "N#-R#");
        formula(row, 20, "COUNT(P#,T#)=2", "P#*T#/1000");
      }
      sheet.createFreezePane(0, HEADER_ROWS);
      book.setForceFormulaRecalculation(true);
      book.write(out);
      return out.toByteArray();
    }
  }

  private static void formula(Row row, int col, String check, String formula) {
    row.createCell(col).setCellFormula(("IF(" + check + "," + formula + ",\"\")")
        .replace("#", Integer.toString(row.getRowNum() + 1)));
  }

  private static CellStyle style(Workbook book, IndexedColors fill, IndexedColors ink) {
    var style = book.createCellStyle();
    var font = book.createFont();
    font.setBold(true);
    font.setColor(ink.getIndex());
    style.setFont(font);
    style.setFillForegroundColor(fill.getIndex());
    style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
    style.setAlignment(HorizontalAlignment.CENTER);
    style.setVerticalAlignment(VerticalAlignment.CENTER);
    style.setWrapText(true);
    return style;
  }

  private static void label(Sheet sheet, int row, int start, int end, String text, CellStyle style) {
    var cell = sheet.getRow(row).createCell(start);
    cell.setCellValue(text);
    cell.setCellStyle(style);
    if (start != end) sheet.addMergedRegion(new CellRangeAddress(row, row, start, end));
  }
}
