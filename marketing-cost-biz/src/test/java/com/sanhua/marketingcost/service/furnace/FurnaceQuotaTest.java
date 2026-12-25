package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.*;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class FurnaceQuotaTest {
  @TempDir Path dir;

  @Test void 模板可直接填写单班金额且只操作当前炉型() throws Exception {
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(FurnaceQuotaWorkbook.template(PART_BRASS)))) {
      var row = book.getSheetAt(0).createRow(1);
      row.createCell(0).setCellValue(2026);
      row.createCell(2).setCellValue(161.5);
      row.createCell(3).setCellValue(211);
      row.createCell(4).setCellValue(5);
      Path file = dir.resolve("定额.xlsx");
      try (var out = Files.newOutputStream(file)) { book.write(out); }
      var result = FurnaceQuotaWorkbook.parse(file, "定额.xlsx", PART_BRASS);
      assertThat(result.lines().getFirst().quota()).isEqualTo(new FurnaceQuota("2026", PART_BRASS, 1, "161.5", "211", "5", null));
      assertThatThrownBy(() -> FurnaceQuotaWorkbook.parse(file, "定额.xlsx", PART_STAINLESS))
          .hasMessageContaining("炉型");
      book.getSheetAt(0).copyRows(1, 1, 2, new org.apache.poi.ss.usermodel.CellCopyPolicy());
      try (var out = Files.newOutputStream(file)) { book.write(out); }
      assertThatThrownBy(() -> FurnaceQuotaWorkbook.parse(file, "定额.xlsx", PART_BRASS)).hasMessageContaining("重复");
    }
  }
}
