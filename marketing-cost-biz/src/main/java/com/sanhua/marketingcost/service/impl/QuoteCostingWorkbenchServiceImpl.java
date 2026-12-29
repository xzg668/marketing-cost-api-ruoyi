package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.ingest.QuoteBomStatusItemResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteCostingWorkspaceResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomCostingBuildResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteProductBomPreparationPreview;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunSummaryResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchBomRowResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchHeaderResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchItemResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchRollupComponentResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchTabResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkflowStatusResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareSummaryResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionSummaryResponse;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.BomCostingRowSubRef;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteBomStatus;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.enums.QuoteBomStatusCode;
import com.sanhua.marketingcost.enums.QuoteCostRunStatus;
import com.sanhua.marketingcost.mapper.BomCostingRowMapper;
import com.sanhua.marketingcost.mapper.BomCostingRowSubRefMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteBomStatusMapper;
import com.sanhua.marketingcost.mapper.QuoteCostingWorkbenchSummaryMapper;
import com.sanhua.marketingcost.service.QuoteCostRunVersionInvalidationService;
import com.sanhua.marketingcost.service.CostInputRevisionService;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.QuoteCostingWorkbenchService;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.service.QuoteEffectiveBomCostingService;
import com.sanhua.marketingcost.service.QuotePriceTypeRecognitionService;
import com.sanhua.marketingcost.service.QuoteProductBomPreparationService;
import com.sanhua.marketingcost.service.concurrent.RetryOnConcurrency;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingRefreshPreparation;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingHierarchy;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingCostingFallbackService;
import com.sanhua.marketingcost.service.ingest.QuoteBomStatusService;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

@Service
public class QuoteCostingWorkbenchServiceImpl implements QuoteCostingWorkbenchService {
  @org.springframework.beans.factory.annotation.Autowired
  private QuoteModelBomProducts modelProducts;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.costing.QuoteItemOemStore oem;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy workflowAccess;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.QuoteMonthCloseLocks monthLocks;

  private final QuotePricingPeriod pricingPeriods;

  private static final String TAB_READY = "READY";
  private static final String TAB_PENDING = "PENDING";
  private static final String TAB_BLOCKED = "BLOCKED";
  private static final String TAB_PARTIAL = "PARTIAL";
  private static final String TAB_DONE = "DONE";
  private static final String TAB_STALE = "STALE";

  private final OaFormMapper oaFormMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final QuoteBomStatusMapper quoteBomStatusMapper;
  private final BomCostingRowMapper bomCostingRowMapper;
  private final BomCostingRowSubRefMapper bomCostingRowSubRefMapper;
  private final MaterialMasterRawMapper materialMasterRawMapper;
  private final QuoteCostingWorkbenchSummaryMapper workbenchSummaryMapper;
  private final QuoteProductBomPreparationService bomPreparationService;
  private final QuoteEffectiveBomCostingService effectiveBomCostingService;
  private final QuoteCostingWorkspaceService workspaceService;
  private final QuoteCostRunVersionInvalidationService costRunVersionInvalidationService;
  private final QuoteBomStatusService quoteBomStatusService;
  private final QuotePriceTypeRecognitionService priceTypeRecognitionService;
  private final ElectronicDrawingCostingFallbackService electronicDrawingFallbackService;
  private final CostInputRevisionService inputRevisions;
  private final TransactionTemplate transaction;

  public QuoteCostingWorkbenchServiceImpl(
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      QuoteBomStatusMapper quoteBomStatusMapper,
      BomCostingRowMapper bomCostingRowMapper,
      BomCostingRowSubRefMapper bomCostingRowSubRefMapper,
      MaterialMasterRawMapper materialMasterRawMapper,
      QuoteCostingWorkbenchSummaryMapper workbenchSummaryMapper,
      QuoteProductBomPreparationService bomPreparationService,
      QuoteEffectiveBomCostingService effectiveBomCostingService,
      QuoteCostingWorkspaceService workspaceService,
      QuoteCostRunVersionInvalidationService costRunVersionInvalidationService,
      QuoteBomStatusService quoteBomStatusService,
      QuotePriceTypeRecognitionService priceTypeRecognitionService,
      ElectronicDrawingCostingFallbackService electronicDrawingFallbackService,
      CostInputRevisionService inputRevisions, PlatformTransactionManager transactionManager,
      QuotePricingPeriod pricingPeriods) {
    this.pricingPeriods = pricingPeriods;
    this.oaFormMapper = oaFormMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.quoteBomStatusMapper = quoteBomStatusMapper;
    this.bomCostingRowMapper = bomCostingRowMapper;
    this.bomCostingRowSubRefMapper = bomCostingRowSubRefMapper;
    this.materialMasterRawMapper = materialMasterRawMapper;
    this.workbenchSummaryMapper = workbenchSummaryMapper;
    this.bomPreparationService = bomPreparationService;
    this.effectiveBomCostingService = effectiveBomCostingService;
    this.workspaceService = workspaceService;
    this.costRunVersionInvalidationService = costRunVersionInvalidationService;
    this.quoteBomStatusService = quoteBomStatusService;
    this.priceTypeRecognitionService = priceTypeRecognitionService;
    this.electronicDrawingFallbackService = electronicDrawingFallbackService;
    this.inputRevisions = inputRevisions;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  @Override
  @Transactional(readOnly = true)
  public QuoteCostingWorkbenchResponse getWorkbench(String oaNo, Long oaFormItemId) {
    OaForm form = requireForm(oaNo);
    OaFormItem item = requireItem(form, oaFormItemId);
    var match = modelProducts != null && QuoteModelBomProducts.modelOnly(item)
        ? modelProducts.inspect(form, item, pricingPeriods.currentMonth(form.getBusinessUnitType())) : null;
    if (match != null && match.selected() != null) item = modelProducts.project(item, match);
    String productCode = QuoteProductIdentityUtils.resolveCostingCode(item);
    if (productCode == null) {
      throw new QuoteIngestException("当前产品行料号、型号和图号均为空，无法发起核算");
    }

    QuoteBomStatus status = latestBomStatus(form.getOaNo(), item.getId());
    String periodMonth = resolvePeriodMonth(form, status, item.getId(), productCode);
    QuoteCostingWorkspace workspace = workspaceService.find(item.getId(), periodMonth).orElse(null);
    List<BomCostingRow> rows = DrawingRefreshPreparation.hidesPreviousInputs(workspace)
        ? List.of() : loadSnapshot(form.getOaNo(), item.getId(), productCode, periodMonth);
    String buildBatchId = latestBuildBatchId(rows);
    var response = buildWorkbenchResponse(
        form, item, status, productCode, periodMonth, rows, false, buildBatchId, workspace);
    response.setModelBomMatch(match);
    return response;
  }

  @Override
  @Transactional(readOnly = true)
  public QuoteCostingWorkbenchResponse readCostingBom(String oaNo, Long itemId, String productCode, String month) {
    OaForm form = requireForm(oaNo);
    OaFormItem item = requireItem(form, itemId);
    var status = latestBomStatus(form.getOaNo(), itemId);
    var workspace = workspaceService.find(itemId, month).orElse(null);
    List<BomCostingRow> rows = DrawingRefreshPreparation.hidesPreviousInputs(workspace)
        ? List.of() : loadSnapshot(form.getOaNo(), itemId, productCode, month);
    return costingBomResponse(item, month, status, rows, workspace);
  }

  private QuoteCostingWorkbenchResponse costingBomResponse(OaFormItem item, String month,
      QuoteBomStatus status, List<BomCostingRow> rows, QuoteCostingWorkspace workspace) {
    var workflow = new QuoteCostingWorkflowStatusResponse();
    workflow.setQuoteBomStatus(quoteBomStatus(rows, workspace));
    var response = new QuoteCostingWorkbenchResponse();
    response.setWorkflowStatus(workflow);
    response.setBomStatus(toBomStatus(item, status, month));
    return response;
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=true)
  public void prepareModelProduct(String oaNo, Long itemId, String month, String model, String code) {
    oaFormItemMapper.selectForCostingWrite(itemId);
    var form = requireForm(oaNo);
    var item = requireItem(form, itemId);
    String unit = com.sanhua.marketingcost.security.BusinessUnitContext.getCurrentBusinessUnitType();
    if (!com.sanhua.marketingcost.security.BusinessUnitContext.isAdmin() && !Objects.equals(unit, form.getBusinessUnitType()))
      throw new QuoteIngestException("无权选择此报价单的成品");
    workflowAccess.requireCosting(form.getId());
    workflowAccess.requireItemOpen(form.getId(), itemId);
    pricingPeriods.requireActiveMonth(month, form.getBusinessUnitType());
    monthLocks.requireOpen(form.getBusinessUnitType(), month, itemId);
    var match = modelProducts.inspect(form, item, month);
    if (match == null || !Objects.equals(model, match.model())) throw new QuoteIngestException("报价来源已变化，请刷新");
    var workspace = workspaceService.find(itemId, month).orElse(null);
    boolean prepared = workspace != null && Objects.equals(code, workspace.getProductCode())
        && workspace.getCurrentBomBuildBatchId() != null;
    modelProducts.adopt(itemId, match, code);
    if (prepared) return;
    var checked = quoteBomStatusService.checkItemForCostRun(oaNo, itemId, month);
    if (!isCostReadyBomStatus(checked.getBomStatus())) throw new QuoteIngestException("所选成品 " + code + " 的当前 U9 BOM 未就绪：" + Objects.toString(checked.getErrorMessage(), checked.getBomStatus()));
    var preparation = bomPreparationService.prepareByOaFormItem(itemId, CostPricingPeriodUtils.currentPricingDate(), month);
    if (!preparation.ready()) throw new QuoteIngestException("所选成品未能准备报价物料：" + String.join("；", preparation.gapMessages()));
    effectiveBomCostingService.prepareCurrent(oaNo, itemId);
  }

  @Override
  @RetryOnConcurrency
  public QuoteCostingWorkbenchResponse launchWorkbench(String oaNo, Long oaFormItemId) {
    return launch(oaNo, oaFormItemId, true);
  }

  @Override
  @RetryOnConcurrency
  public QuoteCostingWorkbenchResponse launchCostingBom(String oaNo, Long oaFormItemId) {
    return launch(oaNo, oaFormItemId, false);
  }

  private QuoteCostingWorkbenchResponse launch(String oaNo, Long oaFormItemId, boolean includePage) {
    // NEVER 也会建立空事务同步作用域，导致 MyBatis 在阶段间复用旧查询结果。
    // 入口只检查事务边界；每个读写阶段由 TransactionTemplate 独立提交和释放会话。
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("核算工作台必须在外层写事务提交后启动");
    }
    Launch launch = Objects.requireNonNull(transaction.execute(status -> beginLaunch(oaNo, oaFormItemId)));
    ElectronicDrawingCostingFallbackService.AttemptResult electronic = null;
    QuoteBomStatusItemResponse checked = launch.checked();
    if (checked != null && QuoteBomStatusCode.NO_BOM.getCode().equals(checked.getBomStatus())) {
      electronic = electronicDrawingFallbackService.attempt(launch.form(), launch.item(), launch.month());
    } else if (checked != null && Set.of("ELECTRONIC_DRAWING_EXCEL", "ELECTRONIC_DRAWING_PDF", "ELECTRONIC_DRAWING_BOM")
        .contains(checked.getBomSource() == null ? "" : checked.getBomSource())) {
      // 月度图库明细可共享，计价树、技术补录和价格仍须绑定到本报价产品。
      electronic = electronicDrawingFallbackService.attempt(launch.form(), launch.item(), launch.month());
    }
    var result = electronic;
    return transaction.execute(status -> finishLaunch(launch, result, includePage));
  }

  private Launch beginLaunch(String oaNo, Long itemId) {
    oaFormItemMapper.selectForCostingWrite(itemId);
    OaForm form = requireForm(oaNo);
    OaFormItem item = requireItem(form, itemId);
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, pricingPeriods.currentMonth(form.getBusinessUnitType()));
    String productCode = QuoteProductIdentityUtils.resolveCostingCode(item);
    if (productCode == null) throw new QuoteIngestException("当前产品行料号、型号和图号均为空，无法发起核算");
    String month = pricingPeriods.currentMonth(form.getBusinessUnitType());
    costRunVersionInvalidationService.invalidateProduct(form.getOaNo(), item.getId(), productCode, month);
    var checked = quoteBomStatusService.checkItemForCostRun(form.getOaNo(), item.getId(), month);
    return new Launch(form, item, productCode, month, checked, quoteInputs(form, item));
  }

  private QuoteCostingWorkbenchResponse finishLaunch(Launch launch,
      ElectronicDrawingCostingFallbackService.AttemptResult electronic, boolean includePage) {
    oaFormItemMapper.selectForCostingWrite(launch.item().getId());
    OaForm form = requireForm(launch.form().getOaNo());
    OaFormItem item = requireItem(form, launch.item().getId());
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, launch.month());
    if (!launch.inputs().equals(quoteInputs(form, item))) {
      throw new QuoteIngestException("取图期间报价产品已变化，已保留原取图任务，请刷新后按当前产品继续");
    }
    String productCode = launch.productCode();
    String periodMonth = launch.month();
    QuoteBomStatusItemResponse checked = launch.checked();
    boolean generated = false;
    boolean drawingDraftReady = electronic != null && electronic.attempted()
        && com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage.COMPOSED.equals(electronic.stage());
    String buildBatchId = null;
    if (electronic != null && electronic.costingCanContinue()) {
      checked = quoteBomStatusService.checkItemForCostRun(form.getOaNo(), item.getId(), periodMonth);
    }
    if (drawingDraftReady) {
      // 草稿只形成计价对象/缺价检查；正式核算仍由有效技术资料门槛拦截。
      QuoteBomCostingBuildResponse build =
          effectiveBomCostingService.prepareCurrent(form.getOaNo(), item.getId());
      generated = true;
      buildBatchId = build.buildBatchId();
    } else if ((electronic == null || !electronic.attempted() || electronic.costingCanContinue())
        && isCostReadyBomStatus(checked == null ? null : checked.getBomStatus())) {
      QuoteProductBomPreparationPreview preparation =
          bomPreparationService.prepareByOaFormItem(
              item.getId(), CostPricingPeriodUtils.currentPricingDate());
      if (preparation != null && preparation.ready()) {
        QuoteBomCostingBuildResponse build =
            effectiveBomCostingService.prepareCurrent(form.getOaNo(), item.getId());
        generated = true;
        buildBatchId = build == null ? null : build.buildBatchId();
      } else {
        markWaitingForBom(form, item, productCode, periodMonth, null);
      }
    } else {
      String message = electronic != null && electronic.attempted() ? electronic.message() : null;
      markWaitingForBom(form, item, productCode, periodMonth, message);
      if (StringUtils.hasText(message)) {
        quoteBomStatusMapper.update(null, Wrappers.<QuoteBomStatus>lambdaUpdate()
            .eq(QuoteBomStatus::getOaNo, form.getOaNo())
            .eq(QuoteBomStatus::getOaFormItemId, item.getId())
            .set(QuoteBomStatus::getErrorMessage, message));
      }
    }

    QuoteBomStatus status = latestBomStatus(form.getOaNo(), item.getId());
    QuoteCostingWorkspace workspace = workspaceService.find(item.getId(), periodMonth).orElse(null);
    List<BomCostingRow> rows = DrawingRefreshPreparation.hidesPreviousInputs(workspace)
        ? List.of() : loadSnapshot(form.getOaNo(), item.getId(), productCode, periodMonth);
    if (!includePage) return costingBomResponse(item, periodMonth, status, rows, workspace);
    return buildWorkbenchResponse(
        form, item, status, productCode, periodMonth, rows, generated, buildBatchId, workspace);
  }

  private QuoteInputs quoteInputs(OaForm form, OaFormItem item) {
    return new QuoteInputs(form.getId(), form.getOaNo(), form.getBusinessUnitType(),
        item.getOaFormId(), item.getBusinessUnitType(), item.getMaterialNo(), item.getSunlModel(),
        item.getCustomerDrawing(), item.getProductName(), item.getSpec(), item.getCustomerCode(),
        item.getPackageMethod(), item.getPackageType(), item.getUpdatedAt());
  }

  private record Launch(OaForm form, OaFormItem item, String productCode, String month,
      QuoteBomStatusItemResponse checked, QuoteInputs inputs) {}

  private record QuoteInputs(Long formId, String oaNo, String formBusinessUnit, Long itemFormId,
      String itemBusinessUnit, String materialNo, String model, String drawingNo, String productName,
      String specification, String customerCode, String packagingMethod, String packagingType,
      LocalDateTime updatedAt) {}

  private QuoteCostingWorkbenchResponse buildWorkbenchResponse(
      OaForm form,
      OaFormItem item,
      QuoteBomStatus status,
      String productCode,
      String periodMonth,
      List<BomCostingRow> rows,
      boolean generated,
      String buildBatchId,
      QuoteCostingWorkspace workspace) {
    // Old private checks may have left a preparation pointer. Project it as pending;
    // keep the stored workspace and every historical cost intact.
    if (rows.isEmpty() && workspace != null && StringUtils.hasText(workspace.getCurrentBomBuildBatchId())
        && bomCostingRowMapper.hasUnsubmittedTechnicalBatch(workspace.getCurrentBomBuildBatchId())) {
      var pending = new QuoteCostingWorkspace();
      org.springframework.beans.BeanUtils.copyProperties(workspace,pending);
      pending.setWorkspaceStatus("WAIT_TECH_DATA");pending.setCurrentStep("QUOTE_BOM");
      pending.setCurrentBomBuildBatchId(null);pending.setCurrentPrepareNo(null);pending.setGapCount(1);
      pending.setLastErrorStep("QUOTE_BOM");pending.setLastErrorCode("TECHNICAL_BOM_NOT_SUBMITTED");
      pending.setLastErrorMessage("完整BOM尚未提交生效，请完成技术补录后核算");
      workspace=pending;
    }
    // 退回修订尚待重新发布。这里仅读取工作台，不能拿上一版结算行预览本轮价格。
    boolean pendingDrawing = !generated && workspace != null && TAB_DONE.equals(quoteBomStatus(rows, workspace))
        && bomCostingRowMapper.hasPendingDrawingRevision(item.getId(), periodMonth);
    if (pendingDrawing) {
      var revised = new QuoteCostingWorkspace();
      org.springframework.beans.BeanUtils.copyProperties(workspace, revised);
      revised.setWorkspaceStatus(TAB_STALE);
      workspace = revised;
    }
    QuotePriceTypeRecognitionSummaryResponse latestPriceTypeRecognition =
        automaticPriceTypeSummary(form, item, productCode, periodMonth, rows, workspace);
    QuotePricePrepareSummaryResponse latestPricePrepare =
        currentPricePrepare(form, item, productCode, periodMonth, workspace);
    QuoteCostRunSummaryResponse latestCostRun =
        workbenchSummaryMapper.selectLatestCostRun(
            form.getOaNo(), item.getId(), productCode, periodMonth);
    QuoteCostingWorkflowStatusResponse workflowStatus =
        workflowStatus(
            rows, workspace, latestPriceTypeRecognition, latestPricePrepare, latestCostRun);

    QuoteCostingWorkbenchResponse response = new QuoteCostingWorkbenchResponse();
    response.setHeader(toHeader(form, periodMonth));
    response.setItem(toItem(item));
    var option = oem == null ? null : oem.forItem(item.getId());
    response.getItem().setOemCompressor(option != null && oem.directPurchase(form, item, option));
    response.setBomStatus(toBomStatus(item, status, periodMonth));
    response.setPeriodMonth(periodMonth);
    response.setWorkflowStatus(workflowStatus);
    response.setSnapshotGenerated(generated);
    response.setBuildBatchId(firstText(buildBatchId, latestBuildBatchId(rows)));
    response.setCostingWorkspace(toWorkspaceResponse(workspace));
    QuoteCostingWorkspaceResponse.projectResolvedProfile(workspace, response.getCostingWorkspace(),
        option != null && option.enabled());
    if (response.getItem().isOemCompressor()) {
      QuoteCostingWorkspaceResponse.projectCompressor(response.getBomStatus(), response.getCostingWorkspace());
      if (workspace != null && "WAIT_BOM".equals(workspace.getWorkspaceStatus())) {
        workflowStatus.setOverallStatus(TAB_STALE);
        workflowStatus.setQuoteBomStatus(TAB_STALE);
        workflowStatus.setCurrentBlockedStep("PRICE_PREPARE");
      }
    }
    response.setLatestPriceTypeRecognition(latestPriceTypeRecognition);
    response.setLatestPricePrepare(latestPricePrepare);
    response.setLatestCostRun(latestCostRun);
    // 旧批次中的回收行仍属于原成本。当前委外件未确定回收依据时，不把旧负数当作本次用量。
    if (latestPriceTypeRecognition != null && !latestPriceTypeRecognition.getPriceInputIssues().isEmpty()) {
      var issues = latestPriceTypeRecognition.getPriceInputIssues();
      rows = rows.stream().filter(row -> !"BYPRODUCT_EXTRA".equals(row.getSettlementRowType())
          || issues.stream().noneMatch(issue -> issue.parentCode().equals(row.getParentCode()))).toList();
    }
    response.setBomRows(toBomRows(rows));
    // 修订中没有可供比对的本轮正式输入，保留上次核算和当前图库的查看入口。
    if (!pendingDrawing) reflectChangedInputs(form, item, periodMonth, workspace, response);
    response.setTabs(tabs(workflowStatus));
    return response;
  }

  /** 读取时核对当前修订，只投影待重算状态；已确认版本和工作区原记录保持不变。 */
  private void reflectChangedInputs(OaForm form, OaFormItem item, String month,
      QuoteCostingWorkspace workspace, QuoteCostingWorkbenchResponse response) {
    if (workspace == null || com.sanhua.marketingcost.service.QuoteCostingStateProjection.hasCurrentAttemptState(workspace.getWorkspaceStatus())) return;
    String captured = firstText(workspace.getLastSuccessSourceRevision(), workspace.getSourceRevision());
    if (!StringUtils.hasText(captured)) return;
    String currentRevision;
    try {
      currentRevision = inputRevisions.currentRevision(form, item, month);
      if (captured.equals(currentRevision)) return;
    } catch (EffectiveTechnicalDataException missing) {
      if (!List.of("TECH_DATA_EFFECTIVE_VERSION_MISSING", "TECH_DATA_TASK_NOT_SUBMITTED",
          "TECH_DATA_APPROVAL_REQUIRED").contains(missing.errorCode()))
        throw missing;
      var view = response.getCostingWorkspace();
      view.setWorkspaceStatus("WAIT_TECH_DATA");
      view.setCurrentStep("TECHNICAL_DATA");
      view.setLastErrorStep("TECHNICAL_DATA");
      view.setLastErrorCode(missing.errorCode());
      view.setLastErrorMessage(missing.getMessage());
      var workflow = response.getWorkflowStatus();
      workflow.setCurrentBlockedStep("TECHNICAL_DATA");
      workflow.setCostRunStatus(TAB_BLOCKED);
      workflow.setOverallStatus(TAB_BLOCKED);
      return;
    }
    var view = response.getCostingWorkspace();
    view.setInputChanged(true);
    view.setAttentionCode("INPUT_CHANGED");
    view.setStaleReasonCode("SOURCE_CHANGED");
    view.setWorkspaceStatus(TAB_STALE);
    var workflow = response.getWorkflowStatus();
    // 最后一次成本仍按旧图保存。新树已取得两套有效价格时，只需重新核算成本。
    boolean pricesReady = "PRICE_READY".equals(workspace.getWorkspaceStatus())
        && TAB_DONE.equals(workflow.getPricePrepareStatus())
        && workbenchSummaryMapper.hasReadyDrawingPrices(
            item.getId(), month, workspace.getCurrentPrepareNo(), currentRevision);
    if (!pricesReady) workflow.setPricePrepareStatus(TAB_STALE);
    workflow.setCostRunStatus(TAB_BLOCKED);
    workflow.setOverallStatus(TAB_STALE);
    workflow.setCurrentBlockedStep(pricesReady ? "COST_RUN" : "PRICE_PREPARE");
  }

  private QuotePricePrepareSummaryResponse currentPricePrepare(
      OaForm form,
      OaFormItem item,
      String productCode,
      String periodMonth,
      QuoteCostingWorkspace workspace) {
    if (DrawingRefreshPreparation.hidesPreviousInputs(workspace)) return null;
    String currentPrepareNo =
        trimToNull(workspace == null ? null : workspace.getCurrentPrepareNo());
    if (currentPrepareNo != null) {
      QuotePricePrepareSummaryResponse current =
          workbenchSummaryMapper.selectPricePrepareByNo(currentPrepareNo);
      if (current != null) {
        return current;
      }
    }
    return workbenchSummaryMapper.selectLatestPricePrepare(
        form.getOaNo(), item.getId(), productCode, periodMonth);
  }

  /** 第三步直接读取当前 BOM 对应的价格类型路由，不生成 OA 价格类型确认批次。 */
  private QuotePriceTypeRecognitionSummaryResponse automaticPriceTypeSummary(
      OaForm form,
      OaFormItem item,
      String productCode,
      String periodMonth,
      List<BomCostingRow> rows,
      QuoteCostingWorkspace workspace) {
    if (!TAB_DONE.equals(quoteBomStatus(rows, workspace))) {
      return null;
    }
    QuotePriceTypeRecognitionResponse recognition =
        priceTypeRecognitionService.getRecognition(form.getOaNo(), item.getId(), periodMonth);
    if (recognition == null || recognition.getSummary() == null) {
      return null;
    }
    var summary = recognition.getSummary();
    QuotePriceTypeRecognitionSummaryResponse response =
        new QuotePriceTypeRecognitionSummaryResponse();
    response.setOaNo(form.getOaNo());
    response.setOaFormItemId(item.getId());
    response.setProductCode(productCode);
    response.setPeriodMonth(periodMonth);
    response.setBomBuildBatchId(recognition.getBomBuildBatchId());
    response.setTotalCount(summary.getPriceableCount());
    response.setConfirmedCount(summary.getCandidateSourceCount());
    response.setGapCount(summary.getMissingSourceCount());
    response.setPriceInputIssues(recognition.getPriceInputIssues());
    response.setStatus("AUTO_READY");
    response.setMessage(positive(summary.getMissingSourceCount())
        ? "部分物料暂无候选来源，将在价格准备时按顺序检查" : "候选取价来源已识别");

    return response;
  }

  private void markWaitingForBom(
      OaForm form, OaFormItem item, String productCode, String periodMonth, String message) {
    QuoteCostingWorkspace workspace =
        workspaceService.lockOrCreate(
            form.getOaNo(),
            item.getId(),
            productCode,
            periodMonth,
            firstText(item.getBusinessUnitType(), form.getBusinessUnitType()));
    int expectedVersion = workspace.getLockVersion() == null ? 0 : workspace.getLockVersion();
    workspace.setWorkspaceStatus("WAIT_BOM");
    workspace.setCurrentStep("QUOTE_BOM");
    String reason = DrawingHierarchy.isError(message) ? DrawingHierarchy.ERROR : "BOM_MISSING";
    workspace.setStaleReasonCode(reason);
    workspace.setLastErrorStep("QUOTE_BOM");
    workspace.setLastErrorCode(reason);
    workspace.setLastErrorMessage(firstText(message, "当前产品没有可用于核算的 BOM，请由产品技术补录后重试"));
    workspace.setLastCheckedAt(LocalDateTime.now());
    workspaceService.update(workspace, expectedVersion);
  }

  private boolean isCostReadyBomStatus(String status) {
    return QuoteBomStatusCode.SYNCED.getCode().equals(status)
        || QuoteBomStatusCode.REUSED_CURRENT_MONTH.getCode().equals(status)
        || QuoteBomStatusCode.CURRENT_MONTH_QUOTED.getCode().equals(status)
        || QuoteBomStatusCode.U9_BOM_EXISTS.getCode().equals(status)
        || QuoteBomStatusCode.MANUAL_ENTERED.getCode().equals(status);
  }

  private OaForm requireForm(String oaNo) {
    String normalized = trimToNull(oaNo);
    if (normalized == null) {
      throw new QuoteIngestException("报价单号不能为空");
    }
    OaForm form =
        oaFormMapper.selectOne(Wrappers.<OaForm>lambdaQuery().eq(OaForm::getOaNo, normalized));
    if (form == null) {
      throw new QuoteIngestException("报价单不存在: " + normalized);
    }
    return form;
  }

  private OaFormItem requireItem(OaForm form, Long oaFormItemId) {
    if (oaFormItemId == null) {
      throw new QuoteIngestException("报价产品行 ID 不能为空");
    }
    OaFormItem item = oaFormItemMapper.selectById(oaFormItemId);
    if (item == null || !form.getId().equals(item.getOaFormId())) {
      throw new QuoteIngestException("报价产品行不存在或不属于当前报价单: " + oaFormItemId);
    }
    return item;
  }

  private QuoteBomStatus latestBomStatus(String oaNo, Long oaFormItemId) {
    return quoteBomStatusMapper.selectOne(
        Wrappers.<QuoteBomStatus>lambdaQuery()
            .eq(QuoteBomStatus::getOaNo, oaNo)
            .eq(QuoteBomStatus::getOaFormItemId, oaFormItemId)
            .orderByDesc(QuoteBomStatus::getCheckedAt)
            .orderByDesc(QuoteBomStatus::getId)
            .last("LIMIT 1"));
  }

  private List<BomCostingRow> loadSnapshot(
      String oaNo, Long oaFormItemId, String productCode, String periodMonth) {
    return bomCostingRowMapper.selectQuoteCostingSnapshot(
        oaNo, oaFormItemId, productCode, periodMonth);
  }

  private String resolvePeriodMonth(
      OaForm form, QuoteBomStatus status, Long oaFormItemId, String productCode) {
    return pricingPeriods.currentMonth(form.getBusinessUnitType());
  }

  private QuoteCostingWorkbenchHeaderResponse toHeader(OaForm form, String periodMonth) {
    QuoteCostingWorkbenchHeaderResponse response = new QuoteCostingWorkbenchHeaderResponse();
    response.setId(form.getId());
    response.setOaNo(form.getOaNo());
    response.setSourceType(form.getSourceType());
    response.setSourceSystem(form.getSourceSystem());
    response.setExternalFormNo(form.getExternalFormNo());
    response.setProcessCode(form.getProcessCode());
    response.setProcessName(form.getProcessName());
    response.setQuoteScenario(form.getQuoteScenario());
    response.setApplyDate(form.getApplyDate());
    response.setCustomer(form.getCustomer());
    response.setApplicantUnit(form.getApplicantUnit());
    response.setApplicantDept(form.getApplicantDept());
    response.setApplicantOffice(form.getApplicantOffice());
    response.setApplicantName(form.getApplicantName());
    response.setCopperPrice(form.getCopperPrice());
    response.setZincPrice(form.getZincPrice());
    response.setAluminumPrice(form.getAluminumPrice());
    response.setSteelPrice(form.getSteelPrice());
    response.setSilverPrice(form.getSilverPrice());
    response.setGoldPrice(form.getGoldPrice());
    response.setSus304Price(form.getSus304Price());
    response.setSus316lPrice(form.getSus316lPrice());
    response.setBoardTender(form.getBoardTender());
    response.setOtherMaterial(form.getOtherMaterial());
    response.setBaseShipping(form.getBaseShipping());
    response.setCalcStatus(form.getCalcStatus());
    response.setClassificationStatus(form.getClassificationStatus());
    response.setRemark(form.getRemark());
    response.setBusinessUnitType(form.getBusinessUnitType());
    response.setAccountingPeriodMonth(periodMonth);
    response.setCreatedAt(form.getCreatedAt());
    response.setUpdatedAt(form.getUpdatedAt());
    return response;
  }

  private QuoteCostingWorkbenchItemResponse toItem(OaFormItem item) {
    QuoteCostingWorkbenchItemResponse response = new QuoteCostingWorkbenchItemResponse();
    response.setId(item.getId());
    response.setSeq(item.getSeq());
    response.setExternalLineId(item.getExternalLineId());
    response.setMaterialNo(item.getMaterialNo());
    response.setCustomerDrawing(item.getCustomerDrawing());
    response.setProductName(item.getProductName());
    response.setSunlModel(item.getSunlModel());
    response.setBusinessType(item.getBusinessType());
    response.setPackageType(item.getPackageType());
    response.setPackageMethod(item.getPackageMethod());
    response.setPackageComponentCode(item.getPackageComponentCode());
    response.setAnnualVolume(item.getAnnualVolume());
    response.setTotalWithShip(item.getTotalWithShip());
    response.setTotalNoShip(item.getTotalNoShip());
    response.setTechnicianName(item.getTechnicianName());
    response.setClassificationStatus(item.getClassificationStatus());
    response.setCalcStatus(item.getCalcStatus());
    response.setBusinessUnitType(item.getBusinessUnitType());
    return response;
  }

  private QuoteBomStatusItemResponse toBomStatus(
      OaFormItem item, QuoteBomStatus status, String periodMonth) {
    QuoteBomStatusItemResponse response = new QuoteBomStatusItemResponse();
    response.setSeq(item.getSeq());
    response.setOaFormItemId(item.getId());
    response.setProductCode(QuoteProductIdentityUtils.resolveCostingCode(item));
    response.setProductModel(item.getSunlModel());
    if (status == null) {
      response.setCostPeriodMonth(periodMonth);
      return response;
    }
    response.setId(status.getId());
    response.setProductCode(status.getProductCode());
    response.setProductModel(status.getProductModel());
    response.setBomStatus(status.getBomStatus());
    response.setBomSource(status.getBomSource());
    response.setBomPurpose(status.getBomPurpose());
    response.setBomVersion(status.getBomVersion());
    response.setEffectiveFrom(status.getEffectiveFrom());
    response.setEffectiveTo(status.getEffectiveTo());
    response.setCheckedAt(status.getCheckedAt());
    response.setSyncBatchId(status.getSyncBatchId());
    response.setCostPeriodMonth(periodMonth);
    response.setErrorMessage(status.getErrorMessage());
    return response;
  }

  private QuoteCostingWorkspaceResponse toWorkspaceResponse(QuoteCostingWorkspace workspace) {
    if (workspace == null) {
      return null;
    }
    QuoteCostingWorkspaceResponse response = new QuoteCostingWorkspaceResponse();
    response.setProductCode(workspace.getProductCode());
    response.setPeriodMonth(workspace.getPeriodMonth());
    response.setWorkspaceStatus(workspace.getWorkspaceStatus());
    response.setCurrentStep(workspace.getCurrentStep());
    response.setInputChanged(
        !com.sanhua.marketingcost.service.QuoteCostingStateProjection.hasCurrentAttemptState(workspace.getWorkspaceStatus())
            && StringUtils.hasText(workspace.getInputFingerprint())
            && StringUtils.hasText(workspace.getLastSuccessInputFingerprint())
            && !workspace.getInputFingerprint().equals(workspace.getLastSuccessInputFingerprint()));
    response.setGapCount(workspace.getGapCount());
    response.setCarriedForwardPriceCount(workspace.getCarriedForwardPriceCount());
    response.setStaleReasonCode(workspace.getStaleReasonCode());
    response.setLastErrorStep(workspace.getLastErrorStep());
    response.setLastErrorCode(workspace.getLastErrorCode());
    response.setLastErrorMessage(workspace.getLastErrorMessage());
    response.setCurrentBomBuildBatchId(workspace.getCurrentBomBuildBatchId());
    response.setCurrentPrepareNo(workspace.getCurrentPrepareNo());
    response.setCurrentCostVersionId(workspace.getCurrentCostVersionId());
    response.setLastTaskId(workspace.getLastTaskId());
    response.setLockVersion(workspace.getLockVersion());
    response.setLastCheckedAt(workspace.getLastCheckedAt());
    return response;
  }

  private List<QuoteCostingWorkbenchBomRowResponse> toBomRows(List<BomCostingRow> rows) {
    List<BomCostingRow> sourceRows = rows == null ? List.of() : rows;
    Map<Long, List<QuoteCostingWorkbenchRollupComponentResponse>> componentsByRowId =
        loadRollupDisplayComponents(sourceRows);
    List<QuoteCostingWorkbenchBomRowResponse> result = new ArrayList<>();
    for (BomCostingRow row : sourceRows) {
      QuoteCostingWorkbenchBomRowResponse response = toBomRow(row);
      response.setRollupComponents(
          row.getId() == null ? List.of() : componentsByRowId.getOrDefault(row.getId(), List.of()));
      result.add(response);
    }
    return result;
  }

  private Map<Long, List<QuoteCostingWorkbenchRollupComponentResponse>> loadRollupDisplayComponents(
      List<BomCostingRow> rows) {
    var rollups = new ArrayList<Long>();
    var packages = new ArrayList<Long>();
    for (var row : rows) {
      if (row.getId() == null) continue;
      if ("SPECIAL_ROLLUP_PARENT".equals(row.getSettlementRowType())) rollups.add(row.getId());
      if ("PACKAGE_PARENT".equals(row.getSettlementRowType())) packages.add(row.getId());
    }
    var refs = new ArrayList<BomCostingRowSubRef>();
    if (!rollups.isEmpty()) refs.addAll(bomCostingRowSubRefMapper.selectSpecialRollupChildren(rollups));
    if (!packages.isEmpty()) refs.addAll(bomCostingRowSubRefMapper.selectComponents(packages, "PACKAGE_MATERIAL"));
    if (refs.isEmpty()) return Map.of();

    Map<Long, LinkedHashMap<String, RollupDisplayComponentTotal>> totalsByRow =
        new LinkedHashMap<>();
    for (BomCostingRowSubRef ref : refs) {
      String childCode = trimToNull(ref == null ? null : ref.getSubMaterialCode());
      if (childCode == null || ref.getCostingRowId() == null) {
        continue;
      }
      totalsByRow
          .computeIfAbsent(ref.getCostingRowId(), ignored -> new LinkedHashMap<>())
          .computeIfAbsent(childCode, RollupDisplayComponentTotal::new)
          .accept(ref);
    }

    Map<Long, BomCostingRow> rowById = new HashMap<>();
    Map<String, Set<String>> codesByOrganization = new LinkedHashMap<>();
    for (BomCostingRow row : rows) {
      if (row == null || row.getId() == null) {
        continue;
      }
      rowById.put(row.getId(), row);
      Map<String, RollupDisplayComponentTotal> totals = totalsByRow.get(row.getId());
      String organization = trimToNull(row.getMaterialOrganizationCode());
      if (totals == null || totals.isEmpty() || organization == null) {
        continue;
      }
      Set<String> codes =
          codesByOrganization.computeIfAbsent(organization, ignored -> new LinkedHashSet<>());
      codes.addAll(totals.keySet());
      if (StringUtils.hasText(row.getMaterialCode())) {
        codes.add(row.getMaterialCode().trim());
      }
    }
    Map<String, MaterialMasterRaw> archiveByKey = new HashMap<>();
    for (Map.Entry<String, Set<String>> entry : codesByOrganization.entrySet()) {
      List<MaterialMasterRaw> archives =
          materialMasterRawMapper.selectByLatestBatchAndCodes(
              entry.getValue(), null, entry.getKey());
      for (MaterialMasterRaw archive : archives == null ? List.<MaterialMasterRaw>of() : archives) {
        String code = trimToNull(archive == null ? null : archive.getMaterialCode());
        if (code != null) {
          archiveByKey.put(materialArchiveKey(entry.getKey(), code), archive);
        }
      }
    }

    Map<Long, List<QuoteCostingWorkbenchRollupComponentResponse>> result = new LinkedHashMap<>();
    for (Map.Entry<Long, LinkedHashMap<String, RollupDisplayComponentTotal>> entry :
        totalsByRow.entrySet()) {
      BomCostingRow parent = rowById.get(entry.getKey());
      String organization =
          trimToNull(parent == null ? null : parent.getMaterialOrganizationCode());
      MaterialMasterRaw parentArchive =
          archiveByKey.get(
              materialArchiveKey(organization, parent == null ? null : parent.getMaterialCode()));
      List<QuoteCostingWorkbenchRollupComponentResponse> components = new ArrayList<>();
      for (RollupDisplayComponentTotal total : entry.getValue().values()) {
        MaterialMasterRaw childArchive =
            archiveByKey.get(materialArchiveKey(organization, total.childCode));
        QuoteCostingWorkbenchRollupComponentResponse component =
            new QuoteCostingWorkbenchRollupComponentResponse();
        component.setChildCode(total.childCode);
        component.setChildName(
            firstText(
                total.childName, childArchive == null ? null : childArchive.getMaterialName()));
        component.setChildSpec(
            childArchive == null ? null : trimToNull(childArchive.getMaterialSpec()));
        component.setChildModel(
            firstText(
                childArchive == null ? null : childArchive.getMaterialModel(),
                childArchive == null ? null : childArchive.getDrawingNo()));
        component.setChildUnit(childArchive == null ? null : trimToNull(childArchive.getUnit()));
        component.setChildMaterialAttribute(
            childArchive == null ? null : trimToNull(childArchive.getGlobalSeg4Material()));
        component.setChildShapeAttribute(
            childArchive == null ? null : trimToNull(childArchive.getShapeAttr()));
        component.setParentSpec(
            firstText(
                parent == null ? null : parent.getMaterialSpec(),
                parentArchive == null ? null : parentArchive.getMaterialSpec()));
        component.setParentModel(
            firstText(
                parentArchive == null ? null : parentArchive.getMaterialModel(),
                parentArchive == null ? null : parentArchive.getDrawingNo()));
        component.setParentUnit(
            firstText(
                parent == null ? null : parent.getUnit(),
                parentArchive == null ? null : parentArchive.getUnit()));
        component.setParentMaterialAttribute(
            firstText(
                parent == null ? null : parent.getMaterialAttribute(),
                parentArchive == null ? null : parentArchive.getGlobalSeg4Material()));
        component.setParentShapeAttribute(
            firstText(
                parent == null ? null : parent.getShapeAttr(),
                parentArchive == null ? null : parentArchive.getShapeAttr()));
        component.setUsageQty(total.packageUsage != null ? total.packageUsage :
            RollupQuantityNormalizer.perParent(
                total.qtyPerTop,
                parent == null ? null : parent.getQtyPerTop(),
                total.firstUsageQty));
        component.setQtyPerTop(total.qtyPerTop);
        components.add(component);
      }
      result.put(entry.getKey(), components);
    }
    return result;
  }

  private static String materialArchiveKey(String organizationCode, String materialCode) {
    return Objects.toString(trimToNull(organizationCode), "")
        + "\u0000"
        + Objects.toString(trimToNull(materialCode), "");
  }

  private static BigDecimal addNullable(BigDecimal left, BigDecimal right) {
    if (left == null) {
      return right;
    }
    return right == null ? left : left.add(right);
  }

  private QuoteCostingWorkbenchBomRowResponse toBomRow(BomCostingRow row) {
    QuoteCostingWorkbenchBomRowResponse response = new QuoteCostingWorkbenchBomRowResponse();
    response.setId(row.getId());
    response.setOaNo(row.getOaNo());
    response.setOaFormItemId(row.getOaFormItemId());
    response.setTopProductCode(row.getTopProductCode());
    response.setPriceOrgCode(row.getPriceOrgCode());
    response.setMaterialOrganizationCode(row.getMaterialOrganizationCode());
    response.setParentCode(row.getParentCode());
    response.setChildCode(row.getMaterialCode());
    response.setChildName(row.getMaterialName());
    response.setChildSpec(row.getMaterialSpec());
    response.setChildModel(row.getMaterialSpec());
    response.setUsageQty(row.getQtyPerParent());
    response.setQtyPerTop(row.getQtyPerTop());
    response.setUnit(row.getUnit());
    response.setMaterialAttribute(row.getMaterialAttribute());
    response.setShapeAttribute(row.getShapeAttr());
    response.setLevel(row.getLevel());
    response.setPath(row.getPath());
    response.setSettlementRowType(row.getSettlementRowType());
    response.setSubtreeCostRequired(row.getSubtreeCostRequired());
    return response;
  }

  private static final class RollupDisplayComponentTotal {
    private final String childCode;
    private String childName;
    private BigDecimal firstUsageQty;
    private BigDecimal packageUsage;
    private BigDecimal qtyPerTop;

    private RollupDisplayComponentTotal(String childCode) {
      this.childCode = childCode;
    }

    private void accept(BomCostingRowSubRef ref) {
      childName = firstText(childName, ref.getSubMaterialName());
      if ("PACKAGE_MATERIAL".equals(ref.getRefType())) {
        packageUsage = addNullable(packageUsage, ref.getSubQtyPerParent());
      }
      if (firstUsageQty == null) {
        firstUsageQty = ref.getSubQtyPerParent();
      }
      qtyPerTop = addNullable(qtyPerTop, ref.getSubQtyPerTop());
    }
  }

  private QuoteCostingWorkflowStatusResponse workflowStatus(
      List<BomCostingRow> rows,
      QuoteCostingWorkspace workspace,
      QuotePriceTypeRecognitionSummaryResponse priceTypeRecognition,
      QuotePricePrepareSummaryResponse pricePrepare,
      QuoteCostRunSummaryResponse costRun) {
    String quoteBomStatus = quoteBomStatus(rows, workspace);
    String priceTypeStatus = priceTypeStatus(quoteBomStatus, priceTypeRecognition);
    String pricePrepareStatus = priceTypeRecognition != null && !priceTypeRecognition.getPriceInputIssues().isEmpty()
        ? TAB_PARTIAL : pricePrepareStatus(priceTypeStatus, workspace, pricePrepare);
    String costRunStatus = costRunStatus(pricePrepareStatus, pricePrepare, costRun);

    QuoteCostingWorkflowStatusResponse response = new QuoteCostingWorkflowStatusResponse();
    response.setProductDetailStatus(TAB_DONE);
    response.setQuoteBomStatus(quoteBomStatus);
    response.setPriceTypeConfirmationStatus(priceTypeStatus);
    response.setPricePrepareStatus(pricePrepareStatus);
    response.setCostRunStatus(costRunStatus);
    response.setOverallStatus(costRunStatus);
    response.setCurrentBlockedStep(currentBlockedStep(response));
    return response;
  }

  private String quoteBomStatus(List<BomCostingRow> rows, QuoteCostingWorkspace workspace) {
    if (workspace != null && "STALE".equalsIgnoreCase(trimToNull(workspace.getWorkspaceStatus()))) {
      return TAB_STALE;
    }
    if (workspace != null
        && ("WAIT_BOM".equalsIgnoreCase(trimToNull(workspace.getWorkspaceStatus()))
            || ("SYSTEM_FAILED".equalsIgnoreCase(trimToNull(workspace.getWorkspaceStatus()))
                && "QUOTE_BOM".equalsIgnoreCase(trimToNull(workspace.getCurrentStep()))))) {
      // 本轮组树失败时旧结算行仍保留，不能据此继续预览本轮尚未就绪的 BOM。
      return TAB_BLOCKED;
    }
    if (rows == null || rows.isEmpty()) {
      return TAB_BLOCKED;
    }
    return TAB_DONE;
  }

  private String priceTypeStatus(
      String quoteBomStatus, QuotePriceTypeRecognitionSummaryResponse confirmation) {
    if (!TAB_DONE.equals(quoteBomStatus)) {
      return TAB_BLOCKED;
    }
    if (confirmation == null) {
      return TAB_PENDING;
    }
    if ("STALE".equalsIgnoreCase(trimToNull(confirmation.getStatus()))) {
      return TAB_STALE;
    }
    if ("AUTO_READY".equalsIgnoreCase(trimToNull(confirmation.getStatus()))
        || "CONFIRMED".equalsIgnoreCase(trimToNull(confirmation.getStatus()))) {
      return TAB_DONE;
    }
    return TAB_PENDING;
  }

  private String pricePrepareStatus(
      String priceTypeStatus,
      QuoteCostingWorkspace workspace,
      QuotePricePrepareSummaryResponse pricePrepare) {
    if (!TAB_DONE.equals(priceTypeStatus)) {
      return TAB_BLOCKED;
    }
    String workspaceStatus = trimToNull(workspace == null ? null : workspace.getWorkspaceStatus());
    if ("PRICE_BLOCKED".equalsIgnoreCase(workspaceStatus)
        || "PRICE_ERROR".equalsIgnoreCase(workspaceStatus)
        || positive(workspace == null ? null : workspace.getGapCount())) {
      return TAB_PARTIAL;
    }
    if (pricePrepare == null) {
      return TAB_PENDING;
    }
    if ("STALE".equalsIgnoreCase(trimToNull(pricePrepare.getStatus()))) {
      return TAB_STALE;
    }
    if (positive(pricePrepare.getGapCount())
        || "PARTIAL".equalsIgnoreCase(trimToNull(pricePrepare.getStatus()))) {
      return TAB_PARTIAL;
    }
    if ("SUCCESS".equalsIgnoreCase(trimToNull(pricePrepare.getStatus()))
        || "DONE".equalsIgnoreCase(trimToNull(pricePrepare.getStatus()))) {
      return TAB_DONE;
    }
    return TAB_PENDING;
  }

  private String costRunStatus(
      String pricePrepareStatus,
      QuotePricePrepareSummaryResponse pricePrepare,
      QuoteCostRunSummaryResponse costRun) {
    if (!TAB_DONE.equals(pricePrepareStatus)) {
      return TAB_BLOCKED;
    }
    if (costRun == null) {
      return TAB_PENDING;
    }
    if (!Objects.equals(
        trimToNull(pricePrepare == null ? null : pricePrepare.getPrepareNo()),
        trimToNull(firstText(costRun.getOaPricePrepareNo(), costRun.getPricePrepareNo())))) {
      return TAB_PENDING;
    }
    if ("STALE".equalsIgnoreCase(trimToNull(costRun.getStatus()))) {
      return TAB_STALE;
    }
    if (QuoteCostRunStatus.isCurrentSuccess(costRun.getStatus())) {
      return TAB_DONE;
    }
    if (QuoteCostRunStatus.isInProgress(costRun.getStatus())) {
      return TAB_PARTIAL;
    }
    return TAB_PENDING;
  }

  private String currentBlockedStep(QuoteCostingWorkflowStatusResponse status) {
    if (!TAB_DONE.equals(status.getQuoteBomStatus())) {
      return "QUOTE_BOM";
    }
    if (!TAB_DONE.equals(status.getPriceTypeConfirmationStatus())) {
      return "PRICE_TYPE_CONFIRMATION";
    }
    if (!TAB_DONE.equals(status.getPricePrepareStatus())) {
      return "PRICE_PREPARE";
    }
    if (!TAB_DONE.equals(status.getCostRunStatus())) {
      return "COST_RUN";
    }
    return null;
  }

  private boolean positive(Integer value) {
    return value != null && value > 0;
  }

  private List<QuoteCostingWorkbenchTabResponse> tabs(QuoteCostingWorkflowStatusResponse status) {
    List<QuoteCostingWorkbenchTabResponse> tabs = new ArrayList<>();
    tabs.add(tab("PRODUCT_DETAIL", "产品详情", status.getProductDetailStatus(), null));
    tabs.add(tab("QUOTE_BOM", "报价物料明细", status.getQuoteBomStatus(), null));
    tabs.add(
        tab(
            "PRICE_TYPE_CONFIRMATION",
            "取价来源",
            status.getPriceTypeConfirmationStatus(),
            blockedReason(status.getPriceTypeConfirmationStatus(), "请先生成报价物料")));
    tabs.add(
        tab(
            "PRICE_PREPARE",
            "价格准备",
            status.getPricePrepareStatus(),
            blockedReason(status.getPricePrepareStatus(), "请先生成报价物料")));
    tabs.add(
        tab(
            "COST_RUN",
            "成本核算",
            status.getCostRunStatus(),
            blockedReason(status.getCostRunStatus(), "请先完成价格准备")));
    return tabs;
  }

  private String blockedReason(String status, String reason) {
    return TAB_BLOCKED.equals(status) ? reason : null;
  }

  private QuoteCostingWorkbenchTabResponse tab(
      String code, String name, String status, String blockedReason) {
    QuoteCostingWorkbenchTabResponse response = new QuoteCostingWorkbenchTabResponse();
    response.setCode(code);
    response.setName(name);
    response.setStatus(status);
    response.setBlockedReason(blockedReason);
    return response;
  }

  private String latestBuildBatchId(List<BomCostingRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return null;
    }
    return rows.get(0).getBuildBatchId();
  }

  private static String firstText(String first, String second) {
    String normalized = trimToNull(first);
    return normalized == null ? trimToNull(second) : normalized;
  }

  private static String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }
}
