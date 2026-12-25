package com.sanhua.marketingcost.dto.ingest;

import java.time.LocalDate;
import java.time.LocalDateTime;
import lombok.Data;

@Data
public class QuoteRequestListItemResponse {
  private Long id;
  private String oaNo;
  private String processCode;
  private String processName;
  private String sourceType;
  private String sourceSystem;
  private String quoteScenario;
  private String customer;
  private String salespersonName;
  private LocalDate applyDate;
  private String applicantUnit;
  private String applicantDept;
  private String applicantOffice;
  private Integer productCount;
  private com.sanhua.marketingcost.service.IncompleteQuoteRepricing.PreviousClose repricing;
  private String ingestStatus;
  private String classificationStatus;
  private String bomAggregateStatus;
  private String calcStatus;
  private Boolean calculable;
  private LocalDateTime ingestAt;
}
