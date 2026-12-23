package com.sanhua.marketingcost.dto.quotecosting;

import java.math.BigDecimal;
import lombok.Data;

/** 产品级统一核算流水线结果；业务缺口作为结构化结果返回，不伪装成系统异常。 */
@Data
public class ProductCostingResult {
  private String oaNo;
  private Long oaFormItemId;
  private String productCode;
  private String periodMonth;
  private String pipelineStatus;
  private String blockingStatus;
  private String currentStep;
  private String errorCode;
  private String message;
  private Integer gapCount;
  private Integer warningCount;
  private String pricePrepareNo;
  private String sourceRevision;
  private Long costVersionId;
  private String costRunNo;
  private String versionNo;
  private BigDecimal totalCost;
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private QuoteCostRunWorkbenchResponse savedCostRun;
  private boolean reusedSuccess;
  @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
  private String monthlyPriceNotice;
  private boolean retryable;
  /** 保存本次检查的完整缺口，整单导出无需再次逐产品取价。 */
  private java.util.List<com.sanhua.marketingcost.entity.PricePrepareGap> priceGaps = java.util.List.of();
  private com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse technicalDataCheck;
}
