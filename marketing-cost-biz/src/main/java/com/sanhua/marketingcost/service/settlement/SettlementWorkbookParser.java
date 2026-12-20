package com.sanhua.marketingcost.service.settlement;

import com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceType;
import com.sanhua.marketingcost.service.pricing.settlement.SettlementWeights;
import java.io.ByteArrayInputStream;
import java.math.BigDecimal;
import java.security.MessageDigest;
import java.util.*;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.CellReference;
import org.springframework.stereotype.Component;

/** 只解释原件，不查询数据库、不推算缺失重量，也不改变原稿的给定价格。 */
@Component
public class SettlementWorkbookParser {
  private static final Pattern FORMULA_TAIL = Pattern.compile("/1000/([0-9]+(?:\\.[0-9]+)?)\\)?\\*([0-9]+(?:\\.[0-9]+)?)$");

  public record CellValue(String text, BigDecimal number, String formula) {}
  public record SourceRow(int row, Map<String, CellValue> cells, String formulaSourceCell, String resolvedSourceFormula) {
    public SourceRow { cells = Collections.unmodifiableMap(new LinkedHashMap<>(cells)); }
  }
  public record FormulaInputs(BigDecimal plannedPrice, BigDecimal markupRatio, BigDecimal baseSettlePrice,
      BigDecimal budgetCu, BigDecimal budgetZn, BigDecimal referenceCu, BigDecimal referenceZn,
      BigDecimal taxDivisor, String expression, String version) {}
  public record Rule(String materialCode, String materialName, String model, SettlementPriceType priceType,
      BigDecimal givenPrice, FormulaInputs formula, SettlementWeights weights, List<SourceRow> sources, String remark) {
    public Rule { sources = List.copyOf(sources); }
  }
  public record ParsedWorkbook(String fileName, String sha256, String sheet, List<Rule> rules,
      List<SourceRow> sourceRows, BigDecimal referenceCu, BigDecimal referenceZn) {
    public ParsedWorkbook { rules = List.copyOf(rules); sourceRows = List.copyOf(sourceRows); }
  }
  private record Header(Sheet sheet, int row, int code, int name, int model, int planned, int markup,
      int base, int copper, int zinc, int given, int remark, int type, int formula) {
    boolean simple() { return formula < 0; }
  }
  private record Factor(int row, int column, BigDecimal budget, BigDecimal reference) {}
  private record FormulaSource(BigDecimal taxDivisor, String cell, String expression) {
    boolean rounded() { return expression.replaceAll("\\s", "").startsWith("ROUND("); }
  }

  public ParsedWorkbook parse(byte[] bytes, String fileName) {
    if (bytes == null || bytes.length == 0) throw new IllegalArgumentException(fileName + "：工作簿为空");
    try (var workbook = WorkbookFactory.create(new ByteArrayInputStream(bytes))) {
      if (workbook.getSheet(SettlementSimpleWorkbook.REFERENCE) != null)
        throw new IllegalArgumentException("这是结算价参考稿。请下载简版模板，填写需要导入的明细");
      Header header = findHeader(workbook, fileName);
      boolean simple = header.simple();
      List<Row> data = new ArrayList<>();
      for (int index = header.row() + 1; index <= header.sheet().getLastRowNum(); index++) {
        Row row = header.sheet().getRow(index);
        if (row == null) continue;
        if (simple ? hasInput(row) : !text(row.getCell(header.code())).isBlank()
            || !text(row.getCell(header.type())).isBlank() || !text(row.getCell(header.given())).isBlank()) data.add(row);
      }
      boolean needsFactors = !simple || data.stream().anyMatch(row -> linked(text(row.getCell(header.type()))));
      Factor cu = needsFactors ? factor(header.sheet(), "铜", fileName) : null;
      Factor zn = needsFactors ? factor(header.sheet(), "锌", fileName) : null;
      FormulaSource sharedFormula = null;
      if (!simple) for (Row row : data) {
        String raw = formulaText(row.getCell(header.formula()));
        if (linked(text(row.getCell(header.type()))) && !raw.isBlank() && !sameFormula(raw)) {
          sharedFormula = new FormulaSource(taxDivisor(row, header, cu, zn, fileName),
              address(row.getRowNum(), header.formula()), raw);
          break;
        }
      }
      List<SourceRow> sources = new ArrayList<>();
      Map<String, Rule> rules = new LinkedHashMap<>();
      for (Row row : data) {
        var rule = rule(row, header, cu, zn, sharedFormula, fileName);
        sources.addAll(rule.sources());
        String key = rule.materialCode() + ":" + rule.priceType();
        Rule previous = rules.get(key);
        if (previous == null) rules.put(key, rule);
        else {
          if (!sameBusiness(previous, rule)) throw error(fileName, header.sheet(), row.getRowNum(), header.code(),
              "同料号同价格类型与第 " + previous.sources().getFirst().row() + " 行冲突");
          List<SourceRow> merged = new ArrayList<>(previous.sources());
          merged.addAll(rule.sources());
          rules.put(key, new Rule(previous.materialCode(), previous.materialName(), previous.model(), previous.priceType(),
              previous.givenPrice(), previous.formula(), previous.weights(), merged, join(previous.remark(), rule.remark())));
        }
      }
      if (rules.isEmpty()) throw new IllegalArgumentException(fileName + "：没有结算价格明细");
      return new ParsedWorkbook(fileName, sha256(bytes), header.sheet().getSheetName(), List.copyOf(rules.values()),
          sources, cu == null ? null : cu.reference(), zn == null ? null : zn.reference());
    } catch (IllegalArgumentException invalid) { throw invalid; }
    catch (Exception invalid) { throw new IllegalArgumentException(fileName + "：无法读取结算工作簿：" + invalid.getMessage(), invalid); }
  }

  private Rule rule(Row row, Header h, Factor cu, Factor zn, FormulaSource sharedFormula, String file) {
    String code = required(row, h.code(), h, file, "料号");
    String name = required(row, h.name(), h, file, "料品名称");
    String kind = required(row, h.type(), h, file, "价格类型");
    SettlementPriceType type = switch (kind) {
      case "固定价格", "固定价", "结算固定价", "SETTLE_FIXED" -> SettlementPriceType.SETTLE_FIXED;
      case "联动价格", "联动价", "结算联动价", "SETTLE_LINKED" -> SettlementPriceType.SETTLE_LINKED;
      default -> throw error(file, h.sheet(), row.getRowNum(), h.type(), "未知价格类型：" + kind);
    };
    BigDecimal given = numeric(row, h.given(), h, file, true);
    boolean needsPlan = !h.simple() || type == SettlementPriceType.SETTLE_LINKED;
    BigDecimal planned = numeric(row, h.planned(), h, file, needsPlan);
    BigDecimal markup = numeric(row, h.markup(), h, file, needsPlan);
    if (markup != null && markup.signum() <= 0)
      throw error(file, h.sheet(), row.getRowNum(), h.markup(), "上浮倍率必须大于 0");
    if (h.simple()) {
      var formula = simpleInputs(row, h, cu, zn, type, planned, markup, file);
      return material(row, h, file, code, name, type, given, formula, null);
    }
    BigDecimal base = numeric(row, h.base(), h, file, true);
    String baseFormula = row.getCell(h.base()).getCellType() == CellType.FORMULA ? row.getCell(h.base()).getCellFormula() : "";
    if (!baseFormula.isBlank() && !normalize(baseFormula).equals(address(row.getRowNum(), h.planned()) + "*" + address(row.getRowNum(), h.markup())))
      throw error(file, h.sheet(), row.getRowNum(), h.base(), "基准结算公式应为本行计划价乘上浮倍率");
    BigDecimal tax = null;
    FormulaSource formulaSource = null;
    if (type == SettlementPriceType.SETTLE_LINKED) {
      String raw = formulaText(row.getCell(h.formula()));
      if (sameFormula(raw)) {
        if (sharedFormula == null) throw error(file, h.sheet(), row.getRowNum(), h.formula(), "联动公式相同，但工作簿没有完整公式来源");
        formulaSource = sharedFormula;
      } else formulaSource = new FormulaSource(taxDivisor(row, h, cu, zn, file), address(row.getRowNum(), h.formula()), raw);
      tax = formulaSource.taxDivisor();
    }
    var formula = new FormulaInputs(planned, markup, base, cu.budget(), zn.budget(), cu.reference(), zn.reference(), tax,
        formulaSource == null ? null : formulaSource.rounded() ? SettlementFormula.ROUNDED_EXPRESSION : SettlementFormula.EXPRESSION,
        formulaSource == null ? null : formulaSource.rounded() ? SettlementFormula.ROUNDED_VERSION : SettlementFormula.VERSION);
    return material(row, h, file, code, name, type, given, formula, formulaSource);
  }

  private boolean hasInput(Row row) {
    for (Cell cell : row) if (!text(cell).isBlank()) return true;
    return false;
  }

  private FormulaInputs simpleInputs(Row row, Header h, Factor cu, Factor zn, SettlementPriceType type,
      BigDecimal planned, BigDecimal markup, String file) {
    BigDecimal base = planned == null || markup == null ? null : planned.multiply(markup);
    if (type == SettlementPriceType.SETTLE_FIXED)
      return new FormulaInputs(planned, markup, base, null, null, null, null, null, null, null);
    if (text(row.getCell(h.copper())).isBlank())
      throw error(file, h.sheet(), row.getRowNum(), h.copper(), "联动价必须填写铜重（克），锌重可留空");
    BigDecimal tax = numeric(h.sheet().getRow(cu.row()), SettlementSimpleWorkbook.TAX_COLUMN, h, file, true);
    if (tax.signum() <= 0)
      throw error(file, h.sheet(), cu.row(), SettlementSimpleWorkbook.TAX_COLUMN, "税除数必须大于 0");
    return new FormulaInputs(planned, markup, base, cu.budget(), zn.budget(), cu.reference(), zn.reference(), tax,
        SettlementFormula.ROUNDED_EXPRESSION, SettlementFormula.ROUNDED_VERSION);
  }

  private Rule material(Row row, Header h, String file, String code, String name, SettlementPriceType type,
      BigDecimal given, FormulaInputs formula, FormulaSource formulaSource) {
    var weights = new SettlementWeights(numeric(row, h.copper(), h, file, false), numeric(row, h.zinc(), h, file, false),
        null, null, false, null);
    Map<String, CellValue> cells = new LinkedHashMap<>();
    int lastColumn = h.simple() ? h.remark() : h.formula() + 1;
    for (int column = 0; column <= lastColumn; column++) {
      Cell cell = row.getCell(column);
      if (cell != null) cells.put(CellReference.convertNumToColString(column), cellValue(cell, file));
    }
    String remark = text(row.getCell(h.remark()));
    if (!h.simple()) remark = join(remark, text(row.getCell(lastColumn)));
    return new Rule(code, name, text(row.getCell(h.model())), type, given, formula, weights,
        List.of(new SourceRow(row.getRowNum() + 1, cells, formulaSource == null ? null : formulaSource.cell(),
            formulaSource == null ? null : formulaSource.expression())), remark);
  }

  private BigDecimal taxDivisor(Row row, Header h, Factor cu, Factor zn, String file) {
    String actual = normalize(formulaText(row.getCell(h.formula())));
    if (actual.startsWith("ROUND(")) {
      if (!actual.endsWith(",4)"))
        throw error(file, h.sheet(), row.getRowNum(), h.formula(), "结算ROUND公式只支持最终单价保留4位小数");
      actual = actual.substring(6, actual.length() - 3);
    }
    var tail = FORMULA_TAIL.matcher(actual);
    if (!tail.find()) throw error(file, h.sheet(), row.getRowNum(), h.formula(), "缺失或不支持的结算铜锌公式：" + actual);
    BigDecimal tax = new BigDecimal(tail.group(1));
    BigDecimal markup = numeric(row, h.markup(), h, file, true);
    String difference = "((" + address(cu.row(), cu.column() + 2) + "-"
        + address(cu.row(), cu.column() + 1) + ")*" + address(row.getRowNum(), h.copper()) + "+("
        + address(zn.row(), zn.column() + 2) + "-" + address(zn.row(), zn.column() + 1) + ")*"
        + address(row.getRowNum(), h.zinc()) + ")/1000/" + tail.group(1);
    String base = address(row.getRowNum(), h.base()) + "+";
    // BIFF 的显式括号在 POI 中保留；两种结构数学等价，其他运算分组仍须拒绝。
    Set<String> accepted = Set.of(base + difference + "*" + tail.group(2),
        base + "(" + difference + ")*" + tail.group(2));
    if (!accepted.contains(actual))
      throw error(file, h.sheet(), row.getRowNum(), h.formula(),
          "公式应引用本行基准结算价、铜锌重量和本表基价。可改用简版模板，免填公式");
    if (tax.signum() <= 0)
      throw error(file, h.sheet(), row.getRowNum(), h.formula(), "联动公式的税除数必须大于 0");
    if (new BigDecimal(tail.group(2)).compareTo(markup) != 0)
      throw error(file, h.sheet(), row.getRowNum(), h.formula(), "公式末尾倍率 " + tail.group(2)
          + " 与 " + address(row.getRowNum(), h.markup()) + " 的上浮倍率 " + markup.toPlainString()
          + " 不一致。请核对倍率，或改用简版模板");
    return tax;
  }

  private Header findHeader(Workbook book, String file) {
    List<Header> matches = new ArrayList<>();
    for (Sheet sheet : book) for (Row row : sheet) {
      int code = column(row, "料号"), type = column(row, "价格类型");
      if (code < 0 || type < 0) continue;
      if (SettlementSimpleWorkbook.SHEET.equals(sheet.getSheetName())) {
        var labels = SettlementSimpleWorkbook.HEADERS;
        for (int i = 0; i < labels.size(); i++)
          if (!labels.get(i).equals(text(row.getCell(i))))
            throw error(file, sheet, row.getRowNum(), i, "简版模板此列表头应为“" + labels.get(i) + "”");
        matches.add(new Header(sheet, row.getRowNum(), 0, 1, 4, 5, 6, -1, 7, 8, 3, 9, 2, -1));
        continue;
      }
      matches.add(new Header(sheet, row.getRowNum(), code, columnRequired(row, "料品名称", file), columnRequired(row, "型号", file),
          columnRequired(row, "计划价", file), columnRequired(row, "上浮", file), columnRequired(row, "基准结算价", file),
          columnRequired(row, "铜重", file), columnRequired(row, "锌重", file), columnRequired(row, "联动结算价", file),
          columnRequired(row, "备注", file), type, columnRequired(row, "联动公式", file)));
    }
    if (matches.size() != 1) throw new IllegalArgumentException(file + "：应有一张包含料号、价格类型的结算明细表，实际 " + matches.size() + " 张");
    return matches.getFirst();
  }

  private Factor factor(Sheet sheet, String metal, String file) {
    for (Row row : sheet) for (Cell cell : row) {
      String label = text(cell).replaceAll("\\s", "");
      if (label.contains(metal) && label.contains("元/公斤")) {
        for (int offset = 1; offset <= 2; offset++) {
          int column = cell.getColumnIndex() + offset;
          if (text(row.getCell(column)).isBlank())
            throw error(file, sheet, row.getRowNum(), column, metal + (offset == 1 ? "预算价" : "原稿参考价") + "数值必填");
        }
        BigDecimal budget = number(row.getCell(cell.getColumnIndex() + 1), file, true);
        BigDecimal reference = number(row.getCell(cell.getColumnIndex() + 2), file, true);
        return new Factor(row.getRowNum(), cell.getColumnIndex(), budget, reference);
      }
    }
    throw new IllegalArgumentException(file + " / " + sheet.getSheetName() + "：缺少" + metal + "预算价和参考价（元/公斤）");
  }

  private int column(Row row, String fragment) {
    for (Cell cell : row) if (text(cell).replaceAll("\\s", "").contains(fragment)) return cell.getColumnIndex();
    return -1;
  }
  private int columnRequired(Row row, String label, String file) {
    int result = column(row, label);
    if (result < 0) throw error(file, row.getSheet(), row.getRowNum(), 0, "缺少表头：" + label);
    return result;
  }
  private String required(Row row, int column, Header h, String file, String label) {
    String result = text(row.getCell(column));
    if (result.isBlank()) throw error(file, h.sheet(), row.getRowNum(), column, label + "必填");
    return result;
  }
  private BigDecimal numeric(Row row, int column, Header h, String file, boolean required) {
    Cell cell = row.getCell(column);
    if (h.simple() && required && text(cell).isBlank()) {
      String label = row.getRowNum() < h.row() ? "税除数" : text(h.sheet().getRow(h.row()).getCell(column));
      throw error(file, h.sheet(), row.getRowNum(), column, label + "数值必填");
    }
    if (cell == null && required) throw error(file, h.sheet(), row.getRowNum(), column, "数值必填");
    return number(cell, file, required);
  }
  private BigDecimal number(Cell cell, String file, boolean required) {
    if (cell == null) {
      if (required) throw new IllegalArgumentException(file + "：参考基价数值必填");
      return null;
    }
    String value = text(cell);
    if (value.isBlank() && !required) return null;
    try {
      BigDecimal number = new BigDecimal(value);
      if (number.signum() < 0) throw new NumberFormatException("negative");
      return number.stripTrailingZeros();
    } catch (NumberFormatException invalid) {
      throw error(file, cell.getSheet(), cell.getRowIndex(), cell.getColumnIndex(), "必须是非负数");
    }
  }
  private CellValue cellValue(Cell cell, String file) {
    CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
    if (type == CellType.ERROR) throw error(file, cell.getSheet(), cell.getRowIndex(), cell.getColumnIndex(), "单元格公式错误");
    return new CellValue(type == CellType.STRING ? cell.getStringCellValue() : text(cell),
        type == CellType.NUMERIC ? BigDecimal.valueOf(cell.getNumericCellValue()) : null,
        cell.getCellType() == CellType.FORMULA ? cell.getCellFormula() : null);
  }
  private String formulaText(Cell cell) {
    return cell != null && cell.getCellType() == CellType.FORMULA ? cell.getCellFormula() : text(cell);
  }
  private String text(Cell cell) {
    if (cell == null) return "";
    CellType type = cell.getCellType() == CellType.FORMULA ? cell.getCachedFormulaResultType() : cell.getCellType();
    return switch (type) {
      case STRING -> cell.getStringCellValue().trim();
      case NUMERIC -> BigDecimal.valueOf(cell.getNumericCellValue()).stripTrailingZeros().toPlainString();
      case BLANK, _NONE -> "";
      case ERROR -> "#" + FormulaError.forInt(cell.getErrorCellValue()).getString();
      default -> cell.toString().trim();
    };
  }
  private boolean linked(String text) { return List.of("联动价格", "联动价", "结算联动价", "SETTLE_LINKED").contains(text); }
  private boolean sameFormula(String text) { return text.replaceAll("\\s", "").equals("联动公式相同"); }
  private String normalize(String formula) { return formula.replace("$", "").replaceAll("\\s", "").replaceFirst("^=", "").replaceAll("(?<=\\d)\\.0+(?![\\d.])", ""); }
  private static String address(int row, int column) { return new CellReference(row, column).formatAsString(); }
  private IllegalArgumentException error(String file, Sheet sheet, int row, int column, String reason) {
    return new IllegalArgumentException(file + " / " + sheet.getSheetName() + " / " + address(row, column) + "（第 " + (row + 1) + " 行）：" + reason);
  }
  private static String join(String first, String second) {
    if (first == null || first.isBlank()) return second == null ? "" : second;
    if (second == null || second.isBlank() || first.equals(second)) return first;
    return first + "\n" + second;
  }
  private boolean sameBusiness(Rule a, Rule b) {
    return a.materialName().equals(b.materialName()) && a.model().equals(b.model())
        && a.givenPrice().compareTo(b.givenPrice()) == 0 && a.formula().equals(b.formula()) && a.weights().equals(b.weights());
  }
  public static String sha256(byte[] bytes) {
    try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)); }
    catch (java.security.NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }
}
