package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.service.jjb.JjbReadService;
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
import org.springframework.beans.factory.annotation.Autowired;

@Tag("integration")
class TechnicalBomManualMaterialIntegrationTest extends TechnicalCompleteBomFixture {
  @Autowired JjbReadService jjb;

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void purchaseWithAddedChildrenUsesComponentsAndRestoresOriginalWhenTheyAreRemoved(boolean reopenDraft) throws Exception {
    var source = boms.reference(product, sample, ADMIN);
    var request = new ObjectMapper().readValue("""
        {"entryMode":"REFERENCE","edits":{"1.1":{"action":"ADD",
          "manual":{"name":"新子件","model":"%s","attribute":"采购件","unit":"米"}}}}
        """.formatted(reopenDraft ? "MODEL-RESUME" : "MODEL-ABC"), TechnicalBomSaveRequest.class);
    request.setReferenceCode(sample);
    request.setReferenceFingerprint(source.reference().fingerprint());
    var amounts = new java.util.LinkedHashMap<String,BigDecimal>();
    source.rows().forEach(row -> amounts.put(row.hierarchy(), row.quantity()));
    amounts.put("1", new BigDecimal("2"));
    amounts.put("1.1", new BigDecimal("0.3"));
    request.setQuantities(amounts);
    request.setExpectedVersion(version());
    var added = boms.save(product, request, ADMIN);
    assertThat(added.bom().nodes().getFirst().input().attribute()).isEqualTo("制造件");
    if (reopenDraft) request.setReferenceFingerprint(added.bom().reference().fingerprint());
    var edits = request.getEdits();
    request.setEdits(Map.of());
    amounts.remove("1.1");
    request.setExpectedVersion(version());
    var restored = boms.save(product, request, ADMIN);
    assertThat(restored.bom().nodes().getFirst().input().attribute()).isEqualTo("采购件");
    request.setEdits(edits);
    amounts.put("1.1", new BigDecimal("0.3"));
    request.setExpectedVersion(version());
    var saved = boms.save(product, request, ADMIN);
    var child = saved.bom().nodes().get(1);
    assertThat(child.quantityPerTop()).isEqualByComparingTo("0.6");
    saveRequiredMaterialFees(true);
    checkAndCost(Map.of(child.resolvedMaterialCode(), "10"));
    oneLine(child.resolvedMaterialCode(), "0.6", "6");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE oa_form_item_id=? AND part_code=?",
        Integer.class, item, material)).isZero();
  }

  @Test void unlistedModelReplacesAPartAndParticipatesInApprovalAndCosting() throws Exception {
    var reference = boms.reference(product, sample, ADMIN);
    var request = new ObjectMapper().readValue("""
        {"entryMode":"REFERENCE","edits":{"1":{"action":"REPLACE",
          "manual":{"name":"吸附剂","model":"ABC-001","attribute":"采购件","unit":"只"}}}}
        """, TechnicalBomSaveRequest.class);
    request.setReferenceCode(sample);
    request.setReferenceFingerprint(reference.reference().fingerprint());
    request.setExpectedVersion(version());
    var quantities = new java.util.LinkedHashMap<String,BigDecimal>();
    reference.rows().forEach(row -> quantities.put(row.hierarchy(), row.quantity()));
    quantities.put("1", new BigDecimal("2"));
    request.setQuantities(quantities);
    var preview = boms.checkReference(product, request, ADMIN);
    assertThat(preview.issues()).isEmpty();
    assertThat(preview.rows().getFirst().materialCode()).isEqualTo("ABC-001");
    boms.save(product, request, ADMIN);
    var saved = boms.read(product, null, ADMIN).bom().nodes().getFirst();
    assertThat(saved.input().model()).isEqualTo("ABC-001");
    assertThat(saved.input().name()).isEqualTo("吸附剂");
    assertThat(saved.purchasingUnit()).isEqualTo("只");
    assertThat(saved.quantityPerTop()).isEqualByComparingTo("2");
    saveRequiredMaterialFees(true);
    priceCheck.afterSaved(product, ADMIN);
    assertThat(priceEditor.get(product, null, ADMIN).issues()).anySatisfy(issue ->
        assertThat(issue).contains("ABC-001").doesNotContain("DRAW-P:"));
    checkAndCost(Map.of(saved.resolvedMaterialCode(), "3"));
    oneLine(saved.resolvedMaterialCode(), "2", "6");
    assertThat(boms.referenceForQuote(item, month, sample, ADMIN).rows().getFirst().materialCode()).isEqualTo(material);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_master_raw WHERE material_code='ABC-001'", Integer.class)).isZero();
  }

  private TechnicalBomSaveRequest uploadUnmatched(String mode) throws Exception {
    return uploadUnmatched(mode, code + "-X", code + "-X");
  }

  private TechnicalBomSaveRequest uploadUnmatched(String mode, String drawing, String itemNo) throws Exception {
    byte[] bytes;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(upload("2")));
        var out = new ByteArrayOutputStream()) {
      var line = book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(1);
      line.getCell(1).setCellValue(drawing);
      line.getCell(2).setCellValue("样件");
      line.createCell(4).setCellValue(code + "-材质");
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
    request.setSelections(Map.of("1", new TechnicalBomSelection(null, mode, itemNo, "件", null)));
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    return request;
  }

  @ParameterizedTest
  @ValueSource(strings = {"原材料加工", "毛坯加工"})
  void explicitNoScrapOnlyChargesPurchasedQuantityEvenWithDifferentWeights(String process) throws Exception {
    String raw = code + "-NS", scrap = "废料-" + code;
    boolean blank = "毛坯加工".equals(process);
    var request = uploadUnmatched("MANUFACTURE");
    var use = new TechnicalDataManufacturingSaveRequest.Item();
    use.setRawMaterialNo(raw);
    use.setRawUnit(blank ? "只" : "kg");
    use.setGrossWeightKg(new BigDecimal("0.015"));
    use.setProcessType(process);
    use.setScrapText(scrap);
    request.setMaterials(Map.of("1", use));
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    saveRequiredMaterialFees(true);
    priceCheck.afterSaved(product, ADMIN);
    assertThat(priceEditor.get(product, null, ADMIN).requirements().items()).extracting(TechnicalDataPriceRequirement::materialNo)
        .contains(scrap);
    use.setScrapText(null);
    use.setNoScrap(true);
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    saveRequiredMaterialFees(true);
    checkAndCost(Map.of(raw, "50"));
    oneLine(raw, blank ? "2" : "0.03", blank ? "100" : "1.50");
    assertThat(jdbc.queryForList("SELECT * FROM lp_cost_run_part_item WHERE oa_form_item_id=? AND part_code=?", item, scrap)).isEmpty();
    assertThat(jdbc.queryForList("SELECT * FROM lp_material_scrap_effective_ref WHERE material_code=?", raw)).isEmpty();
  }

  @ParameterizedTest
  @ValueSource(strings = {"原材料加工", "毛坯加工"})
  void typedScrapNeedsAPriceAndBecomesReusableOnlyOnceApproved(String process) throws Exception {
    String raw = code + "-MT", scrap = "废不锈钢316L-" + code;
    boolean blank = "毛坯加工".equals(process);
    var request = uploadUnmatched("MANUFACTURE");
    var use = new TechnicalDataManufacturingSaveRequest.Item();
    use.setRawMaterialNo(raw);
    use.setRawUnit(blank ? "只" : "kg");
    use.setGrossWeightKg(new BigDecimal("0.015"));
    use.setProcessType(process);
    use.setScrapText(scrap);
    request.setMaterials(Map.of("1", use));
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    saveRequiredMaterialFees(true);
    String mapping = "SELECT scrap_code FROM lp_material_scrap_effective_ref WHERE material_code=? AND business_unit_type='COMMERCIAL'";
    assertThat(jdbc.queryForList(mapping, String.class, raw)).isEmpty();
    checkAndCost(Map.of(raw, "50", scrap, "10"));
    oneLine(raw, blank ? "2" : "0.03", blank ? "100" : "1.50");
    oneLine(scrap, "-0.01", "-0.10");
    assertThat(jdbc.queryForList(mapping, String.class, raw)).containsExactly(scrap);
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
    var request = publicScrap ? uploadUnmatched("MANUFACTURE", "/", null) : uploadUnmatched("MANUFACTURE");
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

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void uploadedWholePurchaseUsesDrawingPriceThroughBothPreparationAndCost(boolean existingBom) throws Exception {
    String drawing = code + "-JOIN";
    modelInquiry(drawing, "");
    uploadUnmatched("PURCHASE", drawing, drawing);
    saveRequiredMaterialFees(true);
    var checked = priceCheck.check(product, ADMIN);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.missing()).isZero();
    assertThat(submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN).validation().issues()).isEmpty();

    String purchase = "DRAW-P:" + drawing.toUpperCase(java.util.Locale.ROOT);
    if (existingBom) {
      var built = formalBoms.prepareCurrent(code, item);
      // 旧版提交内容正确，月度快照和已生成的计价行都曾把来源写成采购属性。
      assertThat(jdbc.update("""
          UPDATE lp_quote_bom_monthly_snapshot_detail d JOIN lp_quote_bom_monthly_snapshot s
            ON s.id=d.monthly_snapshot_id
          SET d.raw_node_json=JSON_SET(d.raw_node_json,'$.sourceCategory','采购件')
          WHERE s.source_oa_form_item_id=? AND d.raw_node_json->>'$.materialCode'=?
          """, item, purchase)).isOne();
      jdbc.update("""
          UPDATE lp_bom_costing_row SET source_category='采购件'
          WHERE oa_form_item_id=? AND build_batch_id=? AND material_code=?
          """, item, built.buildBatchId(), purchase);
      var request = new QuotePricePrepareGenerateRequest();
      request.setPeriodMonth(month);
      request.setIncludeFinanceComparison(true);
      assertThat(currentPrices.checkPriceSources(code, item, request).getReadiness().getStatus()).isEqualTo("READY");
      currentPrices.generate(code, item, request);
      assertThat(jdbc.queryForList("""
          SELECT source_category FROM lp_bom_costing_row WHERE oa_form_item_id=? AND material_code=?
          """, String.class, item, purchase)).containsExactly("E_DRAWING_NODE");
    }
    var result = pipeline.execute(new ProductCostingRequest(code, item, month, "uploaded-purchase", true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    oneLine(purchase, "2", "7");
    assertThat(jdbc.queryForList("""
        SELECT d.raw_node_json->>'$.sourceCategory'
        FROM lp_quote_bom_monthly_snapshot_detail d JOIN lp_quote_bom_monthly_snapshot s
          ON s.id=d.monthly_snapshot_id
        WHERE s.source_oa_form_item_id=? AND d.raw_node_json->>'$.materialCode'=?
        """, String.class, item, purchase)).containsExactly(existingBom ? "采购件" : "E_DRAWING_NODE");
    assertThat(jdbc.queryForList("""
        SELECT DISTINCT p.specification FROM lp_price_prepare_item i
        JOIN lp_material_monthly_price p ON p.id=i.monthly_price_id
        WHERE i.oa_form_item_id=? AND i.material_code=? AND p.material_code=''
        """, String.class, item, purchase)).containsExactly(drawing);

    var saved = jjb.read(code, item, result.getCostVersionId()).sheet();
    assertThat(saved.rows()).filteredOn(row -> purchase.equals(row.code())).singleElement().satisfies(row -> {
      assertThat(row.displayCode()).isEqualTo(drawing);
      assertThat(row.unit()).isEqualTo("件");
      assertThat(row.priceSource()).isEqualTo("询价");
    });
    assertThat(saved.explanation().materials()).filteredOn(line -> drawing.equals(line.code()))
        .singleElement().satisfies(line -> {
          assertThat(line.unit()).isEqualTo("件");
          assertThat(line.formula()).contains("3.5×2=7");
          assertThat(line.prices()).singleElement().satisfies(price -> assertThat(price.materialCode()).isEqualTo(drawing));
        });
  }

  @Test void manualPurchasedItemWithNoArchiveUsesItsEnteredUnit() throws Exception {
    uploadUnmatched("PURCHASE");
    saveRequiredMaterialFees(true);
    String purchase = boms.read(product, null, ADMIN).bom().nodes().getFirst().resolvedMaterialCode();
    checkAndCost(Map.of(purchase, "6"));
    oneLine(purchase, "2", "12");
  }

  @Test void descriptionOnlyPurchasedPartCanBePricedApprovedAndCosted() throws Exception {
    uploadUnmatched("PURCHASE", "/", null);
    var part = boms.read(product, null, ADMIN).bom().nodes().getFirst();
    assertThat(part.selection().itemNo()).isEqualTo("样件 · " + code + "-材质");
    saveRequiredMaterialFees(true);
    checkAndCost(Map.of(part.resolvedMaterialCode(), "6"));
    oneLine(part.resolvedMaterialCode(), "2", "12");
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
