package com.sanhua.marketingcost.dto.quotecosting;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import lombok.Data;

@Data
public class QuotePriceTypeRecognitionRow {
  private String rowKey;
  private Integer level;
  private String objectType;
  private String materialCode;
  private String drawingNo;
  private String priceOrgCode;
  private String materialName;
  private String parentMaterialCode;
  private Long sourceBomRowId;
  private String sourceText;
  private BigDecimal quantity;
  private String priceType;
  private String priceTypeSource;
  private String typeStatus;
  private LocalDate effectiveFrom;
  private LocalDate effectiveTo;
  private String message;
  private Boolean outsourceProcessingFee;
  private Boolean nestedOutsourceProcessingFee;
  private BigDecimal processingFeeUnitPrice;
  private String processingFeeUnit;
  private com.sanhua.marketingcost.service.pricing.monthly.ProcessingFeePriceReview.Review processingFeeReview;
  private List<QuotePriceTypeRecognitionRow> children = new ArrayList<>();
}
