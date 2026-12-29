package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.technicaldata.TechnicalVacuumPower;

import com.sanhua.marketingcost.dto.ingest.QuoteBomStatusItemResponse;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareReadinessResult;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingResult;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunSummaryResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunTrialRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunWorkbenchResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkbenchResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostingWorkflowStatusResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.enums.QuoteCostRunStatus;
import com.sanhua.marketingcost.service.MaterialMasterSyncService;
import com.sanhua.marketingcost.service.ProductCostingPipeline;
import com.sanhua.marketingcost.service.ProductCostingStateService;
import com.sanhua.marketingcost.service.QuoteCostRunWorkbenchService;
import com.sanhua.marketingcost.service.QuoteCostingWorkbenchService;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.costing.ProductCostingContext;
import com.sanhua.marketingcost.service.costing.QuoteMaterialChoices;
import com.sanhua.marketingcost.service.costing.ProductCostingContextResolver;
import com.sanhua.marketingcost.service.costing.ProductCostingExecutionGuard;
import com.sanhua.marketingcost.service.costing.ProductCostingFailurePolicy;
import com.sanhua.marketingcost.service.costing.ProductCostingSuccessLookup;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotePriceRenewal;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingHierarchy;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingVerificationService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAvailability;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataQuoteSourceReader;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModules;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** 编排 BOM、价格准备与成本发布；输入及失败规则由专职组件处理。 */
@Service
public class ProductCostingPipelineImpl implements ProductCostingPipeline {
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private com.sanhua.marketingcost.service.QuoteMonthCloseLocks monthCloseLocks;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuoteUsage monthlyUsage;

  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger(ProductCostingPipelineImpl.class);
  private com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy oaWorkflowAccess;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.CostRunCostItemService costItems;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.costing.QuoteItemOemStore oem;
  @org.springframework.beans.factory.annotation.Autowired
  private PlateVacuumPower vacuumPower;

  @org.springframework.beans.factory.annotation.Autowired
  public void setOaWorkflowAccess(
      com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy policy) {
    this.oaWorkflowAccess = policy;
  }

  static final String STEP_BOM = "QUOTE_BOM";
  static final String STEP_PRICE = "PRICE_PREPARE";
  static final String STEP_COST = "COST_RUN";

  private final QuoteCostingWorkbenchService costingWorkbenchService;
  private final QuotePricePrepareWorkbenchService pricePrepareService;
  private final QuoteCostRunWorkbenchService costRunService;
  private final ProductCostingStateService stateService;
  private final MaterialMasterSyncService materialMasterSyncService;
  private final ProductCostingContextResolver contextResolver;
  private final ProductCostingSuccessLookup successLookup;
  private final QuoteMaterialChoices materialChoices;
  private final DrawingVerificationService drawings;
  private final ProductCostingFailurePolicy failurePolicy;
  private final ProductCostingExecutionGuard executionGuard;
  private final TechnicalDataQuoteSourceReader technicalSources;
  private final com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService
      effectiveTechnicalData;

  public ProductCostingPipelineImpl(
      QuoteCostingWorkbenchService costingWorkbenchService,
      QuotePricePrepareWorkbenchService pricePrepareService,
      QuoteCostRunWorkbenchService costRunService,
      ProductCostingStateService stateService,
      MaterialMasterSyncService materialMasterSyncService,
      ProductCostingContextResolver contextResolver,
      ProductCostingSuccessLookup successLookup,
      DrawingVerificationService drawings,
      ProductCostingFailurePolicy failurePolicy,
      TechnicalDataQuoteSourceReader technicalSources,
      com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService effectiveTechnicalData,
      ProductCostingExecutionGuard executionGuard,
      QuoteMaterialChoices materialChoices) {
    this.materialChoices = materialChoices;
    this.costingWorkbenchService = costingWorkbenchService;
    this.pricePrepareService = pricePrepareService;
    this.costRunService = costRunService;
    this.stateService = stateService;
    this.materialMasterSyncService = materialMasterSyncService;
    this.contextResolver = contextResolver;
    this.successLookup = successLookup;
    this.drawings = drawings;
    this.failurePolicy = failurePolicy;
    this.executionGuard = executionGuard;
    this.technicalSources = technicalSources;
    this.effectiveTechnicalData = effectiveTechnicalData;
  }

  @Override
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public ProductCostingResult execute(ProductCostingRequest request) {
    // 请求归属错误直接拒绝；验证通过后，所有阶段故障均返回同一产品的结构化结果。
    ProductCostingContext context = contextResolver.resolve(request);
    return executionGuard.execute(
        context,
        () -> {
          ProductCostingContext current = contextResolver.resolve(request);
          if (request.replacedCostVersionId() != null && !monthlyUsage.pending(current.form().getBusinessUnitType(),
              current.periodMonth(), current.itemId(), request.replacedCostVersionId())) {
            var skipped = base(current);
            skipped.setPipelineStatus("SKIPPED_CURRENT");
            skipped.setMessage("已提交 OA 或成本版本已更新，跳过月价自动重算");
            return skipped;
          }
          oaWorkflowAccess.requireCosting(current.form().getId());
          oaWorkflowAccess.requireItemOpen(current.form().getId(), current.itemId());
          requireOpenMonth(current);
          return withSourceCheck(current, executeResolved(current, request));
        });
  }

  @Override
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public ProductCostingResult prepare(ProductCostingRequest request) {
    ProductCostingContext context = contextResolver.resolve(request);
    return executionGuard.execute(context, () -> prepareResolved(contextResolver.resolve(request), request));
  }

  private ProductCostingResult prepareResolved(ProductCostingContext context, ProductCostingRequest request) {
    oaWorkflowAccess.requireCosting(context.form().getId());
    oaWorkflowAccess.requireItemOpen(context.form().getId(), context.itemId());
    requireOpenMonth(context);
    try {
      var rejected = drawingBlock(context);
      if (rejected != null) return rejected;
      if (request.force() || !successLookup.hasCurrentVersion(context))
        return withSourceCheck(context, executeStages(context, true, request));
      ProductCostingContext current = contextResolver.resolveRevision(context);
      var reusable = successLookup.find(current);
      if (reusable.isPresent()) {
        var pending = choiceBlock(current);
        if (pending != null) return pending;
        var check = technicalSources.afterCosting(current);
        var blocked = technicalBlock(current, check);
        if (blocked != null) return blocked;
        var result =
            success(
                current,
                summary(reusable.get().version()),
                reusable.get().prepareNo(),
                reusable.get().warningCount(),
                true,
                "当前输入已核算成功，沿用现有成本版本");
        result.setPipelineStatus("READY");
        result.setCurrentStep("MATERIAL_CHECK");
        result.setSourceRevision(current.sourceRevision());
        result.setTechnicalDataCheck(check);
        return result;
      }
    } catch (com.sanhua.marketingcost.service.EffectiveTechnicalDataException pendingApproval) {
      // 未获批准的补录不能复用旧成功；继续逐项检查并返回实际资料缺口。
    } catch (RuntimeException exception) {
      return failure(context, "INPUT_CHECK", "checkInputsAndReuse", exception, true);
    }
    return withSourceCheck(context, executeStages(context, true, request));
  }

  private void requireOpenMonth(ProductCostingContext context) {
    if (monthCloseLocks != null) {
      monthCloseLocks.requireOpen(context.form().getBusinessUnitType(), context.periodMonth(), context.itemId());
    }
  }

  private ProductCostingResult withSourceCheck(
      ProductCostingContext context, ProductCostingResult result) {
    if (result.getTechnicalDataCheck() != null || DrawingHierarchy.ERROR.equals(result.getErrorCode())
        || QuoteMaterialChoices.REQUIRED.equals(result.getErrorCode())) return result;
    try {
      var check = technicalSources.afterCosting(context);
      // 保留原资料检查和任务刷新。月价关联失败时，不能把原始资料缺项当成用户还要补录的项目。
      if (!ProductCostingFailurePolicy.PRICE_LINK_SCOPE.equals(result.getErrorCode())) {
        result.setTechnicalDataCheck(check);
      }
    } catch (RuntimeException exception) {
      // 来源检查未保存时不能让后续分派误用旧结论，核算原失败原因仍保留在工作区。
      log.warn(
          "核算后补录来源检查失败：oaNo={}, itemId={}, month={}",
          context.form().getOaNo(),
          context.itemId(),
          context.periodMonth(),
          exception);
      result.setMessage(result.getMessage() + "；补录来源检查未完成，请重新检查资料");
    }
    return result;
  }

  private ProductCostingResult executeResolved(ProductCostingContext context, ProductCostingRequest request) {
    try {
      var rejected = drawingBlock(context);
      if (rejected != null) return rejected;
      if (request.preparedSourceRevision() != null) {
        context = contextResolver.resolveRevision(context);
        if (!request.preparedSourceRevision().equals(context.sourceRevision())) {
          throw new org.springframework.dao.ConcurrencyFailureException("本次检查后产品核算资料已变化，请重新核算");
        }
        // 只在手动单品重算通过本轮检查后核价。队列、整单和历史查看都不触发二次换价。
        if (successLookup.hasCurrentVersion(context)) {
          var updated = recalculateChangedPrices(context, request);
          if (updated != null) return updated;
        }
      }
      // 新产品没有成功版本可复用，直接进入正式检查；价格和成本发布边界仍完整校验。
      if (request.force() || !successLookup.hasCurrentVersion(context)) return executeStages(context, false, request);
      if (context.sourceRevision() == null) context = contextResolver.resolveRevision(context);
      ProductCostingResult reusable = reusableSuccess(context);
      if (reusable != null) return reusable;
    } catch (com.sanhua.marketingcost.service.EffectiveTechnicalDataException pendingApproval) {
      // 审批尚未齐全仍可检查 BOM/价格缺口；正式成本阶段必须再次核验批准输入。
      if (request.preparedSourceRevision() != null) return failure(context, "INPUT_CHECK", "checkInputsAndReuse", pendingApproval, false);
      return executeStages(context, false, request);
    } catch (RuntimeException exception) {
      return failure(context, "INPUT_CHECK", "checkInputsAndReuse", exception, false);
    }
    return executeStages(context, false, request);
  }

  private ProductCostingResult recalculateChangedPrices(ProductCostingContext context, ProductCostingRequest request) {
    java.util.Optional<MonthlyQuotePriceRenewal.Result> change;
    try {
      change = pricePrepareService.renewMonthlyPrices(context.oaNo(), context.itemId(), context.periodMonth());
    } catch (RuntimeException failure) {
      // 换价事务已回滚。保留原成功成本供查阅，但不能把它当作本轮换价成功。
      log.error("重新核算核对月价失败 oaNo={}, itemId={}, month={}",
          context.oaNo(), context.itemId(), context.periodMonth(), failure);
      var result = base(context);
      result.setPipelineStatus("FAILED");
      result.setCurrentStep(STEP_PRICE);
      result.setErrorCode("MONTHLY_PRICE_REVIEW_FAILED");
      result.setMessage("本次月价核对未完成，请刷新后重新核算");
      result.setRetryable(true);
      return result;
    }
    if (change.isEmpty()) return null;
    // 换价已使本轮预检的旧备价失效，按新输入重新准备 BOM 和价格，再做发布前校验。
    var fresh = new ProductCostingRequest(context.oaNo(), context.itemId(), context.periodMonth(),
        context.initiatedBy(), request.force(), request.includeSavedCostRun());
    var result = executeStages(contextResolver.resolveRevision(context), false, fresh);
    int queued = change.get().queuedProducts();
    result.setMonthlyPriceNotice("已更新 " + change.get().changedPrices() + " 条月价"
        + (queued == 0 ? "" : "，另有 " + queued + " 个未提交 OA 的产品已排队重算"));
    return result;
  }

  private ProductCostingResult executeStages(ProductCostingContext scope, boolean preparationOnly, ProductCostingRequest request) {
    String stage = STEP_BOM;
    var trace = new StageTimings(scope, preparationOnly);
    try {
      if (costItems != null) {
        costItems.requireQuoteOemRate(scope.form(), scope.item(), scope.productCode(), scope.periodMonth());
      }
      if (vacuumPower != null && vacuumPower.forQuote(scope.form(), scope.item(), scope.periodMonth()) != null) {
        technicalSources.reconcilePendingVacuum(scope.itemId(), scope.periodMonth());
      }
      // 财务确认刚生成的完整价格仍有效时，沿用它所属的计价行；重新启动工作台
      // 会清空该指针并重复生成 BOM/两侧价格。资料变化时仍走完整准备链。
      boolean direct = oem != null && oem.directPurchase(scope.form(), scope.item(), oem.forItem(scope.itemId()));
      trace.begin("currentForCosting");
      QuotePricePrepareWorkbenchResponse prices =
          pricePrepareService.currentForCosting(scope.oaNo(), scope.itemId(), scope.periodMonth());
      // 同一次点击已按本轮输入检查并生成 BOM，生成价格时沿用它，避免再发起图库核验。
      QuoteCostingWorkbenchResponse workbench = null;
      boolean preparedRequest = !preparationOnly && request.preparedSourceRevision() != null;
      if (prices != null || preparedRequest) {
        trace.begin("getWorkbench");
        workbench = costingWorkbenchService.readCostingBom(
            scope.oaNo(), scope.itemId(), scope.productCode(), scope.periodMonth());
        if (preparedRequest && !bomReady(workbench)) {
          throw new org.springframework.dao.ConcurrencyFailureException(
              "资料检查后的 BOM 状态已变化，请重新发起核算");
        }
      }
      if (!bomReady(workbench)) {
        // 旧价格对应旧计价行。先重新准备本轮 BOM，随后按本轮行重新取价。
        trace.begin("launchWorkbench");
        workbench = costingWorkbenchService.launchCostingBom(scope.oaNo(), scope.itemId());
        prices = null;
      }
      trace.begin("checkBom");
      ProductCostingResult bomBlocked = bomBlock(scope, workbench);
      if (bomBlocked != null) {
        return bomBlocked;
      }
      if (!direct) {
        trace.begin("checkMaterialChoices");
        var pending = choiceBlock(scope);
        if (pending != null) return pending;
        // BOM 行生成后再同步本轮实际涉及的料号，避免前置同步读取上一轮成本行。
        trace.begin("syncProduct");
        materialMasterSyncService.syncProduct(scope.oaNo(), scope.itemId(), scope.periodMonth());
      }

      stage = STEP_PRICE;
      QuotePricePrepareGenerateRequest priceRequest = new QuotePricePrepareGenerateRequest();
      priceRequest.setPeriodMonth(scope.periodMonth());
      if (prices == null) {
        trace.begin(preparationOnly ? "checkPriceSources" : "generatePrices");
        prices = preparationOnly
            ? pricePrepareService.checkPriceSources(scope.oaNo(), scope.itemId(), priceRequest)
            : pricePrepareService.generateForCosting(scope.oaNo(), scope.itemId(), priceRequest);
      }
      trace.begin("checkPrices");
      ProductCostingResult priceBlocked = priceBlock(scope, prices, preparationOnly, direct);
      if (priceBlocked != null) {
        return priceBlocked;
      }
      PricePrepareReadinessResult readiness = prices.getReadiness();
      String prepareNo = null;
      if (!preparationOnly) {
        prepareNo = required(readiness.getPrepareNo(), "最终价格批次");
        trace.begin("bindPriceFingerprint");
        stateService.bindCurrentPriceFingerprint(
            scope.oaNo(), scope.itemId(), scope.periodMonth(), prepareNo);
      }

      stage = STEP_COST;
      trace.begin("technicalSourceCheck");
      var sourceCheck = preparationOnly
          ? technicalSources.afterCosting(scope)
          : technicalSources.afterCosting(scope, prepareNo, prices.getSourceRevision());
      var technicalBlocked = technicalBlock(scope, sourceCheck);
      if (technicalBlocked != null) return technicalBlocked;
      if (preparationOnly) {
        trace.begin("resolveRevision");
        scope = contextResolver.resolveRevision(scope);
        var prepared = base(scope);
        prepared.setPipelineStatus("READY");
        prepared.setCurrentStep("MATERIAL_CHECK");
        prepared.setMessage("本产品资料检查通过");
        prepared.setSourceRevision(scope.sourceRevision());
        prepared.setTechnicalDataCheck(sourceCheck);
        return prepared;
      }
      // 使用价格准备事务记录的输入修订，不能把较晚的基价版本贴在旧价格上。
      trace.begin("verifyPriceRevision");
      String priceRevision = required(prices.getSourceRevision(), "价格准备输入修订");
      if (!priceRevision.equals(contextResolver.resolveRevision(scope).sourceRevision())) {
        throw new org.springframework.dao.ConcurrencyFailureException("价格准备后上游业务输入已变化，请重新发起核算");
      }
      scope = scope.withRevision(priceRevision);
      trace.begin("requireCostPublication");
      oaWorkflowAccess.requireCostPublication(scope.form().getId(), scope.itemId());
      QuoteCostRunTrialRequest costRequest = new QuoteCostRunTrialRequest();
      costRequest.setPeriodMonth(scope.periodMonth());
      costRequest.setPricePrepareNo(prepareNo);
      costRequest.setSourceRevision(scope.sourceRevision());
      trace.begin("runToSuccess");
      QuoteCostRunWorkbenchResponse cost =
          costRunService.runToSuccess(
              scope.oaNo(), scope.itemId(), costRequest, scope.initiatedBy());
      QuoteCostRunSummaryResponse version = cost.getCurrentDisplayVersion();
      if (version == null || !QuoteCostRunStatus.isCurrentSuccess(version.getStatus())) {
        throw new IllegalStateException("成本核算完成后没有生成当前成功版本");
      }
      var result =
          success(
              scope,
              version,
              prepareNo,
              readiness.getWarningCount(),
              false,
              readiness.getWarningCount() > 0 ? readiness.getMessage() : "产品核算成功");
      result.setTechnicalDataCheck(sourceCheck);
      if (request.includeSavedCostRun()) result.setSavedCostRun(cost);
      return result;
    } catch (RuntimeException exception) {
      String operation = trace.operation;
      trace.begin("failureHandling");
      return failure(scope, stage, operation, exception, preparationOnly);
    } finally {
      trace.finish();
    }
  }

  private static final class StageTimings {
    private final String previousItem = org.slf4j.MDC.get("costingItem");
    private final String item;
    private final boolean preparationOnly;
    private final long started = System.nanoTime();
    private long last = started;
    private String operation = "requireQuoteOemRate";
    private final java.util.StringJoiner timings = new java.util.StringJoiner(" ");

    StageTimings(ProductCostingContext scope, boolean preparationOnly) {
      item = scope.oaNo() + "/" + scope.itemId() + "/" + scope.productCode() + "/" + scope.periodMonth();
      this.preparationOnly = preparationOnly;
      org.slf4j.MDC.put("costingItem", item);
    }

    void begin(String next) {
      long now = System.nanoTime();
      timings.add(operation + "=" + (now - last) / 1_000_000);
      last = now;
      operation = next;
    }

    void finish() {
      begin("done");
      try {
        log.info("产品核算耗时 costingItem={} preparationOnly={} totalMs={} stepsMs=[{}]",
            item, preparationOnly, (last - started) / 1_000_000, timings);
      } finally {
        if (previousItem == null) org.slf4j.MDC.remove("costingItem");
        else org.slf4j.MDC.put("costingItem", previousItem);
      }
    }
  }

  private ProductCostingResult failure(
      ProductCostingContext scope,
      String stage,
      String operation,
      RuntimeException exception,
      boolean preparationOnly) {
    var failure = failurePolicy.classify(stage, exception);
    if (!failure.blocked()) {
      java.sql.SQLException sql = null;
      for (Throwable cause = exception; cause != null; cause = cause.getCause()) {
        if (cause instanceof java.sql.SQLException found) { sql = found; break; }
      }
      log.error("产品核算异常 oaNo={} itemId={} product={} month={} preparationOnly={} stage={} operation={} "
              + "errorCode={} retryable={} sqlState={} dbErrorCode={}",
          scope.oaNo(), scope.itemId(), scope.productCode(), scope.periodMonth(), preparationOnly, stage,
          operation, failure.errorCode(), failure.retryable(), sql == null ? null : sql.getSQLState(),
          sql == null ? null : sql.getErrorCode(), exception);
    }
    try {
      // 原补录退回或财务确认失效时，不能用失败前的输入版本冒充本次成功。
      ProductCostingResult concurrent =
          preparationOnly ? null : reusableSuccess(contextResolver.resolveRevision(scope));
      if (concurrent != null) return concurrent;
    } catch (RuntimeException lookupFailure) {
      // 故障后的并发结果探测不能覆盖本次真正的错误及其重试属性。
      if (lookupFailure != exception) exception.addSuppressed(lookupFailure);
    }
    if (failure.blocked()) {
      return blocked(
          scope,
          failure.status(),
          failure.step(),
          failure.errorCode(),
          failure.message(),
          failure.gapCount());
    }
    stateService.markSystemFailed(
        scope.oaNo(),
        scope.itemId(),
        scope.periodMonth(),
        failure.step(),
        failure.errorCode(),
        failure.message());
    ProductCostingResult result = base(scope);
    result.setPipelineStatus("FAILED");
    result.setBlockingStatus(failure.status());
    result.setCurrentStep(failure.step());
    result.setErrorCode(failure.errorCode());
    result.setMessage(failure.message());
    result.setGapCount(0);
    result.setWarningCount(0);
    result.setRetryable(failure.retryable());
    return result;
  }

  private boolean bomReady(QuoteCostingWorkbenchResponse workbench) {
    QuoteCostingWorkflowStatusResponse workflow = workbench == null ? null : workbench.getWorkflowStatus();
    return workflow != null && "DONE".equals(workflow.getQuoteBomStatus());
  }

  private ProductCostingResult drawingBlock(ProductCostingContext scope) {
    String problem = drawings.hierarchyProblem(scope.item(), scope.form().getBusinessUnitType(), scope.periodMonth());
    return problem == null ? null : blocked(scope, "WAIT_BOM", STEP_BOM, DrawingHierarchy.ERROR, problem, 1);
  }

  private ProductCostingResult bomBlock(
      ProductCostingContext scope, QuoteCostingWorkbenchResponse workbench) {
    if (bomReady(workbench)) {
      return null;
    }
    QuoteBomStatusItemResponse bom = workbench == null ? null : workbench.getBomStatus();
    if (bom != null && "CHECK_FAILED".equals(bom.getBomStatus())) {
      throw new IllegalStateException(firstText(bom.getErrorMessage(), "BOM 来源检查失败，请核实后重试"));
    }
    String message =
        firstText(bom == null ? null : bom.getErrorMessage(), "当前产品没有可用于核算的 BOM，请由产品技术补录后重试");
    return blocked(scope, "WAIT_BOM", STEP_BOM,
        DrawingHierarchy.isError(message) ? DrawingHierarchy.ERROR : "BOM_MISSING", message, 1);
  }

  private ProductCostingResult priceBlock(
      ProductCostingContext scope, QuotePricePrepareWorkbenchResponse prices, boolean preparationOnly, boolean direct) {
    var correction = prices == null ? null : prices.getTechnicalPriceCorrection();
    if (correction != null && !correction.items().isEmpty())
      return blocked(
          scope,
          "WAIT_PRICE",
          STEP_PRICE,
          "TECH_PRICE_CORRECTION_REQUIRED",
          "本产品有 " + correction.items().size() + " 项补录联动公式尚未形成可用价格，请在价格源维护下载核对后导入",
          correction.items().size());
    PricePrepareReadinessResult readiness = prices == null ? null : prices.getReadiness();
    if (readiness != null && "FAILED".equals(readiness.getBatchStatus())) {
      throw new IllegalStateException(firstText(readiness.getMessage(), "价格准备执行失败，请重试"));
    }
    if (readiness != null
        && "READY".equals(readiness.getStatus())
        && "SUCCESS".equals(readiness.getBatchStatus())
        && readiness.getGapCount() == 0
        && (preparationOnly || StringUtils.hasText(readiness.getPrepareNo()))) {
      return null;
    }
    int gaps = readiness == null ? 1 : Math.max(1, readiness.getGapCount());
    String message =
        firstText(readiness == null ? null : readiness.getMessage(), "存在 " + gaps + " 项最终价格缺口");
    message = com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation.summary(prices, message);
    String code = com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation.blockingCode(prices);
    if (direct && "PRICE_MISSING".equals(code) && prices != null && prices.getGaps() != null
        && prices.getGaps().getRecords() != null && !prices.getGaps().getRecords().isEmpty()
        && prices.getGaps().getRecords().stream().allMatch(gap ->
            "MISSING_PRICE".equals(gap.getGapType()) && "MISSING".equals(gap.getReasonCode()))) {
      message = "OEM 压缩机“" + firstText(scope.item().getMaterialNo(), scope.item().getSunlModel(),
          scope.item().getSpec(), scope.productCode()) + "”缺少整机价格，请在技术补录中填写固定不含税单价";
    }
    var result = blocked(scope, "WAIT_PRICE", STEP_PRICE, code, message, gaps);
    if (prices != null && prices.getGaps() != null && prices.getGaps().getRecords() != null)
      result.setPriceGaps(java.util.List.copyOf(prices.getGaps().getRecords()));
    return result;
  }

  private ProductCostingResult blocked(
      ProductCostingContext scope,
      String blockingStatus,
      String step,
      String errorCode,
      String message,
      int gapCount) {
    stateService.markBlocked(
        scope.oaNo(),
        scope.itemId(),
        scope.periodMonth(),
        blockingStatus,
        step,
        errorCode,
        message,
        gapCount);
    ProductCostingResult result = base(scope);
    result.setPipelineStatus("BLOCKED");
    result.setBlockingStatus(blockingStatus);
    result.setCurrentStep(step);
    result.setErrorCode(errorCode);
    result.setMessage(message);
    result.setGapCount(gapCount);
    result.setWarningCount(0);
    return result;
  }

  private ProductCostingResult choiceBlock(ProductCostingContext scope) {
    var pending = materialChoices.pending(scope);
    if (pending.count() == 0) return null;
    // 待选项由物料清单统计，写入资料缺口会在保存后留下错误的“待补资料”。
    return blocked(scope, "WAIT_MATERIAL_CHOICE", STEP_BOM, QuoteMaterialChoices.REQUIRED,
        pending.message(), 0);
  }

  private ProductCostingResult reusableSuccess(ProductCostingContext scope) {
    oaWorkflowAccess.requireCostPublication(scope.form().getId(), scope.itemId());
    return successLookup
        .find(scope)
        .map(
            reused -> {
              var pending = choiceBlock(scope);
              if (pending != null) return pending;
              var check = technicalSources.afterCosting(scope);
              var blocked = technicalBlock(scope, check);
              if (blocked != null) return blocked;
              var result =
                  success(
                      scope,
                      summary(reused.version()),
                      reused.prepareNo(),
                      reused.warningCount(),
                      true,
                      "当前输入已核算成功，本次直接复用现有版本");
              result.setTechnicalDataCheck(check);
              return result;
            })
        .orElse(null);
  }

  private ProductCostingResult vacuumBlock(ProductCostingContext scope, TechnicalDataSourceCheckResponse check) {
    if (vacuumPower == null || TechnicalVacuumPower.coveredByCms(check.modules())) return null;
    var query = vacuumPower.forQuote(scope.form(), scope.item(), scope.periodMonth());
    if (query == null) return null;
    try {
      if (vacuumPower.charge(query.model(), query.year()) == null)
        return blocked(scope, "WAIT_TECH_DATA", "TECHNICAL_DATA", "TECH_SOURCE_NOT_READY",
            "请在辅料下补录型号 " + query.model() + " 的真空炉用电资料", 1);
      return null;
    } catch (PlateVacuumPower.MissingConfig missing) {
      return blocked(scope, "WAIT_PRICE", STEP_PRICE, "PLATE_VACUUM_CONFIG_MISSING", missing.getMessage(), 1);
    }
  }

  private ProductCostingResult technicalBlock(
      ProductCostingContext scope, TechnicalDataSourceCheckResponse check) {
    if (check == null) throw new IllegalStateException("补录来源检查没有返回有效结论");
    var gaps =
        check.modules().stream()
            .filter(
                module ->
                    module.required()
                        || module.availability() == TechnicalDataAvailability.ERROR
                        || "SALARY".equals(module.moduleType())
                            && module.availability() == TechnicalDataAvailability.UNCONFIRMED)
            .toList();
    if (gaps.isEmpty()) return vacuumBlock(scope, check);
    boolean queryError =
        gaps.stream().anyMatch(module -> module.availability() == TechnicalDataAvailability.ERROR)
            || check.sharedModules().stream().anyMatch(source -> "ERROR".equals(source.status()));
    if (!queryError) {
      var input = effectiveTechnicalData.resolve(scope.itemId(), scope.periodMonth());
      if (input != null) {
        var supplied =
            input.moduleSources().stream()
                .map(
                    com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.ModuleSource
                        ::moduleType)
                .toList();
        gaps = gaps.stream().filter(gap -> {
          // 已采用的焊料不能替代满炉数；其余有效资料不重复列作缺项。
          if (TechnicalVacuumPower.requested(gap.reasonCode())) return true;
          boolean feeRequest = "PROFILE".equals(gap.moduleType())
              && TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(gap.reasonCode());
          return !supplied.contains(feeRequest ? "PRODUCT_FEES" : gap.moduleType());
        }).toList();
        if (gaps.isEmpty()) return vacuumBlock(scope, check);
      }
    }
    var result =
        blocked(
            scope,
            "WAIT_TECH_DATA",
            "TECHNICAL_DATA",
            queryError ? "TECH_SOURCE_QUERY_FAILED" : "TECH_SOURCE_NOT_READY",
            String.join(
                "；",
                gaps.stream()
                    .map(
                        module ->
                            check.sharedModules().stream()
                                .filter(source -> source.moduleType().equals(module.moduleType()))
                                .map(source -> source.message())
                                .findFirst()
                                .orElse(module.reason()))
                    .distinct()
                    .toList()),
            gaps.size());
    result.setTechnicalDataCheck(check);
    return result;
  }

  private ProductCostingResult success(
      ProductCostingContext scope,
      QuoteCostRunSummaryResponse version,
      String prepareNo,
      int warningCount,
      boolean reused,
      String message) {
    ProductCostingResult result = base(scope);
    result.setPipelineStatus("SUCCESS");
    result.setBlockingStatus("NONE");
    result.setCurrentStep(STEP_COST);
    result.setMessage(message);
    result.setGapCount(0);
    result.setWarningCount(warningCount);
    result.setPricePrepareNo(prepareNo);
    result.setCostVersionId(version.getId());
    result.setCostRunNo(version.getCostRunNo());
    result.setVersionNo(version.getVersionNo());
    result.setTotalCost(version.getTotalCost());
    result.setReusedSuccess(reused);
    return result;
  }

  private QuoteCostRunSummaryResponse summary(QuoteCostRunVersion version) {
    QuoteCostRunSummaryResponse result = new QuoteCostRunSummaryResponse();
    result.setId(version.getId());
    result.setCostRunNo(version.getCostRunNo());
    result.setVersionNo(version.getVersionNo());
    result.setStatus(version.getStatus());
    result.setTotalCost(version.getTotalCost());
    return result;
  }

  private ProductCostingResult base(ProductCostingContext scope) {
    ProductCostingResult result = new ProductCostingResult();
    result.setOaNo(scope.oaNo());
    result.setOaFormItemId(scope.itemId());
    result.setProductCode(scope.productCode());
    result.setPeriodMonth(scope.periodMonth());
    result.setSourceRevision(scope.sourceRevision());
    return result;
  }

  private String required(String value, String label) {
    if (!StringUtils.hasText(value)) {
      throw new IllegalArgumentException(label + "不能为空");
    }
    return value.trim();
  }

  private String firstText(String... values) {
    for (String value : values) {
      if (StringUtils.hasText(value)) {
        return value.trim();
      }
    }
    return null;
  }

  private int valueOrZero(Integer value) {
    return value == null ? 0 : value;
  }
}
