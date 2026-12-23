package com.sanhua.marketingcost.dto.quotecosting;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;

@Data
public class QuotePriceTypeRecognitionResponse {
  private String oaNo;
  private Long oaFormItemId;
  private String productCode;
  private String periodMonth;
  private String bomBuildBatchId;
  private QuotePriceTypeRecognitionSummary summary;
  /** 取价来源可查看，但这些计价缺项仍须到价格源维护处理。 */
  @JsonInclude(JsonInclude.Include.NON_EMPTY)
  private List<OutsourceScrapIssue> priceInputIssues = List.of();
  private List<QuotePriceTypeRecognitionRow> rows = new ArrayList<>();
}
