package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.workflow.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.mapper.QuoteTechSubmissionMapper;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 一张 OA 单按产品退回：关联各原负责人，两步 OA 调用都确认成功后恢复该产品全部补录。 */
@Service
public class TechnicalDataReturnService {
  public record Target(long taskId, int expectedTaskVersion, List<String> modules, String reason) {
    @JsonAnySetter
    public void rejectUnknown(String key, JsonNode value) {
      throw invalid("未定义字段：" + key);
    }
  }

  public record Request(String requestKey, List<Target> targets, TechnicalDataReturnAdditions.Selection addition) {
    public Request(String requestKey, List<Target> targets) {
      this(requestKey, targets, null);
    }

    @JsonAnySetter
    public void rejectUnknown(String key, JsonNode value) {
      throw invalid("未定义字段：" + key);
    }
  }

  public record Reason(long taskId, String reason) {}

  public record Module(String moduleType, String label, String assigneeName, String employeeNo,
                       long recipientId, Long submissionId) {}

  public record Candidate(
      long taskId,
      long formId,
      String oaNo,
      String productNo,
      String accountingMonth,
      int taskVersion,
      List<Module> modules,
      Result lastReturn,
      String returnReason) {}

  public record Result(
      String batchId, String requestKey, String status, OaWorkflowResult oaResult,
      String step, int attempt, boolean canRetry, long actorId, List<TechnicalDataReturnAdditions.Added> added) {}

  private final TechnicalDataGalleryReturnMaterials galleryMaterials;
  private final TechnicalDataReturnAdditions additions;
  private final JdbcTemplate jdbc;
  private final QuoteTechTaskMapper tasks;
  private final QuoteTechModuleMapper modules;
  private final QuoteTechSubmissionMapper submissions;
  private final QuoteTechnicalDataRepository products;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataOaSubmissionLifecycle lifecycle;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final TechnicalDataOaContext context;
  private final OaWorkflowAccessPolicy access;
  private final OaTechnicalReturnClient client;
  private final OaTechnicalBatchRepository batches;
  private final OaTechnicalReturnDelivery delivery;
  private final OaMessageRepository messages;
  private final OaMessageCodec codec;
  private final OaWorkflowNotificationRepository notifications;
  private final TechnicalDataAuditLogService audit;
  private final TransactionTemplate transaction;

  public TechnicalDataReturnService(
      JdbcTemplate jdbc,
      QuoteTechTaskMapper tasks,
      QuoteTechModuleMapper modules,
      QuoteTechSubmissionMapper submissions,
      QuoteTechnicalDataRepository products,
      TechnicalDataOaRecipientRepository recipients,
      TechnicalDataOaSubmissionLifecycle lifecycle,
      TechnicalDataOaWorkflowRepository workflow,
      TechnicalDataOaContext context,
      OaWorkflowAccessPolicy access,
      OaTechnicalReturnClient client,
      OaTechnicalBatchRepository batches,
      OaTechnicalReturnDelivery delivery,
      OaMessageRepository messages,
      OaMessageCodec codec,
      OaWorkflowNotificationRepository notifications,
      TechnicalDataAuditLogService audit,
      PlatformTransactionManager manager, TechnicalDataGalleryReturnMaterials galleryMaterials,
      TechnicalDataReturnAdditions additions) {
    this.additions = additions;
    this.galleryMaterials = galleryMaterials;
    this.jdbc = jdbc;
    this.tasks = tasks;
    this.modules = modules;
    this.submissions = submissions;
    this.products = products;
    this.recipients = recipients;
    this.lifecycle = lifecycle;
    this.workflow = workflow;
    this.context = context;
    this.access = access;
    this.client = client;
    this.batches = batches;
    this.delivery = delivery;
    this.messages = messages;
    this.codec = codec;
    this.notifications = notifications;
    this.audit = audit;
    this.transaction = new TransactionTemplate(manager);
    this.transaction.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  @Transactional(readOnly = true)
  public List<Candidate> candidates(List<Long> ids, TechnicalDataActor actor) {
    if (ids == null || ids.isEmpty() || ids.stream().anyMatch(Objects::isNull) || ids.size() > 100)
      throw invalid("请选择 1 至 100 个产品");
    List<Candidate> result = new ArrayList<>();
    Long formId = requireTask(ids.getFirst(), actor, false).getOaFormId();
    // 从本批任一原产品重新进入时，恢复本次全部原产品及原因，避免只按当前一行重试。
    String pendingAddition = additions.pendingBatch(formId);
    var originals = new TreeSet<Long>();
    if (pendingAddition != null) {
      for (long message : batches.messageIds(pendingAddition)) {
        var scope = payload(message);
        originals.add(scope.path(TechnicalDataReturnAdditions.added(scope) ? "anchorTaskId" : "taskId").asLong());
      }
    }
    var selected = new TreeSet<>(ids);
    if (!Collections.disjoint(selected, originals)) selected.addAll(originals);
    var previews = new HashMap<String, Result>();
    var view = access.view(formId);
    for (long id : selected) {
      var task = requireTask(id, actor, false);
      if (!formId.equals(task.getOaFormId())) throw invalid("一次只能退回同一张 OA 单的资料");
      boolean allowed =
          view != null
              && view.canCost()
              && Set.of("COSTING", "RECOSTING", "TECHNICAL").contains(view.state());
      List<Module> choices = new ArrayList<>();
      String returnReason = null;
      var currentPeople = recipients.current(id);
      boolean pending = currentPeople.stream().anyMatch(person -> "RETURN_PENDING".equals(person.todoStatus()));
      var productModules = modules.selectByTaskId(id);
      var last =
          jdbc.queryForList(
              """
SELECT m.technical_batch_id FROM lp_quote_tech_oa_recipient r
JOIN lp_oa_integration_message m ON m.id=r.return_message_id
WHERE r.task_id=? AND r.active_flag=1 AND m.technical_batch_id IS NOT NULL ORDER BY m.id DESC LIMIT 1
""",
              String.class,
              id);
      var previous = originals.contains(id) ? batches.find(pendingAddition, false)
          : last.isEmpty() ? null : batches.find(last.getFirst(), false);
      boolean restarting = pending && allowed && canRestart(previous);
      var additions = allowed && (!pending || restarting) ? galleryMaterials.missing(task, productModules, currentPeople) : Map.<String,TechnicalDataModuleRequirement>of();
      boolean completeProduct = productModules.stream().filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag()))
          .allMatch(module -> additions.containsKey(module.getModuleType()) || TechnicalDataSubmissionState.submitted(module.getModuleStatus())
              && module.getAssigneeUserId() != null);
      for (var person : currentPeople) {
        Set<String> pendingModules = new HashSet<>();
        if (pending) {
          if (!"RETURN_PENDING".equals(person.todoStatus()) || person.returnMessageId() == null) continue;
          var scope = payload(person.returnMessageId());
          scope.path("moduleTypes").forEach(type -> pendingModules.add(type.asText()));
          returnReason = currentReason(person, scope);
        } else if (!allowed || !completeProduct || !submitted(person)) continue;
        for (var module : productModules) {
          if (additions.containsKey(module.getModuleType()) || pending && !restarting && module.getAssigneeUserId() == null && pendingModules.contains(module.getModuleType())
              || Objects.equals(module.getAssigneeUserId(), person.userId())
              && (pending ? pendingModules.contains(module.getModuleType()) : TechnicalDataSubmissionState.submitted(module.getModuleStatus()))) {
            choices.add(
                new Module(
                    module.getModuleType(),
                    TechnicalDataModuleType.valueOf(module.getModuleType()).displayName(),
                    person.name(),
                    person.externalUserId(),
                    person.id(),
                    person.latestSubmissionId()));
          }
        }
      }
      var product =
          products
              .findActiveProduct(task.getOaFormItemId(), task.getAccountingMonth())
              .orElseThrow();
      result.add(
          new Candidate(
              id,
              formId,
              task.getOaNo(),
              TechnicalDataSubmissionRemark.productLabel(product),
              task.getAccountingMonth(),
              task.getTaskVersion(),
              choices,
              previous == null ? null : previews.computeIfAbsent(previous.id(), ignored -> result(previous)),
              returnReason));
    }
    return result;
  }

  public Result submit(Request request, TechnicalDataActor actor) {
    validate(request);
    String id = Objects.requireNonNull(transaction.execute(status -> prepare(request, actor)));
    delivery.send(id, this::validateBeforeSending);
    return Objects.requireNonNull(transaction.execute(status -> complete(id)));
  }

  public Result status(String id, TechnicalDataActor actor) {
    return transaction.execute(
        status -> {
          var batch = batches.find(id, false);
          if (batch == null || !"I05".equals(batch.operation())) throw invalid("退回记录不存在");
          var linked = batches.messageIds(id);
          if (linked.isEmpty()) throw invalid("退回记录缺少任务范围");
          for (long message : linked)
            requireTask(payload(message).path("taskId").asLong(), actor, false);
          return complete(id);
        });
  }

  public Result retryRejection(String id, int expectedAttempt, List<Reason> reasons, TechnicalDataActor actor) {
    if (expectedAttempt < 1) throw invalid("退回重试次数无效");
    boolean revised = Boolean.TRUE.equals(transaction.execute(tx -> {
      var original = batches.find(id, false);
      if (original == null || !"I05".equals(original.operation()) || actor == null || original.actorId() != actor.userId())
        throw invalid("只能由原报价员继续本次退回");
      jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, original.formId());
      var batch = batches.find(id, true);
      for (long message : batches.messageIds(id)) requireTask(payload(message).path("taskId").asLong(), actor, false);
      if (batch.returnAttempt() != expectedAttempt || !"REJECT".equals(batch.returnStep())
          || !Set.of("RETURN_FAILED", "REJECT_READY").contains(batch.status())) return false;
      return reviseReasons(batch, reasons, actor);
    }));
    if (revised) delivery.send(id, this::validateBeforeSending);
    else delivery.retryRejection(id, expectedAttempt, this::validateBeforeSending);
    return Objects.requireNonNull(transaction.execute(tx -> complete(id)));
  }

  /** 修改原因后先用原 submitRequest 的 remark 同步，再办理退回；原消息与修改审计保留。 */
  private boolean reviseReasons(OaTechnicalBatchRepository.Batch batch, List<Reason> reasons, TechnicalDataActor actor) {
    if (reasons == null) return false;
    Map<Long, String> byTask = new TreeMap<>();
    for (var reason : reasons) {
      if (reason == null || reason.taskId() <= 0 || reason.reason() == null || reason.reason().isBlank()
          || reason.reason().length() > 500 || byTask.putIfAbsent(reason.taskId(), reason.reason().trim()) != null)
        throw invalid("请填写每个退回产品的原因（1—500字），不能重复产品");
    }
    var linked = batches.messageIds(batch.id());
    Set<Long> expected = new HashSet<>();
    boolean changed = false;
    for (long message : linked) {
      var scope = payload(message);
      long taskId = scope.path("taskId").asLong();
      expected.add(taskId);
      var person = returnPerson(message, scope);
      if (person == null) throw invalid("原退回负责人不存在，请核实原任务");
      changed |= !Objects.equals(byTask.get(taskId), currentReason(person, scope));
    }
    if (expected.isEmpty() || !expected.equals(byTask.keySet())) throw invalid("只能修改本次退回产品的原因，不能更换产品范围");
    if (!changed) return false;
    validateBeforeSending(batch);
    var document = context.document(batch.formId());
    List<OaTechnicalReturnClient.Target> targets = new ArrayList<>();
    for (long message : linked) {
      var scope = payload(message);
      var task = requireTask(scope.path("taskId").asLong(), actor, true);
      var person = returnPerson(message, scope);
      var product = products.lockActiveProducts(task.getId()).getFirst();
      List<String> selected = new ArrayList<>();
      scope.path("moduleTypes").forEach(type -> selected.add(type.asText()));
      targets.add(new OaTechnicalReturnClient.Target(TechnicalDataSubmissionRemark.productLabel(product), selected,
          person.externalUserId(), person.name(), byTask.get(task.getId()), TechnicalDataReturnAdditions.added(scope)));
    }
    var request = batch.request().deepCopy();
    var revised = client.preview(new OaTechnicalReturnClient.Request(document.requestId(), document.processCode(),
        batch.request().path("userid").asText(), targets, context.workbenchUrl(document.formId())));
    request.set("remark", revised.get("remark"));
    request.withObject("/otherParams").set("src", revised.at("/otherParams/src"));
    // 全部验证通过后才覆盖待发送意见；当前发送次数用于并发与重复点击去重。
    for (long message : linked) {
      var scope = payload(message);
      var task = tasks.selectByIdForUpdate(scope.path("taskId").asLong());
      var person = returnPerson(message, scope);
      String before = currentReason(person, scope), after = byTask.get(task.getId());
      if (!Objects.equals(before, after)) {
        if (TechnicalDataReturnAdditions.added(scope)) recipients.recordAddition(message, actor.userId(), after);
        else recipients.state(person.id(), person.latestSubmissionId(), "RETURN_PENDING", "RETURN_PENDING", after);
        audit.record(task, products.lockActiveProducts(task.getId()).getFirst(), person.latestSubmissionId(),
            "RETURN_REASON_CHANGED", before, after, "报价员修改退回原因", actor, batch.id(),
            "I05-REASON:" + batch.id() + ":" + batch.returnAttempt() + ":" + message);
      }
    }
    var firstScope = payload(linked.getFirst());
    var task = tasks.selectByIdForUpdate(firstScope.path("taskId").asLong());
    audit.record(task, products.lockActiveProducts(task.getId()).getFirst(), submissionId(firstScope),
        "RETURN_REMARK_REVISED", codec.write(Map.of("request", batch.request(), "receipt", batch.peopleResult())),
        codec.write(request), "重新同步修改后的退回说明", actor, batch.id(),
        "I05-REMARK:" + batch.id() + ":" + batch.returnAttempt());
    batches.reviseReturnRemark(batch, request);
    return true;
  }

  private Recipient returnPerson(long message, JsonNode scope) {
    return TechnicalDataReturnAdditions.added(scope) ? recipients.findByMessage(message)
        : recipients.findById(scope.path("recipientId").asLong());
  }

  private static Long submissionId(JsonNode scope) {
    return scope.hasNonNull("submissionId") ? scope.path("submissionId").asLong() : null;
  }

  private String currentReason(Recipient person, JsonNode scope) {
    return person.returnReason() == null ? scope.path("reason").asText() : person.returnReason();
  }

  /** OA 没有人员修改结果查询接口；只有原报价员实际核实成功后，才能续办第二步。 */
  public Result confirmPeople(String id, int expectedAttempt, String note, TechnicalDataActor actor) {
    if (expectedAttempt < 1 || note == null || note.isBlank() || note.trim().length() > 500)
      throw invalid("请填写核实 OA 人员更新成功的依据（1—500字）");
    boolean confirmed = Boolean.TRUE.equals(transaction.execute(tx -> {
      var original = batches.find(id, false);
      if (original == null || !"I05".equals(original.operation()) || actor == null || original.actorId() != actor.userId())
        throw invalid("只能由原报价员核实本次人员更新结果");
      jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, original.formId());
      var batch = batches.find(id, true);
      var linked = batches.messageIds(id);
      if (linked.isEmpty()) throw invalid("退回记录缺少任务范围");
      for (long message : linked) requireTask(payload(message).path("taskId").asLong(), actor, false);
      var previousConfirmation = batch.peopleResult() == null || batch.peopleResult().response() == null
          ? null : batch.peopleResult().response().get("manualConfirmation");
      if (previousConfirmation != null && previousConfirmation.path("attempt").asInt() == expectedAttempt) return false;
      if (!"UNKNOWN".equals(batch.status()) || !"PEOPLE".equals(batch.returnStep()) || batch.returnAttempt() != expectedAttempt)
        throw invalid("当前并非本次人员更新结果未知，请刷新退回结果");
      validateBeforeSending(batch);
      var evidence = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
      evidence.set("originalResult", codec.read(codec.write(batch.peopleResult())));
      evidence.putObject("manualConfirmation").put("actorId", actor.userId()).put("actorName", actor.name())
          .put("attempt", expectedAttempt).put("note", note.trim())
          .put("confirmedAt", CostPricingPeriodUtils.businessTimestamp(java.time.Instant.now()));
      var result = new OaWorkflowResult("MANUAL:" + id, OaWorkflowResult.Status.SUCCESS, null,
          "MANUAL_CONFIRMED", "原报价员核实 OA 人员更新成功", batch.request().path("requestId").asText(), evidence, 0);
      batches.confirmPeopleManually(batch, result);
      for (long message : linked) {
        var scope = payload(message);
        var task = requireTask(scope.path("taskId").asLong(), actor, false);
        audit.record(task, products.lockActiveProducts(task.getId()).getFirst(), submissionId(scope),
            "RETURN_PEOPLE_MANUALLY_CONFIRMED", "UNKNOWN", "REJECT_READY", note.trim(), actor, id,
            "I05-CONFIRM-PEOPLE:" + message);
      }
      return true;
    }));
    if (confirmed) delivery.retryRejection(id, expectedAttempt, this::validateBeforeSending);
    return Objects.requireNonNull(transaction.execute(tx -> complete(id)));
  }

  /** 提前通知只保存；I05 开放编辑必须有 rejectRequest 的成功回执。 */
  @Transactional
  public boolean confirmFromNotification(String id, OaWorkflowNotification event, long notificationId) {
    var original = batches.find(id, false);
    if (original == null) throw invalid("退回记录不存在");
    jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, original.formId());
    var batch = batches.find(id, true);
    if (!event.technical() || !"I05".equals(batch.operation())
        || !event.requestId().equals(batch.request().path("requestId").asText())
        || !Set.of("SENDING", "UNKNOWN", "RETURN_FAILED", "OA_ACCEPTED").contains(batch.status())
        || !"REJECT".equals(batch.returnStep())
        || batch.peopleResult() == null || batch.peopleResult().status() != OaWorkflowResult.Status.SUCCESS) {
      throw invalid("退回人员尚未确认成功，或节点退回未处于等待确认状态，不能用此通知开放编辑");
    }
    Set<String> expectedEmployees = new HashSet<>();
    for (long message : batches.messageIds(id)) {
      var scope = payload(message);
      if (TechnicalDataReturnAdditions.added(scope)) {
        var task = tasks.selectByIdForUpdate(scope.path("taskId").asLong());
        expectedEmployees.add(additions.requireWaiting(task, scope, message).externalUserId());
        continue;
      }
      var person = recipients.findById(scope.path("recipientId").asLong());
      if (person == null || !person.active() || !"RETURN_PENDING".equals(person.todoStatus())
          || !Objects.equals(person.returnMessageId(), message)
          || !Objects.equals(person.latestSubmissionId(), scope.path("submissionId").asLong())) {
        throw invalid("原退回任务已变化，不能用通知确认其他轮次");
      }
      expectedEmployees.add(person.externalUserId());
    }
    if (expectedEmployees.isEmpty() || !new HashSet<>(event.employeeNos()).containsAll(expectedEmployees)) {
      throw invalid("通知未覆盖本次退回的全部技术员，不能确认整批退回");
    }
    if (!"OA_ACCEPTED".equals(batch.status())) {
      boolean failed = "RETURN_FAILED".equals(batch.status());
      jdbc.update("""
          UPDATE lp_oa_integration_message SET technical_batch_id=?,status=?,error_stage='DELIVERY',
            error_code=?,error_message=? WHERE id=? AND direction='INBOUND' AND interface_type='WORKFLOW_EVENT'
              AND (technical_batch_id IS NULL OR technical_batch_id=?)
          """, id, failed ? "REJECTED" : "WAITING_HANDLER", failed ? "OA_RETURN_FAILED" : "OA_RETURN_PENDING",
          failed ? "退回接口未成功，通知不开放编辑" : "通知已接收，等待退回接口明确成功", notificationId, id);
      return false;
    }
    if (batch.result() == null || batch.result().status() != OaWorkflowResult.Status.SUCCESS)
      throw invalid("缺少 OA 退回接口成功回执，不能开放编辑");
    complete(id, true);
    return true;
  }

  private String prepare(Request request, TechnicalDataActor actor) {
    context.lockActor(actor);
    var normalized = request.targets().stream()
                .sorted(Comparator.comparingLong(Target::taskId))
                .map(
                    target ->
                        new Target(
                            target.taskId(),
                            target.expectedTaskVersion(),
                            target.modules().stream().sorted().toList(),
                            target.reason().trim()))
                .toList();
    // 旧请求继续使用原摘要，避免升级后将同一退回识别成新的操作。
    String fingerprint = codec.canonicalHash(request.addition() == null ? normalized
        : Map.of("targets", normalized, "addition", request.addition()));
    var previous = batches.findRequest("I05", actor.userId(), request.requestKey());
    if (previous != null) {
      if (!previous.inputFingerprint().equals(fingerprint)) throw invalid("同一退回编号不能更换产品、板块或原因");
      for (var target : request.targets()) requireTask(target.taskId(), actor, false);
      if (request.addition() != null) requireAnchor(request.addition(), actor, false);
      return previous.id();
    }
    var first = request.addition() == null ? requireTask(request.targets().getFirst().taskId(), actor, false)
        : requireAnchor(request.addition(), actor, false);
    var document = context.document(first.getOaFormId());
    jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, document.formId());
    var node = access.quoterNode(document.formId());
    if (node.actorId() != actor.userId()) throw invalid("当前账号与 OA 报价员身份不一致");
    var rejection = client.previewRejection(document.requestId(), node.employeeNo(), context.rejectionNode(document));
    endFailedReturns(document.formId(), request, actor);
    String id = UUID.randomUUID().toString();
    batches.insert(id, "I05", document.formId(), actor.userId(), request.requestKey(), fingerprint);
    List<OaTechnicalReturnClient.Target> commands = new ArrayList<>();
    Recipient original = null;
    if (request.addition() != null) {
      var anchor = requireAnchor(request.addition(), actor, true);
      original = recipients.findById(request.addition().recipientId());
      if (!submitted(original) || !anchor.getOaFormId().equals(document.formId()))
        throw invalid("只能追加给本单已提交资料的原技术员，请刷新后重试");
      commands.addAll(additions.prepare(request.addition(), anchor, original, document, node.formVersion(),
          id, request.requestKey(), actor));
    }
    for (var target :
        request.targets().stream().sorted(Comparator.comparingLong(Target::taskId)).toList()) {
      var returned = prepareProductReturn(target, id, request.requestKey(), document, node, actor);
      if (original != null) {
        if (!Objects.equals(first.getOaFlowId(), tasks.selectById(target.taskId()).getOaFlowId()))
          throw invalid("追加产品和退回资料必须属于同一张单、同一核算月份");
        for (var command : returned) if (!command.employeeNo().equals(original.externalUserId()))
          throw invalid("追加时只能同时退回同一位原技术员的产品，请分开办理");
      }
      commands.addAll(returned);
    }
    batches.prepareReturn(
        id,
        client.preview(
            new OaTechnicalReturnClient.Request(
                document.requestId(),
                document.processCode(),
                node.employeeNo(),
                commands,
                context.workbenchUrl(document.formId()))), rejection);
    return id;
  }

  private QuoteTechTask requireAnchor(TechnicalDataReturnAdditions.Selection selection, TechnicalDataActor actor,
      boolean lock) {
    var person = recipients.findById(selection.recipientId());
    if (person == null) throw invalid("未找到原技术员的办理记录，请刷新后重试");
    return requireTask(person.taskId(), actor, lock);
  }

  /** OA 可人工干预后重新办理；明确失败的旧请求不再占用整单，原报文和回执保留。 */
  private void endFailedReturns(long formId, Request request, TechnicalDataActor actor) {
    var ids = jdbc.queryForList("""
        SELECT id FROM lp_oa_technical_batch WHERE oa_form_id=? AND operation='I05'
          AND status IN ('PREPARED','SENDING','REJECT_READY','RETURN_FAILED','OA_ACCEPTED','UNKNOWN')
        ORDER BY created_at,id
        """, String.class, formId);
    var failed = new ArrayList<OaTechnicalBatchRepository.Batch>();
    for (String id : ids) {
      var batch = batches.find(id, true);
      if (!canRestart(batch)) {
        throw invalid(pendingReturnMessage(batch));
      }
      failed.add(batch);
    }
    var selected = request.targets().stream().map(Target::taskId).collect(java.util.stream.Collectors.toSet());
    var restored = new TreeSet<Long>();
    for (var batch : failed) {
      for (long message : batches.messageIds(batch.id())) {
        var scope = payload(message);
        var task = tasks.selectByIdForUpdate(scope.path("taskId").asLong());
        if (TechnicalDataReturnAdditions.added(scope)) {
          additions.finish(batch, task, scope, message, false);
          continue;
        }
        var person = recipients.findById(scope.path("recipientId").asLong());
        if (person == null || !person.active() || !"RETURN_PENDING".equals(person.todoStatus())
            || !Objects.equals(person.returnMessageId(), message)
            || !Objects.equals(person.latestSubmissionId(), scope.path("submissionId").asLong())) continue;
        var submission = submissions.selectById(person.latestSubmissionId());
        if (task == null || submission == null || !TechnicalDataSubmissionState.acceptedByOa(submission.getSubmissionStatus()))
          throw invalid("原退回的技术资料已变化，请刷新后核实当前提交记录");
        String state = "APPROVED".equals(submission.getSubmissionStatus()) ? "DONE" : "SUBMITTED";
        recipients.state(person.id(), person.latestSubmissionId(), "RETURN_PENDING", state, null);
        restored.add(task.getId());
        audit.record(task, null, submission.getId(), "FAILED_RETURN_CLOSED", "RETURN_PENDING", state,
            "重新发起退回，结束原失败请求：" + batch.result().message(), actor, request.requestKey(),
            "I05-CLOSED:" + batch.id() + ":" + message);
      }
      if (jdbc.update("UPDATE lp_oa_technical_batch SET status=?,updated_at=NOW(3) WHERE id=? AND status='RETURN_FAILED'",
          batch.result().status().name(), batch.id()) != 1) throw invalid("原退回状态已变化，请刷新后重试");
      batches.finishMessages(batches.find(batch.id(), false));
      jdbc.update("""
          UPDATE lp_oa_integration_message SET status='REJECTED',error_code='OA_RETURN_FAILED',
            error_message='原退回明确失败，已由新退回请求接续',processed_at=NOW(3)
          WHERE technical_batch_id=? AND direction='INBOUND' AND status='WAITING_HANDLER'
          """, batch.id());
    }
    for (long taskId : restored) {
      // 所选产品在本事务的 prepareProductReturn 中一次性更新，保留客户端看到的任务版本。
      if (!selected.contains(taskId)) {
        recipients.refreshTask(taskId);
        workflow.refreshFinance(tasks.selectById(taskId).getOaFlowId());
      }
    }
  }

  private boolean canRestart(OaTechnicalBatchRepository.Batch batch) {
    return batch != null && "RETURN_FAILED".equals(batch.status()) && "REJECT".equals(batch.returnStep())
        && batch.result() != null && Set.of(OaWorkflowResult.Status.REJECTED, OaWorkflowResult.Status.NOT_SENT)
            .contains(batch.result().status());
  }

  // “继续退回”重放原请求。若新增缺口，界面只提供“重新发起退回”，由报价员确认新的整产品范围。
  private boolean returnScopeChanged(OaTechnicalBatchRepository.Batch batch) {
    for (long message : batches.messageIds(batch.id())) {
      var scope = payload(message);
      var task = tasks.selectById(scope.path("taskId").asLong());
      if (task == null) continue;
      if (TechnicalDataReturnAdditions.added(scope)) {
        var person = recipients.findByMessage(message);
        if (person == null || !"WAITING".equals(person.todoStatus()) || !additions.sameModules(task, scope)) return true;
        continue;
      }
      var rows = modules.selectByTaskId(task.getId());
      var additions = galleryMaterials.missing(task, rows, recipients.current(task.getId()));
      Set<String> current = new HashSet<>(additions.keySet());
      rows.stream().filter(row -> Integer.valueOf(1).equals(row.getRequiredFlag()))
          .forEach(row -> current.add(row.getModuleType()));
      var original = new HashSet<String>();
      scope.path("moduleTypes").forEach(value -> original.add(value.asText()));
      if (!current.equals(original)) return true;
    }
    return false;
  }

  private String pendingReturnMessage(OaTechnicalBatchRepository.Batch batch) {
    String message = switch (batch.status()) {
      case "UNKNOWN" -> "本单原退回的 OA 结果尚未确认，请先核实原请求";
      case "REJECT_READY" -> "本单已回传技术员，流程退回尚未完成，请继续原退回";
      case "OA_ACCEPTED" -> "OA 已受理本单原退回，请刷新原退回结果";
      case "PREPARED", "SENDING" -> "本单原退回正在处理，请刷新原退回结果";
      default -> "本单原退回记录不完整，请先核实原请求";
    };
    var result = batch.result();
    return result == null || result.message() == null ? message : message + "：" + result.message()
        + (result.errorCode() == null ? "" : "（" + result.errorCode() + "）");
  }

  /** 退回范围是整个产品；按原负责人归组发送，不能遗漏该产品的补录模块。 */
  private List<OaTechnicalReturnClient.Target> prepareProductReturn(
      Target target,
      String batchId,
      String requestKey,
      TechnicalDataOaContext.Document document,
      OaWorkflowAccessPolicy.QuoterNode node,
      TechnicalDataActor actor) {
    List<OaTechnicalReturnClient.Target> commands = new ArrayList<>();
    var task = requireTask(target.taskId(), actor, true);
    if (!Objects.equals(task.getOaFormId(), document.formId())) throw invalid("一次只能退回同一张 OA 单的资料");
    if (!Objects.equals(task.getTaskVersion(), target.expectedTaskVersion()))
      throw invalid("产品任务已变化，请刷新后再退回");
    var all = modules.selectByTaskId(task.getId());
    var people = recipients.current(task.getId());
    var additions = galleryMaterials.missing(task, all, people);
    var required = all.stream().filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag()))
        .map(com.sanhua.marketingcost.entity.QuoteTechModule::getModuleType).collect(java.util.stream.Collectors.toSet());
    required.addAll(additions.keySet());
    if (!required.equals(new HashSet<>(target.modules())))
      throw invalid("请按产品退回全部补录模块，不能只选择部分板块");
    Map<Long, List<String>> groups = new TreeMap<>();
    for (String code : target.modules()) {
      if (additions.containsKey(code)) {
        groups.computeIfAbsent(people.getFirst().userId(), ignored -> new ArrayList<>()).add(code);
        continue;
      }
      var module =
          all.stream()
              .filter(value -> code.equals(value.getModuleType()))
              .findFirst()
              .orElseThrow();
      if (!TechnicalDataSubmissionState.submitted(module.getModuleStatus())
          || module.getAssigneeUserId() == null
          || !Integer.valueOf(1).equals(module.getRequiredFlag()))
        throw invalid("只能退回已提交的补录板块：" + code);
      groups.computeIfAbsent(module.getAssigneeUserId(), ignored -> new ArrayList<>()).add(code);
    }
    var product = products.lockActiveProducts(task.getId()).getFirst();
    for (var group : groups.entrySet()) {
      var person =
          recipients.current(task.getId()).stream()
              .filter(row -> row.userId() == group.getKey())
              .findFirst()
              .orElseThrow();
      if (!submitted(person)) throw invalid("原技术员任务尚未成功提交，或已有退回等待 OA 确认");
      var selected =
          group.getValue().stream()
              .sorted(Comparator.comparingInt(TechnicalDataModuleType::orderOf))
              .toList();
      String employee = context.technicianEmployeeNo(person.userId());
      if (!employee.equals(person.externalUserId())) throw invalid("原负责人身份已变化，请核实工号关联");
      var submission = submissions.selectById(person.latestSubmissionId());
      commands.add(
          new OaTechnicalReturnClient.Target(
              TechnicalDataSubmissionRemark.productLabel(product), selected, employee, person.name(), target.reason().trim()));
      long message =
          context.linkMessage(
              document,
              batchId,
              OaMessageCodec.InterfaceType.TECH_RETURN,
              Long.toString(person.id()),
              Map.of(
                  "taskId",
                  task.getId(),
                  "recipientId",
                  person.id(),
                  "submissionId",
                  submission.getId(),
                  "moduleTypes", selected,
                  "newMaterialTypes", additions.keySet(),
                  "reason",
                  target.reason().trim(),
                  "formVersion",
                  node.formVersion()));
      recipients.requestReturn(
          person.id(), submission.getId(), message, actor.userId(), target.reason().trim());
      audit.record(
          task,
          product,
          submission.getId(),
          "MATERIAL_RETURN_REQUESTED",
          "DONE",
          "RETURN_PENDING",
          person.name() + "：" + target.reason().trim(),
          actor,
          requestKey,
          "I05-REQUEST:" + message);
    }
    recipients.refreshTask(task.getId());
    // 这里只发起退回；OA 确认成功后由 financeReturned 作废资料确认。
    return commands;
  }

  private void validateBeforeSending(OaTechnicalBatchRepository.Batch batch) {
    jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, batch.formId());
    var node = access.quoterNode(batch.formId());
    for (long message : batches.messageIds(batch.id())) {
      var scope = payload(message);
      if (!sameReturnIdentity(batch, node)
          || node.formVersion() != scope.path("formVersion").asLong()) {
        throw invalid("OA 报价员办理状态或需求版本已变化，本次退回未发送");
      }
      var task = tasks.selectByIdForUpdate(scope.path("taskId").asLong());
      if (TechnicalDataReturnAdditions.added(scope)) {
        additions.requireWaiting(task, scope, message);
        additions.requireSameModules(task, scope);
        continue;
      }
      var person = recipients.findById(scope.path("recipientId").asLong());
      if (!Integer.valueOf(1).equals(task.getActiveFlag())
          || person == null
          || !person.active()
          || !"RETURN_PENDING".equals(person.todoStatus())
          || !Objects.equals(person.returnMessageId(), message)
          || !Objects.equals(person.latestSubmissionId(), scope.path("submissionId").asLong()))
        throw invalid("原技术任务已变化，本次退回未发送");
    }
  }

  /** COSTING 通知会更新本地办理编号；退回始终绑定原报价员及原 OA 流程。 */
  private boolean sameReturnIdentity(OaTechnicalBatchRepository.Batch batch, OaWorkflowAccessPolicy.QuoterNode node) {
    return node.actorId() == batch.actorId()
        && node.requestId().equals(batch.request().path("requestId").asText())
        && node.employeeNo().equals(batch.request().path("userid").asText());
  }

  private void requireApplicableReceipt(OaTechnicalBatchRepository.Batch batch, JsonNode scope, boolean notifiedByOa) {
    var view = access.view(batch.formId());
    long version =
        jdbc.queryForObject(
            "SELECT source_version FROM lp_oa_quote_document WHERE oa_form_id=?",
            Long.class,
            batch.formId());
    // OA 通知已核验原流程和退回范围，回调身份无需具备报价员的浏览器办理权限。
    boolean sameQuoter = notifiedByOa || view != null && view.canCost()
        && sameReturnIdentity(batch, access.quoterNode(batch.formId()));
    if (view == null
        || view.syncError() != null
        || !Set.of("COSTING", "RECOSTING", "TECHNICAL").contains(view.state())
        || version != scope.path("formVersion").asLong()
        || Set.of("COSTING", "RECOSTING").contains(view.state()) && !sameQuoter) {
      throw invalid("OA 已接收退回，但当前流程或需求版本已变化，尚未开放编辑，请核实原请求");
    }
  }

  private Result complete(String id) {
    return complete(id, false);
  }

  private Result complete(String id, boolean notifiedByOa) {
    var original = batches.find(id, false);
    jdbc.queryForObject(
        "SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, original.formId());
    var batch = batches.find(id, true);
    if ("RETURN_FAILED".equals(batch.status())) {
      jdbc.update("""
          UPDATE lp_oa_integration_message SET status='REJECTED',error_code='OA_RETURN_FAILED',
            error_message='退回接口未成功，通知不开放编辑',processed_at=NOW(3)
          WHERE technical_batch_id=? AND direction='INBOUND' AND status='WAITING_HANDLER'
          """, id);
    }
    if (batch.result() == null
        || "SUCCESS".equals(batch.status())
        || "UNKNOWN".equals(batch.status())) return result(batch);
    boolean accepted = "OA_ACCEPTED".equals(batch.status());
    boolean rejected = Set.of("REJECTED", "NOT_SENT").contains(batch.status());
    if (!accepted && !rejected) return result(batch);
    for (long message : batches.messageIds(id)) {
      var scope = payload(message);
      var task = tasks.selectByIdForUpdate(scope.path("taskId").asLong());
      if (TechnicalDataReturnAdditions.added(scope)) {
        if (accepted) {
          if (!"REJECT".equals(batch.returnStep()) || batch.peopleResult() == null
              || batch.peopleResult().status() != OaWorkflowResult.Status.SUCCESS)
            throw invalid("退回两步尚未全部确认，不能开放新增产品");
          requireApplicableReceipt(batch, scope, notifiedByOa);
        }
        additions.finish(batch, task, scope, message, accepted);
        continue;
      }
      if (!Integer.valueOf(1).equals(task.getActiveFlag())) continue;
      var person = recipients.findById(scope.path("recipientId").asLong());
      if (person == null) throw invalid("原退回负责人不存在，请核实原任务");
      if (!Objects.equals(person.returnMessageId(), message)
          || !"RETURN_PENDING".equals(person.todoStatus())) continue;
      if (!person.active()
          || !Objects.equals(person.latestSubmissionId(), scope.path("submissionId").asLong())) {
        throw invalid("原退回任务已变化，请核实 OA 回执，不能开放其他任务");
      }
      if (accepted) {
        if (!"REJECT".equals(batch.returnStep()) || batch.peopleResult() == null
            || batch.peopleResult().status() != OaWorkflowResult.Status.SUCCESS)
          throw invalid("退回两步尚未全部确认，不能开放编辑");
        requireApplicableReceipt(batch, scope, notifiedByOa);
        List<String> selected = new ArrayList<>();
        scope.path("moduleTypes").forEach(value -> selected.add(value.asText()));
        var additions = new HashSet<String>();
        scope.path("newMaterialTypes").forEach(value -> additions.add(value.asText()));
        selected.removeAll(additions);
        recipients.revisionScope(person.id(), selected);
        for (String type : selected)
          jdbc.update(
              """
UPDATE lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
SET m.oa_edit_allowed=1 WHERE p.task_id=? AND p.active_flag=1 AND m.module_type=? AND m.assignee_user_id=?
""",
              task.getId(),
              type,
              person.userId());
        lifecycle.financeReturned(
            task,
            submissions.selectById(person.latestSubmissionId()),
            batch.actorId(),
            currentReason(person, scope));
        galleryMaterials.open(task, person, selected, additions);
        audit.recordSystem(
            task,
            "MATERIAL_RETURN_CONFIRMED",
            "RETURN_PENDING",
            "OPEN",
            person.name() + "：" + currentReason(person, scope),
            batch.requestKey(),
            "I05-CONFIRMED:" + message);
      } else {
        var submission = submissions.selectById(person.latestSubmissionId());
        recipients.state(person.id(), person.latestSubmissionId(), "RETURN_PENDING",
            "APPROVED".equals(submission.getSubmissionStatus()) ? "DONE" : "SUBMITTED", null);
        recipients.refreshTask(task.getId());
        workflow.refreshFinance(task.getOaFlowId());
      }
    }
    batches.finishMessages(batch);
    if (accepted) {
      batches.completed(id);
      applyPendingNotifications(batch, !notifiedByOa);
    }
    return result(batches.find(id, false));
  }

  /** 与成功退回在同一事务内应用提前保存的通知；失败/未知回执不进入此处。 */
  private void applyPendingNotifications(OaTechnicalBatchRepository.Batch batch, boolean applyState) {
    for (long messageId : jdbc.queryForList("""
        SELECT id FROM lp_oa_integration_message WHERE technical_batch_id=? AND direction='INBOUND'
          AND interface_type='WORKFLOW_EVENT' AND status='WAITING_HANDLER' ORDER BY id
        """, Long.class, batch.id())) {
      var message = messages.findById(messageId);
      var event = OaWorkflowNotification.parse(codec.readQuotation(message.rawPayload()));
      var document = notifications.document(message.peer(), event.requestId());
      if (!event.technical() || document == null || document.id() != batch.formId())
        throw invalid("提前通知与本次退回流程不一致");
      var flow = notifications.lock(message.peer(), event.requestId());
      if (applyState && !"TECHNICAL".equals(flow.state())) {
        notifications.applied(flow, document, "TECHNICAL", event.reason(), null);
        notifications.associate(flow, message.id(), message.requestId().substring("NOTIFY:".length()));
        for (long flowId : jdbc.queryForList("SELECT id FROM lp_oa_technical_flow WHERE oa_form_id=?", Long.class, batch.formId()))
          workflow.invalidateFinance(flowId);
      }
      notifications.complete(message.id(), codec.write(OaWorkflowReply.success()));
    }
  }

  private boolean submitted(Recipient person) {
    if (!TechnicalDataSubmissionState.submittedTodo(person.todoStatus()) || person.latestSubmissionId() == null) return false;
    var submission = submissions.selectById(person.latestSubmissionId());
    return submission != null && TechnicalDataSubmissionState.acceptedByOa(submission.getSubmissionStatus());
  }

  private QuoteTechTask requireTask(long id, TechnicalDataActor actor, boolean lock) {
    var task = lock ? tasks.selectByIdForUpdate(id) : tasks.selectById(id);
    if (actor == null
        || !actor.canCoordinateTask(task)
        || !Integer.valueOf(1).equals(task.getActiveFlag())
        || task.getOaFlowId() == null) {
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "无权办理此补录任务");
    }
    return task;
  }

  private JsonNode payload(long message) {
    return codec.read(messages.findById(message).rawPayload()).path("payload");
  }

  private Result result(OaTechnicalBatchRepository.Batch batch) {
    List<TechnicalDataReturnAdditions.Added> added = new ArrayList<>();
    if (!Set.of("SUCCESS", "REJECTED", "NOT_SENT").contains(batch.status())) {
      for (long message : batches.messageIds(batch.id())) {
        var scope = payload(message);
        if (!TechnicalDataReturnAdditions.added(scope)) continue;
        var person = recipients.findByMessage(message);
        added.add(new TechnicalDataReturnAdditions.Added(person.taskId(), scope.path("itemId").asLong(),
            scope.path("productNo").asText(), scope.path("name").asText(), scope.path("model").asText(),
            person.name(), currentReason(person, scope),
            scope.path("anchorRecipientId").asLong(), person.modules()));
      }
    }
    return new Result(batch.id(), batch.requestKey(), batch.status(), batch.result(),
        batch.returnStep(), batch.returnAttempt(), "REJECT".equals(batch.returnStep())
            && Set.of("RETURN_FAILED", "REJECT_READY").contains(batch.status())
            && !(canRestart(batch) && returnScopeChanged(batch)), batch.actorId(), added);
  }

  private static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException(message);
  }

  private void validate(Request request) {
    if (request == null
        || request.requestKey() == null
        || !request.requestKey().matches("[A-Za-z0-9._:-]{1,128}")
        || request.targets() == null
        || request.targets().isEmpty() && request.addition() == null
        || request.targets().size() > 100) throw invalid("退回请求编号及产品不能为空");
    if (request.addition() != null) request.addition().validate(request.targets().size());
    var ids = new HashSet<Long>();
    for (var target : request.targets()) {
      if (target == null
          || target.taskId() <= 0
          || !ids.add(target.taskId())
          || target.expectedTaskVersion() < 0
          || target.modules() == null
          || target.modules().isEmpty()
          || target.modules().stream().anyMatch(Objects::isNull)
          || new HashSet<>(target.modules()).size() != target.modules().size()
          || !TechnicalDataModuleType.codes().containsAll(target.modules())
          || target.reason() == null
          || target.reason().isBlank()
          || target.reason().length() > 500) throw invalid("请核实退回产品、板块和原因");
    }
  }
}
