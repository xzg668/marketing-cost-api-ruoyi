package com.sanhua.marketingcost.service.electronicdrawing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationClient;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationCodec;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationException;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationPayload;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.LocalDateTime;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/** 持久任务去重和短事务；网络调用在两个事务之间，接收明细与 BOM 消费分别推进。 */
@Service
public class DrawingVerificationService {
  private static final String PLM_NOT_FOUND = "PLM_NOT_FOUND";
  private static final String HTTP_400 = "DRAWING_HTTP_400";

  /** 400 只说明当前请求被拒。旧任务的状态码仅保存在客户端生成的错误消息中。 */
  public static boolean requestRejected(DrawingVerificationTask task) {
    return "FAILED".equals(task.getTaskState()) && task.getCurrentResultId() == null
        && task.getConsumedResultId() == null && task.getExternalTaskId() == null
        && (HTTP_400.equals(task.getErrorCode()) || "HTTP_ERROR".equals(task.getErrorCode())
            && "电子图库核验失败，HTTP 400".equals(task.getErrorMessage()));
  }

  public static boolean confirmedMissing(DrawingVerificationTask task) {
    return task != null && "FAILED".equals(task.getTaskState())
        && PLM_NOT_FOUND.equals(task.getErrorCode()) && task.getCurrentResultId() == null;
  }

  public static final String SOURCE_SYSTEM = "DRAWING_PDF";
  private static final Logger log = LoggerFactory.getLogger(DrawingVerificationService.class);
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final ElectronicDrawingProductLookup drawings;
  private final CurrentU9BomGateway u9;
  private final OaFormItemMapper items;
  private final DrawingVerificationTaskMapper tasks;
  private final QuoteBomSupplementVersionMapper versions;
  private final DrawingVerificationStore store;
  private final MonthlyDrawingSource monthly;
  private final DrawingVerificationClient client;
  private final ObjectMapper json;
  private final TransactionTemplate transaction;

  public DrawingVerificationService(
      ElectronicDrawingWorkflowContextPort contexts,
      ElectronicDrawingProductLookup drawings,
      CurrentU9BomGateway u9,
      OaFormItemMapper items,
      DrawingVerificationTaskMapper tasks,
      QuoteBomSupplementVersionMapper versions,
      DrawingVerificationStore store,
      MonthlyDrawingSource monthly,
      DrawingVerificationClient client,
      ObjectMapper json,
      PlatformTransactionManager transactionManager) {
    this.contexts = contexts;
    this.drawings = drawings;
    this.u9 = u9;
    this.items = items;
    this.tasks = tasks;
    this.versions = versions;
    this.store = store;
    this.monthly = monthly;
    this.client = client;
    this.json = json;
    this.transaction = new TransactionTemplate(transactionManager);
  }

  /** 空结果仅表示 U9 已有 BOM；错误不会被当作缺失，已有任务不会重新 POST。 */
  public Optional<DrawingVerificationTask> start(
      ElectronicDrawingWorkContext scope, String requestedDrawing) {
    return execute(scope, requestedDrawing, null, null);
  }

  /** 显式重新获取以旧任务 ID 作并发条件；重复点击同一旧任务不会再次 POST。 */
  public Optional<DrawingVerificationTask> restart(
      ElectronicDrawingWorkContext scope, String requestedDrawing, Long expectedTaskId) {
    return restart(scope, requestedDrawing, expectedTaskId, null);
  }

  /** 页面重取时，旧工作区与旧任务在同一事务中退出本轮核算。重复请求不执行切换。 */
  Optional<DrawingVerificationTask> restart(
      ElectronicDrawingWorkContext scope, String requestedDrawing, Long expectedTaskId,
      Runnable onNewTask) {
    if (expectedTaskId == null || expectedTaskId <= 0)
      throw new IllegalArgumentException("重新获取必须提供当前取图任务编号");
    return execute(scope, requestedDrawing, expectedTaskId, onNewTask);
  }

  private Optional<DrawingVerificationTask> execute(
      ElectronicDrawingWorkContext scope, String requestedDrawing, Long expectedTaskId,
      Runnable onNewTask) {
    if (TransactionSynchronizationManager.isActualTransactionActive()) {
      throw new IllegalStateException("电子图库核验必须在报价写事务提交后发起");
    }
    Prepared prepared = transaction.execute(status -> {
      var next = prepare(scope, requestedDrawing, expectedTaskId);
      if (next != null && next.created() && onNewTask != null) onNewTask.run();
      return next;
    });
    if (prepared == null) return Optional.empty();
    if (!prepared.created()) return Optional.of(store.readableTask(prepared.task()));
    return Optional.of(request(scope, prepared.task(), expectedTaskId == null));
  }

  private DrawingVerificationTask request(
      ElectronicDrawingWorkContext scope, DrawingVerificationTask task, boolean useMonthly) {
    DrawingVerificationPayload payload;
    try {
      payload =
          client.verify(
              new DrawingVerificationClient.Query(
                  task.getDrawingNo(),
                  task.getRequestId(),
                  task.getId(),
                  task.getOaNo(),
                  task.getOaFormItemId(),
                  task.getAccountingMonth()));
    } catch (DrawingVerificationException failure) {
      if (failure.drawingNotFound(json)) {
        var next = Objects.requireNonNull(transaction.execute(status -> missing(scope, task, useMonthly)));
        return next.created() ? request(scope, next.task(), useMonthly) : next.task();
      }
      String code = failure.getCode() == DrawingVerificationException.Code.HTTP_ERROR
          && Integer.valueOf(400).equals(failure.getHttpStatus()) ? HTTP_400 : failure.getCode().name();
      transaction.executeWithoutResult(
          status -> tasks.failRequest(task.getId(), code, failure.getMessage(), now()));
      return tasks.selectById(task.getId());
    }
    // 保存失败向调用者报告；REQUESTING 留在库中，恢复时只读现状，不重发可能已经成功的 POST。
    DrawingVerificationTask saved;
    try {
      saved = Objects.requireNonNull(transaction.execute(status -> receive(scope, task, payload)));
    } catch (RuntimeException failure) {
      log.error(
          "drawing verification save failed: requestId={} localTaskId={} externalTaskId={}"
              + " exceptionType={}",
          task.getRequestId(),
          task.getId(),
          payload.summary().taskId(),
          failure.getClass().getSimpleName());
      throw new IllegalStateException("电子图库响应保存失败，请按原请求号核查，不要重复发起核验", failure);
    }
    log.info(
        "drawing verification committed: requestId={} localTaskId={} externalTaskId={} resultId={}"
            + " state={}",
        saved.getRequestId(),
        saved.getId(),
        saved.getExternalTaskId(),
        saved.getCurrentResultId(),
        saved.getTaskState());
    return saved;
  }

  // 在短事务内登记本次证据并占用唯一的后继任务。调用图库时不持有行锁。
  private Prepared missing(
      ElectronicDrawingWorkContext expected, DrawingVerificationTask request, boolean useMonthly) {
    items.selectForCostingWrite(request.getOaFormItemId());
    var task = tasks.selectForUpdate(request.getId());
    if (task.getActiveScopeKey() == null || !"REQUESTING".equals(task.getTaskState()))
      return new Prepared(task, false);
    if (!inputsStillMatch(expected, task)) {
      supersede(task);
      return new Prepared(tasks.selectById(task.getId()), false);
    }
    var item = items.selectById(task.getOaFormItemId());
    String model = primary(task) == null ? drawings.modelAfterMissing(expected, task.getDrawingNo(), item) : null;
    String message = model == null ? "未找到对应图纸，请在技术补录中上传 BOM 或参考成品 BOM。"
        : "档案图号未找到图纸，继续按报价型号查找。";
    if (tasks.failRequest(task.getId(), PLM_NOT_FOUND, message, now()) != 1)
      throw new OptimisticLockingFailureException("取图任务已变化，请刷新后继续");
    var saved = tasks.selectById(task.getId());
    if (model == null) return new Prepared(saved, false);
    supersede(saved);
    // 只有主图明确不存在才能用型号图。主动重取也要重新查型号图。
    return create(expected, model, snapshot(expected, item, model, task.getDrawingNo()),
        task.getActiveScopeKey(), useMonthly);
  }

  /** 页面读取只读持久状态；不核验、不改状态、不触发超时重试。 */
  public Optional<DrawingVerificationTask> current(ElectronicDrawingWorkContext scope) {
    return Optional.ofNullable(store.readableTask(activeRequest(scope)));
  }

  DrawingVerificationTask activeRequest(ElectronicDrawingWorkContext scope) {
    return tasks.findActive(scopeKey(scope));
  }

  /** 已有成功版本和价格准备都可能跳过取图。复用前同样检查当前产品，U9 BOM 仍优先。 */
  public String hierarchyProblem(OaFormItem item, String businessUnit, String month) {
    for (var saved : tasks.findActiveForItem(item.getId(), month, businessUnit)) {
      var task = store.readableTask(saved);
      if (!DrawingHierarchy.ERROR.equals(task.getErrorCode())) continue;
      // 原确认任务已经归档。范围和当前输入属于发起重取的活动请求，层级结论属于采用的明细。
      var scope = contexts.load(item.getId(), businessUnit, saved.getPriceOrgCode(), month);
      if (scopeKey(scope).equals(saved.getActiveScopeKey()) && inputsStillMatch(scope, saved)
          && !hasU9Bom(scope, item)) return task.getErrorMessage();
    }
    return null;
  }

  /** 已导入结果属于本单输入快照；续接匹配不重新取图，料品缺口留给组树校验。 */
  public Optional<DrawingVerificationTask> importedForContinuation(ElectronicDrawingWorkContext expected) {
    return transaction.execute(status -> {
      items.selectForCostingWrite(expected.oaFormItemId());
      var scope = reload(expected);
      var task = tasks.findActive(scopeKey(scope));
      if (task == null || !"RECEIVED".equals(task.getTaskState())
          || task.getCurrentResultId() == null
          || !Objects.equals(task.getCurrentResultId(), task.getConsumedResultId())
          || scope.sourceVersionId() == null) return Optional.empty();
      var source = versions.selectById(scope.sourceVersionId());
      var item = items.selectById(scope.oaFormItemId());
      if (source == null || !"DRAFT".equals(source.getVersionStatus())
          || !Objects.equals(source.getActiveFlag(), 1)
          || !Objects.equals(source.getPreparationId(), scope.preparationId())
          || !Objects.equals(source.getOaFormItemId(), scope.oaFormItemId())
          || !Objects.equals(source.getDrawingResultId(), task.getCurrentResultId())
          || !Objects.equals(source.getElectronicDrawingNo(), task.getDrawingNo())
          || !Objects.equals(source.getMaterialOrgCode(), scope.materialOrgCode())
          || !Objects.equals(source.getPeriodMonth(), scope.accountingMonth())
          // 已导入的版本按当时的图号和原报价行复核。料品档案暂缺不能导致重复取图。
          || !Objects.equals(task.getInputSnapshotJson(), snapshot(scope, item, task.getDrawingNo(), primary(task)))
          || hasU9Bom(scope, item)) return Optional.empty();
      return Optional.of(store.readableTask(task));
    });
  }

  private Prepared prepare(
      ElectronicDrawingWorkContext expected, String requestedDrawing, Long expectedTaskId) {
    items.selectForCostingWrite(expected.oaFormItemId());
    var scope = reload(expected);
    var item = items.selectById(scope.oaFormItemId());
    if (hasU9Bom(scope, item)) return null;
    String key = scopeKey(scope);
    DrawingVerificationTask existing = tasks.findActive(key);
    if (expectedTaskId != null && existing == null)
      throw new IllegalArgumentException("当前取图任务已变化，请刷新后重新获取");
    if (expectedTaskId != null && !Objects.equals(expectedTaskId, existing.getId()))
      return new Prepared(existing, false);
    // 备选成功、待确认、请求中或失败都要复用同一任务。只有显式重新获取才从档案开始。
    if (existing != null && primary(existing) != null && inputsStillMatch(scope, existing)) {
      String requested = ElectronicDrawingProductLookup.verificationDrawingNo(requestedDrawing);
      if (requested == null || existing.getDrawingNo().equalsIgnoreCase(requested)
          || primary(existing).equalsIgnoreCase(requested)) {
        if (expectedTaskId == null) return new Prepared(existing, false);
        requestedDrawing = primary(existing);
      }
    }
    String drawing = drawings.requireDrawing(scope, requestedDrawing);
    String snapshot = snapshot(scope, item, drawing, null);
    if (existing != null
        && snapshot.equals(existing.getInputSnapshotJson())
        && expectedTaskId == null) return new Prepared(existing, false);
    if (existing != null) supersede(existing);
    return create(scope, drawing, snapshot, key, expectedTaskId == null);
  }

  private Prepared create(ElectronicDrawingWorkContext scope, String drawing, String snapshot,
      String key, boolean useMonthly) {
    var source = useMonthly ? monthly.find(scope, drawing) : null;
    var task = new DrawingVerificationTask();
    task.setSourceSystem(source == null ? SOURCE_SYSTEM : MonthlyDrawingSource.SOURCE_SYSTEM);
    task.setRequestId(UUID.randomUUID().toString());
    task.setOaNo(scope.oaNo());
    task.setOaFormItemId(scope.oaFormItemId());
    task.setBusinessUnitType(scope.businessUnitType());
    task.setMaterialOrgCode(scope.materialOrgCode());
    task.setPriceOrgCode(scope.priceOrgCode());
    task.setAccountingMonth(scope.accountingMonth());
    task.setDrawingNo(drawing);
    task.setInputSnapshotJson(snapshot);
    task.setActiveScopeKey(key);
    task.setTaskState("REQUESTING");
    task.setConsumptionState("NOT_READY");
    task.setRowVersion(0);
    task.setCreatedAt(now());
    task.setUpdatedAt(task.getCreatedAt());
    tasks.insert(task);
    if (source != null) return new Prepared(monthly.attach(task, source), false);
    return new Prepared(task, true);
  }

  private DrawingVerificationTask receive(
      ElectronicDrawingWorkContext expected,
      DrawingVerificationTask requested,
      DrawingVerificationPayload payload) {
    items.selectForCostingWrite(requested.getOaFormItemId());
    DrawingVerificationTask task = tasks.selectById(requested.getId());
    if (task.getCurrentResultId() != null) return task;
    if (task.getActiveScopeKey() != null && !inputsStillMatch(expected, task)) {
      supersede(task);
      task = tasks.selectById(task.getId());
    }
    String state =
        task.getActiveScopeKey() == null
            ? "SUPERSEDED"
            : payload.summary().differenceCount() == 0 ? "RECEIVED" : "WAIT_REVIEW";
    store.append(task, DrawingVerificationStore.INITIAL, payload, null, state, now());
    return store.readableTask(tasks.selectById(task.getId()));
  }

  /** Read-only input identity check for technical BOM entry; no retry or task mutation. */
  public boolean matchesCurrentInputs(ElectronicDrawingWorkContext expected, DrawingVerificationTask task) {
    return inputsStillMatch(expected, task);
  }

  boolean inputsStillMatch(ElectronicDrawingWorkContext expected, DrawingVerificationTask task) {
    try {
      var scope = reload(expected);
      var item = items.selectById(scope.oaFormItemId());
      String primary = primary(task);
      String drawing = primary == null ? drawings.requireDrawing(scope, task.getDrawingNo())
          : drawings.modelAfterMissing(scope, primary, item);
      return drawing != null && drawing.equals(task.getDrawingNo())
          && task.getInputSnapshotJson().equals(snapshot(scope, item, drawing, primary));
    } catch (IllegalArgumentException | ElectronicDrawingSourceImportException changed) {
      return false;
    }
  }

  private void supersede(DrawingVerificationTask task) {
    if (tasks.supersede(task.getId(), task.getRowVersion(), now()) != 1) {
      throw new OptimisticLockingFailureException("电子图库任务已变化，请刷新后继续");
    }
  }

  boolean hasU9Bom(ElectronicDrawingWorkContext scope, OaFormItem item) {
    if (!QuoteProductIdentityUtils.hasFormalMaterialNo(item)) return false;
    var now = now();
    CurrentU9BomResult result =
        u9.read(
            new QuoteBomReadContext(
                scope.oaFormId(),
                scope.oaFormItemId(),
                scope.oaNo(),
                scope.accountingMonth(),
                scope.businessUnitType(),
                scope.quoteProductCode(),
                scope.productName(),
                scope.productSpec(),
                scope.productModel(),
                scope.priceOrgCode(),
                scope.materialOrgCode(),
                now.toLocalDate(),
                now));
    if (result == null
        || (result.status() != CurrentU9BomResult.Status.AVAILABLE
            && result.status() != CurrentU9BomResult.Status.NOT_FOUND)) {
      throw new IllegalStateException("U9 BOM 查询未确认缺失，不能发起电子图库核验");
    }
    return result.status() == CurrentU9BomResult.Status.AVAILABLE;
  }

  private ElectronicDrawingWorkContext reload(ElectronicDrawingWorkContext scope) {
    var current =
        contexts.load(
            scope.workflowId(),
            scope.businessUnitType(),
            scope.applicableOrgCode(),
            scope.accountingMonth());
    if (!Objects.equals(current.oaFormId(), scope.oaFormId())
        || !Objects.equals(current.oaFormItemId(), scope.oaFormItemId())
        || !Objects.equals(current.materialOrgCode(), scope.materialOrgCode())
        || !Objects.equals(current.priceOrgCode(), scope.priceOrgCode())
        || !Objects.equals(current.businessUnitType(), scope.businessUnitType())
        || !Objects.equals(current.accountingMonth(), scope.accountingMonth())) {
      throw new IllegalArgumentException("电子图库报价产品、月份或组织已变化");
    }
    return current;
  }

  private String scopeKey(ElectronicDrawingWorkContext scope) {
    return DrawingVerificationCodec.sha256(
        json.createArrayNode()
            .add(scope.oaFormItemId())
            .add(scope.businessUnitType())
            .add(scope.materialOrgCode())
            .add(scope.priceOrgCode())
            .add(scope.accountingMonth())
            .toString());
  }

  private String primary(DrawingVerificationTask task) {
    if (task.getInputSnapshotJson() == null) return null;
    try {
      return json.readTree(task.getInputSnapshotJson()).path("primaryDrawingNo").textValue();
    } catch (JsonProcessingException invalid) {
      throw new IllegalArgumentException("原取图依据无法读取，请重新获取图纸", invalid);
    }
  }

  private String snapshot(ElectronicDrawingWorkContext scope, OaFormItem item, String drawing, String primary) {
    try {
      return json.writeValueAsString(
          new Input(
              scope.oaNo(),
              scope.oaFormItemId(),
              scope.businessUnitType(),
              scope.materialOrgCode(),
              scope.priceOrgCode(),
              scope.accountingMonth(),
              item.getMaterialNo(),
              item.getSunlModel(),
              item.getSpec(),
              item.getCustomerDrawing(),
              item.getProductName(),
              drawing, primary));
    } catch (JsonProcessingException impossible) {
      throw new IllegalStateException("无法保存电子图库输入快照", impossible);
    }
  }

  private static LocalDateTime now() {
    return LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
  }

  private record Prepared(DrawingVerificationTask task, boolean created) {}

  private record Input(
      String oaNo,
      Long oaFormItemId,
      String businessUnitType,
      String materialOrgCode,
      String priceOrgCode,
      String accountingMonth,
      String materialNo,
      String model,
      String specification,
      String suppliedDrawingNo,
      String productName,
      String drawingNo,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String primaryDrawingNo) {}
}
