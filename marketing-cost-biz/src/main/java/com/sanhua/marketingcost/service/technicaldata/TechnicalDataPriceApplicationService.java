package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 协调价格草稿、真实需求和料号占用；审批继续走原人员分支。 */
@Service
public class TechnicalDataPriceApplicationService {
  private final TechnicalDataUnchangedModuleReuse reuse;
  private final TechnicalDataReadPolicy readPolicy;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final TechnicalDataPriceRequirements requirements;
  private final TechnicalDataPriceReferences references;
  private final TechnicalDataPriceOwnership ownership;
  private final TechnicalDataPricePublication publication;
  private final com.sanhua.marketingcost.formula.normalize.FormulaNormalizer normalizer;

  public TechnicalDataPriceApplicationService(QuoteTechnicalDataRepository repository, TechnicalDataTaskRepository tasks,
      TechnicalDataVersionContentCodec codec, TechnicalDataSourceSnapshotFactory snapshots,
      TechnicalDataPriceRequirements requirements, TechnicalDataPriceReferences references, TechnicalDataPriceOwnership ownership, TechnicalDataPricePublication publication, TechnicalDataReadPolicy readPolicy, TechnicalDataUnchangedModuleReuse reuse,
      com.sanhua.marketingcost.formula.normalize.FormulaNormalizer normalizer) {
    this.normalizer=normalizer;
    this.reuse = reuse;
    this.readPolicy=readPolicy;
    this.repository = repository; this.tasks = tasks; this.codec = codec; this.snapshots = snapshots;
    this.publication = publication;
    this.requirements = requirements; this.references = references; this.ownership = ownership;
  }

  @Transactional(readOnly = true)
  public TechnicalDataPriceResponse get(Long productId, Long versionId, TechnicalDataActor actor) {
    return read(productId, versionId, actor, false, requirements::check);
  }

  TechnicalDataPriceResponse read(Long productId, Long versionId, TechnicalDataActor actor, boolean forEdit,
      java.util.function.BiFunction<QuoteTechTask, QuoteTechProduct, TechnicalDataPriceRequirementsResponse> demandSource) {
    var scope = scope(productId, actor, null);
    Long selected = readPolicy.readVersion(scope.product(), scope.module(), actor, versionId);
    var version = selected == null ? null : repository.findVersion(selected).orElseThrow(() -> invalid("价格版本不存在"));
    if (version != null && !Objects.equals(version.getProductId(), productId)) throw forbidden("不能读取其他产品的价格版本");
    boolean historical = versionId != null || version != null && !"DRAFT".equals(version.getVersionStatus());
    boolean editable = !historical && actor.canEditModule(scope.task(), scope.module());
    if (forEdit && !editable) throw forbidden("当前价格模块未分派给本人或已送审");
    // 已送审/批准资料只读冻结内容；跨月查看原资料不能触发原月份的价格准备。
    var check = historical ? null : demandSource.apply(scope.task(), scope.product());
    var sharedSnapshot = historical ? codec.readReferenceSnapshot(version.getReferenceSnapshotJson()).stream()
        .filter(row -> "PRICE".equals(row.moduleType()) && "TECH_PRICE_SHARED".equals(row.referenceSourceType()))
        .map(row -> codec.sharedPrices(row.referenceSnapshotJson())).findFirst().orElse(null) : null;
    if (sharedSnapshot != null) check = sharedSnapshot.requirements();
    var content = codec.prices(version);
    var rowIssues = !historical && check != null ? issuesByItemKey(content, check) : Map.<String, List<String>>of();
    var issues = !historical && check != null ? issues(check, rowIssues) : List.<String>of();
    var owners = sharedSnapshot != null ? sharedSnapshot.owners() : check == null ? List.<TechnicalDataPriceOwner>of() : check.items().stream()
        .filter(row -> row.requiresEntry() || Set.of("SHARED", "ASSIGNED").contains(row.status()))
        .map(row -> {
          var owner = ownership.forRequirement(productId, row, scope.task().getBusinessUnitType());
          return owner == null ? null : owner.forItem(row);
        }).filter(Objects::nonNull)
        .filter(owner -> Objects.equals(owner.businessUnit(), scope.task().getBusinessUnitType())
            && Objects.equals(owner.organizationCode(), scope.task().getApplicableOrgCode())).toList();
    return new TechnicalDataPriceResponse(scope.task().getId(), productId, scope.product().getRowVersion(), selected,
        version == null ? null : version.getVersionStatus(), scope.module().getModuleStatus(),
        editable, historical, content, check, owners, issues, publication.statuses(version), rowIssues);
  }

  @Transactional(readOnly = true)
  public List<TechnicalDataPriceReference> references(Long productId, String searchBy, String keyword, TechnicalDataActor actor) {
    return references.search(scope(productId, actor, null).task(), searchBy, keyword);
  }

  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"},productArgument=0)
  public TechnicalDataPriceResponse save(Long productId, TechnicalDataPriceSaveRequest request, TechnicalDataActor actor) {
    saveCurrent(productId, request, actor, null);
    return get(productId, null, actor);
  }

  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"},productArgument=0)
  public void saveCurrent(Long productId, TechnicalDataPriceSaveRequest request,
      TechnicalDataActor actor, TechnicalDataPriceRequirementsResponse current) {
    if (request == null || request.getExpectedVersion() == null || request.getExpectedVersion() < 0
        || request.getItems() == null || request.getItems().size() > 500 || !request.getUnknownFields().isEmpty()) throw invalid("价格请求缺少版本或包含不支持的字段");
    var scope = scope(productId, actor, request.getExpectedVersion());
    if (!scope.activeProduct() || !actor.canEditModule(scope.task(), scope.module())) throw forbidden("当前价格模块未分派给本人或已送审");
    if (current!=null && !Objects.equals(request.getRequirementsFingerprint(),current.fingerprint()))
      throw conflict("价格需求或来源已变化，请重新检查；本次输入仍保留");
    var check = current==null?requirements.check(scope.task(), scope.product()):current;
    if (!check.items().isEmpty() && check.items().stream().allMatch(r -> !r.fixedOnly() && "REVISION".equals(r.status()))
        && reuse.save(scope.product(),scope.module(),request,actor.userId())) {
      var saved=codec.prices(repository.findVersion(scope.product().getCurrentEditVersionId()).orElseThrow());
      for (var item:saved.items()) if (ownership.personal(productId,item,scope.task().getBusinessUnitType())==null)
        throw conflict("原补价归属或适用范围已变化，请重新核对");
      return;
    }
    if (!Objects.equals(request.getRequirementsFingerprint(), check.fingerprint())) throw conflict("价格需求或来源已变化，请重新检查；本次输入仍保留");
    var missing = check.items().stream().filter(TechnicalDataPriceRequirement::requiresEntry).toList();
    if (missing.isEmpty() && !check.issues().isEmpty()) throw invalid(String.join("；", check.issues()));
    boolean sharedOnly = missing.isEmpty() && request.getItems().isEmpty() && !check.items().isEmpty()
        && check.items().stream().allMatch(row -> Set.of("AVAILABLE", "SHARED").contains(row.status()));
    if (missing.isEmpty() && !sharedOnly) throw conflict("当前已无缺价，无需继续补录，请重新检查资料");

    ownership.require(scope.module().getId(),scope.task().getBusinessUnitType(),missing);
    var content=previewContent(scope.task(),request,missing);
    var issues = issues(content, check);
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = draft(scope.product(), actor, now);
    draft.setPriceItemsJson(codec.pricesJson(content)); draft.setUpdatedBy(actor.userId());
    if (repository.updateDraftVersion(draft, draft.getRowVersion(), now) != 1) throw conflict("价格草稿已变化，请刷新后保存");
    var module = scope.module(); module.setCurrentVersionId(draft.getId()); module.setEntryMode("MANUAL");
    module.setModuleStatus(issues.isEmpty() ? "READY" : "EDITING");
    module.setLastValidationCode(issues.isEmpty() ? sharedOnly ? "PRICE_SHARED_COMPLETE" : "PRICE_COMPLETE" : "PRICE_INCOMPLETE");
    module.setLastValidationMessage(issues.isEmpty() ? sharedOnly ? "已有资料，无需重复补录" : "缺价项填写完整，待确认提交" : validationSummary(issues));
    var sharedRows = check.items().stream().filter(row -> "SHARED".equals(row.status()) || sharedOnly && "AVAILABLE".equals(row.status())).toList();
    if (!sharedRows.isEmpty()) {
      var sharedOwners = sharedRows.stream().map(row -> {var owner=ownership.find(row.claimKey(scope.task().getBusinessUnitType()));return owner==null?null:owner.forItem(row);}).filter(Objects::nonNull).toList();
      module.setReferenceSourceType("TECH_PRICE_SHARED");
      module.setReferenceSourceId(sharedOwners.stream().map(row -> String.valueOf(row.taskId())).distinct().collect(java.util.stream.Collectors.joining(",")));
      module.setReferenceFingerprint(check.fingerprint());
      module.setReferenceSnapshotJson(codec.sharedPricesJson(new TechnicalDataPriceSharedSnapshot(
          new TechnicalDataPriceRequirementsResponse(sharedRows, List.of(), check.fingerprint()), sharedOwners)));
    } else if ("TECH_PRICE_SHARED".equals(module.getReferenceSourceType())) {
      module.setReferenceSourceType(null); module.setReferenceSourceId(null);
      module.setReferenceFingerprint(null); module.setReferenceSnapshotJson(null);
    }
    if (repository.updateModule(module, module.getRowVersion(), now) != 1) throw conflict("价格模块已变化，请刷新后保存");
    scope.product().setCurrentEditVersionId(draft.getId()); scope.product().setProductStatus("EDITING");
    if (repository.updateProductPointers(scope.product(), scope.product().getRowVersion(), now) != 1) throw conflict("产品资料已变化，请刷新后保存");
  }

  private static String validationSummary(List<String> issues) {
    String detail = String.join("；", issues);
    if (detail.length() <= 1000) return detail;
    return "还有 " + issues.size() + " 项校验提示，请打开价格补录查看明细";
  }

  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"},productArgument=0)
  public TechnicalDataPriceResponse recheckPublication(Long productId, TechnicalDataActor actor) {
    if (actor != null && actor.oaSession()) throw forbidden("OA 补录链接不能发布价格资料");
    var found = repository.findProduct(productId).orElseThrow(() -> invalid("补录产品不存在"));
    var scope = scope(productId, actor, found.getRowVersion());
    if (!TechnicalDataSubmissionState.submitted(scope.module().getModuleStatus()) || scope.module().getCurrentVersionId() == null) throw conflict("价格尚未成功提交");
    var version = repository.lockVersion(scope.module().getCurrentVersionId()).orElseThrow();
    publication.publish(scope.task(), scope.product(), version);
    return get(productId, null, actor);
  }

  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PRICE"},productArgument=0)
  public void claimForDispatch(Long productId) {
    var product = repository.findProduct(productId).orElseThrow();
    var task = repository.findTask(product.getTaskId()).orElseThrow();
    var check = requirements.check(task, product);
    if (!check.issues().isEmpty()) throw invalid(String.join("；", check.issues()));
    var module=tasks.findModules(productId).stream().filter(m -> "PRICE".equals(m.getModuleType())).findFirst().orElseThrow();
    ownership.require(module.getId(),task.getBusinessUnitType(),check.items());
  }

  /** 整单提交时只记录已有资料的引用，不要求消费产品再打开价格表保存一遍。 */
  @Transactional
  public void prepareSharedReference(Long taskId, TechnicalDataActor actor) {
    var products = tasks.findProducts(taskId);
    if (products.size() != 1) return;
    var product = products.getFirst();
    var scope = scope(product.getId(), actor, null);
    if (!actor.canEditModule(scope.task(), scope.module())) return;
    var version = product.getCurrentEditVersionId() == null ? null : repository.findVersion(product.getCurrentEditVersionId()).orElse(null);
    var current = codec.prices(version);
    var checked = requirements.check(scope.task(), product);
    if (!checked.issues().isEmpty() || checked.items().isEmpty()) return;
    if (checked.items().stream().anyMatch(TechnicalDataPriceRequirement::requiresEntry)) {
      if (current==null || !"EDITING".equals(scope.module().getModuleStatus()) || !issues(current,checked).isEmpty()) return;
      var module=scope.module();
      module.setModuleStatus("READY");
      module.setLastValidationCode("PRICE_COMPLETE");
      module.setLastValidationMessage("当前缺价项填写完整，待确认提交");
      if(repository.updateModule(module,module.getRowVersion(),LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE))!=1)
        throw conflict("价格模块已变化，请刷新后提交");
      return;
    }
    if (checked.items().stream().anyMatch(row -> !Set.of("AVAILABLE","SHARED").contains(row.status()))) return;
    if(current!=null && current.items().isEmpty() && "READY".equals(scope.module().getModuleStatus())
        && checked.fingerprint().equals(scope.module().getReferenceFingerprint())) return;
    var request = new TechnicalDataPriceSaveRequest();
    request.setExpectedVersion(product.getRowVersion()); request.setRequirementsFingerprint(checked.fingerprint()); request.setItems(List.of());
    save(product.getId(), request, actor);
  }

  public List<String> validateCurrent(QuoteTechProduct product, QuoteTechDataVersion version) {
    var task = repository.findTask(product.getTaskId()).orElseThrow();
    boolean shared = tasks.findModules(product.getId()).stream().anyMatch(module ->
        "PRICE".equals(module.getModuleType()) && "TECH_PRICE_SHARED".equals(module.getReferenceSourceType()));
    var check = requirements.check(task, product);
    var content = applicableContent(codec.prices(version),check);
    var problems = new ArrayList<>(issues(content, check));
    if (content != null && content.items() != null) for (var row : content.items()) {
      if (row.reference() != null) {
        try { references.verifySaved(task, row.reference()); }
        catch (RuntimeException exception) { problems.add(row.materialNo() + "：" + exception.getMessage()); }
      }
    }
    return List.copyOf(problems);
  }

  /** Copies only the current applicable entries into a new submission; the working draft and history stay intact.
   * Original explicit corrections remain demands through ownedRevisions in the shared requirement service. */
  Prices submissionContent(QuoteTechProduct product,QuoteTechDataVersion version) {
    var task=repository.findTask(product.getTaskId()).orElseThrow();
    var check=requirements.check(task,product);
    if(!check.issues().isEmpty()) throw conflict(String.join("；",check.issues()));
    return applicableContent(codec.prices(version),check);
  }

  private Prices applicableContent(Prices content,TechnicalDataPriceRequirementsResponse check) {
    if(content==null || content.items()==null) return content;
    var keys=check.items().stream().filter(TechnicalDataPriceRequirement::requiresEntry)
        .map(TechnicalDataPriceRequirement::itemKey).collect(java.util.stream.Collectors.toSet());
    return new Prices(content.items().stream().filter(row->keys.contains(row.itemKey())).toList());
  }

  Prices previewContent(QuoteTechTask task,TechnicalDataPriceSaveRequest request,
      List<TechnicalDataPriceRequirement> missing) {
    if(request==null || request.getItems()==null || request.getItems().size()>500 || !request.getUnknownFields().isEmpty())
      throw invalid("价格请求缺少明细或包含未知字段");
    Map<String, TechnicalDataPriceRequirement> byKey = new LinkedHashMap<>();
    missing.forEach(row -> byKey.put(row.itemKey(), row));
    Set<String> entered = new HashSet<>();
    List<PriceItem> items = new ArrayList<>();
    for (var input : request.getItems()) {
      if (input == null || !input.getUnknownFields().isEmpty() || !entered.add(input.getItemKey())) throw invalid("价格行重复或包含不支持的字段");
      var demand = byKey.get(input.getItemKey());
      if (demand == null) throw conflict("该价格行已不属于当前缺价需求，请重新检查");
      String mode = input.getEntryMode();
      if (demand.fixedOnly() && (!"FIXED".equals(mode) || input.getFormula() != null || input.getParameters() != null
          || input.getReferenceId() != null || input.getReferenceFingerprint() != null)) {
        throw invalid("OEM 压缩机只能补录固定不含税单价");
      }
      if (!Set.of("FIXED", "REFERENCE", "MANUAL").contains(Objects.toString(mode, ""))) throw invalid("请选择一种补价方式");
      String formula = null;
      TechnicalDataPriceReference reference = null;
      PriceParameters parameters = null;
      if (!"FIXED".equals(mode)) {
        parameters = input.getParameters();
        if ("REFERENCE".equals(mode) && input.getReferenceId() != null) {
          reference = references.require(task, input.getReferenceId(), input.getReferenceFingerprint());
          if (demand.materialNo() != null && demand.materialNo().startsWith("DRAW-P")
              && !TechnicalDataPricePublication.compatibleReferenceUnit(demand.unit(), reference.unit()))
            throw invalid("参考公式单位与本次采购单位不一致，请选用按" + demand.unit() + "计价的公式，或回到 BOM 补录核对用量");
          formula = reference.formula();
          if (input.getFormula() != null && !Objects.equals(input.getFormula(), formula)) throw invalid("参考方式只修改本次参数；修改公式请切换自行填写");
        } else if ("MANUAL".equals(mode)) {
          formula = text(input.getFormula(), 8000, "公式");
        }
      }
      BigDecimal fixed = "FIXED".equals(mode) ? input.getUnitPrice() : null;
      if (fixed != null && (fixed.precision() > 24 || fixed.scale() > 12)) throw invalid("固定单价超出可保存精度");
      items.add(new PriceItem(demand.itemKey(), demand.materialNo(), demand.organizationCode(), demand.unit(), demand.currency(), mode,
          fixed, formula, reference == null ? null : reference.materialNo(), reference == null ? null : "PRICE_LINKED:" + reference.id(),
          parameters, reference, text(input.getNotes(), 2000, "说明"),demand.specification(),
          demand.specification()==null?null:demand.name()));
    }
    return new Prices(items);
  }

  List<String> validateInput(PriceItem item, boolean fixedOnly) {
    if (fixedOnly && item != null && !"FIXED".equals(item.entryMode())) {
      return List.of("OEM 压缩机只能补录固定不含税单价");
    }
    return validateInput(item);
  }

  List<String> validateInput(PriceItem item) {
    var result=new ArrayList<>(TechnicalDataPriceRules.validate(item));
    if(item==null || "FIXED".equals(item.entryMode()) || item.formula()==null || item.formula().isBlank()) return List.copyOf(result);
    try {
      var variables=normalizer.rowLocalParameters(item.formula());
      var p=item.parameters();
      for(var variable:variables) {
        String label=switch(variable.toLowerCase(java.util.Locale.ROOT)) {
          case "blank_weight" -> p==null || p.blankWeight()==null?"下料重":null;
          case "net_weight" -> p==null || p.netWeight()==null?"净重":null;
          case "process_fee" -> p==null || p.processFee()==null?"加工费":null;
          case "agent_fee" -> p==null || p.agentFee()==null?"代理费":null;
          default -> null;
        };
        if(label!=null) result.add("公式引用了"+label+"，请填写本次参数；未填不等于零");
      }
    } catch(IllegalArgumentException error) { result.add("公式格式需核实："+error.getMessage()); }
    return List.copyOf(result);
  }

  private List<String> issues(Prices content, TechnicalDataPriceRequirementsResponse check) {
    return issues(check, issuesByItemKey(content, check));
  }

  private Map<String, List<String>> issuesByItemKey(Prices content, TechnicalDataPriceRequirementsResponse check) {
    Map<String, PriceItem> entries = new HashMap<>();
    if (content != null && content.items() != null) content.items().forEach(row -> entries.put(row.itemKey(), row));
    Map<String, List<String>> result = new LinkedHashMap<>();
    for (var demand : check.items()) if (demand.requiresEntry()) {
      var problems = validateInput(entries.get(demand.itemKey()), demand.fixedOnly());
      if (!problems.isEmpty()) result.put(demand.itemKey(), problems);
    }
    return result;
  }

  private List<String> issues(TechnicalDataPriceRequirementsResponse check, Map<String, List<String>> rowIssues) {
    List<String> result = new ArrayList<>(check.issues());
    check.items().stream().filter(row -> "ASSIGNED".equals(row.status()))
        .forEach(row -> result.add(row.label() + " 的原资料尚未补齐，请在原任务完成"));
    for (var demand : check.items()) if (demand.requiresEntry()) {
      for (String issue : rowIssues.getOrDefault(demand.itemKey(), List.of())) result.add(demand.label() + "：" + issue);
    }
    return List.copyOf(result);
  }

  Scope scope(Long productId, TechnicalDataActor actor, Integer expected) {
    var found = repository.findProduct(productId).orElseThrow(() -> invalid("补录产品不存在"));
    var task = (expected == null ? repository.findTask(found.getTaskId()) : repository.lockTask(found.getTaskId())).orElseThrow();
    var product = expected == null ? found : repository.lockProduct(productId).orElseThrow();
    if (expected != null && product.getCurrentEditVersionId() != null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    var modules = expected == null ? tasks.findModules(productId) : repository.lockModules(productId);
    if (actor == null || !actor.canReadTask(task, modules)) throw forbidden("无权读取此补录产品");
    var module = modules.stream().filter(row -> "PRICE".equals(row.getModuleType())).findFirst().orElseThrow(() -> invalid("产品没有价格模块"));
    if (expected != null && !Objects.equals(product.getRowVersion(), expected)) throw conflict("资料已被其他会话修改，请刷新后重试");
    return new Scope(task, product, module, modules);
  }

  private QuoteTechDataVersion draft(QuoteTechProduct product, TechnicalDataActor actor, LocalDateTime now) {
    if (product.getCurrentEditVersionId() != null) {
      var value = repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
      if (!"DRAFT".equals(value.getVersionStatus()) || !Objects.equals(value.getProductId(), product.getId())) throw conflict("当前版本不能覆盖");
      return value;
    }
    var value = new QuoteTechDataVersion(); var profile = snapshots.readProfile(product.getSourceSnapshotJson());
    value.setProductId(product.getId()); value.setVersionNo(repository.maxVersionNo(product.getId()) + 1);
    value.setVersionStatus("DRAFT"); value.setContentSchemaVersion(2); value.setProductModel(profile.productModel());
    value.setNewProductFlag(Boolean.TRUE.equals(profile.newProduct()) ? 1 : 0);
    value.setPackageTotalAmount(BigDecimal.ZERO); value.setAuxiliaryTotalAmount(BigDecimal.ZERO); value.setSalaryTotalAmount(BigDecimal.ZERO);
    value.setRowVersion(0); value.setCreatedBy(actor.userId()); value.setUpdatedBy(actor.userId()); value.setCreatedAt(now); value.setUpdatedAt(now);
    return repository.insertVersion(value);
  }
  private String text(String value, int limit, String field) {
    if (value != null && value.length() > limit) throw invalid(field + "过长");
    return value == null || value.isBlank() ? null : value.trim();
  }
  record Scope(QuoteTechTask task, QuoteTechProduct product, QuoteTechModule module, List<QuoteTechModule> modules) {
    boolean activeProduct() {
      return Integer.valueOf(2).equals(product.getContentSchemaVersion()) && Integer.valueOf(1).equals(product.getActiveFlag());
    }
  }
  private static TechnicalDataTaskException invalid(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message); }
  private static TechnicalDataTaskException forbidden(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, message); }
  private static TechnicalDataTaskException conflict(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, message); }
}
