package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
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
  private final TechnicalDataCostingSources costing;
  private final TechnicalDataPublicSourceCheck sources;
  private final TechnicalDataSharedModules shared;
  private final QuoteTechModuleMapper modules;
  private final TechnicalDataOaRecipientRepository recipients;
  private final TechnicalDataPriceRequirements prices;
  private final QuoteTechnicalDataRepository products;

  public TechnicalDataGalleryReturnMaterials(TechnicalDataCostingSources costing, TechnicalDataPublicSourceCheck sources,
      TechnicalDataSharedModules shared, QuoteTechModuleMapper modules, TechnicalDataOaRecipientRepository recipients,
      TechnicalDataPriceRequirements prices, QuoteTechnicalDataRepository products) {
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
    var task = tasks.selectByIdForUpdate(taskId);
    var rows = modules.selectByTaskId(taskId);
    if (actor == null || !actor.canReadTask(task, rows) || !actor.canEdit())
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "无权处理该补录任务");
    if (!Integer.valueOf(1).equals(task.getActiveFlag()) || !"PUBLISHED".equals(task.getExternalTaskStatus())
        || !Set.of("PENDING", "IN_PROGRESS", "PARTIALLY_RETURNED", "RETURNED").contains(task.getTaskStatus())) return List.of();
    var people = recipients.current(taskId);
    if (people.size() != 1) return List.of();
    var person = people.getFirst();
    if (!"OPEN".equals(person.todoStatus())
        || person.latestSubmissionId() == null && person.revisionModules() != null
        || !"CONFIRMED".equals(person.dispatchStatus()) || !actor.admin() && !Objects.equals(actor.userId(), person.userId()))
      return List.of();
    var confirmed = missing(task, rows, people);
    var additions = assignMissing(task, person, rows, confirmed, confirmed.keySet());
    if (!additions.isEmpty()) {
      if (person.latestSubmissionId() == null) recipients.extendOpenScope(taskId, person.userId(), additions);
      else recipients.extendReturnedScope(person, person.processingModules(), additions);
    }
    return additions;
  }

  Map<String,TechnicalDataModuleRequirement> missing(QuoteTechTask task, List<QuoteTechModule> rows, List<Recipient> people) {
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
              TechnicalDataProductMaterialCheck.PROPERTY_AVAILABLE, "CMS_AUXILIARY_AVAILABLE", "BOM_SOLDER_AVAILABLE").contains(reason)) {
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
    if (!eligible.isEmpty()) for (var fact : sources.previewDataSources(context, eligible)) {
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
