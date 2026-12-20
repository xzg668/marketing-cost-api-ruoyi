package com.sanhua.marketingcost.dto.technicaldata;

import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingSourceQuery.Assessment;
import java.math.BigDecimal;
import java.util.List;

public record TechnicalDataManufacturingResponse(Long productId, int expectedVersion, Long versionId,
    boolean editable, boolean historical, Assessment source,
    TechnicalDataSupplementContent.Manufacturing saved, List<String> issues,
    List<CalculationInput> calculationInputs,
    boolean bomComposed, String bomMessage,
    List<com.sanhua.marketingcost.service.technicaldata.TechnicalDataMaterialPriceQuery.PriceRequirement> priceRequirements,
    List<ReusedItem> reusedItems,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    List<ScrapMappingGap> scrapMappingGaps,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
    java.util.Map<String, BigDecimal> adoptedNetWeightsG) {
  public TechnicalDataManufacturingResponse(Long productId, int expectedVersion, Long versionId, boolean editable,
      boolean historical, Assessment source, TechnicalDataSupplementContent.Manufacturing saved, List<String> issues,
      List<CalculationInput> calculationInputs, boolean bomComposed, String bomMessage,
      List<com.sanhua.marketingcost.service.technicaldata.TechnicalDataMaterialPriceQuery.PriceRequirement> priceRequirements,
      List<ReusedItem> reusedItems) {
    this(productId, expectedVersion, versionId, editable, historical, source, saved, issues, calculationInputs,
        bomComposed, bomMessage, priceRequirements, reusedItems, List.of(), java.util.Map.of());
  }
  public record ScrapMappingGap(Long sourceNodeId, String drawingNo, String name, String materialNo,
      String materialBasis, boolean missing, Long noticeId, List<String> rejectedCandidates) {}
  public record ReusedItem(Long parentSourceNodeId, Long sourceProductId, String sourceProductCode,
      Long technicalVersionId, String sourceReference, String rawMaterialNo, String rawMaterialDrawingNo,
      String unit, BigDecimal grossWeightKg, BigDecimal netLengthMm, String rawMaterialName, String rawMaterialSpec,
      TechnicalDataSupplementContent.ManufacturingNodeEvidence evidence) {}
  public record CalculationInput(String parentSourceNodeId, String rawMaterialNo,
      BigDecimal grossWeightG, BigDecimal netWeightG, BigDecimal netLengthMm,
      BigDecimal purchasingQuantity, String purchasingUnit) {}
}
