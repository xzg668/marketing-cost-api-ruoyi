package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.service.technicaldata.*;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.util.Map;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.api.Test;

@Tag("integration")
class TechnicalBomManualMaterialIntegrationTest extends TechnicalCompleteBomFixture {

  private TechnicalBomSaveRequest uploadUnmatched(String mode) throws Exception {
    String drawing = code + "-X";
    byte[] bytes;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(upload("2")));
        var out = new ByteArrayOutputStream()) {
      var line = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(1);
      line.getCell(1).setCellValue(drawing);
      line.getCell(2).setCellValue("样件");
      line.getCell(7).setCellValue("10");
      book.write(out);
      bytes = out.toByteArray();
    }
    var preview = boms.preview(product, "样件.xlsx", bytes, ADMIN);
    var request = new TechnicalBomSaveRequest();
    request.setEntryMode("UPLOAD");
    request.setFileSha256(preview.upload().sha256());
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    request.setSelections(Map.of("1", new TechnicalBomSelection(null, mode, drawing, "件", null)));
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    return request;
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void manualManufacturingResolvesRawAndScrapBeforeSubmission(boolean publicScrap) throws Exception {
    String raw = code + "-MR", scrap = code + "-MS";
    jdbc.update("""
        INSERT INTO lp_material_scrap_effective_ref
          (effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type)
        VALUES(?,'FINANCE',?,?,'KG',1,'COMMERCIAL')
        """, month, raw, scrap);
    if (publicScrap) jdbc.update("""
        INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,
            fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at)
        VALUES('COMMERCIAL',?,?,'铜废料','FIXED',12,'{}','IMPORT',?,?,'TEST',NOW(),'TEST',NOW())
        """, month, scrap, month, "c".repeat(64));
    var request = uploadUnmatched("MANUFACTURE");
    var use = new TechnicalDataManufacturingSaveRequest.Item();
    use.setRawMaterialNo(raw);
    use.setRawUnit("kg");
    use.setGrossWeightKg(new BigDecimal("0.015"));
    use.setProcessType("原材料加工");
    request.setMaterials(Map.of("1", use));
    request.setExpectedVersion(version());
    var saved = boms.save(product, request, ADMIN);
    assertThat(saved.bom().nodes().getLast().quantityPerTop()).isEqualByComparingTo("0.03");
    saveRequiredMaterialFees(true);
    checkAndCost(publicScrap ? Map.of(raw, "50") : Map.of(raw, "50", scrap, "10"));
    oneLine(raw, "0.03", "1.50");
    oneLine(scrap, "-0.01", publicScrap ? "-0.12" : "-0.10");
    var stored = jdbc.queryForObject("""
        SELECT bom_version FROM lp_bom_costing_row
        WHERE oa_form_item_id=? AND material_code=? AND settlement_row_type='BYPRODUCT_EXTRA'
        """, String.class, item, scrap);
    assertThat(stored).hasSizeLessThanOrEqualTo(16);
    long versionId = stored.startsWith("TS:") ? Long.parseLong(stored.substring(3), 36)
        : Long.parseLong(stored.substring("TECH_SUPPLY:".length()));
    assertThat(repository.findVersion(versionId).orElseThrow().getProductId()).isEqualTo(product);
  }

  @Test void manualPurchasedItemWithNoArchiveUsesItsEnteredUnit() throws Exception {
    uploadUnmatched("PURCHASE");
    saveRequiredMaterialFees(true);
    String purchase = boms.read(product, null, ADMIN).bom().nodes().getFirst().resolvedMaterialCode();
    checkAndCost(Map.of(purchase, "6"));
    oneLine(purchase, "2", "12");
  }

  private void oneLine(String materialNo, String quantity, String amount) {
    assertThat(jdbc.queryForList("""
        SELECT qty, amount FROM lp_cost_run_part_item WHERE oa_form_item_id=? AND part_code=?
        """, item, materialNo)).singleElement().satisfies(row -> {
      assertThat((BigDecimal) row.get("qty")).isEqualByComparingTo(quantity);
      assertThat((BigDecimal) row.get("amount")).isEqualByComparingTo(amount);
    });
  }

  private void checkAndCost(Map<String, String> expected) throws Exception {
    priceCheck.afterSaved(product, ADMIN);
    var preview = currentChecks.preview(item, new TechnicalDataPreviewRequest(month, null, null, product, version(), null, null), ADMIN);
    var bom = preview.modules().stream().filter(m -> m.type().name().equals("DRAWING_BOM")).findFirst().orElseThrow();
    assertThat(bom.state()).as(bom.message()).isEqualTo(TechnicalDataPreviewResponse.State.AVAILABLE);
    var view = priceEditor.get(product, null, ADMIN);
    var missing = view.requirements().items().stream().filter(TechnicalDataPriceRequirement::requiresEntry).toList();
    assertThat(missing).extracting(TechnicalDataPriceRequirement::materialNo)
        .containsExactlyInAnyOrderElementsOf(expected.keySet());
    var prices = new TechnicalDataPriceSaveRequest();
    prices.setExpectedVersion(version());
    prices.setRequirementsFingerprint(view.requirements().fingerprint());
    prices.setItems(missing.stream().map(row -> {
      var value = new TechnicalDataPriceSaveRequest.Item();
      value.setItemKey(row.itemKey());
      value.setEntryMode("FIXED");
      value.setUnitPrice(new BigDecimal(expected.get(row.materialNo())));
      return value;
    }).toList());
    priceEditor.save(product, prices, ADMIN);
    assertThat(priceCheck.check(product, ADMIN).issues()).isEmpty();
    var submitted = submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();
    var result = pipeline.execute(new ProductCostingRequest(code, item, month, "manual-material", true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
  }
}
