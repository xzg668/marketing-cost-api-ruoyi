package com.sanhua.marketingcost.service.quotefinal;

import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.IncompleteQuoteRepricing;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.workflow.OaFinalCostSubmissionClient;
import com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.costing.ProductCostingContextResolver;
import com.sanhua.marketingcost.service.costing.ProductCostingSuccessLookup;
import com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService;
import com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService.PublicationIssue;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActor;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaContext;
import java.time.OffsetDateTime;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/** 按原单的事业部和本次勾选固定成本 → 事务外发送一次 I07 → 保存回执。重复请求及未知结果不重发。 */
@Service
public class QuoteFinalSubmissionService {
  private final QuotePricingPeriod pricingPeriods;
  private final DivisionQuoters quoters;
  private final IncompleteQuoteRepricing repricing;

  public record Selection(Long itemId, java.math.BigDecimal validMonth) {
    int month(Integer row) {
      Integer value = null;
      if (validMonth != null) {
        try { value = validMonth.intValueExact(); }
        catch (ArithmeticException invalid) { throw invalid("第 " + row + " 行成本有效期必须是整数月份"); }
      }
      return OaCostValidity.requireMonth(value, row);
    }
  }

  @JsonIgnoreProperties(ignoreUnknown = true)
  public record CostLine(long itemId, String productCode, Long costVersionId, String versionNo,
      String totalCost, String shippingFee, String sourceRevision, String technicalSourcesJson,
      String businessType, String sourceRowId, Integer sourceRowIndex, String status, String message,
      Integer validMonth, List<String> submittedDivisions) {
    boolean submitted() { return submittedDivisions != null; }
    CostLine confirmed(Integer month, List<String> divisions) {
      return new CostLine(itemId, productCode, costVersionId, versionNo, totalCost, shippingFee, sourceRevision,
          technicalSourcesJson, businessType, sourceRowId, sourceRowIndex, status, message, month, divisions);
    }
  }
  public record Status(Long submissionId, String status, String periodMonth, List<CostLine> costs,
      int totalProducts, int readyProducts, String fingerprint, String error, String returnReason,
      boolean canConfirm, boolean canHandle, boolean multiDivision, boolean personalSelection,
      List<String> currentDivisions, List<String> nextQuoters,
      List<Integer> validityMonths, Set<Long> resubmittableItemIds, Repricing repricing) {}
  public record Repricing(String closedMonth, int closedProducts, List<Long> previousItemIds) {}
  private record Resubmission(DivisionHandoff route, Set<Long> itemIds) {}
  private record Round(List<CostLine> costs, List<String> divisions, QuoteFinalSubmissionRepository.Submission accepted,
      List<Integer> months, boolean multi, boolean personalSelection, Repricing repricing) {
    boolean acceptsMonth(String period) {
      return accepted.month().equals(period) || repricing != null && accepted.month().compareTo(period) < 0;
    }
    boolean previousItem(long itemId) {
      return repricing != null && repricing.previousItemIds().contains(itemId);
    }
  }
  private record Prepared(QuoteFinalSubmissionRepository.Submission submission, ObjectNode body, boolean send) {}
  private static final Set<String> FROZEN = Set.of("PENDING", "UNKNOWN", "SUBMITTED", "COMPLETED");
  private final QuoteFinalSubmissionRepository repository;
  private final OaFormMapper forms;
  private final OaFormItemMapper items;
  private final ProductCostingContextResolver contexts;
  private final ProductCostingSuccessLookup successes;
  private final OaMessageRepository messages;
  private final OaMessageCodec codec;
  private final ObjectMapper json;
  private final TechnicalDataOaContext oaContext;
  private final QuoteCostingSubmissionService technicalSubmissions;
  private final OaFinalCostSubmissionClient oa;
  private final OaWorkflowAccessPolicy access;
  private final TransactionTemplate transaction;

  public QuoteFinalSubmissionService(QuoteFinalSubmissionRepository repository, OaFormMapper forms,
      OaFormItemMapper items, ProductCostingContextResolver contexts, ProductCostingSuccessLookup successes,
      OaMessageRepository messages, OaMessageCodec codec, ObjectMapper json, TechnicalDataOaContext oaContext,
      OaFinalCostSubmissionClient oa, OaWorkflowAccessPolicy access, PlatformTransactionManager manager,
      QuotePricingPeriod pricingPeriods, DivisionQuoters quoters, IncompleteQuoteRepricing repricing,
      QuoteCostingSubmissionService technicalSubmissions) {
    this.technicalSubmissions = technicalSubmissions;
    this.repricing = repricing;
    this.quoters = quoters;
    this.pricingPeriods = pricingPeriods;
    this.repository = repository; this.forms = forms; this.items = items; this.contexts = contexts;
    this.successes = successes; this.messages = messages; this.codec = codec; this.json = json;
    this.oaContext = oaContext; this.oa = oa; this.access = access;
    transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** 本月已交行取提交快照，跨月未齐单的上月金额只保留在原记录中。 */
  public Status status(String oaNo, String month, TechnicalDataActor actor) {
    return status(oaNo, month, actor, null);
  }

  private Status status(String oaNo, String month, TechnicalDataActor actor, String repeatError) {
    var form = requireForm(oaNo, actor);
    var prior = repository.current(form.getId());
    boolean frozen = prior != null && FROZEN.contains(prior.status());
    if (frozen && !"SUBMITTED".equals(prior.status())) return frozen(prior);
    String period;
    Round round;
    try {
      period = pricingPeriods.requireActiveMonth(month, form.getBusinessUnitType());
      round = round(form, period, actor, prior);
    } catch (IllegalArgumentException | IllegalStateException failure) {
      if (frozen) return frozen(prior);
      throw failure;
    }
    if (round.accepted() != null) {
      try {
        var repeat = resubmission(form, period, actor, round);
        var accepted = round.accepted();
        return view(accepted, accepted.status(), period, round, repeat.route(),
            fingerprint(form, period, round, repeat.route()), repeatError, false, false, repeat.itemIds());
      } catch (IllegalArgumentException | IllegalStateException unavailable) {
        // 他人已交、账号不再有效或流程已结束时，仍保留原来的查看和首次办理入口。
        if (frozen) return frozen(prior);
      }
    }
    var handoff = DivisionHandoff.WHOLE;
    boolean canHandle = false;
    var open = round.costs().stream().filter(c -> !c.submitted() && !round.previousItem(c.itemId())).toList();
    var ready = open.stream().filter(c -> "READY".equals(c.status())).toList();
    String gap = open.stream().filter(c -> !"READY".equals(c.status())).map(CostLine::message)
        .findFirst().orElse(null);
    // 个人勾选时只检查本人要交的行。整单模式仍优先提示缺成本的产品。
    String error = round.multi() || round.personalSelection() ? null : gap;
    try {
      handoff = handoff(form, period, actor, round);
      canHandle = true;
      if (ready.isEmpty()) error = gap != null ? gap : round.repricing() == null
          ? "报价单没有待提交的产品" : "上月已交的产品请由原报价员按本月成本再次提交";
      else if (handoff.requiresAllRemaining() && gap != null) error = gap;
      else preview(form, ready, oaContext.operatorEmployeeNo(actor.userId()));
    } catch (IllegalArgumentException | IllegalStateException failure) {
      if (error == null) error = failure.getMessage();
    }
    boolean allowed = error == null;
    String state = prior == null ? allowed ? "READY" : "NOT_READY" : prior.status();
    return view(prior, state, period, round, handoff, fingerprint(form, period, round, handoff),
        error != null ? error : prior == null ? null : prior.error(), allowed, canHandle, Set.of());
  }

  private Round round(OaForm form, String period, TechnicalDataActor actor, QuoteFinalSubmissionRepository.Submission prior) {
    boolean submitted = prior != null && "SUBMITTED".equals(prior.status());
    var partial = submitted ? prior : repository.partial(prior);
    var close = submitted ? null : repricing.forOrder(form.getId(), form.getBusinessUnitType(), period);
    var review = close == null ? null : new Repricing(close.closedMonth(), close.closedProducts(),
        partial == null ? List.of() : repository.previousItems(partial, period));
    var saved = new LinkedHashMap<Long,CostLine>();
    if (partial != null && (review == null || partial.month().equals(period))) {
      snapshot(partial).forEach(line -> saved.put(line.itemId(), line));
    }
    var costs = submitted ? List.copyOf(saved.values()) : currentCosts(form, period, actor.name(), saved);
    var divisions = DivisionHandoff.divisions(form.getSourceBusinessDivision());
    if (OaFinalCostSubmissionClient.routesByDivision(form.getProcessCode()) && divisions.size() <= 1) {
      var multiple = repository.selectedDivisions(form.getId()).stream()
          .flatMap(name -> DivisionHandoff.divisions(name).stream()).distinct().toList();
      if (multiple.size() > divisions.size()) divisions = multiple;
    }
    return new Round(costs, divisions, partial, OaCostValidity.fieldFor(form.getProcessCode(), null) == null
        ? List.of() : OaCostValidity.MONTHS,
        divisions.size() > 1 && OaFinalCostSubmissionClient.routesByDivision(form.getProcessCode()),
        DivisionHandoff.usesPersonalSelection(form.getProcessCode(), divisions), review);
  }

  private Resubmission resubmission(OaForm form, String period, TechnicalDataActor actor, Round round) {
    var accepted = round.accepted();
    if (actor.hasDirect("ROLE_admin") || accepted == null || !round.acceptsMonth(period)
        || !Objects.equals(accepted.sourceVersion(), repository.sourceVersion(form.getId()))
        || !accepted.documentId().equals(oaContext.document(form.getId()).requestId())) {
      throw invalid("原流程、核算月份或办理人员已变化，不能再次提交");
    }
    String employeeNo = oaContext.operatorEmployeeNo(actor.userId());
    var rows = repository.submittedItems(accepted, actor.userId(), employeeNo, round.repricing() != null);
    var mine = new LinkedHashSet<Long>();
    var others = new HashSet<String>();
    for (var line : round.costs()) {
      if (!line.submitted() && !round.previousItem(line.itemId())) continue;
      if (rows.contains(line.itemId())) mine.add(line.itemId());
      else if (line.submitted()) others.addAll(line.submittedDivisions());
    }
    if (mine.isEmpty()) throw invalid("本轮没有您已提交的产品");
    access.requireResubmission(form.getId());
    var accounts = quoters.active(form.getBusinessUnitType());
    var route = round.personalSelection()
        ? DivisionHandoff.personal(form.getProcessCode(), round.divisions(), accounts, actor.userId())
        : DivisionHandoff.resolve(round.divisions(), accounts, others, actor.userId(), round.multi());
    if (round.multi()) verifyRecipients(round, route, period, employeeNo);
    return new Resubmission(route, mine);
  }

  private void verifyRecipients(Round round, DivisionHandoff route, String period, String employeeNo) {
    var accepted = round.accepted();
    var remaining = new HashSet<>(repository.recipients(accepted));
    if (round.repricing() != null) {
      if (!accepted.month().equals(period)) remaining.addAll(repository.previousSenders(accepted));
      remaining.remove(employeeNo);
    }
    if (!remaining.equals(Set.copyOf(route.next().stream().map(DivisionQuoters.Account::employeeNo).toList()))) {
      throw invalid("转交人员已变化，请核对原 OA 流程");
    }
  }

  private DivisionHandoff handoff(OaForm form, String period, TechnicalDataActor actor, Round round) {
    if (actor.hasDirect("ROLE_admin")) throw invalid("管理员仅可查看，成本由对应事业部的报价员提交");
    if (round.costs().isEmpty()) throw invalid("报价单没有产品");
    if (!repository.linked(form.getId())) throw invalid("本单未关联 OA 原流程，可查看核算成本，暂不能提交 OA");
    var partial = round.accepted();
    if (partial != null && (!round.acceptsMonth(period)
        || !Objects.equals(partial.sourceVersion(), repository.sourceVersion(form.getId())))) {
      throw invalid("交接后原单版本或核算月份已变化，请核对原 OA 流程");
    }
    if (round.personalSelection()) {
      // 并行待办由 OA 按实际工号核实，不能把技术分派人当成唯一报价员。
      access.requireCosting(form.getId());
      var route = DivisionHandoff.personal(form.getProcessCode(), round.divisions(),
          quoters.active(form.getBusinessUnitType()), actor.userId());
      if (partial != null && repository.alreadySubmitted(partial, actor.userId())) {
        throw invalid("您本轮已提交，请刷新后使用“再次提交 OA”");
      }
      return route;
    }
    if (partial == null) {
      access.requireOaHandling(form.getId());
    } else {
      access.requireCosting(form.getId());
      if (!round.multi() || !repository.recipients(partial).contains(oaContext.operatorEmployeeNo(actor.userId()))) {
        throw invalid("本次成本已转交，等待剩余事业部报价员提交");
      }
    }
    var completed = new HashSet<String>();
    for (var line : round.costs()) if (line.submitted()) completed.addAll(line.submittedDivisions());
    var route = DivisionHandoff.resolve(round.divisions(), quoters.active(form.getBusinessUnitType()),
        completed, actor.userId(), round.multi());
    if (partial != null && round.repricing() != null && round.multi()) {
      verifyRecipients(round, route, period, oaContext.operatorEmployeeNo(actor.userId()));
    }
    if (route.requiresAllRemaining()) access.requireCostPublication(form.getId());
    return route;
  }

  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=true)
  public Status confirm(String oaNo, String month, String fingerprint, String requestKey,
      List<Selection> products, String remark, Long resubmitOf, TechnicalDataActor actor) {
    if (requestKey == null || !requestKey.matches("[A-Za-z0-9._-]{1,80}")) throw invalid("提交请求编号无效，请刷新后重试");
    if (fingerprint == null || !fingerprint.matches("[a-f0-9]{64}")) throw invalid("请先核对本次成本结果");
    var form = requireForm(oaNo, actor);
    String period = pricingPeriods.requireActiveMonth(month, form.getBusinessUnitType());
    var review = new OaFinalCostSubmissionClient.ReviewRemark(remark);
    Prepared prepared = transaction.execute(tx -> prepare(form, period, fingerprint, requestKey, products, review, resubmitOf, actor));
    if (prepared.send()) send(prepared);
    if (resubmitOf != null) {
      var attempt = repository.find(prepared.submission().id());
      if (Set.of("NOT_SENT", "REJECTED").contains(attempt.status())) {
        return status(oaNo, period, actor, "再次提交未成功，已保留原提交结果。" +
            Objects.toString(attempt.error(), "请核实 OA 办理权限"));
      }
    }
    return status(oaNo, period, actor);
  }

  private void send(Prepared prepared) {
    OaWorkflowResult result;
    try {
      result = oa.submit(prepared.body());
    } catch (RuntimeException failure) {
      // 调用开始后的异常无法证明 OA 未办理，不允许通过重试按钮再次推进节点。
      result = new OaWorkflowResult(null, OaWorkflowResult.Status.UNKNOWN, null, "OA_DELIVERY_UNCONFIRMED",
          "OA 提交结果尚未确认，请核实原流程", null, null, 0);
    }
    OaWorkflowResult receipt = result;
    transaction.executeWithoutResult(tx -> {
      repository.lockForm(prepared.submission().formId());
      repository.received(repository.lock(prepared.submission().id()), receipt, codec.write(receipt));
    });
  }

  private Prepared prepare(OaForm form, String period, String expected, String key,
      List<Selection> products, OaFinalCostSubmissionClient.ReviewRemark review, Long resubmitOf, TechnicalDataActor actor) {
    repository.lockForm(form.getId());
    var intent = new LinkedHashMap<String,Object>();
    intent.put("preview", expected);
    intent.put("products", products == null ? List.of() : products);
    intent.put("remark", review.value());
    if (resubmitOf != null) intent.put("resubmitOf", resubmitOf);
    String requestHash = codec.canonicalHash(intent);
    String localRequest = "I07:" + actor.userId() + ":" + key;
    var repeated = repository.byRequest(localRequest);
    if (repeated != null) {
      if (repeated.formId() != form.getId() || !repeated.month().equals(period) || !repeated.fingerprint().equals(requestHash)) {
        throw invalid("同一提交编号不能用于不同的成本结果或评审意见");
      }
      return new Prepared(repeated, null, false);
    }
    var prior = repository.current(form.getId());
    if (resubmitOf == null && prior != null && FROZEN.contains(prior.status())) return new Prepared(prior, null, false);
    form = requireForm(form.getOaNo(), actor);
    var round = round(form, period, actor, prior);
    if (resubmitOf != null && (round.accepted() == null || resubmitOf != round.accepted().id())) {
      throw invalid("提交进度已变化，请刷新后重新核对");
    }
    var repeat = resubmitOf == null ? null : resubmission(form, period, actor, round);
    var handoff = repeat == null ? handoff(form, period, actor, round) : repeat.route();
    if (!fingerprint(form, period, round, handoff).equals(expected)) {
      throw invalid("核算版本、原产品明细或办理人员已变化，请刷新核对成本后再提交");
    }
    Set<Long> resubmittable = repeat == null ? Set.of() : repeat.itemIds();
    var selection = QuoteSubmissionSelection.choose(round.costs(), products, handoff, !round.months().isEmpty(),
        resubmittable, round.repricing() == null ? List.of() : round.repricing().previousItemIds());
    if (repeat != null || !handoff.requiresAllRemaining()) {
      for (long itemId : selection.newItems()) access.requireCostPublication(form.getId(), itemId);
    }
    String employeeNo = oaContext.operatorEmployeeNo(actor.userId());
    var document = oaContext.document(form.getId());
    var body = oa.forSubmission(document.requestId(), employeeNo, document.processCode(), oaRows(selection.sending()),
        handoff.next().stream().map(DivisionQuoters.Account::employeeNo).toList(), selection.monthsByRow(), review);
    // 留在本地消息内。OA 的 request 只包含本人勾选的产品和本流程约定的字段。
    var payload = new LinkedHashMap<String,Object>();
    payload.put("documentId", document.requestId());
    payload.put("request", body);
    if (resubmitOf != null) payload.put("resubmitOf", resubmitOf);
    if (round.personalSelection()) payload.put("remainingProducts", round.costs().size() - selection.snapshot().size());
    String raw = codec.write(Map.of("schemaVersion", 1, "sourceSystem", document.peer().sourceSystem(),
        "environment", document.peer().environment(), "requestId", localRequest, "occurredAt", OffsetDateTime.now().toString(),
        "payload", payload));
    var type = OaMessageCodec.InterfaceType.QUOTE_COST_SUBMIT;
    long messageId = messages.enqueue(document.peer(), type, codec.decode(raw, document.peer(), type)).id();
    var submission = repository.create(form.getId(), form.getOaNo(), period, document.peer(), document.requestId(),
        form.getBusinessUnitType(), requestHash, codec.write(selection.snapshot()), actor.userId(), employeeNo, messageId);
    return new Prepared(submission, body, true);
  }

  private ObjectNode preview(OaForm form, List<CostLine> costs, String employee) {
    var document = oaContext.document(form.getId());
    return oa.preview(document.requestId(), employee, document.processCode(), oaRows(costs));
  }
  private List<OaFinalCostSubmissionClient.Row> oaRows(List<CostLine> costs) {
    return costs.stream().map(c -> new OaFinalCostSubmissionClient.Row(
        c.sourceRowIndex(), c.totalCost(), c.shippingFee(), c.businessType())).toList();
  }
  private List<CostLine> currentCosts(OaForm form, String period, String operator, Map<Long,CostLine> saved) {
    var products = items.selectList(Wrappers.<OaFormItem>lambdaQuery().eq(OaFormItem::getOaFormId, form.getId())
        .orderByAsc(OaFormItem::getSeq).orderByAsc(OaFormItem::getId));
    var rowIds = repository.sourceRows(form.getId());
    var openItems = new HashSet<Long>();
    for (var item : products) if (!saved.containsKey(item.getId())) openItems.add(item.getId());
    var issues = technicalSubmissions.publicationIssues(form.getId(), openItems);
    List<CostLine> result = new ArrayList<>();
    for (var item : products) {
      if (saved.containsKey(item.getId())) {
        result.add(saved.get(item.getId()));
        continue;
      }
      String product = item.getMaterialNo() == null ? item.getSunlModel() : item.getMaterialNo();
      String shipping = item.getShippingFee() == null ? null : item.getShippingFee().toPlainString();
      // 已交快照优先。退回、待批或尚未采用本轮资料时，旧成功版本仅供查看历史。
      var issue = issues.get(item.getId());
      if (issue != null) {
        boolean recost = issue == PublicationIssue.CHANGED && item.getConfirmedCostVersionId() != null;
        result.add(new CostLine(item.getId(), product, null, null, null, shipping, null, null,
            item.getBusinessType(), rowIds.get(item.getId()), item.getSeq(), recost ? "STALE" : "NOT_READY",
            issue.message(), null, null));
        continue;
      }
      try {
        var context = contexts.resolve(new ProductCostingRequest(form.getOaNo(), item.getId(), period, operator, false));
        // 展示与提交同一份最新成功保存结果。公共价格、费率变化由报价员主动重新核算，
        // 不能在提交前重新读取来源而把已经完成的成本隐藏或判成失效。
        var match = successes.findSaved(context);
        if (match.isEmpty()) throw invalid("尚无已完成的核算结果，请先完成核算");
        var version = match.get().version();
        if (version.getFinalQuoteAmount() == null || version.getFinalQuoteAmount().signum() < 0) throw invalid("最终成本缺失或为负数，请重新核算");
        if (item.getShippingFee() != null && item.getShippingFee().signum() < 0) throw invalid("产品运费不能为负数，请核对报价需求单");
        // 最终成本已包含一次材料费差额；TOTAL 仅为财务正常成本，不作为对外提交金额。
        result.add(new CostLine(item.getId(), product, version.getId(), version.getVersionNo(), version.getFinalQuoteAmount().toPlainString(),
            shipping, version.getSourceRevision(), version.getTechDataInputJson(), item.getBusinessType(), rowIds.get(item.getId()), item.getSeq(), "READY", null, null, null));
      } catch (IllegalArgumentException | IllegalStateException | QuoteIngestException failure) {
        // No valid current result: historical costs remain in their saved-version reader.
        result.add(new CostLine(item.getId(), product, null, null, null, shipping,
            null, null, item.getBusinessType(),
            rowIds.get(item.getId()), item.getSeq(), item.getConfirmedCostVersionId() != null ? "STALE" : "NOT_READY", failure.getMessage(), null, null));
      }
    }
    return List.copyOf(result);
  }
  private String fingerprint(OaForm form, String month, Round round, DivisionHandoff route) {
    var identity = new LinkedHashMap<String, Object>(Map.of("formId", form.getId(), "periodMonth", month,
        "sourceVersion", repository.linked(form.getId()) ? repository.sourceVersion(form.getId()) : 0,
        "processCode", Objects.toString(form.getProcessCode(), ""), "costs", round.costs(),
        "divisions", round.divisions(), "handoff", route, "previous", round.accepted() == null ? 0 : round.accepted().id()));
    if (round.repricing() != null) identity.put("repricing", round.repricing());
    return codec.canonicalHash(identity);
  }
  private List<CostLine> snapshot(QuoteFinalSubmissionRepository.Submission submission) {
    List<CostLine> costs = new ArrayList<>();
    codec.read(submission.snapshotJson()).forEach(c -> costs.add(json.convertValue(c, CostLine.class)));
    return List.copyOf(costs);
  }
  private Status frozen(QuoteFinalSubmissionRepository.Submission submission) {
    var round = new Round(snapshot(submission), List.of(), null, List.of(), false, false, null);
    return view(submission, submission.status(), submission.month(), round, DivisionHandoff.WHOLE,
        submission.fingerprint(), submission.error(), false, false, Set.of());
  }
  private Status view(QuoteFinalSubmissionRepository.Submission submission, String state, String month,
      Round round, DivisionHandoff route, String fingerprint, String error, boolean allowed, boolean canHandle, Set<Long> resubmittable) {
    var costs = round.costs();
    int ready = (int)costs.stream().filter(c -> c.totalCost() != null && "READY".equals(c.status())).count();
    return new Status(submission == null ? null : submission.id(), state, month, costs, costs.size(), ready, fingerprint,
        error, submission == null ? null : submission.returnReason(), allowed, canHandle, round.multi(),
        round.personalSelection(), route.mine(),
        route.next().stream().map(DivisionQuoters.Account::name).toList(), round.months(), resubmittable, round.repricing());
  }
  private OaForm requireForm(String oaNo, TechnicalDataActor actor) {
    if (actor == null || actor.userId() == null || actor.oaSession() || !actor.has("ingest:quote:cost-run:execute")) throw invalid("无权确认本报价");
    var form = forms.selectOne(Wrappers.<OaForm>lambdaQuery().eq(OaForm::getOaNo, oaNo));
    if (form == null || !Objects.equals(form.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType())) throw invalid("报价单不存在或不属于当前业务单元");
    return form;
  }
  private static IllegalArgumentException invalid(String message) { return new IllegalArgumentException(message); }
}
