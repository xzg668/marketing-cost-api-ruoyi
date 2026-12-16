package com.sanhua.marketingcost.dto.ingest;

import java.time.LocalDateTime;
import lombok.Data;

/** 详情页使用的轻量核算状态；不包含 BOM 行和价格明细。 */
@Data
public class QuoteCostingWorkspaceResponse {
  private String productCode;
  private String periodMonth;
  private String workspaceStatus;
  private String currentStep;
  private Boolean inputChanged;
  private String attentionCode;
  private Integer gapCount;
  private Integer carriedForwardPriceCount;
  private String staleReasonCode;
  private String lastErrorStep;
  private String lastErrorCode;
  private String lastErrorMessage;
  private String currentBomBuildBatchId;
  private String currentPrepareNo;
  private Long currentCostVersionId;
  private Long lastTaskId;
  private Integer lockVersion;
  private LocalDateTime lastCheckedAt;

  /** 旧的无 BOM / 取图失败仅留在原记录，当前整机取价只提示重新核算。 */
  public static void projectCompressor(QuoteBomStatusItemResponse bom, QuoteCostingWorkspaceResponse current) {
    if (bom != null && !com.sanhua.marketingcost.service.costing.QuoteItemOem.COMPRESSOR.equals(bom.getBomSource())) {
      bom.setErrorMessage(null);
      bom.setBomStatus("NOT_CHECKED");
    }
    if (current == null || !"WAIT_BOM".equals(current.workspaceStatus)) return;
    current.workspaceStatus = "STALE";
    current.inputChanged = true;
    current.currentStep = "PRICE_PREPARE";
    current.attentionCode = "INPUT_CHANGED";
    current.staleReasonCode = "SOURCE_CHANGED";
    current.gapCount = 0;
    current.lastErrorStep = null;
    current.lastErrorCode = null;
    current.lastErrorMessage = null;
  }
}
