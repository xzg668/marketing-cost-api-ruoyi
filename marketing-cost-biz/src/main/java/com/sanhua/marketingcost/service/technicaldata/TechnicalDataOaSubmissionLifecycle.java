package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechSubmission;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaIntegrationException;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.QuoteTechSubmissionMapper;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;

/** OA 回执只推进其对应的人员分支，其他人的草稿、审批和版本保持独立。 */
@Service
public class TechnicalDataOaSubmissionLifecycle {
  private final JdbcTemplate jdbc;
  private final QuoteTechnicalDataRepository products;
  private final TechnicalDataParticipantVersions versions;
  private final QuoteTechSubmissionMapper submissions;
  private final QuoteTechTaskMapper tasks;
  private final TechnicalDataOaWorkflowRepository workflow;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataAuditLogService audit;
  private final TechnicalDataPricePublication prices;
  private final TechnicalVacuumPublication vacuum;

  public TechnicalDataOaSubmissionLifecycle(JdbcTemplate jdbc, QuoteTechnicalDataRepository products, TechnicalDataParticipantVersions versions,
      QuoteTechSubmissionMapper submissions, QuoteTechTaskMapper tasks, TechnicalDataOaWorkflowRepository workflow,
      TechnicalDataOaRecipientRepository recipients, TechnicalDataAuditLogService audit, TechnicalDataPricePublication prices,
      TechnicalVacuumPublication vacuum) {
    this.vacuum = vacuum;
    this.jdbc = jdbc;
    this.prices = prices;
    this.products = products; this.versions = versions; this.submissions = submissions; this.tasks = tasks;
    this.workflow = workflow; this.recipients = recipients; this.audit = audit;
  }

  /** 主动通知已证明OA受理：冻结快照已存在时，无须等待丢失的同步回执。 */
  public void confirmFromNotification(QuoteTechTask task, QuoteTechSubmission submission) {
    var person = requireCurrent(task, submission);
    if ("SENT".equals(submission.getSubmissionStatus())) return;
    if (!Set.of("PREPARED", "SENDING", "UNKNOWN").contains(submission.getSubmissionStatus())
        || submission.getOutboundMessageId() == null) throw conflict("资料提交没有可匹配的冻结发送记录");
    var product = products.lockProduct(submission.getProductId()).orElseThrow();
    var version = versions.verified(submission.getTechnicalVersionId(), product.getId());
    versions.transition(version, "SUBMITTED", 0);
    versions.state(product, person, version.getId(), "SUBMITTED");
    workflow.markSending(submission.getId());
    workflow.acceptSubmission(submission.getId(), workflow.findFlow(task.getOaFlowId()).externalFlowId());
    recipients.state(person.id(), submission.getId(), "PREPARED", "SUBMITTED", null);
    recipients.refreshTask(task.getId());
  }

  /** 只有 I03 成功回执才能发布冻结内容；此处不生成技术领导审批结论。 */
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PROFILE","DRAWING_BOM","MANUFACTURING","PACKAGE","AUXILIARY","SOLDER","SALARY","NET_LOSS","PRICE"},taskArgument=0)
  public void publishSubmitted(QuoteTechTask task, QuoteTechSubmission submission, long actorId) {
    var person = requireCurrent(task, submission);
    if (!TechnicalDataSubmissionState.acceptedByOa(submission.getSubmissionStatus())
        || !TechnicalDataSubmissionState.submittedTodo(person.todoStatus())) {
      throw conflict("技术资料尚未成功提交 OA，不能作为正式资料");
    }
    var product = products.lockProduct(submission.getProductId()).orElseThrow();
    var version = versions.verified(submission.getTechnicalVersionId(), product.getId());
    if (!TechnicalDataSubmissionState.submitted(version.getVersionStatus())) throw conflict("技术资料尚未形成已提交版本");
    if (person.processingModules().contains("PRICE")) prices.publish(task, product, version);
    recipients.refreshTask(task.getId());
    versions.activate(product, actorId);
  }

  /** 报价员检查时也整理已有 SENT 记录，覆盖升级前已提交但没有审批回调的资料。调用方持有报价单锁。 */
  public void prepareSubmittedMaterials(long formId) {
    prepareSubmittedMaterials(formId, null);
  }

  public void prepareSubmittedMaterials(long formId, Long itemId) {
    for (long taskId : jdbc.queryForList("""
        SELECT id FROM lp_quote_tech_task WHERE oa_form_id=? AND active_flag=1
          AND (? IS NULL OR oa_form_item_id=?) AND task_status<>'UNASSIGNED' ORDER BY id
        """, Long.class, formId, itemId, itemId)) {
      var task = tasks.selectByIdForUpdate(taskId);
      if (TechnicalDataAdminDirectSave.isLocalAssignedPublished(task)) continue;
      for (var person : recipients.current(taskId)) {
        if (person.latestSubmissionId() == null) throw conflict("技术员尚未提交资料");
        // 退回待确认的冻结资料已发布，不重复激活或改变其办理状态。
        if ("RETURN_PENDING".equals(person.todoStatus())) continue;
        publishSubmitted(task, submissions.selectById(person.latestSubmissionId()), person.userId());
      }
    }
  }

  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PROFILE","DRAWING_BOM","MANUFACTURING","PACKAGE","AUXILIARY","SOLDER","SALARY","NET_LOSS","PRICE"},taskArgument=0)
  public void returned(QuoteTechTask task, QuoteTechSubmission submission, long messageId, TechnicalDataActor operator, String reason) {
    var person = requireCurrent(task, submission);
    workflow.decision(submission.getId(), "RETURNED", messageId);
    var version = versions.verified(submission.getTechnicalVersionId(), submission.getProductId());
    recipients.revisionScope(person.id(), person.modules());
    restore(task, recipients.findById(person.id()), submission, operator.userId(), "SUBMITTED", reason);
    versions.transition(version, "RETURNED", operator.userId());
    audit.record(task, null, submission.getId(), "PERSON_RETURNED", "SUBMITTED", "OPEN",
        person.name() + (reason == null ? "" : "：" + reason), operator,
        "oa-message:" + messageId, "TD-PERSON-RETURNED:" + submission.getId());
  }

  /** 财务定向退回经 OA 确认后调用；原提交保留当时的冻结内容。 */
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PROFILE","DRAWING_BOM","MANUFACTURING","PACKAGE","AUXILIARY","SOLDER","SALARY","NET_LOSS","PRICE"},taskArgument=0)
  public void financeReturned(QuoteTechTask task, QuoteTechSubmission submission, long operatorId, String reason) {
    var person = requireCurrent(task, submission);
    if (!TechnicalDataSubmissionState.acceptedByOa(submission.getSubmissionStatus())) throw conflict("报价员退回须关联已成功提交资料");
    restore(task, person, submission, operatorId, "RETURN_PENDING", reason);
  }

  private void restore(QuoteTechTask task, Recipient person, QuoteTechSubmission submission, long operator, String from, String reason) {
    var product = products.lockProduct(submission.getProductId()).orElseThrow();
    // OA 已确认退回：同一事务先恢复人员办理状态，再恢复选中板块到当前草稿。
    // 旧数据库仍以任务汇总状态保护已提交模块，不能在 APPROVED/SUBMITTED 状态下恢复编辑内容。
    recipients.state(person.id(), submission.getId(), from, "OPEN", reason);
    recipients.refreshTask(task.getId());
    if (person.processingModules().contains("PACKAGE")) {
      // 恢复草稿会替换模块指针。用退回前的冻结版本只撤销这次退回的包装。
      jdbc.update("""
          DELETE a FROM lp_quote_bare_package_accepted a
          JOIN lp_quote_tech_module m ON m.product_id=a.product_id AND m.module_type='PACKAGE'
            AND m.current_version_id=a.module_version_id
          WHERE a.product_id=?
          """, product.getId());
    }
    versions.restoreSubmitted(product, person, operator);
    if (person.processingModules().contains("AUXILIARY")) vacuum.returned(task, product);
    workflow.invalidateFinance(task.getOaFlowId());
  }

  public Recipient requireCurrent(QuoteTechTask task, QuoteTechSubmission submission) {
    if (task == null || submission == null || !Integer.valueOf(1).equals(task.getActiveFlag())
        || TechnicalDataAdminDirectSave.isLocalAssignedPublished(task)
        || !Objects.equals(task.getId(), submission.getTaskId()) || submission.getRecipientId() == null) throw conflict("提交不属于当前活动产品的人员分支");
    var person = recipients.findById(submission.getRecipientId());
    if (person == null || !person.active() || person.taskId() != task.getId()
        || person.userId() != submission.getAssigneeUserId() || !Objects.equals(person.latestSubmissionId(), submission.getId())
        || person.submissionRound() != submission.getSubmissionRound()) throw conflict("提交已不是此人的当前办理轮次");
    var product = products.lockProduct(submission.getProductId()).orElseThrow();
    if (!Objects.equals(product.getTaskId(), task.getId()) || !Objects.equals(product.getOaFormItemId(), task.getOaFormItemId())
        || !Objects.equals(product.getAccountingMonth(), task.getAccountingMonth())) throw conflict("提交版本与产品、核算月份不一致");
    return person;
  }

  private OaIntegrationException conflict(String message) { return OaIntegrationException.conflict("OA_SUBMISSION_STATE_CONFLICT", message); }
}
