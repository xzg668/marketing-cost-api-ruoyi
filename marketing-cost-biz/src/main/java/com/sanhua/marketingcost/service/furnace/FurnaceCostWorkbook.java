package com.sanhua.marketingcost.service.furnace;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 技术填写四列。下载的计算表也可重新导入，只采纳 B、C、D、G 四列。 */
public final class FurnaceCostWorkbook {
  private static final String TITLE = "炉焊费用计算表";
  private static final String[] INPUTS = {"零部名称", "规格", "工序", "节拍（S）"};
  private static final int[] SHORT_COLUMNS = {0, 1, 2, 3};
  private static final int[] FULL_COLUMNS = {1, 2, 3, 6};

  private FurnaceCostWorkbook() {}

  public static List<Part> read(byte[] bytes) {
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      if (book.getNumberOfSheets() != 1) throw new IllegalArgumentException("请上传单个工作表，使用炉焊退火填写模板");
      var sheet = book.getSheetAt(0);
      var formatter = new DataFormatter(Locale.CHINA);
      boolean full = text(sheet.getRow(0), 1, formatter).startsWith(TITLE);
      int[] columns = full ? FULL_COLUMNS : SHORT_COLUMNS;
      var head = sheet.getRow(full ? 2 : 0);
      for (int i = 0; i < columns.length; i++) {
        if (!header(INPUTS[i]).equals(header(text(head, columns[i], formatter)))) {
          throw new IllegalArgumentException("请使用炉焊退火填写模板，表头依次为零部名称、规格、工序、节拍（S）");
        }
      }
      var parts = new ArrayList<Part>();
      for (var row : sheet) {
        if (row.getRowNum() < (full ? 4 : 1)) continue;
        String name = text(row, columns[0], formatter);
        if (full && "合计".equals(name) && row.getRowNum() == sheet.getLastRowNum()) continue;
        String spec = text(row, columns[1], formatter);
        String process = text(row, columns[2], formatter);
        String seconds = text(row, columns[3], formatter);
        var beat = row.getCell(columns[3]);
        if (beat != null && beat.getCellType() == CellType.NUMERIC) {
          seconds = FurnaceQuota.plain(BigDecimal.valueOf(beat.getNumericCellValue()));
        }
        if (name.isEmpty() && spec.isEmpty() && process.isEmpty() && seconds.isEmpty()) continue;
        parts.add(FurnaceCosts.normalize(new Part(name, spec, process, seconds), row.getRowNum() + 1));
      }
      if (parts.isEmpty()) throw new IllegalArgumentException("表中没有炉焊退火明细，请在表头下方填写");
      return List.copyOf(parts);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw new IllegalArgumentException("无法读取炉焊表，请使用未加密的 .xlsx 文件", e);
    }
  }

  private static String text(Row row, int column, DataFormatter formatter) {
    var cell = row == null ? null : row.getCell(column);
    if (cell == null) return "";
    if (cell.getCellType() == CellType.FORMULA || cell.getCellType() == CellType.ERROR) {
      throw new IllegalArgumentException("第 " + (row.getRowNum() + 1) + " 行填写列请使用实际值，不能填写公式或错误值");
    }
    return formatter.formatCellValue(cell).strip();
  }

  private static String header(String s) {
    return s.replace('（', '(').replace('）', ')').replaceAll("\\s+", "").toUpperCase(Locale.ROOT);
  }

  public static byte[] template() {
    return write(null);
  }

  public static byte[] detail(FurnaceCostSheet data) {
    if (data == null) throw new IllegalArgumentException("本次辅料没有炉焊退火明细");
    return write(data);
  }

  private static byte[] write(FurnaceCostSheet data) {
    try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
      var sheet = book.createSheet(data == null ? "炉焊退火填写" : TITLE);
      sheet.setDisplayGridlines(false);
      var styles = new Styles(book);
      if (data == null) {
        var head = sheet.createRow(0);
        head.setHeightInPoints(28);
        for (int i = 0; i < INPUTS.length; i++) {
          sheet.setColumnWidth(i, (i < 2 ? 32 : 20) * 256);
          sheet.setDefaultColumnStyle(i, i == 3 ? styles.beat : styles.text);
          cell(head, i, styles.header).setCellValue(INPUTS[i]);
        }
        sheet.createFreezePane(0, 1);
        validate(sheet, 1, FurnaceCosts.MAX_LINES, 2, 3);
      } else {
        detail(sheet, styles, data);
      }
      book.write(bytes);
      return bytes.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException("炉焊表生成失败，请重试", e);
    }
  }

  private static void validate(Sheet sheet, int from, int to, int process, int beat) {
    var helper = sheet.getDataValidationHelper();
    var choices = helper.createValidation(helper.createExplicitListConstraint(new String[]{"炉焊", "退火"}),
        new CellRangeAddressList(from, to, process, process));
    choices.setShowErrorBox(true);
    choices.createErrorBox("工序", "请选择炉焊或退火");
    sheet.addValidationData(choices);
    var positive = helper.createValidation(helper.createDecimalConstraint(
        DataValidationConstraint.OperatorType.GREATER_THAN, "0", null), new CellRangeAddressList(from, to, beat, beat));
    positive.setShowErrorBox(true);
    positive.createErrorBox("节拍", "请填写大于 0 的秒数");
    sheet.addValidationData(positive);
  }

  private static void detail(Sheet sheet, Styles s, FurnaceCostSheet data) {
    int[] widths = {3, 23, 22, 12, 12, 24, 12, 13, 14, 12, 12, 12, 12, 12, 13, 12, 14};
    for (int c = 0; c < widths.length; c++) sheet.setColumnWidth(c, widths[c] * 256);
    for (int i = 0; i < 4; i++) sheet.createRow(i).setHeightInPoints(i == 0 ? 32 : 24);
    heading(sheet, 0, 0, 1, 16, s.title, TITLE + "   " + data.year() + " 年");
    heading(sheet, 1, 1, 1, 8, s.header, "技术员提供");
    String[] labels = {"零部名称", "规格", "工序", "工艺网速\n(Hz)", "每小时距离（cm）\n（28Hz：69cm/3分钟）",
        "节拍（S）", "有效工作时间\n（h）", "班产（只）"};
    for (int i = 0; i < labels.length; i++) heading(sheet, 2, 3, i + 1, i + 1, s.header, labels[i]);
    heading(sheet, 1, 3, 9, 9, s.header, "液氨\n（元/班）");
    heading(sheet, 1, 3, 10, 10, s.header, "电费\n（元/班）");
    heading(sheet, 1, 1, 11, 16, s.header, "炉焊材料成本（元/只）");
    heading(sheet, 2, 2, 11, 13, s.header, "材料费");
    heading(sheet, 2, 2, 14, 16, s.header, "报价成本");
    String[] costs = {"液氨", "电费", "青铜焊膏", "上浮前", "上浮比例", "上浮后"};
    for (int i = 0; i < costs.length; i++) cell(sheet.getRow(3), 11 + i, s.header).setCellValue(costs[i]);
    int r = 4;
    for (var line : data.lines()) {
      var row = sheet.createRow(r++);
      row.setHeightInPoints(26);
      cell(row, 1, s.text).setCellValue(line.part().name());
      cell(row, 2, s.text).setCellValue(line.part().specification());
      cell(row, 3, s.text).setCellValue(line.part().process());
      cell(row, 4, s.number).setCellValue(data.speedHz());
      formula(row, 5, s.number, "69/3*60*E" + r + "/28", data.distanceCm());
      cell(row, 6, s.beat).setCellValue(Double.parseDouble(line.part().seconds()));
      cell(row, 7, s.number).setCellValue(data.hours());
      formula(row, 8, s.number, "3600*H" + r + "/G" + r, line.output());
      cell(row, 9, s.rate).setCellValue(Double.parseDouble(data.ammoniaShift()));
      cell(row, 10, s.rate).setCellValue(Double.parseDouble(data.electricityShift()));
      formula(row, 11, s.money, "ROUND(J" + r + "/I" + r + ",4)", line.ammonia());
      formula(row, 12, s.money, "ROUND(K" + r + "/I" + r + ",4)", line.electricity());
      cell(row, 13, s.money);
      formula(row, 14, s.money, "SUM(L" + r + ":N" + r + ")", line.before());
      cell(row, 15, s.percent).setCellValue(Double.parseDouble(data.uplift()));
      formula(row, 16, s.result, "ROUND(O" + r + "*(1+P" + r + "),4)", line.after());
    }
    var sum = sheet.createRow(r);
    sum.setHeightInPoints(27);
    heading(sheet, r, r, 1, 2, s.header, "合计");
    for (int i = 3; i < 16; i++) cell(sum, i, s.header);
    formula(sum, 16, s.result, "ROUND(SUM(Q5:Q" + r + "),4)", data.total());
    validate(sheet, 4, r - 1, 3, 6);
    sheet.createFreezePane(4, 4);
    sheet.setFitToPage(true);
    sheet.getPrintSetup().setLandscape(true);
    sheet.getPrintSetup().setFitWidth((short) 1);
    sheet.getPrintSetup().setFitHeight((short) 0);
    sheet.setRepeatingRows(CellRangeAddress.valueOf("1:4"));
  }

  private static void heading(Sheet sheet, int top, int bottom, int left, int right, CellStyle style, String label) {
    for (int r = top; r <= bottom; r++) {
      for (int c = left; c <= right; c++) cell(sheet.getRow(r), c, style);
    }
    sheet.addMergedRegion(new CellRangeAddress(top, bottom, left, right));
    sheet.getRow(top).getCell(left).setCellValue(label);
  }

  private static Cell cell(Row row, int c, CellStyle style) {
    var cell = row.createCell(c);
    cell.setCellStyle(style);
    return cell;
  }

  private static void formula(Row row, int c, CellStyle style, String expression, String cached) {
    var cell = cell(row, c, style);
    cell.setCellFormula(expression);
    cell.setCellValue(Double.parseDouble(cached));
  }

  private static final class Styles {
    final CellStyle title, header, text, beat, number, rate, money, percent, result;
    Styles(Workbook book) {
      title = style(book, IndexedColors.DARK_TEAL, "General", true, 15);
      header = style(book, IndexedColors.GREY_25_PERCENT, "General", true, 10);
      text = style(book, IndexedColors.WHITE, "@", false, 11);
      beat = style(book, IndexedColors.LIGHT_YELLOW, "General", false, 11);
      number = style(book, IndexedColors.WHITE, "General", false, 11);
      rate = style(book, IndexedColors.PALE_BLUE, "0", false, 11);
      money = style(book, IndexedColors.WHITE, "0.0000", false, 11);
      percent = style(book, IndexedColors.PALE_BLUE, "0%", false, 11);
      result = style(book, IndexedColors.LIGHT_TURQUOISE, "0.0000", true, 11);
    }

    private CellStyle style(Workbook book, IndexedColors background, String format, boolean bold, int size) {
      var style = book.createCellStyle();
      var font = book.createFont();
      font.setFontName("微软雅黑");
      font.setFontHeightInPoints((short) size);
      font.setBold(bold);
      if (background == IndexedColors.DARK_TEAL) font.setColor(IndexedColors.WHITE.getIndex());
      style.setFont(font);
      style.setAlignment(HorizontalAlignment.CENTER);
      style.setVerticalAlignment(VerticalAlignment.CENTER);
      style.setFillForegroundColor(background.getIndex());
      style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
      style.setDataFormat(book.createDataFormat().getFormat(format));
      style.setWrapText(true);
      style.setBorderBottom(BorderStyle.THIN);
      style.setBorderTop(BorderStyle.THIN);
      style.setBorderLeft(BorderStyle.THIN);
      style.setBorderRight(BorderStyle.THIN);
      style.setBottomBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
      style.setRightBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
      style.setLeftBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
      style.setTopBorderColor(IndexedColors.GREY_40_PERCENT.getIndex());
      return style;
    }
  }
}
