package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.CostRunCostItemDto;
import com.sanhua.marketingcost.dto.CostRunPartItemDto;
import com.sanhua.marketingcost.dto.CostRunResultDto;
import com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest;
import com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareReadinessResult;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunSummaryResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunTrialRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunWorkbenchResponse.CostRunVersionItemResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunWorkbenchResponse;
import com.sanhua.marketingcost.entity.CostRunCostItem;
import com.sanhua.marketingcost.entity.CostRunPartItem;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.enums.QuoteCostRunStatus;
import com.sanhua.marketingcost.mapper.CostRunCostItemMapper;
import com.sanhua.marketingcost.mapper.CostRunPartItemMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteCostRunVersionMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.BusinessTimeHistory;
import com.sanhua.marketingcost.service.CostInputRevisionService;
import com.sanhua.marketingcost.service.CostRunResultService;
import com.sanhua.marketingcost.service.PricePrepareReadinessService;
import com.sanhua.marketingcost.service.QuoteCostRunVersionNoGenerator;
import com.sanhua.marketingcost.service.QuoteCostRunWorkbenchService;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.service.QuoteCuAdjustmentCalcService;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.concurrent.RetryOnConcurrency;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class QuoteCostRunWorkbenchServiceImpl implements QuoteCostRunWorkbenchService {
  @Autowired(required = false)
  private BusinessTimeHistory businessTimes = BusinessTimeHistory.NONE;

  @org.springframework.beans.factory.annotation.Autowired
  private QuoteModelBomProducts modelProducts;

  private final QuotePricingPeriod pricingPeriods;

  private static final String STATUS_TRIAL = "TRIAL";
  private static final String STATUS_RUNNING = "RUNNING";
  private static final String STATUS_SUCCESS = "SUCCESS";
  private static final String STATUS_HISTORY = "HISTORY";
  private static final String STATUS_CONFIRMED = "CONFIRMED";
  private static final BigDecimal KG_PER_TON = new BigDecimal("1000");
  private static final Pattern NEGATED_HISTORICAL_PRICE_PATTERN =
      Pattern.compile("沿用历史(?:月份|因素)?价\\s*[=:：]\\s*否");
  private static final Set<String> OPTIONAL_COSTS = Set.of(
      "OTHER_EXP_TECH_MOULD", "OTHER_EXP_TECH_CERTIFICATION", "OTHER_EXP_TECH_DEPRECIATION",
      "OTHER_EXP_TECH_TOOLING", "DEPT_OTHER");
  private static final Set<String> REQUIRED_RATE_COSTS = Set.of(
      "LOSS", "MANUFACTURE", "ADJUSTED_MANUFACTURE_COST", "MGMT_EXP", "SALES_EXP", "FIN_EXP",
      "OVERHAUL", "TOOLING_REPAIR", "WATER_POWER");
  private static final Pattern APPROVED_LOSS_SOURCE =
      Pattern.compile("公共净损失率缺失，采用已审批补录版本 \\d+");
  private static final Pattern OA_DIVISION_SOURCE =
      Pattern.compile("成品料号 .+ 未找到 U9 主档，按OA事业部 .+ 匹配(?:制造费用率|部门经费)");

  private final OaFormMapper oaFormMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final QuoteCostRunVersionMapper versionMapper;
  private final CostRunResultService costRunResultService;
  private final CostRunPartItemMapper partItemMapper;
  private final CostRunCostItemMapper costItemMapper;
  private final PricePrepareReadinessService pricePrepareReadinessService;
  private final QuoteCostRunVersionNoGenerator versionNoGenerator;
  private final QuoteCuAdjustmentCalcService cuAdjustmentCalcService;
  private final QuoteCostingWorkspaceService workspaceService;
  private final CostInputRevisionService inputRevisionService;
  private final com.sanhua.marketingcost.service.jjb.JjbReadService sheetReader;
  private final com.sanhua.marketingcost.service.JjbExportService sheetExporter;
  @Autowired(required = false)
  private com.sanhua.marketingcost.service.QuoteMonthCloseLocks monthCloseLocks;

  private final org.springframework.context.ApplicationEventPublisher events;

  @Autowired
  public QuoteCostRunWorkbenchServiceImpl(
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      QuoteCostRunVersionMapper versionMapper,
      CostRunResultService costRunResultService,
      CostRunPartItemMapper partItemMapper,
      CostRunCostItemMapper costItemMapper,
      PricePrepareReadinessService pricePrepareReadinessService,
      QuoteCostRunVersionNoGenerator versionNoGenerator,
      QuoteCuAdjustmentCalcService cuAdjustmentCalcService,
      QuoteCostingWorkspaceService workspaceService,
      CostInputRevisionService inputRevisionService,
      com.sanhua.marketingcost.service.jjb.JjbReadService sheetReader,
      com.sanhua.marketingcost.service.JjbExportService sheetExporter,
      QuotePricingPeriod pricingPeriods, org.springframework.context.ApplicationEventPublisher events) {
    this.events = events;
    this.pricingPeriods = pricingPeriods;
    this.sheetExporter = sheetExporter;
    this.sheetReader = sheetReader;
    this.oaFormMapper = oaFormMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.versionMapper = versionMapper;
    this.costRunResultService = costRunResultService;
    this.partItemMapper = partItemMapper;
    this.costItemMapper = costItemMapper;
    this.pricePrepareReadinessService = pricePrepareReadinessService;
    this.versionNoGenerator = versionNoGenerator;
    this.cuAdjustmentCalcService = cuAdjustmentCalcService;
    this.workspaceService = workspaceService;
    this.inputRevisionService = inputRevisionService;
  }

  @Override
  @Transactional(readOnly = true)
  public QuoteCostRunWorkbenchResponse getCostRun(
      String oaNo, Long oaFormItemId, String periodMonth) {
    return getCostRun(oaNo, oaFormItemId, periodMonth, null);
  }

  @Override
  @Transactional(readOnly = true)
  public QuoteCostRunWorkbenchResponse getCostRun(
      String oaNo, Long oaFormItemId, String periodMonth, Long versionId) {
    if (versionId != null) {
      return getHistoricalCostRun(oaNo, oaFormItemId, versionId);
    }
    Scope scope = requireScope(oaNo, oaFormItemId, periodMonth);
    Long lockedVersion = monthCloseLocks == null ? null
        : monthCloseLocks.version(scope.businessUnitType(), scope.periodMonth(), scope.oaFormItemId());
    if (lockedVersion != null) return getHistoricalCostRun(oaNo, oaFormItemId, lockedVersion);
    QuoteCostRunSummaryResponse latestTrial = latestInProgressVersion(scope);
    QuoteCostRunSummaryResponse latestConfirmed = latestSuccessfulVersion(scope);
    QuoteCostRunWorkbenchResponse response = baseResponse(scope, latestTrial, latestConfirmed);
    QuoteCostRunSummaryResponse displayVersion =
        latestTrial != null ? latestTrial : latestConfirmed;
    response.setCurrentDisplayVersion(displayVersion);
    if (displayVersion != null) {
      fillResultRows(response, displayVersion.getId());
    }
    return response;
  }

  private QuoteCostRunWorkbenchResponse getHistoricalCostRun(
      String oaNo, Long oaFormItemId, Long versionId) {
    var sheet = sheetReader.read(oaNo, oaFormItemId, versionId).sheet();
    Scope accessScope = requireScope(oaNo, oaFormItemId, null);
    QuoteCostRunVersion selected = requireOwnedVersion(accessScope, versionId, null);
    String pricingMonth = CostPricingPeriodUtils.normalizePricingMonth(selected.getPricingMonth());
    Scope scope =
        new Scope(
            accessScope.form(),
            accessScope.item(),
            accessScope.oaNo(),
            accessScope.oaFormItemId(),
            selected.getProductCode(),
            pricingMonth,
            accessScope.businessUnitType());
    QuoteCostRunSummaryResponse latestTrial = latestInProgressVersion(scope);
    QuoteCostRunSummaryResponse latestConfirmed = latestSuccessfulVersion(scope);
    QuoteCostRunWorkbenchResponse response = baseResponse(scope, latestTrial, latestConfirmed, false);
    response.setCurrentDisplayVersion(summary(selected, selected.getTotalCost()));
    fillResultRows(response, selected.getId(), sheet);
    return response;
  }

  @Override
  @Transactional(
      rollbackFor = Exception.class,
      isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=true)
  public QuoteCostRunWorkbenchResponse runToSuccess(
      String oaNo, Long oaFormItemId, QuoteCostRunTrialRequest request, String completedBy) {
    oaFormItemMapper.selectForCostingWrite(oaFormItemId);
    request = request == null ? new QuoteCostRunTrialRequest() : request;
    Scope scope = requireScope(oaNo, oaFormItemId, request.getPeriodMonth());
    if (monthCloseLocks != null) {
      monthCloseLocks.requireOpen(scope.businessUnitType(), scope.periodMonth(), scope.oaFormItemId());
    }
    QuoteCuAdjustmentCalcResult calculation = calculate(scope, request, true);
    QuoteCostRunVersion version = calculation.version();
    completeVersion(
        scope,
        version,
        STATUS_RUNNING,
        firstText(completedBy, "system"),
        "统一产品核算流水线自动完成",
        request == null ? null : request.getSourceRevision());
    version.setStatus(STATUS_SUCCESS);
    return calculationResponse(scope, calculation);
  }

  private QuoteCuAdjustmentCalcResult calculate(
      Scope scope, QuoteCostRunTrialRequest request, boolean automaticCompletion) {
    PricePrepareReadinessResult readiness =
        pricePrepareReadinessService.check(
            scope.oaNo(), scope.oaFormItemId(), scope.productCode(), scope.periodMonth());
    requireReady(readiness);
    String pricePrepareNo = requireCurrentPricePrepareNo(readiness, request);
    if (inputRevisionService != null) {
      if (!StringUtils.hasText(readiness.getSourceRevision()))
        throw new QuoteIngestException("最终价格缺少输入修订，请重新生成最终价格");
      resolveAndVerifySourceRevision(scope, readiness.getSourceRevision(), scope.item(), pricePrepareNo);
      if (request != null
          && StringUtils.hasText(request.getSourceRevision())
          && !readiness.getSourceRevision().equals(request.getSourceRevision()))
        throw new org.springframework.dao.ConcurrencyFailureException("请求与最终价格的输入修订不一致，请重新发起核算");
      request.setSourceRevision(readiness.getSourceRevision());
    }
    return cuAdjustmentCalcService.calculate(
        new QuoteCuAdjustmentCalcRequest(
            scope.form(),
            scope.item(),
            scope.periodMonth(),
            pricePrepareNo,
            "QUOTE:" + scope.oaFormItemId(),
            null,
            automaticCompletion));
  }

  private QuoteCostRunWorkbenchResponse calculationResponse(
      Scope scope, QuoteCuAdjustmentCalcResult calculation) {
    QuoteCostRunVersion version = calculation.version();
    var result = calculation.costResult();

    QuoteCostRunSummaryResponse trialSummary = summary(version, calculation.totalCost());
    trialSummary.setPartItemCount(result.getPartItems().size());
    trialSummary.setCostItemCount(result.getCostItems().size());
    QuoteCostRunWorkbenchResponse response = baseResponse(scope, null, trialSummary);
    response.setCurrentDisplayVersion(trialSummary);
    response.setResultHeader(result.getResult());
    response.setPartItems(new ArrayList<>(result.getPartItems()));
    response.setCostItems(new ArrayList<>(result.getCostItems()));
    response.setSheet(sheetReader.read(scope.oaNo(), scope.oaFormItemId(), version.getId()).sheet());
    return response;
  }

  private void completeVersion(
      Scope scope,
      QuoteCostRunVersion version,
      String expectedStatus,
      String completedBy,
      String message,
      String expectedSourceRevision) {
    OaFormItem lockedItem =
        oaFormItemMapper.selectForCostCompletion(
            scope.oaFormItemId(),
            scope.form().getId(),
            required("businessUnitType", scope.form().getBusinessUnitType()));
    if (lockedItem == null) {
      throw new QuoteIngestException("报价产品行已不存在，成本版本不能完成");
    }
    QuoteCostingWorkspace workspace =
        workspaceService
            .find(scope.oaFormItemId(), scope.periodMonth())
            .orElseThrow(() -> new QuoteIngestException("当前核算工作区不存在，成本版本不能完成"));
    if (!Objects.equals(
        trimToNull(version.getOaPricePrepareNo()), trimToNull(workspace.getCurrentPrepareNo()))) {
      throw new QuoteIngestException("最终价格版本已更新，本次成本结果已回滚，请重新核算");
    }
    String sourceRevision =
        resolveAndVerifySourceRevision(scope, expectedSourceRevision, lockedItem, version.getOaPricePrepareNo());
    DataQuality dataQuality = requireCompleteVersionResult(version);

    LocalDateTime now = LocalDateTime.now();
    String versionNo = versionNoGenerator.nextVersionNo(scope.oaFormItemId(), scope.productCode());
    String inputFingerprint = trimToNull(workspace.getInputFingerprint());
    QuoteCostRunVersion patch = new QuoteCostRunVersion();
    patch.setId(version.getId());
    patch.setVersionNo(versionNo);
    patch.setStatus(STATUS_SUCCESS);
    patch.setInputFingerprint(inputFingerprint);
    patch.setSourceRevision(sourceRevision);
    patch.setDataQualityStatus(dataQuality.status());
    patch.setDataQualityWarningCount(dataQuality.warningCount());
    patch.setDataQualitySummary(dataQuality.summary());
    patch.setConfirmedBy(completedBy);
    patch.setConfirmedAt(now);
    patch.setConfirmMessage(message);
    int completed =
        versionMapper.update(
            patch,
            Wrappers.lambdaUpdate(QuoteCostRunVersion.class)
                .eq(QuoteCostRunVersion::getId, version.getId())
                .eq(QuoteCostRunVersion::getStatus, expectedStatus));
    if (completed != 1) {
      throw new QuoteIngestException("成本版本已失效或状态已变化，请重新核算");
    }

    movePreviousCurrentVersionToHistory(
        scope, lockedItem.getConfirmedCostVersionId(), version.getId());
    markConfirmedCostRun(scope, version.getId(), now);
    markWorkspaceSuccess(
        workspace, version.getId(), inputFingerprint, sourceRevision, dataQuality, now);

    events.publishEvent(new com.sanhua.marketingcost.service.reprice.report.OrdinaryCostSaved(version.getId()));

    version.setVersionNo(versionNo);
    version.setStatus(STATUS_SUCCESS);
    version.setInputFingerprint(inputFingerprint);
    version.setSourceRevision(sourceRevision);
    version.setDataQualityStatus(dataQuality.status());
    version.setDataQualityWarningCount(dataQuality.warningCount());
    version.setDataQualitySummary(dataQuality.summary());
    version.setConfirmedBy(completedBy);
    version.setConfirmedAt(now);
    version.setConfirmMessage(message);
    // 同一事务内组装响应时沿用当前 scope；同步内存指针，避免刚完成的新版本被误标成历史。
    scope.item().setConfirmedCostVersionId(version.getId());
    scope.item().setCalcStatus("已核算");
    scope.item().setCalcAt(now);
  }

  private void movePreviousCurrentVersionToHistory(
      Scope scope, Long previousVersionId, Long newVersionId) {
    if (previousVersionId == null || previousVersionId.equals(newVersionId)) {
      return;
    }
    QuoteCostRunVersion previous = versionMapper.selectById(previousVersionId);
    if (previous == null
        || !scope.oaNo().equals(previous.getOaNo())
        || !scope.oaFormItemId().equals(previous.getOaFormItemId())
        || !QuoteCostRunStatus.isCurrentSuccess(previous.getStatus())) {
      throw new QuoteIngestException("原当前成功版本状态异常，本次核算未切换");
    }
    if (monthCloseLocks != null && previousVersionId.equals(
        monthCloseLocks.version(scope.businessUnitType(), previous.getPricingMonth(), scope.oaFormItemId()))) {
      return;
    }
    QuoteCostRunVersion historyPatch = new QuoteCostRunVersion();
    historyPatch.setStatus(STATUS_HISTORY);
    int historyCount =
        versionMapper.update(
            historyPatch,
            Wrappers.lambdaUpdate(QuoteCostRunVersion.class)
                .eq(QuoteCostRunVersion::getId, previousVersionId)
                .in(QuoteCostRunVersion::getStatus, List.of(STATUS_SUCCESS, STATUS_CONFIRMED)));
    if (historyCount != 1) {
      throw new QuoteIngestException("原当前成功版本已变化，本次核算未切换");
    }
  }

  private DataQuality requireCompleteVersionResult(QuoteCostRunVersion version) {
    if (version == null || version.getId() == null || version.getTotalCost() == null) {
      throw new QuoteIngestException("成本版本汇总不完整，本次核算已回滚");
    }
    List<CostRunPartItem> parts = partRows(version.getId());
    List<CostRunCostItem> costs = costRows(version.getId());
    long actualPartCount = parts.size();
    long actualCostCount = costs.size();
    if (actualPartCount != intValue(version.getPartItemCount())
        || actualCostCount != intValue(version.getCostItemCount())
        || actualCostCount == 0) {
      throw new QuoteIngestException("成本版本明细不完整，本次核算已回滚");
    }
    List<CostRunCostItem> totals =
        costs.stream().filter(item -> "TOTAL".equals(item.getCostCode())).toList();
    if (totals.size() != 1
        || totals.get(0).getAmount() == null
        || totals.get(0).getAmount().compareTo(version.getTotalCost()) != 0) {
      throw new QuoteIngestException("成本版本总计行与汇总金额不一致，本次核算已回滚");
    }
    return assessDataQuality(parts, costs);
  }

  private DataQuality assessDataQuality(List<CostRunPartItem> parts, List<CostRunCostItem> costs) {
    Set<String> warnings = new LinkedHashSet<>();
    for (CostRunCostItem cost : costs) {
      String label = firstText(cost.getCostName(), cost.getCostCode(), "未知费用项");
      String code = Objects.requireNonNullElse(cost.getCostCode(), "");
      if (cost.getAmount() == null && !OPTIONAL_COSTS.contains(code)) {
        warnings.add(label + " 金额为空");
      }
      if (REQUIRED_RATE_COSTS.contains(code) && cost.getRate() == null) {
        warnings.add(label + " 费率缺失");
      }
      String warning = costWarningRemark(cost);
      if (StringUtils.hasText(warning)) {
        warnings.add(label + "：" + warning);
      }
    }
    for (CostRunPartItem part : parts) {
      if (part.getAmount() == null) {
        warnings.add(firstText(part.getPartCode(), part.getPartName(), "未知部品") + " 金额为空");
      }
      if (isQualityWarningRemark(part.getRemark())) {
        warnings.add(
            firstText(part.getPartCode(), part.getPartName(), "未知部品")
                + "："
                + part.getRemark().trim());
      }
    }
    String summary =
        warnings.isEmpty()
            ? "成本汇总、部品明细和费用明细完整"
            : truncateQualitySummary(String.join("；", warnings));
    return new DataQuality(warnings.isEmpty() ? "COMPLETE" : "WARNING", warnings.size(), summary);
  }

  private String costWarningRemark(CostRunCostItem cost) {
    if (!StringUtils.hasText(cost.getRemark())) return null;
    String code = Objects.requireNonNullElse(cost.getCostCode(), "");
    boolean calculated = cost.getAmount() != null
        && (!REQUIRED_RATE_COSTS.contains(code) || cost.getRate() != null);
    List<String> warnings = new ArrayList<>();
    for (String fragment : cost.getRemark().split("；")) {
      String text = fragment.trim();
      // A successful, recorded fallback is provenance. Keep it in the saved row, but do not
      // treat its description of the absent primary source as an unresolved quality issue.
      boolean resolved = calculated && (
          ("LOSS".equals(code) && APPROVED_LOSS_SOURCE.matcher(text).matches())
          || (Set.of("MANUFACTURE", "MANUFACTURE_COST", "ADJUSTED_MANUFACTURE_COST",
              "OVERHAUL", "TOOLING_REPAIR", "WATER_POWER").contains(code)
              && OA_DIVISION_SOURCE.matcher(text).matches()));
      if (!resolved && isQualityWarningRemark(text)) warnings.add(text);
    }
    return String.join("；", warnings);
  }

  private boolean isQualityWarningRemark(String remark) {
    if (!StringUtils.hasText(remark)) {
      return false;
    }
    String text = remark.trim();
    String riskText = NEGATED_HISTORICAL_PRICE_PATTERN.matcher(text).replaceAll("");
    return List.of("缺失", "缺少", "失败", "异常", "为空", "未找到", "未配置", "沿用历史", "已过期", "不完整", "请财务关注", "警告")
        .stream()
        .anyMatch(riskText::contains);
  }

  private String resolveAndVerifySourceRevision(
      Scope scope, String expectedSourceRevision, OaFormItem currentItem, String prepareNo) {
    if (inputRevisionService == null) {
      return trimToNull(expectedSourceRevision);
    }
    OaForm currentForm =
        oaFormMapper.selectOne(
            Wrappers.<OaForm>lambdaQuery().eq(OaForm::getId, scope.form().getId()));
    if (currentForm == null) throw new QuoteIngestException("报价表头已不存在，成本不能完成");
    String current =
        inputRevisionService.pricedRevision(currentForm, currentItem, scope.periodMonth(), prepareNo);
    if (current == null) {
      throw new QuoteIngestException("本款补录包装明细与本次计价行不一致，请重新核算后再保存成本");
    }
    if (StringUtils.hasText(expectedSourceRevision)
        && !Objects.equals(expectedSourceRevision.trim(), current)) {
      throw new org.springframework.dao.ConcurrencyFailureException(
          "核算期间上游业务输入已变化，本次结果已回滚，请重新发起核算");
    }
    return current;
  }

  private String truncateQualitySummary(String value) {
    return value == null || value.length() <= 1000 ? value : value.substring(0, 1000);
  }

  private int intValue(Integer value) {
    return value == null ? 0 : value;
  }

  private void markWorkspaceSuccess(
      QuoteCostingWorkspace workspace,
      Long versionId,
      String inputFingerprint,
      String sourceRevision,
      DataQuality dataQuality,
      LocalDateTime completedAt) {
    QuoteCostingWorkspace locked =
        workspaceService.lockOrCreate(
            workspace.getOaNo(),
            workspace.getOaFormItemId(),
            workspace.getProductCode(),
            workspace.getPeriodMonth(),
            workspace.getBusinessUnitType());
    QuoteCostRunVersion completedVersion = versionMapper.selectById(versionId);
    if (completedVersion == null
        || !Objects.equals(
            trimToNull(completedVersion.getOaPricePrepareNo()),
            trimToNull(locked.getCurrentPrepareNo()))) {
      throw new QuoteIngestException("最终价格版本在成本完成前已变化，本次核算已回滚");
    }
    int expectedVersion = locked.getLockVersion() == null ? 0 : locked.getLockVersion();
    locked.setWorkspaceStatus(STATUS_SUCCESS);
    locked.setCurrentStep("COST_RUN");
    locked.setCurrentCostVersionId(versionId);
    locked.setLastSuccessInputFingerprint(inputFingerprint);
    locked.setSourceRevision(sourceRevision);
    locked.setLastSuccessSourceRevision(sourceRevision);
    locked.setDataQualityStatus(dataQuality.status());
    locked.setDataQualityWarningCount(dataQuality.warningCount());
    locked.setDataQualitySummary(dataQuality.summary());
    locked.setGapCount(0);
    locked.setStaleReasonCode(null);
    locked.setLastErrorStep(null);
    locked.setLastErrorCode(null);
    locked.setLastErrorMessage(null);
    locked.setLastCheckedAt(completedAt);
    workspaceService.update(locked, expectedVersion);
  }

  private void markConfirmedCostRun(Scope scope, Long versionId, LocalDateTime confirmedAt) {
    oaFormItemMapper.update(
        null,
        Wrappers.lambdaUpdate(OaFormItem.class)
            .set(OaFormItem::getCalcStatus, "已核算")
            .set(OaFormItem::getCalcAt, confirmedAt)
            .set(OaFormItem::getConfirmedCostVersionId, versionId)
            .set(OaFormItem::getUpdatedAt, confirmedAt)
            .eq(OaFormItem::getId, scope.oaFormItemId())
            .eq(OaFormItem::getOaFormId, scope.form().getId())
            .eq(OaFormItem::getDeleted, 0));

    long runnableCount = oaFormItemMapper.countRunnableItems(scope.form().getId());
    long calculatedCount = oaFormItemMapper.countCalculatedRunnableItems(scope.form().getId());
    if (runnableCount > 0 && calculatedCount >= runnableCount) {
      oaFormMapper.update(
          null,
          Wrappers.lambdaUpdate(OaForm.class)
              .set(OaForm::getCalcStatus, "已核算")
              .set(OaForm::getCalcAt, confirmedAt)
              .set(OaForm::getUpdatedAt, confirmedAt)
              .eq(OaForm::getId, scope.form().getId())
              .eq(OaForm::getDeleted, 0));
    }
  }

  @Override
  @Transactional(readOnly = true)
  public int exportVersion(String oaNo, Long oaFormItemId, Long versionId, OutputStream output)
      throws IOException {
    return sheetExporter.exportVersion(oaNo, oaFormItemId, versionId, output);
  }

  private QuoteCostRunWorkbenchResponse baseResponse(
      Scope scope,
      QuoteCostRunSummaryResponse latestTrial,
      QuoteCostRunSummaryResponse latestConfirmed) {
    return baseResponse(scope, latestTrial, latestConfirmed, true);
  }

  private QuoteCostRunWorkbenchResponse baseResponse(
      Scope scope,
      QuoteCostRunSummaryResponse latestTrial,
      QuoteCostRunSummaryResponse latestConfirmed,
      boolean checkCurrentReadiness) {
    QuoteCostRunWorkbenchResponse response = new QuoteCostRunWorkbenchResponse();
    response.setOaNo(scope.oaNo());
    response.setOaFormItemId(scope.oaFormItemId());
    response.setProductCode(scope.productCode());
    response.setPeriodMonth(scope.periodMonth());
    response.setLatestTrial(latestTrial);
    response.setLatestConfirmed(latestConfirmed);
    response.setVersions(versionItems(scope, latestTrial, latestConfirmed));
    // A saved-version read must not scan mutable preparation JSON or validate a new calculation.
    List<String> blockingReasons = checkCurrentReadiness ? readinessBlockingReasons(scope) : List.of();
    response.setBlockingReasons(blockingReasons);
    response.setCanStartTrial(checkCurrentReadiness && blockingReasons.isEmpty());
    return response;
  }

  private void fillResultRows(QuoteCostRunWorkbenchResponse response, Long versionId) {
    fillResultRows(response, versionId, sheetReader.read(response.getOaNo(), response.getOaFormItemId(), versionId).sheet());
  }

  private void fillResultRows(QuoteCostRunWorkbenchResponse response, Long versionId,
      com.sanhua.marketingcost.dto.jjb.JjbReadModel sheet) {
    response.setSheet(sheet);
    CostRunResultDto result = costRunResultService.getResult(versionId);
    if (result != null) {
      response.setResultHeader(result);
    }
    List<CostRunPartItem> parts = partRows(versionId);
    List<CostRunCostItem> costs = costRows(versionId);
    response.setPartItems(parts.stream().map(this::toPartDto).toList());
    response.setCostItems(costs.stream().map(this::toCostDto).toList());
    var display = response.getCurrentDisplayVersion();
    if (display != null && List.of(STATUS_SUCCESS, STATUS_HISTORY, STATUS_CONFIRMED).contains(display.getStatus())) {
      // Reassess already-loaded saved facts for display; never rewrite historical costs or
      // run a new calculation just to correct an old warning classification.
      var totals = costs.stream().filter(row -> "TOTAL".equals(row.getCostCode())).toList();
      boolean complete = parts.size() == intValue(display.getPartItemCount())
          && costs.size() == intValue(display.getCostItemCount()) && totals.size() == 1
          && totals.getFirst().getAmount() != null && display.getTotalCost() != null
          && totals.getFirst().getAmount().compareTo(display.getTotalCost()) == 0;
      DataQuality quality = complete ? assessDataQuality(parts, costs)
          : new DataQuality("WARNING", 1, "成本版本汇总与明细不完整或不一致，请检查原结果");
      applyDisplayQuality(display, quality);
      var latest = response.getLatestConfirmed();
      if (latest != null && Objects.equals(latest.getId(), versionId)) applyDisplayQuality(latest, quality);
    }
  }

  private void applyDisplayQuality(QuoteCostRunSummaryResponse summary, DataQuality quality) {
    summary.setDataQualityStatus(quality.status());
    summary.setDataQualityWarningCount(quality.warningCount());
    summary.setDataQualitySummary(quality.summary());
  }

  private List<String> readinessBlockingReasons(Scope scope) {
    PricePrepareReadinessResult readiness =
        pricePrepareReadinessService.check(
            scope.oaNo(), scope.oaFormItemId(), scope.productCode(), scope.periodMonth());
    if (isReady(readiness)) {
      return List.of();
    }
    List<String> reasons = new ArrayList<>();
    if (readiness == null || !StringUtils.hasText(readiness.getMessage())) {
      reasons.add("价格准备未完成");
    } else {
      reasons.add(readiness.getMessage());
    }
    return reasons;
  }

  private void requireReady(PricePrepareReadinessResult readiness) {
    if (isReady(readiness)) {
      return;
    }
    String message =
        readiness == null || !StringUtils.hasText(readiness.getMessage())
            ? "价格准备未完成，不能发起成本试算"
            : readiness.getMessage();
    throw new QuoteIngestException(message);
  }

  private String requireCurrentPricePrepareNo(
      PricePrepareReadinessResult readiness, QuoteCostRunTrialRequest request) {
    String currentPrepareNo = trimToNull(readiness == null ? null : readiness.getPrepareNo());
    if (currentPrepareNo == null) {
      throw new QuoteIngestException("最终价格快照不存在，请先生成最终价格");
    }
    String requestedPrepareNo = trimToNull(request == null ? null : request.getPricePrepareNo());
    if (requestedPrepareNo != null && !currentPrepareNo.equals(requestedPrepareNo)) {
      throw new QuoteIngestException("最终价格版本已更新，请刷新页面后重新开始核算");
    }
    return currentPrepareNo;
  }

  private boolean isReady(PricePrepareReadinessResult readiness) {
    return readiness != null
        && "READY".equals(readiness.getStatus())
        && "SUCCESS".equals(readiness.getBatchStatus())
        && readiness.getGapCount() == 0;
  }

  private Scope requireScope(String oaNo, Long oaFormItemId, String periodMonth) {
    String oaNoValue = required("oaNo", oaNo);
    String currentBusinessUnit = currentBusinessUnit();
    if (oaFormItemId == null) {
      throw new QuoteIngestException("报价产品行 ID 不能为空");
    }
    OaForm form =
        oaFormMapper.selectOne(
            Wrappers.lambdaQuery(OaForm.class).eq(OaForm::getOaNo, oaNoValue).last("LIMIT 1"));
    if (form == null) {
      throw new QuoteIngestException("报价单不存在: " + oaNoValue);
    }
    OaFormItem item = oaFormItemMapper.selectById(oaFormItemId);
    if (item == null || !form.getId().equals(item.getOaFormId())) {
      throw new QuoteIngestException("报价产品行不存在或不属于当前报价单: " + oaFormItemId);
    }
    String formBusinessUnit = trimToNull(form.getBusinessUnitType());
    String itemBusinessUnit = trimToNull(item.getBusinessUnitType());
    if ((formBusinessUnit != null && !currentBusinessUnit.equals(formBusinessUnit))
        || (itemBusinessUnit != null && !currentBusinessUnit.equals(itemBusinessUnit))
        || (formBusinessUnit == null && itemBusinessUnit == null)) {
      throw new QuoteIngestException("当前业务单元无权访问该报价产品行");
    }
    String period =
        StringUtils.hasText(periodMonth)
            ? pricingPeriods.requireActiveMonth(periodMonth)
            : pricingPeriods.currentMonth();
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, period);
    String productCode =
        required("productCode", QuoteProductIdentityUtils.resolveCostingCode(item));
    return new Scope(form, item, oaNoValue, oaFormItemId, productCode, period, currentBusinessUnit);
  }

  private String currentBusinessUnit() {
    String value = BusinessUnitContext.getCurrentBusinessUnitType();
    if (!StringUtils.hasText(value)) {
      throw new QuoteIngestException("当前业务单元不能为空");
    }
    return value.trim();
  }

  private QuoteCostRunVersion requireOwnedVersion(Scope scope, Long versionId, String costRunNo) {
    QuoteCostRunVersion version;
    if (versionId != null) {
      if (versionId <= 0) {
        throw new QuoteIngestException("成本版本 ID 必须大于0");
      }
      version = versionMapper.selectById(versionId);
    } else {
      version =
          versionMapper.selectOne(
              Wrappers.lambdaQuery(QuoteCostRunVersion.class)
                  .eq(QuoteCostRunVersion::getCostRunNo, required("costRunNo", costRunNo))
                  .last("LIMIT 1"));
    }
    if (version == null
        || !scope.oaNo().equals(version.getOaNo())
        || !scope.oaFormItemId().equals(version.getOaFormItemId())
        || !scope.businessUnitType().equals(version.getBusinessUnitType())) {
      throw new QuoteIngestException("成本版本不属于当前产品行或当前业务单元");
    }
    return version;
  }

  private QuoteCostRunSummaryResponse latestInProgressVersion(Scope scope) {
    return latestVersion(scope, List.of(STATUS_TRIAL, STATUS_RUNNING));
  }

  private QuoteCostRunSummaryResponse latestSuccessfulVersion(Scope scope) {
    return latestVersion(scope, List.of(STATUS_SUCCESS, STATUS_CONFIRMED));
  }

  private QuoteCostRunSummaryResponse latestVersion(Scope scope, List<String> statuses) {
    QuoteCostRunVersion version =
        versionMapper.selectOne(
            Wrappers.lambdaQuery(QuoteCostRunVersion.class)
                .isNull(QuoteCostRunVersion::getRepriceNo)
                .eq(QuoteCostRunVersion::getOaNo, scope.oaNo())
                .eq(QuoteCostRunVersion::getOaFormItemId, scope.oaFormItemId())
                .eq(QuoteCostRunVersion::getProductCode, scope.productCode())
                .eq(QuoteCostRunVersion::getPricingMonth, scope.periodMonth())
                .in(QuoteCostRunVersion::getStatus, statuses)
                .orderByDesc(QuoteCostRunVersion::getConfirmedAt)
                .orderByDesc(QuoteCostRunVersion::getTrialFinishedAt)
                .orderByDesc(QuoteCostRunVersion::getId)
                .last("LIMIT 1"));
    return version == null ? null : summary(version, version.getTotalCost());
  }

  private List<CostRunVersionItemResponse> versionItems(
      Scope scope,
      QuoteCostRunSummaryResponse latestTrial,
      QuoteCostRunSummaryResponse latestConfirmed) {
    List<QuoteCostRunVersion> versions =
        versionMapper.selectList(
            Wrappers.lambdaQuery(QuoteCostRunVersion.class)
                .isNull(QuoteCostRunVersion::getRepriceNo)
                .eq(QuoteCostRunVersion::getOaNo, scope.oaNo())
                .eq(QuoteCostRunVersion::getOaFormItemId, scope.oaFormItemId())
                .eq(QuoteCostRunVersion::getProductCode, scope.productCode())
                .eq(QuoteCostRunVersion::getPricingMonth, scope.periodMonth()));
    if (versions == null || versions.isEmpty()) {
      return List.of();
    }
    Long confirmedVersionId =
        scope.item().getConfirmedCostVersionId() != null
            ? scope.item().getConfirmedCostVersionId()
            : latestConfirmed == null ? null : latestConfirmed.getId();
    Long latestTrialId = latestTrial == null ? null : latestTrial.getId();
    return versions.stream()
        .filter(version -> shouldDisplayVersion(version, latestTrialId))
        .map(version -> toVersionItem(version, confirmedVersionId))
        .sorted(this::compareVersionItem)
        .toList();
  }

  private boolean shouldDisplayVersion(QuoteCostRunVersion version, Long latestTrialId) {
    if (version == null) {
      return false;
    }
    if (!QuoteCostRunStatus.isInProgress(version.getStatus())) {
      return true;
    }
    return latestTrialId != null && latestTrialId.equals(version.getId());
  }

  private CostRunVersionItemResponse toVersionItem(
      QuoteCostRunVersion version, Long confirmedVersionId) {
    CostRunVersionItemResponse item = new CostRunVersionItemResponse();
    item.setId(version.getId());
    item.setCostRunNo(version.getCostRunNo());
    item.setVersionNo(version.getVersionNo());
    item.setDisplayVersionNo(firstText(version.getVersionNo(), version.getCostRunNo()));
    item.setStatus(version.getStatus());
    item.setDisplayStatus(
        displayVersionStatus(version.getStatus(), version.getId(), confirmedVersionId));
    item.setTotalCost(version.getTotalCost());
    item.setFinalQuoteAmount(com.sanhua.marketingcost.service.jjb.JjbProjection.money(version.getFinalQuoteAmount()));
    item.setAlgorithmVersion(version.getAlgorithmVersion());
    item.setPartItemCount(version.getPartItemCount());
    item.setCostItemCount(version.getCostItemCount());
    item.setTrialFinishedAt(businessTimes.trial(version, version.getTrialFinishedAt()));
    item.setConfirmedAt(businessTimes.confirmation(version));
    item.setConfirmedBy(version.getConfirmedBy());
    item.setCanViewSheet(version.getId() != null && StringUtils.hasText(version.getCostRunNo()));
    item.setCanViewTrace(
        !QuoteCostRunStatus.isInProgress(version.getStatus())
            && StringUtils.hasText(version.getCostRunNo()));
    item.setCurrentConfirmed(version.getId() != null && version.getId().equals(confirmedVersionId));
    item.setStale(
        !QuoteCostRunStatus.isInProgress(version.getStatus()) && !item.isCurrentConfirmed());
    return item;
  }

  private String displayVersionStatus(String status, Long id, Long confirmedVersionId) {
    if (STATUS_TRIAL.equals(status)) {
      return "历史试算";
    }
    if (STATUS_RUNNING.equals(status)) {
      return "核算中";
    }
    if (id != null && id.equals(confirmedVersionId)) {
      return "当前成功";
    }
    if (QuoteCostRunStatus.isCurrentSuccess(status) || QuoteCostRunStatus.isHistorical(status)) {
      return "历史版本";
    }
    return firstText(status, "-");
  }

  private int compareVersionItem(
      CostRunVersionItemResponse left, CostRunVersionItemResponse right) {
    int rank = Integer.compare(versionSortRank(left), versionSortRank(right));
    if (rank != 0) {
      return rank;
    }
    int time = compareDesc(versionSortTime(left), versionSortTime(right));
    if (time != 0) {
      return time;
    }
    return compareDesc(left.getId(), right.getId());
  }

  private int versionSortRank(CostRunVersionItemResponse item) {
    if (QuoteCostRunStatus.isInProgress(item.getStatus())) {
      return 0;
    }
    if (item.isCurrentConfirmed()) {
      return 1;
    }
    return 2;
  }

  private LocalDateTime versionSortTime(CostRunVersionItemResponse item) {
    return item.getConfirmedAt() != null ? item.getConfirmedAt() : item.getTrialFinishedAt();
  }

  private <T extends Comparable<T>> int compareDesc(T left, T right) {
    if (left == null && right == null) {
      return 0;
    }
    if (left == null) {
      return 1;
    }
    if (right == null) {
      return -1;
    }
    return right.compareTo(left);
  }

  private List<CostRunPartItem> partRows(Long versionId) {
    return partItemMapper.selectList(
        Wrappers.lambdaQuery(CostRunPartItem.class)
            .eq(CostRunPartItem::getCostRunVersionId, versionId)
            .orderByAsc(CostRunPartItem::getId));
  }

  private List<CostRunCostItem> costRows(Long versionId) {
    return costItemMapper.selectList(
        Wrappers.lambdaQuery(CostRunCostItem.class)
            .eq(CostRunCostItem::getCostRunVersionId, versionId)
            .orderByAsc(CostRunCostItem::getLineNo)
            .orderByAsc(CostRunCostItem::getId));
  }

  private QuoteCostRunSummaryResponse summary(QuoteCostRunVersion version, BigDecimal totalCost) {
    QuoteCostRunSummaryResponse response = new QuoteCostRunSummaryResponse();
    response.setId(version.getId());
    response.setCostRunNo(version.getCostRunNo());
    response.setVersionNo(version.getVersionNo());
    response.setOaNo(version.getOaNo());
    response.setOaFormItemId(version.getOaFormItemId());
    response.setProductCode(version.getProductCode());
    response.setPricingMonth(version.getPricingMonth());
    response.setResultPeriod(version.getResultPeriod());
    response.setPricePrepareNo(version.getPricePrepareNo());
    response.setOaPricePrepareNo(version.getOaPricePrepareNo());
    response.setFinancePricePrepareNo(version.getFinancePricePrepareNo());
    response.setFinanceCuPrice(version.getFinanceCuPrice());
    response.setOaCuPrice(version.getOaCuPrice());
    response.setFinanceCuPricePerTon(toPerTon(version.getFinanceCuPrice()));
    response.setOaCuPricePerTon(toPerTon(version.getOaCuPrice()));
    response.setFinanceBasePriceId(version.getFinanceBasePriceId());
    response.setStatus(version.getStatus());
    response.setSourceRevision(version.getSourceRevision());
    response.setTechDataVersionId(version.getTechDataVersionId());
    response.setTechDataVersionNo(version.getTechDataVersionNo());
    response.setTechDataSource(version.getTechDataSource());
    response.setTechDataInputJson(version.getTechDataInputJson());
    response.setTechDataRetrievedAt(version.getTechDataRetrievedAt());
    response.setDataQualityStatus(version.getDataQualityStatus());
    response.setDataQualityWarningCount(version.getDataQualityWarningCount());
    response.setDataQualitySummary(version.getDataQualitySummary());
    response.setTotalCost(totalCost);
    response.setFinanceBaseTotalCost(totalCost);
    response.setFinanceMaterialCost(version.getFinanceMaterialCost());
    response.setOaMaterialCost(version.getOaMaterialCost());
    response.setCuMaterialAdjustment(version.getCuMaterialAdjustment());
    response.setFinalQuoteAmount(version.getFinalQuoteAmount());
    response.setPartItemCount(version.getPartItemCount());
    response.setCostItemCount(version.getCostItemCount());
    response.setTrialStartedAt(businessTimes.trial(version, version.getTrialStartedAt()));
    response.setTrialFinishedAt(businessTimes.trial(version, version.getTrialFinishedAt()));
    response.setConfirmedBy(version.getConfirmedBy());
    response.setConfirmedAt(businessTimes.confirmation(version));
    response.setConfirmMessage(version.getConfirmMessage());
    return response;
  }

  private BigDecimal toPerTon(BigDecimal pricePerKg) {
    return pricePerKg == null ? null : pricePerKg.multiply(KG_PER_TON);
  }

  private record DataQuality(String status, int warningCount, String summary) {}

  private CostRunPartItemDto toPartDto(CostRunPartItem item) {
    CostRunPartItemDto dto = new CostRunPartItemDto();
    dto.setId(item.getId());
    dto.setBomRowId(item.getBomRowId());
    dto.setPricePrepareItemId(item.getPricePrepareItemId());
    dto.setOaNo(item.getOaNo());
    dto.setProductCode(item.getProductCode());
    dto.setPartCode(item.getPartCode());
    dto.setPartName(item.getPartName());
    dto.setPartDrawingNo(item.getPartDrawingNo());
    dto.setPartQty(item.getQty());
    dto.setTechnicalModuleType(item.getTechnicalModuleType());
    dto.setMaterial(item.getMaterial());
    dto.setShapeAttr(item.getShapeAttr());
    dto.setPriceSource(item.getPriceSource());
    dto.setUnitPrice(item.getUnitPrice());
    dto.setAmount(item.getAmount());
    dto.setRemark(item.getRemark());
    dto.setPriceOrgCode(item.getPriceOrgCode());
    dto.setMaterialOrganizationCode(item.getMaterialOrganizationCode());
    return dto;
  }

  private CostRunCostItemDto toCostDto(CostRunCostItem item) {
    CostRunCostItemDto dto = new CostRunCostItemDto();
    dto.setId(item.getId());
    dto.setCostCode(item.getCostCode());
    dto.setCostName(item.getCostName());
    dto.setBaseAmount(item.getBaseAmount());
    dto.setRate(item.getRate());
    dto.setAmount(item.getAmount());
    dto.setRemark(item.getRemark());
    dto.setCategory(item.getCategory());
    return dto;
  }

  private String required(String field, String value) {
    if (!StringUtils.hasText(value)) {
      throw new QuoteIngestException(field + " 不能为空");
    }
    return value.trim();
  }

  private String firstText(String... values) {
    if (values == null) {
      return null;
    }
    for (String value : values) {
      if (StringUtils.hasText(value)) {
        return value.trim();
      }
    }
    return null;
  }

  private String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }

  private record Scope(
      OaForm form,
      OaFormItem item,
      String oaNo,
      Long oaFormItemId,
      String productCode,
      String periodMonth,
      String businessUnitType) {}
}
