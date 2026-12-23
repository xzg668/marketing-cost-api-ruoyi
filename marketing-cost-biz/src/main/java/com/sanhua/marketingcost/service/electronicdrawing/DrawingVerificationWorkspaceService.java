package com.sanhua.marketingcost.service.electronicdrawing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.electronicdrawing.DrawingVerificationWorkspace;
import com.sanhua.marketingcost.dto.electronicdrawing.DrawingVerificationWorkspace.*;
import com.sanhua.marketingcost.entity.DrawingVerificationResult;
import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.mapper.DrawingVerificationResultMapper;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.BusinessUnitRepriceLockGuard;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.transaction.annotation.Transactional;

/** 产品授权和页面读模型；GET 始终只读，明确操作才获取或续接结果。 */
@Service
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class DrawingVerificationWorkspaceService {
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final ElectronicDrawingProductLookup drawings;
  private final DrawingVerificationService verifications;
  private final DrawingVerificationStore store;
  private final DrawingResultConsumptionService consumption;
  private final DrawingVerificationTaskMapper tasks;
  private final DrawingVerificationResultMapper results;
  private final QuoteBomSupplementVersionMapper versions;
  private final OaWorkflowAccessPolicy access;
  private final BusinessUnitRepriceLockGuard reprice;
  private final ObjectMapper json;

  public DrawingVerificationWorkspaceService(
      ElectronicDrawingWorkflowContextPort contexts,
      ElectronicDrawingProductLookup drawings,
      DrawingVerificationService verifications,
      DrawingVerificationStore store,
      DrawingResultConsumptionService consumption,
      DrawingVerificationTaskMapper tasks,
      DrawingVerificationResultMapper results,
      QuoteBomSupplementVersionMapper versions,
      OaWorkflowAccessPolicy access,
      BusinessUnitRepriceLockGuard reprice,
      ObjectMapper json) {
    this.contexts = contexts;
    this.drawings = drawings;
    this.verifications = verifications;
    this.store = store;
    this.consumption = consumption;
    this.tasks = tasks;
    this.results = results;
    this.versions = versions;
    this.access = access;
    this.reprice = reprice;
    this.json = json;
  }

  @Transactional(readOnly = true)
  public DrawingVerificationWorkspace state(String oaNo, Long itemId, String month) {
    return workspace(scope(oaNo, itemId, month), null);
  }

  @Transactional(readOnly = true)
  public Detail detail(String oaNo, Long itemId, String month, Long resultId) {
    var scope = scope(oaNo, itemId, month);
    var result = results.findById(resultId);
    var task = result == null ? null : tasks.selectById(result.getVerificationTaskId());
    if (task == null || !belongs(task, scope)) throw new IllegalArgumentException("该报价产品没有此图库历史结果");
    if (Objects.equals(task.getCurrentResultId(), resultId)) {
      var saved = verifications.current(scope).filter(t -> t.getId().equals(task.getId())).orElse(task);
      if (DrawingHierarchy.ERROR.equals(saved.getErrorCode())) throw new IllegalArgumentException(saved.getErrorMessage());
    }
    var plmSource =
        result.getPlmSourceResultId() == null
            ? result
            : results.findById(result.getPlmSourceResultId());
    if (plmSource == null || !Objects.equals(plmSource.getVerificationTaskId(), task.getId()))
      throw new IllegalStateException("图库历史的 PLM 来源关联异常，请按结果编号排查");
    JsonNode summary = parse(result.getRawSummaryJson());
    JsonNode data = parse(result.getDataJson());
    JsonNode plmData = parse(plmSource.getPlmDataJson());
    String group = DrawingProductGroup.keyFor(data, task.getDrawingNo(), plmData);
    boolean confirmed = "MANUAL_CONFIRMATION".equals(result.getEventType());
    int differences = summary.path("differenceCount").asInt(-1);
    String adoption =
        (confirmed || differences == 0) && DrawingProductGroup.hasNoRows(data, group)
            ? DrawingProductGroup.NO_DETAILS
            : confirmed
            ? "MANUAL_CONFIRMED"
            : differences == 0 ? "DIRECT_ACCEPTED" : "WAIT_REVIEW";
    var sourceIds =
        versions
            .selectList(
                Wrappers.<QuoteBomSupplementVersion>lambdaQuery()
                    .eq(QuoteBomSupplementVersion::getDrawingResultId, resultId)
                    .orderByAsc(QuoteBomSupplementVersion::getId))
            .stream()
            .map(QuoteBomSupplementVersion::getId)
            .toList();
    return new Detail(
        task.getId(),
        resultId,
        result.getEventType(),
        adoption,
        summary,
        data,
        plmData,
        plmSource.getId(),
        sourceIds,
        result.getReceivedAt(),
        task.getDrawingNo(),
        group);
  }

  /** 不开外层事务；核验 HTTP 与结果消费各自管理短事务。 */
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public DrawingVerificationWorkspace operate(
      String oaNo, Long itemId, String month, Operation request) {
    var scope = scope(oaNo, itemId, month);
    access.requireCosting(scope.oaFormId());
    access.requireItemOpen(scope.oaFormId(), itemId);
    reprice.assertCostRunAllowed(oaNo);
    if (request == null || request.action() == null) throw new IllegalArgumentException("请选择图库操作");
    if (request.action() == Action.CONTINUE) {
      var current =
          verifications
              .current(scope)
              .orElseThrow(() -> new IllegalArgumentException("当前没有可续接的图库任务"));
      if (!Objects.equals(current.getId(), request.expectedTaskId()))
        throw new IllegalArgumentException("图库任务已变化，请刷新后继续处理");
      if (DrawingProductGroup.NO_DETAILS.equals(current.getErrorCode()) || DrawingHierarchy.ERROR.equals(current.getErrorCode()))
        return workspace(scope, current.getErrorMessage());
      consumption.consume(current.getId());
    } else {
      boolean restart = request.action() == Action.RESTART;
      var saved = restart
          ? consumption.restart(scope, request.drawingNo(), request.expectedTaskId())
          : verifications.start(scope, request.drawingNo());
      if (saved.isEmpty()) return workspace(scope, "U9 BOM 已可用，请继续原核算流程");
      if (!restart && "RECEIVED".equals(saved.orElseThrow().getTaskState()))
        consumption.consume(saved.orElseThrow().getId());
    }
    return workspace(
        contexts.load(itemId, scope.businessUnitType(), scope.applicableOrgCode(), month), null);
  }

  private ElectronicDrawingWorkContext scope(String oaNo, Long itemId, String month) {
    if (month == null || !month.matches("\\d{4}-\\d{2}"))
      throw new IllegalArgumentException("请指定图库核算月份 YYYY-MM");
    try {
      YearMonth.parse(month);
    } catch (java.time.DateTimeException invalid) {
      throw new IllegalArgumentException("图库核算月份无效");
    }
    String businessUnit = BusinessUnitContext.getCurrentBusinessUnitType();
    if (businessUnit == null || businessUnit.isBlank())
      throw new IllegalArgumentException("请先选择当前业务单元");
    var scope = contexts.loadForCurrentBusinessUnit(itemId, month);
    if (!Objects.equals(scope.oaNo(), oaNo)
        || !Objects.equals(scope.oaFormItemId(), itemId)
        || !Objects.equals(scope.businessUnitType(), businessUnit))
      throw new IllegalArgumentException("当前用户无权访问该报价产品的图库资料");
    return scope;
  }

  private DrawingVerificationWorkspace workspace(
      ElectronicDrawingWorkContext scope, String notice) {
    var headers =
        results.findProductHeaders(
            scope.oaFormItemId(), scope.accountingMonth(), scope.businessUnitType());
    Map<Long, List<DrawingVerificationResult>> byTask =
        headers.stream()
            .collect(Collectors.groupingBy(DrawingVerificationResult::getVerificationTaskId));
    // 操作按最新请求防连点。明细、PLM 和补录仍绑定实际采用的确认任务。
    var request = verifications.activeRequest(scope);
    var active = store.readableTask(request);
    boolean retained = active != null && !Objects.equals(request.getId(), active.getId());
    var history =
        tasks
            .findProductHistory(
                scope.oaFormItemId(), scope.accountingMonth(), scope.businessUnitType())
            .stream()
            .filter(task -> belongs(task, scope))
            .map(task -> view(active != null && Objects.equals(task.getId(), active.getId()) ? active : task,
                byTask.getOrDefault(task.getId(), List.of())))
            .toList();
    var current =
        active == null
            ? null
            : history.stream()
                .filter(task -> task.localTaskId().equals(active.getId()))
                .findFirst()
                .orElse(null);
    boolean rejected = current != null && DrawingHierarchy.ERROR.equals(current.errorCode());
    return new DrawingVerificationWorkspace(
        scope.oaNo(),
        scope.oaFormItemId(),
        scope.accountingMonth(),
        current,
        request == null ? null : request.getId(),
        history,
        rejected ? ElectronicDrawingWorkflowStage.FAILED : scope.workflowStage(),
        rejected ? null : scope.sourceVersionId(),
        drawings.drawingOptions(scope).stream()
            .map(
                row ->
                    new DrawingOption(row.drawingNo(), row.materialNo(), row.name(), row.model()))
            .toList(),
        store.hierarchyIssues(active),
        retained && !rejected && notice == null ? "原图未变，已沿用本单上次确认的明细和选料" : notice);
  }

  private boolean belongs(DrawingVerificationTask task, ElectronicDrawingWorkContext scope) {
    return Objects.equals(task.getOaNo(), scope.oaNo())
        && Objects.equals(task.getOaFormItemId(), scope.oaFormItemId())
        && Objects.equals(task.getBusinessUnitType(), scope.businessUnitType())
        && Objects.equals(task.getAccountingMonth(), scope.accountingMonth());
  }

  private Task view(DrawingVerificationTask task, List<DrawingVerificationResult> headers) {
    return new Task(
        task.getId(),
        task.getExternalTaskId(),
        task.getDrawingNo(),
        task.getTaskState(),
        task.getConsumptionState(),
        task.getDifferenceCount(),
        task.getEditUrl(),
        task.getErrorMessage(),
        task.getErrorCode(),
        task.getCurrentResultId(),
        task.getConsumedResultId(),
        MonthlyDrawingSource.SOURCE_SYSTEM.equals(task.getSourceSystem()),
        task.getCreatedAt(),
        headers.stream()
            .map(
                row ->
                    new Result(
                        row.getId(),
                        row.getEventType(),
                        row.getUpstreamRevision(),
                        row.getConfirmedAtMs(),
                        row.getReceivedAt()))
            .toList());
  }

  private JsonNode parse(String value) {
    try {
      return json.readTree(value);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("已保存的图库历史格式异常，请按结果编号排查");
    }
  }

  public enum Action {
    START,
    RESTART,
    CONTINUE
  }

  public record Operation(Action action, String drawingNo, Long expectedTaskId) {}
}
