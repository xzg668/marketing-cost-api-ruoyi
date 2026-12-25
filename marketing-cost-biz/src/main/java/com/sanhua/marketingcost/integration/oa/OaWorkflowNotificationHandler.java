package com.sanhua.marketingcost.integration.oa;

import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.QuoteTechSubmissionMapper;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.service.quotefinal.QuoteFinalSubmissionRepository;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActor;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaSubmissionLifecycle;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataReturnService;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 通知描述 OA 到达的办理节点；只有已有在审成本时，进入核算节点才同时退回该成本。 */
@Service
public class OaWorkflowNotificationHandler {
  public record Scope(List<Long> recipientIds, List<Long> submissionIds, Long resultId, boolean localReturn) {}
  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;
  private final QuoteTechTaskMapper tasks;
  private final QuoteTechSubmissionMapper submissions;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataOaSubmissionLifecycle lifecycle;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final QuoteFinalSubmissionRepository results;
  private final OaWorkflowNotificationRepository notifications;
  private final com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalBatchRepository batches;
  private final TechnicalDataReturnService returns;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaDispatchService dispatch;

  public OaWorkflowNotificationHandler(JdbcTemplate jdbc, OaMessageCodec codec, QuoteTechTaskMapper tasks,
      QuoteTechSubmissionMapper submissions, TechnicalDataOaRecipientRepository recipients,
      TechnicalDataOaSubmissionLifecycle lifecycle, TechnicalDataOaWorkflowRepository workflow,
      QuoteFinalSubmissionRepository results, OaWorkflowNotificationRepository notifications,
      com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalBatchRepository batches,
      TechnicalDataReturnService returns,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaDispatchService dispatch) {
    this.jdbc=jdbc; this.codec=codec; this.tasks=tasks; this.submissions=submissions;
    this.recipients=recipients; this.lifecycle=lifecycle; this.workflow=workflow;
    this.results=results; this.notifications=notifications; this.batches=batches;
    this.returns=returns;
    this.dispatch=dispatch;
  }

  public Scope scope(OaWorkflowNotification event, OaWorkflowNotificationRepository.Document document) {
    if ("COSTING".equals(event.eventType())) return costingScope(document);
    if (!event.technical()) {
      var result = results.current(document.id());
      if (result == null) throw conflict("RESULT_NOT_FOUND", "本单尚无成本提交记录，不能确认整单完成");
      return new Scope(List.of(), List.of(), result.id(), false);
    }
    // 本次新增行还没有提交版本。同一人原有的已提交产品不能按人员级通知整批退回。
    if (additionBatch(event, document) != null) return initialScope(event, document);
    List<Long> selected = new ArrayList<>();
    boolean localReturn = false;
    for (String employee : event.employeeNos()) {
      var ids = jdbc.queryForList("""
          SELECT r.id FROM lp_quote_tech_oa_recipient r JOIN lp_quote_tech_task t ON t.id=r.task_id
          WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1 AND r.external_user_id=? ORDER BY t.id,r.id
          """, Long.class, document.id(), employee);
      if (ids.isEmpty()) throw conflict("TECHNICIAN_NOT_FOUND", "技术员工号不属于本单的当前分派：" + employee);
      if ("TECHNICAL".equals(event.eventType())) {
        // 报价系统发起 I05 时已有精确产品/模块范围，后续人员级通知不得扩大该范围。
        var returned = ids.stream().filter(this::pendingLocalReturn).toList();
        if (!returned.isEmpty()) { ids = returned; localReturn = true; }
      }
      selected.addAll(ids);
    }
    List<Long> submitted = new ArrayList<>();
    for (long id : selected) {
      var person = recipients.findById(id);
      if (person.latestSubmissionId() != null) submitted.add(person.latestSubmissionId());
    }
    if (!submitted.isEmpty() && submitted.size() != selected.size()) {
      throw conflict("TECH_STAGE_AMBIGUOUS", "本单技术员的产品办理阶段不一致，不能将首次补录和已提交资料一起退回");
    }
    return new Scope(List.copyOf(selected), List.copyOf(submitted), null, localReturn);
  }

  private Scope costingScope(OaWorkflowNotificationRepository.Document document) {
    var result = results.current(document.id());
    var partial = results.partial(result);
    if (partial != null) result = partial;
    // 同一原流程可以多次补录、重提；去重绑定当前分派及提交版本，不把下一轮同意当成旧通知。
    var rows = jdbc.queryForList("""
        SELECT r.id,r.latest_submission_id FROM lp_quote_tech_oa_recipient r
        JOIN lp_quote_tech_task t ON t.id=r.task_id
        WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1 ORDER BY t.id,r.id
        """, document.id());
    var recipientIds = new ArrayList<Long>();
    var submissionIds = new ArrayList<Long>();
    for (var row : rows) {
      recipientIds.add(((Number) row.get("id")).longValue());
      if (row.get("latest_submission_id") instanceof Number id) submissionIds.add(id.longValue());
    }
    return new Scope(List.copyOf(recipientIds), List.copyOf(submissionIds), result == null ? null : result.id(), false);
  }

  /** I05 可能与之前的分派收到完全相同的通知，按本次退回的原产品识别负责人。 */
  OaWorkflowNotification resolveReturn(OaWorkflowNotification event, long formId) {
    var returning = currentReturnEmployees(formId);
    if (returning.isEmpty()) return null;
    if (!event.employeeNos().isEmpty() && !event.employeeNos().containsAll(returning)) {
      throw conflict("TECH_RETURN_SCOPE_MISMATCH", "通知未覆盖本次退回的全部技术员");
    }
    return new OaWorkflowNotification(event.requestId(), event.eventType(), returning, event.reason());
  }

  OaWorkflowNotification resolveTechnicians(OaWorkflowNotification event,
      OaWorkflowNotificationRepository.Document document) {
    if (!event.employeeNos().isEmpty()) return event;
    var people = jdbc.queryForList("""
        SELECT DISTINCT r.assignee_user_id,r.external_user_id,b.id AS batch_id
        FROM lp_quote_tech_oa_recipient r JOIN lp_quote_tech_task t ON t.id=r.task_id
        LEFT JOIN lp_oa_integration_message m ON m.id=r.outbound_message_id AND m.interface_type='TASK_DISPATCH'
        LEFT JOIN lp_oa_technical_batch b ON b.id=m.technical_batch_id AND b.oa_form_id=t.oa_form_id
          AND b.operation='I02' AND b.status='SUCCESS' AND r.dispatch_status='CONFIRMED'
        WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1
        """, document.id());
    if (people.isEmpty()) {
      // 只有节点、从未发起补录的单据只记入站消息，不创建待办或切换报价员权限。
      if (!notifications.hasDispatch(document.id())) return event;
      throw conflict("TECHNICIAN_NOT_FOUND", "本单没有已生效的技术员分派，请先完成分派");
    }
    var employees = new TreeSet<String>();
    for (var person : people) {
      if (!(person.get("external_user_id") instanceof String employee) || employee.isBlank()) {
        throw conflict("TECHNICIAN_NOT_FOUND", "本单已分派技术员缺少工号");
      }
      employees.add(employee);
    }
    if (people.stream().map(row -> row.get("assignee_user_id")).distinct().count() != employees.size()) {
      throw conflict("TECHNICIAN_AMBIGUOUS", "技术员账号与工号对应关系不唯一");
    }
    if (employees.size() > 1) {
      var ids = people.stream().map(row -> (String) row.get("batch_id")).distinct().toList();
      if (ids.size() != 1 || ids.getFirst() == null
          || !sameDispatch(ids.getFirst(), event.requestId(), employees)) {
        throw conflict("TECHNICIAN_AMBIGUOUS", "本单存在多位技术员，无法自动确定本次通知的办理人");
      }
    }
    return new OaWorkflowNotification(event.requestId(), event.eventType(), List.copyOf(employees), event.reason());
  }

  private List<String> currentReturnEmployees(long formId) {
    var rows = jdbc.queryForList("""
        SELECT DISTINCT b.id,r.external_user_id FROM lp_oa_technical_batch b
        JOIN lp_oa_integration_message m ON m.technical_batch_id=b.id AND m.interface_type='TECH_RETURN'
        JOIN lp_quote_tech_oa_recipient r ON r.return_message_id=m.id
        JOIN lp_quote_tech_task t ON t.id=r.task_id AND t.oa_form_id=b.oa_form_id AND t.active_flag=1
        WHERE b.oa_form_id=? AND b.operation='I05' AND b.return_step='REJECT'
          AND b.status IN ('SENDING','OA_ACCEPTED','UNKNOWN','RETURN_FAILED','SUCCESS')
          AND ((r.active_flag=1 AND r.todo_status IN ('RETURN_PENDING','OPEN')
            AND m.raw_payload->>'$.payload.submissionId'=CAST(r.latest_submission_id AS CHAR))
            OR (r.outbound_message_id=m.id AND r.latest_submission_id IS NULL
              AND r.todo_status IN ('WAITING','OPEN')))
        """, formId);
    if (rows.isEmpty()) return List.of();
    if (rows.stream().map(row -> row.get("id")).distinct().count() != 1) {
      throw conflict("TECH_RETURN_SCOPE_MISMATCH", "本单存在多批退回，请核对本次通知的办理范围");
    }
    return rows.stream().map(row -> (String) row.get("external_user_id")).sorted().toList();
  }

  /** 只有同一原流程的一次分派，且 OA 报文和本地接收人完全对应，才能省略多人名单。 */
  private boolean sameDispatch(String batchId, String requestId, Set<String> employees) {
    var batch = batches.find(batchId, false);
    if (batch == null || !"I02".equals(batch.operation())
        || !requestId.equals(batch.request().path("requestId").asText())) return false;
    var details = batch.request().at("/formData/dataDetails/0");
    if (!"jsy".equals(details.path("dataKey").asText())) return false;
    var sent = new TreeSet<String>();
    for (var option : details.path("dataOptions")) {
      if (!"resource".equals(option.path("type").asText())) return false;
      sent.add(option.path("optionId").asText());
    }
    return sent.equals(employees);
  }

  /** OA 的 jsy 覆盖整单，本次办理范围只取报价系统逐款保存的分派。 */
  Scope dispatchScope(OaWorkflowNotification event,
      OaWorkflowNotificationRepository.Document document) {
    if (!event.technical()) return null;
    var pending = jdbc.queryForList("""
        SELECT DISTINCT b.id FROM lp_oa_technical_batch b
        JOIN lp_oa_integration_message m ON m.technical_batch_id=b.id
        JOIN lp_quote_tech_oa_recipient r ON r.outbound_message_id=m.id
        JOIN lp_quote_tech_task t ON t.id=r.task_id
        WHERE b.oa_form_id=? AND b.operation='I02' AND b.status IN ('SENDING','UNKNOWN','OA_ACCEPTED')
          AND t.oa_form_id=b.oa_form_id AND t.active_flag=1 AND t.oa_assignment_version=r.assignment_version
          AND r.active_flag=0 AND r.todo_status='WAITING' AND r.action='ASSIGN'
        ORDER BY b.id
        """, String.class, document.id());
    if (pending.isEmpty()) {
      var ids = notifications.latestRedispatchRecipients(document.id());
      return ids.isEmpty() ? null : new Scope(ids, List.of(), null, false);
    }
    // 同时有多个请求在途，通知照常接收，各批等待自己的 HTTP 回执，不能替其中任何一批确认。
    if (pending.size() > 1) return new Scope(List.of(), List.of(), null, false);
    String batchId = pending.getFirst();
    // 与同步HTTP回执采用相同的批次→任务锁顺序；回执先完成时直接使用已激活分派。
    var batch = batches.find(batchId, true);
    var rows = batches.messageIds(batchId).stream().map(recipients::findByMessage).toList();
    for (var row : rows) {
      var task = tasks.selectByIdForUpdate(row.taskId());
      if (task.getOaFormId() != document.id() || !Objects.equals(task.getOaAssignmentVersion(), row.assignmentVersion())
          || !"ASSIGN".equals(row.action()) || row.latestSubmissionId() != null) {
        return new Scope(List.of(), List.of(), null, false);
      }
    }
    if (!"SUCCESS".equals(batch.status())) dispatch.confirmFromNotification(batchId, event.requestId());
    var ids = rows.stream().map(TechnicalDataOaRecipientRepository.Recipient::id).toList();
    return new Scope(ids, List.of(), null, false);
  }

  /** 首次通知去重绑定分派身份；后续资料提交不应把迟到重发解释成退回。 */
  public Scope initialScope(OaWorkflowNotification event, OaWorkflowNotificationRepository.Document document) {
    List<Long> ids = new ArrayList<>();
    for (String employee : event.employeeNos()) {
      ids.addAll(jdbc.queryForList("""
          SELECT r.id FROM lp_quote_tech_oa_recipient r JOIN lp_quote_tech_task t ON t.id=r.task_id
          WHERE t.oa_form_id=? AND t.active_flag=1 AND (r.active_flag=1 OR
            (r.todo_status='WAITING' AND r.dispatch_status='QUEUED' AND r.return_message_id=r.outbound_message_id))
            AND r.external_user_id=? ORDER BY t.id,r.id
          """, Long.class, document.id(), employee));
    }
    return new Scope(List.copyOf(ids), List.of(), null, false);
  }

  /** 把提前通知、成功后通知及重复通知绑定到同一批新增办理记录。 */
  private String additionBatch(OaWorkflowNotification event, OaWorkflowNotificationRepository.Document document) {
    if (!"TECHNICAL".equals(event.eventType())) return null;
    var rows = jdbc.queryForList("""
        SELECT DISTINCT b.id,r.external_user_id,b.status FROM lp_oa_technical_batch b
        JOIN lp_oa_integration_message m ON m.technical_batch_id=b.id AND m.direction='OUTBOUND'
        JOIN lp_quote_tech_oa_recipient r ON r.outbound_message_id=m.id AND r.return_message_id=m.id
        JOIN lp_quote_tech_task t ON t.id=r.task_id AND t.oa_form_id=b.oa_form_id AND t.active_flag=1
        WHERE b.oa_form_id=? AND b.operation='I05' AND r.latest_submission_id IS NULL AND
          ((r.todo_status='WAITING' AND r.dispatch_status='QUEUED' AND r.active_flag=0)
           OR (b.status='SUCCESS' AND r.todo_status='OPEN' AND r.active_flag=1))
        """, document.id());
    for (var row : rows) {
      if (!"SUCCESS".equals(row.get("status"))) {
        if (!event.employeeNos().contains(row.get("external_user_id")))
          throw conflict("TECH_RETURN_SCOPE_MISMATCH", "通知未覆盖本次追加产品的原技术员");
        return (String) row.get("id");
      }
    }
    return rows.stream().filter(row -> event.employeeNos().contains(row.get("external_user_id")))
        .map(row -> (String) row.get("id")).findFirst().orElse(null);
  }

  /** 同一原链接再次退回时，OA 可能重用上次完全相同的通知内容。本轮 I05 有独立的发出记录。 */
  boolean laterReturn(Scope scope, long previousNotificationId) {
    for (long id : scope.recipientIds()) {
      var person = recipients.findById(id);
      if (person.returnMessageId() != null && person.returnMessageId() > previousNotificationId
          && person.latestSubmissionId() != null && pendingLocalReturn(person)) return true;
    }
    return false;
  }

  private boolean pendingLocalReturn(long id) {
    return pendingLocalReturn(recipients.findById(id));
  }

  private boolean pendingLocalReturn(TechnicalDataOaRecipientRepository.Recipient person) {
    if (!Set.of("OPEN", "RETURN_PENDING").contains(person.todoStatus()) || person.returnMessageId() == null) return false;
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_oa_integration_message m JOIN lp_oa_technical_batch b ON b.id=m.technical_batch_id
          WHERE m.id=? AND b.operation='I05' AND JSON_UNQUOTE(JSON_EXTRACT(m.raw_payload,'$.payload.submissionId'))=?)
        """, Boolean.class, person.returnMessageId(), Objects.toString(person.latestSubmissionId(), "")));
  }

  public boolean apply(OaMessageRepository.Message message, OaWorkflowNotification event,
      OaWorkflowNotificationRepository.Document document, OaWorkflowNotificationRepository.Flow flow, Scope scope,
      boolean dispatchNotice) {
    if ("COSTING".equals(event.eventType()) && flow.appliedVersion() == 0 && scope.resultId() == null
        && scope.recipientIds().isEmpty() && notifications.noPreviousHandling(document.id())) {
      notifications.initialCosting(flow, document, event.reason());
      // 初次到达待核算，不创建人员待办或退回轮次。接收服务照常保存消息及幂等回执。
      return false;
    }
    String state = switch (event.eventType()) {
      case "TECHNICAL" -> {
        boolean entered = dispatchNotice ? enterTechnical(flow, scope, true) : technical(message, event, document, flow, scope);
        yield entered ? "TECHNICAL" : null;
      }
      case "COSTING" -> costing(message, event, document, flow, scope);
      case "COMPLETED" -> result(message, event, document, flow, scope) ? "COMPLETED" : null;
      default -> throw new IllegalStateException("通知类型未校验");
    };
    if (state == null) return false;
    OaWorkflowNotificationRepository.Quoter quoter = null;
    if (Set.of("COSTING", "RECOSTING").contains(state)) {
      quoter = notifications.quoter(document.id(), scope.resultId() == null ? null : results.find(scope.resultId()).operatorId());
    }
    notifications.applied(flow, document, state, event.reason(), quoter);
    for (long id : jdbc.queryForList("SELECT id FROM lp_oa_technical_flow WHERE oa_form_id=?", Long.class, document.id())) {
      if (quoter != null) {
        workflow.refreshFinance(id);
      } else workflow.invalidateFinance(id);
    }
    if ("COMPLETED".equals(state)) close(document.id(), message);
    return true;
  }

  private String costing(OaMessageRepository.Message message, OaWorkflowNotification event,
      OaWorkflowNotificationRepository.Document document, OaWorkflowNotificationRepository.Flow flow, Scope scope) {
    // OA 只通知办理节点。每个产品的核算状态由实际核算维护。
    var previous = scope.resultId() == null ? null : results.find(scope.resultId());
    // COSTING 是节点，不是审批动作；未提交过成本（含明确发送失败）也可以进入待核算。
    // 此处不审批技术资料，资料是否齐全仍由既有核算检查判断。
    if (previous == null || Set.of("NOT_SENT", "REJECTED").contains(previous.status())) return "COSTING";
    // 整单尚未报批，下一位仍是核算节点。reason 是可选备注，不能用来判定退回或推断未知回执成功。
    if ("PARTIAL".equals(previous.status()) || (Set.of("PENDING", "UNKNOWN").contains(previous.status())
        && results.hasRemainingProducts(previous))) return null;
    if ("RETURNED".equals(previous.status())) {
      // 已退回后又经历技术补录，只恢复核算节点，保留原成本退回原因、序号和冻结快照。
      return "RECOSTING".equals(flow.state()) ? null : "RECOSTING";
    }
    result(message, event, document, flow, scope);
    return "RECOSTING";
  }

  private boolean technical(OaMessageRepository.Message message, OaWorkflowNotification event,
      OaWorkflowNotificationRepository.Document document, OaWorkflowNotificationRepository.Flow flow, Scope scope) {
    if (scope.submissionIds().isEmpty()) {
      String addition = additionBatch(event, document);
      if (addition == null) return enterTechnical(flow, scope, false);
      // 只同步流程节点。具体哪些产品开放由 I05 两步成功回执决定。
      if ("SUCCESS".equals(batches.find(addition, true).status())) return !"TECHNICAL".equals(flow.state());
      return returns.confirmFromNotification(addition, event, message.id());
    }
    if (!scope.localReturn() && deferUntilSubmissionReceipt(message, scope)) return false;
    boolean changed = false;
    boolean waitingForReturnReceipt = false;
    var operator = new TechnicalDataActor(0L, "OA状态通知", Set.of());
    for (long recipientId : scope.recipientIds()) {
      var person = recipients.findById(recipientId);
      var task = tasks.selectByIdForUpdate(person.taskId());
      var submission = submissions.selectById(person.latestSubmissionId());
      lifecycle.requireCurrent(task, submission);
      requireVersion(submission.getId(), document.sourceVersion(), "lp_quote_tech_submission");
      if ("OPEN".equals(person.todoStatus()) && ("RETURNED".equals(submission.getSubmissionStatus()) || pendingLocalReturn(person))) continue;
      if (pendingLocalReturn(person)) {
        var batchId = jdbc.queryForObject("SELECT technical_batch_id FROM lp_oa_integration_message WHERE id=?",
            String.class, person.returnMessageId());
        if (returns.confirmFromNotification(batchId, event, message.id())) changed = true;
        else waitingForReturnReceipt = true;
        continue;
      }
      if ("APPROVED".equals(submission.getSubmissionStatus()) && "DONE".equals(person.todoStatus())) {
        recipients.revisionScope(person.id(), person.modules());
        recipients.requestReturn(person.id(), submission.getId(), message.id(), 0, event.reason());
        lifecycle.financeReturned(task, submission, 0, event.reason());
      } else {
        requireSent(submission.getSubmissionStatus());
        lifecycle.confirmFromNotification(task, submission);
        lifecycle.returned(task, submissions.selectById(submission.getId()), message.id(), operator, event.reason());
      }
      setEditable(person.taskId(), person.userId(), true);
      long sequence = flow.appliedVersion() + 1;
      recipients.sequence(person.id(), sequence);
      workflow.acceptSequence(task.getId(), sequence, message.requestId());
      confirmOutbound(submission.getOutboundMessageId(), message.id());
      changed = true;
    }
    if (waitingForReturnReceipt) return false;
    // I05 已恢复精确范围时，通知只同步流程状态，不能再恢复整个人员的板块。
    return changed || scope.localReturn() && !"TECHNICAL".equals(flow.state());
  }

  /** 节点通知不是 I03 提交回执；先保存通知，实际提交成功后才应用退回。 */
  private boolean deferUntilSubmissionReceipt(OaMessageRepository.Message message, Scope scope) {
    for (long submissionId : scope.submissionIds()) {
      var ids = jdbc.queryForList("""
          SELECT b.id FROM lp_quote_tech_submission s
          JOIN lp_oa_integration_message m ON m.id=s.outbound_message_id
          JOIN lp_oa_technical_batch b ON b.id=m.technical_batch_id
          WHERE s.id=? AND b.operation='I03'
          """, String.class, submissionId);
      for (String id : ids) {
        var batch = batches.find(id, true);
        if ("SUCCESS".equals(batch.status())) continue;
        boolean failed = Set.of("REJECTED", "NOT_SENT").contains(batch.status());
        jdbc.update("""
            UPDATE lp_oa_integration_message SET technical_batch_id=?,status=?,error_stage='DELIVERY',
              error_code=?,error_message=? WHERE id=? AND direction='INBOUND'
            """, id, failed ? "REJECTED" : "WAITING_HANDLER",
            failed ? "OA_SUBMISSION_FAILED" : "OA_SUBMISSION_PENDING",
            failed ? "提交未成功，节点通知不作为退回依据" : "通知已接收，等待提交接口实际回执", message.id());
        return true;
      }
    }
    return false;
  }

  private boolean enterTechnical(OaWorkflowNotificationRepository.Flow flow, Scope scope, boolean dispatchNotice) {
    boolean changed = false;
    for (long recipientId : scope.recipientIds()) {
      var person = recipients.findById(recipientId);
      // 同一批先后收到无名单、部分名单或整单名单，仍是一次进入技术节点。
      if (dispatchNotice && person.callbackSequence() > 0) continue;
      if (!"CONFIRMED".equals(person.dispatchStatus())) {
        throw conflict("TECH_DISPATCH_NOT_CONFIRMED", "技术员分派尚未确认，请先完成分派");
      }
      if (!"OPEN".equals(person.todoStatus()) || person.latestSubmissionId() != null) {
        throw conflict("TECH_ASSIGNMENT_STATE_CONFLICT", "技术员当前不是首次补录待办，不能按首次进入处理");
      }
      tasks.selectByIdForUpdate(person.taskId());
      setEditable(person.taskId(), person.userId(), true);
      recipients.sequence(person.id(), flow.appliedVersion() + 1);
      changed = true;
    }
    return changed;
  }

  private void setEditable(long taskId, long userId, boolean allowed) {
    jdbc.update("""
        UPDATE lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
        SET m.oa_edit_allowed=? WHERE p.task_id=? AND p.active_flag=1 AND m.assignee_user_id=?
        """, allowed ? 1 : 0, taskId, userId);
  }
  private void requireSent(String status) {
    if (!Set.of("SENT", "SENDING", "UNKNOWN").contains(status)) {
      throw conflict("TECH_SUBMISSION_STATE_CONFLICT", "技术资料当前不是已发送状态，不能使用此通知改变草稿或旧提交记录");
    }
  }
  private boolean result(OaMessageRepository.Message message, OaWorkflowNotification event,
      OaWorkflowNotificationRepository.Document document, OaWorkflowNotificationRepository.Flow flow, Scope scope) {
    var result = results.lock(scope.resultId());
    if (!Objects.equals(result.documentId(), event.requestId()) || (!result.peer().sourceSystem().equals(message.peer().sourceSystem()) || !result.peer().environment().equals(message.peer().environment()))) {
      throw conflict("RESULT_SCOPE_MISMATCH", "成本提交与通知的原 OA 流程或来源不一致");
    }
    requireVersion(result.id(), document.sourceVersion(), "lp_quote_final_submission");
    if (result.messageId() == null || !codec.read(result.snapshotJson()).isArray()
        || codec.read(result.snapshotJson()).isEmpty()) throw conflict("RESULT_NOT_SUBMITTED", "本单尚无已冻结并发送的成本提交");
    if ("COMPLETED".equals(event.eventType()) && results.hasRemainingProducts(result)) {
      throw conflict("RESULT_NOT_SUBMITTED", "仍有产品未提交成本，不能确认整单完成");
    }
    if (!Set.of("PENDING", "UNKNOWN", "SUBMITTED").contains(result.status())) {
      throw conflict("RESULT_STATE_CONFLICT", "本轮成本提交已经退回或结束，须重新提交后再审批");
    }
    if ("COSTING".equals(event.eventType())) results.returned(result.id(), flow.appliedVersion()+1, event.reason());
    else results.state(result.id(), "COMPLETED", null);
    confirmOutbound(result.messageId(), message.id());
    return true;
  }
  private void close(long formId, OaMessageRepository.Message message) {
    jdbc.update("""
        UPDATE lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
          JOIN lp_quote_tech_task t ON t.id=p.task_id SET m.oa_edit_allowed=0 WHERE t.oa_form_id=?
        """, formId);
    jdbc.update("""
        UPDATE lp_oa_integration_message m SET m.status='REJECTED',m.error_code='FLOW_CLOSED',
          m.error_message='OA流程已结束，停止旧办理'
        WHERE m.direction='OUTBOUND' AND m.source_system=? AND m.environment=?
          AND m.status IN ('RECEIVED','PROCESSING','WAITING_HANDLER','FAILED')
          AND (JSON_UNQUOTE(JSON_EXTRACT(m.raw_payload,'$.payload.documentId'))=?
            OR m.technical_batch_id IN (SELECT id FROM lp_oa_technical_batch WHERE oa_form_id=?))
        """, message.peer().sourceSystem(), message.peer().environment(),
        codec.read(message.rawPayload()).path("requestId").asText(), formId);
  }
  private void requireVersion(long id, long expected, String table) {
    Long version=jdbc.queryForObject("SELECT source_form_version FROM "+table+" WHERE id=?",Long.class,id);
    if (version == null || version != expected) throw conflict("SUBMISSION_FORM_VERSION_MISMATCH", "提交采用的需求版本与本单不一致");
  }
  private void confirmOutbound(Long id, long notificationId) {
    if (id == null) return;
    jdbc.update("""
        UPDATE lp_oa_integration_message SET status='PROCESSED',processed_at=NOW(3),
          error_code=NULL,error_message=NULL,result_json=? WHERE id=? AND direction='OUTBOUND' AND status<>'PROCESSED'
        """, codec.write(java.util.Map.of("confirmedByNotificationId", notificationId)), id);
  }
  private static OaIntegrationException conflict(String code, String message) {
    return OaIntegrationException.conflict(code,message);
  }
}
