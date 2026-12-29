package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.oa.workflow.*;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 一张原 OA 单据的一次分派：本地准备、单次原生 I02、确认后开放填写。 */
@Service
public class TechnicalDataOaDispatchService {

  private final OaTechnicalBatchRepository batches;
  private final OaTechnicalBatchDelivery delivery;
  private final TechnicalDataOaContext context;
  private final OaTechnicalDispatchRequestBuilder builder;
  private final TechnicalDataAssigneeResolver assignees;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final QuoteTechTaskMapper tasks;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataSharedModules sharedModules;
  private final TechnicalDataPriceApplicationService prices;
  private final TransactionTemplate transaction;
  private final TechnicalDataTaskRepository products;

  public TechnicalDataOaDispatchService(
    OaTechnicalBatchRepository batches,
    OaTechnicalBatchDelivery delivery,
    TechnicalDataOaContext context,
    OaTechnicalDispatchRequestBuilder builder,
    TechnicalDataAssigneeResolver assignees,
    TechnicalDataOaRecipientRepository recipients,
    TechnicalDataOaWorkflowRepository workflow,
    QuoteTechTaskMapper tasks,
    QuoteTechModuleMapper modules,
    TechnicalDataSharedModules sharedModules,
    TechnicalDataPriceApplicationService prices,
    PlatformTransactionManager manager,
    TechnicalDataTaskRepository products
  ) {
    this.batches = batches;
    this.delivery = delivery;
    this.context = context;
    this.builder = builder;
    this.assignees = assignees;
    this.recipients = recipients;
    this.workflow = workflow;
    this.tasks = tasks;
    this.modules = modules;
    this.products = products;
    this.sharedModules = sharedModules;
    this.prices = prices;
    this.transaction = new TransactionTemplate(manager);
  }

  public record Receipt(String status, String errorCode, String message) {}

  public Receipt receipt(String requestId, TechnicalDataActor actor) {
    if (actor == null || actor.userId() == null || !actor.canPublish()) {
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "当前账号无权查看分派结果");
    }
    if (requestId == null || requestId.isBlank() || requestId.length() > 128) {
      throw new IllegalArgumentException("请提供原分派请求号");
    }
    var row = batches.dispatchReceipt(actor.userId(), requestId.trim());
    if (row == null || !actor.canAccessForm(row.formId()) || !actor.admin() &&
        (row.businessUnit() == null || !row.businessUnit().equals(BusinessUnitContext.getCurrentBusinessUnitType()))) {
      return new Receipt("NOT_FOUND", null, null);
    }
    // OA_ACCEPTED 之后仍须确认本地接收记录，不能凭 OA 的成功报文提前通知用户。
    return switch (row.status()) {
      case "SUCCESS" -> new Receipt("SUCCESS", null, null);
      case "REJECTED", "NOT_SENT" -> new Receipt(row.status(), row.result().errorCode(), row.result().message());
      case "UNKNOWN" -> new Receipt("UNKNOWN", null, null);
      default -> new Receipt("PENDING", null, null);
    };
  }

  public OaTechnicalBatchRepository.Batch replay(String key, String fingerprint, TechnicalDataActor actor) {
    context.lockActor(actor);
    var previous = batches.findRequest("I02", actor.userId(), key);
    if (previous != null && !previous.inputFingerprint().equals(fingerprint)) throw conflict(
      "同一分派编号不能更换产品或人员"
    );
    return previous;
  }

  public String prepare(
    List<QuoteTechTask> selected, long defaultUser, Map<String, Long> overrides,
    String key, String fingerprint, TechnicalDataActor actor
  ) {
    return prepare(selected, TechnicalDataDispatchPlan.individual(defaultUser, overrides), key, fingerprint, actor);
  }

  String prepare(
    List<QuoteTechTask> selected,
    TechnicalDataDispatchPlan plan,
    String key,
    String fingerprint,
    TechnicalDataActor actor
  ) {
    if (selected.isEmpty()) throw conflict("请选择待分派产品");
    long formId = selected.getFirst().getOaFormId();
    if (selected.stream().anyMatch(task -> task.getOaFormId() != formId)) throw conflict(
      "请按同一张 OA 单据分派产品"
    );
    var document = context.document(formId);
    String operator = context.operatorEmployeeNo(actor.userId());
    String url = context.workbenchUrl(formId);
    String batchId = UUID.randomUUID().toString();
    batches.insert(batchId, "I02", formId, actor.userId(), key, fingerprint);
    List<OaTechnicalDispatchRequest.Product> productCommands = new ArrayList<>();
    Map<String, Long> employeeOwners = new HashMap<>();
    for (var task : selected) {
      long defaultUser = plan.owner(task.getOaFormItemId());
      int previous = Objects.requireNonNullElse(task.getOaAssignmentVersion(), 0);
      var current = recipients.current(task.getId());
      var product = products.findProducts(task.getId()).getFirst();
      Long original = plan.redispatchRecipients().get(task.getOaFormItemId());
      boolean additional = original == null && !current.isEmpty();
      Map<Long, List<String>> groups;
      if (original != null) {
        if (!original.equals(TechnicalDataRedispatch.openRecipient(
            task, product, modules.selectByTaskId(task.getId()), current))) {
          throw conflict("原待办已提交或分工已变，请刷新后重新选择");
        }
        groups = Map.of(defaultUser, new ArrayList<>(current.getFirst().modules()));
      } else {
        groups = newAssignments(task, plan, current, previous);
      }
      List<OaTechnicalDispatchRequest.Assignment> assignments = new ArrayList<>();
      Long firstMessage = null;
      int version = previous + 1;
      for (var group : groups.entrySet()) {
        var user = assignees.resolve(group.getKey());
        String name =
          user.getNickName() == null || user.getNickName().isBlank()
            ? user.getUserName()
            : user.getNickName();
        String employee = context.technicianEmployeeNo(group.getKey());
        Long previousOwner = employeeOwners.putIfAbsent(employee, group.getKey());
        if (previousOwner != null && !previousOwner.equals(group.getKey())) {
          throw conflict("所选技术员对应同一 OA 工号，请核对人员目录");
        }
        group.getValue().sort(Comparator.comparingInt(TechnicalDataModuleType::orderOf));
        assignments.add(new OaTechnicalDispatchRequest.Assignment(employee, name, group.getValue()));
        // 当前办理人保留先前板块的归属，本轮仅处理新缺口；未选中的其他人保持原待办。
        List<String> owned = new ArrayList<>(group.getValue());
        if (additional) current.stream().filter(row -> row.userId() == group.getKey())
            .flatMap(row -> row.modules().stream()).filter(type -> !owned.contains(type)).forEach(owned::add);
        owned.sort(Comparator.comparingInt(TechnicalDataModuleType::orderOf));
        long message = context.linkMessage(
          document,
          batchId,
          OaMessageCodec.InterfaceType.TASK_DISPATCH,
          task.getId() + ":" + user.getUserId(),
          original == null ? Map.of("taskId", task.getId(), "assigneeUserId", user.getUserId())
              : Map.of("taskId", task.getId(), "assigneeUserId", user.getUserId(), "previousRecipientId", original)
        );
        recipients.insert(
          task.getId(),
          version,
          user.getUserId(),
          name,
          employee,
          "ASSIGN",
          owned,
          message,
          "T-" + UUID.randomUUID()
        );
        if (additional) recipients.prepareProcessingScope(message, group.getValue());
        if (firstMessage == null) firstMessage = message;
      }
      if (original == null) {
        workflow.bindDispatch(task, workflow.bindFlow(task, document.peer()), version, Objects.requireNonNull(firstMessage));
      } else {
        // 未核算产品可能已切换工作月份。交接只沿用原流程，不能另建月份流程或提前撤销确认。
        var flow = workflow.lockFlow(task.getOaFlowId());
        if (!document.matches(flow)) throw conflict("原任务的 OA 流程已变化，请核实原单");
        workflow.reserveDispatch(task, flow, version, Objects.requireNonNull(firstMessage));
      }
      // 无料号新品沿用任务保存的型号、规格，不将其伪装成料号。
      productCommands.add(
        new OaTechnicalDispatchRequest.Product(
          task.getOaFormItemId().toString(),
          product.getMaterialNo(),
          product.getSourceModel(),
          product.getSourceSpec(),
          assignments
        )
      );
    }
    var body = builder.build(
      new OaTechnicalDispatchRequest(document.requestId(), document.processCode(), null, productCommands),
      operator,
      recipients.successfulDispatchEmployeeNos(formId)
    );
    body.put("remark", dispatchRemark(body.path("remark").asText(), url, productCommands.size()));
    batches.prepared(batchId, body);
    return batchId;
  }

  private Map<Long, List<String>> newAssignments(QuoteTechTask task, TechnicalDataDispatchPlan plan,
      List<TechnicalDataOaRecipientRepository.Recipient> current, int previous) {
    long defaultUser = plan.owner(task.getOaFormItemId());
    boolean additional = !current.isEmpty();
    if (plan.byProduct() && (additional || !Objects.equals(task.getAssigneeUserId(), defaultUser))) {
      throw conflict("已有办理人的产品不能重新分工，请按原任务办理");
    }
    if (additional && current.stream().anyMatch(row ->
        !TechnicalDataSubmissionState.submittedTodo(row.todoStatus()))) throw conflict(
      "原技术员尚有未完成办理，不能追加分派；请先完成原任务"
    );
    if (!additional && recipients.find(task.getId(), previous).stream()
        .anyMatch(row -> !"REJECTED".equals(row.dispatchStatus()))) throw conflict(
      "上次分派尚未确认，请核实原请求"
    );
    Map<Long, List<String>> groups = new TreeMap<>();
    for (var module : modules.selectByTaskId(task.getId())) {
      if (!Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
      if (additional && (module.getAssigneeUserId() != null || module.getCurrentVersionId() != null
          || !"PENDING".equals(module.getModuleStatus()) || !"MISSING".equals(module.getSourceAvailability())
          || !Integer.valueOf(0).equals(module.getOaEditAllowed()))) continue;
      if (current.size() == 1 && !TechnicalDataSharedModules.isRequestedFeeModule(module)) {
        throw conflict("本产品已有办理人，请退回原技术员在原表单补齐，无需再次分派");
      }
      claim(module);
      groups.computeIfAbsent(plan.modules().getOrDefault(module.getModuleType(), defaultUser),
          ignored -> new ArrayList<>()).add(module.getModuleType());
    }
    if (groups.isEmpty()) throw conflict("产品没有待分派模块");
    return groups;
  }

  void claim(com.sanhua.marketingcost.entity.QuoteTechModule module) {
    if ("PRICE".equals(module.getModuleType())) prices.claimForDispatch(module.getProductId());
    else sharedModules.requireOwnership(module.getProductId(), module.getModuleType());
  }

  static String dispatchRemark(String description, String url, int productCount) {
    for (String detail : List.of(description, "技术补录：" + productCount + "个产品。")) {
      String html = OaTechnicalPeopleRequest.workbenchRemark(url, detail);
      if (html.codePointCount(0, html.length()) <= OaWorkflowClient.REMARK_MAX_LENGTH) return html;
    }
    String link = OaTechnicalPeopleRequest.workbenchLink(url);
    OaWorkflowClient.validateRemark(link);
    return link;
  }

  public List<Long> taskIds(String batchId) {
    return batches
      .messageIds(batchId)
      .stream()
      .map(recipients::findByMessage)
      .map(row -> row.taskId())
      .distinct()
      .sorted()
      .toList();
  }

  public OaTechnicalBatchRepository.Batch deliver(String batchId) {
    delivery.send(batchId);
    return transaction.execute(status -> applyResult(batchId));
  }

  public OaTechnicalBatchRepository.Batch confirmFromNotification(String batchId, String requestId) {
    return transaction.execute(status -> {
      var batch = batches.find(batchId, true);
      batches.confirmDispatchNotification(batch, requestId);
      return applyResult(batchId);
    });
  }

  private OaTechnicalBatchRepository.Batch applyResult(String batchId) {
      var batch = batches.find(batchId, true);
      if (batch.result() == null || "SUCCESS".equals(batch.status())) return batch;
      var rows = batches.messageIds(batchId).stream().map(recipients::findByMessage).toList();
      boolean accepted = "OA_ACCEPTED".equals(batch.status());
      for (var row : rows) {
        if (accepted) recipients.confirm(row.messageId(), null, null, null, null);
        else recipients.unconfirmed(
          row.messageId(),
          Set.of("REJECTED", "NOT_SENT").contains(batch.status()),
          batch.result().message()
        );
      }
      for (long taskId : rows
        .stream()
        .map(row -> row.taskId())
        .distinct()
        .sorted()
        .toList()) {
        var task = tasks.selectByIdForUpdate(taskId);
        if (!Integer.valueOf(1).equals(task.getActiveFlag())
            || rows.stream().noneMatch(row -> row.taskId()==taskId
                && Objects.equals(task.getOaAssignmentVersion(), row.assignmentVersion()))) continue;
        if (accepted) {
          workflow.bindExternalFlow(task, batch.request().path("requestId").asText());
          Long previousRecipient = task.getOaAssignmentVersion() > 1
              ? context.previousRecipient(task.getOaDispatchMessageId()) : null;
          recipients.activate(taskId, task.getOaAssignmentVersion(), previousRecipient);
          if (previousRecipient != null) workflow.invalidateFinance(task.getOaFlowId());
          recipients.refreshTask(taskId);
        } else if (
          "SYNC_PENDING".equals(task.getExternalTaskStatus()) || "UNKNOWN".equals(task.getExternalTaskStatus())
              && Set.of("REJECTED", "NOT_SENT").contains(batch.status())
        ) {
          if (workflow.dispatchUnconfirmed(
            taskId,
            Set.of("REJECTED", "NOT_SENT").contains(batch.status()),
            batch.result().message()
          )) recipients.refreshTask(taskId);
        }
      }
      batches.finishMessages(batch);
      if (accepted) batches.completed(batchId);
      return batches.find(batchId, false);
  }

  private IllegalStateException conflict(String message) {
    return new IllegalStateException(message);
  }
}
