package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import java.util.*;
import org.springframework.stereotype.Component;

/** 原待办仍开放或整产品退回成功时，原技术员可补齐经复查确认的空板块。 */
@Component
public class TechnicalDataGalleryReturnMaterials {
  static final Set<TechnicalDataModuleType> TYPES = Set.of(TechnicalDataModuleType.AUXILIARY, TechnicalDataModuleType.SOLDER);
  static final String MISSING = "BARE_GALLERY_MATERIAL_MISSING";
  private final com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog vacuumCatalog;
  private final TechnicalVacuumPublication vacuum;
  private final TechnicalDataAuxiliaryApplicationService auxiliary;
  private final TechnicalDataCostingSources costing;
  private final TechnicalDataPublicSourceCheck sources;
  private final TechnicalDataSharedModules shared;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataPriceRequirements prices;
  private final QuoteTechnicalDataRepository products;

  public TechnicalDataGalleryReturnMaterials(TechnicalDataCostingSources costing, TechnicalDataPublicSourceCheck sources,
      TechnicalDataSharedModules shared, QuoteTechModuleMapper modules, TechnicalDataOaRecipientRepository recipients,
      TechnicalDataPriceRequirements prices, QuoteTechnicalDataRepository products,
      com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog vacuumCatalog, TechnicalVacuumPublication vacuum,
      TechnicalDataAuxiliaryApplicationService auxiliary) {
    this.auxiliary = auxiliary;
    this.vacuumCatalog = vacuumCatalog;
    this.vacuum = vacuum;
    this.prices = prices;
    this.products = products;
    this.costing = costing;
    this.sources = sources;
    this.shared = shared;
    this.modules = modules;
    this.recipients = recipients;
  }

  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.mapper.QuoteTechTaskMapper tasks;

  @org.springframework.transaction.annotation.Transactional
  public List<String> reconcileOpenDraft(long taskId, TechnicalDataActor actor) {
    return reconcileOpenDraft(taskId, actor, List.of());
  }

  List<String> reconcileOpenDraft(long taskId, TechnicalDataActor actor, List<TechnicalDataSourceFact> selectedFees) {
    var task = tasks.selectByIdForUpdate(taskId);
    var rows = modules.selectByTaskId(taskId);
    if (actor == null || !actor.canReadTask(task, rows) || !actor.canEdit())
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "无权处理该补录任务");
    if (!Integer.valueOf(1).equals(task.getActiveFlag()) || !"PUBLISHED".equals(task.getExternalTaskStatus())
        || !Set.of("PENDING", "IN_PROGRESS", "PARTIALLY_RETURNED", "RETURNED").contains(task.getTaskStatus())) return List.of();
    var updated = new ArrayList<>(retireReplacedInputs(task, rows, actor));
    var people = recipients.current(taskId);
    // 旧版已派发辅料时，只在本人的原辅料中补齐用电问题。
    if (com.sanhua.marketingcost.service.costing.PlateVacuumPower.applies(task.getApplicableOrgCode())
        && !legacySolderPower(rows)) {
      var selectedAuxiliary = selectedFees.stream()
          .filter(fact -> fact.moduleType() == TechnicalDataModuleType.AUXILIARY).findFirst().orElse(null);
      for (var row : rows) {
        if (!"AUXILIARY".equals(row.getModuleType()) || row.getAssigneeUserId() == null
            || !actor.canEditModule(task, row) || !Set.of("PENDING","EDITING","READY","RETURNED").contains(row.getModuleStatus())) continue;
        boolean open = people.stream().anyMatch(p -> Objects.equals(p.userId(), row.getAssigneeUserId())
            && "CONFIRMED".equals(p.dispatchStatus()) && "OPEN".equals(p.todoStatus()) && p.processingModules().contains("AUXILIARY"));
        if (!open) continue;
        var product = products.lockProduct(row.getProductId()).orElseThrow();
        if (reconcilePower(product, row, actor, selectedAuxiliary)) updated.add("AUXILIARY");
      }
    }
    if (people.size() != 1) return updated;
    var person = people.getFirst();
    if (!"OPEN".equals(person.todoStatus())
        || person.latestSubmissionId() == null && person.revisionModules() != null
        || !"CONFIRMED".equals(person.dispatchStatus()) || !actor.admin() && !Objects.equals(actor.userId(), person.userId()))
      return updated;
    var confirmed = missing(task, rows, people, selectedFees);
    var additions = assignMissing(task, person, rows, confirmed, confirmed.keySet());
    if (!additions.isEmpty()) {
      if (person.latestSubmissionId() == null) recipients.extendOpenScope(taskId, person.userId(), additions);
      else recipients.extendReturnedScope(person, person.processingModules(), additions);
    }
    updated.addAll(additions);
    return updated;
  }

  /** 已由 CMS 补齐的空待办仍属原办理人。更换成品后更新依据，失去电费时重新开放实际缺项。 */
  private boolean reconcilePower(QuoteTechProduct product, QuoteTechModule row, TechnicalDataActor actor,
      TechnicalDataSourceFact selected) {
    var reason = row.getRequirementReasonCode();
    boolean publicPower = TechnicalVacuumPower.cmsReference(row)
        || TechnicalDataAuxiliaryApplicationService.CATALOG_POWER.equals(row.getReferenceSourceType());
    // 撤销公共引用后，空待办仍须跟随下一次成品切换，包括已有满炉数、只缺辅料的情形。
    boolean reopenedAuxiliary = MISSING.equals(reason) && row.getCurrentVersionId() != null && "NONE".equals(row.getEntryMode());
    if (!publicPower && !TechnicalVacuumPower.requested(reason) && !reopenedAuxiliary)
      return vacuum.addToOpenModule(row, product, selected);
    if (TechnicalVacuumPower.AUX_RETAINED.equals(reason)
        || row.getCurrentVersionId() != null && !products.findAuxItems(row.getCurrentVersionId()).isEmpty()) return false;
    var context = costing.context(product.getOaFormItemId(), product.getAccountingMonth());
    var fact = selected != null ? selected
        : sources.previewDataSources(context, Set.of(TechnicalDataModuleType.AUXILIARY)).getFirst();
    if (TechnicalVacuumPower.CMS_INCLUDED.equals(fact.reasonCode()))
      return auxiliary.coverOpenVacuum(product, row, actor, fact, null);
    if (!Set.of(TechnicalDataAvailability.AVAILABLE, TechnicalDataAvailability.MISSING).contains(fact.availability())) return false;
    boolean missingAuxiliary = fact.availability() == TechnicalDataAvailability.MISSING;
    if (missingAuxiliary) {
      var owner = shared.find(TechnicalDataSharedModules.Scope.of(context), "AUXILIARY");
      missingAuxiliary = owner == null || owner.productId() == product.getId();
    }
    var model = product.getSourceModel();
    if (model == null || model.isBlank()) return false;
    var catalog = vacuumCatalog.find(model);
    if (catalog != null && !missingAuxiliary) return auxiliary.coverOpenVacuum(product, row, actor, fact, catalog);
    var requirement = catalog == null ? TechnicalVacuumPower.missing(missingAuxiliary, model, fact.checkedAt())
        : new TechnicalDataModuleRequirement("AUXILIARY", true, fact.reasonCode(), fact.reason(),
            fact.availability(), fact.sourceReference(), fact.checkedAt());
    if (!publicPower && requirement.reasonCode().equals(reason)) return false;
    // 普通辅料有无发生变化时，保留本人已填写的用电决定。只有公共依据切换时才撤销旧引用。
    int changed = publicPower || catalog != null ? modules.reopenMaterialInput(row, requirement)
        : modules.refreshRequirement(row.getId(), row.getRowVersion(), requirement,
            row.getCurrentVersionId() == null ? "PENDING" : "EDITING");
    if (changed != 1)
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "辅料来源已变化，请刷新后核实");
    return true;
  }

  /** 旧待办保留原办理人和其它模块。只移除已由 BOM 带出的焊料或尚未填过的旧配方要求。 */
  List<String> retireReplacedInputs(QuoteTechTask task, List<QuoteTechModule> rows, TechnicalDataActor actor) {
    var retired = new ArrayList<String>();
    for (var module : rows) {
      if (module.getAssigneeUserId() == null || !actor.canEditModule(task, module)) continue;
      String name = module.getModuleType();
      boolean solder = "SOLDER".equals(name) && MISSING.equals(module.getRequirementReasonCode());
      boolean recipe = "MANUFACTURING".equals(name) && "DRAWING_RECIPE_NEEDED".equals(module.getRequirementReasonCode())
          && "PENDING".equals(module.getModuleStatus()) && module.getCurrentVersionId() == null
          && "NONE".equals(module.getEntryMode());
      if (!solder && !recipe) continue;
      var person = recipients.current(task.getId()).stream().filter(p -> Objects.equals(p.userId(), module.getAssigneeUserId())
          && "CONFIRMED".equals(p.dispatchStatus()) && "OPEN".equals(p.todoStatus())
          && p.latestSubmissionId() == null && p.revisionModules() == null && p.modules().contains(name)
          && p.modules().stream().anyMatch(type -> !name.equals(type) && !"PRICE".equals(type))).findFirst().orElse(null);
      if (person == null) continue;
      var type = TechnicalDataModuleType.valueOf(name);
      var context = costing.context(task.getOaFormItemId(), task.getAccountingMonth());
      var fact = sources.previewDataSources(context, Set.of(type)).stream()
          .filter(row -> row.moduleType() == type && supersedesOpenInput(row)).findFirst().orElse(null);
      if (fact == null) continue;
      if (modules.retireDraftRequirement(module, fact) != 1)
        throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, type.displayName() + "资料已变化，请刷新后重试");
      recipients.removeDraftModule(task.getId(), person.userId(), name);
      retired.add(name);
    }
    return retired;
  }

  private static boolean supersedesOpenInput(TechnicalDataSourceFact fact) {
    if (fact.moduleType() == TechnicalDataModuleType.SOLDER)
      return fact.availability() == TechnicalDataAvailability.AVAILABLE && "BOM_SOLDER_AVAILABLE".equals(fact.reasonCode());
    // 若还缺原材料、供货方式或来源异常，保留制造件办理范围。
    return fact.availability() == TechnicalDataAvailability.AVAILABLE
        || fact.availability() == TechnicalDataAvailability.UNCONFIRMED
            && TechnicalDataPublicSourceCheck.MANUFACTURING_WAIT_FINANCE.equals(fact.reasonCode());
  }

  private static boolean legacySolderPower(List<com.sanhua.marketingcost.entity.QuoteTechModule> rows) {
    return rows.stream().anyMatch(row -> "SOLDER".equals(row.getModuleType()) && row.getAssigneeUserId() != null
        && TechnicalVacuumPower.requested(row.getRequirementReasonCode()));
  }

  String returnLabel(QuoteTechTask task, com.sanhua.marketingcost.entity.QuoteTechProduct product, String type) {
    if ("AUXILIARY".equals(type) && missingPower(task.getApplicableOrgCode(), product.getSourceModel())
        && !costing.usesCmsElectricity(task.getOaFormItemId(), task.getAccountingMonth()))
      return "辅料（请确认 " + product.getSourceModel() + " 真空炉用电）";
    return TechnicalDataModuleType.valueOf(type).displayName();
  }

  private boolean missingPower(String organization, String model) {
    return com.sanhua.marketingcost.service.costing.PlateVacuumPower.applies(organization)
        && model != null && !model.isBlank() && vacuumCatalog.find(model) == null;
  }

  Map<String,TechnicalDataModuleRequirement> missing(QuoteTechTask task, List<QuoteTechModule> rows, List<Recipient> people) {
    return missing(task, rows, people, List.of());
  }

  private Map<String,TechnicalDataModuleRequirement> missing(QuoteTechTask task, List<QuoteTechModule> rows,
      List<Recipient> people, List<TechnicalDataSourceFact> selectedFees) {
    if (people.size() != 1 || !"CONFIRMED".equals(people.getFirst().dispatchStatus())) return Map.of();
    var eligible = EnumSet.noneOf(TechnicalDataModuleType.class);
    var recheck = EnumSet.noneOf(TechnicalDataModuleType.class);
    for (var row : rows) {
      if (row.getCurrentVersionId() != null || row.getAssigneeUserId() != null
          || !Set.of("NOT_REQUIRED", "PENDING").contains(row.getModuleStatus())
          || TechnicalDataSharedModules.isRequestedFeeModule(row)) continue;
      var type = TechnicalDataModuleType.valueOf(row.getModuleType());
      String reason = Objects.toString(row.getRequirementReasonCode(), "");
      // 旧检查可能已经被最新的核算检查改写成未分派的真实缺项。
      if (TechnicalDataSharedModuleQuery.legacyReference(reason)
          || "PENDING".equals(row.getModuleStatus()) && Integer.valueOf(1).equals(row.getRequiredFlag())
              && "MISSING".equals(row.getSourceAvailability())) {
        recheck.add(type);
      } else if ((TYPES.contains(type) || type == TechnicalDataModuleType.PROFILE)
          && Set.of("BARE_BODY_MATERIALS", "U9_ORIGINAL_AVAILABLE", "TECH_BOM_MATERIALS_AVAILABLE",
              TechnicalDataProductMaterialCheck.PROPERTY_AVAILABLE, "CMS_AUXILIARY_AVAILABLE",
              TechnicalVacuumPower.CMS_INCLUDED, "BOM_SOLDER_AVAILABLE").contains(reason)) {
        eligible.add(type);
      }
    }
    eligible.addAll(recheck);
    if (eligible.isEmpty()) return Map.of();
    var context = costing.context(task.getOaFormItemId(), task.getAccountingMonth());
    Map<String,TechnicalDataModuleRequirement> result = new LinkedHashMap<>();
    if (eligible.remove(TechnicalDataModuleType.PRICE)) {
      var product = products.findActiveProduct(task.getOaFormItemId(), task.getAccountingMonth()).orElseThrow();
      var actual = prices.check(task, product);
      if (actual.items().stream().anyMatch(item -> "MISSING".equals(item.status()))) {
        result.put("PRICE", new TechnicalDataModuleRequirement("PRICE", true, "PRICE_SOURCE_MISSING",
            "本产品还有缺价物料，请在原表单补齐", TechnicalDataAvailability.MISSING, actual.fingerprint(), context.scanAt()));
      }
    }
    if (eligible.isEmpty()) return result;
    // 同一次成品切换已核实工资、辅料。另开事务会按切换前的料号给办理人误加缺项。
    var remaining = eligible.clone();
    var facts = new ArrayList<TechnicalDataSourceFact>();
    for (var fact : selectedFees) if (remaining.remove(fact.moduleType())) facts.add(fact);
    if (!remaining.isEmpty()) facts.addAll(sources.previewDataSources(context, remaining));
    for (var fact : facts) {
      String type = fact.moduleType().name();
      if (fact.availability() != TechnicalDataAvailability.MISSING
          || TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES.equals(fact.reasonCode())) continue;
      if (!recheck.contains(fact.moduleType()) && !MISSING.equals(fact.reasonCode())
          && !TechnicalDataProductMaterialCheck.PROPERTY_MISSING.equals(fact.reasonCode())) continue;
      var owner = shared.find(TechnicalDataSharedModules.Scope.of(context), type);
      if (owner == null || owner.taskId() == task.getId())
        result.put(type, new TechnicalDataModuleRequirement(type, true, fact.reasonCode(), fact.reason(),
            fact.availability(), fact.sourceReference(), fact.checkedAt()));
    }
    if (eligible.contains(TechnicalDataModuleType.AUXILIARY) && !legacySolderPower(rows)
        && facts.stream().noneMatch(fact -> TechnicalVacuumPower.CMS_INCLUDED.equals(fact.reasonCode()))
        && missingPower(context.materialOrganizationCode(), context.productModel())) {
      result.put("AUXILIARY", TechnicalVacuumPower.missing(result.containsKey("AUXILIARY"), context.productModel(), context.scanAt()));
    }
    return result;
  }

  void open(QuoteTechTask task, Recipient person, List<String> returned, Set<String> requested) {
    if (requested.isEmpty()) return;
    var rows = modules.selectByTaskId(task.getId());
    var current = missing(task, rows, recipients.current(task.getId()));
    var additions = assignMissing(task, person, rows, current, requested);
    if (!additions.isEmpty()) recipients.extendReturnedScope(person, returned, additions);
  }

  private List<String> assignMissing(QuoteTechTask task, Recipient person, List<QuoteTechModule> rows,
      Map<String, TechnicalDataModuleRequirement> current, Set<String> requested) {
    var additions = new ArrayList<String>();
    for (var row : rows) {
      var next = current.get(row.getModuleType());
      if (next == null || !requested.contains(next.moduleType())) continue;
      if (!"PRICE".equals(next.moduleType())) shared.requireOwnership(row.getProductId(), next.moduleType());
      if (modules.refreshRequirement(row.getId(),row.getRowVersion(),next,"PENDING") != 1)
        throw new IllegalStateException("待补材料已变化，请刷新退回结果");
      additions.add(next.moduleType());
    }
    if (!additions.isEmpty()) recipients.assignModules(task.getId(), Map.of(person.userId(), additions), Map.of(person.userId(), person.name()));
    return additions;
  }
}
