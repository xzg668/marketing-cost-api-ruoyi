package com.sanhua.marketingcost.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.MissingNode;
import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPreparationPrice;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec;
import java.math.BigDecimal;

/** The selected quote's net weight is an explicit field, independent of the price formula. */
public record MakePartQuotedWeight(BigDecimal grams, String source) {
  private static final ObjectMapper JSON = new ObjectMapper();

  public static MakePartQuotedWeight read(MakePartMaterialPriceResolveResult price,
      MonthlyPriceDocumentCodec codec, ArchivedQuoteWeights archives) {
    if (price == null || !"OK".equals(price.getStatus()) || price.getEvidence() == null
        || price.getEvidence().inputSnapshotJson() == null) return null;
    try {
      var captured = codec.decode(price.getEvidence().inputSnapshotJson(), MonthlyPreparationPrice.class);
      var fact = JSON.readTree(captured.selection().fact().evidence().json());
      String kind = fact.path("sourceKind").asText();
      boolean linked = "LINKED".equals(kind) || "LINKED_LEGACY".equals(kind);
      boolean range = "RANGE_FACTOR".equals(kind) || "RANGE_LEGACY_FACTOR".equals(kind);
      if (!linked && !range) return null;
      JsonNode basis = fact.path("source");
      JsonNode selected = basis.path("selected");
      if (selected.isMissingNode()) selected = basis.path("selectedRule");
      String material = captured.request().materialCode();
      if (!material.equals(selected.path("materialCode").asText())) return null;

      String label = linked ? "SRM联动价表" : "SRM区间价表";
      if ("LINKED".equals(kind) && archives != null) {
        BigDecimal corrected = archives.correctedNetWeight(captured.request().family().businessUnitType(), selected);
        if (corrected != null) return new MakePartQuotedWeight(corrected, label);
      }
      JsonNode band = range ? selectedBand(basis) : selected;
      if (band.isMissingNode()) return null;
      JsonNode field = band.path("netWeight");
      BigDecimal grams = decimal(field);
      if (grams != null) return new MakePartQuotedWeight(grams, label);
      if (archives == null || (!field.isNull() && !field.isMissingNode())) return null;

      long batch = selected.path("sourceUploadBatchId").asLong();
      String sheet;
      int row;
      if (linked) {
        sheet = selected.path("sourceSheetName").asText();
        row = selected.path("sourceRowNumber").asInt();
      } else {
        JsonNode original = rangeMainRow(selected, band, material);
        sheet = original.path("sheet").asText();
        row = original.path("row").asInt();
      }
      var weight = archives.netWeight(batch, sheet, row, material, selected.path("supplierCode").asText());
      return weight == null ? null : new MakePartQuotedWeight(weight.grams(), label);
    } catch (java.io.IOException | IllegalArgumentException invalid) {
      return null;
    }
  }

  private static JsonNode selectedBand(JsonNode basis) {
    long id = basis.path("selectedBandId").asLong();
    if (id <= 0) id = basis.path("calculation").path("resultRefId").asLong();
    if (id > 0) {
      for (var band : basis.path("bands")) if (band.path("id").asLong() == id) return band;
    }
    return MissingNode.getInstance();
  }

  private static JsonNode rangeMainRow(JsonNode selected, JsonNode band, String material) throws java.io.IOException {
    String snapshot = selected.path("sourceInputSnapshotJson").asText("");
    String sheet = band.path("sourceSheetName").asText();
    String cell = band.path("sourceCellRef").asText();
    if (!snapshot.isBlank() && !sheet.isBlank() && !cell.isBlank()) {
      var rule = JSON.readTree(snapshot).path("sources").path(0);
      if (material.equals(rule.path("identity").path("materialCode").asText())) {
        for (var original : rule.path("bands")) {
          var address = original.path("address");
          if (sheet.equals(address.path("sheet").asText()) && cell.equals(address.path("cell").asText())) return rule;
        }
      }
    }
    return MissingNode.getInstance();
  }

  private static BigDecimal decimal(JsonNode value) {
    try {
      var number = new BigDecimal(value.asText().trim());
      return number.signum() < 0 ? null : number;
    } catch (NumberFormatException invalid) { return null; }
  }
}
