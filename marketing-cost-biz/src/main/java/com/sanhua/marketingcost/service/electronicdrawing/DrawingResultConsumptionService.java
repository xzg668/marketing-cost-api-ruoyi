package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.service.costing.ProductCostingContext;
import com.sanhua.marketingcost.service.costing.ProductCostingExecutionGuard;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 从已保存结果续接；自动扫描和人工重试共用，不重新核验 PDF。 */
@Service
public class DrawingResultConsumptionService {
  private static final Logger log = LoggerFactory.getLogger(DrawingResultConsumptionService.class);
  private final DrawingVerificationTaskMapper tasks;
  private final OaFormItemMapper items;
  private final OaFormMapper forms;
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final DrawingVerificationService verifications;
  private final ElectronicDrawingWorkflowOrchestrator workflow;
  private final ProductCostingExecutionGuard guard;
  private final DrawingRefreshPreparation refresh;
  private final OaWorkflowAccessPolicy access;
  private final TransactionTemplate transaction;

  public DrawingResultConsumptionService(
      DrawingVerificationTaskMapper tasks,
      OaFormItemMapper items,
      OaFormMapper forms,
      ElectronicDrawingWorkflowContextPort contexts,
      DrawingVerificationService verifications,
      ElectronicDrawingWorkflowOrchestrator workflow,
      ProductCostingExecutionGuard guard,
      DrawingRefreshPreparation refresh,
      OaWorkflowAccessPolicy access,
      PlatformTransactionManager transactionManager) {
    this.tasks = tasks;
    this.items = items;
    this.forms = forms;
    this.contexts = contexts;
    this.verifications = verifications;
    this.workflow = workflow;
    this.guard = guard;
    this.refresh = refresh;
    this.access = access;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /** 与单品、整单核算共用产品锁，取图 HTTP 期间不持有数据库行锁。 */
  public Optional<DrawingVerificationTask> restart(
      ElectronicDrawingWorkContext context, String drawingNo, Long expectedTaskId) {
    var scope = product(context.oaFormItemId(), context.oaNo(), context.accountingMonth());
    return guard.execute(scope, () -> {
      access.requireCosting(context.oaFormId());
      access.requireItemOpen(context.oaFormId(), context.oaFormItemId());
      var task = verifications.restart(context, drawingNo, expectedTaskId, () -> refresh.begin(scope));
      task.ifPresent(saved -> {
        if ("FAILED".equals(saved.getTaskState())) {
          refresh.awaiting(scope, saved.getErrorCode(), saved.getErrorMessage());
        } else if ("WAIT_REVIEW".equals(saved.getTaskState())) {
          refresh.awaiting(scope, "DRAWING_WAIT_REVIEW", "图库明细有差异，请完成核对后再核算");
        } else if (eligible(saved)) {
          consumeLocked(saved.getId(), scope);
        } else if ("COMPLETE".equals(saved.getConsumptionState()) && refresh.isRefreshing(scope)) {
          // 原确认已导入，不再导入、匹配或交给 worker。按原 BOM 恢复本轮价格准备。
          prepareRefresh(scope, process(context, saved));
        }
      });
      return task;
    });
  }

  private ProductCostingContext product(Long itemId, String oaNo, String month) {
    var item = items.selectById(itemId);
    var form = item == null ? null : forms.selectById(item.getOaFormId());
    if (form == null || !Objects.equals(form.getOaNo(), oaNo))
      throw new IllegalArgumentException("报价产品归属已变化，无法续接已保存的图纸结果");
    return new ProductCostingContext(form, item, QuoteProductIdentityUtils.resolveCostingCode(item),
        month, "图纸结果续接", null);
  }

  /** FAILED 也可显式重试；后台只扫描 PENDING，避免永久资料缺口反复刷日志。 */
  public Outcome consume(Long taskId) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("图纸结果续接必须在接收事务提交后执行");
    }
    var task = tasks.selectById(taskId);
    if (!eligible(task))
      return new Outcome(taskId, task == null ? null : task.getCurrentResultId(), "SKIPPED", null);
    ProductCostingContext scope;
    try {
      scope = product(task.getOaFormItemId(), task.getOaNo(), task.getAccountingMonth());
    } catch (IllegalArgumentException changed) {
      return fail(task, changed.getMessage(), changed);
    }
    return guard.execute(scope, () -> consumeLocked(taskId, scope));
  }

  private Outcome consumeLocked(Long taskId, ProductCostingContext scope) {
    var task = tasks.selectById(taskId);
    if (!eligible(task))
      return new Outcome(taskId, task == null ? null : task.getCurrentResultId(), "SKIPPED", null);
    try {
      var context =
          contexts.load(
              task.getOaFormItemId(),
              task.getBusinessUnitType(),
              task.getPriceOrgCode(),
              task.getAccountingMonth());
      boolean current =
          transaction.execute(
              status -> {
                items.selectForCostingWrite(task.getOaFormItemId());
                var locked = tasks.selectForUpdate(taskId);
                if (!eligible(locked)) return false;
                if (verifications.inputsStillMatch(context, locked)) return true;
                tasks.supersede(locked.getId(), locked.getRowVersion(), now());
                return false;
              });
      if (!current) return new Outcome(taskId, task.getCurrentResultId(), "SUPERSEDED", null);
      // 确认可以作为历史接收；续接仍遵守报价单当前的 OA 办理范围。
      try {
        access.requireCosting(context.oaFormId());
        access.requireItemOpen(context.oaFormId(), context.oaFormItemId());
      } catch (IllegalArgumentException blocked) {
        return fail(task, blocked.getMessage(), blocked);
      }
      if (verifications.hasU9Bom(context, items.selectById(task.getOaFormItemId()))) {
        tasks.deferToU9(taskId, task.getCurrentResultId(), now());
        log.info(
            "drawing consumption uses U9: localTaskId={} externalTaskId={} resultId={}",
            taskId,
            task.getExternalTaskId(),
            task.getCurrentResultId());
        return new Outcome(taskId, task.getCurrentResultId(), "U9_BOM_AVAILABLE", null);
      }
      var result = process(context, task);
      var saved = tasks.selectById(taskId);
      if ("FAILED".equals(saved.getConsumptionState())
          && Objects.equals(saved.getConsumedResultId(), saved.getCurrentResultId())) {
        tasks.completeConsumption(taskId, saved.getCurrentResultId(), now());
        saved = tasks.selectById(taskId);
      }
      if ("COMPLETE".equals(saved.getConsumptionState()) && refresh.isRefreshing(scope)) {
        prepareRefresh(scope, result);
      }
      log.info(
          "drawing consumption continued: localTaskId={} externalTaskId={} resultId={}"
              + " consumptionState={} workflowStage={}",
          taskId,
          saved.getExternalTaskId(),
          saved.getCurrentResultId(),
          saved.getConsumptionState(),
          result.stage());
      return new Outcome(
          taskId, saved.getCurrentResultId(), saved.getConsumptionState(), result.stage());
    } catch (RuntimeException failure) {
      String message =
          failure instanceof ElectronicDrawingSourceImportException
              ? failure.getMessage()
              : "已保存的图纸结果续接失败，请按结果编号排查后重试";
      return fail(task, message, failure);
    }
  }

  private ElectronicDrawingWorkflowOrchestrator.WorkflowResult process(
      ElectronicDrawingWorkContext context, DrawingVerificationTask task) {
    return workflow.process(
        new ElectronicDrawingWorkflowOrchestrator.WorkflowCommand(
            context.workflowId(),
            context.oaFormItemId(),
            context.businessUnitType(),
            context.applicableOrgCode(),
            task.getDrawingNo(),
            null,
            "财务报价",
            context.accountingMonth()));
  }

  private void prepareRefresh(ProductCostingContext scope, ElectronicDrawingWorkflowOrchestrator.WorkflowResult result) {
    if (result.costingCanContinue() || ElectronicDrawingWorkflowStage.COMPOSED.equals(result.stage())) {
      refresh.prepare(scope, result);
    } else {
      refresh.awaiting(scope, result.stage(), result.message());
    }
  }

  private Outcome fail(DrawingVerificationTask task, String message, RuntimeException failure) {
    var current = tasks.selectById(task.getId());
    if (current != null
        && !("FAILED".equals(current.getConsumptionState())
            && Objects.equals(current.getCurrentResultId(), task.getCurrentResultId()))) {
      tasks.failConsumption(task.getId(), task.getCurrentResultId(), message, now());
    }
    log.error(
        "drawing consumption interrupted: localTaskId={} externalTaskId={} resultId={}"
            + " exceptionType={}",
        task.getId(),
        task.getExternalTaskId(),
        task.getCurrentResultId(),
        failure == null ? "BINDING_CHANGED" : failure.getClass().getSimpleName());
    return new Outcome(task.getId(), task.getCurrentResultId(), "FAILED", null);
  }

  private boolean eligible(DrawingVerificationTask task) {
    return task != null
        && task.getActiveScopeKey() != null
        && "RECEIVED".equals(task.getTaskState())
        && task.getCurrentResultId() != null
        && ("PENDING".equals(task.getConsumptionState())
            || "FAILED".equals(task.getConsumptionState()));
  }

  private static LocalDateTime now() {
    return LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
  }

  public record Outcome(
      Long localTaskId, Long resultId, String consumptionState, String workflowStage) {}
}
