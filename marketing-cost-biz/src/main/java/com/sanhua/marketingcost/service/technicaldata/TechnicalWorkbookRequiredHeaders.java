package com.sanhua.marketingcost.service.technicaldata;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.poi.ss.usermodel.Cell;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.IndexedColors;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.core.io.ClassPathResource;

/** Downloaded templates mark required inputs without changing how uploaded values are interpreted. */
public final class TechnicalWorkbookRequiredHeaders {
  private TechnicalWorkbookRequiredHeaders() {}

  public static byte[] auxiliaryTemplate() throws IOException {
    return resource("auxiliary", 2, 2, 5, 9);
  }

  public static byte[] salaryTemplate() throws IOException {
    return resource("salary", 1, 5, 6, 7);
  }

  private static byte[] resource(String name, int row, int... requiredColumns) throws IOException {
    try (var source = new ClassPathResource("templates/technical-data/" + name + ".xlsx").getInputStream();
        var workbook = new XSSFWorkbook(source);
        var bytes = new ByteArrayOutputStream()) {
      var header = workbook.getSheetAt(0).getRow(row);
      for (int column : requiredColumns) mark(workbook, header.getCell(column));
      workbook.write(bytes);
      return bytes.toByteArray();
    }
  }

  static void mark(XSSFWorkbook workbook, Cell cell) {
    var label = cell.getStringCellValue();
    var styled = workbook.getCreationHelper().createRichTextString(label + " *");
    var required = workbook.createFont();
    required.setColor(IndexedColors.RED.getIndex());
    required.setBold(true);
    styled.applyFont(label.length(), label.length() + 2, required);
    cell.setCellType(CellType.BLANK);
    cell.setCellValue(styled);
  }

  static String unmarked(String header) {
    String trimmed = header.stripTrailing();
    return trimmed.endsWith("*") ? trimmed.substring(0, trimmed.length() - 1).stripTrailing() : trimmed;
  }
}
