package com.sanhua.marketingcost.service.furnace;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceType;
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
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 只从技术表读取原始工艺。报价产品列和计算列由服务端生成，不采纳客户端金额。 */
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
      int typeColumn = full ? 0 : 3;
      boolean types = "炉型".equals(header(text(head, typeColumn, formatter)));
      if (types && !full) columns = new int[]{0,1,2,4};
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
        FurnaceType type = types ? readType(text(row, typeColumn, formatter), row.getRowNum() + 1) : null;
        parts.add(FurnaceCosts.normalize(new Part(name, spec, process, seconds, type), row.getRowNum() + 1));
        if (parts.size() > FurnaceCosts.MAX_LINES) throw new IllegalArgumentException("炉焊明细最多 500 行");
      }
      if (parts.isEmpty()) throw new IllegalArgumentException("表中没有炉焊退火明细，请在表头下方填写");
      return List.copyOf(parts);
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (IOException | RuntimeException e) {
      throw new IllegalArgumentException("无法读取炉焊表，请使用未加密的 .xlsx 文件", e);
    }
  }

  private static FurnaceType readType(String name, int number) {
    return switch (name) {
      case "黄铜炉", "部品黄铜炉" -> FurnaceType.PART_BRASS;
      case "不锈钢炉", "部品不锈钢炉" -> FurnaceType.PART_STAINLESS;
      default -> throw new IllegalArgumentException("第 " + number + " 行炉型请选择黄铜炉或不锈钢炉");
    };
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

  public static byte[] template(boolean parts) {
    return write(parts, null, null);
  }

  public static byte[] detail(FurnaceCostSheet data) {
    if (data == null) throw new IllegalArgumentException("本次辅料没有炉焊退火明细");
    var rows = data.parts();
    for (int i = 0; i < rows.size(); i++) FurnaceCosts.normalize(rows.get(i), i + 1);
    boolean parts = data.rates() != null && !data.rates().containsKey(FurnaceType.VALVE_STAINLESS);
    return write(parts, null, data);
  }

  public static byte[] processes(String title, FurnaceCostSheet data) {
    return write(false, title, data);
  }

  private static byte[] write(boolean parts, String title, FurnaceCostSheet data) {
    try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
      var sheet = book.createSheet(data == null ? "炉焊退火填写" : TITLE);
      sheet.setDisplayGridlines(false);
      var styles = new Styles(book);
      if (data == null) template(sheet, styles, parts);
      else detail(sheet, styles, data, title, parts);
      book.write(bytes);
      return bytes.toByteArray();
    } catch (IOException e) {
      throw new IllegalStateException("炉焊表生成失败，请重试", e);
    }
  }

  private static void template(Sheet sheet, Styles styles, boolean parts) {
    var fields = parts ? new String[]{INPUTS[0], INPUTS[1], INPUTS[2], "炉型", INPUTS[3]} : INPUTS;
    var head = sheet.createRow(0);
    head.setHeightInPoints(28);
    for (int i = 0; i < fields.length; i++) {
      sheet.setColumnWidth(i, (i < 2 ? 32 : 20) * 256);
      sheet.setDefaultColumnStyle(i, i == fields.length - 1 ? styles.beat : styles.text);
      cell(head, i, styles.header).setCellValue(fields[i]);
    }
    sheet.createFreezePane(0, 1);
    validate(sheet, 1, FurnaceCosts.MAX_LINES, 2, fields.length - 1);
    if (parts) validateType(sheet, 1, FurnaceCosts.MAX_LINES, 3);
  }

  private static void validateType(Sheet sheet, int first, int last, int column) {
    var helper = sheet.getDataValidationHelper();
    var choices = helper.createValidation(helper.createExplicitListConstraint(new String[]{"黄铜炉", "不锈钢炉"}),
        new CellRangeAddressList(first, last, column, column));
    choices.setShowErrorBox(true);
    choices.createErrorBox("炉型", "请选择黄铜炉或不锈钢炉");
    sheet.addValidationData(choices);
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

  private static void detail(Sheet sheet, Styles styles, FurnaceCostSheet data, String title, boolean parts) {
    // 技术明细首列留作炉型，便于原文件再上传。财务按炉型分表，从第一列开始输出原表 16 列。
    boolean finance = title != null;
    int start = finance ? 0 : 1;
    headingRows(sheet, styles, start, finance ? title : data.year() + " 年", parts);
    int first = 4;
    int next = first;
    for (var line : data.lines()) {
      var row = sheet.createRow(next++);
      if (parts) cell(row, 0, styles.text)
          .setCellValue(line.part().furnaceType() == FurnaceType.PART_BRASS ? "黄铜炉" : "不锈钢炉");
      detailRow(row, styles, start, data, line);
    }
    var sum = sheet.createRow(next);
    sum.setHeightInPoints(27);
    heading(sheet, next, next, start, start + 1, styles.header, "合计");
    for (int c = start + 2; c < start + 15; c++) cell(sum, c, styles.header);
    String valueCol = CellReference.convertNumToColString(start + 15);
    formula(sum, start + 15, styles.result, "ROUND(SUM(" + valueCol + (first + 1) + ":" + valueCol + next + "),4)",
        data.total());
    if (!finance) {
      validate(sheet, first, next - 1, 3, 6);
      if (parts) validateType(sheet, first, next - 1, 0);
    }
    sheet.createFreezePane(start + 3, 4);
    sheet.setFitToPage(true);
    sheet.getPrintSetup().setLandscape(true);
    sheet.getPrintSetup().setFitWidth((short) 1);
    sheet.getPrintSetup().setFitHeight((short) 0);
    sheet.setRepeatingRows(CellRangeAddress.valueOf("1:4"));
  }

  private static void headingRows(Sheet sheet, Styles s, int start, String title, boolean parts) {
    int[] widths = {23, 22, 12, 12, 24, 12, 14, 14, 14, 14, 12, 12, 12, 12, 13, 14};
    if (start > 0) sheet.setColumnWidth(0, (parts ? 15 : 3) * 256);
    for (int c = 0; c < widths.length; c++) sheet.setColumnWidth(start + c, widths[c] * 256);
    for (int r = 0; r < 4; r++) sheet.createRow(r).setHeightInPoints(r == 0 ? 32 : 25);
    heading(sheet, 0, 0, start, start + 15, s.title, TITLE + "   " + title);
    if (parts) heading(sheet, 2, 3, 0, 0, s.header, "炉型");
    heading(sheet, 1, 1, start, start + 7, s.header, "技术员提供");
    String[] labels = {"零部名称", "规格", "工序", "工艺网速\n(Hz)", "每小时距离（cm）\n（28Hz：69cm/3分钟）",
        "节拍（S）", "有效工作时间\n（h）", "班产（只）"};
    for (int i = 0; i < labels.length; i++) heading(sheet, 2, 3, start + i, start + i, s.header, labels[i]);
    heading(sheet, 1, 3, start + 8, start + 8, s.header, "液氨\n（元/班）");
    heading(sheet, 1, 3, start + 9, start + 9, s.header, "电费\n（元/班）");
    heading(sheet, 1, 1, start + 10, start + 15, s.header, "炉焊材料成本（元/只）");
    heading(sheet, 2, 2, start + 10, start + 12, s.header, "材料费");
    heading(sheet, 2, 2, start + 13, start + 15, s.header, "报价成本");
    String[] costs = {"液氨", "电费", "青铜焊膏", "上浮前", "上浮比例", "上浮后"};
    for (int i = 0; i < costs.length; i++) cell(sheet.getRow(3), start + 10 + i, s.header).setCellValue(costs[i]);
  }

  private static void detailRow(Row row, Styles s, int start, FurnaceCostSheet data, FurnaceCostSheet.Line line) {
    var rate = data.rate(line.part());
    int r = row.getRowNum() + 1;
    java.util.function.IntFunction<String> ref = offset -> CellReference.convertNumToColString(start + offset) + r;
    row.setHeightInPoints(26);
    cell(row, start, s.text).setCellValue(line.part().name());
    cell(row, start + 1, s.text).setCellValue(line.part().specification());
    cell(row, start + 2, s.text).setCellValue(line.part().process());
    cell(row, start + 3, s.number).setCellValue(data.speedHz());
    formula(row, start + 4, s.number, "69/3*60*" + ref.apply(3) + "/28", data.distanceCm());
    cell(row, start + 5, s.beat).setCellValue(Double.parseDouble(line.part().seconds()));
    cell(row, start + 6, s.number).setCellValue(data.hours());
    formula(row, start + 7, s.number, "3600*" + ref.apply(6) + "/" + ref.apply(5), line.output());
    cell(row, start + 8, s.rate).setCellValue(Double.parseDouble(rate.ammoniaShift()));
    cell(row, start + 9, s.rate).setCellValue(Double.parseDouble(rate.electricityShift()));
    formula(row, start + 10, s.money, "ROUND(" + ref.apply(8) + "/" + ref.apply(7) + ",4)", line.ammonia());
    formula(row, start + 11, s.money, "ROUND(" + ref.apply(9) + "/" + ref.apply(7) + ",4)", line.electricity());
    cell(row, start + 12, s.money).setCellValue(0);
    formula(row, start + 13, s.money, "SUM(" + ref.apply(10) + ":" + ref.apply(12) + ")", line.before());
    cell(row, start + 14, s.percent).setCellValue(Double.parseDouble(rate.uplift()));
    formula(row, start + 15, s.result, "ROUND(" + ref.apply(13) + "*(1+" + ref.apply(14) + "),4)", line.after());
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
      rate = style(book, IndexedColors.PALE_BLUE, "General", false, 11);
      money = style(book, IndexedColors.WHITE, "0.0000", false, 11);
      percent = style(book, IndexedColors.PALE_BLUE, "0.00%", false, 11);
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
