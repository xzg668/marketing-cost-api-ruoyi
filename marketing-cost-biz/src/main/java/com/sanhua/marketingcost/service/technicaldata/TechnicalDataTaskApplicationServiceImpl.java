package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.jjb.JjbVersionAccess;
import com.sanhua.marketingcost.security.BusinessUnitContext;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataModuleResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProductResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataWorkbenchPageResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataWorkbenchRowResponse;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.entity.SysUser;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.util.StringUtils;

@Service
public class TechnicalDataTaskApplicationServiceImpl
    implements TechnicalDataTaskApplicationService {
  @org.springframework.beans.factory.annotation.Autowired(required=false)
  private com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState pendingState;

  private static final Set<String> TASK_STATUSES = Set.of(
      "UNASSIGNED", "PENDING", "IN_PROGRESS", "PREPARED", "SUBMITTED", "RETURN_PENDING", "PARTIALLY_RETURNED", "APPROVED", "CANCELLED");

  private com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy oaWorkflowAccess;
  @org.springframework.beans.factory.annotation.Autowired
  public void setOaWorkflowAccess(com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy policy) { this.oaWorkflowAccess=policy; }
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.QuoteCostingWorkspaceService workspaces;

  private final TechnicalDataTaskRepository repository;
  private final TechnicalDataReadPolicy readPolicy;
  private final TechnicalDataModuleRequirementEvaluator requirementEvaluator;
  private final TechnicalDataSourceSnapshotFactory snapshotFactory;
  private final TransactionTemplate transactionTemplate;
  private final TechnicalDataQuoteSourceReader sourceReader;
  private final TechnicalDataAssigneeResolver assigneeResolver;
  private final TechnicalDataVersionContentCodec contentCodec;
  private final TechnicalDataOaDispatchService oaDispatch;
  private final com.sanhua.marketingcost.integration.oa.OaMessageCodec messageCodec;
  private final TechnicalDataRequirementRefreshService requirementRefresh;
  private final TechnicalDataPendingProductQuery pendingProducts;
  private final TechnicalDataPlateMaterialProfile plateMaterials;
  private final TechnicalDataSharedModuleQuery sharedSources;
  private final TechnicalDataOaRecipientRepository recipients;

  public TechnicalDataTaskApplicationServiceImpl(
      TechnicalDataTaskRepository repository,
      TechnicalDataModuleRequirementEvaluator requirementEvaluator,
      TechnicalDataSourceSnapshotFactory snapshotFactory,
      PlatformTransactionManager transactionManager,
      TechnicalDataQuoteSourceReader sourceReader,
      TechnicalDataAssigneeResolver assigneeResolver,
      TechnicalDataVersionContentCodec contentCodec, TechnicalDataOaDispatchService oaDispatch,
      com.sanhua.marketingcost.integration.oa.OaMessageCodec messageCodec,
      TechnicalDataRequirementRefreshService requirementRefresh, TechnicalDataPendingProductQuery pendingProducts,
      TechnicalDataReadPolicy readPolicy, TechnicalDataPlateMaterialProfile plateMaterials,
      TechnicalDataSharedModuleQuery sharedSources, TechnicalDataOaRecipientRepository recipients) {
    this.recipients = recipients;
    this.sharedSources = sharedSources;
    this.plateMaterials = plateMaterials;
    this.readPolicy=readPolicy;
    this.pendingProducts = pendingProducts;
    this.repository = repository;
    this.sourceReader = sourceReader;
    this.assigneeResolver = assigneeResolver;
    this.contentCodec = contentCodec;
    this.oaDispatch = oaDispatch;
    this.messageCodec = messageCodec;
    this.requirementRefresh = requirementRefresh;
    this.requirementEvaluator = requirementEvaluator;
    this.snapshotFactory = snapshotFactory;
    this.transactionTemplate = new TransactionTemplate(transactionManager);
    // 锁住产品后必须能读到前一批刚提交的模块；RR 的旧读视图会把它们误当作不存在。
    this.transactionTemplate.setIsolationLevel(org.springframework.transaction.TransactionDefinition.ISOLATION_READ_COMMITTED);
  }

  /** 月调价见机表可先于普通核算工作区存在。只在办理请求中创建工作区并执行真实来源检查。 */
  private TechnicalDataQuoteSourceReader.Source checkProductFeeRequest(JjbVersionAccess.Owned owned, String month) {
    var form = owned.form();
    var item = owned.item();
    var workspace = workspaces.lockOrCreate(form.getOaNo(), item.getId(), owned.version().getProductCode(),
        month, owned.businessUnit());
    if (!Objects.equals(workspace.getOaNo(), form.getOaNo())
        || !Objects.equals(workspace.getBusinessUnitType(), owned.businessUnit())) {
      throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "本产品核算工作区范围已变化");
    }
    var source = sourceReader.check(form, item, month, workspace);
    if (workspace.getLastCheckedAt() == null) {
      workspace.setLastCheckedAt(source.check().checkedAt());
      workspaces.update(workspace, workspace.getLockVersion());
    }
    return source;
  }

  @Override
  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void requestProductFees(JjbVersionAccess.Owned owned, String month, TechnicalDataActor actor) {
    requireActor(actor);
    if (!actor.canPublish() || !actor.canAccessForm(owned.form().getId())) {
      throw forbidden("无权发起本产品的费用补录");
    }
    if (!Objects.equals(month, owned.version().getPricingMonth())) throw invalid("费用所属核算月份已变化");
    long itemId = owned.item().getId();
    var source = checkProductFeeRequest(owned, month);
    var profile = source.check().modules().stream().filter(row -> "PROFILE".equals(row.moduleType()))
        .findFirst().orElseThrow(() -> invalid("本产品缺少产品资料检查结果"));
    if (!TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(profile.reasonCode())) {
      if (!JjbProductFeeEntry.publicProfile(profile.availability(), profile.reasonCode())) {
        throw invalid("本次费用只能独立补录在公共产品资料上，请在原技术任务核实：" + profile.reason());
      }
      profile = new TechnicalDataModuleRequirement("PROFILE", true, TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES,
          "见机表申请补录新品单件费用", TechnicalDataAvailability.MISSING,
          "JJB_PRODUCT_FEES:" + itemId + ":" + month, profile.checkedAt());
    }
    var task = repository.lockActiveTask(itemId, month).orElse(null);
    if (task == null) {
      task = repository.upsertActiveTask(newTask(UUID.randomUUID().toString(), month, null, source.product(), null, actor));
      var product = repository.upsertActiveProduct(newProduct(task, source.product(), snapshotFactory.create(source.product())));
      if (!Objects.equals(product.getTaskId(), task.getId())) throw invalid("本产品活动补录任务已变化");
      for (var row : source.check().modules()) {
        repository.upsertModule(newModule(product, "PROFILE".equals(row.moduleType()) ? profile : row));
      }
    } else {
      requireSameContext(task, source.product());
      var product = repository.findProducts(task.getId()).stream()
          .filter(row -> Objects.equals(row.getOaFormItemId(), itemId) && Objects.equals(row.getAccountingMonth(), month))
          .findFirst().orElseThrow(() -> invalid("当前任务中没有本月报价产品"));
      var module = repository.findModules(product.getId()).stream().filter(row -> "PROFILE".equals(row.getModuleType()))
          .findFirst().orElseThrow(() -> invalid("当前任务缺少产品资料模块"));
      if (!TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(module.getRequirementReasonCode())) {
        String restriction = JjbProductFeeEntry.appendRestriction(task, module);
        if (restriction != null) throw invalid(restriction);
        requirementRefresh.refresh(task, List.of(profile));
        var updated = repository.findModules(product.getId()).stream().anyMatch(row ->
            "PROFILE".equals(row.getModuleType()) && Integer.valueOf(1).equals(row.getRequiredFlag())
                && TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(row.getRequirementReasonCode()));
        if (!updated) throw invalid("原技术任务当前不能追加产品资料，请先完成原任务办理");
      }
    }
    var saved = sourceReader.recheck(itemId, month);
    if (saved.modules().stream().noneMatch(row -> "PROFILE".equals(row.moduleType()) && row.required()
        && TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(row.reasonCode()))) {
      throw invalid("产品资料需求已变化，请刷新见机表后核实");
    }
  }

  @Override
  public TechnicalDataTaskResponse startAdminEntry(Long itemId, String accountingMonth, TechnicalDataActor actor) {
    requireActor(actor);
    if (!actor.admin() || actor.oaSession()) throw forbidden("只有管理员可以直接补录未分派产品");
    return transactionTemplate.execute(status -> {
      // 打开填写页复用已确认检查；不在此重新准备 BOM 或逐项取价。
      var source = sourceReader.readChecked(itemId, accountingMonth);
      if (!actor.canAccessForm(source.product().oaFormId())) throw forbidden("无权访问该报价范围的单据");
      oaWorkflowAccess.requireCosting(source.product().oaFormId());
      oaWorkflowAccess.requireItemOpen(source.product().oaFormId(), itemId);
      var task = repository.lockActiveTask(itemId, accountingMonth).orElse(null);
      if (task != null) {
        requireSameContext(task, source.product());
        if (!accountingMonth.equals(task.getAccountingMonth())) requireSupplementGap(source);
        if (!actor.canFillUnassigned(task)) throw forbidden("产品已分派或已提交，管理员不能直接补录");
        if (!source.facts().isEmpty()) {
          var refreshed = source.facts().stream().map(f -> f.moduleType().name()).collect(java.util.stream.Collectors.toSet());
          requirementRefresh.refresh(task, source.check().modules().stream().filter(m -> refreshed.contains(m.moduleType())).toList());
        }
        return assemble(task, actor);
      }
      requireSupplementGap(source);
      task = repository.upsertActiveTask(newTask(UUID.randomUUID().toString(), accountingMonth,
          null, source.product(), null, actor));
      if (!actor.canFillUnassigned(task)) throw forbidden("产品已分派，请刷新后查看");
      var snapshot = snapshotFactory.create(source.product());
      var product = repository.upsertActiveProduct(newProduct(task, source.product(), snapshot));
      if (!Objects.equals(product.getTaskId(), task.getId())) throw error(
          TechnicalDataTaskErrorCode.ACTIVE_PRODUCT_CONFLICT, "产品已有活动补录任务");
      for (var requirement : source.check().modules()) repository.upsertModule(newModule(product, requirement));
      return assemble(task, actor);
    });
  }

  @Override
  public TechnicalDataTaskPublishResponse publish(
      TechnicalDataTaskPublishRequest request, TechnicalDataActor actor) {
    // 仅准备事务可在并发冲突后重试；OA 写调用始终在提交事务外且只发送一次。
    TechnicalDataTaskPublishResponse prepared = Objects.requireNonNull(
        transactionTemplate.execute(status -> publishInTransaction(request, actor)));
    var batch = oaDispatch.deliver(prepared.batchId());
    return new TechnicalDataTaskPublishResponse(prepared.requestId(), prepared.items().stream()
        .map(item -> new TechnicalDataTaskPublishResponse.Item(item.oaFormItemId(), item.action(),
            detail(item.task().id(), actor))).toList(), batch.id(), batch.result());
  }

  private TechnicalDataTaskPublishResponse publishInTransaction(
      TechnicalDataTaskPublishRequest request, TechnicalDataActor actor) {
    requireActor(actor);
    if (!actor.canPublish()) throw forbidden("当前用户无权发布技术资料任务");
    if (actor.oaSession()) throw forbidden("OA 协作会话不能分派产品");
    Command command = normalize(request);
    String fingerprint = messageCodec.canonicalHash(request);
    var replay = oaDispatch.replay(command.requestId(), fingerprint, actor);
    if (replay != null) {
      var items = oaDispatch.taskIds(replay.id()).stream().map(id -> {
        var task = repository.findTask(id).orElseThrow();
        return new TechnicalDataTaskPublishResponse.Item(task.getOaFormItemId(), "REPLAY", assemble(task, actor));
      }).toList();
      return new TechnicalDataTaskPublishResponse(command.requestId(), items, replay.id(), replay.result());
    }
    List<TechnicalDataTaskPublishResponse.Item> results = new ArrayList<>();
    var selected = prepareProducts(command, request.getCheckFingerprints(), actor, null, results);
    String batchId = oaDispatch.prepare(selected, command.plan(),
        command.requestId(), fingerprint, actor);
    return new TechnicalDataTaskPublishResponse(command.requestId(), results, batchId, null);
  }

  /** 与首次分派共用真实来源、草稿和业务权限检查。追加只准备未分派行，不再次发送分派。 */
  @Override
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public List<QuoteTechTask> prepareReturnProducts(long formId, String month, long assigneeId, String requestId,
      java.util.Map<Long, String> checks, TechnicalDataActor actor) {
    if (actor == null || !actor.canPublish() || actor.oaSession() || !actor.canAccessForm(formId))
      throw forbidden("无权追加本单补录产品");
    var command = new Command(requestId, dispatchMonths(checks.keySet(), month, null),
        TechnicalDataDispatchPlan.individual(assigneeId, null), null);
    return prepareProducts(command, checks, actor, formId, null);
  }

  private List<QuoteTechTask> prepareProducts(Command command, java.util.Map<Long, String> checks,
      TechnicalDataActor actor, Long returnFormId, List<TechnicalDataTaskPublishResponse.Item> results) {
    Map<Long, SysUser> assignees = new LinkedHashMap<>();
    for (long itemId : command.productMonths().keySet()) {
      assignees.computeIfAbsent(command.plan().owner(itemId), assigneeResolver::resolve);
    }
    List<QuoteTechTask> selected = new ArrayList<>();
    // 一个本地事务：某项归属或数据校验失败时整批回滚，调用方不会遇到半批成功。
    for (var entry : command.productMonths().entrySet()) {
      long itemId = entry.getKey();
      SysUser assignee = assignees.get(command.plan().owner(itemId));
      String month = entry.getValue();
      var source = sourceReader.lockAndRead(itemId, month);
      if (!actor.canAccessForm(source.product().oaFormId())) throw forbidden("无权访问该报价范围的单据");
      if (returnFormId != null && !returnFormId.equals(source.product().oaFormId()))
        throw invalid("只能追加同一张 OA 单的产品");
      oaWorkflowAccess.requireOaHandling(source.product().oaFormId());
      requireCurrentCheck(checks.get(itemId), source, returnFormId == null ? "分派" : "追加");
      boolean redispatch = command.plan().redispatchRecipients().containsKey(itemId);
      if (!redispatch) requireSupplementGap(source);
      QuoteTechTask task = repository.lockActiveTask(itemId, month).orElse(null);
      if (returnFormId != null && task != null && (!month.equals(task.getAccountingMonth())
          || !"UNASSIGNED".equals(task.getTaskStatus()) || task.getAssigneeUserId() != null))
        throw invalid("只能追加本月尚未分派的产品，请刷新后重新选择");
      String action = task == null ? "CREATED" : "REUSED";
      if (redispatch) {
        if (task == null || !month.equals(task.getAccountingMonth()))
          throw invalid("原补录任务或核算月份已变化，请刷新后重新选择");
        requireSameContext(task, source.product());
        if (!actor.canCoordinateTask(task)) throw forbidden("无权重新分派该产品");
        oaWorkflowAccess.requireItemOpen(task.getOaFormId(), itemId);
        // 交接原工作范围和草稿，不按本次查缺结果重建已填写的模块。
        action = Objects.equals(task.getAssigneeUserId(), assignee.getUserId()) ? "REDISPATCHED" : "REASSIGNED";
      } else if (task == null) {
        task = repository.upsertActiveTask(newTask(
            command.requestId(), month, command.dueAt(), source.product(), assignee, actor));
        requireSameAssignment(task, command, source.product());
        var snapshot = snapshotFactory.create(source.product());
        QuoteTechProduct product = repository.upsertActiveProduct(newProduct(task, source.product(), snapshot));
        if (!Objects.equals(product.getTaskId(), task.getId())
            || !Objects.equals(product.getSourceFingerprint(), snapshot.fingerprint())) {
          throw error(TechnicalDataTaskErrorCode.ACTIVE_PRODUCT_CONFLICT, "产品行已被其他活动任务占用");
        }
        for (var requirement : requirementEvaluator.evaluate(source.facts())) {
          repository.upsertModule(newModule(product, requirement));
        }
      } else {
        requireSameContext(task, source.product());
        requirementRefresh.refresh(task, source.check().modules());
        if ("UNASSIGNED".equals(task.getTaskStatus()) && task.getAssigneeUserId() == null) {
          if (repository.assignUnassignedTask(
              task.getId(), task.getTaskVersion(), assignee.getUserId(), displayName(assignee),
              command.requestId(), command.dueAt(), actor.userId()) != 1) {
            throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "产品补录任务已被其他人分派，请刷新后重试");
          }
          task = repository.findTask(task.getId()).orElseThrow();
          action = "ASSIGNED";
        } else {
          boolean additional = repository.findProducts(task.getId()).stream()
              .flatMap(product -> repository.findModules(product.getId()).stream())
              .anyMatch(module -> Integer.valueOf(1).equals(module.getRequiredFlag())
                  && module.getAssigneeUserId() == null && module.getCurrentVersionId() == null
                  && "PENDING".equals(module.getModuleStatus()) && "MISSING".equals(module.getSourceAvailability())
                  && Integer.valueOf(0).equals(module.getOaEditAllowed()));
          if (!additional) requireSameAssignment(task, command, source.product());
        }
      }
      selected.add(task);
      if (results != null) results.add(new TechnicalDataTaskPublishResponse.Item(itemId, action,
          assemble(repository.findTask(task.getId()).orElseThrow(), actor)));
    }
    if(pendingState!=null) for(var task:selected) pendingState.changed(new TechnicalDataPendingState.Change(
        java.util.Set.copyOf(TechnicalDataModuleType.orderedCodes()),task.getBusinessUnitType(),
        repository.findProducts(task.getId()).stream().map(QuoteTechProduct::getMaterialNo).filter(java.util.Objects::nonNull).collect(java.util.stream.Collectors.toSet()),java.util.Set.of()));
    return selected;
  }

  @Override
  @Transactional(readOnly = true)
  public TechnicalDataWorkbenchPageResponse workbench(
      int current,
      int size,
      String taskStatus,
      String accountingMonth,
      String keyword,
      String oaNo,
      TechnicalDataActor actor) {
    return workbench(current,size,taskStatus,accountingMonth,keyword,oaNo,null,actor);
  }

  @Override
  @Transactional(readOnly = true)
  public TechnicalDataWorkbenchPageResponse workbenchFromCosting(int current, int size, String taskStatus,
      String accountingMonth, String keyword, String oaNo, long returnItemId, TechnicalDataActor actor) {
    requireActor(actor);
    if (!actor.canViewSupplementOverview() || !StringUtils.hasText(oaNo) || !StringUtils.hasText(accountingMonth)
        || !pendingProducts.matchesCostingItem(oaNo, returnItemId, accountingMonth)) {
      return workbench(current, size, taskStatus, accountingMonth, keyword, oaNo, returnItemId, actor);
    }
    var page = workbench(current, size, taskStatus, accountingMonth, keyword, oaNo, actor);
    return new TechnicalDataWorkbenchPageResponse(page.total(), page.current(), page.size(),
        page.canViewSupplementOverview(), page.summary(), page.records(), returnItemId);
  }

  @Override @Transactional(readOnly=true)
  public TechnicalDataWorkbenchPageResponse workbench(int current,int size,String taskStatus,String accountingMonth,
      String keyword,String oaNo,Long itemId,TechnicalDataActor actor) {
    requireActor(actor);
    if(itemId!=null && (itemId<=0 || !StringUtils.hasText(oaNo) || !StringUtils.hasText(accountingMonth)))
      throw invalid("定位产品必须提供有效产品ID、报价单和核算月份");
    if (!actor.technician() && !actor.canEdit() && !actor.canViewSupplementOverview()) throw forbidden("当前用户无权查看技术资料工作台");
    if (actor.oaSession()) throw forbidden("OA 协作会话只能查看当前单据的任务");
    if (current <= 0) throw invalid("current必须大于0");
    if (size <= 0 || size > 100) throw invalid("size必须在1到100之间");
    oaNo = text("oaNo", oaNo, 128, false);
    String status = normalizeStatus(taskStatus);
    String month = StringUtils.hasText(accountingMonth) ? month(accountingMonth) : null;
    String search = text("keyword", keyword, 255, false);
    String accessMode = actor.admin() ? "ALL" : actor.canViewSupplementOverview() ? "FINANCE" : "ASSIGNEE";
    String businessUnitType = BusinessUnitContext.getCurrentBusinessUnitType();
    if ("FINANCE".equals(accessMode) && businessUnitType == null) throw forbidden("未确定当前业务单元");
    int offset = (current - 1) * size;
    boolean includePending = status == null || "UNASSIGNED".equals(status);
    var pendingPage = pendingProducts.readPage(accessMode, businessUnitType, month, search, oaNo,
        offset, includePending ? size : 0, itemId);
    long unassigned = pendingPage.total();
    long pendingCount = status == null || "UNASSIGNED".equals(status) ? unassigned : 0;
    long taskCount = countWorkbenchProducts(accessMode, actor.userId(), businessUnitType, status, month, search, oaNo, itemId);
    long total = pendingCount + taskCount;
    List<TechnicalDataWorkbenchRowResponse> records = new ArrayList<>();
    if (includePending) records.addAll(pendingPage.records());
    int taskOffset = (int) Math.max(0, offset - pendingCount);
    List<QuoteTechProduct> products = records.size() == size || taskCount == 0 ? List.of()
        : pageWorkbenchProducts(accessMode, actor.userId(), businessUnitType,
            status, month, search, oaNo, itemId, taskOffset, size - records.size());
    Map<Long, QuoteTechTask> tasks = repository.findTasks(products.stream()
            .map(QuoteTechProduct::getTaskId).distinct().toList()).stream()
        .collect(Collectors.toMap(QuoteTechTask::getId, Function.identity()));
    Map<Long, TechnicalDataProductResponse> responses = assembleProducts(products, actor);
    Map<Long, List<QuoteTechModule>> modules = repository.findModules(products.stream().map(QuoteTechProduct::getId).toList())
        .stream().collect(Collectors.groupingBy(QuoteTechModule::getProductId));
    var currentPeople = recipients.currentByTask(tasks.values().stream()
        .filter(task -> actor.canEdit() || actor.canCoordinateTask(task)).map(QuoteTechTask::getId).toList());
    records.addAll(products.stream()
        .map(product -> {
          QuoteTechTask task = tasks.get(product.getTaskId());
          if (task == null) {
            throw error(
                TechnicalDataTaskErrorCode.PERSISTENCE_CONFLICT,
                "产品关联的技术资料任务不存在：" + product.getTaskId());
          }
          // 定位页使用所查核算月执行缺口检查；打开已保存资料始终使用原任务和产品 ID。
          var productModules = modules.getOrDefault(product.getId(), List.of());
          var people = currentPeople.getOrDefault(task.getId(), List.of());
          return new TechnicalDataWorkbenchRowResponse(
              task.getId(), task.getTaskNo(), task.getOaNo(), month == null ? task.getAccountingMonth() : month,
              task.getAssigneeUserId(), task.getAssigneeName(), visibleTaskStatus(task, List.of(responses.get(product.getId())), actor),
              task.getTaskVersion(), task.getReviewRound(), task.getDueAt(),
              actor.assignedModules(task, productModules),
              productModules.stream()
                  .filter(module -> actor.canEditModule(task, module)).map(QuoteTechModule::getModuleType).toList(),
              responses.get(product.getId()), null, task.getSourceSystem(),
              actor.canCoordinateTask(task) ? TechnicalDataRedispatch.openRecipient(task, product, productModules, people) : null,
              TechnicalMakePartCorrection.forTask(task, productModules, people, actor) != null);
        })
        .toList());
    // 统计遵循月份、关键字和权限范围，不受当前页或状态筛选影响。
    long allTasks = countWorkbenchProducts(accessMode, actor.userId(), businessUnitType, null, month, search, oaNo, itemId);
    long unassignedTasks = countWorkbenchProducts(
        accessMode, actor.userId(), businessUnitType, "UNASSIGNED", month, search, oaNo, itemId);
    long pending = unassigned + unassignedTasks;
    for (String pendingStatus : List.of("PENDING", "IN_PROGRESS", "RETURN_PENDING", "PARTIALLY_RETURNED")) {
      pending += countWorkbenchProducts(accessMode, actor.userId(), businessUnitType, pendingStatus, month, search, oaNo, itemId);
    }
    long submitting = countWorkbenchProducts(accessMode, actor.userId(), businessUnitType, "PREPARED", month, search, oaNo, itemId);
    long submitted = countWorkbenchProducts(accessMode, actor.userId(), businessUnitType, "SUBMITTED", month, search, oaNo, itemId);
    var summary = new TechnicalDataWorkbenchPageResponse.Summary(
        allTasks + unassigned, pending, submitting, submitted, unassigned + unassignedTasks);
    return new TechnicalDataWorkbenchPageResponse(total, current, size, actor.canViewSupplementOverview(), summary, records, null);
  }

  private long countWorkbenchProducts(String mode,Long actor,String unit,String status,String month,String search,String oaNo,Long itemId) {
    return itemId==null?repository.countAccessibleProducts(mode,actor,unit,status,month,search,oaNo)
        :repository.countAccessibleProducts(mode,actor,unit,status,month,search,oaNo,itemId);
  }
  private List<QuoteTechProduct> pageWorkbenchProducts(String mode,Long actor,String unit,String status,String month,String search,String oaNo,Long itemId,int offset,int size) {
    return itemId==null?repository.findAccessibleProductPage(mode,actor,unit,status,month,search,oaNo,offset,size)
        :repository.findAccessibleProductPage(mode,actor,unit,status,month,search,oaNo,itemId,offset,size);
  }

  @Override
  @Transactional(readOnly = true)
  public TechnicalDataTaskResponse detail(Long taskId, TechnicalDataActor actor) {
    requireActor(actor);
    if (taskId == null || taskId <= 0) throw invalid("taskId必须大于0");
    QuoteTechTask task = repository.findTask(taskId)
        .orElseThrow(() -> error(TechnicalDataTaskErrorCode.TASK_NOT_FOUND, "技术资料任务不存在"));
    var modules = repository.findModules(repository.findProducts(taskId).stream()
        .map(QuoteTechProduct::getId).toList());
    if (!actor.canReadTask(task, modules)) throw forbidden("只能查看本人参与或本人审核的技术资料任务");
    return assemble(task, actor);
  }

  private QuoteTechTask newTask(
      String requestId,
      String accountingMonth,
      LocalDateTime dueAt,
      TechnicalDataProductSource source,
      SysUser assignee,
      TechnicalDataActor actor) {
    QuoteTechTask task = new QuoteTechTask();
    task.setTaskNo("TD-" + accountingMonth.replace("-", "") + "-"
        + source.oaFormItemId() + "-" + UUID.randomUUID().toString().substring(0, 8));
    task.setOaFormId(source.oaFormId());
    task.setOaFormItemId(source.oaFormItemId());
    task.setOaNo(source.oaNo());
    task.setAccountingMonth(accountingMonth);
    task.setBusinessUnitType(source.businessUnitType());
    task.setApplicableOrgCode(source.applicableOrgCode());
    task.setAssigneeUserId(assignee == null ? null : assignee.getUserId());
    task.setAssigneeName(assignee == null ? null : displayName(assignee));
    task.setTaskStatus(assignee == null ? "UNASSIGNED" : "PENDING");
    task.setTaskVersion(0);
    task.setReviewRound(0);
    task.setReviewStatus("NOT_STARTED");
    task.setSourceSystem("QUOTE");
    task.setSourceRequestId(requestId);
    task.setDueAt(dueAt);
    task.setActiveFlag(1);
    task.setActiveLockKey(QuoteTechnicalDataPersistenceServiceImpl.taskActiveLockKey(
        source.oaFormItemId(), accountingMonth));
    task.setCreatedBy(actor.userId());
    task.setUpdatedBy(actor.userId());
    return task;
  }

  private String displayName(SysUser user) {
    return StringUtils.hasText(user.getNickName()) ? user.getNickName() : user.getUserName();
  }

  private QuoteTechProduct newProduct(
      QuoteTechTask task, TechnicalDataProductSource source,
      TechnicalDataSourceSnapshotFactory.Snapshot snapshot) {
    QuoteTechProduct product = new QuoteTechProduct();
    product.setTaskId(task.getId());
    product.setContentSchemaVersion(2);
    product.setOaFormItemId(source.oaFormItemId());
    product.setLevelNo(source.levelNo() == null ? 1 : source.levelNo());
    product.setMaterialNo(source.materialNo());
    product.setProductName(source.productName());
    product.setSourceModel(source.sourceModel());
    product.setSourceSpec(source.sourceSpec());
    product.setQuoteNo(source.oaNo());
    product.setAccountingMonth(task.getAccountingMonth());
    product.setSourceSnapshotJson(snapshot.json());
    product.setSourceFingerprint(snapshot.fingerprint());
    product.setProductStatus("PENDING");
    product.setActiveFlag(1);
    product.setActiveLockKey(QuoteTechnicalDataPersistenceServiceImpl.productActiveLockKey(
        source.oaFormItemId(), task.getAccountingMonth()));
    product.setRowVersion(0);
    return product;
  }

  private QuoteTechModule newModule(
      QuoteTechProduct product, TechnicalDataModuleRequirement requirement) {
    QuoteTechModule module = new QuoteTechModule();
    module.setProductId(product.getId());
    module.setModuleType(requirement.moduleType());
    module.setRequiredFlag(requirement.required() ? 1 : 0);
    module.setRequirementReasonCode(requirement.reasonCode());
    module.setRequirementReason(requirement.reason());
    module.setSourceAvailability(requirement.availability().name());
    module.setSourceReference(requirement.sourceReference());
    module.setSourceCheckedAt(requirement.checkedAt());
    module.setEntryMode("NONE");
    module.setModuleStatus(requirement.availability() == TechnicalDataAvailability.AVAILABLE
        ? "NOT_REQUIRED" : "PENDING");
    module.setRowVersion(0);
    return module;
  }

  private Command normalize(TechnicalDataTaskPublishRequest request) {
    if (request == null) throw invalid("请求不能为空");
    if (!request.getUnknownFields().isEmpty()) {
      throw invalid("请求包含来源只读字段或未知字段：" + String.join(",", request.getUnknownFields().keySet()));
    }
    List<Long> itemIds = request.getOaFormItemIds();
    if (itemIds == null || itemIds.isEmpty() || itemIds.size() > 1000) {
      throw invalid("oaFormItemIds必须包含1至1000个产品行");
    }
    itemIds.forEach(id -> positive("oaFormItemId", id));
    if (itemIds.stream().distinct().count() != itemIds.size()) throw invalid("产品行不能重复勾选");
    if (request.getCheckFingerprints() == null || !request.getCheckFingerprints().keySet().equals(Set.copyOf(itemIds))
        || request.getCheckFingerprints().values().stream().anyMatch(value -> value == null || !value.matches("[a-f0-9]{64}"))) {
      throw invalid("每个产品须携带本次来源检查版本，请先检查资料缺口");
    }
    return new Command(text("requestId", request.getRequestId(), 128, true),
        dispatchMonths(Set.copyOf(itemIds), request.getAccountingMonth(), request.getProductAccountingMonths()),
        TechnicalDataDispatchPlan.from(request, itemIds), request.getDueAt());
  }

  // 单月和跨月统一按明细 ID 升序加锁，避免同一批产品因勾选顺序不同而互相等待。
  private SortedMap<Long, String> dispatchMonths(Set<Long> itemIds, String batchMonth, Map<Long, String> perItem) {
    SortedMap<Long, String> months = new TreeMap<>();
    if (perItem == null) {
      String value = month(batchMonth);
      itemIds.forEach(id -> months.put(id, value));
    } else {
      if (batchMonth != null || !perItem.keySet().equals(itemIds)) {
        throw invalid("请只为每个勾选的产品提供一个核算月份，不能同时指定整批月份");
      }
      perItem.forEach((id, value) -> months.put(id, month(value)));
    }
    return months;
  }


  private void requireCurrentCheck(
      String expectedFingerprint,
      TechnicalDataQuoteSourceReader.Source source,
      String action) {
    if (!Objects.equals(expectedFingerprint, source.check().fingerprint())) {
      throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT,
          "产品 " + source.product().oaFormItemId() + " 的来源或缺口已变化，请重新检查后再" + action);
    }
  }

  private void requireSupplementGap(TechnicalDataQuoteSourceReader.Source source) {
    if (source.check().modules().stream().noneMatch(TechnicalDataModuleRequirement::required)) {
      throw invalid("产品 " + source.product().oaFormItemId() + " 没有已确认的补录缺口，无需分派或办理");
    }
  }

  private void requireSameContext(QuoteTechTask task, TechnicalDataProductSource source) {
    if (!Objects.equals(task.getOaFormId(), source.oaFormId())
        || !Objects.equals(task.getOaFormItemId(), source.oaFormItemId())
        || !Objects.equals(task.getBusinessUnitType(), source.businessUnitType())
        || !Objects.equals(task.getApplicableOrgCode(), source.applicableOrgCode())) {
      throw error(TechnicalDataTaskErrorCode.ACTIVE_PRODUCT_CONFLICT, "活动任务与产品业务上下文不一致");
    }
  }

  private void requireSameAssignment(
      QuoteTechTask task, Command command, TechnicalDataProductSource source) {
    requireSameContext(task, source);
    if (!Objects.equals(task.getAssigneeUserId(), command.plan().owner(source.oaFormItemId()))) {
      throw error(TechnicalDataTaskErrorCode.ACTIVE_PRODUCT_CONFLICT,
          "产品 " + source.oaFormItemId() + " 已分派给 " + task.getAssigneeName() + "，请在原任务中办理改派");
    }
  }

  @Override
  public TechnicalDataTaskResponse submittedDetail(com.sanhua.marketingcost.entity.QuoteTechSubmission submission,
      TechnicalDataActor actor) {
    var task=repository.findStoredTask(submission.getTaskId()).orElseThrow();
    if (submission.getContentSnapshotJson() != null) {
      task.setAccountingMonth(messageCodec.read(submission.getContentSnapshotJson())
          .path("accountingMonth").asText(task.getAccountingMonth()));
    }
    if (!actor.canReadTask(task,repository.findModules(submission.getProductId()))
        || submission.getSentAt()==null) throw forbidden("只能查看已提交的资料");
    return assemble(task,actor,submission);
  }

  private TechnicalDataTaskResponse assemble(QuoteTechTask task, TechnicalDataActor actor) {
    return assemble(task,actor,null);
  }

  private TechnicalDataTaskResponse assemble(QuoteTechTask task, TechnicalDataActor actor,
      com.sanhua.marketingcost.entity.QuoteTechSubmission submission) {
    List<QuoteTechProduct> products = repository.findProducts(task.getId());
    if (submission != null) products.forEach(product -> product.setAccountingMonth(task.getAccountingMonth()));
    Map<Long, TechnicalDataProductResponse> responses = assembleProducts(products, actor, submission);
    List<TechnicalDataProductResponse> productResponses = products.stream()
        .map(product -> responses.get(product.getId()))
        .toList();
    return new TechnicalDataTaskResponse(
        task.getId(), task.getTaskNo(), task.getOaFormId(), task.getOaNo(),
        task.getAccountingMonth(), task.getBusinessUnitType(), task.getApplicableOrgCode(),
        task.getAssigneeUserId(), task.getAssigneeName(), visibleTaskStatus(task, productResponses, actor), task.getTaskVersion(),
        task.getReviewRound(), task.getReviewStatus(), task.getSourceSystem(),
        task.getSourceRequestId(), task.getExternalSystem(), task.getExternalTaskId(),
        task.getExternalTaskStatus(), task.getExternalCallbackSeq(), task.getExternalLastSyncAt(),
        task.getExternalRetryCount(), task.getExternalNextRetryAt(), task.getExternalLastError(),
        task.getDueAt(),
        task.getSubmissionFingerprint(), task.getSubmittedAt(),
        task.getCreatedAt(), task.getUpdatedAt(), productResponses);
  }

  private Map<Long, TechnicalDataProductResponse> assembleProducts(
      List<QuoteTechProduct> products, TechnicalDataActor actor) {
    return assembleProducts(products,actor,null);
  }

  private Map<Long, TechnicalDataProductResponse> assembleProducts(
      List<QuoteTechProduct> products, TechnicalDataActor actor,
      com.sanhua.marketingcost.entity.QuoteTechSubmission submission) {
    Set<String> submittedTypes=new java.util.HashSet<>();
    if (submission!=null) messageCodec.read(submission.getModuleTypesJson()).forEach(node -> submittedTypes.add(node.asText()));
    var modulesByProduct = repository.findModules(products.stream().map(QuoteTechProduct::getId).toList())
        .stream().collect(Collectors.groupingBy(QuoteTechModule::getProductId));
    var currentDrawings = submission == null
        ? pendingProducts.currentDrawingSources(products.stream().map(QuoteTechProduct::getId).toList())
        : Map.<Long, Long>of();
    var editableProfiles = products.stream().filter(product -> submission == null
        && Integer.valueOf(2).equals(product.getContentSchemaVersion())
        && modulesByProduct.getOrDefault(product.getId(), List.of()).stream().anyMatch(module ->
            "PROFILE".equals(module.getModuleType()) && Integer.valueOf(1).equals(module.getRequiredFlag())
                && !TechnicalDataSharedModules.isRequestedFeeModule(module)
                && (readPolicy.ownsDraft(module, actor) || readPolicy.canTryAssigned(module, actor))
                && !Set.of("FROZEN", "SUBMITTED", "APPROVED").contains(module.getModuleStatus()))).toList();
    var plateDecisions = plateMaterials.current(editableProfiles);
    Map<Long,TechnicalDataProductResponse> result=new LinkedHashMap<>();
    for (var product:products) {
      var modules=modulesByProduct.getOrDefault(product.getId(), List.of()).stream()
          .filter(module -> submission==null || submittedTypes.contains(module.getModuleType())).toList();
      Map<String,QuoteTechDataVersion> visible=new LinkedHashMap<>();
      for (var module:modules) {
        Long id=submission==null ? readPolicy.readVersion(product,module,actor,null) : submission.getTechnicalVersionId();
        if (submission!=null) readPolicy.projectReadOnly(module,id);
        if (id!=null) {
          var versions=repository.findVersions(List.of(id));
          if (versions.isEmpty() || !Objects.equals(versions.getFirst().getProductId(),product.getId())) {
            throw error(TechnicalDataTaskErrorCode.PERSISTENCE_CONFLICT,"模块版本不存在或不属于当前产品");
          }
          visible.put(module.getModuleType(),versions.getFirst());
        }
      }
      var profileVersion=visible.get("PROFILE");
      var requirements = modules.stream().map(module -> new TechnicalDataModuleRequirement(module.getModuleType(),
          Integer.valueOf(1).equals(module.getRequiredFlag()), Objects.toString(module.getRequirementReasonCode(), ""),
          module.getRequirementReason(), TechnicalDataAvailability.valueOf(Objects.toString(module.getSourceAvailability(), "UNCONFIRMED")),
          module.getSourceReference(), module.getSourceCheckedAt())).toList();
      var shared = submission == null ? sharedSources.current(product.getOaFormItemId(), product.getAccountingMonth(), requirements)
          : List.<com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSharedModuleInfo>of();
      var displayed = TechnicalDataSharedModuleQuery.applySharedSources(requirements, shared).stream()
          .collect(Collectors.toMap(TechnicalDataModuleRequirement::moduleType, Function.identity()));
      var source=snapshotFactory.readProfile(product.getSourceSnapshotJson());
      var supplements=new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.SupplementSnapshot(
          contentCodec.productFees(profileVersion),contentCodec.drawingBom(visible.get("DRAWING_BOM")),
          contentCodec.manufacturing(visible.get("MANUFACTURING")),contentCodec.packaging(visible.get("PACKAGE")),
          contentCodec.solder(visible.get("SOLDER")),contentCodec.netLoss(visible.get("NET_LOSS")),
          contentCodec.prices(visible.get("PRICE")),null,contentCodec.plateMaterial(profileVersion),
          contentCodec.technicalBom(visible.get("DRAWING_BOM")));
      boolean ownDraft=submission==null && (modules.stream().anyMatch(module -> readPolicy.ownsDraft(module,actor))
          || actor.admin() && visible.values().stream().anyMatch(version -> "DRAFT".equals(version.getVersionStatus())));
      String state=ownDraft?product.getProductStatus():visible.isEmpty()?"PENDING":
          modules.stream().anyMatch(module -> "RETURNED".equals(module.getModuleStatus())) ? "RETURNED" : "SUBMITTED";
      Long latest=visible.values().stream().filter(version -> !"DRAFT".equals(version.getVersionStatus()))
          .map(QuoteTechDataVersion::getId).max(Long::compareTo).orElse(null);
      result.put(product.getId(),new TechnicalDataProductResponse(
          product.getId(),product.getOaFormItemId(),product.getLevelNo(),product.getMaterialNo(),product.getProductName(),
          product.getSourceModel(),product.getSourceSpec(),source.annualVolume(),source.annualVolumeUnit(),
          product.getQuoteNo(),product.getAccountingMonth(),product.getSourceSnapshotJson(),product.getSourceFingerprint(),
          state,ownDraft?product.getCurrentEditVersionId():null,latest,product.getEffectiveVersionId(),
          product.getRowVersion(),profile(product,profileVersion,plateDecisions.get(product.getId())),modules.stream().sorted(Comparator.comparingInt(
              module -> TechnicalDataModuleType.orderOf(module.getModuleType()))).map(value -> {
                var response = pendingProducts.displayCurrentDrawing(module(value), currentDrawings.get(product.getId()));
                var requirement = displayed.get(value.getModuleType());
                if (submission == null && TechnicalDataSubmissionState.submitted(value.getModuleStatus())
                    && "SHARED_MODULE_SUBMITTED".equals(requirement.reasonCode()) && value.getCurrentVersionId() != null) {
                  String message = TechnicalDataSharedModules.label(value.getModuleType())
                      + "另有先前生效的资料，本单提交已保留，请核对核算采用的来源";
                  return new TechnicalDataModuleResponse(response.id(), response.moduleType(), response.required(),
                      "EARLIER_EFFECTIVE_SOURCE", message, response.entryMode(), response.moduleStatus(),
                      response.currentVersionId(), response.itemCount(), response.rowVersion(), response.sourceAvailability(),
                      response.sourceReference(), response.sourceCheckedAt(), response.assigneeUserId(), response.assigneeName());
                }
                if (submission != null || value.getAssigneeUserId() != null || value.getCurrentVersionId() != null
                    || "DRAWING_SOURCE_AVAILABLE".equals(response.requirementReasonCode())
                    || !(TechnicalDataSharedModuleQuery.legacyReference(value.getRequirementReasonCode())
                        || TechnicalDataSharedModuleQuery.legacyReference(requirement.reasonCode()))
                    || Set.of("FROZEN", "SUBMITTED", "APPROVED").contains(value.getModuleStatus())) return response;
                return new TechnicalDataModuleResponse(response.id(), response.moduleType(), requirement.required(),
                    requirement.reasonCode(), requirement.reason(), response.entryMode(), requirement.required() ? "PENDING" : "NOT_REQUIRED", null, 0,
                    response.rowVersion(), requirement.availability().name(), requirement.sourceReference(),
                    requirement.checkedAt(), response.assigneeUserId(), response.assigneeName());
              }).toList(),
          product.getContentSchemaVersion(),supplements));
    }
    return result;
  }

  private String visibleTaskStatus(QuoteTechTask task, List<TechnicalDataProductResponse> products, TechnicalDataActor actor) {
    if ("UNASSIGNED".equals(task.getTaskStatus()) || TechnicalAdminSupplement.open(task))
      return task.getTaskStatus();
    if (!actor.canViewSupplementOverview()) {
      // OA 退回尚未成功时原稿仍是已提交。只对被退回的本人显示待确认，不改变同一款其他人的状态。
      if ("RETURN_PENDING".equals(task.getTaskStatus()) && recipients.current(task.getId()).stream()
          .anyMatch(person -> Objects.equals(person.userId(), actor.userId()) && "RETURN_PENDING".equals(person.todoStatus()))) {
        return "RETURN_PENDING";
      }
      var own = products.stream().flatMap(product -> product.modules().stream())
          .filter(module -> module.required() && Objects.equals(module.assigneeUserId(), actor.userId()))
          .map(TechnicalDataModuleResponse::moduleStatus).toList();
      if (own.isEmpty()) {
        if (Set.of("RETURN_PENDING", "PARTIALLY_RETURNED").contains(task.getTaskStatus())) return task.getTaskStatus();
        return products.stream().anyMatch(product -> product.latestSubmittedVersionId() != null) ? "SUBMITTED" : "PENDING";
      }
      if (own.stream().allMatch(state -> Set.of("SUBMITTED", "APPROVED").contains(state))) return "SUBMITTED";
      if (own.contains("FROZEN")) return "PREPARED";
      if (own.contains("RETURNED")) return "PARTIALLY_RETURNED";
      if (own.stream().anyMatch(state -> Set.of("READY", "EDITING").contains(state))) return "IN_PROGRESS";
      return "PENDING";
    }
    if (Set.of("RETURN_PENDING", "PARTIALLY_RETURNED").contains(task.getTaskStatus())) return task.getTaskStatus();
    if (products.stream().flatMap(product -> product.modules().stream()).anyMatch(module ->
        module.required() && module.currentVersionId() == null && "PENDING".equals(module.moduleStatus()))) return "PENDING";
    return products.stream().anyMatch(product -> product.latestSubmittedVersionId()!=null)?"SUBMITTED":"PENDING";
  }

  private TechnicalDataProfileResponse profile(
      QuoteTechProduct product, QuoteTechDataVersion version,
      com.sanhua.marketingcost.service.platematerial.PlateMaterialResolver.Decision plateDecision) {
    var source = snapshotFactory.readProfile(product.getSourceSnapshotJson());
    var fees = contentCodec.productFees(version);
    return new TechnicalDataProfileResponse(
        version == null ? null : version.getId(), version == null ? null : version.getVersionNo(),
        version == null ? null : version.getVersionStatus(),
        source.productModel(), version == null ? null : version.getProductProperty(), source.newProduct(),
        fees == null ? null : fees.includesNewToolingMouldCertificationFee(),
        fees == null ? null : TechnicalDataProductFeeRules.display(fees.unitToolingFee()),
        fees == null ? null : TechnicalDataProductFeeRules.display(fees.unitMouldFee()),
        fees == null ? null : TechnicalDataProductFeeRules.display(fees.unitCertificationFee()),
        fees == null ? null : TechnicalDataProductFeeRules.display(fees.unitDepreciationFee()),
        fees == null ? null : fees.encodingVersion(),
        product.getRowVersion(), version == null ? null : version.getRowVersion(),
        version == null ? product.getUpdatedAt() : version.getUpdatedAt(), plateMaterials.view(version, plateDecision));
  }

  private TechnicalDataModuleResponse module(QuoteTechModule module) {
    // 旧版解除引用后可能仍留着免填原因。只按在办模块的实际引用展示，不改历史快照。
    boolean expired = TechnicalBomModuleCoverage.SOURCE.equals(module.getRequirementReasonCode())
        && Set.of("PENDING", "EDITING", "READY", "RETURNED").contains(module.getModuleStatus())
        && !TechnicalBomModuleCoverage.covered(module);
    return new TechnicalDataModuleResponse(
        module.getId(), module.getModuleType(), Objects.equals(module.getRequiredFlag(), 1),
        expired ? "MATERIAL_INPUT_REQUIRED" : module.getRequirementReasonCode(),
        expired ? "本模块按独立补录资料核实" : module.getRequirementReason(),
        module.getEntryMode(), module.getModuleStatus(), module.getCurrentVersionId(),
        switch (module.getModuleType()) {
          case "PACKAGE" -> repository.countPackageItems(module.getCurrentVersionId());
          case "AUXILIARY" -> repository.countAuxItems(module.getCurrentVersionId());
          case "SALARY" -> repository.countSalaryItems(module.getCurrentVersionId());
          default -> 0;
        },
        module.getRowVersion(), module.getSourceAvailability(),
        module.getSourceReference(), module.getSourceCheckedAt(), module.getAssigneeUserId(), module.getAssigneeName());
  }

  private String normalizeStatus(String value) {
    if (!StringUtils.hasText(value)) return null;
    String status = value.trim().toUpperCase();
    if (!TASK_STATUSES.contains(status)) throw invalid("taskStatus非法：" + value);
    return status;
  }

  private String month(String value) {
    String normalized = text("accountingMonth", value, 7, true);
    try {
      return YearMonth.parse(normalized).toString();
    } catch (DateTimeParseException exception) {
      throw invalid("accountingMonth必须为YYYY-MM");
    }
  }

  private Long positive(String field, Long value) {
    if (value == null || value <= 0) throw invalid(field + "必须大于0");
    return value;
  }

  private String text(String field, String value, int maxLength, boolean required) {
    if (!StringUtils.hasText(value)) {
      if (required) throw invalid(field + "不能为空");
      return null;
    }
    String result = value.trim();
    if (result.length() > maxLength) throw invalid(field + "长度不能超过" + maxLength);
    return result;
  }

  private void requireActor(TechnicalDataActor actor) {
    if (actor == null || !actor.oaSession() && (actor.userId() == null || actor.userId() <= 0)) {
      throw forbidden("当前登录用户无效");
    }
  }

  private TechnicalDataTaskException invalid(String message) {
    return error(TechnicalDataTaskErrorCode.INVALID_REQUEST, message);
  }

  private TechnicalDataTaskException forbidden(String message) {
    return error(TechnicalDataTaskErrorCode.FORBIDDEN, message);
  }

  private TechnicalDataTaskException error(
      TechnicalDataTaskErrorCode code, String message) {
    return new TechnicalDataTaskException(code, message);
  }

  private record Command(
      String requestId, SortedMap<Long, String> productMonths, TechnicalDataDispatchPlan plan, LocalDateTime dueAt) {}


}
