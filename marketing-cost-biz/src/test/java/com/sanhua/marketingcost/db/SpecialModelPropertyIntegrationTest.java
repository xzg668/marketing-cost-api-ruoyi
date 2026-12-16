package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.service.impl.SpecialModelPropertyService;
import com.sanhua.marketingcost.service.impl.SpecialModelPropertyService.Input;
import java.io.ByteArrayOutputStream;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
class SpecialModelPropertyIntegrationTest extends OriginalPricingIntegrationTestBase {
  @Autowired JdbcTemplate jdbc;
  @Autowired SpecialModelPropertyService service;

  @Test @Transactional
  void importsAreScopedIncrementalAndUseTheSameExactKeyAsQuotation() throws Exception {
    String unit = "COMMERCIAL";
    service.save(unit, null, new Input("Ab-01", "标准品", null));
    service.save(unit, null, new Input("UNCHANGED", "非标品", null));
    service.save("HOUSEHOLD", null, new Input("AB-01", "标准品", null));
    var original = service.list(unit).stream().filter(row -> "Ab-01".equals(row.productModel())).findFirst().orElseThrow();
    try (var book = new XSSFWorkbook(); var out = new ByteArrayOutputStream()) {
      var sheet = book.createSheet();
      var header = sheet.createRow(0);
      header.createCell(0).setCellValue("产品属性");
      header.createCell(1).setCellValue("型号");
      header.createCell(2).setCellValue("备注");
      var first = sheet.createRow(1);
      first.createCell(0).setCellValue(" 非标准品 ");
      first.createCell(1).setCellValue(" aB-01 ");
      var second = sheet.createRow(2);
      second.createCell(0).setCellValue("标准品");
      second.createCell(1).setCellValue("00012");
      book.write(out);
      var file = new MockMultipartFile("file", "配置.xlsx", "application/octet-stream", out.toByteArray());
      assertThat(service.importFile(unit, file)).isEqualTo(2);
    }
    var current = service.list(unit);
    assertThat(current).extracting("productModel").containsExactlyInAnyOrder("aB-01","UNCHANGED","00012");
    assertThat(service.list("HOUSEHOLD")).singleElement().extracting("productAttr").isEqualTo("标准品");
    var changed = current.stream().filter(row -> row.id() == original.id()).findFirst().orElseThrow();
    assertThat(changed.productAttr()).isEqualTo("非标品");
    assertThat(changed.revision()).isEqualTo(original.revision() + 1);
    assertThat(jdbc.queryForObject("SELECT model_key FROM lp_special_model_property WHERE id=?", String.class, changed.id()))
        .isEqualTo("AB-01");
    assertThatThrownBy(() -> service.delete(unit, original.id(), original.revision())).hasMessageContaining("刷新");
    assertThatThrownBy(() -> service.delete("HOUSEHOLD", changed.id(), changed.revision())).hasMessageContaining("刷新");
    service.save(unit, changed.id(), new Input("AB-02", "标准品", changed.revision()));
    service.delete(unit, changed.id(), changed.revision() + 1);
    assertThat(service.list(unit)).hasSize(2);
  }
}
