package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent.DirectAdjustment;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent.ItemEvidence;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent.Manual;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 工资资料保存与个人版本的事务边界；来源取证、完整性校验各自独立。 */
@Service
public class TechnicalDataSalaryApplicationService {
  private final TechnicalDataUnchangedModuleReuse reuse;
  private final TechnicalDataReadPolicy readPolicy;
  private final TechnicalDataSharedModules sharedModules;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataSalarySourceQuery sources;
  private final TechnicalDataSalaryUploadParser parser;
  private final TechnicalDataAttachmentLifecycle files;
  @org.springframework.beans.factory.annotation.Value("${quote.technical-data.manual-direct-wage-enabled:true}")
  private boolean manualEntryEnabled;
  private boolean manualAllowed(TechnicalDataActor actor) {
    return manualEntryEnabled && actor!=null && actor.canEdit();
  }
  private final TechnicalDataSalaryPdfStore pdfFiles;

  public TechnicalDataSalaryApplicationService(QuoteTechnicalDataRepository repository,
      TechnicalDataTaskRepository tasks, TechnicalDataSourceSnapshotFactory snapshots,
      TechnicalDataVersionContentCodec codec, TechnicalDataSalarySourceQuery sources,
      TechnicalDataSalaryUploadParser parser, TechnicalDataAttachmentLifecycle files, TechnicalDataSharedModules sharedModules, TechnicalDataReadPolicy readPolicy, TechnicalDataUnchangedModuleReuse reuse,
      TechnicalDataSalaryPdfStore pdfFiles) {
    this.pdfFiles = pdfFiles;
    this.reuse = reuse;
    this.readPolicy=readPolicy;
    this.sharedModules = sharedModules;
    this.repository = repository; this.tasks = tasks; this.snapshots = snapshots;
    this.codec = codec; this.sources = sources;
    this.parser = parser; this.files = files;
  }

  @Transactional(readOnly = true)
  public TechnicalDataSalaryResponse get(Long productId, Long versionId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    Long selected = readPolicy.readVersion(scope.product(), scope.module(), actor, versionId);
    var version = selected == null ? null : repository.findVersion(selected).orElseThrow(() -> invalid("工资版本不存在"));
    if (version != null && !Objects.equals(version.getProductId(), productId)) throw forbidden("不能读取其他产品的工资版本");
    var rows = version == null ? List.<QuoteTechSalaryItem>of() : repository.findSalaryItems(version.getId());
    boolean historical = versionId != null || version != null && !"DRAFT".equals(version.getVersionStatus());
    var issues = !historical && Objects.equals(scope.module().getRequiredFlag(), 1)
        ? TechnicalDataSalaryRules.validate(rows, codec) : List.<String>of();
    var items = rows.stream().map(row -> {
      var evidence = codec.salaryEvidence(row);
      // 旧草稿只从已存依据生成新的选择校验值，不回查现价或修改历史版本。
      if (!historical && evidence != null && evidence.reference() != null) {
        evidence = new ItemEvidence(evidence.laborType(), sources.selection(evidence.reference()), evidence.upload(),
            evidence.noIndirectSalary(), evidence.directAdjustment(), evidence.manual());
      }
      return new TechnicalDataSalaryResponse.Item(row.getId(), row.getLaborType(),
          evidence == null ? null : evidence.sourceAmount(), row.getAmount(), evidence);
    }).toList();
    BigDecimal total = rows.isEmpty() || rows.stream().anyMatch(row -> row.getAmount() == null) ? null
        : rows.stream().map(QuoteTechSalaryItem::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add);
    // 录入方式只取直接人工。辅助工资可以单独手填，不能把工时表或参考料号改成手填直接人工。
    var direct = items.stream().filter(row -> "DIRECT".equals(row.laborType()))
        .map(TechnicalDataSalaryResponse.Item::source).filter(Objects::nonNull).findFirst().orElse(null);
    String mode = direct != null && direct.upload() != null ? "UPLOAD"
        : direct != null && direct.manual() != null ? "MANUAL" : "REFERENCE";
    return new TechnicalDataSalaryResponse(scope.task().getId(), productId, scope.product().getRowVersion(), selected,
        version == null ? null : version.getVersionStatus(), scope.module().getModuleStatus(), mode,
        !historical && editable(scope, actor), historical, !historical && editable(scope,actor) && manualAllowed(actor), total, items, issues);
  }

  @Transactional(readOnly = true)
  public List<TechnicalDataSalaryCmsSource> references(Long productId, String keyword, String entryMode, boolean preferExact, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    return sources.searchReferences(scope.task(), scope.product(), keyword, entryMode, preferExact);
  }

  @Transactional(readOnly = true)
  public TechnicalDataSalaryUploadResponse preview(Long productId, String name, byte[] bytes, TechnicalDataActor actor) {
    if (!editable(scope(productId, actor, null), actor)) throw forbidden("当前工资模块未分派给本人、无需补录或已送审");
    var parsed = parser.parse(name, bytes);
    if (!parsed.issues().isEmpty()) return parsed;
    var stored = files.stage(productId, actor.userId(), name, bytes);
    return parser.parse(stored.fileName(), stored.bytes());
  }

  @Transactional(readOnly = true)
  public TechnicalDataAttachmentStore.StoredFile file(Long productId, Long versionId, TechnicalDataActor actor) {
    var response = get(productId, versionId, actor);
    var upload = response.items().stream().map(TechnicalDataSalaryResponse.Item::source)
        .filter(Objects::nonNull).map(ItemEvidence::upload).filter(Objects::nonNull).findFirst()
        .orElseThrow(() -> invalid("此工资版本没有上传工时表"));
    return files.read(productId, upload.fileSha256());
  }

  @Transactional(readOnly = true)
  public TechnicalDataSalaryPdfStore.Document pdf(Long productId, TechnicalDataActor actor) {
    scope(productId, actor, null);
    return pdfFiles.current(productId);
  }

  @Transactional(readOnly = true)
  public TechnicalDataAttachmentStore.StoredFile pdfFile(Long productId, TechnicalDataActor actor) {
    scope(productId, actor, null);
    return pdfFiles.read(productId);
  }

  @Transactional
  public TechnicalDataSalaryPdfStore.Document savePdf(Long productId, Integer expectedVersion, String expectedSha256,
      byte[] bytes, TechnicalDataActor actor) {
    if (expectedVersion == null || expectedVersion < 0) throw invalid("请刷新工资资料后重新上传");
    var scope = scope(productId, actor, expectedVersion);
    if (!editable(scope, actor)) throw forbidden("当前工资模块不可编辑");
    String identity = scope.product().getMaterialNo();
    if (identity == null || identity.isBlank()) identity = scope.product().getSourceModel();
    return pdfFiles.save(productId, identity, bytes, expectedSha256, actor.userId());
  }

  @Transactional
  @com.sanhua.marketingcost.service.technicaldata.RefreshPendingInputs(modules={"SALARY"},productArgument=0)
  public TechnicalDataSalaryResponse save(Long productId, TechnicalDataSalarySaveRequest request, TechnicalDataActor actor) {
    if (request == null || request.getExpectedVersion() == null || request.getExpectedVersion() < 0
        || !request.getUnknownFields().isEmpty() || !Set.of("REFERENCE", "UPLOAD","MANUAL").contains(Objects.toString(request.getEntryMode(), ""))) {
      throw invalid("工资请求不完整或包含不支持的字段");
    }
    var scope = scope(productId, actor, request.getExpectedVersion());
    if (!editable(scope, actor)) throw forbidden("当前工资模块未分派给本人、无需补录或已送审");
    checkManualRequest(request,actor);
    sharedModules.requireOwnership(productId, "SALARY");
    if (reuse.save(scope.product(), scope.module(), request, actor.userId())) return get(productId, null, actor);
    var prepared=previewInput(scope.task(),scope.product(),request);
    var source=prepared.source();var items=prepared.items();var issues=prepared.issues();
    if (!issues.isEmpty()) throw invalid(String.join("；", issues));
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var draft = draft(scope.product(), actor, now);
    repository.deleteAllSalaryItemsIfDraft(draft.getId());
    if (repository.insertSalaryItemsIfDraft(draft.getId(), items) != items.size()) throw conflict("工资草稿保存失败");
    draft.setSalaryTotalAmount(items.stream().map(QuoteTechSalaryItem::getAmount).reduce(BigDecimal.ZERO, BigDecimal::add));
    draft.setUpdatedBy(actor.userId());
    if (repository.updateDraftVersion(draft, draft.getRowVersion(), now) != 1) throw conflict("工资草稿已变化，请刷新后保存");
    var module = scope.module();
    module.setEntryMode(request.getEntryMode()); module.setCurrentVersionId(draft.getId()); module.setModuleStatus("READY");
    module.setReferenceSourceType("MANUAL".equals(request.getEntryMode()) ? TechnicalDataSalaryContent.MANUAL_SOURCE : "UPLOAD".equals(request.getEntryMode()) ? "EXCEL_UPLOAD" : "CMS_SALARY");
    module.setReferenceSourceId("UPLOAD".equals(request.getEntryMode()) ? request.getFileSha256() : source==null ? null : source.materialNo());
    module.setReferenceSourceVersion(source == null ? request.getFileSha256() : Integer.toString(source.costYear()));
    module.setReferenceFingerprint(source == null ? request.getFileSha256() : source.fingerprint());
    module.setReferenceSnapshotJson(items.getFirst().getSourceSnapshotJson()); module.setReferencedAt(now);
    module.setLastValidationCode("SALARY_VERIFIED");
    module.setLastValidationMessage(TechnicalDataSalaryContent.NO_INDIRECT_SOURCE.equals(items.getLast().getSourceReferenceId())
        ? "直接人工已核实，无辅助人员工资，按 0 计" : "直接人工和辅助人员工资及来源完整");
    if (repository.updateModule(module, module.getRowVersion(), now) != 1) throw conflict("工资模块已变化，请刷新后保存");
    scope.product().setCurrentEditVersionId(draft.getId()); scope.product().setProductStatus("EDITING");
    if (repository.updateProductPointers(scope.product(), request.getExpectedVersion(), now) != 1) throw conflict("产品资料已变化，请刷新后保存");
    repository.markTaskInProgress(scope.task().getId(), actor.userId(), now);
    return get(productId, null, actor);
  }

  public List<String> validateCurrent(QuoteTechProduct product, QuoteTechDataVersion version) {
    var rows = repository.findSalaryItems(version.getId());
    var issues = new ArrayList<>(TechnicalDataSalaryRules.validate(rows, codec));
    if (!issues.isEmpty()) return issues;
    if (reuse.unchanged(product, version, "SALARY")) return List.copyOf(issues);
    try {
      var direct = rows.stream().filter(row -> "DIRECT".equals(row.getLaborType())).findFirst().orElseThrow();
      var indirect = rows.stream().filter(row -> "INDIRECT".equals(row.getLaborType())).findFirst().orElseThrow();
      var directEvidence = codec.salaryEvidence(direct);
      var indirectEvidence = codec.salaryEvidence(indirect);
      boolean directReference = directEvidence.reference() != null;
      var selected = directReference ? directEvidence.reference() : indirectEvidence.reference();
      var current = selected == null ? null : sources.currentReference(repository.findTask(product.getTaskId()).orElseThrow(),
          product, selected.materialNo(), directReference ? "REFERENCE" : "UPLOAD");
      var upload = directEvidence.upload();
      var expected = salaryItems(product.getId(), current, upload == null ? null : upload.fileSha256(),
          directEvidence.manual(), directEvidence.directAdjustment(), indirectEvidence.manual());
      for (int index = 0; index < rows.size(); index++) {
        var latest = expected.get(index);
        var saved = rows.get(index);
        if (!Objects.equals(latest.getLaborType(), saved.getLaborType())
            || latest.getAmount().compareTo(saved.getAmount()) != 0
            || !codec.sameSourceEvidence(codec.salaryEvidence(latest).upload(), codec.salaryEvidence(saved).upload())) {
          issues.add("工资原始依据已变化或不完整，请重新选择参考成品"); break;
        }
      }
    } catch (RuntimeException exception) { issues.add(exception.getMessage() == null ? "工资来源检查失败" : exception.getMessage()); }
    return List.copyOf(issues);
  }

  /** 保存、预览和送审复查按同一规则生成两条工资。手填的辅助工资只替换本行。 */
  private List<QuoteTechSalaryItem> salaryItems(Long productId, TechnicalDataSalaryCmsSource source,
      String fileSha256, Manual directManual, DirectAdjustment adjustment, Manual indirectManual) {
    QuoteTechSalaryItem direct;
    if (directManual != null) {
      direct = manualItem("DIRECT", directManual);
    } else if (fileSha256 != null) {
      var stored = files.read(productId, fileSha256);
      var parsed = parser.parse(stored.fileName(), stored.bytes());
      if (!parsed.issues().isEmpty()) throw invalid("工时表有解析错误，请按工作表和行号修正后重新上传");
      direct = salaryItem(new ItemEvidence("DIRECT", null, parsed), "SALARY_UPLOAD:" + stored.sha256(), stored.sha256());
    } else {
      direct = referenceItem("DIRECT", source, adjustment);
    }

    QuoteTechSalaryItem indirect;
    if (indirectManual != null) {
      indirect = manualItem("INDIRECT", indirectManual);
    } else if (source != null && source.indirect() != null) {
      indirect = referenceItem("INDIRECT", source, null);
    } else {
      String basis = source != null ? source.fingerprint()
          : directManual != null ? TechnicalDataSalaryContent.MANUAL_SOURCE : fileSha256;
      indirect = salaryItem(new ItemEvidence("INDIRECT", source, null, true),
          TechnicalDataSalaryContent.NO_INDIRECT_SOURCE, basis);
    }
    return List.of(direct, indirect);
  }

  private QuoteTechSalaryItem referenceItem(String type, TechnicalDataSalaryCmsSource source, DirectAdjustment adjustment) {
    var evidence = new ItemEvidence(type, source, null, null, adjustment);
    var original = evidence.cmsItem();
    if (original == null) throw invalid("请选择有效的工资参考成品");
    return salaryItem(evidence, "CMS_SALARY:" + original.sourceId(), original.sourcePeriod());
  }

  private QuoteTechSalaryItem manualItem(String type, Manual manual) {
    return salaryItem(new ItemEvidence(type, null, null, null, null, manual), TechnicalDataSalaryContent.MANUAL_SOURCE, "1");
  }

  private QuoteTechSalaryItem salaryItem(ItemEvidence evidence, String sourceId, String sourceVersion) {
    var item = new QuoteTechSalaryItem();
    int line = "DIRECT".equals(evidence.laborType()) ? 1 : 2;
    item.setLineNo(line);
    item.setSortSeq(line);
    item.setLaborType(evidence.laborType());
    item.setAmount(evidence.adoptedAmount());
    if (evidence.manual() != null) item.setRemark(evidence.manual().note());
    item.setSourceReferenceId(sourceId);
    item.setSourceReferenceVersion(sourceVersion);
    item.setSourceSnapshotJson(codec.salaryEvidenceJson(evidence));
    return item;
  }

  private boolean editable(Scope scope, TechnicalDataActor actor) {
    return Objects.equals(scope.product().getContentSchemaVersion(), 2) && Objects.equals(scope.product().getActiveFlag(), 1)
        && Objects.equals(scope.module().getRequiredFlag(), 1) && "MISSING".equals(scope.module().getSourceAvailability())
        && actor.canEditModule(scope.task(), scope.module());
  }

  private Scope scope(Long productId, TechnicalDataActor actor, Integer expected) {
    var found = repository.findProduct(productId).orElseThrow(() -> invalid("补录产品不存在"));
    var task = (expected == null ? repository.findTask(found.getTaskId()) : repository.lockTask(found.getTaskId())).orElseThrow();
    var product = expected == null ? found : repository.lockProduct(productId).orElseThrow();
    if (expected != null && product.getCurrentEditVersionId() != null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    var modules = expected == null ? tasks.findModules(productId) : repository.lockModules(productId);
    if (actor == null || !actor.canReadTask(task, modules)) throw forbidden("无权读取此补录产品");
    var module = modules.stream().filter(row -> "SALARY".equals(row.getModuleType())).findFirst().orElseThrow(() -> invalid("产品没有工资模块"));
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
  void checkManualRequest(TechnicalDataSalarySaveRequest request, TechnicalDataActor actor) {
    boolean directManual = "MANUAL".equals(request.getEntryMode());
    if ((directManual || request.getIndirectManual() != null) && !manualAllowed(actor))
      throw forbidden("当前账号或环境未开放直接填写工资");
    if (directManual && (request.getManual() == null || request.getFileSha256() != null || request.getDirectAdjustment() != null))
      throw invalid("请填写直接工资和备注说明");
    if (!directManual && request.getManual() != null) throw invalid("当前录入方式不接受手填直接工资");
  }

  record Prepared(com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryCmsSource source,List<QuoteTechSalaryItem> items,List<String> issues) {}

  /** Read and validate the authorized current input without allocating or writing a draft. */
  Prepared previewInput(QuoteTechTask task, QuoteTechProduct product, TechnicalDataSalarySaveRequest request) {
    if(request==null || !request.getUnknownFields().isEmpty()
        || !Set.of("REFERENCE","UPLOAD","MANUAL").contains(Objects.toString(request.getEntryMode(),""))) throw invalid("工资请求不完整或包含不支持的字段");
    boolean reference = "REFERENCE".equals(request.getEntryMode());
    boolean manualIndirect = request.getIndirectManual() != null;
    Boolean hasIndirect = request.getHasIndirectSalary();
    if (reference && request.getFileSha256() != null) throw invalid("参考方式不能带入上传文件");
    if (reference && hasIndirect != null) throw invalid("参考成品的辅助人员工资请随料号带出或直接填写");
    if ("UPLOAD".equals(request.getEntryMode()) && (request.getFileSha256() == null || request.getFileSha256().isBlank()))
      throw invalid("请上传校验通过的工时表");
    if (!reference && request.getDirectAdjustment() != null) throw invalid("仅参考成品的直接人工工资允许调整");
    if (!reference && manualIndirect && !Boolean.TRUE.equals(hasIndirect))
      throw invalid("直接填写辅助人员工资时请选择有辅助人员工资");
    if (!reference && hasIndirect == null && request.getReferenceMaterialNo() == null)
      throw invalid("请选择是否有辅助人员工资");

    // 直接人工参照成品时始终验证该成品。其他两种方式只有辅助工资选参考才读取 CMS。
    boolean needsReference = reference || (!manualIndirect && !Boolean.FALSE.equals(hasIndirect));
    if (!needsReference && (request.getReferenceMaterialNo() != null || request.getReferenceFingerprint() != null))
      throw invalid(manualIndirect ? "辅助人员工资不能同时手填和引用参考成品" : "已选无辅助人员工资，请清除工资参考料号");
    var source = needsReference ? sources.requireReference(task, product, request.getReferenceMaterialNo(),
        request.getReferenceFingerprint(), reference ? "REFERENCE" : "UPLOAD") : null;
    var items = salaryItems(product.getId(), source, request.getFileSha256(),
        request.getManual(), request.getDirectAdjustment(), request.getIndirectManual());
    var issues = TechnicalDataSalaryRules.validate(items, codec);
    return new Prepared(source,List.copyOf(items),issues);
  }

}
