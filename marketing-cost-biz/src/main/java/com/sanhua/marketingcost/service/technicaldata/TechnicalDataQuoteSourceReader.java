package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormItemExtraFieldMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteCostingWorkspaceMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.dto.QuoteDataOrganization;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.costing.ProductCostingContext;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 只读取报价来源和已发生的核算检查；不接受浏览器自报的来源结论。 */
@Component
public class TechnicalDataQuoteSourceReader {
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog vacuumCatalog;
  @org.springframework.beans.factory.annotation.Autowired
  private QuoteModelBomProducts modelProducts;

  private final OaFormItemExtraFieldMapper extraFields;
  private final OaFormItemMapper itemMapper;
  private final OaFormMapper formMapper;
  private final QuoteCostingWorkspaceMapper workspaceMapper;
  private final QuoteBomContextResolver contextResolver;
  private final TechnicalDataSourceCheckService checks;
  private final TechnicalDataModuleRequirementEvaluator evaluator;
  private final TechnicalDataSourceCheckStore store;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final OaMessageCodec codec;
  private final TechnicalDataRequirementRefreshService taskRefresh;
  private final TechnicalDataSharedModuleQuery sharedSources;

  @org.springframework.beans.factory.annotation.Autowired
  private BareQuoteMaterialPreparation bareMaterials;

  public TechnicalDataQuoteSourceReader(
      OaFormItemMapper itemMapper, OaFormMapper formMapper, OaFormItemExtraFieldMapper extraFields,
      QuoteCostingWorkspaceMapper workspaceMapper, QuoteBomContextResolver contextResolver,
      TechnicalDataSourceCheckService checks, TechnicalDataModuleRequirementEvaluator evaluator,
      TechnicalDataSourceCheckStore store, TechnicalDataSourceSnapshotFactory snapshots, OaMessageCodec codec,
      TechnicalDataRequirementRefreshService taskRefresh, TechnicalDataSharedModuleQuery sharedSources) {
    this.sharedSources = sharedSources;
    this.extraFields = extraFields;
    this.itemMapper = itemMapper;
    this.formMapper = formMapper;
    this.workspaceMapper = workspaceMapper;
    this.contextResolver = contextResolver;
    this.checks = checks;
    this.evaluator = evaluator;
    this.store = store;
    this.snapshots = snapshots;
    this.codec = codec;
    this.taskRefresh = taskRefresh;
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public TechnicalDataSourceCheckResponse recheck(Long itemId, String month) {
    return refreshTask(lockAndRead(itemId, month));
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public Source lockAndRead(Long itemId, String month) {
    var context = lockContext(itemId, month);
    var workspace = context.workspace();
    if (bareMaterials != null && bareMaterials.recover(context.form(), context.item(), workspace, context.product())) {
      workspace = workspaceMapper.selectByItemAndMonthForUpdate(itemId, month);
    }
    return check(context.form(), context.item(), context.month(), workspace);
  }

  /** 待办列表只复核原缺项；混合价格异常保留完整检查和原指纹规则。 */
  @Transactional(readOnly = true, propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public TechnicalDataSourceCheckResponse preview(Long itemId, String month) {
    var context = previewContext(itemId, month);
    var workspace = context.workspace();
    var saved = store.read(workspace);
    if (!Objects.equals(saved.oaFormItemId(), itemId) || !Objects.equals(saved.accountingMonth(), month)) {
      throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "补录检查与当前产品、月份不一致");
    }
    boolean mixedPrice = saved.modules().stream().anyMatch(row -> "PRICE".equals(row.moduleType())
        && "PRICE_BASIS_UNCONFIRMED".equals(row.reasonCode()));
    var selected = saved.modules().stream().filter(row -> (row.required() || TechnicalDataSalarySupplement.indirectOnly(row)
        || legacyMaterialExemption(row)) && !"DRAWING_BOM".equals(row.moduleType())
        || TechnicalDataSharedModuleQuery.legacyReference(row.reasonCode()))
        .map(row -> TechnicalDataModuleType.valueOf(row.moduleType()))
        .collect(java.util.stream.Collectors.toCollection(() -> java.util.EnumSet.noneOf(TechnicalDataModuleType.class)));
    if (!mixedPrice && !selected.contains(TechnicalDataModuleType.AUXILIARY)
        && com.sanhua.marketingcost.service.costing.PlateVacuumPower.applies(
            product(context.form(), context.item()).materialOrganizationCode())) {
      selected.add(TechnicalDataModuleType.AUXILIARY);
    }
    return inspect(context.form(), context.item(), month, workspace, mixedPrice ? null : selected, true).source().check();
  }

  private ReadContext previewContext(Long itemId, String month) {
    var item = itemMapper.selectById(itemId);
    var form = item == null ? null : formMapper.selectById(item.getOaFormId());
    if (form == null || (!BusinessUnitContext.isAdmin() && !Objects.equals(
        form.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType()))) {
      throw error(TechnicalDataTaskErrorCode.FORBIDDEN, "报价产品不存在或不属于当前业务单元：" + itemId);
    }
    var workspace = workspaceMapper.selectByItemAndMonth(itemId, month);
    if (workspace == null || workspace.getLastCheckedAt() == null
        || !Objects.equals(workspace.getBusinessUnitType(), form.getBusinessUnitType())) {
      throw error(TechnicalDataTaskErrorCode.INVALID_REQUEST, "未找到本产品、本月份的核算检查");
    }
    return new ReadContext(form, item, workspace);
  }

  /** 旧提交仍在时，只看新增的空板块。全量检查会提前走正式取价，此时原任务尚处于待补录状态。 */
  @Transactional(readOnly = true, propagation = org.springframework.transaction.annotation.Propagation.REQUIRES_NEW)
  public boolean additionsAvailable(TechnicalDataGapStatusQuery.Status status) {
    var context = previewContext(status.oaFormItemId(), status.accountingMonth());
    return !resolvedAdditions(context, status).isEmpty();
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void refreshAdditions(TechnicalDataGapStatusQuery.Status status) {
    var locked = lockContext(status.oaFormItemId(), status.accountingMonth());
    var current = resolvedAdditions(new ReadContext(locked.form(), locked.item(), locked.workspace()), status);
    if (!current.isEmpty()) {
      taskRefresh.reconcile(status.oaFormItemId(), status.accountingMonth(), locked.product().applicableOrgCode(), current);
    }
  }

  /** 先核实旧用电缺口，再读取原已提交的其他模块。只处理尚未分派、没有草稿的新增项。 */
  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void reconcilePendingVacuum(Long itemId, String month) {
    if (!taskRefresh.hasPendingVacuum(itemId, month)) return;
    var context = lockContext(itemId, month);
    var source = inspect(context.form(), context.item(), month, context.workspace(),
        java.util.Set.of(TechnicalDataModuleType.AUXILIARY), true).source();
    var covered = source.check().modules().stream()
        .filter(row -> TechnicalVacuumPower.CMS_INCLUDED.equals(row.reasonCode())).toList();
    if (!covered.isEmpty()) taskRefresh.reconcile(itemId, month, source.product().applicableOrgCode(), covered);
  }

  private List<TechnicalDataModuleRequirement> resolvedAdditions(ReadContext context, TechnicalDataGapStatusQuery.Status status) {
    var selected = status.pendingModules().stream().map(TechnicalDataModuleType::valueOf)
        .collect(java.util.stream.Collectors.toUnmodifiableSet());
    var current = inspect(context.form(), context.item(), status.accountingMonth(), context.workspace(), selected, true)
        .source().check().modules().stream()
        .filter(row -> status.pendingModules().contains(row.moduleType()) && !row.required()
            && row.availability() == TechnicalDataAvailability.AVAILABLE).toList();
    return current.size() == selected.size() ? current : List.of();
  }

  private boolean legacyMaterialExemption(TechnicalDataModuleRequirement row) {
    return java.util.Set.of("PROFILE", "AUXILIARY", "SOLDER").contains(row.moduleType())
        && java.util.Set.of("U9_ORIGINAL_AVAILABLE", "BARE_BODY_MATERIALS", "TECH_BOM_MATERIALS_AVAILABLE")
            .contains(Objects.toString(row.reasonCode(), ""));
  }

  /** 进入补录使用工作台已确认的检查结果，不重复访问九个资料源。 */
  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public Source readChecked(Long itemId, String month) {
    var context = lockContext(itemId, month);
    TechnicalDataSourceCheckResponse check;
    try {
      check = store.readForEntry(context.workspace());
    } catch (IllegalStateException exception) {
      throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT,
          exception.getMessage() + "，请重新发起核算");
    }
    if (!Objects.equals(check.oaFormItemId(), itemId)
        || !Objects.equals(check.accountingMonth(), context.month())) {
      throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT,
          "一键核算保存的资料检查范围不一致，请重新发起核算");
    }
    if (check.modules().stream().anyMatch(row -> TechnicalDataSharedModuleQuery.legacyReference(row.reasonCode()))) {
      return check(context.form(), context.item(), context.month(), context.workspace());
    }
    // 旧报价的已存检查可能早于用电功能。按本单月份只读复核辅料，不重查价格或写回历史核算。
    if (com.sanhua.marketingcost.service.costing.PlateVacuumPower.applies(context.product().materialOrganizationCode())) {
      var selected = java.util.EnumSet.of(TechnicalDataModuleType.AUXILIARY);
      if (check.modules().stream().anyMatch(m -> "SOLDER".equals(m.moduleType())
          && TechnicalVacuumPower.requested(m.reasonCode()))) selected.add(TechnicalDataModuleType.SOLDER);
      var current = inspect(context.form(), context.item(), month, context.workspace(), selected, true).source();
      var refreshed = new java.util.LinkedHashMap<String, TechnicalDataModuleRequirement>();
      for (var row : current.check().modules()) {
        if (selected.contains(TechnicalDataModuleType.valueOf(row.moduleType()))) refreshed.put(row.moduleType(), row);
      }
      var merged = check.modules().stream().map(row -> refreshed.getOrDefault(row.moduleType(), row)).toList();
      var entry = new TechnicalDataSourceCheckResponse(itemId, month, check.fingerprint(), check.checkedAt(), merged,
          check.taskUpdateMessage(), check.sharedModules());
      return new Source(context.product(), current.facts().stream().filter(f -> selected.contains(f.moduleType())).toList(), entry);
    }
    return new Source(context.product(), List.of(), check);
  }

  private LockedContext lockContext(Long itemId, String month) {
    if (itemId == null || itemId <= 0) throw error(TechnicalDataTaskErrorCode.INVALID_REQUEST, "报价产品行不能为空");
    try { month = YearMonth.parse(month).toString(); }
    catch (RuntimeException exception) { throw error(TechnicalDataTaskErrorCode.INVALID_REQUEST, "核算月份应为 YYYY-MM"); }
    OaFormItem item = itemMapper.selectById(itemId);
    OaForm form = item == null ? null : formMapper.selectById(item.getOaFormId());
    if (form == null || (!BusinessUnitContext.isAdmin() && !Objects.equals(
            form.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType()))) {
      throw error(TechnicalDataTaskErrorCode.FORBIDDEN, "报价产品不存在或不属于当前业务单元：" + itemId);
    }
    // 所有批量调用按产品行 ID 升序取锁，重复请求在产品行上串行，不依赖不存在行的间隙锁。
    item = itemMapper.selectForCostCompletion(itemId, form.getId(), item.getBusinessUnitType());
    if (item == null) throw error(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "报价产品来源已变化，请重新检查");
    QuoteCostingWorkspace workspace = workspaceMapper.selectByItemAndMonthForUpdate(itemId, month);
    if (workspace == null || workspace.getLastCheckedAt() == null
        || !Objects.equals(workspace.getBusinessUnitType(), form.getBusinessUnitType())) {
      throw error(TechnicalDataTaskErrorCode.INVALID_REQUEST,
          "产品 " + itemId + " 在 " + month + " 尚未执行产品核算或一键核算，请先检查缺口");
    }
    return new LockedContext(form, item, workspace, month, product(form, item));
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public TechnicalDataSourceCheckResponse afterCosting(ProductCostingContext context) {
    var workspace = workspaceMapper.selectByItemAndMonth(context.itemId(), context.periodMonth());
    if (workspace == null) throw new IllegalStateException("核算结束后未找到产品工作区");
    return refreshTask(check(context.form(), context.item(), context.periodMonth(), workspace));
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public TechnicalDataSourceCheckResponse afterCosting(ProductCostingContext context,
      String prepareNo, String sourceRevision) {
    var workspace = workspaceMapper.selectByItemAndMonth(context.itemId(), context.periodMonth());
    if (workspace == null) throw new IllegalStateException("核算结束后未找到产品工作区");
    var inspection = inspect(context.form(), context.item(), context.periodMonth(), workspace,
        null, false, prepareNo, sourceRevision);
    store.save(workspace.getId(), inspection.source().check(), inspection.evidence());
    return refreshTask(inspection.source());
  }

  private TechnicalDataSourceCheckResponse refreshTask(Source source) {
    var response = source.check();
    String message = taskRefresh.reconcile(response.oaFormItemId(), response.accountingMonth(),
        source.product().applicableOrgCode(), response.modules());
    return new TechnicalDataSourceCheckResponse(response.oaFormItemId(), response.accountingMonth(),
        response.fingerprint(), response.checkedAt(), response.modules(), message, response.sharedModules());
  }

  Source check(OaForm form, OaFormItem item, String month, QuoteCostingWorkspace workspace) {
    var inspection = inspect(form, item, month, workspace);
    store.save(workspace.getId(), inspection.source().check(), inspection.evidence());
    return inspection.source();
  }

  private Inspection inspect(OaForm form, OaFormItem item, String month, QuoteCostingWorkspace workspace) {
    return inspect(form, item, month, workspace, null, false);
  }

  private Inspection inspect(OaForm form, OaFormItem item, String month, QuoteCostingWorkspace workspace,
      java.util.Set<TechnicalDataModuleType> selected, boolean technicalPreview) {
    return inspect(form, item, month, workspace, selected, technicalPreview, null, null);
  }

  private Inspection inspect(OaForm form, OaFormItem item, String month, QuoteCostingWorkspace workspace,
      java.util.Set<TechnicalDataModuleType> selected, boolean technicalPreview, String prepareNo,
      String sourceRevision) {
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, month);
    TechnicalDataProductSource product = product(form, item);
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var context = new QuoteBomReadContext(form.getId(), item.getId(), form.getOaNo(), month,
        form.getBusinessUnitType(), QuoteProductIdentityUtils.resolveCostingCode(item), item.getProductName(), item.getSpec(),
        item.getSunlModel(), product.applicableOrgCode(), product.materialOrganizationCode(), now.toLocalDate(), now);
    var checked = technicalPreview ? checks.preview(context, workspace, selected)
        : prepareNo == null ? checks.check(context, workspace)
            : checks.check(context, workspace, prepareNo, sourceRevision);
    var review = TechnicalVacuumPower.check(context, vacuumCatalog, evaluator.evaluate(checked.facts()),
        sharedSources.describe(product, month, checked.facts()),
        () -> sharedSources.submittedAuxiliary(context.oaFormItemId(), month));
    var shared = review.shared();
    var requirements = review.requirements();
    String fingerprint = codec.canonicalHash(Map.of("product", snapshots.create(product).fingerprint(), "month", month, "sharedModules", shared,
        "facts", requirements.stream().map(row -> List.of(row.moduleType(), row.availability().name(), row.reasonCode(),
            Objects.toString(row.sourceReference(), ""))).toList()));
    var response = new TechnicalDataSourceCheckResponse(item.getId(), month, fingerprint, now, requirements, null, shared);
    var facts = requirements.stream().map(row -> new TechnicalDataSourceFact(
        TechnicalDataModuleType.valueOf(row.moduleType()), row.availability(), row.reasonCode(), row.reason(),
        row.sourceReference(), row.checkedAt())).toList();
    return new Inspection(new Source(product, facts, response), checked.evidence());
  }

  private TechnicalDataProductSource product(OaForm form, OaFormItem item) {
    QuoteDataOrganization organization;
    try {
      organization = contextResolver.resolveOrganization(form, item);
    } catch (QuoteIngestException exception) {
      throw error(TechnicalDataTaskErrorCode.INVALID_REQUEST, exception.getMessage());
    }
    return new TechnicalDataProductSource(
        form.getId(), form.getOaNo(), item.getId(), item.getExternalLineId(),
        item.getSeq(), item.getMaterialNo(), item.getProductName(), item.getSunlModel(),
        item.getSpec(), item.getProductAttr(),
        item.getFirstQuoteFlag() == null ? null : item.getFirstQuoteFlag() == 1,
        item.getAnnualVolume(), extraFields.selectAnnualVolumeUnit(item.getId()), item.getPackageMethod(), form.getBusinessUnitType(),
        organization.priceOrgCode(), organization.materialOrganizationCode());
  }

  private TechnicalDataTaskException error(TechnicalDataTaskErrorCode code, String message) {
    return new TechnicalDataTaskException(code, message);
  }

  public record Source(TechnicalDataProductSource product, List<TechnicalDataSourceFact> facts, TechnicalDataSourceCheckResponse check) {}
  private record Inspection(Source source, Map<String, Object> evidence) {}
  private record ReadContext(OaForm form, OaFormItem item, QuoteCostingWorkspace workspace) {}
  private record LockedContext(OaForm form, OaFormItem item, QuoteCostingWorkspace workspace,
      String month, TechnicalDataProductSource product) {}
}
