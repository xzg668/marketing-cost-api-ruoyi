package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageReferenceResponse.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 包装草稿与本人模块版本的事务边界；来源查询和用量规则独立维护。 */
@Service
public class TechnicalDataPackageApplicationService {
  @org.springframework.beans.factory.annotation.Autowired
  private TechnicalDataPriceRequirements priceRequirements;
  private final TechnicalDataUnchangedModuleReuse reuse;
  private final TechnicalDataReadPolicy readPolicy;
  private final TechnicalDataSharedModules sharedModules;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataPackageSourceQuery sources;

  public TechnicalDataPackageApplicationService(QuoteTechnicalDataRepository repository,
      TechnicalDataTaskRepository tasks, TechnicalDataSourceSnapshotFactory snapshots,
      TechnicalDataVersionContentCodec codec, TechnicalDataPackageSourceQuery sources, TechnicalDataSharedModules sharedModules, TechnicalDataReadPolicy readPolicy, TechnicalDataUnchangedModuleReuse reuse) {
    this.reuse = reuse;
    this.readPolicy=readPolicy;
    this.sharedModules = sharedModules;
    this.repository = repository; this.tasks = tasks; this.snapshots = snapshots;
    this.codec = codec; this.sources = sources;
  }

  @Transactional(readOnly = true)
  public TechnicalDataPackageResponse get(Long productId, Long versionId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    Long selected = readPolicy.readVersion(scope.product(), scope.module(), actor, versionId);
    var version = selected == null ? null : repository.findVersion(selected).orElseThrow(() -> invalid("包装版本不存在"));
    if (version != null && !Objects.equals(version.getProductId(), productId)) throw forbidden("不能读取其他产品包装版本");
    var packaging = codec.packaging(version);
    var rows = version == null ? List.<QuoteTechPackageItem>of() : repository.findPackageItems(version.getId());
    var uploadedPrice = TechnicalPackageFixedPrices.uploadedPrices(rows, () -> codec.prices(version));
    boolean historical = versionId != null || version != null && !"DRAFT".equals(version.getVersionStatus());
    boolean currentFormat = packaging != null && packaging.entryMode() != null;
    var issues = !historical && Objects.equals(scope.module().getRequiredFlag(), 1)
        ? TechnicalDataPackageRules.validate(packaging, rows) : List.<String>of();
    var items = rows.stream().map(row -> {
      var evidence = currentFormat ? codec.packageEvidence(row) : null;
      BigDecimal perProduct = currentFormat && TechnicalDataPackageRules.canCalculate(packaging, row)
          ? TechnicalDataPackageRules.perProduct(packaging, row) : null;
      return new TechnicalDataPackageResponse.Item(row.getId(), row.getLineNo(), row.getComponentMaterialNo(), row.getComponentName(),
          evidence == null ? null : evidence.model(), row.getComponentSpec(), row.getQuantity(), row.getOriginalUnit(), row.getRemark(),
          evidence, perProduct, uploadedPrice.apply(row));
    }).toList();
    return new TechnicalDataPackageResponse(scope.task().getId(), productId, scope.product().getMaterialNo(),
        scope.product().getProductName(), version == null ? snapshots.readProfile(scope.product().getSourceSnapshotJson()).productModel() : version.getProductModel(),
        scope.product().getAccountingMonth(), selected, version == null ? null : version.getVersionNo(), version == null ? null : version.getVersionStatus(),
        scope.product().getRowVersion(), scope.module().getModuleStatus(), currentFormat ? packaging.entryMode() : scope.module().getEntryMode(),
        !historical && (actor.canEditModule(scope.task(), scope.module()) || readPolicy.canAdjustPackage(actor, scope.module())), historical, packaging, items, issues);
  }

  @Transactional(readOnly = true)
  public TechnicalDataPackageReferenceResponse references(Long productId, String keyword, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    return sources.references(scope.task(), scope.product(), keyword);
  }

  @Transactional(readOnly = true)
  public TechnicalDataPriceRequirementsResponse previewPrices(Long productId, List<String> materialCodes, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    if (!actor.canEditModule(scope.task(), scope.module()) && !actor.canTryAssignedModule(scope.task(), scope.module())) throw forbidden("无权预览此产品包装");
    return priceRequirements.previewPackage(scope.task(), scope.product(), materialCodes);
  }

  @Transactional(readOnly = true)
  public List<ChildOption> children(Long productId, String keyword, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    return sources.children(scope.task(), scope.product(), keyword);
  }

  @Transactional(readOnly = true)
  public List<TechnicalDataPackageSourceQuery.MaterialOption> materials(Long productId, String keyword, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    if (!actor.canEditModule(scope.task(), scope.module()) && !actor.canTryAssignedModule(scope.task(), scope.module())) throw forbidden("无权预览此产品包装");
    return sources.materials(scope.task(), keyword);
  }

  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"PACKAGE","PRICE"},productArgument=0)
  public TechnicalDataPackageResponse save(Long productId, TechnicalDataPackageSaveRequest request, TechnicalDataActor actor) {
    if (request == null || request.getExpectedVersion() == null || request.getExpectedVersion() < 0
        || !request.getUnknownFields().isEmpty() || request.getItems() == null || request.getItems().size() > 500
        || !TechnicalDataPackageRules.ENTRY_MODES.contains(Objects.toString(request.getEntryMode(), ""))) throw invalid("包装请求不完整或包含未知字段");
    var scope = scope(productId, actor, request.getExpectedVersion());
    boolean adjustment = readPolicy.canAdjustPackage(actor, scope.module());
    if (!Objects.equals(scope.product().getContentSchemaVersion(), 2) || !Objects.equals(scope.product().getActiveFlag(), 1)
        || !adjustment && !actor.canEditModule(scope.task(), scope.module())) throw forbidden("当前包装模块未分派给本人或已送审");
    sharedModules.requireOwnership(productId, "PACKAGE");
    if (!adjustment && reuse.save(scope.product(), scope.module(), request, actor.userId())) return get(productId, null, actor);
    if (!"MISSING".equals(scope.module().getSourceAvailability())) throw invalid("请先核实本产品的包装缺口");
    var prepared=previewInput(scope.task(),scope.product(),request);
    var packaging=prepared.content();var items=prepared.items();var issues=prepared.issues();
    if (adjustment) requireSameUpload(scope, prepared);
    var priceIssues = priceRequirements.validatePackagePrices(scope.task(), scope.product(), packaging, items);
    if (!priceIssues.isEmpty()) throw conflict(String.join("；", priceIssues));
    var evidence=packaging.source();
    // 草稿可缺母件底数或尚未选子件；已填写的行必须真实完整，提交另做完整性校验。
    if (issues.stream().anyMatch(message -> message.startsWith("第 "))) throw invalid(String.join("；", issues));
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = draft(scope.product(), actor, now);
    revisePackagePrices(scope, draft, items, actor, adjustment);
    repository.deleteAllPackageItemsIfDraft(draft.getId());
    if (!items.isEmpty() && repository.insertPackageItemsIfDraft(draft.getId(), items) != items.size()) throw conflict("包装草稿保存失败");
    draft.setPackagingJson(codec.packagingJson(packaging));
    // 子件计价采用当期价格，手填金额保存在本模块快照中。
    draft.setPackageTotalAmount(BigDecimal.ZERO); draft.setUpdatedBy(actor.userId());
    if (repository.updateDraftVersion(draft, draft.getRowVersion(), now) != 1) throw conflict("包装草稿已变化，请刷新后保存");
    boolean directAmount = TechnicalDataPackageRules.isDirectAmount(packaging);
    var module = scope.module();
    module.setEntryMode(directAmount ? "MANUAL" : request.getEntryMode());
    module.setCurrentVersionId(draft.getId());
    module.setModuleStatus(issues.isEmpty() ? "READY" : "EDITING");
    module.setReferenceSourceType(evidence == null ? null : "U9_BOM");
    module.setReferenceSourceId(evidence == null ? null : evidence.parentNodeId().toString());
    module.setReferenceSourceVersion(evidence == null ? null : evidence.buildBatchId());
    module.setReferenceFingerprint(evidence == null ? null : evidence.fingerprint());
    module.setReferenceSnapshotJson(evidence == null ? null : codec.packagingJson(packaging));
    module.setReferencedAt(evidence == null ? null : now);
    module.setLastValidationCode(issues.isEmpty() ? "PACKAGE_VERIFIED" : "PACKAGE_INCOMPLETE");
    module.setLastValidationMessage(!issues.isEmpty() ? String.join("；", issues)
        : directAmount ? "每件产品的包装费用已填写" : "包装母件底数及子件用量已核实");
    if (repository.updateModule(module, module.getRowVersion(), now) != 1) throw conflict("包装模块已变化，请刷新后保存");
    scope.product().setCurrentEditVersionId(draft.getId()); scope.product().setProductStatus("EDITING");
    if (repository.updateProductPointers(scope.product(), request.getExpectedVersion(), now) != 1) throw conflict("产品资料已变化，请刷新后保存");
    repository.markTaskInProgress(scope.task().getId(), actor.userId(), now);
    return get(productId, null, actor);
  }

  private void revisePackagePrices(Scope scope, QuoteTechDataVersion draft, List<QuoteTechPackageItem> items,
      TechnicalDataActor actor, boolean financeAdjustment) {
    if (scope.product().getLatestSubmittedVersionId() == null
        || items.stream().noneMatch(row -> TechnicalDataPackageRules.uploadedUnitPrice(row) != null)) return;
    // 财务只能调整原包装行，仍由同一办理人提交。不得改写另一办理人、其他版本或共享来源。
    boolean sameDraft = tasks.findModules(scope.product().getId()).stream().anyMatch(module ->
        TechnicalDataPriceRequirements.revisingPrices(scope.product(), module)
            && Integer.valueOf(1).equals(module.getRequiredFlag()) && !Integer.valueOf(0).equals(module.getOaEditAllowed())
            && Objects.equals(module.getCurrentVersionId(), draft.getId())
            && Objects.equals(module.getAssigneeUserId(), scope.module().getAssigneeUserId())
            && (financeAdjustment || actor.canEditModule(scope.task(), module)));
    if (!sameDraft) return;
    var prices = codec.prices(draft);
    if (prices == null) return;
    var owned = priceRequirements.ownedRevisions(scope.task(), scope.product());
    var revised = TechnicalPackageFixedPrices.apply(prices, owned.keySet(), items);
    if (!prices.equals(revised)) draft.setPriceItemsJson(codec.pricesJson(revised));
  }

  private TechnicalDataPackageReferenceBinding referenceBinding(Scope scope, TechnicalDataPackageSaveRequest request) {
    Long draftId = scope.product().getCurrentEditVersionId();
    if (draftId != null) {
      var draft = repository.findVersion(draftId).orElseThrow();
      if (!Objects.equals(draft.getProductId(), scope.product().getId()) || !"DRAFT".equals(draft.getVersionStatus())) throw conflict("当前版本不能覆盖");
      var saved = codec.packaging(draft);
      if (saved != null && "REFERENCE".equals(saved.entryMode()) && saved.source() != null
          && Objects.equals(saved.source().parentNodeId(), request.getReferenceParentNodeId())
          && Objects.equals(saved.source().fingerprint(), request.getReferenceFingerprint())) {
        var current = sources.requireSaved(scope.task(), scope.product(), saved.source());
        if (Objects.equals(current.evidence().fingerprint(), request.getReferenceFingerprint())) {
          return TechnicalDataPackageReferenceBinding.current(current);
        }
        return TechnicalDataPackageReferenceBinding.saved(saved.source(), current, repository.findPackageItems(draftId), codec);
      }
    }
    return TechnicalDataPackageReferenceBinding.current(sources.require(scope.task(), scope.product(),
        request.getReferenceParentNodeId(), request.getReferenceFingerprint()));
  }

  private QuoteTechPackageItem item(Scope scope, TechnicalDataPackageItemRequest input, TechnicalDataPackageReferenceBinding reference, Map<Long, Source> cache, int line, boolean upload) {
    var item = new QuoteTechPackageItem(); item.setLineNo(line); item.setSortSeq(line);
    item.setQuantity(TechnicalDataPackageRules.quantity(input.getQuantity(), "第 " + line + " 行子件用量", false));
    PackageItemEvidence evidence;
    String code = upload ? TechnicalDataPackageRules.uploadCode(input.getComponentMaterialNo(), input.getComponentModel())
        : input.getComponentMaterialNo();
    if (upload && code == null) throw invalid("第 " + line + " 行无有效料号，请填写型号／图号");
    if (upload && input.getComponentMaterialNo() != null && input.getComponentName() != null
        && !input.getComponentName().isBlank() && input.getUnit() != null && !input.getUnit().isBlank()) {
      item.setComponentMaterialNo(text(code, 64, "包装子件料号", true));
      item.setComponentName(text(input.getComponentName(), 255, "包装子件名称", true));
      item.setComponentSpec(text(input.getComponentSpec(), 255, "包装子件规格", false));
      item.setOriginalUnit(text(input.getUnit(), 32, "包装子件单位", true));
      evidence = new PackageItemEvidence(TechnicalDataPackageRules.UPLOAD_CODE,
          text(input.getComponentModel(), 255, "包装子件型号", false), null, null, null, null, null, null, null, null);
    } else if (input.getComponentMaterialNo() != null) {
      if (reference != null || input.getSourceNodeId() != null || input.getSourceParentNodeId() != null
          || input.getSourceFingerprint() != null) {
        throw invalid("料品档案子件只能用于自行录入");
      }
      String materialNo = text(code, 64, "包装子件料号", true);
      var material = sources.requireMaterial(scope.task(), materialNo);
      String unit = text(material.getUnit(), 32, "料品档案单位", true);
      if (input.getUnit() != null && !unit.equals(input.getUnit().trim())) {
        throw conflict("包装子件单位已变化，请重新选择");
      }
      String model = material.getMaterialModel();
      if (model == null || model.isBlank()) model = material.getDrawingNo();
      item.setComponentMaterialNo(material.getMaterialCode());
      item.setComponentName(text(material.getMaterialName(), 255, "料品档案名称", true));
      item.setComponentSpec(text(material.getMaterialSpec(), 255, "料品档案规格", false));
      item.setOriginalUnit(unit);
      item.setSourceReferenceId("MATERIAL:" + material.getMaterialCode());
      item.setSourceReferenceVersion(material.getImportBatchId());
      evidence = new PackageItemEvidence("MATERIAL_MASTER", model, null, null, null,
          material.getImportBatchId(), null, null, null, unit);
    } else if (input.getSourceNodeId() != null) {
      Long parentId = input.getSourceParentNodeId();
      Source source;
      Child child;
      if (reference != null) {
        source = reference.source();
        child = reference.requireChild(parentId, input.getSourceNodeId(), input.getSourceFingerprint());
      } else {
        source = cache.computeIfAbsent(parentId, id -> sources.require(scope.task(), scope.product(), id, input.getSourceFingerprint()));
        if (!Objects.equals(source.evidence().fingerprint(), input.getSourceFingerprint())) throw conflict("子件来源已变化，请重新选择");
        child = source.children().stream().filter(row -> Objects.equals(row.sourceNodeId(), input.getSourceNodeId())).findFirst()
            .orElseThrow(() -> invalid("所选子件不是该包装母件的直接下级"));
      }
      item.setComponentMaterialNo(child.materialNo()); item.setComponentName(child.name()); item.setComponentSpec(child.specification());
      item.setOriginalUnit(text(child.unit(), 32, "来源子件单位", true));
      item.setSourceReferenceId(child.sourceNodeId().toString()); item.setSourceReferenceVersion(source.evidence().buildBatchId());
      evidence = new PackageItemEvidence("U9_BOM", child.model(), source.evidence().parentNodeId(), child.sourceNodeId(), source.evidence().topProductCode(),
          source.evidence().buildBatchId(), child.path(), source.evidence().fingerprint(), child.quantity(), child.unit());
    } else {
      if (reference != null || input.getSourceParentNodeId() != null || input.getSourceFingerprint() != null) throw invalid("参考包装子件必须有实际来源节点");
      String model = text(input.getComponentModel(), 64, "新增子件型号", true);
      item.setComponentMaterialNo(model); item.setComponentName(text(input.getComponentName(), 255, "新增子件名称", true));
      item.setComponentSpec(text(input.getComponentSpec(), 255, "新增子件规格", false));
      item.setOriginalUnit(text(input.getUnit(), 32, "新增子件单位", true));
      evidence = new PackageItemEvidence(TechnicalDataPackageRules.MODEL_CODE, model, null, null, null, null, null, null, null, null);
    }
    var uploaded = input.getUploadedUnitPrice();
    var confirmed = input.getConfirmedUnitPrice();
    if (uploaded != null && confirmed != null) throw invalid("同一包装子件不能同时填写上传单价和缺价补录价");
    if (uploaded != null || confirmed != null) {
      if (!upload || input.getSourceNodeId() != null) throw invalid("仅上传包装表可调整单价");
      var price = (uploaded != null ? uploaded : confirmed).stripTrailingZeros();
      if (price.signum() <= 0 || price.scale() > 8 || price.precision() - price.scale() > 12)
        throw invalid("包装子件单价须大于 0，最多 12 位整数和 8 位小数");
      if (price.scale() < 0) price = price.setScale(0);
      if (uploaded != null) {
        item.setPriceBasisType(TechnicalDataPackageRules.UPLOAD_PREVIEW);
        item.setReferenceUnitPrice(price);
      } else {
        evidence = evidence.withPrice(price);
      }
    }
    item.setStandardQuantity(item.getQuantity()); item.setStandardUnit(item.getOriginalUnit()); item.setConversionFactor(BigDecimal.ONE);
    item.setSourceSnapshotJson(codec.packageEvidenceJson(evidence)); item.setRemark(text(input.getRemark(), 1000, "备注", false));
    return item;
  }

  /** 冻结前再次校验来源仍有效，历史阅读不随公共 BOM 变化。 */
  public List<String> validateCurrent(QuoteTechProduct product, QuoteTechDataVersion version) {
    var packaging = codec.packaging(version); var items = repository.findPackageItems(version.getId());
    var issues = new ArrayList<>(TechnicalDataPackageRules.validate(packaging, items));
    if (!issues.isEmpty() || TechnicalDataPackageRules.isDirectAmount(packaging)) return issues;
    var task = repository.findTask(product.getTaskId()).orElseThrow();
    if ("DRAFT".equals(version.getVersionStatus())) {
      issues.addAll(priceRequirements.validatePackagePrices(task, product, packaging, items));
    }
    var currentByReferenceProduct = new HashMap<String, List<Source>>();
    if (reuse.unchanged(product, version, "PACKAGE")) return List.copyOf(issues);
    try {
      var reference = "REFERENCE".equals(packaging.entryMode()) && packaging.source() != null
          ? TechnicalDataPackageReferenceBinding.saved(packaging.source(), sources.requireSaved(task, product, packaging.source()), items, codec) : null;
      for (var item : items) {
        var evidence = codec.packageEvidence(item);
        if (evidence == null) { issues.add("包装子件缺少来源说明"); continue; }
        if ("U9_BOM".equals(evidence.kind())) {
          if (reference != null) {
            reference.requireChild(evidence.parentNodeId(), evidence.sourceNodeId(), evidence.sourceFingerprint());
            continue;
          }
          var current = currentByReferenceProduct.computeIfAbsent(evidence.sourceTopProductCode(),
              code -> sources.forProduct(task, product, code));
          long matchingChildren = current.stream().flatMap(source -> source.children().stream()).filter(child ->
              Objects.equals(child.path(), evidence.sourcePath()) && Objects.equals(child.materialNo(), item.getComponentMaterialNo())
                  && Objects.equals(child.unit(), item.getOriginalUnit()) && child.quantity() != null && evidence.sourceQuantity() != null
                  && child.quantity().compareTo(evidence.sourceQuantity()) == 0).count();
          if (matchingChildren != 1) issues.add("包装子件来源已变化，请重新查询");
        } else if ("MATERIAL_MASTER".equals(evidence.kind())) {
          var material = sources.requireMaterial(task, item.getComponentMaterialNo());
          if (!Objects.equals(item.getOriginalUnit(), text(material.getUnit(), 32, "料品档案单位", true))) {
            issues.add("包装子件单位已变化，请重新选择");
          }
        } else if (!TechnicalDataPackageRules.declaredCode(item, evidence)
            && !("MANUAL".equals(evidence.kind()) && Objects.equals(evidence.model(), item.getComponentMaterialNo()))) {
          issues.add("新增包装料号必须与填写的型号一致");
        }
      }
    } catch (RuntimeException exception) { issues.add(exception.getMessage() == null ? "包装来源检查失败，请重新查询" : exception.getMessage()); }
    return List.copyOf(issues);
  }

  private void requireSameUpload(Scope scope, Prepared prepared) {
    var saved = repository.findPackageItems(scope.module().getCurrentVersionId());
    if (!"UPLOAD".equals(prepared.content().entryMode()) || !prepared.issues().isEmpty()
        || saved.size() != prepared.items().size()) throw forbidden("只能调整已上传包装的单价、用量和母件底数");
    for (int i = 0; i < saved.size(); i++) {
      var old = saved.get(i);
      var row = prepared.items().get(i);
      var original = codec.packageEvidence(old);
      var next = codec.packageEvidence(row);
      if (!Objects.equals(TechnicalDataPackageRules.priceCode(old, original), row.getComponentMaterialNo())
          || !Objects.equals(old.getComponentName(), row.getComponentName())
          || !Objects.equals(old.getComponentSpec(), row.getComponentSpec())
          || !Objects.equals(old.getOriginalUnit(), row.getOriginalUnit())
          || !Objects.equals(old.getRemark(), row.getRemark()) || original == null || next == null
          || !original.withPrice(null).equals(next.withPrice(null))) throw forbidden("不能改换包装子件，请由原办理人重新上传");
    }
  }

  private Scope scope(Long productId, TechnicalDataActor actor, Integer expected) {
    var found = repository.findProduct(productId).orElseThrow(() -> invalid("补录产品不存在"));
    var task = (expected == null ? repository.findTask(found.getTaskId()) : repository.lockTask(found.getTaskId())).orElseThrow();
    var product = expected == null ? found : repository.lockProduct(productId).orElseThrow();
    if (expected != null && product.getCurrentEditVersionId() != null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    var modules = expected == null ? tasks.findModules(productId) : repository.lockModules(productId);
    if (actor == null || !actor.canReadTask(task, modules)) throw forbidden("无权读取此补录产品");
    var module = modules.stream().filter(row -> "PACKAGE".equals(row.getModuleType())).findFirst().orElseThrow(() -> invalid("产品没有包装模块"));
    if (expected != null && !Objects.equals(product.getRowVersion(), expected)) throw conflict("资料已被其他会话修改，请刷新后重试");
    return new Scope(task, product, module);
  }

  private QuoteTechDataVersion draft(QuoteTechProduct product, TechnicalDataActor actor, LocalDateTime now) {
    if (product.getCurrentEditVersionId() != null) {
      var draft = repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
      if (!Objects.equals(draft.getProductId(), product.getId()) || !"DRAFT".equals(draft.getVersionStatus())) throw conflict("当前版本不能覆盖");
      return draft;
    }
    var draft = new QuoteTechDataVersion(); var profile = snapshots.readProfile(product.getSourceSnapshotJson());
    draft.setProductId(product.getId()); draft.setVersionNo(repository.maxVersionNo(product.getId()) + 1);
    draft.setVersionStatus("DRAFT"); draft.setContentSchemaVersion(2); draft.setProductModel(profile.productModel());
    draft.setNewProductFlag(Boolean.TRUE.equals(profile.newProduct()) ? 1 : 0);
    draft.setPackageTotalAmount(BigDecimal.ZERO); draft.setAuxiliaryTotalAmount(BigDecimal.ZERO); draft.setSalaryTotalAmount(BigDecimal.ZERO);
    draft.setRowVersion(0); draft.setCreatedBy(actor.userId()); draft.setUpdatedBy(actor.userId()); draft.setCreatedAt(now); draft.setUpdatedAt(now);
    return repository.insertVersion(draft);
  }

  private String text(String value, int max, String label, boolean required) {
    String normalized = value == null ? null : value.trim();
    if (required && (normalized == null || normalized.isEmpty())) throw invalid(label + "不能为空");
    if (normalized != null && normalized.length() > max) throw invalid(label + "最多 " + max + " 字");
    return normalized;
  }
  private record Scope(QuoteTechTask task, QuoteTechProduct product, QuoteTechModule module) {}
  private static TechnicalDataTaskException invalid(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message); }
  private static TechnicalDataTaskException forbidden(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, message); }
  private static TechnicalDataTaskException conflict(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, message); }
  record Prepared(Packaging content,List<QuoteTechPackageItem> items,List<String> issues) {}

  /** Read and validate the authorized current input without allocating or writing a draft. */
  Prepared previewInput(QuoteTechTask task, QuoteTechProduct product, TechnicalDataPackageSaveRequest request) {
    if(request==null || !request.getUnknownFields().isEmpty() || request.getItems()==null || request.getItems().size()>500
        || !TechnicalDataPackageRules.ENTRY_MODES.contains(Objects.toString(request.getEntryMode(),""))) throw invalid("包装请求不完整或包含未知字段");
    if (TechnicalDataPackageRules.DIRECT_AMOUNT.equals(request.getEntryMode())) {
      if (request.getReferenceParentNodeId() != null || request.getReferenceFingerprint() != null
          || request.getParentBaseQuantity() != null || !request.getItems().isEmpty()) {
        throw invalid("直接填写只需填写包装费用");
      }
      var packaging = new Packaging(null, null, null, null, null, null, request.getEntryMode(),
          null, null, null, request.getDirectAmount());
      var issues = TechnicalDataPackageRules.validate(packaging, List.of());
      if (!issues.isEmpty()) throw invalid(String.join("；", issues));
      return new Prepared(packaging, List.of(), List.of());
    }
    if (request.getDirectAmount() != null) throw invalid("按子件计价时不能同时填写包装费用");
    var scope=new Scope(task,product,null);
    BigDecimal parentBaseQuantity = TechnicalDataPackageRules.quantity(request.getParentBaseQuantity(), "母件底数", true);
    boolean reference = "REFERENCE".equals(request.getEntryMode());
    var referenceBinding = reference ? referenceBinding(scope, request) : null;
    if (!reference && (request.getReferenceParentNodeId() != null || request.getReferenceFingerprint() != null)) throw invalid("自行录入不能带入参考页的母件来源");
    var evidence = referenceBinding == null ? null : referenceBinding.source().evidence();
    var packaging = new Packaging(evidence == null ? null : evidence.topProductCode(), evidence == null ? null : evidence.parentMaterialNo(),
        evidence == null ? null : evidence.parentQuantity(), null, null,
        evidence == null ? null : "U9:" + evidence.parentNodeId(), request.getEntryMode(), evidence, parentBaseQuantity,
        TechnicalDataPackageRules.QUANTITY_BASIS);
    var sourceCache = new HashMap<Long, Source>();
    var items = new ArrayList<QuoteTechPackageItem>();
    for (var input : request.getItems()) {
      if (input == null || !input.getUnknownFields().isEmpty()) throw invalid("包装子件包含未知字段");
      if ("UPLOAD".equals(request.getEntryMode()) && (input.getSourceNodeId() != null || input.getSourceParentNodeId() != null || input.getSourceFingerprint() != null))
        throw invalid("上传明细不能包含参考包装来源");
      items.add(item(scope, input, referenceBinding, sourceCache, items.size() + 1, "UPLOAD".equals(request.getEntryMode())));
    }
    var issues = TechnicalDataPackageRules.validate(packaging, items);
    if ("UPLOAD".equals(request.getEntryMode()) && !issues.isEmpty()) throw invalid(String.join("；", issues));
    return new Prepared(packaging,List.copyOf(items),issues);
  }

}
