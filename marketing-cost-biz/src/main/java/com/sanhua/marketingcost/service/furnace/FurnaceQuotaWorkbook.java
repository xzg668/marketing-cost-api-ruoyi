package com.sanhua.marketingcost.service.furnace;

import com.sanhua.marketingcost.dto.FurnaceType;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DataFormatter;
import org.apache.poi.ss.usermodel.Row;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;

/** 单个菜单只导入本炉型。工作表名带上炉型，防止把同格式的另一个炉型覆盖掉。 */
public final class FurnaceQuotaWorkbook {
  private static final List<String> HEADERS = List.of("年度", "生效月份", "液氨（元/班）", "电费（元/班）", "上浮比例（%）", "备注");

  private FurnaceQuotaWorkbook() {}

  public record Line(int row, FurnaceQuota quota) {}
  public record Upload(String filename, List<Line> lines) {}

  public static Upload parse(Path path, String filename, FurnaceType type) {
    try (var input = Files.newInputStream(path); var book = new XSSFWorkbook(input)) {
      if (book.getNumberOfSheets() != 1 || !type.label().equals(book.getSheetName(0))) {
        throw new IllegalArgumentException("请使用当前炉型「" + type.label() + "」的单班定额模板");
      }
      var sheet = book.getSheetAt(0);
      if (sheet.getLastRowNum() > 1200) throw new IllegalArgumentException("一次最多导入 1200 行定额");
      var header = sheet.getRow(0);
      for (int i = 0; i < HEADERS.size(); i++) {
        if (!HEADERS.get(i).equals(text(header, i))) throw new IllegalArgumentException("请使用最新的单班定额模板");
      }
      var lines = new ArrayList<Line>();
      var seen = new HashSet<YearMonth>();
      for (var row : sheet) {
        if (row.getRowNum() == 0 || row.getPhysicalNumberOfCells() == 0) continue;
        int n = row.getRowNum() + 1;
        try {
          var quota = parseRow(row, type);
          if (quota == null) continue;
          if (!seen.add(quota.start())) throw new IllegalArgumentException("同一炉型的生效年月重复");
          lines.add(new Line(n, quota));
        } catch (IllegalArgumentException ex) {
          throw new IllegalArgumentException("定额第 " + n + " 行，" + ex.getMessage(), ex);
        }
      }
      if (lines.isEmpty()) throw new IllegalArgumentException("请填写至少一条单班定额");
      String name = Path.of(filename.replace('\\', '/')).getFileName().toString();
      if (name.length() > 255) throw new IllegalArgumentException("文件名不能超过 255 个字符");
      return new Upload(name, List.copyOf(lines));
    } catch (IllegalArgumentException ex) {
      throw ex;
    } catch (IOException | RuntimeException ex) {
      throw new IllegalArgumentException("请检查单班定额文件是否为有效的工作簿", ex);
    }
  }

  private static FurnaceQuota parseRow(Row row, FurnaceType type) {
    var values = new ArrayList<String>();
    for (int col = 0; col < HEADERS.size(); col++) values.add(text(row, col));
    if (values.stream().allMatch(String::isEmpty)) return null;
    var month = values.get(1);
    if (!month.isEmpty() && !month.matches("[0-9]{1,2}")) throw new IllegalArgumentException("生效月份请填写 1 至 12");
    String percentage = values.get(4);
    if (percentage.endsWith("%")) percentage = percentage.substring(0, percentage.length() - 1);
    return FurnaceQuota.validate(new FurnaceQuota(values.get(0), type,
        month.isEmpty() ? 1 : Integer.parseInt(month), values.get(2), values.get(3), percentage, values.get(5)));
  }

  private static String text(Row row, int index) {
    var cell = row == null ? null : row.getCell(index);
    if (cell == null) return "";
    if (cell.getCellType() == CellType.FORMULA || cell.getCellType() == CellType.ERROR) {
      throw new IllegalArgumentException("请填写实际数值，不能使用公式或错误值");
    }
    if (cell.getCellType() == CellType.NUMERIC) {
      var number = BigDecimal.valueOf(cell.getNumericCellValue());
      if (index == 4 && cell.getCellStyle().getDataFormatString().contains("%")) number = number.movePointRight(2);
      return FurnaceQuota.plain(number);
    }
    return new DataFormatter().formatCellValue(cell).strip();
  }

  public static byte[] template(FurnaceType type) throws IOException {
    try (var book = new XSSFWorkbook(); var output = new ByteArrayOutputStream()) {
      var sheet = book.createSheet(type.label());
      var row = sheet.createRow(0);
      row.setHeightInPoints(26);
      var header = book.createCellStyle();
      header.setFillForegroundColor(org.apache.poi.ss.usermodel.IndexedColors.PALE_BLUE.getIndex());
      header.setFillPattern(org.apache.poi.ss.usermodel.FillPatternType.SOLID_FOREGROUND);
      for (int i = 0; i < HEADERS.size(); i++) {
        var cell = row.createCell(i);
        cell.setCellValue(HEADERS.get(i));
        cell.setCellStyle(header);
        sheet.setColumnWidth(i, (i == 5 ? 42 : 23) * 256);
      }
      sheet.createFreezePane(0, 1);
      book.write(output);
      return output.toByteArray();
    }
  }
}
