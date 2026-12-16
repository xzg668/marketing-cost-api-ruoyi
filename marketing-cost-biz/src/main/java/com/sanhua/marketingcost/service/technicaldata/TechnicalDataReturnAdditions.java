package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalBatchRepository.Batch;
import com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalReturnClient;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 报价员退回时，给本单原办理人追加尚未分派的产品。复用原流程和原 I05 批次。 */
@Service
public class TechnicalDataReturnAdditions {
  public record Selection(long recipientId, long submissionId, Map<Long, String> checkFingerprints, String reason) {
    @JsonAnySetter
    public void rejectUnknown(String name, JsonNode value) {
      throw new IllegalArgumentException("未定义的追加字段：" + name);
    }

    void validate(int returned) {
      if (recipientId <= 0 || submissionId <= 0 || checkFingerprints == null || checkFingerprints.isEmpty()
          || checkFingerprints.size() + returned > 100 || reason == null || reason.isBlank() || reason.length() > 500)
        throw new IllegalArgumentException("请核实原技术员、追加产品和退回原因，一次最多 100 个产品");
      checkFingerprints.forEach((itemId, fingerprint) -> {
        if (itemId == null || itemId <= 0 || fingerprint == null || !fingerprint.matches("[a-f0-9]{64}"))
          throw new IllegalArgumentException("请重新检查追加产品的资料缺口");
      });
    }
  }

  /** 重进弹窗时按原批次恢复范围，不能根据最新待分派列表猜测。 */
  public record Added(long taskId, long itemId, String productNo, String name, String model, String assigneeName, String reason,
                      long anchorRecipientId, List<String> modules) {}

  private final TechnicalDataTaskApplicationService taskService;
  private final TechnicalDataOaDispatchService dispatch;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final TechnicalDataOaContext context;
  private final TechnicalDataAuditLogService audit;
  private final QuoteTechModuleMapper modules;
  private final QuoteTechnicalDataRepository products;
  private final JdbcTemplate jdbc;

  public TechnicalDataReturnAdditions(TechnicalDataTaskApplicationService taskService,
      TechnicalDataOaDispatchService dispatch, TechnicalDataOaRecipientRepository recipients,
      TechnicalDataOaWorkflowRepository workflow, TechnicalDataOaContext context,
      TechnicalDataAuditLogService audit, QuoteTechModuleMapper modules, QuoteTechnicalDataRepository products,
      JdbcTemplate jdbc) {
    this.taskService = taskService;
    this.dispatch = dispatch;
    this.recipients = recipients;
    this.workflow = workflow;
    this.context = context;
    this.audit = audit;
    this.modules = modules;
    this.products = products;
    this.jdbc = jdbc;
  }

  static boolean added(JsonNode scope) {
    return scope.has("anchorRecipientId");
  }

  public List<OaTechnicalReturnClient.Target> prepare(Selection selection, QuoteTechTask anchor, Recipient owner,
      TechnicalDataOaContext.Document document, long formVersion, String batchId,
      String key, TechnicalDataActor actor) {
    if (!owner.active() || !"CONFIRMED".equals(owner.dispatchStatus()) || !"ASSIGN".equals(owner.action())
        || !Objects.equals(owner.latestSubmissionId(), selection.submissionId())
        || !context.technicianEmployeeNo(owner.userId()).equals(owner.externalUserId()))
      throw invalid("原技术员或提交版本已变化，请刷新后重试");
    var flow = workflow.lockFlow(anchor.getOaFlowId());
    if (flow == null || flow.oaFormId() != document.formId() || !anchor.getAccountingMonth().equals(flow.accountingMonth())
        || !document.requestId().equals(flow.externalFlowId()) || !document.requestId().equals(flow.documentId())
        || !document.peer().sourceSystem().equals(flow.sourceSystem())
        || !document.peer().environment().equals(flow.environment()))
      throw invalid("原技术员办理的 OA 流程或核算月份已变化，请核实原单");
    var selected = taskService.prepareReturnProducts(document.formId(), anchor.getAccountingMonth(), owner.userId(),
        key, selection.checkFingerprints(), actor);
    var commands = new ArrayList<OaTechnicalReturnClient.Target>();
    for (var task : selected) {
      int previous = Objects.requireNonNullElse(task.getOaAssignmentVersion(), 0);
      if (!Objects.equals(task.getOaFormId(), anchor.getOaFormId())
          || !Objects.equals(task.getBusinessUnitType(), anchor.getBusinessUnitType())
          || !Objects.equals(task.getAccountingMonth(), anchor.getAccountingMonth())
          || !Objects.equals(task.getAssigneeUserId(), owner.userId()) || !actor.canCoordinateTask(task)
          || task.getOaFlowId() != null && !task.getOaFlowId().equals(flow.id())
          || !recipients.current(task.getId()).isEmpty()
          || recipients.find(task.getId(), previous).stream().anyMatch(row -> !"REJECTED".equals(row.dispatchStatus())))
        throw invalid("只能追加本单、本月尚未分派的产品，请刷新后重试");
      var product = products.lockActiveProducts(task.getId()).getFirst();
      var types = new ArrayList<String>();
      for (var module : modules.selectByTaskId(task.getId())) {
        if (!Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
        if (module.getAssigneeUserId() != null || TechnicalDataSubmissionState.submitted(module.getModuleStatus()))
          throw invalid("追加产品已有办理人或已提交资料，请核实原任务");
        dispatch.claim(module);
        types.add(module.getModuleType());
      }
      if (types.isEmpty()) throw invalid("所选产品已无待补资料，请刷新后重试");
      types.sort(Comparator.comparingInt(TechnicalDataModuleType::orderOf));
      String productNo = TechnicalDataSubmissionRemark.productLabel(product);
      String reason = selection.reason().trim();
      long message = context.linkMessage(document, batchId, OaMessageCodec.InterfaceType.TECH_RETURN,
          "ADD:" + task.getId(), Map.ofEntries(
              Map.entry("taskId", task.getId()), Map.entry("formVersion", formVersion),
              Map.entry("anchorTaskId", anchor.getId()), Map.entry("anchorRecipientId", owner.id()),
              Map.entry("anchorSubmissionId", selection.submissionId()), Map.entry("itemId", task.getOaFormItemId()),
              Map.entry("productNo", productNo), Map.entry("moduleTypes", types), Map.entry("reason", reason),
              Map.entry("name", Objects.toString(product.getProductName(), "")),
              Map.entry("model", Objects.toString(product.getSourceModel(), ""))));
      recipients.insert(task.getId(), previous + 1, owner.userId(), owner.name(), owner.externalUserId(),
          "ASSIGN", types, message, "T-" + UUID.randomUUID());
      recipients.recordAddition(message, actor.userId(), reason);
      workflow.reserveDispatch(task, flow, previous + 1, message);
      audit.record(task, product, null, "RETURN_ADD_REQUESTED", "UNASSIGNED", "WAITING",
          owner.name() + "：" + reason, actor, key, "I05-ADD:" + message);
      commands.add(new OaTechnicalReturnClient.Target(productNo, types, owner.externalUserId(), owner.name(), reason, true));
    }
    return commands;
  }

  public Recipient requireWaiting(QuoteTechTask task, JsonNode scope, long message) {
    var person = recipients.findByMessage(message);
    var owner = recipients.findById(scope.path("anchorRecipientId").asLong());
    if (task == null || !Integer.valueOf(1).equals(task.getActiveFlag())
        || !Objects.equals(task.getOaFormItemId(), scope.path("itemId").asLong())
        || !Objects.equals(task.getOaDispatchMessageId(), message)
        || owner == null || !owner.active() || owner.taskId() != scope.path("anchorTaskId").asLong()
        || !Objects.equals(owner.latestSubmissionId(), scope.path("anchorSubmissionId").asLong())
        || person == null || person.active() || person.taskId() != task.getId() || person.userId() != owner.userId()
        || !Objects.equals(task.getAssigneeUserId(), owner.userId())
        || !Objects.equals(person.externalUserId(), owner.externalUserId())
        || !Objects.equals(task.getOaAssignmentVersion(), person.assignmentVersion())
        || !"WAITING".equals(person.todoStatus()) || !"QUEUED".equals(person.dispatchStatus())
        || person.latestSubmissionId() != null || !Objects.equals(person.returnMessageId(), message))
      throw invalid("追加产品或原技术员的办理状态已变化，请核实本次退回");
    return person;
  }

  boolean sameModules(QuoteTechTask task, JsonNode scope) {
    if (task == null) return false;
    var current = new HashSet<String>();
    for (var module : modules.selectByTaskId(task.getId())) {
      if (!Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
      if (module.getAssigneeUserId() != null || TechnicalDataSubmissionState.submitted(module.getModuleStatus())) return false;
      current.add(module.getModuleType());
    }
    var expected = new HashSet<String>();
    scope.path("moduleTypes").forEach(type -> expected.add(type.asText()));
    return !expected.isEmpty() && current.equals(expected);
  }

  void requireSameModules(QuoteTechTask task, JsonNode scope) {
    if (!sameModules(task, scope)) throw invalid("追加产品的补录范围已变化，请核实原退回，不能直接继续");
  }

  public void finish(Batch batch, QuoteTechTask task, JsonNode scope, long message, boolean accepted) {
    // 重查已拒绝批次时，不能撤掉后来一次办理。
    var person = recipients.findByMessage(message);
    if (!accepted && person != null && "REJECTED".equals(person.dispatchStatus())) return;
    person = requireWaiting(task, scope, message);
    if (accepted) {
      requireSameModules(task, scope);
      recipients.confirm(message, null, null, null, null);
      recipients.activate(task.getId(), person.assignmentVersion());
      recipients.refreshTask(task.getId());
      workflow.invalidateFinance(task.getOaFlowId());
    } else {
      recipients.unconfirmed(message, true, batch.result().message());
      workflow.dispatchUnconfirmed(task.getId(), true, batch.result().message());
    }
    audit.recordSystem(task, accepted ? "RETURN_ADD_CONFIRMED" : "RETURN_ADD_REJECTED",
        "WAITING", accepted ? "OPEN" : "UNASSIGNED", person.name() + "：" + person.returnReason(),
        batch.requestKey(), "I05-ADD-RESULT:" + message);
  }

  // 普通退回沿用已提交的接收记录，追加才新建接收记录。两者均由本次退回消息关联整批。
  public String pendingBatch(long formId) {
    var ids = jdbc.queryForList("""
        SELECT b.id FROM lp_oa_technical_batch b JOIN lp_oa_integration_message m ON m.technical_batch_id=b.id
        JOIN lp_quote_tech_oa_recipient r ON r.return_message_id=m.id
        WHERE b.oa_form_id=? AND b.operation='I05' AND m.interface_type='TECH_RETURN'
          AND b.status IN ('PREPARED','SENDING','REJECT_READY','RETURN_FAILED','UNKNOWN','OA_ACCEPTED')
          AND ((r.todo_status='RETURN_PENDING' AND r.active_flag=1)
            OR (r.todo_status='WAITING' AND r.dispatch_status='QUEUED' AND r.outbound_message_id=m.id))
        ORDER BY b.created_at DESC LIMIT 1
        """, String.class, formId);
    return ids.isEmpty() ? null : ids.getFirst();
  }

  private static IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException(message);
  }
}
