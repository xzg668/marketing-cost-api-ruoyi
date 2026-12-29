package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 来源复查仅更新可编辑任务的需求元数据，保留草稿内容及所有送审快照。调用方持有任务锁。 */
@Service
public class TechnicalDataRequirementRefreshService {
  private final QuoteTechModuleMapper modules;
  private final JdbcTemplate jdbc;
  private final QuoteTechTaskMapper tasks;
  private final com.sanhua.marketingcost.integration.oa.OaMessageCodec codec;
  private final TechnicalDataOaRecipientRepository recipients;

  public TechnicalDataRequirementRefreshService(QuoteTechModuleMapper modules, JdbcTemplate jdbc,
      QuoteTechTaskMapper tasks,
      com.sanhua.marketingcost.integration.oa.OaMessageCodec codec,
      TechnicalDataOaRecipientRepository recipients) {
    this.modules = modules;
    this.jdbc = jdbc;
    this.tasks = tasks;
    this.codec = codec;
    this.recipients = recipients;
  }

  /** 上版在原提交后追加的空用电缺口，会令原提交的焊料、包装在准备 BOM 时暂时不可用。 */
  boolean hasPendingVacuum(Long itemId, String month) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS(
          SELECT 1 FROM lp_quote_tech_task t
          JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
          JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.module_type='AUXILIARY'
          WHERE t.oa_form_item_id=? AND t.accounting_month=? AND t.active_flag=1
            AND t.task_status='PENDING' AND p.effective_version_id IS NOT NULL
            AND m.module_status='PENDING' AND m.assignee_user_id IS NULL AND m.current_version_id IS NULL
            AND m.requirement_reason_code IN (?,?))
        """, Boolean.class, itemId, month, TechnicalVacuumPower.ONLY, TechnicalVacuumPower.AUX_BOTH));
  }

  /** 核算与财务复查共用。已送审和来源未确认的模块保持原状，不能静默取消审批。 */
  public String reconcile(Long itemId, String month, String organization,
      List<TechnicalDataModuleRequirement> requirements) {
    var task = tasks.selectActiveForUpdate(itemId, month);
    if (task == null) return null;
    if (!Objects.equals(task.getApplicableOrgCode(), organization)) {
      // 任务组织是不可变业务身份。只有从未分派、未填资料的空任务可以退出活动占用，随后按新组织重建。
      if (canRetireEmptyTask(task)) {
        cancelLocally(task);
        return "BOM 组织已由 " + task.getApplicableOrgCode() + " 更正为 " + organization
            + "，旧空任务已作废；进入补录时将按新组织建立任务";
      }
      return "当前 BOM 组织为 " + organization + "，原补录任务组织为 " + task.getApplicableOrgCode()
          + "；原任务已有分派或填报记录，已保留，请先核实原任务";
    }
    if (!unassigned(task) && task.getOaAssignmentVersion() != null && task.getOaAssignmentVersion() > 0
        && !"PUBLISHED".equals(task.getExternalTaskStatus())) return "原任务的待办变更尚待 OA 确认，保留当前资料";
    var current = modules.selectByTaskId(task.getId());
    if (Set.of("SUBMITTED", "APPROVED", "PENDING").contains(task.getTaskStatus()) || TechnicalAdminSupplement.open(task)) {
      int additional = registerAdditionalRequirements(task, current, requirements);
      if (additional > 0) {
        if (TechnicalAdminSupplement.open(task)) return "原资料已保留，请原管理员补齐新增项后提交";
        var currentPeople = recipients.current(task.getId());
        if (currentPeople.size() == 1) return "OPEN".equals(currentPeople.getFirst().todoStatus())
            ? "发现新增资料缺口，请原技术员在原表单补齐" : "发现新增资料缺口，请退回原技术员在原表单补齐";
        return "发现新增资料缺口，请核实原办理范围，原已提交资料保留";
      }
    }
    var changed = current.stream().filter(module -> requirements.stream().anyMatch(next ->
        next.moduleType().equals(module.getModuleType()) && changed(module, next))).toList();
    if (changed.isEmpty()) return null;
    if (!unassigned(task)) return "已分派任务保留原产品及模块范围，请在原任务查看";
    if (changed.stream().anyMatch(module -> locked(task, module))) return "来源已变化；原任务含送审资料，保留原版本，请在原任务核实";
    var unresolved = requirements.stream().filter(next -> next.availability() == TechnicalDataAvailability.ERROR
        || next.availability() == TechnicalDataAvailability.UNCONFIRMED).map(TechnicalDataModuleRequirement::moduleType).toList();
    if (changed.stream().anyMatch(module -> Integer.valueOf(1).equals(module.getRequiredFlag())
        && unresolved.contains(module.getModuleType()))) return "部分原待补模块尚未核实，保留原缺口及草稿";
    refresh(task, requirements);
    boolean remaining = requirements.stream().anyMatch(TechnicalDataModuleRequirement::required)
        || current.stream().anyMatch(row -> TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(row.getRequirementReasonCode()));
    if (unassigned(task)) {
      if (!remaining) cancelLocally(task);
      return remaining ? "未分派草稿已按最新来源更新，已有内容保留"
          : "已无确认缺口，未分派草稿退出待补录，已有内容与历史保留";
    }
    return null;
  }

  /** 未分派草稿尚未产生 OA 待办，来源复查只需维护本地任务，不能伪造办理人发起 OA 消息。 */
  private boolean unassigned(QuoteTechTask task) {
    return "UNASSIGNED".equals(task.getTaskStatus())
        && task.getAssigneeUserId() == null
        // 接收 OA 报价时已绑定流程/版本，并不表示技术资料已经分派。
        && Boolean.FALSE.equals(jdbc.queryForObject("""
            SELECT EXISTS(SELECT 1 FROM lp_quote_tech_oa_recipient WHERE task_id=?
              AND (active_flag=1 OR dispatch_status<>'REJECTED' OR latest_submission_id IS NOT NULL))
              OR EXISTS(SELECT 1 FROM lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
                WHERE p.task_id=? AND m.assignee_user_id IS NOT NULL)
            """, Boolean.class, task.getId(), task.getId()));
  }

  private boolean canRetireEmptyTask(QuoteTechTask task) {
    if (!unassigned(task) || task.getExternalTaskStatus() != null
        || task.getOaAssignmentVersion() != null && task.getOaAssignmentVersion() > 0) return false;
    return Boolean.FALSE.equals(jdbc.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_quote_tech_data_version v
          JOIN lp_quote_tech_product p ON p.id=v.product_id WHERE p.task_id=?)
          OR EXISTS(SELECT 1 FROM lp_quote_tech_submission WHERE task_id=?)
          OR EXISTS(SELECT 1 FROM lp_quote_tech_oa_recipient WHERE task_id=?)
        """, Boolean.class, task.getId(), task.getId(), task.getId()));
  }

  private void cancelLocally(QuoteTechTask task) {
    jdbc.update("UPDATE lp_quote_tech_product SET active_flag=0,active_lock_key=NULL,row_version=row_version+1,updated_at=NOW(3) WHERE task_id=? AND active_flag=1", task.getId());
    jdbc.update("UPDATE lp_quote_tech_task SET active_flag=0,active_lock_key=NULL,task_status='CANCELLED',task_version=task_version+1,updated_at=NOW(3) WHERE id=?", task.getId());
  }

  private boolean changed(QuoteTechModule module, TechnicalDataModuleRequirement next) {
    // 图库齐全与本轮主动更正可同时成立。下级换版在制造件提交校验中按位置重新核实。
    if (module.getCurrentVersionId() != null && TechnicalMakePartCorrection.CORRECTION.equals(module.getRequirementReasonCode())
        && "MANUFACTURING_SOURCE_AVAILABLE".equals(next.reasonCode())) return false;
    // 别的报价较早生效不撤销本单已经填写的资料，也不改变原技术员的提交范围。
    if (module.getCurrentVersionId() != null && TechnicalDataSharedModuleQuery.legacyReference(next.reasonCode())) return false;
    // 费用申请固定属于报价行和月份；公共来源变化可以阻断核算，但不能把该模块改为共享资料。
    if (TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(module.getRequirementReasonCode())
        && !TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(next.reasonCode())) return false;
    if (TechnicalVacuumPower.requested(next.reasonCode())
        && !next.reasonCode().equals(module.getRequirementReasonCode())) return true;
    return !Objects.equals(module.getSourceAvailability(), next.availability().name())
        || !sameReference(module.getSourceReference(), next.sourceReference());
  }

  private boolean sameReference(String previous, String current) {
    if (Objects.equals(previous, current)) return true;
    // Map 的 JSON 字段顺序可能随 JVM 重启变化，不能因此撤销已完成状态或误报批准来源变化。
    if (previous != null && current != null && previous.stripLeading().startsWith("{")
        && current.stripLeading().startsWith("{")) {
      return codec.read(previous).equals(codec.read(current));
    }
    return false;
  }

  private boolean locked(QuoteTechTask task, QuoteTechModule module) {
    return Set.of("FROZEN", "SUBMITTED", "APPROVED").contains(module.getModuleStatus())
        || Set.of("PREPARED", "SUBMITTED", "APPROVED").contains(task.getTaskStatus());
  }

  public void refresh(QuoteTechTask task, List<TechnicalDataModuleRequirement> requirements) {
    if (TechnicalAdminSupplement.open(task)
        || !unassigned(task) && task.getOaAssignmentVersion() != null && task.getOaAssignmentVersion() > 0) {
      registerAdditionalRequirements(task, modules.selectByTaskId(task.getId()), requirements);
      return;
    }
    var current = modules.selectByTaskId(task.getId());
    Map<String, TechnicalDataModuleRequirement> byType = requirements.stream()
        .collect(Collectors.toMap(TechnicalDataModuleRequirement::moduleType, Function.identity()));
    for (var module : current) {
      var next = byType.get(module.getModuleType());
      if (next == null || !changed(module, next)) continue;
      if (locked(task, module)) {
        throw conflict("产品已有送审资料，来源变化须先在原任务核实，不能覆盖冻结版本");
      }
      if (Integer.valueOf(1).equals(module.getRequiredFlag())
          && Set.of(TechnicalDataAvailability.ERROR, TechnicalDataAvailability.UNCONFIRMED).contains(next.availability())
          && !(module.getCurrentVersionId() == null && (next.reasonCode().startsWith("SHARED_MODULE_")
              || "PRICE_SHARED_SAVED".equals(next.reasonCode())))) {
        throw conflict("原待补模块的来源尚未重新确认，请核实后再分派，原草稿已保留");
      }
      String status = next.availability() == TechnicalDataAvailability.AVAILABLE ? "NOT_REQUIRED"
          : module.getCurrentVersionId() == null ? "PENDING" : "EDITING";
      if (modules.refreshRequirement(module.getId(), module.getRowVersion(), next, status) != 1) {
        throw conflict("补录资料已被另一人更新，请刷新后再分派");
      }
    }
  }

  /** 后置缺口只登记从未分派、从未填写的板块；已提交待办须经退回成功才能编辑。 */
  private int registerAdditionalRequirements(QuoteTechTask task, List<QuoteTechModule> current,
      List<TechnicalDataModuleRequirement> requirements) {
    boolean direct = TechnicalAdminSupplement.mayRegister(task, jdbc);
    if (!direct && (!Set.of("SUBMITTED", "APPROVED", "PENDING").contains(task.getTaskStatus())
        || !"PUBLISHED".equals(task.getExternalTaskStatus()))) return 0;
    var updates = new java.util.LinkedHashMap<QuoteTechModule, TechnicalDataModuleRequirement>();
    for (var module : current) {
      if (module.getAssigneeUserId() != null || module.getCurrentVersionId() != null
          || !Set.of("PENDING", "NOT_REQUIRED").contains(module.getModuleStatus())) continue;
      var next = requirements.stream().filter(value -> value.moduleType().equals(module.getModuleType()))
          .findFirst().orElse(null);
      if (next == null || !Set.of(TechnicalDataAvailability.MISSING, TechnicalDataAvailability.AVAILABLE)
          .contains(next.availability()) || !changed(module, next)) continue;
      if (!next.required() && !Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
      updates.put(module, next);
    }
    int additions = (int) updates.values().stream().filter(TechnicalDataModuleRequirement::required).count();
    if (additions > 0 && !TechnicalAdminSupplement.open(task)) {
      // 同一事务中先登记任务的新待办轮次，再更新未填报板块；已送审内容的数据库保护仍保留。
      jdbc.update("""
        UPDATE lp_quote_tech_task SET task_status='PENDING',task_version=task_version+1,updated_at=NOW(3)
        WHERE id=? AND active_flag=1
        """, task.getId());
      task.setTaskStatus("PENDING");
      task.setTaskVersion(task.getTaskVersion() + 1);
    }
    for (var update : updates.entrySet()) {
      var module = update.getKey();
      var next = update.getValue();
      if (modules.refreshRequirement(module.getId(), module.getRowVersion(), next,
          next.required() ? "PENDING" : "NOT_REQUIRED") != 1) throw conflict("新增缺口已变化，请刷新后再分派");
      jdbc.update("UPDATE lp_quote_tech_module SET oa_edit_allowed=? WHERE id=?", direct ? 1 : 0, module.getId());
    }
    // 未分派的新增缺口消失后，按真实办理人待办恢复任务汇总；不能让已提交资料永久停在 PENDING。
    if (additions == 0 && !updates.isEmpty() && (direct || "PENDING".equals(task.getTaskStatus()))) {
      if (direct) {
        boolean complete = modules.selectByTaskId(task.getId()).stream()
            .filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag()))
            .allMatch(module -> TechnicalAdminSupplement.previouslySubmitted(task, module));
        if (complete) {
          jdbc.update("""
              UPDATE lp_quote_tech_task SET task_status='SUBMITTED',task_version=task_version+1,updated_at=NOW(3)
              WHERE id=? AND task_status IN ('PENDING','IN_PROGRESS') AND active_flag=1
              """, task.getId());
          task.setTaskStatus("SUBMITTED");
          task.setTaskVersion(task.getTaskVersion() + 1);
        }
      } else recipients.refreshTask(task.getId());
    }
    return additions;
  }

  private TechnicalDataTaskException conflict(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, message);
  }
}
