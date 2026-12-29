package com.sanhua.marketingcost.integration.technicaldata;

import com.sanhua.marketingcost.integration.oa.OaIntegrationException;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 一人一条办理分支。分工调整只替换受影响分支，保留其他人的审批和版本。 */
@Repository
public class TechnicalDataOaRecipientRepository {
  public record Recipient(long id, long taskId, int assignmentVersion, long userId, String name,
      String externalUserId, String action, List<String> modules, long messageId,
      String externalTaskId, String dispatchStatus, String todoStatus, String lastError,
      String departmentName, String leaderExternalId, String leaderName,
      Long latestSubmissionId, int submissionRound, long callbackSequence, String returnReason, boolean active, Long returnMessageId, Long returnRequestedBy,
      String integrationTaskId, List<String> revisionModules) {
    public List<String> processingModules() { return revisionModules == null ? modules : revisionModules; }
  }

  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;

  public TechnicalDataOaRecipientRepository(JdbcTemplate jdbc, OaMessageCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  /** OA 的 jsy 是整单字段。保留历次发起成功时的工号，不随本地待办的办理进度变化。 */
  public List<String> successfulDispatchEmployeeNos(long formId) {
    return jdbc.queryForList("""
        SELECT r.external_user_id FROM lp_oa_technical_batch b
        JOIN lp_oa_integration_message m ON m.technical_batch_id=b.id AND m.interface_type='TASK_DISPATCH'
        JOIN lp_quote_tech_oa_recipient r ON r.outbound_message_id=m.id
        WHERE b.oa_form_id=? AND b.operation='I02' AND b.status='SUCCESS'
        """, String.class, formId);
  }

  public void insert(long taskId, int version, long userId, String name, String externalUserId,
      String action, List<String> modules, long messageId, String integrationTaskId) {
    jdbc.update("""
        INSERT INTO lp_quote_tech_oa_recipient(task_id,assignment_version,assignee_user_id,assignee_name,
          external_user_id,action,module_types_json,outbound_message_id,integration_task_id)
        VALUES(?,?,?,?,?,?,?,?,?)
        """, taskId, version, userId, name, externalUserId, action, codec.write(modules), messageId, integrationTaskId);
  }

  public List<Recipient> find(long taskId, int version) {
    return jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE task_id=? AND assignment_version=? ORDER BY assignee_user_id",
        this::recipient, taskId, version);
  }

  public List<Recipient> current(long taskId) {
    return jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE task_id=? AND active_flag=1 ORDER BY assignee_user_id",
        this::recipient, taskId);
  }

  /** 按工作台当前页一次读出有效分工，保留多人分工以便与整款办理区分。 */
  public Map<Long, List<Recipient>> currentByTask(List<Long> taskIds) {
    if (taskIds.isEmpty()) return Map.of();
    var placeholders = String.join(",", java.util.Collections.nCopies(taskIds.size(), "?"));
    return jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE active_flag=1 AND task_id IN (" + placeholders + ")",
        this::recipient, taskIds.toArray()).stream().collect(java.util.stream.Collectors.groupingBy(Recipient::taskId));
  }

  public List<Long> assignedTaskIds(long formId, Long userId) {
    if (userId == null) return List.of();
    return jdbc.queryForList("""
        SELECT DISTINCT t.id FROM lp_quote_tech_task t JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id
        WHERE t.oa_form_id=? AND t.active_flag=1 AND r.active_flag=1 AND r.assignee_user_id=? AND NOT (%s)
        ORDER BY t.id
        """.formatted(com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL),
        Long.class, formId, userId);
  }

  /** 制造件带出的缺价属于同一人的当前办理内容；原送审记录和 OA 消息均不改写。 */
  public void manufacturingPriceScope(long taskId, long userId, boolean required) {
    var rows = jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE task_id=? AND assignee_user_id=? AND active_flag=1 FOR UPDATE",
        this::recipient, taskId, userId);
    if (rows.size() != 1 || !"OPEN".equals(rows.getFirst().todoStatus())
        || rows.getFirst().processingModules().stream().noneMatch(java.util.Set.of("DRAWING_BOM", "MANUFACTURING", "PACKAGE", "SOLDER", "PRICE")::contains)) throw conflict("本人补录待办已变化，请刷新后重试");
    var person = rows.getFirst();
    var scope = new ArrayList<>(person.modules());
    var revision = person.revisionModules() == null ? null : new ArrayList<>(person.revisionModules());
    if (required) {
      if (!scope.contains("PRICE")) scope.add("PRICE");
      if (revision != null && !revision.contains("PRICE")) revision.add("PRICE");
    } else {
      scope.remove("PRICE");
      if (revision != null) revision.remove("PRICE");
    }
    if (scope.equals(person.modules()) && java.util.Objects.equals(revision, person.revisionModules())) return;
    jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET module_types_json=?,revision_module_types_json=?,
          row_version=row_version+1,updated_at=NOW(3) WHERE id=? AND active_flag=1 AND todo_status='OPEN'
        """, codec.write(scope), revision == null ? null : codec.write(revision), person.id());
  }

  /** A source resolved during this open round can add manufacturing to the original person's todo. */
  public void discoveredManufacturingScope(long taskId, long userId) {
    extendOpenScope(taskId, userId, List.of("MANUFACTURING"));
  }

  public void extendOpenScope(long taskId, long userId, List<String> additions) {
    var person = lockOpenDraft(taskId, userId);
    var scope = new ArrayList<>(person.modules());
    for (String type : additions) if (!scope.contains(type)) scope.add(type);
    updateOpenScope(person, scope);
  }

  /** 与价格范围同步一样，只更新本地未提交的办理范围，保留原始 OA 消息。 */
  public void removeDraftModule(long taskId, long userId, String moduleType) {
    var person = lockOpenDraft(taskId, userId);
    updateOpenScope(person, person.modules().stream().filter(type -> !moduleType.equals(type)).toList());
  }

  private Recipient lockOpenDraft(long taskId, long userId) {
    var rows = jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE task_id=? AND assignee_user_id=? AND active_flag=1 FOR UPDATE",
        this::recipient, taskId, userId);
    if (rows.size() != 1 || !"OPEN".equals(rows.getFirst().todoStatus())
        || rows.getFirst().latestSubmissionId() != null || rows.getFirst().revisionModules() != null)
      throw conflict("本人补录待办已提交或变化，不能调整补录资料");
    return rows.getFirst();
  }

  private void updateOpenScope(Recipient person, List<String> scope) {
    if (scope.equals(person.modules())) return;
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET module_types_json=?,row_version=row_version+1,updated_at=NOW(3)
        WHERE id=? AND active_flag=1 AND todo_status='OPEN' AND latest_submission_id IS NULL
        """, codec.write(scope), person.id()) != 1) throw conflict("本人补录待办已变化，请刷新后重试");
  }

  public Recipient findById(long id) {
    return first(jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE id=?", this::recipient, id));
  }

  public Recipient findByMessage(long messageId) {
    return first(jdbc.query("SELECT * FROM lp_quote_tech_oa_recipient WHERE outbound_message_id=?", this::recipient, messageId));
  }

  public void confirm(long messageId, String externalTaskId, String department, String leaderId, String leaderName) {
    jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET external_task_id=?,department_name=?,leader_external_id=?,leader_name=?,
          dispatch_status='CONFIRMED',last_error=NULL,row_version=row_version+1,updated_at=NOW(3)
        WHERE outbound_message_id=? AND dispatch_status IN ('QUEUED','UNKNOWN')
        """, externalTaskId, department, leaderId, leaderName, messageId);
  }

  public void unconfirmed(long messageId, boolean rejected, String error) {
    jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET dispatch_status=?,last_error=?,row_version=row_version+1,updated_at=NOW(3)
        WHERE outbound_message_id=? AND dispatch_status IN ('QUEUED','UNKNOWN')
        """, rejected ? "REJECTED" : "UNKNOWN", error, messageId);
  }

  public void assignModules(long taskId, Map<Long, List<String>> groups, Map<Long, String> names) {
    for (var group : groups.entrySet()) {
      for (String type : group.getValue()) assignModule(taskId, type, group.getKey(), names.get(group.getKey()));
    }
  }

  public void prepareProcessingScope(long messageId, List<String> modules) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET revision_module_types_json=?
        WHERE outbound_message_id=? AND active_flag=0 AND todo_status='WAITING' AND action='ASSIGN'
        """, codec.write(modules), messageId) != 1) throw conflict("追加分派的办理范围已变化");
  }

  public void activate(long taskId, int version) {
    activate(taskId, version, null);
  }

  public void activate(long taskId, int version, Long previousRecipientId) {
    var batch = find(taskId, version);
    if (batch.isEmpty() || batch.stream().anyMatch(row -> !"CONFIRMED".equals(row.dispatchStatus()))) {
      throw conflict("各人待办尚未全部确认");
    }
    if (batch.stream().allMatch(row -> !"WAITING".equals(row.todoStatus()))) return;
    if (previousRecipientId != null) {
      if (batch.size() != 1) throw conflict("整款交接只能指定一位技术员");
      handOver(batch.getFirst(), previousRecipientId);
    }
    for (var next : batch) {
      jdbc.update("""
          UPDATE lp_quote_tech_oa_recipient SET active_flag=0,todo_status='SUPERSEDED',row_version=row_version+1,updated_at=NOW(3)
          WHERE task_id=? AND assignee_user_id=? AND active_flag=1 AND id<>?
          """, taskId, next.userId(), next.id());
      jdbc.update("""
          UPDATE lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
          SET m.assignee_user_id=NULL,m.assignee_name=NULL,m.row_version=m.row_version+1,m.updated_at=NOW(3)
          WHERE p.task_id=? AND p.active_flag=1 AND m.assignee_user_id=?
          """, taskId, next.userId());
    }
    for (var next : batch) {
      boolean assign = "ASSIGN".equals(next.action());
      if (assign) for (String type : next.modules()) assignModule(taskId, type, next.userId(), next.name());
      jdbc.update("UPDATE lp_quote_tech_oa_recipient SET active_flag=?,todo_status=?,row_version=row_version+1,updated_at=NOW(3) WHERE id=?",
          assign ? 1 : 0, assign ? "OPEN" : "CANCELLED", next.id());
    }
    if (current(taskId).isEmpty()) {
      jdbc.update("UPDATE lp_quote_tech_product SET active_flag=0,active_lock_key=NULL,row_version=row_version+1,updated_at=NOW(3) WHERE task_id=? AND active_flag=1", taskId);
      jdbc.update("UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL,task_status='CANCELLED',external_task_status='CANCELLED',task_version=task_version+1,updated_at=NOW(3) WHERE id=?", taskId);
    } else {
      jdbc.update("""
          UPDATE lp_quote_tech_task SET external_task_id=NULL,external_task_status='PUBLISHED',external_last_error=NULL,
            external_last_sync_at=NOW(3),task_version=task_version+1,updated_at=NOW(3) WHERE id=?
          """, taskId);
    }
  }

  /** OA 确认后才在同一事务内关闭旧待办、交接负责人。原产品、草稿、附件和修改人不动。 */
  private void handOver(Recipient next, long previousId) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient
        SET active_flag=0,todo_status='SUPERSEDED',row_version=row_version+1,updated_at=NOW(3)
        WHERE id=? AND task_id=? AND active_flag=1 AND todo_status='OPEN' AND latest_submission_id IS NULL
        """, previousId, next.taskId()) != 1) throw conflict("原技术员待办已变化，不能交接");
    jdbc.update("""
        UPDATE lp_quote_tech_task SET assignee_user_id=?,assignee_name=? WHERE id=?
        """, next.userId(), next.name(), next.taskId());
  }

  public void prepared(long id, long submissionId, int round) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET todo_status='PREPARED',latest_submission_id=?,submission_round=?,
          row_version=row_version+1,updated_at=NOW(3) WHERE id=? AND active_flag=1 AND todo_status='OPEN'
        """, submissionId, round, id) != 1) throw conflict("本人待办已变化，不能重复提交");
  }

  public void state(long id, long submissionId, String expected, String target, String reason) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET todo_status=?,return_reason=?,row_version=row_version+1,updated_at=NOW(3)
        WHERE id=? AND active_flag=1 AND latest_submission_id=? AND todo_status=?
        """, target, reason, id, submissionId, expected) != 1) throw conflict("本人办理状态已变化");
  }

  public void requestReturn(long id, long submissionId, long messageId, long userId, String reason) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET todo_status='RETURN_PENDING',return_message_id=?,return_requested_by=?,
          return_reason=?,row_version=row_version+1,updated_at=NOW(3)
        WHERE id=? AND active_flag=1 AND latest_submission_id=? AND todo_status IN ('SUBMITTED','DONE')
        """, messageId, userId, reason, id, submissionId) != 1) throw conflict("所选人员的提交版本已变化");
  }

  /** 新产品尚无提交记录，不能套用已提交产品的 RETURN_PENDING 状态。 */
  public void recordAddition(long messageId, long actorId, String reason) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET return_message_id=outbound_message_id,
          return_requested_by=?,return_reason=?,row_version=row_version+1,updated_at=NOW(3)
        WHERE outbound_message_id=? AND active_flag=0 AND todo_status='WAITING'
          AND dispatch_status='QUEUED' AND latest_submission_id IS NULL
        """, actorId, reason, messageId) != 1) throw conflict("追加补录产品的办理人已变化");
  }

  public void revisionScope(long id, List<String> modules) {
    if (modules == null || modules.isEmpty()) throw conflict("退回板块不能为空");
    jdbc.update("UPDATE lp_quote_tech_oa_recipient SET revision_module_types_json=? WHERE id=? AND active_flag=1",
        codec.write(modules), id);
  }

  public void extendReturnedScope(Recipient person, List<String> returned, List<String> additions) {
    var assigned = new java.util.LinkedHashSet<>(person.modules());
    var revision = new java.util.LinkedHashSet<>(returned);
    assigned.addAll(additions);
    revision.addAll(additions);
    if (jdbc.update("""
        UPDATE lp_quote_tech_oa_recipient SET module_types_json=?,revision_module_types_json=?,
          row_version=row_version+1,updated_at=NOW(3)
        WHERE id=? AND active_flag=1 AND todo_status='OPEN' AND latest_submission_id=?
        """, codec.write(assigned),codec.write(revision),person.id(),person.latestSubmissionId()) != 1)
      throw conflict("退回的人员待办已变化");
  }

  public void returnedTodo(long id, String externalTaskId) {
    jdbc.update("UPDATE lp_quote_tech_oa_recipient SET external_task_id=?,updated_at=NOW(3) WHERE id=? AND active_flag=1",
        externalTaskId, id);
  }

  public void sequence(long id, long sequence) {
    if (jdbc.update("UPDATE lp_quote_tech_oa_recipient SET callback_sequence=?,updated_at=NOW(3) WHERE id=? AND callback_sequence<?",
        sequence, id, sequence) != 1) throw conflict("审批事件顺序已过期");
  }

  /** 产品状态仅作汇总，不控制各人编辑权限。 */
  public void refreshTask(long taskId) {
    var current = current(taskId);
    boolean additional = Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
          WHERE p.task_id=? AND p.active_flag=1 AND m.required_flag=1 AND m.assignee_user_id IS NULL
            AND m.current_version_id IS NULL AND m.module_status='PENDING' AND m.oa_edit_allowed=0)
        """, Boolean.class, taskId));
    boolean open = current.stream().anyMatch(row -> "OPEN".equals(row.todoStatus()));
    boolean prepared = current.stream().anyMatch(row -> "PREPARED".equals(row.todoStatus()));
    boolean returned = current.stream().anyMatch(row -> "OPEN".equals(row.todoStatus())
        && row.returnReason() != null && row.latestSubmissionId() != null);
    boolean returning = current.stream().anyMatch(row -> "RETURN_PENDING".equals(row.todoStatus()));
    String status = returning ? "RETURN_PENDING" : returned ? "PARTIALLY_RETURNED" : open ? "IN_PROGRESS"
        : prepared ? "PREPARED" : additional ? "PENDING" : "SUBMITTED";
    // 旧版在追加分派被拒后清空了任务负责人，原已确认的人员待办仍然有效。
    // 仅在已有确定的拒绝回执时恢复主表。未确认的发送仍须等待 OA。
    var previousOwner = current.stream().filter(person -> "CONFIRMED".equals(person.dispatchStatus())
        && "ASSIGN".equals(person.action())).findFirst();
    previousOwner.ifPresent(person -> jdbc.update("""
        UPDATE lp_quote_tech_task t SET assignee_user_id=?,assignee_name=?,external_task_status='PUBLISHED'
        WHERE t.id=? AND t.active_flag=1 AND t.assignee_user_id IS NULL AND t.task_status='UNASSIGNED'
          AND t.external_task_status='SYNC_FAILED' AND EXISTS (
            SELECT 1 FROM lp_quote_tech_oa_recipient failed WHERE failed.task_id=t.id
              AND failed.assignment_version=t.oa_assignment_version AND failed.dispatch_status='REJECTED'
              AND failed.active_flag=0 AND failed.assignment_version>?)
        """, person.userId(),person.name(),taskId,person.assignmentVersion()));
    jdbc.update("""
        UPDATE lp_quote_tech_task SET task_status=?,review_status=?,task_version=task_version+1,updated_at=NOW(3) WHERE id=? AND active_flag=1
        """, status, open ? "NOT_STARTED" : "PENDING", taskId);
  }

  private void assignModule(long taskId, String type, long userId, String name) {
    if (jdbc.update("""
        UPDATE lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
        SET m.oa_edit_allowed=CASE WHEN m.current_version_id IS NULL AND m.module_status='PENDING'
              THEN 1 ELSE m.oa_edit_allowed END,
          m.assignee_user_id=?,m.assignee_name=?,m.row_version=m.row_version+1,m.updated_at=NOW(3)
        WHERE p.task_id=? AND p.active_flag=1 AND m.required_flag=1 AND m.module_type=?
        """, userId, name, taskId, type) != 1) throw conflict("分派期间产品模块范围已变化");
  }

  private Recipient first(List<Recipient> rows) { return rows.isEmpty() ? null : rows.getFirst(); }
  private OaIntegrationException conflict(String message) {
    return OaIntegrationException.conflict("OA_PERSON_STATE_CONFLICT", message);
  }

  private Recipient recipient(ResultSet row, int index) throws SQLException {
    List<String> revision = null;
    if (row.getString("revision_module_types_json") != null) {
      revision = new ArrayList<>();
      for (var value : codec.read(row.getString("revision_module_types_json"))) revision.add(value.asText());
    }
    List<String> modules = new ArrayList<>();
    codec.read(row.getString("module_types_json")).forEach(item -> modules.add(item.asText()));
    return new Recipient(row.getLong("id"), row.getLong("task_id"), row.getInt("assignment_version"),
        row.getLong("assignee_user_id"), row.getString("assignee_name"), row.getString("external_user_id"),
        row.getString("action"), List.copyOf(modules), row.getLong("outbound_message_id"), row.getString("external_task_id"),
        row.getString("dispatch_status"), row.getString("todo_status"), row.getString("last_error"),
        row.getString("department_name"), row.getString("leader_external_id"), row.getString("leader_name"),
        row.getObject("latest_submission_id", Long.class), row.getInt("submission_round"), row.getLong("callback_sequence"),
        row.getString("return_reason"), row.getBoolean("active_flag"),
        row.getObject("return_message_id", Long.class), row.getObject("return_requested_by", Long.class),
        row.getString("integration_task_id"), revision == null ? null : List.copyOf(revision));
  }
}
