package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.financequote.FinancePricePrepareGenerateResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareBatchPageResponse;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareBatchQueryRequest;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGapPageResponse;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGapQueryRequest;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareItemPageResponse;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareItemQueryRequest;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareReadinessResult;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareDifferenceResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareDifferenceSummary;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareScenarioResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionResponse;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.PricePrepareBatch;
import com.sanhua.marketingcost.entity.PricePrepareGap;
import com.sanhua.marketingcost.entity.PricePrepareItem;
import com.sanhua.marketingcost.entity.QuoteBomStatus;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteBomStatusMapper;
import com.sanhua.marketingcost.service.FinancePricePrepareService;
import com.sanhua.marketingcost.service.PricePrepareQueryService;
import com.sanhua.marketingcost.service.PricePrepareReadinessService;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotePriceRenewal;
import com.sanhua.marketingcost.service.QuotePriceTypeRecognitionService;
import com.sanhua.marketingcost.service.concurrent.RetryOnConcurrency;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader.MissingPublicationException;
import com.sanhua.marketingcost.service.financefactor.QuoteFinanceFactorReader;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.pricing.FactorPriceUnit;
import com.sanhua.marketingcost.service.pricing.PriceFactorContext;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceSnapshotRequired;
import org.springframework.util.StringUtils;

@Service
public class QuotePricePrepareWorkbenchServiceImpl implements QuotePricePrepareWorkbenchService {
  @org.springframework.beans.factory.annotation.Autowired
  private QuoteModelBomProducts modelProducts;

  private final QuotePricingPeriod pricingPeriods;
  private final TransactionTemplate priceTransaction;

  private static final int DEFAULT_PAGE = 1;
  private static final int DEFAULT_PAGE_SIZE = 200;
  private static final int GAP_PAGE_SIZE = 500;
  private static final int SCENARIO_PAGE_SIZE = 500;

  private final com.sanhua.marketingcost.service.technicaldata.TechnicalPriceCorrectionService
      technicalCorrections;
  private final PricePrepareInputRevisionService inputRevisions;
  private final OaFormMapper oaFormMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final QuoteBomStatusMapper quoteBomStatusMapper;
  private final QuotePriceTypeRecognitionService priceTypeRecognitionService;
  private final PricePrepareService pricePrepareService;
  private final FinancePricePrepareService financePricePrepareService;
  private final QuoteFinanceFactorReader financeFactors;
  private final PricePrepareQueryService pricePrepareQueryService;
  private final PricePrepareReadinessService pricePrepareReadinessService;
  private final com.sanhua.marketingcost.service.pricing.SupplierPriceReviewMaterials reviewMaterials;
  private final MaterialMasterRawMapper materialMaster;

  public QuotePricePrepareWorkbenchServiceImpl(
      OaFormMapper oaFormMapper,
      OaFormItemMapper oaFormItemMapper,
      QuoteBomStatusMapper quoteBomStatusMapper,
      QuotePriceTypeRecognitionService priceTypeRecognitionService,
      PricePrepareService pricePrepareService,
      FinancePricePrepareService financePricePrepareService,
      QuoteFinanceFactorReader financeFactors,
      PricePrepareQueryService pricePrepareQueryService,
      PricePrepareReadinessService pricePrepareReadinessService,
      com.sanhua.marketingcost.service.technicaldata.TechnicalPriceCorrectionService
          technicalCorrections,
      PricePrepareInputRevisionService inputRevisions,
      QuotePricingPeriod pricingPeriods,
      com.sanhua.marketingcost.service.pricing.SupplierPriceReviewMaterials reviewMaterials,
      MaterialMasterRawMapper materialMaster, PlatformTransactionManager transactions) {
    this.reviewMaterials = reviewMaterials;
    this.materialMaster = materialMaster;
    this.pricingPeriods = pricingPeriods;
    this.priceTransaction = new TransactionTemplate(transactions);
    this.priceTransaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    this.inputRevisions = inputRevisions;
    this.technicalCorrections = technicalCorrections;
    this.oaFormMapper = oaFormMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.quoteBomStatusMapper = quoteBomStatusMapper;
    this.priceTypeRecognitionService = priceTypeRecognitionService;
    this.pricePrepareService = pricePrepareService;
    this.financePricePrepareService = financePricePrepareService;
    this.financeFactors = financeFactors;
    this.pricePrepareQueryService = pricePrepareQueryService;
    this.pricePrepareReadinessService = pricePrepareReadinessService;
  }

  @Override
  public QuotePricePrepareWorkbenchResponse getPricePrepare(
      String oaNo, Long oaFormItemId, String periodMonth) {
    Scope scope = resolveScope(oaNo, oaFormItemId, periodMonth);
    return queryResponse(scope);
  }

  @Override
  public java.util.Optional<MonthlyQuotePriceRenewal.Result> renewMonthlyPrices(
      String oaNo, Long oaFormItemId, String periodMonth) {
    Scope scope = resolveScope(oaNo, oaFormItemId, periodMonth);
    verifyPriceRecognition(scope);
    return pricePrepareService.renewMonthlyPrices(buildOaGenerateRequest(scope, null, true));
  }

  @Override
  @Transactional(readOnly = true)
  public QuotePricePrepareWorkbenchResponse currentForCosting(
      String oaNo, Long oaFormItemId, String periodMonth) {
    Scope scope = resolveScope(oaNo, oaFormItemId, periodMonth);
    var readiness = pricePrepareReadinessService.check(oaNo, oaFormItemId, scope.topProductCode(), scope.periodMonth());
    if (readiness == null || !"READY".equals(readiness.getStatus())
        || readiness.getSourceRevision() == null) return null;
    try {
      if (!inputRevisions.isCurrent(scope.oaNo(), scope.oaFormItemId(), scope.periodMonth(),
          readiness.getPrepareNo(), readiness.getSourceRevision()))
        return null;
    } catch (com.sanhua.marketingcost.service.EffectiveTechnicalDataException pendingApproval) {
      return null;
    }
    var batches = loadBatches(scope);
    var pair = selectScenarioPair(batches == null ? List.of() : batches.getRecords(), readiness.getPrepareNo());
    if (!isCompletedScenarioPair(pair)
        || !java.util.Objects.equals(readiness.getPrepareNo(), pair.oaBatch().getPrepareNo())) return null;
    var asOf = pair.oaBatch().getPriceAsOfTime();
    if (asOf == null || !asOf.toLocalDate().equals(CostPricingPeriodUtils.currentPricingDate())) return null;
    if (!verifyPriceRecognition(scope).getPriceInputIssues().isEmpty()) return null;
    // 核算只需已验证的批次与修订；供应商展示、两侧明细和差额仍由页面查询加载。
    var response = baseResponse(scope);
    response.setReadiness(readiness);
    response.setSourceRevision(readiness.getSourceRevision());
    return response;
  }

  @Override
  @Transactional(readOnly = true)
  public QuotePricePrepareWorkbenchResponse checkPriceSources(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request) {
    Scope scope =
        resolveScope(oaNo, oaFormItemId, request == null ? null : request.getPeriodMonth());
    var recognition = verifyPriceRecognition(scope);
    if (!recognition.getPriceInputIssues().isEmpty() || request != null && request.isRefreshCandidates()) {
      var response = baseResponse(scope);
      response.setBatches(loadBatches(scope));
      return previewResponse(scope, request,
          pricePrepareService.calculate(buildOaGenerateRequest(scope, request, true)), response);
    }
    var readiness = pricePrepareReadinessService.check(
        scope.oaNo(), scope.oaFormItemId(), scope.topProductCode(), scope.periodMonth());
    if (readiness == null || !"READY".equalsIgnoreCase(readiness.getStatus())) {
      var response = baseResponse(scope);
      response.setBatches(loadBatches(scope));
      return previewResponse(scope, request,
          pricePrepareService.calculate(buildOaGenerateRequest(scope, request, true)), response);
    }
    QuotePricePrepareWorkbenchResponse persisted = queryResponse(scope, readiness);
    if (hasCompletedScenarioPair(persisted)
        && inputRevisions.isCurrent(
            scope.oaNo(),
            scope.oaFormItemId(),
            scope.periodMonth(),
            persisted.getReadiness().getPrepareNo(), persisted.getReadiness().getSourceRevision())) {
      return persisted;
    }
    PricePrepareCalculationResult calculation =
        pricePrepareService.calculate(buildOaGenerateRequest(scope, request, true));
    return previewResponse(scope, request, calculation, persisted);
  }

  @Override
  @Transactional(readOnly = true)
  public QuotePricePrepareWorkbenchResponse checkSupplierReviewCandidates(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request) {
    Scope scope = resolveScope(oaNo, oaFormItemId, request.getPeriodMonth());
    verifyPriceRecognition(scope);
    var calculation = pricePrepareService.calculate(buildOaGenerateRequest(scope, request, true));
    var response = new QuotePricePrepareWorkbenchResponse();
    response.setOaNo(scope.oaNo());
    response.setOaFormItemId(scope.oaFormItemId());
    response.setPeriodMonth(scope.periodMonth());
    response.setSupplierPriceReviews(calculation.getSupplierPriceReviews());
    reviewMaterials.restoreHighest(response, calculation.getItems());
    response.setSupplierPriceReviewMaterials(reviewMaterials.describe(response.getSupplierPriceReviews()));
    return response;
  }

  @Override
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=true)
  public QuotePricePrepareWorkbenchResponse generate(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request) {
    return generate(oaNo, oaFormItemId, request, false);
  }

  @Override
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=true)
  public QuotePricePrepareWorkbenchResponse generateForCosting(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request) {
    return generate(oaNo, oaFormItemId, request, true);
  }

  private QuotePricePrepareWorkbenchResponse generate(String oaNo, Long oaFormItemId,
      QuotePricePrepareGenerateRequest request, boolean costingOnly) {
    boolean ownsTransaction = !TransactionSynchronizationManager.isActualTransactionActive();
    try {
      return priceTransaction.execute(
          status -> generateInTransaction(oaNo, oaFormItemId, request, ownsTransaction, null, costingOnly));
    } catch (MonthlyPriceSnapshotRequired snapshot) {
      if (!ownsTransaction) throw snapshot;
      // Keep the outer quotation fence while reopening the read view. A genuine input
      // change in the second transaction still follows the normal bounded retry.
      return priceTransaction.execute(
          status -> generateInTransaction(oaNo, oaFormItemId, request, true, snapshot, costingOnly));
    }
  }

  private QuotePricePrepareWorkbenchResponse generateInTransaction(String oaNo, Long oaFormItemId,
      QuotePricePrepareGenerateRequest request, boolean ownsTransaction, MonthlyPriceSnapshotRequired snapshot,
      boolean costingOnly) {
    Scope scope =
        resolveScope(oaNo, oaFormItemId, request == null ? null : request.getPeriodMonth(), true);
    var recognition = verifyPriceRecognition(scope);
    if (request != null && request.getScenarioType() == QuotePriceScenarioType.FINANCE_QUOTE_BASE) {
      if (!recognition.getPriceInputIssues().isEmpty()) {
        throw new QuoteIngestException(recognition.getPriceInputIssues().getFirst().message()
            + "，请先在「价格源维护」补齐资料并重新生成价格");
      }
      if (request.getVariableOverrides() != null && !request.getVariableOverrides().isEmpty()) {
        throw new QuoteIngestException("财务Cu价格必须读取当月财务基准，不接受页面传价");
      }
      FinancePricePrepareGenerateResult finance =
          financePricePrepareService.generateFromOa(
              requireText(request.getSourcePrepareNo(), "OA价格准备批次号"));
      PricePrepareGenerateResult result = finance.prepareResult();
      validateFinanceResult(scope, result);
      QuotePricePrepareWorkbenchResponse response = queryResponse(scope);
      response.setGeneratedResult(result);
      response.setSourceRevision(
          inputRevisions.bind(
              scope.oaNo(),
              scope.oaFormItemId(),
              scope.periodMonth(),
              request.getSourcePrepareNo(),
              result.getPrepareNo()));
      return response;
    }
    com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest generateRequest =
        buildOaGenerateRequest(scope, request, false);
    PricePrepareGenerateResult result = ownsTransaction
        ? pricePrepareService.generateForWorkbench(generateRequest, snapshot)
        : pricePrepareService.generate(generateRequest);
    FinancePricePrepareGenerateResult finance = null;
    if (shouldGenerateFinanceComparison(request, result)) {
      finance = financePricePrepareService.generateFromOa(result.getPrepareNo());
      validateFinanceResult(scope, finance.prepareResult());
    }
    String inputRevision =
        inputRevisions.bind(
            scope.oaNo(),
            scope.oaFormItemId(),
            scope.periodMonth(),
            result.getPrepareNo(),
            finance == null ? null : finance.prepareResult().getPrepareNo());
    var readiness = pricePrepareReadinessService.check(
        scope.oaNo(), scope.oaFormItemId(), scope.topProductCode(), scope.periodMonth());
    boolean completeForCosting = costingOnly && finance != null
        && "SUCCESS".equals(finance.prepareResult().getStatus())
        && readiness != null && "READY".equals(readiness.getStatus())
        && "SUCCESS".equals(readiness.getBatchStatus()) && readiness.getGapCount() == 0
        && result.getPrepareNo().equals(readiness.getPrepareNo())
        && inputRevision != null && inputRevision.equals(readiness.getSourceRevision());
    QuotePricePrepareWorkbenchResponse response;
    if (completeForCosting) {
      // Both scenarios were validated and bound above. Page rows and price differences
      // are loaded on demand, after the quotation write transaction has completed.
      response = baseResponse(scope);
      response.setReadiness(readiness);
    } else {
      response = queryResponse(scope, readiness);
    }
    response.setSourceRevision(inputRevision);
    response.setGeneratedResult(result);
    if (finance != null) {
      response.setFinanceGeneratedResult(finance.prepareResult());
      response.setFinanceBasePriceId(finance.financeBasePriceId());
      response.setFinanceCuPricePerKg(finance.financeCuPricePerKg());
      response.setFinanceCuPricePerTon(toPerTon(finance.financeCuPricePerKg()));
    }
    return response;
  }

  private com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest
      buildOaGenerateRequest(
          Scope scope, QuotePricePrepareGenerateRequest request, boolean preview) {
    com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest generateRequest =
        new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    generateRequest.setOaNo(scope.oaNo());
    generateRequest.setOaFormItemId(scope.oaFormItemId());
    generateRequest.setTopProductCode(scope.topProductCode());
    generateRequest.setTopProductCodes(List.of(scope.topProductCode()));
    generateRequest.setPeriodMonth(scope.periodMonth());
    generateRequest.setPriceAsOfTime(request == null ? null : request.getPriceAsOfTime());
    generateRequest.setBusinessUnitType(scope.businessUnitType());
    generateRequest.setSourceType(scope.bomSourceType());
    if (preview) {
      generateRequest.setScenarioType(QuotePriceScenarioType.OA_LOCKED);
    } else if (request != null) {
      generateRequest.setScenarioType(request.getScenarioType());
      generateRequest.setScenarioGroupNo(request.getScenarioGroupNo());
      generateRequest.setSourcePrepareNo(request.getSourcePrepareNo());
      generateRequest.setVariableOverrides(request.getVariableOverrides());
    }
    return generateRequest;
  }

  private QuotePricePrepareWorkbenchResponse previewResponse(
      Scope scope, QuotePricePrepareGenerateRequest request, PricePrepareCalculationResult calculation,
      QuotePricePrepareWorkbenchResponse response) {
    List<PricePrepareItem> items =
        calculation == null || calculation.getItems() == null ? List.of() : calculation.getItems();
    List<PricePrepareGap> gapRecords =
        calculation == null || calculation.getGaps() == null ? List.of() : calculation.getGaps();
    // 纯检查不落库，因此不会经过 pageGaps 的展示字段补齐；这里复用同一只读补齐逻辑，
    // 确保前端能按第三步确认结果正确区分固定价、联动价、区间价等缺口。
    pricePrepareQueryService.enrichGaps(gapRecords);
    response.setItems(new PricePrepareItemPageResponse(items.size(), items));
    PricePrepareGapPageResponse gaps =
        new PricePrepareGapPageResponse(gapRecords.size(), gapRecords);
    response.setGaps(gaps);
    PricePrepareGenerateResult preview = calculation == null ? null : calculation.getSummary();
    response.setReadiness(previewReadiness(preview, gaps));
    // 纯检查只返回本次候选明细，不把任何旧批次标为本次已生成的最终价格。
    populateScenarioComparison(response, scope, new PricePrepareBatchPageResponse(0, List.of()));
    if (request != null && Boolean.TRUE.equals(request.getIncludeFinanceComparison()) && !items.isEmpty()) {
      // 和正式生成使用同一份 OA 用量。缺价时保留能核对的明细，不把缺价行当成 0 元。
      var ready = items.stream().filter(row -> "READY".equals(row.getStatus())).toList();
      var projected = financePricePrepareService.preview(ready);
      var finance = new PricePrepareItemPageResponse(projected.size(), projected);
      response.getOaScenario().setItems(response.getItems());
      response.getFinanceScenario().setItems(finance);
      if (ready.size() == items.size() && gapRecords.isEmpty()) populateDifferences(response, response.getItems(), finance);
    }
    response.setSupplierPriceReviews(
        calculation == null ? List.of() : calculation.getSupplierPriceReviews());
    reviewMaterials.restoreHighest(response, items);
    response.setSupplierPriceReviewMaterials(reviewMaterials.describe(response.getSupplierPriceReviews()));
    com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation.enrich(response);
    return response;
  }

  private PricePrepareReadinessResult previewReadiness(
      PricePrepareGenerateResult preview, PricePrepareGapPageResponse gaps) {
    if (preview != null
        && "SUCCESS".equalsIgnoreCase(preview.getStatus())
        && preview.getGapCount() == 0) {
      PricePrepareReadinessResult ready =
          PricePrepareReadinessResult.ready(null, preview.getPeriodMonth(), preview.getStatus());
      ready.setMessage("价格源检查已完成，未发现缺口");
      return ready;
    }
    String status =
        preview == null || !StringUtils.hasText(preview.getStatus())
            ? "FAILED"
            : preview.getStatus();
    int gapCount = preview == null ? 0 : preview.getGapCount();
    String message =
        preview == null || !StringUtils.hasText(preview.getMessage())
            ? "价格源检查失败"
            : preview.getMessage();
    boolean missingRecovery = gaps.getRecords().stream().anyMatch(OutsourceScrapIssue::appliesTo);
    return PricePrepareReadinessResult.notReady(
        status,
        !missingRecovery,
        missingRecovery,
        message,
        null,
        preview == null ? null : preview.getPeriodMonth(),
        status,
        gapCount,
        previewGapSummaries(gaps));
  }

  private List<String> previewGapSummaries(PricePrepareGapPageResponse page) {
    List<PricePrepareGap> gaps =
        page == null || page.getRecords() == null ? List.of() : page.getRecords();
    return gaps.stream()
        .limit(5)
        .map(
            gap ->
                firstText(firstText(gap.getGapMaterialCode(), gap.getMaterialCode()), "-")
                    + ": "
                    + firstText(gap.getMessage(), "未说明"))
        .toList();
  }

  private boolean hasCompletedScenarioPair(QuotePricePrepareWorkbenchResponse response) {
    return response != null
        && response.getReadiness() != null
        && "READY".equalsIgnoreCase(response.getReadiness().getStatus())
        && response.getOaScenario() != null
        && response.getFinanceScenario() != null
        && isSuccessfulBatch(response.getOaScenario().getBatch())
        && isSuccessfulBatch(response.getFinanceScenario().getBatch())
        && response.getReadiness().getPrepareNo() != null
        && response
            .getReadiness()
            .getPrepareNo()
            .equals(response.getOaScenario().getBatch().getPrepareNo());
  }

  private boolean shouldGenerateFinanceComparison(
      QuotePricePrepareGenerateRequest request, PricePrepareGenerateResult result) {
    return result != null
        && "SUCCESS".equals(result.getStatus())
        && result.getGapCount() == 0
        && (request == null || !Boolean.FALSE.equals(request.getIncludeFinanceComparison()));
  }

  private void validateFinanceResult(Scope scope, PricePrepareGenerateResult result) {
    if (result == null
        || !scope.oaNo().equals(result.getOaNo())
        || !scope.oaFormItemId().equals(result.getOaFormItemId())
        || !scope.topProductCode().equals(result.getTopProductCode())
        || !scope.periodMonth().equals(result.getPeriodMonth())) {
      throw new QuoteIngestException("OA来源批次与当前产品或月份不一致");
    }
  }

  private QuotePricePrepareWorkbenchResponse queryResponse(Scope scope) {
    return queryResponse(scope, pricePrepareReadinessService.check(
        scope.oaNo(), scope.oaFormItemId(), scope.topProductCode(), scope.periodMonth()));
  }

  private QuotePricePrepareWorkbenchResponse baseResponse(Scope scope) {
    QuotePricePrepareWorkbenchResponse response = new QuotePricePrepareWorkbenchResponse();
    response.setTechnicalPriceCorrection(
        technicalCorrections.get(scope.oaNo(), scope.oaFormItemId(), scope.periodMonth()));
    response.setOaNo(scope.oaNo());
    response.setOaFormItemId(scope.oaFormItemId());
    response.setTopProductCode(scope.topProductCode());
    response.setPeriodMonth(scope.periodMonth());
    return response;
  }

  private PricePrepareBatchPageResponse loadBatches(Scope scope) {
    PricePrepareBatchQueryRequest batchQuery = new PricePrepareBatchQueryRequest();
    batchQuery.setOaNo(scope.oaNo());
    batchQuery.setOaFormItemId(scope.oaFormItemId());
    batchQuery.setTopProductCode(scope.topProductCode());
    batchQuery.setPeriodMonth(scope.periodMonth());
    batchQuery.setPage(DEFAULT_PAGE);
    batchQuery.setPageSize(DEFAULT_PAGE_SIZE);
    return pricePrepareQueryService.pageBatches(batchQuery);
  }

  private QuotePricePrepareWorkbenchResponse queryResponse(Scope scope, PricePrepareReadinessResult readiness) {
    QuotePricePrepareWorkbenchResponse response = baseResponse(scope);
    response.setReadiness(readiness);
    PricePrepareBatchPageResponse batches = loadBatches(scope);
    response.setBatches(batches);
    PricePrepareItemQueryRequest itemQuery = new PricePrepareItemQueryRequest();
    itemQuery.setOaNo(scope.oaNo());
    itemQuery.setOaFormItemId(scope.oaFormItemId());
    itemQuery.setTopProductCode(scope.topProductCode());
    itemQuery.setPeriodMonth(scope.periodMonth());
    itemQuery.setPage(DEFAULT_PAGE);
    itemQuery.setPageSize(DEFAULT_PAGE_SIZE);
    // 当前输入已缺价时，旧批次只能作为冻结历史保留，不能再冒充当前最终单价。
    response.setItems(
        currentPricesUnavailable(response)
            ? new PricePrepareItemPageResponse(0, List.of())
            : pricePrepareQueryService.pageItems(itemQuery));
    PricePrepareGapQueryRequest gapQuery = new PricePrepareGapQueryRequest();
    gapQuery.setOaNo(scope.oaNo());
    gapQuery.setOaFormItemId(scope.oaFormItemId());
    gapQuery.setTopProductCode(scope.topProductCode());
    gapQuery.setPeriodMonth(scope.periodMonth());
    response.setGaps(allCurrentGaps(gapQuery));
    populateScenarioComparison(response, scope, batches);
    return response;
  }

  private PricePrepareGapPageResponse allCurrentGaps(PricePrepareGapQueryRequest query) {
    query.setPageSize(GAP_PAGE_SIZE);
    List<PricePrepareGap> records = new ArrayList<>();
    long total;
    int page = DEFAULT_PAGE;
    do {
      query.setPage(page++);
      PricePrepareGapPageResponse result = pricePrepareQueryService.pageGaps(query);
      if (result == null || result.getRecords() == null || result.getRecords().isEmpty()) break;
      records.addAll(result.getRecords());
      total = result.getTotal();
    } while (records.size() < total);
    return new PricePrepareGapPageResponse(records.size(), records);
  }

  private void populateScenarioComparison(
      QuotePricePrepareWorkbenchResponse response,
      Scope scope,
      PricePrepareBatchPageResponse batches) {
    List<PricePrepareBatch> records =
        batches == null || batches.getRecords() == null ? List.of() : batches.getRecords();
    ScenarioPair pair =
        currentPricesUnavailable(response)
            ? null
            : selectScenarioPair(
                records,
                response.getReadiness() == null ? null : response.getReadiness().getPrepareNo());
    PricePrepareBatch oaBatch = pair == null ? null : pair.oaBatch();
    PricePrepareBatch financeBatch = pair == null ? null : pair.financeBatch();

    QuotePricePrepareScenarioResponse oaScenario =
        scenario(QuotePriceScenarioType.OA_LOCKED.name(), oaBatch);
    QuotePricePrepareScenarioResponse financeScenario =
        scenario(QuotePriceScenarioType.FINANCE_QUOTE_BASE.name(), financeBatch);
    // 缺价时隐藏旧成功单价，但本次未完成批次的审核事项仍是用户补齐价格的入口。
    // 批次查询按最新在前返回；确认时还会重新校验当前候选指纹。
    PricePrepareBatch reviewBatch =
        currentPricesUnavailable(response)
            ? records.stream().filter(this::isOaBatch).findFirst().orElse(null)
            : oaBatch;
    response.setSupplierPriceReviews(
        reviewBatch == null || reviewBatch.getSupplierPriceReviews() == null
            ? List.of()
            : reviewBatch.getSupplierPriceReviews());
    com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation.enrich(response);
    response.setOaScenario(oaScenario);
    response.setFinanceScenario(financeScenario);
    reviewMaterials.restoreHighest(response);
    response.setSupplierPriceReviewMaterials(reviewMaterials.describe(response.getSupplierPriceReviews()));
    if (isCompletedScenarioPair(pair)) {
      FinancePricePrepareGenerateResult prepared =
          financePricePrepareService.loadPreparedFromOa(oaBatch.getPrepareNo());
      validateFinanceResult(scope, prepared.prepareResult());
      if (!financeBatch.getPrepareNo().equals(prepared.financePrepareNo())) {
        throw new QuoteIngestException("财务场景已变化，请重新读取价格准备结果");
      }
      // 页面与单价共用已完成批次的财务输入，不用另一张当前价格表覆盖快照。
      response.setFinanceBasePriceId(prepared.financeBasePriceId());
      response.setFinanceCuPricePerKg(prepared.financeCuPricePerKg());
      response.setFinanceCuPricePerTon(toPerTon(prepared.financeCuPricePerKg()));
    } else {
      populateFinanceBase(response, scope);
    }
    populateDifferences(response, oaScenario.getItems(), financeScenario.getItems());
  }

  private boolean currentPricesUnavailable(QuotePricePrepareWorkbenchResponse response) {
    return response.getReadiness() != null
        && !"READY".equalsIgnoreCase(response.getReadiness().getStatus());
  }

  private QuotePricePrepareScenarioResponse scenario(String scenarioType, PricePrepareBatch batch) {
    QuotePricePrepareScenarioResponse response = new QuotePricePrepareScenarioResponse();
    response.setScenarioType(scenarioType);
    response.setBatch(batch);
    response.setItems(
        batch == null
            ? new PricePrepareItemPageResponse(0, List.of())
            : loadItems(batch.getPrepareNo()));
    return response;
  }

  private PricePrepareItemPageResponse loadItems(String prepareNo) {
    PricePrepareItemQueryRequest query = new PricePrepareItemQueryRequest();
    query.setPrepareNo(prepareNo);
    query.setPage(DEFAULT_PAGE);
    query.setPageSize(SCENARIO_PAGE_SIZE);
    return pricePrepareQueryService.pageItems(query);
  }

  private boolean isOaBatch(PricePrepareBatch batch) {
    return batch != null
        && (!StringUtils.hasText(batch.getScenarioType())
            || QuotePriceScenarioType.OA_LOCKED.name().equals(batch.getScenarioType()));
  }

  private boolean isFinanceBatchFor(PricePrepareBatch batch, String oaPrepareNo) {
    return batch != null
        && QuotePriceScenarioType.FINANCE_QUOTE_BASE.name().equals(batch.getScenarioType())
        && oaPrepareNo != null
        && oaPrepareNo.equals(batch.getSourcePrepareNo());
  }

  private ScenarioPair selectScenarioPair(
      List<PricePrepareBatch> records, String currentOaPrepareNo) {
    if (StringUtils.hasText(currentOaPrepareNo)) {
      PricePrepareBatch currentOa =
          (records == null ? List.<PricePrepareBatch>of() : records)
              .stream()
                  .filter(this::isOaBatch)
                  .filter(batch -> currentOaPrepareNo.equals(batch.getPrepareNo()))
                  .findFirst()
                  .orElse(null);
      if (currentOa != null) {
        return new ScenarioPair(currentOa, findFinanceBatch(records, currentOa));
      }
    }
    ScenarioPair latestOa = null;
    for (PricePrepareBatch batch : records == null ? List.<PricePrepareBatch>of() : records) {
      if (!isOaBatch(batch)) {
        continue;
      }
      PricePrepareBatch finance = findFinanceBatch(records, batch);
      ScenarioPair candidate = new ScenarioPair(batch, finance);
      if (latestOa == null) {
        latestOa = candidate;
      }
      if (isCompletedScenarioPair(candidate)) {
        return candidate;
      }
    }
    return latestOa;
  }

  private PricePrepareBatch findFinanceBatch(
      List<PricePrepareBatch> records, PricePrepareBatch oaBatch) {
    if (oaBatch == null) {
      return null;
    }
    return (records == null ? List.<PricePrepareBatch>of() : records)
        .stream()
            .filter(batch -> isFinanceBatchFor(batch, oaBatch.getPrepareNo()))
            .filter(
                batch ->
                    !StringUtils.hasText(oaBatch.getScenarioGroupNo())
                        || oaBatch.getScenarioGroupNo().equals(batch.getScenarioGroupNo()))
            .findFirst()
            .orElse(null);
  }

  private boolean isCompletedScenarioPair(ScenarioPair pair) {
    return pair != null
        && isSuccessfulBatch(pair.oaBatch())
        && isSuccessfulBatch(pair.financeBatch());
  }

  private boolean isSuccessfulBatch(PricePrepareBatch batch) {
    return batch != null
        && "SUCCESS".equalsIgnoreCase(batch.getStatus())
        && (batch.getGapCount() == null || batch.getGapCount() == 0);
  }

  private void populateFinanceBase(QuotePricePrepareWorkbenchResponse response, Scope scope) {
    try {
      var base =
          financeFactors.read(
              scope.oaNo(), scope.oaFormItemId(), scope.periodMonth(), scope.businessUnitType(),
              scope.topProductCode());
      var price = base.requiredPrice(PriceFactorContext.COPPER, FactorPriceUnit.CNY_KG, true);
      response.setFinanceCuPricePerKg(price);
      response.setFinanceCuPricePerTon(toPerTon(price));
    } catch (MissingPublicationException ignored) {
      // 尚未发布时价格检查仍可展示，正式财务场景保留发布校验。
    }
  }

  private void populateDifferences(
      QuotePricePrepareWorkbenchResponse response,
      PricePrepareItemPageResponse oaPage,
      PricePrepareItemPageResponse financePage) {
    List<PricePrepareItem> oaItems = records(oaPage);
    List<PricePrepareItem> financeItems = records(financePage);
    if (oaItems.isEmpty() || financeItems.isEmpty()) {
      QuotePricePrepareDifferenceSummary emptySummary = new QuotePricePrepareDifferenceSummary();
      emptySummary.setTotalCount(0);
      emptySummary.setDifferentCount(0);
      response.setDifferences(List.of());
      response.setDifferenceSummary(emptySummary);
      return;
    }
    Map<String, ItemPair> pairs = new LinkedHashMap<>();
    for (PricePrepareItem item : oaItems) {
      pairs.computeIfAbsent(comparisonKey(item), ignored -> new ItemPair()).oa = item;
    }
    for (PricePrepareItem item : financeItems) {
      pairs.computeIfAbsent(comparisonKey(item), ignored -> new ItemPair()).finance = item;
    }

    var references = pairs.values().stream().map(ItemPair::reference).toList();
    var models = loadDifferenceModels(references);
    List<QuotePricePrepareDifferenceResponse> differences =
        pairs.values().stream().map(pair -> difference(pair, models)).toList();
    QuotePricePrepareDifferenceSummary summary = new QuotePricePrepareDifferenceSummary();
    summary.setTotalCount(differences.size());
    summary.setDifferentCount(
        (int)
            differences.stream().filter(QuotePricePrepareDifferenceResponse::isDifferent).count());
    summary.setFinanceTotalAmount(
        differences.stream()
            .map(QuotePricePrepareDifferenceResponse::getFinanceAmount)
            .map(this::zeroIfNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add));
    summary.setOaTotalAmount(
        differences.stream()
            .map(QuotePricePrepareDifferenceResponse::getOaAmount)
            .map(this::zeroIfNull)
            .reduce(BigDecimal.ZERO, BigDecimal::add));
    summary.setAmountDifference(
        summary.getOaTotalAmount().subtract(summary.getFinanceTotalAmount()));
    response.setDifferences(differences);
    response.setDifferenceSummary(summary);
  }

  private Map<String, Map<String, String>> loadDifferenceModels(List<PricePrepareItem> references) {
    Map<String, Map<String, String>> models = new LinkedHashMap<>();
    for (var organization : MaterialOrganization.values()) {
      var codes = references.stream()
          .filter(item -> organization.getPriceOrgCode().equals(item.getPriceOrgCode()))
          .map(PricePrepareItem::getMaterialCode)
          .filter(code -> StringUtils.hasText(code) && !code.startsWith("DRAWING:") && !code.startsWith("DRAWING#"))
          .distinct().toList();
      if (codes.isEmpty()) continue;
      var records = materialMaster.selectList(Wrappers.lambdaQuery(MaterialMasterRaw.class)
          .select(MaterialMasterRaw::getMaterialCode, MaterialMasterRaw::getMaterialModel)
          .eq(MaterialMasterRaw::getOrganizationCode, organization.getCode())
          .eq(MaterialMasterRaw::getActiveFlag, 1)
          .in(MaterialMasterRaw::getMaterialCode, codes));
      Map<String, String> byCode = new LinkedHashMap<>();
      for (var record : records) {
        if (StringUtils.hasText(record.getMaterialModel())) {
          byCode.put(record.getMaterialCode(), record.getMaterialModel().trim());
        }
      }
      models.put(organization.getPriceOrgCode(), byCode);
    }
    return models;
  }

  private QuotePricePrepareDifferenceResponse difference(
      ItemPair pair, Map<String, Map<String, String>> models) {
    PricePrepareItem reference = pair.reference();
    BigDecimal financeUnitPrice = value(pair.finance, PricePrepareItem::getUnitPrice);
    BigDecimal oaUnitPrice = value(pair.oa, PricePrepareItem::getUnitPrice);
    BigDecimal financeAmount = value(pair.finance, PricePrepareItem::getAmount);
    BigDecimal oaAmount = value(pair.oa, PricePrepareItem::getAmount);
    BigDecimal unitDifference = zeroIfNull(oaUnitPrice).subtract(zeroIfNull(financeUnitPrice));
    BigDecimal amountDifference = zeroIfNull(oaAmount).subtract(zeroIfNull(financeAmount));

    QuotePricePrepareDifferenceResponse response = new QuotePricePrepareDifferenceResponse();
    response.setSettlementKey(reference.getSettlementKey());
    response.setMaterialCode(reference.getMaterialCode());
    response.setMaterialName(reference.getMaterialName());
    var organizationModels = models.get(reference.getPriceOrgCode());
    if (organizationModels != null) response.setMaterialModel(organizationModels.get(reference.getMaterialCode()));
    response.setItemType(reference.getItemType());
    response.setQuantity(reference.getQuantity());
    response.setFinanceUnitPrice(financeUnitPrice);
    response.setOaUnitPrice(oaUnitPrice);
    response.setUnitPriceDifference(unitDifference);
    response.setFinanceAmount(financeAmount);
    response.setOaAmount(oaAmount);
    response.setAmountDifference(amountDifference);
    response.setDifferenceRate(percent(amountDifference, financeAmount));
    response.setDifferent(
        pair.oa == null
            || pair.finance == null
            || unitDifference.compareTo(BigDecimal.ZERO) != 0
            || amountDifference.compareTo(BigDecimal.ZERO) != 0);
    return response;
  }

  private BigDecimal percent(BigDecimal difference, BigDecimal base) {
    if (base == null || base.compareTo(BigDecimal.ZERO) == 0) {
      return null;
    }
    return difference
        .divide(base.abs(), 8, RoundingMode.HALF_UP)
        .multiply(new BigDecimal("100"))
        .setScale(4, RoundingMode.HALF_UP);
  }

  private List<PricePrepareItem> records(PricePrepareItemPageResponse page) {
    return page == null || page.getRecords() == null ? List.of() : page.getRecords();
  }

  private String comparisonKey(PricePrepareItem item) {
    if (item != null && StringUtils.hasText(item.getSettlementKey())) {
      return item.getSettlementKey().trim();
    }
    return String.valueOf(item == null ? null : item.getMaterialCode())
        + "|"
        + String.valueOf(item == null ? null : item.getItemType())
        + "|"
        + String.valueOf(item == null ? null : item.getBomRowId());
  }

  private BigDecimal value(
      PricePrepareItem item, java.util.function.Function<PricePrepareItem, BigDecimal> getter) {
    return item == null ? null : getter.apply(item);
  }

  private BigDecimal zeroIfNull(BigDecimal value) {
    return value == null ? BigDecimal.ZERO : value;
  }

  private BigDecimal toPerTon(BigDecimal pricePerKg) {
    return pricePerKg == null ? null : pricePerKg.multiply(new BigDecimal("1000"));
  }

  private static final class ItemPair {
    private PricePrepareItem oa;
    private PricePrepareItem finance;

    private PricePrepareItem reference() {
      return oa == null ? finance : oa;
    }
  }

  private Scope resolveScope(String oaNo, Long oaFormItemId, String periodMonth) {
    return resolveScope(oaNo, oaFormItemId, periodMonth, false);
  }

  private Scope resolveScope(String oaNo, Long oaFormItemId, String periodMonth, boolean lock) {
    if (lock) oaFormItemMapper.selectForCostingWrite(oaFormItemId);
    String oaNoValue = requireText(oaNo, "报价单号");
    OaForm form =
        oaFormMapper.selectOne(Wrappers.<OaForm>lambdaQuery().eq(OaForm::getOaNo, oaNoValue));
    if (form == null) {
      throw new QuoteIngestException("报价单不存在: " + oaNoValue);
    }
    if (oaFormItemId == null) {
      throw new QuoteIngestException("报价产品行 ID 不能为空");
    }
    OaFormItem item = oaFormItemMapper.selectById(oaFormItemId);
    if (item == null || !form.getId().equals(item.getOaFormId())) {
      throw new QuoteIngestException("报价产品行不存在或不属于当前报价单: " + oaFormItemId);
    }
    String period =
        StringUtils.hasText(periodMonth)
            ? pricingPeriods.requireActiveMonth(periodMonth)
            : resolveDefaultPeriod(form);
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, period);
    String topProductCode =
        requireText(QuoteProductIdentityUtils.resolveCostingCode(item), "报价产品料号、型号或图号");
    QuoteBomStatus bomStatus =
        quoteBomStatusMapper.selectOne(
            Wrappers.<QuoteBomStatus>lambdaQuery()
                .eq(QuoteBomStatus::getOaNo, oaNoValue)
                .eq(QuoteBomStatus::getOaFormItemId, oaFormItemId)
                .orderByDesc(QuoteBomStatus::getId)
                .last("LIMIT 1"));
    return new Scope(
        oaNoValue,
        oaFormItemId,
        topProductCode,
        period,
        firstText(item.getBusinessUnitType(), form.getBusinessUnitType()),
        bomStatus != null && "ELECTRONIC_DRAWING_BOM".equals(bomStatus.getBomSource())
            ? "E_DRAWING"
            : "U9");
  }

  private QuotePriceTypeRecognitionResponse verifyPriceRecognition(Scope scope) {
    QuotePriceTypeRecognitionResponse current =
        priceTypeRecognitionService.getRecognition(
            scope.oaNo(), scope.oaFormItemId(), scope.periodMonth());
    if (current == null || current.getSummary() == null) {
      throw new QuoteIngestException("价格类型自动识别未返回结果，请稍后重试");
    }
    // 无可用来源应由价格准备记录真实缺价；不能把缺来源当成必须由财务导入类型配置。
    return current;
  }

  private String resolveDefaultPeriod(OaForm form) {
    return pricingPeriods.currentMonth(form.getBusinessUnitType());
  }

  private String requireText(String value, String label) {
    if (!StringUtils.hasText(value)) {
      throw new QuoteIngestException(label + "不能为空");
    }
    return value.trim();
  }

  private String firstText(String first, String second) {
    if (StringUtils.hasText(first)) {
      return first.trim();
    }
    return StringUtils.hasText(second) ? second.trim() : null;
  }

  private record Scope(
      String oaNo,
      Long oaFormItemId,
      String topProductCode,
      String periodMonth,
      String businessUnitType,
      String bomSourceType) {}

  private record ScenarioPair(PricePrepareBatch oaBatch, PricePrepareBatch financeBatch) {}
}
