package com.sanhua.marketingcost.service.settlement;

import com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceType;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.List;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 简表与参考稿共用列序。参考稿只展示该批已保存的规则，不冒充上传的原件。 */
public final class SettlementSimpleWorkbook {
  static final String SHEET = "结算价简表";
  static final String REFERENCE = "结算价参考稿";
  static final List<String> HEADERS = List.of("料号", "料品名称", "价格类型", "给定价", "型号",
      "计划价", "上浮倍率", "铜重（克）", "锌重（克）", "备注");
  static final int TAX_COLUMN = 3;
  private static final int FIRST = 6;
  private static final String FIXED = "结算固定价";
  private static final String LINKED = "结算联动价";

  private SettlementSimpleWorkbook() {}

  public static byte[] template() throws IOException {
    return write(List.of());
  }

  public static byte[] reference(List<SettlementPriceRecord> rows) throws IOException {
    if (rows.isEmpty()) throw new IllegalArgumentException("该批没有可用于生成参考稿的结算价格");
    return write(rows);
  }

  private static byte[] write(List<SettlementPriceRecord> records) throws IOException {
    try (var book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
      boolean blank = records.isEmpty();
      var styles = new Styles(book);
      var sheet = book.createSheet(blank ? SHEET : REFERENCE);
      layout(sheet);
      var source = records.stream().filter(r -> r.getPriceType() == SettlementPriceType.SETTLE_LINKED)
          .findFirst().orElse(blank ? null : records.getFirst());
      String title = blank ? "家用结算价    /    简版填写表"
          : "家用结算价    /    " + source.getPriceMonth() + "    ·    按已保存记录生成的参考稿";
      bar(sheet, 0, 0, 9, title, styles.title);
      sheet.getRow(0).setHeightInPoints(35);
      String[] factors = {"联动价专用", "预算价", "原稿参考价", "税除数"};
      for (int i = 0; i < factors.length; i++) put(sheet, 1, i, factors[i], styles.linked);
      put(sheet, 2, 0, "铜（元/公斤）", styles.note);
      put(sheet, 3, 0, "锌（元/公斤）", styles.note);
      put(sheet, 2, 1, blank ? null : source.getBudgetCu(), styles.amount);
      put(sheet, 2, 2, blank ? null : source.getReferenceCu(), styles.amount);
      put(sheet, 3, 1, blank ? null : source.getBudgetZn(), styles.amount);
      put(sheet, 3, 2, blank ? null : source.getReferenceZn(), styles.amount);
      put(sheet, 2, TAX_COLUMN, blank ? new BigDecimal("1.13") : source.getTaxDivisor(), styles.amount);
      put(sheet, 3, TAX_COLUMN, "铜锌共用", styles.note);
      bar(sheet, 1, 4, 9, blank ? "固定价    只填 A 至 D 列。左侧铜锌基价可留空。" : "本页仅供对照。请将需要的数值填入空白简表。", styles.main);
      bar(sheet, 2, 4, 9, "联动价    再填计划价、上浮倍率、铜重和左侧基价。锌重空白按 0 克。", styles.note);
      bar(sheet, 3, 4, 9, "给定价填原稿单价。上浮 20% 填 1.2。按实际税率核对税除数。", styles.note);
      bar(sheet, 4, 0, 3, blank ? "必填    /    从第 7 行开始，每行一个料号" : "已保存版本    /    " + records.size() + " 条", styles.main);
      put(sheet, 4, 4, "选填", styles.muted);
      bar(sheet, 4, 5, 8, "联动价加填    /    无需编写公式", styles.linked);
      put(sheet, 4, 9, "选填", styles.muted);
      headers(sheet, 5, styles);
      if (blank) {
        for (int row = FIRST; row < FIRST + 100; row++) data(sheet, row, new Object[10], styles);
        var helper = sheet.getDataValidationHelper();
        var type = helper.createValidation(helper.createExplicitListConstraint(new String[]{FIXED, LINKED}),
            new CellRangeAddressList(FIRST, 1048575, 2, 2));
        type.setSuppressDropDownArrow(true);
        type.createErrorBox("请选择价格类型", "请选择结算固定价或结算联动价。");
        type.setShowErrorBox(true);
        sheet.addValidationData(type);
        example(book.createSheet("填写示例"), styles);
      } else {
        int row = FIRST;
        for (var rule : records) {
          data(sheet, row++, new Object[]{rule.getMaterialCode(), rule.getMaterialName(),
              rule.getPriceType() == SettlementPriceType.SETTLE_FIXED ? FIXED : LINKED, rule.getGivenPrice(),
              rule.getSpecModel(), rule.getPlannedPrice(), rule.getMarkupRatio(), rule.getOriginalCopperWeightG(),
              rule.getOriginalZincWeightG(), rule.getRemark()}, styles);
        }
      }
      sheet.createFreezePane(2, FIRST);
      book.write(output);
      return output.toByteArray();
    }
  }

  private static void example(Sheet sheet, Styles styles) {
    layout(sheet);
    bar(sheet, 0, 0, 9, "填写示例    /    本页使用虚构数据，不参与导入", styles.title);
    sheet.getRow(0).setHeightInPoints(35);
    bar(sheet, 1, 0, 9, "固定价    已确定每只 0.24504 元，D 列直接填 0.24504，后面可以留空。", styles.note);
    bar(sheet, 2, 0, 9, "联动价    示例预算铜 90、锌 20，原稿参考铜 95、锌 22，单位元/公斤，税除数 1.13。请替换成实际数值。", styles.note);
    bar(sheet, 3, 0, 9, "给定价按原稿填写。联动价核算使用商用财务发布的基价，实际结果可能不同。", styles.note);
    bar(sheet, 4, 0, 9, "将自己的数据填到第一张表。型号、备注可留空。料号按文本填写，保留开头的零。", styles.main);
    headers(sheet, 5, styles);
    sheet.getRow(5).getCell(2).setCellValue("类型示例");
    data(sheet, 6, new Object[]{"00001234", "示例限位环", FIXED, "0.24504", null, null, null, null, null, null}, styles);
    data(sheet, 7, new Object[]{"00001235", "示例阀体", LINKED, "10.6022", "VL-15", "10", "1.05", "20", "5", "重量用克"}, styles);
  }

  private static void layout(Sheet sheet) {
    sheet.setDisplayGridlines(false);
    sheet.setZoom(85);
    sheet.setDefaultRowHeightInPoints(24);
    int[] widths = {21, 22, 19, 17, 23, 15, 14, 16, 16, 27};
    for (int i = 0; i < widths.length; i++) sheet.setColumnWidth(i, widths[i] * 256);
    sheet.setFitToPage(true);
    sheet.getPrintSetup().setLandscape(true);
    sheet.getPrintSetup().setFitWidth((short) 1);
    sheet.getPrintSetup().setFitHeight((short) 0);
  }

  private static void headers(Sheet sheet, int row, Styles styles) {
    for (int i = 0; i < HEADERS.size(); i++)
      put(sheet, row, i, HEADERS.get(i), i < 4 ? styles.main : i == 4 || i == 9 ? styles.muted : styles.linked);
  }

  private static void data(Sheet sheet, int row, Object[] fields, Styles styles) {
    for (int i = 0; i < fields.length; i++) {
      boolean number = i == 3 || (i >= 5 && i <= 8);
      put(sheet, row, i, fields[i], number ? styles.amount : i < 3 ? styles.text : styles.optional);
    }
  }

  private static void bar(Sheet s, int row, int start, int end, String label, CellStyle style) {
    s.addMergedRegion(new CellRangeAddress(row, row, start, end));
    put(s, row, start, label, style);
  }

  private static void put(Sheet s, int index, int col, Object value, CellStyle style) {
    Row row = s.getRow(index);
    if (row == null) row = s.createRow(index);
    Cell cell = row.createCell(col);
    cell.setCellStyle(style);
    if (value instanceof BigDecimal n && n.stripTrailingZeros().precision() <= 15) cell.setCellValue(n.doubleValue());
    else if (value instanceof BigDecimal n) cell.setCellValue(n.stripTrailingZeros().toPlainString());
    else if (value != null) cell.setCellValue(value.toString());
  }

  private static final class Styles {
    final CellStyle title, main, linked, muted, note, text, amount, optional;
    Styles(Workbook book) {
      title = style(book, IndexedColors.DARK_BLUE, true, 15);
      main = style(book, IndexedColors.TEAL, true, 11);
      linked = style(book, IndexedColors.DARK_TEAL, true, 11);
      muted = style(book, IndexedColors.GREY_50_PERCENT, true, 11);
      note = style(book, IndexedColors.GREY_25_PERCENT, false, 10);
      text = style(book, IndexedColors.LIGHT_TURQUOISE, false, 11);
      amount = style(book, IndexedColors.LIGHT_YELLOW, false, 11);
      optional = style(book, IndexedColors.WHITE, false, 11);
      text.setDataFormat(book.createDataFormat().getFormat("@"));
      optional.setDataFormat(text.getDataFormat());
      amount.setDataFormat(book.createDataFormat().getFormat("0.00################"));
      amount.setShrinkToFit(true);
    }
    private CellStyle style(Workbook book, IndexedColors fill, boolean strong, int size) {
      var font = book.createFont();
      font.setFontName("Microsoft YaHei");
      font.setFontHeightInPoints((short) size);
      font.setBold(strong);
      font.setColor((strong ? IndexedColors.WHITE : IndexedColors.DARK_BLUE).getIndex());
      var style = book.createCellStyle();
      style.setFont(font);
      style.setFillForegroundColor(fill.getIndex());
      style.setFillPattern(FillPatternType.SOLID_FOREGROUND);
      style.setVerticalAlignment(VerticalAlignment.CENTER);
      style.setIndention((short) 1);
      if (!strong) {
        style.setBorderBottom(BorderStyle.THIN);
        style.setBottomBorderColor(IndexedColors.GREY_25_PERCENT.getIndex());
      }
      return style;
    }
  }
}
