package com.sanhua.marketingcost.dto.ingest;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.service.costing.CmsCostIssue;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.service.costing.ProductPropertyResolver;
import java.time.LocalDateTime;
import lombok.Data;

/** 详情页使用的轻量核算状态；不包含 BOM 行和价格明细。 */
@Data
public class QuoteCostingWorkspaceResponse {
  private static final ObjectMapper JSON = new ObjectMapper();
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

  public void setLastErrorMessage(String message) {
    this.lastErrorMessage = CmsCostIssue.display(message);
  }

  /** 仅在同一轮待办复核确认 OEM 或定制品后消除对应的旧分类缺项。 */
  public static void projectResolvedProfile(QuoteCostingWorkspace workspace, QuoteCostingWorkspaceResponse current,
      boolean oem) {
    if (workspace == null || current == null || !"WAIT_TECH_DATA".equals(current.workspaceStatus)
        || !"TECH_DATA_EFFECTIVE_VERSION_MISSING".equals(current.lastErrorCode)
        || current.lastErrorMessage == null || current.gapCount == null || current.gapCount < 1
        || workspace.getTechnicalCheckJson() == null || workspace.getTechnicalCheckFingerprint() == null) return;
    var reasons = new java.util.ArrayList<>(java.util.Arrays.asList(current.lastErrorMessage.split("；", -1)));
    try {
      var saved = JSON.readTree(workspace.getTechnicalCheckJson());
      var pending = saved.path("pending");
      var check = pending.path("check");
      if (pending.hasNonNull("dirty") || workspace.getOaFormItemId() == null || current.periodMonth == null
          || workspace.getOaFormItemId() != check.path("oaFormItemId").asLong()
          || !current.periodMonth.equals(check.path("accountingMonth").asText())
          || !workspace.getTechnicalCheckFingerprint().equals(check.path("fingerprint").asText())) return;
      for (var module : check.path("modules")) {
        if (!"PROFILE".equals(module.path("moduleType").asText()) || module.path("required").asBoolean(true)
            || !"AVAILABLE".equals(module.path("availability").asText())) continue;
        String source = module.path("sourceReference").asText();
        boolean resolved = oem ? ProductPropertyResolver.OEM_STANDARD_REFERENCE.equals(source)
            : "PRODUCT_PROPERTY_AVAILABLE".equals(module.path("reasonCode").asText())
                && ProductPropertyResolver.isImportedCustomProduct(source);
        if (!resolved) continue;
        // 仅移除原检查中这一项的完整原因，保留其他模块的提示。
        String originalReason = oem ? ProductPropertyCoefficients.MISSING_MESSAGE : null;
        for (var original : saved.path("check").path("modules")) {
          if ("PROFILE".equals(original.path("moduleType").asText()) && original.path("required").asBoolean()
              && "PRODUCT_PROPERTY_MISSING".equals(original.path("reasonCode").asText())) {
            originalReason = original.path("reason").asText();
            break;
          }
        }
        if (originalReason == null || !reasons.remove(originalReason)) return;
        current.gapCount--;
        current.lastErrorMessage = String.join("；", reasons);
        if (current.gapCount == 0 && reasons.isEmpty()) {
          current.workspaceStatus = "STALE";
          current.inputChanged = true;
          current.attentionCode = "INPUT_CHANGED";
          current.staleReasonCode = "SOURCE_CHANGED";
          current.lastErrorStep = null;
          current.lastErrorCode = null;
          current.lastErrorMessage = null;
        }
        return;
      }
    } catch (JsonProcessingException invalid) {
      // 无法核实旧记录时保留原提示，不能把复核失败当作已补齐。
    }
  }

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
