package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskValidationResponse;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.mapper.QuoteTechTaskMapper;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** 本地直接提交。沿用资料校验、冻结和发布。 */
@Service
public class TechnicalDataAdminDirectSave {
  public static final String SOURCE = "QUOTE_ADMIN_DIRECT";
  public static final String LOCAL_ASSIGNED_SOURCE = "QUOTE_LOCAL_ADMIN_DIRECT";
  public static final String LOCAL_ASSIGNED_PUBLISHED_SQL =
      "COALESCE(t.source_system,'')='" + LOCAL_ASSIGNED_SOURCE + "' AND t.task_status='SUBMITTED' AND t.assignee_user_id>0";
  public record Request(Integer expectedVersion) {}
  public record Result(long taskId, Long effectiveVersionId, TechnicalDataTaskValidationResponse validation) {}
  @org.springframework.beans.factory.annotation.Autowired
  private AcceptedBarePackaging acceptedPackages;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository taskRepository;
  private final QuoteTechTaskMapper tasks;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataSubmissionValidationService validation;
  private final TechnicalDataParticipantVersions versions;
  private final TechnicalDataPricePublication prices;
  private final TechnicalDataAuditLogService audit;
  private final OaWorkflowAccessPolicy access;
  private final TechnicalDataSharedModuleQuery shared;
  private final TechnicalDataRequirementRefreshService requirements;
  private final TechnicalScrapPublication scrap;
  private final TechnicalNetWeights netWeights;

  public TechnicalDataAdminDirectSave(QuoteTechnicalDataRepository repository,
      TechnicalDataTaskRepository taskRepository, QuoteTechTaskMapper tasks, QuoteTechModuleMapper modules,
      TechnicalDataSubmissionValidationService validation, TechnicalDataParticipantVersions versions,
      TechnicalDataPricePublication prices, TechnicalDataAuditLogService audit, OaWorkflowAccessPolicy access,
      TechnicalDataSharedModuleQuery shared, TechnicalDataRequirementRefreshService requirements,
      TechnicalNetWeights netWeights, TechnicalScrapPublication scrap) {
    this.scrap = scrap;
    this.netWeights = netWeights;
    this.repository=repository; this.taskRepository=taskRepository; this.tasks=tasks; this.modules=modules;
    this.validation=validation; this.versions=versions; this.prices=prices; this.audit=audit; this.access=access;
    this.shared = shared; this.requirements = requirements;
  }

  public static boolean isPublished(QuoteTechTask task) {
    return task != null
        && Integer.valueOf(1).equals(task.getActiveFlag()) && "SUBMITTED".equals(task.getTaskStatus())
        && task.getAssigneeUserId() != null && task.getAssigneeUserId() > 0
        && (LOCAL_ASSIGNED_SOURCE.equals(task.getSourceSystem()) || SOURCE.equals(task.getSourceSystem())
        && task.getOaFlowId() == null && task.getOaDispatchMessageId() == null
        && (task.getOaAssignmentVersion() == null || task.getOaAssignmentVersion() == 0)
        && task.getExternalTaskId() == null && task.getExternalTaskStatus() == null);
  }

  static boolean isLocalAssignedPublished(QuoteTechTask task) {
    return isPublished(task) && LOCAL_ASSIGNED_SOURCE.equals(task.getSourceSystem());
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result save(long taskId, Request request, TechnicalDataActor actor) {
    if (actor == null || !actor.admin())
      throw forbidden("只有管理员可以直接提交本产品补录");
    return save(taskId, null, request, actor);
  }

  @Transactional(isolation = Isolation.READ_COMMITTED)
  public Result saveProductFees(long taskId, long productId, Request request, TechnicalDataActor actor) {
    return save(taskId, productId, request, actor);
  }

  private Result save(long taskId, Long feeProductId, Request request, TechnicalDataActor actor) {
    if (actor == null || actor.oaSession() || actor.userId() == null) throw forbidden("无权直接提交补录");
    if (request == null || request.expectedVersion() == null)
      throw new IllegalArgumentException("请提供当前产品版本");
    var task = repository.lockTask(taskId).orElseThrow(() -> new IllegalArgumentException("补录任务不存在"));
    access.requireCosting(task.getOaFormId());
    var list = taskRepository.findProducts(taskId);
    if (list.size() != 1) throw new IllegalArgumentException("直接保存必须对应一个活动产品");
    var product = repository.lockProduct(list.getFirst().getId()).orElseThrow();
    access.requireItemOpen(task.getOaFormId(), product.getOaFormItemId());
    var currentModules = repository.lockModules(product.getId());
    boolean feeEntry = feeProductId != null;
    if (feeEntry && (!Objects.equals(feeProductId, product.getId()) || !actor.canCoordinateTask(task)
        || !Integer.valueOf(1).equals(product.getActiveFlag()) || !Integer.valueOf(2).equals(product.getContentSchemaVersion())
        || currentModules.stream().noneMatch(TechnicalDataSharedModules::isRequestedFeeModule))) {
      throw forbidden("当前任务不属于本产品的新品费用补录");
    }
    if (isPublished(task) && product.getEffectiveVersionId() != null)
      return new Result(taskId, product.getEffectiveVersionId(), null);
    if (currentModules.stream().anyMatch(row -> TechnicalVacuumPower.requested(row.getRequirementReasonCode())
        && !TechnicalDataSubmissionState.submitted(row.getModuleStatus()))) {
      throw new IllegalArgumentException("板换真空炉用电须由技术员提交、领导审批，或先在费用一览表维护型号后重新检查");
    }
    boolean assignedDirect = !feeEntry && actor.canSubmitAssignedDirect(task);
    if (!assignedDirect) requireUnassigned(task, currentModules, actor, feeEntry);
    String previousStatus = task.getTaskStatus();
    if (!Objects.equals(product.getRowVersion(), request.expectedVersion()))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "产品资料已变化，请刷新后重试");
    requirements.refresh(task, shared.currentRequirements(product, currentModules));
    if (!actor.admin()) requireUnassigned(task, repository.lockModules(product.getId()), actor, feeEntry);
    var checked = validation.validate(taskId, actor.userId(), actor);
    if (!checked.valid()) return new Result(taskId, null, checked);
    var frozen = versions.freezeAdmin(product, request.expectedVersion(), actor);
    product = repository.lockProduct(product.getId()).orElseThrow();
    var submitted = versions.transition(frozen, "SUBMITTED", actor.userId());
    var required = repository.lockModules(product.getId()).stream()
        .filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag()))
        .filter(module -> Objects.equals(module.getCurrentVersionId(), submitted.getId())).toList();
    for (var module : required) {
      module.setModuleStatus("SUBMITTED");
      if (!assignedDirect) {
        module.setAssigneeUserId(actor.userId());
        module.setAssigneeName(actor.name());
      }
      if (modules.updateById(module) != 1) throw new IllegalStateException("模块保存失败");
    }
    task.setSourceSystem(assignedDirect ? LOCAL_ASSIGNED_SOURCE : SOURCE);
    task.setTaskStatus("SUBMITTED");
    if (!assignedDirect) {
      task.setAssigneeUserId(actor.userId());
      task.setAssigneeName(actor.name());
    }
    task.setTaskVersion(task.getTaskVersion() + 1); task.setUpdatedBy(actor.userId());
    task.setSubmittedAt(LocalDateTime.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE));
    if (tasks.updateById(task) != 1) throw new IllegalStateException("任务保存失败");
    if (required.stream().anyMatch(module -> "PRICE".equals(module.getModuleType()))) prices.publish(task, product, submitted);
    var effective = versions.activate(product, actor.userId());
    if (effective == null) throw new IllegalStateException("资料依赖尚未全部通过，不能用于报价");
    netWeights.confirmDirect(product.getId());
    if (actor.admin()) scrap.confirmDirect(task, submitted, required);
    if (actor.admin() && required.stream().anyMatch(module -> "PRICE".equals(module.getModuleType()))) prices.confirmProduct(product.getId());
    if (acceptedPackages != null && actor.admin() && required.stream().anyMatch(module -> "PACKAGE".equals(module.getModuleType()))) {
      acceptedPackages.confirmDirect(product.getId());
    }
    audit.record(task, product, effective.getId(), actor.admin() ? "ADMIN_DIRECT_SAVE" : "QUOTE_FEE_DIRECT_SAVE",
        previousStatus, "SUBMITTED", actor.admin() ? "管理员确认保存，资料直接生效用于报价，无 OA 审批"
            : "报价办理人确认提交本产品新品费用，费用生效用于报价", actor,
        "admin-direct:" + effective.getId(), "TD-ADMIN-DIRECT:" + effective.getId());
    return new Result(taskId, effective.getId(), checked);
  }

  private void requireUnassigned(QuoteTechTask task, List<QuoteTechModule> current,
      TechnicalDataActor actor, boolean feeEntry) {
    if (!actor.canFillUnassigned(task) && !actor.canCompleteAdminSupplement(task) && !(feeEntry && actor.canSubmitUnassignedProductFees(task, current))) {
      throw forbidden("已有分派或其他待办资料，请按原技术流程办理");
    }
  }

  private TechnicalDataTaskException forbidden(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, message);
  }
}
