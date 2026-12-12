package com.sanhua.marketingcost.service.pricing.monthly;

import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyTierData.*;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.util.*;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.apache.poi.xssf.streaming.SXSSFWorkbook;
import org.apache.poi.xssf.usermodel.XSSFCell;

public final class MonthlyTierWorkbook {
  private MonthlyTierWorkbook() {}
  private static final List<String> HEADERS = List.of("核算月份", "取价组织", "料号", "物料名称", "规格",
      "供应商编码", "供应商名称", "单位", "阶梯审批单号", "区间下限", "区间上限", "未税单价", "是否采用");
  private record Key(Scope scope, String approvalNo) {}

  public static void write(List<Group> groups, OutputStream output) throws IOException {
    try (var book = new SXSSFWorkbook(100)) {
      var sheet = book.createSheet("阶梯数据");
      sheet.createFreezePane(0, 1);
      int[] widths = {12, 12, 18, 22, 18, 15, 26, 10, 32, 14, 14, 14, 12};
      for (int i = 0; i < widths.length; i++) sheet.setColumnWidth(i, widths[i] * 256);
      writeRow(sheet.createRow(0), HEADERS.toArray(String[]::new));
      int index = 1;
      for (var group : groups) {
        var document = group.document();
        var scope = document.scope();
        for (var band : document.bands()) {
          writeRow(sheet.createRow(index++), scope.month(), scope.organization(), scope.materialCode(),
              document.source().getMaterialName(), scope.specification(), scope.supplierCode(),
              document.source().getSupplierName(), scope.unit(), document.approvalNo(), band.lower().toPlainString(),
              band.upper() == null ? "" : band.upper().toPlainString(), band.price().toPlainString(),
              band.adopted() ? "是" : "");
        }
      }
      book.write(output);
    }
  }

  private static void writeRow(Row row, String... values) {
    for (int i = 0; i < values.length; i++) row.createCell(i).setCellValue(Objects.toString(values[i], ""));
  }

  public static List<ImportGroup> read(InputStream input) throws IOException {
    var formatter = new DataFormatter(Locale.ROOT);
    try (var workbook = WorkbookFactory.create(input)) {
      if (workbook.getNumberOfSheets() != 1) throw new IllegalArgumentException("请导入一张阶梯数据工作表");
      var sheet = workbook.getSheetAt(0);
      var header = sheet.getRow(0);
      for (int i = 0; i < HEADERS.size(); i++)
        if (header == null || !HEADERS.get(i).equals(value(formatter, header, i)))
          throw new IllegalArgumentException("第 " + (i + 1) + " 列应为「" + HEADERS.get(i) + "」");
      var groups = new LinkedHashMap<Key, List<Band>>();
      for (var row : sheet) {
        if (row.getRowNum() == 0) continue;
        var data = new ArrayList<String>();
        for (int i = 0; i < HEADERS.size(); i++) data.add(value(formatter, row, i));
        if (data.stream().allMatch(String::isEmpty)) continue;
        try {
          var scope = new Scope(data.get(0), data.get(1), data.get(2), data.get(4), data.get(5), data.get(7));
          var chosen = data.get(12);
          if (!Set.of("", "是", "否").contains(chosen))
            throw new IllegalArgumentException("「是否采用」请填写「是」「否」或留空");
          var band = new Band(new BigDecimal(data.get(9)), numberOrNull(data.get(10)), new BigDecimal(data.get(11)),
              "是".equals(chosen));
          groups.computeIfAbsent(new Key(scope, data.get(8)), ignored -> new ArrayList<>()).add(band);
        } catch (IllegalArgumentException | java.time.DateTimeException badRow) {
          throw new IllegalArgumentException("第 " + (row.getRowNum() + 1) + " 行：" + badRow.getMessage(), badRow);
        }
      }
      return groups.entrySet().stream()
          .map(entry -> new ImportGroup(entry.getKey().scope(), entry.getKey().approvalNo(), entry.getValue())).toList();
    }
  }

  private static BigDecimal numberOrNull(String value) { return value.isEmpty() ? null : new BigDecimal(value); }

  private static String value(DataFormatter formatter, Row row, int column) {
    Cell cell = row.getCell(column);
    if (column >= 9 && column <= 11 && cell instanceof XSSFCell xssf
        && (cell.getCellType() == CellType.NUMERIC
            || cell.getCellType() == CellType.FORMULA && cell.getCachedFormulaResultType() == CellType.NUMERIC))
      return xssf.getRawValue();
    if (cell != null && cell.getCellType() == CellType.FORMULA
        && cell.getCachedFormulaResultType() == CellType.STRING) return cell.getStringCellValue().strip();
    return formatter.formatCellValue(cell).strip();
  }
}
