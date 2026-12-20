package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.service.MaterialMasterSyncService;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.service.QuoteEffectiveBomCostingService;
import com.sanhua.marketingcost.service.QuoteMonthCloseLocks;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.costing.ProductCostingContext;
import com.sanhua.marketingcost.service.ingest.QuoteBomStatusService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataQuoteSourceReader;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 重新取图只准备本产品的计价输入，保留已保存成本，正式核算由经办人发起。 */
@Service
public class DrawingRefreshPreparation {
  private static final String REFRESH = "DRAWING_REFRESH";
  private final QuoteCostingWorkspaceService workspaces;
  private final QuotePricingPeriod periods;
  private final QuoteMonthCloseLocks locks;
  private final QuoteBomStatusService bomStatus;
  private final QuoteEffectiveBomCostingService bom;
  private final MaterialMasterSyncService materials;
  private final QuotePricePrepareWorkbenchService prices;
  private final TechnicalDataQuoteSourceReader technical;

  public DrawingRefreshPreparation(QuoteCostingWorkspaceService workspaces, QuotePricingPeriod periods,
      QuoteMonthCloseLocks locks, QuoteBomStatusService bomStatus, QuoteEffectiveBomCostingService bom,
      MaterialMasterSyncService materials, QuotePricePrepareWorkbenchService prices,
      TechnicalDataQuoteSourceReader technical) {
    this.workspaces = workspaces;
    this.periods = periods;
    this.locks = locks;
    this.bomStatus = bomStatus;
    this.bom = bom;
    this.materials = materials;
    this.prices = prices;
    this.technical = technical;
  }

  private static boolean pending(QuoteCostingWorkspace workspace) {
    return workspace != null && REFRESH.equals(workspace.getStaleReasonCode());
  }

  boolean isRefreshing(ProductCostingContext scope) {
    return workspaces.find(scope.itemId(), scope.periodMonth()).filter(DrawingRefreshPreparation::pending).isPresent();
  }

  public static boolean hidesPreviousInputs(QuoteCostingWorkspace workspace) {
    return pending(workspace) || workspace != null && DrawingHierarchy.ERROR.equals(workspace.getStaleReasonCode());
  }

  private void requireOpen(ProductCostingContext scope) {
    String unit = scope.form().getBusinessUnitType();
    periods.requireActiveMonth(scope.periodMonth(), unit);
    locks.requireOpen(unit, scope.periodMonth(), scope.itemId());
  }

  void begin(ProductCostingContext scope) {
    requireOpen(scope);
    var workspace = workspaces.lockOrCreate(scope.oaNo(), scope.itemId(), scope.productCode(),
        scope.periodMonth(), scope.form().getBusinessUnitType());
    workspace.setWorkspaceStatus("WAIT_BOM");
    workspace.setCurrentStep("QUOTE_BOM");
    workspace.setCurrentBomBuildBatchId(null);
    workspace.setCurrentPrepareNo(null);
    workspace.setStaleReasonCode(REFRESH);
    workspace.setLastErrorStep("QUOTE_BOM");
    workspace.setLastErrorCode(REFRESH);
    workspace.setLastErrorMessage("正在重新获取电子图库，待新明细组树后检查价格");
    workspace.setGapCount(0);
    workspace.setCarriedForwardPriceCount(0);
    workspaces.update(workspace, workspace.getLockVersion());
  }

  @Transactional
  void awaiting(ProductCostingContext scope, String reason, String message) {
    var workspace = workspaces.lockOrCreate(scope.oaNo(), scope.itemId(), scope.productCode(),
        scope.periodMonth(), scope.form().getBusinessUnitType());
    if (!pending(workspace)) return;
    workspace.setLastErrorCode(reason);
    workspace.setLastErrorMessage(message);
    workspace.setGapCount(1);
    workspaces.update(workspace, workspace.getLockVersion());
  }

  /** 零差异直接到达这里，有差异由确认回传后同一个消费入口接续。 */
  void prepare(ProductCostingContext scope, ElectronicDrawingWorkflowOrchestrator.WorkflowResult result) {
    requireOpen(scope);
    String oaNo = scope.oaNo();
    Long itemId = scope.itemId();
    String month = scope.periodMonth();
    if (result.costingCanContinue()) bomStatus.checkItemForCostRun(oaNo, itemId, month);
    bom.prepareCurrent(oaNo, itemId);
    materials.syncProduct(oaNo, itemId, month);
    if (result.costingCanContinue()) {
      var request = new QuotePricePrepareGenerateRequest();
      request.setPeriodMonth(month);
      prices.generateForCosting(oaNo, itemId, request);
    }
    technical.afterCosting(scope);
  }
}
