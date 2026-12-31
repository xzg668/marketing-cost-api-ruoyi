package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import com.sanhua.marketingcost.service.furnace.FurnaceCosts;
import com.sanhua.marketingcost.service.furnace.FurnaceDivision;
import com.sanhua.marketingcost.service.furnace.FurnaceMaterialMaster;
import com.sanhua.marketingcost.service.furnace.FurnaceCostWorkbook;
import static com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.MANUAL_AMOUNT;
import static com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.MANUAL_NAME;
import static com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.MANUAL_SOURCE;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 辅料补录事务边界，原始依据由服务端生成或核实。 */
@Service
public class TechnicalDataAuxiliaryApplicationService {
  static final String CATALOG_POWER = "PLATE_VACUUM_CATALOG";
  private final PlateVacuumCatalog vacuumCatalog;
  private final FurnaceCosts furnaceCosts;
  private final FurnaceMaterialMaster furnaceMaterials;
  private final TechnicalFurnaceSuggestions furnaceSuggestions;
  private final TechnicalDataCostingSources costing;
  private final QuoteTechModuleMapper modules;
  private final OaMessageCodec json;
  private final TechnicalDataUnchangedModuleReuse reuse;
  private final TechnicalDataReadPolicy readPolicy;
  private final TechnicalDataSharedModules sharedModules;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataAuxiliarySourceQuery sources;
  private final TechnicalDataAuxiliaryUploadParser parser;
  private final TechnicalDataAttachmentLifecycle files;
  @org.springframework.beans.factory.annotation.Value("${quote.technical-data.manual-auxiliary-enabled:true}")
  private boolean manualEntryEnabled;

  private boolean manualAllowed(TechnicalDataActor actor) {
    return manualEntryEnabled && actor != null && actor.canEdit();
  }

  void checkManualRequest(TechnicalDataAuxiliarySaveRequest request, TechnicalDataActor actor) {
    if (request != null && "MANUAL".equals(request.getEntryMode()) && !manualAllowed(actor))
      throw forbidden("当前账号或环境未开放直接填写辅料");
  }

  public TechnicalDataAuxiliaryApplicationService(QuoteTechnicalDataRepository repository,
      TechnicalDataTaskRepository tasks, TechnicalDataSourceSnapshotFactory snapshots,
      TechnicalDataVersionContentCodec codec, TechnicalDataAuxiliarySourceQuery sources,
      TechnicalDataAuxiliaryUploadParser parser, TechnicalDataAttachmentLifecycle files, TechnicalDataSharedModules sharedModules, TechnicalDataReadPolicy readPolicy, TechnicalDataUnchangedModuleReuse reuse,
      FurnaceCosts furnaceCosts, FurnaceMaterialMaster furnaceMaterials, TechnicalFurnaceSuggestions furnaceSuggestions,
      TechnicalDataCostingSources costing, QuoteTechModuleMapper modules, OaMessageCodec json, PlateVacuumCatalog vacuumCatalog) {
    this.vacuumCatalog = vacuumCatalog;
    this.costing = costing;
    this.modules = modules;
    this.json = json;
    this.furnaceCosts = furnaceCosts;
    this.furnaceMaterials = furnaceMaterials;
    this.furnaceSuggestions = furnaceSuggestions;
    this.reuse = reuse;
    this.readPolicy=readPolicy;
    this.sharedModules = sharedModules;
    this.repository = repository; this.tasks = tasks; this.snapshots = snapshots;
    this.codec = codec; this.sources = sources; this.parser = parser; this.files = files;
  }

  @Transactional(readOnly = true)
  public TechnicalDataAuxiliaryResponse get(Long productId, Long versionId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    Long selected = readPolicy.readVersion(scope.product(), scope.module(), actor, versionId);
    var version = selected == null ? null : repository.findVersion(selected).orElseThrow(() -> invalid("辅料版本不存在"));
    if (version != null && !Objects.equals(version.getProductId(), productId)) throw forbidden("不能读取其他产品的辅料版本");
    var rows = version == null ? List.<QuoteTechAuxItem>of() : repository.findAuxItems(version.getId());
    boolean historical = versionId != null || version != null && !"DRAFT".equals(version.getVersionStatus());
    var reason = scope.module().getRequirementReasonCode();
    var vacuum = codec.auxiliaryVacuum(version, scope.module());
    String model = vacuum != null ? vacuum.model() : !historical && TechnicalVacuumPower.requested(reason)
        ? scope.product().getSourceModel() : null;
    boolean only = historical ? vacuum != null && rows.isEmpty() : TechnicalVacuumPower.onlyPower(reason);
    var issues = !historical && Objects.equals(scope.module().getRequiredFlag(), 1)
        ? issues(scope.product(), reason, rows, vacuum) : List.<String>of();
    var items = rows.stream().map(row -> {
      var evidence = codec.auxiliaryEvidence(row);
      var adopted = row.getAmount();
      if (!historical && evidence != null && evidence.cms() != null) {
        var cms = sources.reviewed(scope.task().getBusinessUnitType(), evidence.cms(), adopted);
        evidence = new ItemEvidence(evidence.itemKey(), cms, null);
        if (cms.item().surface() != null && cms.item().surface().issue() == null) adopted = cms.item().adopted(adopted);
      }
      BigDecimal original = evidence == null ? null : evidence.cms() != null ? evidence.cms().item().sourceAmount()
          : evidence.upload() != null ? evidence.upload().item().amountPerProduct() : null;
      return new TechnicalDataAuxiliaryResponse.Item(row.getId(), row.getLineNo(), row.getSourceReferenceId(),
          row.getAuxiliaryName(), original, adopted, evidence == null ? null : evidence.withoutFurnace());
    }).toList();
    String mode = rows.isEmpty() ? scope.module().getEntryMode() : switch (rows.getFirst().getPricingMethod()) {
      case MANUAL_AMOUNT -> "MANUAL";
      case "UPLOAD_AMOUNT" -> "UPLOAD";
      default -> "REFERENCE";
    };
    boolean editable = !historical && !TechnicalVacuumPower.cmsReference(scope.module())
        && !CATALOG_POWER.equals(scope.module().getReferenceSourceType()) && actor.canEditModule(scope.task(), scope.module());
    BigDecimal total = items.stream().anyMatch(row -> row.amount() == null) ? null
        : items.stream().map(TechnicalDataAuxiliaryResponse.Item::amount).reduce(BigDecimal.ZERO, BigDecimal::add);
    var furnace = codec.furnaceEvidence(rows);
    return new TechnicalDataAuxiliaryResponse(scope.task().getId(), productId, scope.product().getMaterialNo(),
        scope.product().getProductName(), version == null ? snapshots.readProfile(scope.product().getSourceSnapshotJson()).productModel() : version.getProductModel(),
        scope.product().getAccountingMonth(), selected, version == null ? null : version.getVersionNo(), version == null ? null : version.getVersionStatus(),
        scope.product().getRowVersion(), scope.module().getModuleStatus(), mode,
        editable, historical, editable && manualAllowed(actor), total, items, issues,
        furnace == null ? null : furnace.furnace(), division(scope.task(), scope.product()),
        furnace == null ? null : furnace.noFurnace(), model, only, vacuum);
  }

  @Transactional(readOnly = true)
  public List<FurnaceCostSheet.Part> suggestFurnace(Long productId, TechnicalDataActor actor) {
    var scope = furnaceScope(productId, actor);
    return furnaceSuggestions.find(scope.task(), scope.product(), actor, division(scope.task(), scope.product()));
  }

  @Transactional(readOnly = true)
  public FurnaceCostSheet calculateFurnace(Long productId, FurnaceCosts.Input input, TechnicalDataActor actor) {
    var scope = furnaceScope(productId, actor);
    return furnaceCosts.preview(scope.task().getBusinessUnitType(), division(scope.task(), scope.product()).assign(input.parts()));
  }

  @Transactional(readOnly = true)
  public FurnaceCostSheet uploadFurnace(Long productId, byte[] bytes, TechnicalDataActor actor) {
    var scope = furnaceScope(productId, actor);
    var parts = division(scope.task(), scope.product()).assign(FurnaceCostWorkbook.read(bytes));
    return furnaceCosts.preview(scope.task().getBusinessUnitType(), parts);
  }

  private Scope furnaceScope(Long productId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    if (!actor.canTryAssignedModule(scope.task(), scope.module())) ensureEditable(scope, actor);
    return scope;
  }

  private FurnaceDivision division(QuoteTechTask task, QuoteTechProduct product) {
    if (!MaterialOrganization.COMMERCIAL.getPriceOrgCode().equals(task.getApplicableOrgCode())) return FurnaceDivision.OTHER;
    return furnaceMaterials.division(task.getBusinessUnitType(), product.getMaterialNo(), product.getSourceModel());
  }

  @Transactional(readOnly = true)
  public List<TechnicalDataAuxiliaryCmsSource> references(Long productId, String keyword, boolean preferExact, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    return sources.search(scope.task(), scope.product(), keyword, preferExact);
  }

  @Transactional(readOnly = true)
  public TechnicalDataAuxiliaryUploadResponse preview(Long productId, String name, byte[] bytes, TechnicalDataActor actor) {
    ensureEditable(scope(productId, actor, null), actor);
    var parsed = parser.parse(name, bytes);
    if (!parsed.issues().isEmpty()) return parsed;
    var stored = files.stage(productId, actor.userId(), name, bytes);
    return parser.parse(stored.fileName(), stored.bytes());
  }

  @Transactional(readOnly = true)
  public TechnicalDataAuxiliaryUploadResponse trialUpload(Long productId, String name, byte[] bytes, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    if (!actor.canTryAssignedModule(scope.task(), scope.module())) throw forbidden("无权试填此辅料表");
    return parser.parse(name, bytes);
  }

  @Transactional(readOnly = true)
  public TechnicalDataAttachmentStore.StoredFile file(Long productId, Long versionId, TechnicalDataActor actor) {
    var response = get(productId, versionId, actor);
    var evidence = response.items().isEmpty() ? null : response.items().getFirst().source();
    if (evidence == null || evidence.upload() == null) throw invalid("此辅料版本没有上传原表");
    return files.read(productId, evidence.upload().fileSha256());
  }

  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"AUXILIARY","PRICE"},productArgument=0)
  public TechnicalDataAuxiliaryResponse save(Long productId, TechnicalDataAuxiliarySaveRequest request, TechnicalDataActor actor) {
    if (request == null || request.getExpectedVersion() == null || request.getExpectedVersion() < 0)
      throw invalid("辅料请求缺少产品版本");
    var scope = scope(productId, actor, request.getExpectedVersion());
    ensureEditable(scope, actor);
    checkManualRequest(request, actor);
    var module = scope.module();
    String reason = module.getRequirementReasonCode();
    var vacuum = decision(scope.product(), reason, request);
    boolean only = TechnicalVacuumPower.onlyPower(reason);
    if (!only) sharedModules.requireOwnership(productId, "AUXILIARY");
    if (vacuum == null && reuse.save(scope.product(), module, request, actor.userId())) return get(productId, null, actor);
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = draft(scope.product(), actor, now);
    List<String> issues;
    if (only) {
      // 已有辅料或另有来源时，沿用原金额、上传证据及炉焊退火数据。
      var rows = repository.findAuxItems(draft.getId());
      issues = issues(scope.product(), reason, rows, vacuum);
      if (!issues.isEmpty()) throw invalid(String.join("；", issues));
      if (rows.isEmpty()) {
        module.setEntryMode("MANUAL");
        module.setReferenceSourceType(null);
        module.setReferenceSourceId(null);
        module.setReferenceSourceVersion(null);
        module.setReferenceFingerprint(null);
        module.setReferenceSnapshotJson(null);
      }
    } else {
      var prepared = prepare(scope.task(), scope.product(), request, true);
      var items = prepared.items();
      repository.deleteAllAuxItemsIfDraft(draft.getId());
      if (repository.insertAuxItemsIfDraft(draft.getId(), items) != items.size()) throw conflict("辅料草稿保存失败");
      draft.setAuxiliaryTotalAmount(items.stream().map(QuoteTechAuxItem::getAmount)
          .filter(Objects::nonNull).reduce(BigDecimal.ZERO, BigDecimal::add));
      setOrigin(module, request, prepared.origins().getFirst(), scope.product().getAccountingMonth());
      issues = prepared.issues();
    }
    draft.setUpdatedBy(actor.userId());
    if (repository.updateDraftVersion(draft, draft.getRowVersion(), now) != 1) throw conflict("辅料草稿已变化，请刷新后保存");
    module.setCurrentVersionId(draft.getId());
    module.setModuleStatus(issues.isEmpty() ? "READY" : "EDITING");
    module.setReferenceSnapshotJson(codec.auxiliarySnapshot(module.getReferenceSnapshotJson(), vacuum));
    module.setReferencedAt(now);
    module.setLastValidationCode(issues.isEmpty() ? "AUXILIARY_VERIFIED" : "AUXILIARY_INCOMPLETE");
    module.setLastValidationMessage(!issues.isEmpty() ? String.join("；", issues)
        : only ? "已确认板换真空炉用电" : "辅料明细及本次金额完整");
    if (repository.updateModule(module, module.getRowVersion(), now) != 1) throw conflict("辅料模块已变化，请刷新后保存");
    scope.product().setCurrentEditVersionId(draft.getId()); scope.product().setProductStatus("EDITING");
    if (repository.updateProductPointers(scope.product(), request.getExpectedVersion(), now) != 1) throw conflict("产品资料已变化，请刷新后保存");
    repository.markTaskInProgress(scope.task().getId(), actor.userId(), now);
    return get(productId, null, actor);
  }

  /** 空用电待办按现有依据确认。保留办理人和 OA 提交范围，不代填“免收”、不写回型号表。 */
  boolean coverOpenVacuum(QuoteTechProduct product, QuoteTechModule module, TechnicalDataActor actor,
      TechnicalDataSourceFact source, PlateVacuumEntry catalog) {
    String type = catalog == null ? TechnicalVacuumPower.CMS_INCLUDED : CATALOG_POWER;
    String reason = catalog == null ? TechnicalVacuumPower.CMS_INCLUDED : TechnicalVacuumPower.ONLY;
    String reference = catalog == null ? source.sourceReference() : "VACUUM:" + catalog.id();
    String fingerprint = json.canonicalHash(catalog == null ? reference : catalog);
    // 旧版撤销用电覆盖时只重开了缺项，引用和指纹可能还在。只有当前确实就绪才可以跳过。
    if (Set.of("READY", "RETURNED").contains(module.getModuleStatus()) && reason.equals(module.getRequirementReasonCode())
        && type.equals(module.getReferenceSourceType()) && Objects.equals(reference, module.getReferenceSourceId())
        && fingerprint.equals(module.getReferenceFingerprint()))
      return false;
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = draft(product, actor, now);
    if (!repository.findAuxItems(draft.getId()).isEmpty()) return false;
    module.setCurrentVersionId(draft.getId());
    module.setReferenceSourceType(type);
    module.setReferenceSourceId(reference);
    module.setReferenceSourceVersion(product.getAccountingMonth());
    module.setReferenceFingerprint(fingerprint);
    module.setReferenceSnapshotJson(catalog == null ? json.write(source) : codec.auxiliarySnapshot(null, catalog));
    module.setLastValidationCode(reason);
    module.setLastValidationMessage(catalog == null ? source.reason() : "按真空炉用电一览表核实型号 " + catalog.model());
    if (modules.coverByMaterialSource(module, now) != 1) throw conflict("辅料来源已变化，请刷新后核实");
    product.setCurrentEditVersionId(draft.getId());
    product.setProductStatus("EDITING");
    if (repository.updateProductPointers(product, product.getRowVersion(), now) != 1) throw conflict("产品资料已变化，请刷新后核实");
    return true;
  }

  private void setOrigin(QuoteTechModule module, TechnicalDataAuxiliarySaveRequest request, ItemEvidence origin, String month) {
    module.setEntryMode(request.getEntryMode());
    if ("MANUAL".equals(request.getEntryMode())) {
      module.setReferenceSourceType(MANUAL_SOURCE);
      module.setReferenceSourceId(null);
      module.setReferenceSourceVersion(null);
      module.setReferenceFingerprint(null);
    } else {
      module.setReferenceSourceType(origin.cms() != null ? "CMS_AUX_SUBJECT" : "EXCEL_UPLOAD");
      module.setReferenceSourceId(origin.cms() != null ? origin.cms().materialNo() : origin.upload().fileSha256());
      module.setReferenceSourceVersion(origin.cms() != null ? month : origin.upload().fileSha256());
      module.setReferenceFingerprint(origin.cms() != null ? origin.cms().fingerprint() : origin.upload().fileSha256());
    }
    module.setReferenceSnapshotJson(codec.auxiliaryEvidenceJson(origin));
  }

  private PlateVacuumEntry decision(QuoteTechProduct product, String reason, TechnicalDataAuxiliarySaveRequest input) {
    if (!input.getUnknownFields().isEmpty() || input.getItems() == null || input.getItems().size() > 5000)
      throw invalid("辅料请求不完整或包含未知字段");
    boolean only = TechnicalVacuumPower.onlyPower(reason);
    if (only != TechnicalVacuumPower.ONLY.equals(input.getEntryMode()))
      throw invalid(only ? "辅料已有依据，本次只需确认真空炉用电" : "请先确认辅料资料");
    if (only && (!input.getItems().isEmpty() || input.getFurnace() != null || input.getReferenceMaterialNo() != null
        || input.getReferenceFingerprint() != null || input.getFileSha256() != null))
      throw invalid("本次只需确认真空炉用电，请保留原辅料资料");
    return TechnicalVacuumPower.decision(reason, product.getSourceModel(), input.getVacuumChoice(), input.getVacuumQuantity());
  }

  List<String> issues(QuoteTechProduct product, String reason, List<QuoteTechAuxItem> rows, PlateVacuumEntry vacuum) {
    if (TechnicalVacuumPower.CMS_INCLUDED.equals(reason) && rows.isEmpty()) return List.of();
    if (TechnicalVacuumPower.requested(reason)) {
      if (vacuum == null) return List.of("请选择是否需要真空炉用电，并保存");
      if (!vacuum.model().equals(Objects.toString(product.getSourceModel(), "").strip()))
        return List.of("报价产品型号已变化，请重新核对真空炉用电");
      if (TechnicalVacuumPower.ONLY.equals(reason)) return List.of();
    }
    return TechnicalDataAuxiliaryRules.validate(rows, codec);
  }

  public List<String> validateCurrent(QuoteTechProduct product, QuoteTechDataVersion version) {
    var module = tasks.findModules(product.getId()).stream().filter(m -> "AUXILIARY".equals(m.getModuleType()))
        .findFirst().orElseThrow(() -> invalid("产品没有辅料模块"));
    var rows = repository.findAuxItems(version.getId());
    if (TechnicalVacuumPower.cmsReference(module)) {
      var current = costing.cmsElectricity(product.getOaFormItemId(), product.getAccountingMonth());
      return current.filter(fact -> fact.sourceReference().equals(module.getReferenceSourceId())).isPresent()
          ? List.of() : List.of("CMS 辅料电费来源已变化，请刷新后核实真空炉用电");
    }
    if (CATALOG_POWER.equals(module.getReferenceSourceType())) {
      var saved = codec.auxiliaryVacuum(version, module);
      return saved != null && saved.equals(vacuumCatalog.find(product.getSourceModel()))
          ? List.of() : List.of("真空炉用电一览表已变化，请刷新后核实");
    }
    var issues = new ArrayList<>(issues(product, module.getRequirementReasonCode(), rows, codec.auxiliaryVacuum(version, module)));
    if (!issues.isEmpty() || TechnicalVacuumPower.onlyPower(module.getRequirementReasonCode())
        || MANUAL_AMOUNT.equals(rows.getFirst().getPricingMethod())) return List.copyOf(issues);
    if (reuse.unchanged(product, version, "AUXILIARY")) return List.copyOf(issues);
    try {
      var first = codec.auxiliaryEvidence(rows.getFirst());
      if (first.cms() != null) {
        var current = sources.current(repository.findTask(product.getTaskId()).orElseThrow(), product, first.cms().materialNo());
        var saved = rows.stream().map(codec::auxiliaryEvidence).map(item -> item.cms().item()).toList();
        if (!subjects(saved).equals(subjects(current.items()))) issues.add("CMS 辅料科目、期间或原金额已变化，请重新选取");
        else if (saved.stream().anyMatch(item -> item.surface() != null &&
            current.items().stream().noneMatch(now -> Objects.equals(now.surface(), item.surface()))))
          issues.add("CMS 烧结基座表面处理剔除金额已变化，请重新选取");
        return List.copyOf(issues);
      }
      var expected = uploadEvidence(product.getId(), first.upload().fileSha256());
      if (expected.size() != rows.size()) issues.add("辅料来源明细不完整，请重新选取");
      else for (int index = 0; index < rows.size(); index++) {
        if (!codec.sameAuxiliaryEvidence(expected.get(index), codec.auxiliaryEvidence(rows.get(index)))) {
          issues.add("辅料原始依据已变化或不完整，请重新选取"); break;
        }
      }
    } catch (RuntimeException exception) { issues.add(exception.getMessage() == null ? "辅料来源检查失败" : exception.getMessage()); }
    return List.copyOf(issues);
  }

  private record Subject(String code, String period, BigDecimal amount) {}

  private Map<Subject, Long> subjects(List<TechnicalDataAuxiliaryCmsSource.Item> items) {
    return items.stream().collect(Collectors.groupingBy(
        item -> new Subject(item.subjectCode(), item.sourcePeriod(), item.sourceAmount().stripTrailingZeros()),
        Collectors.counting()));
  }

  private List<ItemEvidence> cmsEvidence(TechnicalDataAuxiliaryCmsSource source) {
    return source.items().stream().map(row -> new ItemEvidence("CMS:" + row.sourceId(),
        new CmsEvidence(source.materialNo(), source.name(), source.model(), source.fingerprint(), row), null)).toList();
  }

  private List<ItemEvidence> uploadEvidence(Long productId, String hash) {
    var stored = files.read(productId, hash); var parsed = parser.parse(stored.fileName(), stored.bytes());
    if (!parsed.issues().isEmpty()) throw invalid("辅料文件有解析错误，请按工作表和行号修正后重新上传");
    return parsed.items().stream().map(row -> new ItemEvidence(row.itemKey(), null,
        new UploadEvidence(stored.fileName(), stored.sha256(), parsed.sheetName(), row))).toList();
  }

  private QuoteTechAuxItem item(ItemEvidence evidence, BigDecimal amount, int line) {
    var item = new QuoteTechAuxItem(); item.setLineNo(line); item.setSortSeq(line); item.setAmount(amount);
    item.setSourceReferenceId(evidence.itemKey()); item.setSourceSnapshotJson(codec.auxiliaryEvidenceJson(evidence));
    if (evidence.cms() != null) {
      var source = evidence.cms().item(); item.setPricingMethod("CMS_AMOUNT");
      item.setAmount(source.adopted(amount));
      item.setSubjectCode(source.subjectCode()); item.setSubjectName(source.subjectName()); item.setAuxiliaryName(source.subjectName());
      item.setSourceReferenceVersion(source.sourcePeriod());
    } else if (evidence.upload() != null) {
      var source = evidence.upload().item(); item.setPricingMethod("UPLOAD_AMOUNT");
      item.setAuxiliaryMaterialNo(source.materialNo()); item.setAuxiliaryName(source.name()); item.setRemark(source.remark());
      item.setSourceReferenceVersion(evidence.upload().fileSha256());
      // 原归类和二级科目建议保留在原表证据中，财务分类单独确认，不伪造已分类科目。
    } else {
      item.setPricingMethod(MANUAL_AMOUNT);
      item.setAuxiliaryName(MANUAL_NAME);
    }
    return item;
  }

  private void ensureEditable(Scope scope, TechnicalDataActor actor) {
    if (!Objects.equals(scope.product().getContentSchemaVersion(), 2) || !Objects.equals(scope.product().getActiveFlag(), 1)
        || !Objects.equals(scope.module().getRequiredFlag(), 1) || !actor.canEditModule(scope.task(), scope.module())) throw forbidden("当前辅料模块未分派给本人或已送审");
    if (TechnicalVacuumPower.cmsReference(scope.module())) throw invalid("CMS 辅料已含电费，无需补录真空炉用电");
    if (CATALOG_POWER.equals(scope.module().getReferenceSourceType())) throw invalid("真空炉用电一览表已有该型号，无需重复填写");
    if (!"MISSING".equals(scope.module().getSourceAvailability())) throw invalid("请先核实本产品的辅料缺口");
  }

  private Scope scope(Long productId, TechnicalDataActor actor, Integer expected) {
    var found = repository.findProduct(productId).orElseThrow(() -> invalid("补录产品不存在"));
    var task = (expected == null ? repository.findTask(found.getTaskId()) : repository.lockTask(found.getTaskId())).orElseThrow();
    var product = expected == null ? found : repository.lockProduct(productId).orElseThrow();
    if (expected != null && product.getCurrentEditVersionId() != null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    var modules = expected == null ? tasks.findModules(productId) : repository.lockModules(productId);
    if (actor == null || !actor.canReadTask(task, modules)) throw forbidden("无权读取此补录产品");
    var module = modules.stream().filter(row -> "AUXILIARY".equals(row.getModuleType())).findFirst().orElseThrow(() -> invalid("产品没有辅料模块"));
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

  private record Scope(QuoteTechTask task, QuoteTechProduct product, QuoteTechModule module) {}
  private static TechnicalDataTaskException invalid(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message); }
  private static TechnicalDataTaskException forbidden(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, message); }
  private static TechnicalDataTaskException conflict(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, message); }
  record Prepared(List<ItemEvidence> origins,List<QuoteTechAuxItem> items,List<String> issues) {}

  /** Read and validate the authorized current input without allocating or writing a draft. */
  Prepared previewInput(QuoteTechTask task, QuoteTechProduct product, TechnicalDataAuxiliarySaveRequest request) {
    var module = tasks.findModules(product.getId()).stream().filter(m -> "AUXILIARY".equals(m.getModuleType()))
        .findFirst().orElseThrow(() -> invalid("产品没有辅料模块"));
    decision(product, module.getRequirementReasonCode(), request);
    if (TechnicalVacuumPower.onlyPower(module.getRequirementReasonCode())) return new Prepared(List.of(), List.of(), List.of());
    return prepare(task, product, request, false);
  }

  private Prepared prepare(QuoteTechTask task, QuoteTechProduct product,
      TechnicalDataAuxiliarySaveRequest request, boolean saving) {
    if(request==null || !request.getUnknownFields().isEmpty() || request.getItems()==null || request.getItems().size()>5000
        || !Set.of("REFERENCE", "UPLOAD", "MANUAL").contains(Objects.toString(request.getEntryMode(), "")))
      throw invalid("辅料请求不完整或包含未知字段");
    List<ItemEvidence> origins;
    if ("MANUAL".equals(request.getEntryMode())) {
      if (request.getReferenceMaterialNo() != null || request.getReferenceFingerprint() != null || request.getFileSha256() != null)
        throw invalid("直接填写只需填写辅料合计");
      origins = List.of(new ItemEvidence(MANUAL_SOURCE, null, null));
    } else if ("REFERENCE".equals(request.getEntryMode())) {
      if (request.getFileSha256() != null) throw invalid("参考方式不能带入上传文件");
      origins = cmsEvidence(sources.require(task, product, request.getReferenceMaterialNo(), request.getReferenceFingerprint()));
    } else {
      if (request.getReferenceMaterialNo() != null || request.getReferenceFingerprint() != null) throw invalid("上传方式不能带入参考成品");
      origins = uploadEvidence(product.getId(), request.getFileSha256());
    }
    var inputs = new LinkedHashMap<String, TechnicalDataAuxiliaryItemRequest>();
    for (var input : request.getItems()) {
      if (input == null || input.getItemKey() == null || !input.getUnknownFields().isEmpty()
          || inputs.putIfAbsent(input.getItemKey(), input) != null) throw invalid("辅料行缺少标识、重复或包含不支持的字段");
      TechnicalDataAuxiliaryRules.amount(input.getAmount());
    }
    if (!inputs.keySet().equals(origins.stream().map(ItemEvidence::itemKey).collect(java.util.stream.Collectors.toSet()))) throw invalid("请保留所选来源的完整明细，不能省略或拼接其他来源行");
    if (!origins.isEmpty()) {
      origins = new ArrayList<>(origins);
      origins.set(0, withFurnace(task, product, request.getFurnace(), origins.getFirst(), saving));
    }
    var items = new ArrayList<QuoteTechAuxItem>();
    for (var origin : origins) items.add(item(origin, inputs.get(origin.itemKey()).getAmount(), items.size() + 1));
    var issues = TechnicalDataAuxiliaryRules.validate(items, codec);
    return new Prepared(List.copyOf(origins),List.copyOf(items),issues);
  }

  private ItemEvidence withFurnace(QuoteTechTask task, QuoteTechProduct product, FurnaceCosts.Input input,
      ItemEvidence first, boolean saving) {
    var previous = product.getCurrentEditVersionId() == null ? null
        : codec.furnaceEvidence(repository.findAuxItems(product.getCurrentEditVersionId()));
    if (input == null) {
      return previous == null ? first : first.withFurnace(previous.furnace(), previous.noFurnace());
    }
    if (input.parts() != null && input.parts().isEmpty()) return first.withFurnace(null, true);
    var parts = division(task, product).assign(input.parts());
    var normalized = new FurnaceCosts.Input(input.year(), input.versions(), parts);
    var sheet = furnaceCosts.resolve(task.getBusinessUnitType(), normalized, previous == null ? null : previous.furnace(), saving);
    return first.withFurnace(sheet, null);
  }
}
