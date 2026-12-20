package com.sanhua.marketingcost;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.apache.poi.ss.usermodel.*;

/** Use an in-memory copy for new imports. Keep the original empty-code files for rejection tests. */
public final class InquiryWorkbookFixtures {
  private InquiryWorkbookFixtures() {}

  public static byte[] supplier() throws IOException {
    return fillModels("/inquiry-pricing/采购件询价录入格式1031.xls", 1);
  }

  public static byte[] household() throws IOException {
    return fillModels("/household-inquiry/real-20261107.xlsx", 2);
  }

  private static byte[] fillModels(String resource, int start) throws IOException {
    try (var input = InquiryWorkbookFixtures.class.getResourceAsStream(resource);
        var book = WorkbookFactory.create(input);
        var out = new ByteArrayOutputStream()) {
      for (var row : book.getSheetAt(0)) {
        if (row.getRowNum() < start || row.getCell(2) == null) continue;
        var code = row.getCell(0, Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
        if (code.getCellType() == CellType.BLANK || code.getCellType() == CellType.ERROR
            || code.getCellType() == CellType.STRING && code.getStringCellValue().isBlank()) {
          code.setCellValue(row.getCell(2).getStringCellValue());
        }
      }
      book.write(out);
      return out.toByteArray();
    }
  }
}
