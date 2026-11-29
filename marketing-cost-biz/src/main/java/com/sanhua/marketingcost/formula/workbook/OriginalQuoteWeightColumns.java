package com.sanhua.marketingcost.formula.workbook;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.poi.ss.usermodel.*;

/** Quote weight is read from the labelled weight cell, independently of the price formula. */
public final class OriginalQuoteWeightColumns {
  private static final Pattern HEADING = Pattern.compile(
      "^(下料重量?|净重量?|产品净重)(?:[(（](g|kg|克|千克|公斤)[)）]|(g|kg|克|千克|公斤))?$",
      Pattern.CASE_INSENSITIVE);
  private static final Set<String> GRAM_TEMPLATE = Set.of(
      "组织", "物料代码", "供应商名称", "供应商代码", "规格型号", "单位", "单价", "是否含税");

  private OriginalQuoteWeightColumns() {}

  public record Weight(String sheet, String cell, String header, String originalValue, String unit, BigDecimal grams) {
    public String reference() { return sheet + "!" + cell; }
  }

  public record Weights(Weight blank, Weight net) {
    public static final Weights EMPTY = new Weights(null, null);

    public String basis() {
      return String.join("；", java.util.stream.Stream.of(blank, net).filter(java.util.Objects::nonNull)
          .map(value -> value.reference() + " " + value.header() + " " + value.originalValue()
              + " " + value.unit() + " → " + value.grams().stripTrailingZeros().toPlainString() + " g")
          .toList());
    }
  }

  private record Key(String sheet, int oneBasedRow) {}
  private record Entry(String material, String supplier, Weights weights) {}
  private record Column(int index, String heading, String unit) {}

  public static final class Index {
    private final Map<Key, Entry> rows;

    private Index(Map<Key, Entry> rows) { this.rows = Map.copyOf(rows); }

    public Weights get(String sheet, int row, String material, String supplier) {
      Entry entry = rows.get(new Key(sheet, row));
      if (entry == null || !entry.material().equals(material)
          || (!entry.supplier().isBlank() && !entry.supplier().equals(supplier))) return Weights.EMPTY;
      return entry.weights();
    }
  }

  public static Index index(byte[] archive) {
    if (archive == null || archive.length == 0) return new Index(Map.of());
    try (Workbook workbook = WorkbookFactory.create(new ByteArrayInputStream(archive))) {
      var rows = new HashMap<Key, Entry>();
      FormulaEvaluator evaluator = workbook.getCreationHelper().createFormulaEvaluator();
      for (Sheet sheet : workbook) {
        int material = -1;
        int supplier = -1;
        List<Column> blank = List.of(), net = List.of();
        for (Row row : sheet) {
          var headings = new HashMap<String, List<Integer>>();
          for (Cell cell : row) {
            if (cell.getCellType() != CellType.STRING) continue;
            String heading = cell.getStringCellValue().replaceAll("[\\s\\u3000]+", "");
            headings.computeIfAbsent(heading, ignored -> new ArrayList<>()).add(cell.getColumnIndex());
          }
          if (headings.containsKey("物料代码")) {
            material = unique(headings.get("物料代码"));
            supplier = unique(headings.get("供应商代码"));
            blank = new ArrayList<>();
            net = new ArrayList<>();
            boolean gramsByTemplate = headings.keySet().containsAll(GRAM_TEMPLATE);
            for (var heading : headings.entrySet()) {
              var match = HEADING.matcher(heading.getKey());
              if (!match.matches()) continue;
              String unit = match.group(2) == null ? match.group(3) : match.group(2);
              if (unit == null && gramsByTemplate) unit = "g";
              var target = match.group(1).startsWith("下料") ? blank : net;
              for (int column : heading.getValue()) target.add(new Column(column, heading.getKey(), unit));
            }
            continue;
          }
          if (material < 0 || (blank.isEmpty() && net.isEmpty())) continue;
          String code = OriginalPriceTable.text(row.getCell(material));
          if (code.isBlank()) continue;
          var weights = new Weights(read(row, blank, evaluator), read(row, net, evaluator));
          if (weights.blank() != null || weights.net() != null) {
            String supplierCode = supplier < 0 ? "" : OriginalPriceTable.text(row.getCell(supplier));
            rows.put(new Key(sheet.getSheetName(), row.getRowNum() + 1), new Entry(code, supplierCode, weights));
          }
        }
      }
      return new Index(rows);
    } catch (IOException | RuntimeException invalidWorkbook) {
      return new Index(Map.of());
    }
  }

  private static int unique(List<Integer> columns) {
    return columns != null && columns.size() == 1 ? columns.getFirst() : -1;
  }

  private static Weight read(Row row, List<Column> columns, FormulaEvaluator evaluator) {
    if (columns.size() != 1 || columns.getFirst().unit() == null) return null;
    Column column = columns.getFirst();
    Cell cell = row.getCell(column.index());
    BigDecimal value = OriginalPriceTable.numeric(cell);
    if (value == null || value.signum() < 0) return null;
    if (cell.getCellType() == CellType.FORMULA) {
      try {
        CellValue checked = evaluator.evaluate(cell);
        if (checked == null || checked.getCellType() != CellType.NUMERIC
            || BigDecimal.valueOf(checked.getNumberValue()).subtract(value).abs().compareTo(new BigDecimal("0.00000001")) > 0) return null;
      } catch (RuntimeException unsupported) {
        return null;
      }
    }
    BigDecimal grams = switch (column.unit().toLowerCase(java.util.Locale.ROOT)) {
      case "kg", "千克", "公斤" -> value.movePointRight(3);
      default -> value;
    };
    if (grams.stripTrailingZeros().scale() > 6 || grams.compareTo(new BigDecimal("1000000000000")) >= 0) return null;
    return new Weight(cell.getSheet().getSheetName(), cell.getAddress().formatAsString(), column.heading(),
        OriginalPriceTable.text(cell), column.unit(), grams);
  }
}
