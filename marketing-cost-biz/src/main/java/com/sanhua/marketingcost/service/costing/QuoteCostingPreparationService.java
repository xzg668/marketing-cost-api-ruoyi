package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingResult;
import com.sanhua.marketingcost.dto.quotecosting.QuoteBatchCostRunRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuoteBatchCostRunResponse;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.BusinessUnitRepriceLockGuard;
import com.sanhua.marketingcost.service.ProductCostingPipeline;
import com.sanhua.marketingcost.service.QuoteBatchCostRunService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingProductQuery;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataGapStatusQuery;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataQuoteSourceReader;
import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 检查整单资料、采用当前提交版本，再发起核算；此入口不调用 OA 提交流程。 */
@Service
public class QuoteCostingPreparationService {
  @org.springframework.beans.factory.annotation.Autowired(required = false)
  private com.sanhua.marketingcost.service.QuoteMonthCloseLocks monthCloseLocks;

  private final QuotePricingPeriod pricingPeriods;

  public record Request(Long itemId, String periodMonth, boolean force) {}

  public record State(
      long formId,
      String status,
      String oaState,
      boolean canCost,
      boolean hasSupplement,
      boolean hasOrderSupplement,
      boolean canRecheckSupplement,
      int totalProducts,
      String message,
      List<TechnicalDataGapStatusQuery.Status> supplements) {}

  public record Outcome(
      State preparation,
      List<ProductCostingResult> checks,
      QuoteBatchCostRunResponse batch,
      ProductCostingResult product) {}

  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaSubmissionLifecycle
      lifecycle;
  private final JdbcTemplate jdbc;
  private final OaWorkflowAccessPolicy access;
  private final ProductCostingPipeline pipeline;
  private final ProductCostingContextResolver contexts;
  private final QuoteBatchCostRunService batches;
  private final BusinessUnitRepriceLockGuard repriceLock;
  private final QuoteCostingSubmissionService technicalSubmissions;
  private final TechnicalDataQuoteSourceReader technicalSources;
  private final TechnicalDataPendingProductQuery pendingProducts;
  private final TechnicalDataGapStatusQuery gaps;
  private final TransactionTemplate transaction;

  public QuoteCostingPreparationService(JdbcTemplate jdbc, OaWorkflowAccessPolicy access,
      ProductCostingPipeline pipeline, ProductCostingContextResolver contexts, QuoteBatchCostRunService batches,
      BusinessUnitRepriceLockGuard repriceLock, QuoteCostingSubmissionService technicalSubmissions,
      TechnicalDataPendingProductQuery pendingProducts, PlatformTransactionManager manager,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaSubmissionLifecycle lifecycle,
      TechnicalDataGapStatusQuery gaps, TechnicalDataQuoteSourceReader technicalSources,
      QuotePricingPeriod pricingPeriods) {
    this.pricingPeriods = pricingPeriods;
    this.technicalSources = technicalSources;
    this.gaps = gaps;
    this.lifecycle = lifecycle;
    this.jdbc = jdbc;
    this.access = access;
    this.pipeline = pipeline;
    this.contexts = contexts;
    this.batches = batches;
    this.repriceLock = repriceLock;
    this.technicalSubmissions = technicalSubmissions;
    this.pendingProducts = pendingProducts;
    this.transaction = new TransactionTemplate(manager);
  }

  public State state(String oaNo) {
    return state(oaNo, null);
  }

  public State state(String oaNo, Long itemId) {
    long formId = requireForm(oaNo);
    var items = activeItems(formId);
    if (itemId != null && !items.contains(itemId)) throw new IllegalArgumentException("所选产品不属于当前报价单");
    var view = access.view(formId);
    boolean pending = itemId != null && technicalSubmissions.hasPendingSubmissions(formId, itemId);
    String month = pricingPeriods.currentMonth();
    var supplements = gaps.forForm(formId, itemId, month);
    boolean awaiting = itemId != null && supplements.stream().anyMatch(row -> "WAIT_APPROVAL".equals(row.status()));
    boolean reviewable = (view == null || view.canCost()) && !awaiting;
    boolean retry = reviewable && pending && onlyUntouchedAdditions(supplements)
        && technicalSources.additionsAvailable(supplements.getFirst());
    boolean allowed = reviewable && (!pending || retry);
    String message = itemId == null ? "整单按产品处理：资料齐全的核算，已有最新结果的沿用，缺资料的单独提示"
        : "点击核算检查本产品资料，资料齐全后开始计算";
    if (retry) message = "新增缺项已有资料，点击核算将重新检查并沿用原提交";
    else if (pending) message = supplements.stream().map(TechnicalDataGapStatusQuery.Status::pendingAction)
        .filter(java.util.Objects::nonNull).findFirst().orElse("等待技术员提交补录资料，可查看已提交内容及任务进度");
    else if (awaiting) message = "技术资料待领导审批，审批通过后可核算";
    else if (view != null && !view.canCost()) {
      message = view.syncError() != null ? view.syncError() : "当前为" + view.label() + "，暂不能核算";
    }
    // 存在旧任务不代表当前还有可填写内容；入口必须与当前月份实际模块／待补产品一致。
    boolean supplement = !supplements.isEmpty()
        || (itemId == null
            ? pendingProducts.count("ALL", null, month, null, oaNo) > 0
            : pendingProducts.hasPendingItem(oaNo, itemId, month));
    // 顶部入口面向整单。其他产品的缺项不能影响本产品的审批、费用或核算状态。
    boolean orderSupplement = supplement || itemId != null && items.size() > 1
        && (pendingProducts.count("ALL", null, month, null, oaNo) > 0
            || !gaps.forForm(formId, null, month).isEmpty());
    return new State(
        formId,
        allowed ? "AVAILABLE" : "WAITING",
        view == null ? null : view.state(),
        allowed,
        supplement,
        orderSupplement,
        retry,
        itemId == null ? items.size() : 1,
        message,
        supplements);

  }

  private boolean onlyUntouchedAdditions(List<TechnicalDataGapStatusQuery.Status> supplements) {
    return supplements.size() == 1 && gaps.onlyUntouchedAdditions(supplements.getFirst());
  }

  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public Outcome prepareAndCost(String oaNo, Request request, String operatorName) {
    if (request == null) throw new IllegalArgumentException("核算请求不能为空");
    if (request.force() && request.itemId() == null) throw new IllegalArgumentException("主动重新核算需要指定产品");
    long formId = requireForm(oaNo);
    String month = pricingPeriods.requireActiveMonth(request.periodMonth());
    var items = activeItems(formId);
    if (items.isEmpty()) throw new IllegalArgumentException("报价单没有有效产品");
    if (request.itemId() != null && !items.contains(request.itemId())) {
      throw new IllegalArgumentException("所选产品不属于当前报价单");
    }
    Long itemId = request.itemId();
    access.requireCosting(formId);
    if (itemId == null) {
      repriceLock.assertCostRunAllowed(oaNo);
      var batchRequest = new QuoteBatchCostRunRequest();
      batchRequest.setPeriodMonth(month);
      return new Outcome(state(oaNo), List.of(), batches.submitForPreparation(oaNo, batchRequest, operatorName), null);
    }
    if (monthCloseLocks != null) {
      monthCloseLocks.requireOpen(BusinessUnitContext.getCurrentBusinessUnitType(), month, itemId);
    }
    repriceLock.assertCostRunAllowed(oaNo);
    var scope = access.costingScope(formId);
    long actorId = scope.actorId();
    transaction.executeWithoutResult(status -> {
      jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? AND deleted=0 FOR UPDATE", Long.class, formId);
      access.requireItemOpen(formId, itemId);
      // GET 只判断是否可复查。核算时锁住原单，按最新公开资料复查后仍须通过全部提交及审批校验。
      if (technicalSubmissions.hasPendingSubmissions(formId, itemId)) {
        var supplements = gaps.forForm(formId, itemId, month);
        if (onlyUntouchedAdditions(supplements)) technicalSources.refreshAdditions(supplements.getFirst());
      }
      technicalSubmissions.requireSubmitted(formId, itemId);
      lifecycle.prepareSubmittedMaterials(formId, itemId);
      technicalSubmissions.beginReview(formId, actorId, itemId);
    });
    var command = new ProductCostingRequest(oaNo, itemId, month, operatorName, request.force());
    var checkResult = pipeline.prepare(command);
    if (!"READY".equals(checkResult.getPipelineStatus())) return incomplete(oaNo, formId, itemId, checkResult);
    boolean adoptedInputs = Boolean.TRUE.equals(transaction.execute(status -> {
      jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? AND deleted=0 FOR UPDATE", Long.class, formId);
      access.requireCosting(formId);
      access.requireItemOpen(formId, itemId);
      if (!items.equals(activeItems(formId)) || !scope.equals(access.costingScope(formId))) {
        throw new IllegalArgumentException("整单需求或报价员办理状态已变化，请重新检查");
      }
      var currentRevisions = contexts.resolveRevisions(List.of(contexts.resolve(command)));
      if (!Objects.equals(checkResult.getSourceRevision(), currentRevisions.get(itemId))) {
        throw new IllegalArgumentException("产品 " + checkResult.getProductCode() + " 的核算资料已变化，请重新检查");
      }
      return technicalSubmissions.accept(formId, actorId, itemId);
    }));
    var checked = checkResult;
    if (adoptedInputs) {
      // 采用新价格或包装后，预检会重建计价行。按重建后的输入核对再发起正式核算。
      checked = pipeline.prepare(command);
      if (!"READY".equals(checked.getPipelineStatus())) return incomplete(oaNo, formId, itemId, checked);
      String currentRevision = contexts.resolveRevision(contexts.resolve(command)).sourceRevision();
      if (!Objects.equals(currentRevision, checked.getSourceRevision())
          || !items.equals(activeItems(formId)) || !scope.equals(access.costingScope(formId))) {
        throw new IllegalArgumentException("补录确认后报价或核算资料已变化，请重新检查");
      }
    }
    access.requireCostPublication(formId, itemId);
    return new Outcome(state(oaNo, itemId), List.of(checked), null,
        pipeline.execute(command.afterPreparation(checked.getSourceRevision())));
  }

  private Outcome incomplete(String oaNo, long formId, long itemId, ProductCostingResult checkResult) {
    var current = state(oaNo, itemId);
    boolean failed = "FAILED".equals(checkResult.getPipelineStatus());
    String message = failed ? "1 个产品检查发生系统错误，请重试核算；具体原因见产品检查结果"
        : "本产品资料尚未齐全，请处理缺口；需补录时可到补录工作台分派";
    if (QuoteMaterialChoices.REQUIRED.equals(checkResult.getErrorCode())
        || !failed && "WAIT_PRICE".equals(checkResult.getBlockingStatus()) && !checkResult.getPriceGaps().isEmpty()) {
      message = checkResult.getMessage();
    }
    var technical = checkResult.getTechnicalDataCheck();
    boolean needsEntry = technical != null && technical.modules().stream().anyMatch(module -> module.required());
    return new Outcome(
        new State(
            formId,
            failed ? "FAILED" : "WAITING_INPUT",
            current.oaState(),
            current.canCost(),
            current.hasSupplement() || needsEntry,
            current.hasOrderSupplement() || needsEntry,
            current.canRecheckSupplement(),
            1,
            message, current.supplements()),
        List.of(checkResult),
        null,
        null);
  }

  /** 队列沿用单品完整审核链；其他产品待提交不阻断本产品。 */
  public ProductCostingResult prepareQueuedProduct(ProductCostingRequest request) {
    State current = state(request.oaNo(), request.oaFormItemId());
    if (!current.canCost()) {
      var blocked = new ProductCostingResult();
      blocked.setOaNo(request.oaNo()); blocked.setOaFormItemId(request.oaFormItemId());
      blocked.setPipelineStatus("BLOCKED"); blocked.setBlockingStatus("WAIT_TECH_DATA");
      blocked.setCurrentStep("TECHNICAL_DATA"); blocked.setMessage(current.message());
      return blocked;
    }
    var outcome = prepareAndCost(request.oaNo(), new Request(request.oaFormItemId(), request.periodMonth(), false), request.initiatedBy());
    return outcome.product() != null ? outcome.product() : outcome.checks().getFirst();
  }

  private List<Long> activeItems(long formId) {
    return jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? AND deleted=0 ORDER BY id", Long.class, formId);
  }

  private long requireForm(String oaNo) {
    var rows = jdbc.queryForList("SELECT id,business_unit_type FROM oa_form WHERE oa_no=? AND deleted=0", oaNo);
    if (rows.size() != 1 || !BusinessUnitContext.isAdmin()
        && !Objects.equals(rows.getFirst().get("business_unit_type"), BusinessUnitContext.getCurrentBusinessUnitType())) {
      throw new IllegalArgumentException("报价单不存在或不属于当前业务单元");
    }
    return ((Number) rows.getFirst().get("id")).longValue();
  }
}
