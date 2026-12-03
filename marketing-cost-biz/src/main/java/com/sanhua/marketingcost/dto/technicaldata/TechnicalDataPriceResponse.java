package com.sanhua.marketingcost.dto.technicaldata;

import java.util.List;
import java.util.Map;

public record TechnicalDataPriceResponse(Long taskId, Long productId, Integer expectedVersion,
    Long versionId, String versionStatus, String moduleStatus, boolean editable, boolean historical,
    @com.fasterxml.jackson.databind.annotation.JsonSerialize(using = TechnicalDataPriceContentSerializer.class)
    TechnicalDataSupplementContent.Prices content, TechnicalDataPriceRequirementsResponse requirements,
    List<TechnicalDataPriceOwner> owners, List<String> issues,
    List<TechnicalDataPricePublicationStatus> publications, Map<String, List<String>> issuesByItemKey) {
  public TechnicalDataPriceResponse(Long taskId, Long productId, Integer expectedVersion, Long versionId,
      String versionStatus, String moduleStatus, boolean editable, boolean historical,
      TechnicalDataSupplementContent.Prices content, TechnicalDataPriceRequirementsResponse requirements,
      List<TechnicalDataPriceOwner> owners, List<String> issues, List<TechnicalDataPricePublicationStatus> publications) {
    this(taskId, productId, expectedVersion, versionId, versionStatus, moduleStatus, editable, historical,
        content, requirements, owners, issues, publications, Map.of());
  }
}
