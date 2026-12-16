package com.sanhua.marketingcost.service;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.service.pricing.PriceResolveEvidence;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.Test;

class MakePartQuotedWeightTest {
  final ObjectMapper json = new ObjectMapper();
  final MonthlyPriceDocumentCodec codec = new MonthlyPriceDocumentCodec(json);

  @Test void correctedGramsOverrideOnlyTheExactSelectedMonthlyQuote() throws Exception {
    var mapper = org.mockito.Mockito.mock(com.sanhua.marketingcost.mapper.PriceLinkedItemMapper.class);
    var row = new com.sanhua.marketingcost.entity.PriceLinkedItem();
    row.setId(8332L); row.setMaterialCode("201502458"); row.setOrgCode("210");
    row.setPricingMonth("2026-11"); row.setSupplierCode("S001324"); row.setNetWeight(new BigDecimal("12.3"));
    var archives = new ArchivedQuoteWeights(null, mapper);
    org.mockito.Mockito.when(mapper.correctedWeights("COMMERCIAL", Set.of(8332L))).thenReturn(List.of(row));
    var source = json.createObjectNode();
    var selected = source.putObject("selected").put("id",8332).put("materialCode","201502458")
        .put("pricingMonth","2026-11").put("orgCode","210").put("supplierCode","S001324").put("netWeight","11.3");
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, archives).grams()).isEqualByComparingTo("12.3");
    assertThat(MakePartQuotedWeight.read(price("LINKED_LEGACY", source), codec, archives).grams()).isEqualByComparingTo("11.3");
    for (String field : List.of("supplierCode", "pricingMonth", "orgCode", "id")) {
      var saved = selected.get(field);
      selected.put(field, "999");
      assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, archives).grams()).isEqualByComparingTo("11.3");
      selected.set(field, saved);
    }
  }

  @Test void missingWeightDoesNotReadPriceFormulaOrOtherSupplierCandidates() throws Exception {
    var selected = json.createObjectNode().put("materialCode", "201502458");
    selected.put("sourceInputSnapshotJson", """
        {"rule":{"sourceFormula":"ROUND((A285*0.75+M285),4)*($L$285)/1000/1.13",
          "compiled":{"sources":[
            {"address":{"cell":"L285","sheet":"Sheet1"},"rawValue":"298.14"},
            {"address":{"cell":"M285","sheet":"Sheet1"},"rawValue":"3.8"}]}}}
        """);
    com.fasterxml.jackson.databind.node.ObjectNode source = json.createObjectNode().set("selected", selected);
    source.putArray("candidates").addObject().put("netWeight", "999");
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, null)).isNull();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"L285", "Sheet1!L285", "'Sheet1'!$L$285", "(Sheet1!$L$285)"})
  void priceFormulaReferencesDoNotEstablishWeightEvenOnSameSheet(String reference) throws Exception {
    var original = json.createObjectNode();
    var rule = original.putObject("rule").put("sheet", "Sheet1").put("sourceFormula", "A1*"+reference+"/1000/1.13");
    var input = rule.putObject("compiled").putArray("sources").addObject().put("rawValue", "298.14");
    input.putObject("address").put("cell", "L285").put("sheet", "Sheet1");
    var source = json.createObjectNode();
    source.putObject("selected").put("materialCode", "201502458").put("sourceInputSnapshotJson", json.writeValueAsString(original));
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, null)).isNull();
  }

  @Test void rangeUsesOnlySelectedBandAndZeroIsValid() throws Exception {
    for (String grams : List.of("298.14", "0")) {
      var source = json.createObjectNode().put("selectedBandId", 7);
      source.putObject("selected").put("materialCode", "201502458");
      source.putArray("bands").addObject().put("id", 6).put("netWeight", "999");
      source.withArray("bands").addObject().put("id", 7).put("netWeight", grams);
      var weight = MakePartQuotedWeight.read(price("RANGE_FACTOR", source), codec, null);
      assertThat(weight.grams()).isEqualByComparingTo(grams);
      assertThat(weight.source()).isEqualTo("SRM区间价表");
    }
  }

  @Test void rangeBandPriceFormulaDoesNotEstablishWeight() throws Exception {
    var source = json.createObjectNode().put("selectedBandId", 7);
    source.putObject("selected").put("materialCode", "201502458").put("sourceInputSnapshotJson", """
        {"sources":[{"bands":[{"address":{"cell":"H8","sheet":"矩阵"},
          "source":{"formula":"A8*L8/1000"},
          "compiled":{"sources":[{"address":{"cell":"L8","sheet":"矩阵"},"rawValue":"301.5"}]}},
          {"address":{"cell":"I8","sheet":"矩阵"},
          "source":{"formula":"A8*M8/1000"},
          "compiled":{"sources":[{"address":{"cell":"M8","sheet":"矩阵"},"rawValue":"999"}]}}]}]}
        """);
    source.putArray("bands").addObject().put("id", 7).put("sourceCellRef", "H8").put("sourceSheetName", "矩阵");
    assertThat(MakePartQuotedWeight.read(price("RANGE_FACTOR", source), codec, null)).isNull();
  }

  @Test void missingNegativeUnknownAndWrongMaterialDoNotBorrowWeight() throws Exception {
    for (String kind : List.of("LINKED", "RANGE_FACTOR", "FIXED")) {
      var source = json.createObjectNode();
      source.putObject("selected").put("materialCode", "201502458").put("netWeight", "-1");
      assertThat(MakePartQuotedWeight.read(price(kind, source), codec, null)).isNull();
      source.withObject("/selected").put("materialCode", "OTHER").put("netWeight", "298.14");
      assertThat(MakePartQuotedWeight.read(price(kind, source), codec, null)).isNull();
    }
    assertThat(MakePartQuotedWeight.read(null, codec, null)).isNull();
  }

  @Test void duplicateConversionsCannotBeGuessedAsWeight() throws Exception {
    var source = json.createObjectNode();
    source.putObject("selected").put("materialCode", "201502458")
        .put("sourceInputSnapshotJson", """
        {"rule":{"sourceFormula":"A1*L1/1000+X1*M1/1000", "compiled":{"sources":[
          {"address":{"cell":"L1"},"rawValue":"298.14"},
          {"address":{"cell":"M1"},"rawValue":"88000"}]}}}
        """);
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, null)).isNull();
  }

  @Test void readsExactArchivedWeightHeadingAndValidatesDigest() throws Exception {
    var mapper = org.mockito.Mockito.mock(com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.class);
    var batch = new com.sanhua.marketingcost.entity.FactorUploadBatch();
    try (var workbook = new org.apache.poi.hssf.usermodel.HSSFWorkbook();
        var output = new java.io.ByteArrayOutputStream()) {
      var sheet = workbook.createSheet("报价");
      var headers = sheet.createRow(0);
      String[] labels = {"物料代码", "供应商代码", "废料单价", "净重(kg)", "下料重(g)", "单价"};
      for (int i = 0; i < labels.length; i++) headers.createCell(i).setCellValue(labels[i]);
      var row = sheet.createRow(1);
      row.createCell(0).setCellValue("201502458");
      row.createCell(1).setCellValue("A");
      row.createCell(2).setCellValue(8.016239);
      row.createCell(3).setCellValue("0.0853");
      row.createCell(4).setCellValue(118.67);
      row.createCell(5).setCellFormula("8*C2/1000");
      workbook.write(output);
      batch.setSourceWorkbook(output.toByteArray());
    }
    batch.setFileSha256(java.util.HexFormat.of().formatHex(
        java.security.MessageDigest.getInstance("SHA-256").digest(batch.getSourceWorkbook())));
    org.mockito.Mockito.when(mapper.findSourceWorkbook(32L)).thenReturn(batch);
    var source = json.createObjectNode();
    var selected = source.putObject("selected").put("materialCode", "201502458").put("supplierCode", "A")
        .put("sourceUploadBatchId", 32).put("sourceSheetName", "报价").put("sourceRowNumber", 2);
    var archives = new ArchivedQuoteWeights(mapper, org.mockito.Mockito.mock(com.sanhua.marketingcost.mapper.PriceLinkedItemMapper.class));
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, archives).grams()).isEqualByComparingTo("85.3");
    selected.put("supplierCode", "B");
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, archives)).isNull();
    selected.put("supplierCode", "A");
    batch.setFileSha256("invalid");
    assertThat(MakePartQuotedWeight.read(price("LINKED", source), codec, new ArchivedQuoteWeights(mapper, org.mockito.Mockito.mock(com.sanhua.marketingcost.mapper.PriceLinkedItemMapper.class)))).isNull();
  }

  MakePartMaterialPriceResolveResult price(String kind, com.fasterxml.jackson.databind.node.ObjectNode source) throws Exception {
    var snapshot = json.createObjectNode().put("sourceKind", kind).set("source", source);
    var request = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.of(2026,11),
        "COMMERCIAL", "201502458", null, "只", "CNY", TaxBasis.EXCLUDED, null),
        "210", NonCuConditions.empty(), BigDecimal.ONE);
    var fact = PriceFact.normal(BigDecimal.TEN, SourceEvidence.ofJson(json.writeValueAsString(snapshot)), Set.of());
    var selection = new Selection(42L, new MonthlyPriceCoverage(Set.of("210"), QuantityInterval.all(), ConditionDomain.any()), fact);
    var result = MakePartMaterialPriceResolveResult.ok("201502458", "NORMAL", BigDecimal.TEN, null, null);
    result.setEvidence(new PriceResolveEvidence(42L, null, null, null, null, null, null, null,
        false, null, codec.encode(MonthlyPreparationPrice.read(new QuotationPriceSession.Value(
            request, selection, BigDecimal.TEN, BigDecimal.TEN)))));
    return result;
  }
}
