package com.sanhua.marketingcost.dto.technicaldata;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

public record TechnicalDataWorkbenchPageResponse(
    long total,
    int current,
    int size,
    boolean canViewSupplementOverview,
    Summary summary,
    List<TechnicalDataWorkbenchRowResponse> records,
    @JsonInclude(JsonInclude.Include.NON_NULL)
    Long returnItemId) {
  public record Summary(long total, long pending, long submitting, long submitted, long unassigned) {}
}
