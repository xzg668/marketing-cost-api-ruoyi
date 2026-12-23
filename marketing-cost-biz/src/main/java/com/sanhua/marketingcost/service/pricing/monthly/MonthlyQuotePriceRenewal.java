package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.service.CostRunTaskSubmissionService;
import com.sanhua.marketingcost.service.CostRunTaskSubmissionService.Recalculation;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.service.QuoteMonthCloseLocks;
import com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Context;
import com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl;
import com.sanhua.marketingcost.security.PermissionService;
import java.util.*;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 单品主动重算时核对当月实价。停旧、用新和关联报价入队必须同成同败。 */
@Service
public class MonthlyQuotePriceRenewal {
  public record Result(int changedPrices, int queuedProducts) {}
  private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(MonthlyQuotePriceRenewal.class);
  private final MonthlyPriceSources sources;
  private final MonthlyMaterialPriceService prices;
  private final VoidedSourceMonthlyPrices voided;
  private final MonthlyQuoteUsage usage;
  private final QuoteCostingWorkspaceService workspaces;
  private final CostRunTaskSubmissionService tasks;
  private final OaWorkflowAccessPolicy workflow;
  private final QuoteMonthCloseLocks closed;
  private final MonthlyQuotationControl control;
  private final PermissionService permissions;
  private final TransactionTemplate transaction;

  public MonthlyQuotePriceRenewal(MonthlyPriceSources sources, MonthlyPriceStorage storage,
      MonthlyPriceDocumentCodec codec, MaterialSpecialPricePolicies policies, VoidedSourceMonthlyPrices voided,
      MonthlyQuoteUsage usage, QuoteCostingWorkspaceService workspaces, CostRunTaskSubmissionService tasks,
      OaWorkflowAccessPolicy workflow, QuoteMonthCloseLocks closed, PlatformTransactionManager manager,
      MonthlyQuotationControl control, PermissionService permissions) {
    this.control = control;
    this.permissions = permissions;
    this.sources = sources;
    // 同一应用数据源执行标准采用校验，不能用独立月价连接读取尚未提交的停用结果。
    this.prices = new MonthlyMaterialPriceService(storage, manager, codec, sources).withSpecialPolicies(policies);
    this.voided = voided;
    this.usage = usage;
    this.workspaces = workspaces;
    this.tasks = tasks;
    this.workflow = workflow;
    this.closed = closed;
    this.transaction = new TransactionTemplate(manager);
    transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
  }

  public Optional<Result> review(QuotationPriceSession session) {
    if (!permissions.hasPermi("ingest:quote:cost-run:execute")) return Optional.empty();
    var review = new MonthlyQuotePriceReview(session);
    var changed = review.changes(sources, prices);
    if (changed.isEmpty()) return Optional.empty();
    var context = session.context();
    var forms = new TreeSet<Long>();
    usage.affected(context.businessUnitType(), context.month().toString(), changed)
        .forEach(product -> forms.add(product.formId()));
    var result = control.ordinaryWrite(context.businessUnitType(),
        () -> transaction.execute(status -> replace(context, review, changed, forms)));
    log.info("报价重算更新月价：unit={}, month={}, actor={}, item={}, previous={}, queued={}",
        context.businessUnitType(), context.month(), context.actor(), context.oaFormItemId(), changed,
        result.queuedProducts());
    return Optional.of(result);
  }

  private Result replace(Context context, MonthlyQuotePriceReview review, Set<Long> changed, Set<Long> forms) {
    String unit = context.businessUnitType();
    String month = context.month().toString();
    long origin = usage.lockForms(unit, context.oaNo(), forms);
    workflow.requireCostPublication(origin, context.oaFormItemId());
    closed.requireOpen(unit, month, context.oaFormItemId());
    var retired = voided.disableMonth(unit, month, changed);
    if (!retired.containsAll(changed)) throw new ConcurrencyFailureException("月价已更新，请重新核算");
    var replacement = review.replacement(prices, changed, retired);
    prices.adoptInTransaction(context, replacement);

    var queued = new ArrayList<Recalculation>();
    for (var product : usage.affected(unit, month, changed)) {
      if (!forms.contains(product.formId())) throw new ConcurrencyFailureException("关联报价已变化，请重新核算");
      if (!product.neverSubmitted() || closed.version(unit, month, product.itemId()) != null) continue;
      workspaces.markItemStale(product.itemId(), month, "MONTHLY_PRICE_CHANGED");
      if (product.itemId() != context.oaFormItemId()) {
        queued.add(new Recalculation(product.oaNo(), product.itemId(), product.productCode(), product.versionId()));
      }
    }
    tasks.enqueueMonthlyRecalculation(unit, month, Collections.min(changed), queued, context.actor());
    return new Result(changed.size(), queued.size());
  }
}
