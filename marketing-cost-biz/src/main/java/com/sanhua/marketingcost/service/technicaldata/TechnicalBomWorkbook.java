package com.sanhua.marketingcost.service.technicaldata;

import static com.sanhua.marketingcost.service.technicaldata.TechnicalBomRows.*;

import com.sanhua.marketingcost.service.electronicdrawing.DrawingPartIdentity;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.stereotype.Component;

/** 只导入 BOM填写。选择参考成品时附上该成品的真实示例。 */
@Component
public class TechnicalBomWorkbook {
  public static final String ENTRY = "BOM填写";
  public static final String EXAMPLE = "填写示例";
  public static final int MAX_BYTES = 5 * 1024 * 1024;
  private static final List<Integer> REQUIRED = List.of(0, 1, 2, 3, 4, 7);
  private static final String WEIGHT_HELP = "数量为 6 时，填 5.8 表示每件 5.8 克，填“总重 5.8g”表示六件合计 5.8 克。";
  private static final java.util.regex.Pattern WEIGHT = java.util.regex.Pattern.compile(
      "(?iU)^(总重\\s*[：:]?\\s*)?([+-]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:e[+-]?[0-9]+)?)\\s*(?:g|克)?$");

  public byte[] blankTemplate() {
    return workbook(List.of(), null);
  }

  public byte[] template(Product reference, List<TechnicalBomRows.Row> example) {
    return template(reference, example, null);
  }

  public byte[] template(Product reference, List<TechnicalBomRows.Row> example, TechnicalBomContent.Reference source) {
    var errors = validate(reference, example, source != null);
    if (!errors.isEmpty()) throw new IllegalArgumentException("成品模板示例尚未核实：" + errors.getFirst().message());
    return workbook(example, source);
  }

  private byte[] workbook(List<TechnicalBomRows.Row> example, TechnicalBomContent.Reference source) {
    try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
      var textStyle = book.createCellStyle(); textStyle.setDataFormat(book.createDataFormat().getFormat("@"));
      var titleStyle = book.createCellStyle();
      titleStyle.setFillForegroundColor(IndexedColors.PALE_BLUE.getIndex()); titleStyle.setFillPattern(FillPatternType.SOLID_FOREGROUND);
      var font = book.createFont(); font.setBold(true); titleStyle.setFont(font);
      var sample = example.isEmpty() ? null : book.createSheet(EXAMPLE);
      var entry = book.createSheet(ENTRY);
      for (var sheet : book) {
        var header = sheet.createRow(0);
        for (int col = 0; col < HEADERS.size(); col++) {
          var cell = header.createCell(col, CellType.STRING); cell.setCellValue(HEADERS.get(col)); cell.setCellStyle(titleStyle);
          if (REQUIRED.contains(col)) TechnicalWorkbookRequiredHeaders.mark(book, cell);
          sheet.setColumnWidth(col, (col == 1 || col == 2 || col == 8 ? 30 : 15) * 256);
          sheet.setDefaultColumnStyle(col, textStyle);
        }
        sheet.createFreezePane(2, 1);
      }
      for (int index = 0; index < example.size(); index++) {
        var row = sample.createRow(index + 1);
        var values = columns(example.get(index));
        for (int col = 0; col < values.size(); col++) row.createCell(col, CellType.STRING).setCellValue(values.get(col));
      }
      var comment = book.getCreationHelper().createRichTextString(
          "序号可填 1、1.1、1.2。请用文本保留 1.10 这样的末尾零和图号前导零，超过 15 位的编号也请用文本。"
              + "带 * 的列必填，重要性、风险、备注可留空。图号可填 U9 料号。数量填每个直接母件需要的个数。"
              + WEIGHT_HELP + "只导入本表，示例不导入。");
      var anchor = book.getCreationHelper().createClientAnchor();
      anchor.setCol1(0); anchor.setCol2(5); anchor.setRow1(1); anchor.setRow2(6);
      var note = entry.createDrawingPatriarch().createCellComment(anchor);
      note.setString(comment);
      entry.getRow(0).getCell(0).setCellComment(note);
      var weightAnchor = book.getCreationHelper().createClientAnchor();
      weightAnchor.setCol1(6); weightAnchor.setCol2(9); weightAnchor.setRow1(1); weightAnchor.setRow2(5);
      var weightNote = entry.getDrawingPatriarch().createCellComment(weightAnchor);
      weightNote.setString(book.getCreationHelper().createRichTextString(WEIGHT_HELP));
      entry.getRow(0).getCell(7).setCellComment(weightNote);
      if (source != null) {
        var properties = book.getProperties().getCustomProperties();
        properties.addProperty("样例成品", source.productCode());
        properties.addProperty("样例组织", source.priceOrgCode() + "/" + source.materialOrgCode());
        properties.addProperty("样例用途", source.purpose());
        properties.addProperty("样例BOM版本", String.join(",", source.versions()));
        properties.addProperty("样例适用日期", source.effectiveDate().toString());
        properties.addProperty("样例来源指纹", source.fingerprint());
      }
      book.setActiveSheet(book.getSheetIndex(entry)); book.write(bytes); return bytes.toByteArray();
    } catch (java.io.IOException error) { throw new IllegalStateException("BOM填写模板生成失败", error); }
  }

  public Input parse(String fileName, byte[] bytes) {
    return parse(fileName, bytes, false);
  }

  // 仅已保存的同一份原件可沿用旧表必填规则。新上传不按表头星号判断。
  Input parse(String fileName, byte[] bytes, boolean saved) {
    if (fileName == null || !fileName.toLowerCase(Locale.ROOT).endsWith(".xlsx"))
      throw new IllegalArgumentException("请上传 BOM 填写模板 .xlsx 文件");
    if (bytes == null || bytes.length == 0 || bytes.length > MAX_BYTES)
      throw new IllegalArgumentException("BOM 文件不能为空，且不能超过 5 MB");
    var rows = new ArrayList<TechnicalBomRows.Row>();
    var issues = new ArrayList<Issue>();
    try (var book = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
      var sheet = book.getSheet(ENTRY);
      if (sheet == null) throw new IllegalArgumentException("请填写模板中的“BOM填写”工作表，示例不参与导入");
      var header = sheet.getRow(0);
      if (header == null || header.getLastCellNum() != HEADERS.size())
        throw new IllegalArgumentException("请下载新版 BOM 模板，按电子图库明细表的九列填写");
      for (int col = 0; col < HEADERS.size(); col++) {
        if (!HEADERS.get(col).equals(TechnicalWorkbookRequiredHeaders.unmarked(text(header.getCell(col)))))
          throw new IllegalArgumentException("第" + (col + 1) + "列表头应为“" + HEADERS.get(col) + "”，请使用新版 BOM 模板");
      }
      if (sheet.getLastRowNum() > MAX_ROWS) throw new IllegalArgumentException("BOM 子件不能超过 " + MAX_ROWS + " 行");
      for (int index = 1; index <= sheet.getLastRowNum(); index++) {
        var row = sheet.getRow(index);
        if (row == null || empty(row)) continue;
        readLine(row, rows, issues, saved);
      }
    } catch (IllegalArgumentException error) { throw error; }
    catch (Exception error) { throw new IllegalArgumentException("无法读取 BOM Excel，请检查文件格式", error); }
    if (rows.isEmpty() && issues.isEmpty()) issues.add(new Issue(null, ENTRY, "请在“BOM填写”表填写子件明细"));
    issues.addAll(hierarchyIssues(rows));
    // 产品身份由服务端待办决定。原表只提供明细。
    return new Input(null, rows, issues);
  }

  private static boolean empty(org.apache.poi.ss.usermodel.Row row) {
    for (Cell cell : row) {
      if (cell.getCellType() != CellType.BLANK &&
          !(cell.getCellType() == CellType.STRING && cell.getStringCellValue().isBlank())) return false;
    }
    return true;
  }

  private static void readLine(org.apache.poi.ss.usermodel.Row row, List<TechnicalBomRows.Row> rows, List<Issue> issues, boolean saved) {
    int line = row.getRowNum() + 1;
    String field = "第10列";
    try {
      if (row.getLastCellNum() > HEADERS.size()) throw new IllegalArgumentException("请删除九列以外的数据");
      String[] values = new String[HEADERS.size()];
      int before = issues.size();
      for (int col = 0; col < values.length; col++) {
        field = HEADERS.get(col);
        var cell = row.getCell(col);
        values[col] = col < 2 && cell != null && cell.getCellType() == CellType.NUMERIC
            ? numericIdentifier(cell, col) : text(cell);
        if (blank(values[col]) && (saved ? col == 0 || col == 3 : REQUIRED.contains(col)))
          issues.add(new Issue(line, field, "请填写" + field));
      }
      if (issues.size() != before) return;
      field = HEADERS.get(2);
      if (saved && DrawingPartIdentity.value(values[2]) == null) {
        values[2] = DrawingPartIdentity.value(values[4]);
        if (values[2] == null) throw new IllegalArgumentException("请填写零件名称或材料");
      }
      field = HEADERS.get(3);
      var quantity = number(values[3], field);
      if (quantity.signum() <= 0) throw new IllegalArgumentException("数量须大于零");
      field = HEADERS.get(7);
      BigDecimal weight = null, total = null;
      if (!blank(values[7])) {
        var parsed = WEIGHT.matcher(values[7].strip());
        if (!parsed.matches()) throw new IllegalArgumentException("单重格式不正确。" + WEIGHT_HELP);
        weight = number(parsed.group(2), field);
        if (weight.signum() < 0) throw new IllegalArgumentException("单重不能为负数");
        if (parsed.group(1) != null) {
          if (weight.signum() == 0) throw new IllegalArgumentException("总重须大于零");
          total = weight;
          weight = TechnicalBomRows.Drawing.perPiece(total, quantity);
        }
      }
      var drawing = new TechnicalBomRows.Drawing(values[1], quantity, values[5], values[6], values[8], null, total);
      rows.add(new TechnicalBomRows.Row(line, values[0], null, values[2], null, null, quantity,
          null, null, values[4], weight, weight == null ? null : "g", drawing));
    } catch (IllegalArgumentException error) {
      issues.add(new Issue(line, field, error.getMessage()));
    }
  }

  // 序号和图号是标识。按原数值展开科学计数，只保留格式中明确指定的补零，不用显示值舍入。
  private static String numericIdentifier(Cell cell, int column) {
    String field = HEADERS.get(column);
    String format = cell.getCellStyle().getDataFormatString();
    if (DateUtil.isCellDateFormatted(cell) || format.contains("%"))
      throw new IllegalArgumentException(field + "不能使用日期或百分比，请按原编号以文本填写");
    BigDecimal value = BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros();
    if (value.signum() <= 0 || value.precision() + Math.max(0, -value.scale()) > 15)
      throw new IllegalArgumentException(field + "须为正数，超过 15 位请按原编号以文本填写");
    if (column == 0) {
      if (value.scale() > 0 && format.matches("0\\.0+") && format.length() - 2 > value.scale())
        return value.setScale(format.length() - 2).toPlainString();
      return value.toPlainString();
    }
    if (value.scale() > 0) throw new IllegalArgumentException("数字图号须为整数，含小数点请按原图号以文本填写");
    String code = value.toPlainString();
    return format.matches("0+") && format.length() > code.length()
        ? "0".repeat(format.length() - code.length()) + code : code;
  }

  private static List<String> columns(TechnicalBomRows.Row row) {
    BigDecimal quantity = row.quantity();
    BigDecimal grams = row.netWeight();
    String unit = TechnicalBomValidation.unit(row.unit());
    // 示例源可能已经是每个母件的总重量。导入时不能再乘一次件数。
    if ("kg".equals(unit) || "g".equals(unit)) {
      grams = TechnicalBomValidation.convert(quantity, unit, "g");
      quantity = BigDecimal.ONE;
    }
    return List.of(row.hierarchy(), Objects.toString(row.materialCode(), ""), Objects.toString(row.name(), ""),
        decimal(quantity), Objects.toString(row.material(), ""), "", "", decimal(grams), "");
  }
  private static String decimal(BigDecimal value) { return value == null ? "" : value.toPlainString(); }
  private static BigDecimal number(String value, String label) {
    if (blank(value)) return null;
    try {
      var amount = new BigDecimal(value);
      if (amount.precision() > 24 || amount.scale() > 12 || amount.scale() < -12) throw new NumberFormatException();
      return amount;
    } catch (NumberFormatException error) { throw new IllegalArgumentException(label + "须为有效数字，最多24位有效数字、12位小数"); }
  }
  private static String text(Cell cell) {
    if (cell == null || cell.getCellType() == CellType.BLANK) return "";
    String value = switch (cell.getCellType()) {
      case STRING -> cell.getStringCellValue().trim();
      case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
      default -> throw new IllegalArgumentException("请填写实际值，不使用公式、布尔值或错误单元格");
    };
    if (value.length() > 1000) throw new IllegalArgumentException("单元格内容不能超过1000字");
    return value;
  }
}
