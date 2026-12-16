package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.io.ByteArrayOutputStream;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;

class SpecialModelPropertyServiceTest {
  private final JdbcTemplate db = mock(JdbcTemplate.class);
  private final SpecialModelPropertyService service = new SpecialModelPropertyService(db);

  public static MockMultipartFile file(String[]... rows) throws Exception {
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var sheet = book.createSheet();
      for (int i = 0; i < rows.length; i++) {
        var row = sheet.createRow(i);
        for (int j = 0; j < rows[i].length; j++) row.createCell(j).setCellValue(rows[i][j]);
      }
      book.write(out);
      return new MockMultipartFile("file", "特殊型号.xlsx", "application/octet-stream", out.toByteArray());
    }
  }

  @Test void invalidInputsNeverWritePartialRows() throws Exception {
    for (var invalid : new String[][] {{" abc ", "标准品"}, {"", "非标品"}, {"X", ""},
        {"X","101"}, {"X","定制品"}, {"X","OEM"}, {"X".repeat(256), "标准品"}}) {
      var file = file(new String[]{"型号","产品属性"}, new String[]{"ABC", "非标准品"}, invalid);
      assertThatThrownBy(() -> service.importFile("COMMERCIAL", file))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("第 3 行");
    }
    verifyNoInteractions(db);
  }

  @Test void emptyOrAmbiguousHeadersAndMissingRevisionsAreRejected() throws Exception {
    for (var fields : new String[][] {{"型号"}, {"型别", "产品属性"}, {"型号", "产品属性", "型号"}, {"型号", "产品属性"}}) {
      assertThatThrownBy(() -> service.importFile("COMMERCIAL", file(fields)))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> service.save("COMMERCIAL", 1L, new SpecialModelPropertyService.Input("X","标准品",null)))
        .hasMessageContaining("刷新");
    verifyNoInteractions(db);
  }
}
