package com.sanhua.marketingcost.dto.quotecosting;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import java.util.List;
import lombok.Data;

@Data
public class QuotePriceTypeRecognitionSummaryResponse {
  private String oaNo;
  private Long oaFormItemId;
  private String productCode;
  private String periodMonth;
  private String bomBuildBatchId;
  private String status;
  private Integer totalCount;
  private Integer confirmedCount;
  private Integer gapCount;
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  private List<OutsourceScrapIssue> priceInputIssues = List.of();
  private String message;
}
