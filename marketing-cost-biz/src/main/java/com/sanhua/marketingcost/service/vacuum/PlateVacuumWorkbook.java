package com.sanhua.marketingcost.service.vacuum;

import static com.sanhua.marketingcost.service.vacuum.PlateVacuumLayout.*;

import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.Config;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumStore.Stored;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.*;
import org.apache.poi.UnsupportedFileFormatException;
import org.apache.poi.ooxml.POIXMLException;
import org.apache.poi.ss.SpreadsheetVersion;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellRangeAddressList;
import org.apache.poi.ss.util.CellReference;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFDataValidationConstraint;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** B 为完整型号，N 为满炉数或“无需用电”。AG 至 AK 取年度配置重算，不能接受上传的价格或公式缓存。 */
public final class PlateVacuumWorkbook {
  private static final String EXEMPT = "无需用电";
  public record Field(int column, String value, boolean numeric) {}
  public record Line(int row, PlateVacuumEntry entry, List<Field> fields) {}
  public record Problem(int row, String message) {}
  public record Upload(String filename, List<Line> lines, List<Problem> errors) {}

  private PlateVacuumWorkbook() {}

  public static Upload parse(String filename, byte[] bytes) {
    if (filename == null || !filename.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
      throw new IllegalArgumentException("请上传 .xlsx 格式的满炉数表格");
    }
    var name = filename.replace('\\','/');
    name = name.substring(name.lastIndexOf('/') + 1);
    if (name.length() > 255) throw new IllegalArgumentException("请缩短文件名至 255 个字符以内");
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
      Sheet sheet = book.getNumberOfSheets() == 1 ? book.getSheetAt(0) : book.getSheet(SHEET);
      if (sheet == null) throw new IllegalArgumentException("找不到工作表「" + SHEET + "」");
      verify(sheet);
      var evaluator = book.getCreationHelper().createFormulaEvaluator();
      var formatter = new DataFormatter(Locale.CHINA);
      var errors = new ArrayList<Problem>();
      var lines = new ArrayList<Line>();
      var seen = new HashMap<String, Integer>();
      for (var row : sheet) {
        if (row.getRowNum() < 3) continue;
        int number = row.getRowNum() + 1;
        try {
          var line = read(row, evaluator, formatter);
          if (line == null) continue;
          Integer first = seen.putIfAbsent(line.entry().model(), number);
          if (first == null) lines.add(line);
          else errors.add(new Problem(number, "型号 " + line.entry().model() + " 与第 " + first + " 行重复"));
        } catch (IllegalArgumentException invalid) {
          errors.add(new Problem(number, invalid.getMessage()));
        }
      }
      if (lines.isEmpty() && errors.isEmpty()) throw new IllegalArgumentException("请从第 4 行开始填写型号和满炉摆放总数量 N");
      return new Upload(name, lines, errors);
    } catch (IOException | POIXMLException | UnsupportedFileFormatException ex) {
      throw new IllegalArgumentException("无法读取满炉数表，请使用未加密的 .xlsx 文件", ex);
    }
  }

  private static Line read(Row row, FormulaEvaluator evaluator, DataFormatter formatter) {
    var code = field(row.getCell(1), evaluator);
    String model = code == null ? "" : code.value().strip();
    if (model.startsWith("见机表展示：") && model.endsWith("导入只有型号")) return null;
    if (code != null && code.numeric()) {
      var value = new BigDecimal(code.value());
      if (value.stripTrailingZeros().scale() > 0 || value.abs().compareTo(BigDecimal.TEN.pow(15)) >= 0) {
        throw new IllegalArgumentException("B 列型号请使用文本格式，避免 Excel 改写编号");
      }
      String display = formatter.formatCellValue(row.getCell(1), evaluator);
      model = display.matches("[0-9]+") ? display : value.toPlainString();
    }
    var count = field(row.getCell(13), evaluator);
    var fields = new ArrayList<Field>();
    for (int col = 0; col < 32; col++) {
      if (col == 1 || col == 13) continue;
      Field value = field(row.getCell(col), evaluator);
      if (value != null) fields.add(value);
    }
    if (model.isEmpty() && count == null && fields.stream().noneMatch(f -> f.column() > 0)) return null;
    if (model.isEmpty()) throw new IllegalArgumentException("请在 B 列填写完整产品型号");
    if (count == null) throw invalidQuantity();
    boolean required = !EXEMPT.equals(count.value().strip());
    Integer quantity = null;
    if (required) {
      try {
        quantity = new BigDecimal(count.value().strip()).intValueExact();
      } catch (NumberFormatException | ArithmeticException invalid) {
        throw invalidQuantity();
      }
    }
    return new Line(row.getRowNum() + 1, new PlateVacuumEntry(null, model, required, quantity), fields);
  }

  private static IllegalArgumentException invalidQuantity() {
    return new IllegalArgumentException("N 列请填写满炉数正整数，免收时填写“" + EXEMPT + "”");
  }

  /** 工艺列只保存求值后的类型和值，按型号导出时不会引用已移动或已过滤的其他行。 */
  private static Field field(Cell cell, FormulaEvaluator evaluator) {
    if (cell == null || cell.getCellType() == CellType.BLANK) return null;
    int col = cell.getColumnIndex();
    String label = CellReference.convertNumToColString(col) + " 列";
    CellValue result;
    try {
      result = evaluator.evaluate(cell);
    } catch (RuntimeException unsupported) {
      throw new IllegalArgumentException(label + "公式无法计算，请改为实际值", unsupported);
    }
    if (result == null) return null;
    return switch (result.getCellType()) {
      case STRING -> {
        String value = result.getStringValue();
        if (value.length() > 255) throw new IllegalArgumentException(label + "内容超过 255 个字符");
        yield value.isBlank() ? null : new Field(col, value, false);
      }
      case NUMERIC -> {
        if (DateUtil.isCellDateFormatted(cell)) throw new IllegalArgumentException(label + "不能为日期");
        yield new Field(col, NumberToTextConverter.toText(result.getNumberValue()), true);
      }
      case BLANK -> null;
      default -> throw new IllegalArgumentException("请检查 " + label + "的值或公式");
    };
  }

  public static byte[] template() throws IOException {
    try (var book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
      var sheet = create(book);
      hint(sheet, 1, "B 列必填 · 完整型号", "从第 4 行开始，每行填一个完整产品型号，同一型号只填一次。");
      hint(sheet, 13, "N 列必填 · 满炉数", "请填正整数，例如 240。免收时填“" + EXEMPT + "”。");
      book.write(output);
      return output.toByteArray();
    }
  }

  /** 表头批注和选中单元格时的提示只用于空模板，不改变原表头、公式或导入校验。 */
  private static void hint(Sheet sheet, int column, String title, String message) {
    var helper = sheet.getWorkbook().getCreationHelper();
    var anchor = helper.createClientAnchor();
    anchor.setCol1(column + 1);
    anchor.setCol2(column + 5);
    anchor.setRow1(0);
    anchor.setRow2(2);
    var note = sheet.createDrawingPatriarch().createCellComment(anchor);
    note.setAuthor(title);
    note.setString(helper.createRichTextString(message));
    sheet.getRow(0).getCell(column).setCellComment(note);

    var cells = new CellRangeAddressList(3, SpreadsheetVersion.EXCEL2007.getLastRowIndex(), column, column);
    var any = new XSSFDataValidationConstraint(DataValidationConstraint.ValidationType.ANY, null);
    var prompt = sheet.getDataValidationHelper().createValidation(any, cells);
    prompt.createPromptBox(title, message);
    prompt.setShowPromptBox(true);
    prompt.setShowErrorBox(false);
    sheet.addValidationData(prompt);
  }

  static byte[] export(List<Stored> records, int year, Config config) throws IOException {
    try (var book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
      var sheet = create(book);
      var body = style(book, "General");
      var text = style(book, "@");
      var kwh = style(book, "#,##0.0#######");
      var price = style(book, "0.00######");
      var display = style(book, "0.000");
      var amount = style(book, "0.0000");
      int index = 0;
      for (var record : records) {
        var row = sheet.createRow(3 + index++);
        row.setHeightInPoints(22);
        for (int c = 0; c < 37; c++) {
          row.createCell(c).setCellStyle(switch (c) {
            case 1 -> text;
            case 32 -> kwh;
            case 33, 35 -> display;
            case 34 -> price;
            case 36 -> amount;
            default -> body;
          });
        }
        row.getCell(0).setCellValue(index);
        for (var field : record.fields()) {
          var cell = row.getCell(field.column());
          if (field.numeric()) cell.setCellValue(Double.parseDouble(field.value()));
          else cell.setCellValue(field.value());
        }
        var entry = record.entry();
        row.getCell(1).setCellValue(entry.model());
        if (!entry.required()) {
          row.getCell(13).setCellValue(EXEMPT);
          continue;
        }
        var charge = PlateVacuumCatalog.price(entry, year, config);
        int n = row.getRowNum() + 1;
        row.getCell(13).setCellValue(entry.quantity());
        row.getCell(32).setCellValue(charge.kwh().doubleValue());
        formula(row.getCell(33), "AG" + n + "/N" + n, charge.unitKwh());
        row.getCell(34).setCellValue(charge.unitPrice().doubleValue());
        formula(row.getCell(35), "AH" + n + "*AI" + n, charge.cost());
        formula(row.getCell(36), "ROUND(AJ" + n + "*1.05,4)", charge.amount());
      }
      book.write(output);
      return output.toByteArray();
    }
  }

  private static void formula(Cell cell, String formula, BigDecimal result) {
    cell.setCellFormula(formula);
    cell.setCellValue(result.doubleValue());
  }
}
