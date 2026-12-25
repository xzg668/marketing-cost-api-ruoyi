package com.sanhua.marketingcost.service.pricing;

import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.dto.quotecosting.SupplierPriceConfirmationResponse;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.SupplierPriceDecision;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.SupplierPriceDecisionMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.reprice.QuotationWrite;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.service.supplier.SupplierSupplyRatioEditService;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import com.sanhua.marketingcost.service.technicaldata.QuoteDrawingMaterialCheck;
import com.sanhua.marketingcost.service.technicaldata.QuoteDrawingMaterialCheck.Reference;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 通用确认流程，不读取任何一种价格源表。每种价格通过价格准备返回统一候选快照。 */
@Service
public class SupplierPriceReviewWorkflow {
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(SupplierPriceReviewWorkflow.class);
  private static final String REPRICE_PENDING = "REPRICE_PENDING";
  private static final int MAX_CONFIRMATIONS = 200;
  private final QuotePricingPeriod pricingPeriods;

  private interface ReviewReference {
    String scopeKey();
    String fingerprint();
    LocalDate pricingDate();
  }

  public record SupplierChoice(String periodMonth, String scopeKey, String fingerprint,
      LocalDate pricingDate, String supplierCode, Reference drawing) implements ReviewReference {
    public SupplierChoice(String periodMonth, String scopeKey, String fingerprint, LocalDate pricingDate, String supplierCode) {
      this(periodMonth, scopeKey, fingerprint, pricingDate, supplierCode, null);
    }
  }

  public record Confirmation(String periodMonth, String scopeKey, String fingerprint,
      Boolean hasNewApproval, LocalDate pricingDate, Reference drawing) implements ReviewReference {
    public Confirmation(String periodMonth, String scopeKey, String fingerprint, Boolean hasNewApproval, LocalDate pricingDate) {
      this(periodMonth, scopeKey, fingerprint, hasNewApproval, pricingDate, null);
    }
  }

  public record SavedReview(Long decisionId, String scopeKey, String fingerprint, String decision) {}

  private final QuotePricePrepareWorkbenchService prices;
  @org.springframework.beans.factory.annotation.Autowired
  private org.springframework.beans.factory.ObjectProvider<QuoteDrawingMaterialCheck> drawingMaterials;
  private final SupplierPriceDecisionMapper decisions;
  private final OaFormItemMapper items;
  private final SupplierSupplyRatioEditService ratios;

  public SupplierPriceReviewWorkflow(QuotePricePrepareWorkbenchService prices,
      SupplierPriceDecisionMapper decisions, OaFormItemMapper items,
      QuotePricingPeriod pricingPeriods, SupplierSupplyRatioEditService ratios) {
    this.ratios = ratios;
    this.pricingPeriods = pricingPeriods;
    this.prices = prices;
    this.decisions = decisions;
    this.items = items;
  }

  @QuotationWrite
  @Transactional(rollbackFor = Exception.class)
  public SupplierPriceDecision confirm(String oaNo, Long itemId, Confirmation request, String actor) {
    validate(request);
    String month = pricingPeriods.requireActiveMonth(request.periodMonth());
    requireItemLock(itemId);
    var current = prices.checkPriceSources(oaNo, itemId, candidateQuery(request, month));
    var review = findReview(oaNo, itemId, request, month, current.getSupplierPriceReviews());
    return saveVerified(current, List.of(review), List.of(request), actor, false).getFirst();
  }

  @QuotationWrite
  @Transactional(rollbackFor = Exception.class)
  public List<SavedReview> saveReviews(String oaNo, Long itemId, List<Confirmation> requests, String actor) {
    if (requests == null || requests.isEmpty() || requests.size() > MAX_CONFIRMATIONS)
      throw new IllegalArgumentException("请选择要确认的供货物料");
    requests.forEach(this::validate);
    var first = requests.getFirst();
    String month = pricingPeriods.requireActiveMonth(first.periodMonth());
    var scopeKeys = new LinkedHashSet<String>();
    for (var request : requests) {
      if (!Objects.equals(first.periodMonth(), request.periodMonth()) || !Objects.equals(first.drawing(), request.drawing())
          || !first.pricingDate().equals(request.pricingDate()) || !scopeKeys.add(request.scopeKey()))
        throw new IllegalArgumentException("请确认同一取价日期下互不重复的物料");
    }
    requireItemLock(itemId);
    var current = first.drawing() == null
        ? prices.checkSupplierReviewCandidates(oaNo, itemId, candidateQuery(first, month))
        : drawingMaterials.getObject().supplierCandidates(oaNo, itemId, month, first.drawing());
    var verified = requests.stream()
        .map(request -> findReview(oaNo, itemId, request, month, current.getSupplierPriceReviews())).toList();
    return saveVerified(current, verified, requests, actor, true).stream()
        .map(d -> new SavedReview(d.getId(), d.getScopeKey(), d.getFingerprint(), d.getDecision())).toList();
  }

  /** 供货关系、变更记录和待取价记录同时提交。只接受供应商代码，价格和比例均由服务端重查计算。 */
  @QuotationWrite
  @Transactional(rollbackFor = Exception.class)
  public SavedReview chooseSupplier(String oaNo, Long itemId, SupplierChoice request, String actor) {
    if (request == null || request.periodMonth() == null || request.periodMonth().isBlank()
        || request.scopeKey() == null || request.fingerprint() == null
        || request.supplierCode() == null || request.supplierCode().isBlank())
      throw new IllegalArgumentException("请先选择本次报价的供应商");
    if (!CostPricingPeriodUtils.currentPricingDate().equals(request.pricingDate()))
      throw new IllegalArgumentException("取价日期已变化，请刷新工作台后重新选择供应商");
    String month = pricingPeriods.requireActiveMonth(request.periodMonth());
    requireItemLock(itemId);
    var current = request.drawing() == null
        ? prices.checkPriceSources(oaNo, itemId, candidateQuery(request, month))
        : drawingMaterials.getObject().supplierCandidates(oaNo, itemId, month, request.drawing());
    var review = findReview(oaNo, itemId, request, month, current.getSupplierPriceReviews());
    var material = current.getSupplierPriceReviewMaterials().stream()
        .filter(m -> review.scopeKey().equals(m.scopeKey()) && m.quickRatios() != null).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("该物料当前无法快选，请刷新核对供货比率"));
    ratios.chooseForQuote(review, material, request.supplierCode(), actor);
    var decision = insertDecision(review, "QUOTE_SELECT", actor, true);
    if (decision.getId() == null) throw new IllegalStateException("供货选择保存失败");
    return new SavedReview(decision.getId(), review.scopeKey(), review.fingerprint(), decision.getDecision());
  }

  private void validate(Confirmation request) {
    if (request == null || request.scopeKey() == null || request.fingerprint() == null
        || request.hasNewApproval() == null || request.pricingDate() == null) {
      throw new IllegalArgumentException("缺少待确认的取价记录，请刷新后重试");
    }
    if (!request.hasNewApproval() && !CostPricingPeriodUtils.currentPricingDate().equals(request.pricingDate()))
      throw new IllegalArgumentException("取价日期已变化，请刷新工作台后重新确认最高价");
  }

  private void requireItemLock(Long itemId) {
    OaFormItem item = items.selectOne(Wrappers.lambdaQuery(OaFormItem.class)
        .eq(OaFormItem::getId, itemId).last("FOR UPDATE"));
    if (item == null) throw new IllegalArgumentException("报价产品不存在");
    if (!QuoteVisibilityContext.canAccessForm(item.getOaFormId()))
      throw new org.springframework.security.access.AccessDeniedException("当前账号无权操作该报价产品");
  }

  private QuotePricePrepareGenerateRequest candidateQuery(ReviewReference request, String month) {
    var query = new QuotePricePrepareGenerateRequest();
    query.setPeriodMonth(month);
    query.setRefreshCandidates(true);
    query.setPriceAsOfTime(request.pricingDate().atStartOfDay());
    return query;
  }

  private SupplierPriceReview findReview(String oaNo, Long itemId, ReviewReference request,
      String month, List<SupplierPriceReview> current) {
    var review = current.stream()
        .filter(r -> request.scopeKey().equals(r.scopeKey())).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("当前物料已不需要供货比率确认，请刷新工作台"));
    if (!request.fingerprint().equals(review.fingerprint())) {
      throw new IllegalArgumentException("候选价格或供货比率已变化，请查看最新数据后确认");
    }
    SupplierPriceScope scope = review.scope();
    if (!Objects.equals(scope.oaNo(), oaNo) || !Objects.equals(scope.oaFormItemId(), itemId)
        || !Objects.equals(scope.periodMonth(), month)) throw new IllegalArgumentException("取价确认范围不一致");
    requireUnit(scope.businessUnitType());
    return review;
  }

  private void requireUnit(String unit) {
    if (!BusinessUnitContext.isAdmin()
        && !Objects.equals(BusinessUnitContext.getCurrentBusinessUnitType(), unit)) {
      throw new IllegalArgumentException("不能确认其他业务单元的价格");
    }
  }

  private List<SupplierPriceDecision> saveVerified(QuotePricePrepareWorkbenchResponse current,
      List<SupplierPriceReview> verified, List<Confirmation> requests, String actor, boolean deferred) {
    var saved = new ArrayList<SupplierPriceDecision>(requests.size());
    var newHighest = new ArrayList<SupplierPriceDecision>();
    for (int i = 0; i < requests.size(); i++) {
      var review = verified.get(i);
      var request = requests.get(i);
      String choice = request.hasNewApproval() ? SupplierPriceSelectionService.WAIT_IMPORT
          : SupplierPriceSelectionService.FALLBACK_HIGH;
      var existing = previousDecision(review, choice, deferred);
      if (existing != null) {
        saved.add(existing);
        continue;
      }
      var decision = insertDecision(review, choice, actor, deferred);
      saved.add(decision);
      if (!request.hasNewApproval()) newHighest.add(decision);
    }
    assignHighest(current, newHighest);
    return saved;
  }

  private SupplierPriceDecision previousDecision(SupplierPriceReview review, String choice, boolean deferred) {
    var scope = review.scope();
    if (SupplierPriceSelectionService.SRM_PURCHASE.equals(scope.priceType())) {
      throw new IllegalArgumentException("请导入供货比率后重新取价");
    }
    var latest = decisions.latest(review.scopeKey());
    if (latest != null && choice.equals(latest.getDecision())
        && review.fingerprint().equals(latest.getFingerprint())) {
      if (deferred && !REPRICE_PENDING.equals(latest.getRetryStatus())
          && !"RESOLVED".equals(latest.getRetryStatus())) {
        latest.setRetryStatus(REPRICE_PENDING);
        decisions.updateById(latest);
      }
      return latest;
    }
    if (SupplierPriceSelectionService.FALLBACK_HIGH.equals(review.status()))
      throw new IllegalArgumentException("该物料已确认最高价，请刷新核对供货比率");
    return null;
  }

  /** 只分配本次最高价确认且整组允许分配的料号。旧确认要在今天的候选中重新核对同一报价范围和指纹。 */
  private void assignHighest(QuotePricePrepareWorkbenchResponse current, List<SupplierPriceDecision> saved) {
    var choices = new ArrayList<SupplierSupplyRatioEditService.HighestChoice>();
    var today = CostPricingPeriodUtils.currentPricingDate();
    for (var decision : saved) {
      if (!SupplierPriceSelectionService.FALLBACK_HIGH.equals(decision.getDecision())) continue;
      var scope = new SupplierPriceScope(decision.getBusinessUnitType(), decision.getOaNo(),
          decision.getOaFormItemId(), decision.getPeriodMonth(), today, decision.getOrgCode(),
          decision.getMaterialCode(), decision.getPriceType());
      var review = current.getSupplierPriceReviews().stream()
          .filter(r -> scope.equals(r.scope()) && decision.getFingerprint().equals(r.fingerprint()))
          .findFirst().orElse(null);
      if (review == null) continue;
      current.getSupplierPriceReviewMaterials().stream()
          .filter(m -> review.scopeKey().equals(m.scopeKey()) && m.quickRatios() != null
              && m.quickRatios().highestSupplierCode() != null)
          .findFirst().ifPresent(m -> choices.add(new SupplierSupplyRatioEditService.HighestChoice(review, m, decision)));
    }
    if (!choices.isEmpty()) ratios.chooseHighestForQuote(choices);
  }

  private SupplierPriceDecision insertDecision(SupplierPriceReview review, String choice, String actor, boolean deferred) {
    var scope = review.scope();
    SupplierPriceDecision decision = new SupplierPriceDecision();
    decision.setScopeKey(review.scopeKey());
    decision.setFingerprint(review.fingerprint());
    decision.setBusinessUnitType(scope.businessUnitType());
    decision.setOaNo(scope.oaNo());
    decision.setOaFormItemId(scope.oaFormItemId());
    decision.setPeriodMonth(scope.periodMonth());
    decision.setPricingDate(scope.pricingDate());
    decision.setOrgCode(scope.orgCode());
    decision.setMaterialCode(scope.materialCode());
    decision.setPriceType(scope.priceType());
    decision.setDecision(choice);
    decision.setConfirmedBy(actor);
    decision.setConfirmedAt(LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE));
    decision.setRetryStatus(deferred ? REPRICE_PENDING : "WAITING");
    decisions.insert(decision);
    return decision;
  }

  public List<SavedReview> pendingReprice(String oaNo, Long itemId, String periodMonth) {
    String month = pricingPeriods.requireActiveMonth(periodMonth);
    var pending = decisions.pendingReprice(oaNo, itemId, month);
    if (pending.isEmpty()) return List.of();
    requireUnit(pending.getFirst().getBusinessUnitType());
    return pending.stream()
        .filter(d -> d.getPricingDate().equals(pending.getFirst().getPricingDate()))
        .limit(MAX_CONFIRMATIONS)
        .map(d -> new SavedReview(d.getId(), d.getScopeKey(), d.getFingerprint(), d.getDecision()))
        .toList();
  }

  /** 老版已确认但取价受阻，重试时只补原选择仍可核实的供货组。独立提交，避免技术缺项回滚。 */
  @QuotationWrite
  @Transactional(rollbackFor = Exception.class)
  public void restorePendingHighest(String oaNo, Long itemId, List<Long> ids) {
    validateIds(ids);
    var missing = decisions.unassignedHighest(oaNo, itemId, ids);
    if (missing.isEmpty()) return;
    var saved = requireSaved(oaNo, itemId, ids);
    String month = saved.getFirst().getPeriodMonth();
    var today = CostPricingPeriodUtils.currentPricingDate();
    var query = new QuotePricePrepareGenerateRequest();
    query.setPeriodMonth(month);
    query.setPriceAsOfTime(today.atStartOfDay());
    query.setRefreshCandidates(true);
    var current = prices.checkSupplierReviewCandidates(oaNo, itemId, query);
    assignHighest(current, saved.stream()
        .filter(d -> missing.contains(d.getId()) && REPRICE_PENDING.equals(d.getRetryStatus())).toList());
  }

  /** Run the follow-up after the reviewer has received the saved decision IDs. */
  @QuotationWrite
  @com.sanhua.marketingcost.service.concurrent.RetryOnConcurrency
  @Transactional(rollbackFor = Exception.class, isolation = org.springframework.transaction.annotation.Isolation.REPEATABLE_READ)
  public SupplierPriceConfirmationResponse repriceSaved(String oaNo, Long itemId, List<Long> ids) {
    validateIds(ids);
    var first = requireSaved(oaNo, itemId, ids).getFirst();
    String month = first.getPeriodMonth();
    var pending = decisions.pendingReprice(oaNo, itemId, month).stream()
        .filter(d -> Objects.equals(first.getPricingDate(), d.getPricingDate()))
        .toList();
    if (pending.isEmpty()) {
      return new SupplierPriceConfirmationResponse(first.getId(), first.getDecision(), "CURRENT",
          "已读取当前取价结果", prices.getPricePrepare(oaNo, itemId, month));
    }
    var date = pending.stream().anyMatch(d -> SupplierPriceSelectionService.FALLBACK_HIGH.equals(d.getDecision()))
        ? CostPricingPeriodUtils.currentPricingDate() : first.getPricingDate();
    var result = reprice(first, date);
    for (var decision : pending) {
      if (!Objects.equals(first.getId(), decision.getId())) updateRetryStatus(decision, result);
    }
    return new SupplierPriceConfirmationResponse(first.getId(), first.getDecision(), "COMPLETED",
        "取价结果已更新", result);
  }

  private void validateIds(List<Long> ids) {
    if (ids == null || ids.isEmpty() || ids.size() > MAX_CONFIRMATIONS || ids.stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("缺少已保存的供货确认记录");
  }

  private List<SupplierPriceDecision> requireSaved(String oaNo, Long itemId, List<Long> ids) {
    requireItemLock(itemId);
    var keys = new LinkedHashSet<>(ids);
    var saved = decisions.selectBatchIds(keys);
    if (saved.size() != keys.size()) throw new IllegalArgumentException("供货确认记录已变化，请刷新后重试");
    var first = saved.getFirst();
    requireUnit(first.getBusinessUnitType());
    String month = pricingPeriods.requireActiveMonth(first.getPeriodMonth());
    for (var decision : saved) {
      if (!Objects.equals(oaNo, decision.getOaNo()) || !Objects.equals(itemId, decision.getOaFormItemId())
          || !Objects.equals(month, decision.getPeriodMonth())
          || !Objects.equals(first.getBusinessUnitType(), decision.getBusinessUnitType())
          || !Objects.equals(first.getPricingDate(), decision.getPricingDate()))
        throw new IllegalArgumentException("已保存的确认记录不属于本次取价范围");
      var latest = decisions.latest(decision.getScopeKey());
      if (latest == null || !Objects.equals(decision.getId(), latest.getId()))
        throw new IllegalArgumentException("供货确认已更新，请查看最新结果");
    }
    return saved;
  }

  /** 仅在 confirm 的独立事务提交后调用；后续失败仍须返回已经保存的选择。 */
  public SupplierPriceConfirmationResponse repriceConfirmed(SupplierPriceDecision decision) {
    String saved = SupplierPriceSelectionService.FALLBACK_HIGH.equals(decision.getDecision())
        ? "最高价选择已保存" : "新增审核选择已保存";
    try {
      var result = reprice(decision);
      return new SupplierPriceConfirmationResponse(decision.getId(), decision.getDecision(),
          "COMPLETED", saved + "，取价结果已更新", result);
    } catch (RuntimeException failure) {
      boolean blocked = failure instanceof EffectiveTechnicalDataException
          || failure instanceof QuoteIngestException || failure instanceof IllegalArgumentException;
      String reason = blocked && failure.getMessage() != null && !failure.getMessage().isBlank()
          ? failure.getMessage() : "暂时无法完成，请稍后在核算工作台重试";
      String message = saved + "；重新取价未完成：" + reason;
      log.warn("Confirmed supplier decision {} could not complete repricing", decision.getId(), failure);
      try {
        // 只补充仍待处理记录的原因，不能覆盖并发完成的状态或改写已确认的选择。
        decisions.update(null, Wrappers.<SupplierPriceDecision>lambdaUpdate()
            .eq(SupplierPriceDecision::getId, decision.getId())
            .eq(SupplierPriceDecision::getRetryStatus, "WAITING")
            .set(SupplierPriceDecision::getRetryMessage, message.length() > 500 ? message.substring(0, 500) : message));
      } catch (RuntimeException recordingFailure) {
        log.warn("Could not record repricing failure for confirmed supplier decision {}", decision.getId(), recordingFailure);
      }
      QuotePricePrepareWorkbenchResponse current = null;
      try {
        var query = new QuotePricePrepareGenerateRequest();
        query.setPeriodMonth(decision.getPeriodMonth());
        query.setPriceAsOfTime(decision.getPricingDate().atStartOfDay());
        query.setRefreshCandidates(true);
        current = prices.checkPriceSources(decision.getOaNo(), decision.getOaFormItemId(), query);
      } catch (RuntimeException readFailure) {
        log.warn("Could not refresh price view for confirmed supplier decision {}", decision.getId(), readFailure);
      }
      return new SupplierPriceConfirmationResponse(decision.getId(), decision.getDecision(),
          blocked ? "BLOCKED" : "FAILED", message, current);
    }
  }

  /** 确认事务提交后重新生成；导入重试仍沿用原异常与重试处理。 */
  public QuotePricePrepareWorkbenchResponse reprice(SupplierPriceDecision decision) {
    return reprice(decision, decision.getPricingDate());
  }

  private QuotePricePrepareWorkbenchResponse reprice(SupplierPriceDecision decision, LocalDate pricingDate) {
    var request = new QuotePricePrepareGenerateRequest();
    request.setPeriodMonth(decision.getPeriodMonth());
    request.setPriceAsOfTime(pricingDate.atStartOfDay());
    var result = prices.generate(decision.getOaNo(), decision.getOaFormItemId(), request);
    updateRetryStatus(decision, result);
    // 一次产品取价同时处理多个物料，逐项关闭已解决事项，避免后续导入重复刷新。
    for (var waiting : decisions.waiting(decision.getBusinessUnitType(), decision.getPeriodMonth())) {
      if (Objects.equals(waiting.getOaFormItemId(), decision.getOaFormItemId())
          && Objects.equals(waiting.getPricingDate(), decision.getPricingDate())
          && !Objects.equals(waiting.getId(), decision.getId())) updateRetryStatus(waiting, result);
    }
    return result;
  }

  private void updateRetryStatus(SupplierPriceDecision decision, QuotePricePrepareWorkbenchResponse result) {
    boolean stillWaiting = result.getSupplierPriceReviews().stream()
        .anyMatch(r -> decision.getScopeKey().equals(r.scopeKey())
            && !SupplierPriceSelectionService.FALLBACK_HIGH.equals(r.status()));
    // An explicit withdrawal can remove every candidate and therefore every review.
    // Keep that material retryable until its actual price gap has also been resolved.
    boolean hasPriceGap = result.getGaps() != null && result.getGaps().getRecords() != null
        && result.getGaps().getRecords().stream().anyMatch(gap ->
            (Objects.equals(decision.getMaterialCode(), gap.getMaterialCode())
                || Objects.equals(decision.getMaterialCode(), gap.getGapMaterialCode()))
            && (gap.getPriceType() == null || Objects.equals(decision.getPriceType(), gap.getPriceType())));
    decision.setRetryStatus(stillWaiting || hasPriceGap ? "WAITING" : "RESOLVED");
    decision.setRetryMessage(stillWaiting ? "供货比率仍不足，请补充后重新导入"
        : hasPriceGap ? "当前物料仍有价格缺口，请补充有效供货价格" : "已自动重新取价");
    decisions.updateById(decision);
  }
}
