package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingPartIdentity;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.MakePartProcessTypePolicy;
import com.sanhua.marketingcost.service.MakePartNoScrapConfirmationService;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.Nature;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingManufacturingRevision;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowOrchestrator;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingSourceQuery.Assessment;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingSourceQuery.State;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Map;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingResponse.ScrapMappingGap;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDrawingScrapGapLog.Notice;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDrawingScrapGapLog.Registered;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 只保存本人制造件模块；原始图库、正式 U9 及其他人的已填内容不回写。 */
@Service
public class TechnicalDataManufacturingApplicationService {
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.mapper.ElectronicDrawingSourceNodeMapper drawingNodes;
  private final TechnicalDataUnchangedModuleReuse reuse;
  private final TechnicalDataReadPolicy readPolicy;
  private static final Logger log = LoggerFactory.getLogger(TechnicalDataManufacturingApplicationService.class);
  private final TechnicalDataSharedModules sharedModules;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataTaskRepository tasks;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataSourceSnapshotFactory snapshots;
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final TechnicalDataManufacturingSourceQuery sources;
  private final MaterialMasterRawMapper materials;
  private final MakePartScrapMappingService scraps;
  private final MakePartProcessTypePolicy processTypes;
  private final TechnicalScrapCatalog catalog;
  private final TechnicalDrawingScrapCandidates materialScraps;
  private final TechnicalDrawingScrapGapLog gapLog;
  private final MakePartNoScrapConfirmationService noScrap;
  private final ElectronicDrawingHybridBomService hybridBom;
  private final ElectronicDrawingManufacturingRevision revisions;
  private final ElectronicDrawingWorkflowOrchestrator workflow;
  private final TransactionTemplate transaction;
  private final TechnicalDataMaterialPriceQuery prices;
  private final TechnicalDataManufacturingPrices missingPrices;
  private final TechnicalDataManufacturingReuseQuery componentReuse;
  private final TechnicalNetWeights netWeights;
  private final TechnicalDataPendingState pending;
  private final com.sanhua.marketingcost.mapper.QuoteTechModuleMapper moduleMapper;
  private final com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository recipients;

  public TechnicalDataManufacturingApplicationService(QuoteTechnicalDataRepository repository,
      TechnicalDataTaskRepository tasks, TechnicalDataVersionContentCodec codec,
      TechnicalDataSourceSnapshotFactory snapshots, ElectronicDrawingWorkflowContextPort contexts,
      TechnicalDataManufacturingSourceQuery sources, MaterialMasterRawMapper materials,
      MakePartScrapMappingService scraps, MakePartNoScrapConfirmationService noScrap,
      TechnicalDrawingScrapCandidates materialScraps, TechnicalDrawingScrapGapLog gapLog,
      ElectronicDrawingHybridBomService hybridBom, ElectronicDrawingWorkflowOrchestrator workflow,
      PlatformTransactionManager transactionManager, TechnicalDataMaterialPriceQuery prices, TechnicalDataSharedModules sharedModules, TechnicalDataReadPolicy readPolicy,
      ElectronicDrawingManufacturingRevision revisions, TechnicalDataUnchangedModuleReuse reuse,
      TechnicalDataManufacturingPrices missingPrices, TechnicalDataManufacturingReuseQuery componentReuse,
      TechnicalDataPendingState pending,
      com.sanhua.marketingcost.mapper.QuoteTechModuleMapper moduleMapper,
      com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository recipients,
      TechnicalNetWeights netWeights, TechnicalScrapCatalog catalog, MakePartProcessTypePolicy processTypes) {
    this.processTypes = processTypes;
    this.catalog = catalog;
    this.netWeights = netWeights;
    this.materialScraps = materialScraps;
    this.gapLog = gapLog;
    this.moduleMapper = moduleMapper;
    this.recipients = recipients;
    this.pending = pending;
    this.componentReuse = componentReuse;
    this.missingPrices = missingPrices;
    this.reuse = reuse;
    this.revisions = revisions;
    this.readPolicy=readPolicy;
    this.sharedModules = sharedModules;
    this.repository = repository; this.tasks = tasks; this.codec = codec; this.snapshots = snapshots;
    this.contexts = contexts; this.sources = sources; this.materials = materials; this.scraps = scraps; this.noScrap = noScrap;
    this.hybridBom = hybridBom; this.workflow = workflow;
    this.transaction = new TransactionTemplate(transactionManager);
    this.prices = prices;
  }

  public TechnicalDataManufacturingResponse read(Long productId, Long versionId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    Long selected = readPolicy.readVersion(scope.product(), scope.module(), actor, versionId);
    var version = selected == null ? null : repository.findVersion(selected).orElseThrow(() -> invalid("制造件版本不存在"));
    if (version != null && !Objects.equals(version.getProductId(), productId)) throw forbidden("不能读取其他产品版本");
    var saved = codec.manufacturing(version);
    boolean historical = versionId != null || version != null && !"DRAFT".equals(version.getVersionStatus());
    var context = historical ? null : context(scope);
    boolean formalAvailable = !historical && "AVAILABLE".equals(scope.module().getSourceAvailability())
        && context.sourceVersionId() == null;
    var edit = historical || formalAvailable ? null : editSource(scope, actor, context, version, saved);
    Assessment source = edit == null ? null : edit.source();
    if (edit != null) saved = edit.saved();
    var rawIssues = historical ? List.<String>of() : TechnicalDataManufacturingRules.drawingRawIssues(saved);
    var issues = !historical && !Objects.equals(scope.module().getRequiredFlag(), 1) ? List.<String>of()
        : !rawIssues.isEmpty() ? rawIssues
        : saved == null ? List.<String>of("请先保存原材料或下级关系检查结果")
        : historical || reuse.unchanged(scope.product(), version, "MANUFACTURING")
            ? TechnicalDataManufacturingRules.validate(saved, scope.product()) : validate(scope.product(), saved, source);
    var inputs = saved == null || !rawIssues.isEmpty() || !TechnicalDataManufacturingRules.validate(saved, scope.product()).isEmpty()
        ? List.<TechnicalDataManufacturingResponse.CalculationInput>of()
        : saved.items().stream().map(TechnicalDataManufacturingRules::calculationInput).toList();
    boolean composed = rawIssues.isEmpty() && context != null && context.compositionFingerprint() != null;
    String bomMessage = historical ? null : !rawIssues.isEmpty() ? rawIssues.getFirst()
        : formalAvailable ? "来源检查已有正式 U9 下级关系，无需补录原材料"
        : composed ? "原材料关系已挂入本产品的 BOM，审批和报价确认通过后用于核算"
        : ElectronicDrawingWorkflowStage.VALIDATION_FAILED.equals(context.workflowStage())
            ? "资料已保存，BOM 检查尚未通过，请核实来源与下级关系后重新检查"
            : "BOM 尚未组好，补齐原材料并完成待确认项后重新检查";
    boolean editable = !historical && (actor.canEditModule(scope.task(), scope.module())
        || discoveredMissing(scope, actor, source));
    return new TechnicalDataManufacturingResponse(productId, scope.product().getRowVersion(), selected,
        editable, historical, workbenchSource(context, source), saved, issues, inputs,
        composed, bomMessage,
        historical ? List.of() : priceRequirements(context, saved, source),
        !historical && actor.canEditModule(scope.task(), scope.module())
            ? componentReuse.find(scope.task(), scope.product(), source, saved, actor) : List.of(),
        editable && source != null ? currentGaps(gapLog.current(productId), source, context) : List.of(),
        source == null ? Map.of() : netWeights.adoptedGrams(scope.task(),
            source.nodes().stream().filter(n -> n.state() == State.MISSING_RAW)
                .map(TechnicalDataManufacturingSourceQuery.Node::parentMaterialNo).toList()));
  }

  private TechnicalDataManufacturingSourceQuery.Edit editSource(Scope scope, TechnicalDataActor actor,
      ElectronicDrawingWorkContext context) {
    var id = scope.product().getCurrentEditVersionId();
    var version = id == null ? null : repository.findVersion(id).orElseThrow();
    return editSource(scope, actor, context, version, codec.manufacturing(version));
  }

  private TechnicalDataManufacturingSourceQuery.Edit editSource(Scope scope, TechnicalDataActor actor,
      ElectronicDrawingWorkContext context, QuoteTechDataVersion version, Manufacturing saved) {
    if (saved != null && !saved.items().isEmpty() && version != null && "DRAFT".equals(version.getVersionStatus())
        && Objects.equals(version.getId(), scope.product().getCurrentEditVersionId())
        && Objects.equals(version.getProductId(), scope.product().getId()) && actor != null) {
      var module = scope.module() != null ? scope.module() : tasks.findModules(scope.product().getId()).stream()
          .filter(row -> "MANUFACTURING".equals(row.getModuleType())).findFirst().orElse(null);
      if (module != null && Objects.equals(version.getId(), module.getCurrentVersionId())
          && actor.canEditModule(scope.task(), module))
        return sources.forEdit(context, version.getId(), saved);
    }
    return new TechnicalDataManufacturingSourceQuery.Edit(sources.inspect(context), saved);
  }

  /** 报价查看入口：未分派也能查看实际制造件行；不创建任务或技术草稿。 */
  public TechnicalDataManufacturingResponse readQuote(Long itemId, String accountingMonth, TechnicalDataActor actor) {
    if (actor == null || !actor.canViewSupplementOverview()) throw forbidden("无权查看报价制造件明细");
    String month;
    try { month = java.time.YearMonth.parse(accountingMonth).toString(); }
    catch (RuntimeException exception) { throw invalid("核算月份应为 YYYY-MM"); }
    String businessUnit = com.sanhua.marketingcost.security.BusinessUnitContext.getCurrentBusinessUnitType();
    if (!actor.admin() && (businessUnit == null || businessUnit.isBlank())) throw forbidden("请选择当前业务单元");
    var context = contexts.loadForCurrentBusinessUnit(itemId, month);
    var product = repository.findActiveProduct(itemId, month);
    // 已分派后沿用原版本查看策略：报价员仅看已提交内容，不暴露技术员工作草稿。
    if (product.isPresent()) return read(product.get().getId(), null, actor);
    var source = sources.inspect(context);
    return new TechnicalDataManufacturingResponse(null, 0, null, false, false, workbenchSource(context, source),
        null, List.of(), List.of(), false, null, priceRequirements(context, null, source), List.of());
  }

  private Assessment workbenchSource(ElectronicDrawingWorkContext context, Assessment source) {
    if (source == null || source.nodes().stream().noneMatch(node -> node.state() == State.PURCHASE)) return source;
    var removed = drawingNodes.removedPurchaseNodes(context.oaFormItemId(), context.oaNo(),
        context.accountingMonth(), context.priceOrgCode(), source.sourceVersionId());
    if (removed.isEmpty()) return source;
    var visible = source.nodes().stream()
        .filter(node -> node.state() != State.PURCHASE || !removed.contains(node.sourceNodeId())).toList();
    // 保存时仍用完整图库的指纹校验；历史提交由原快照展示。
    return new Assessment(source.sourceVersionId(), source.accountingMonth(), source.fingerprint(),
        visible, source.unavailableReason(), source.purchaseUsage().entrySet().stream()
            .filter(entry -> !removed.contains(entry.getKey()))
            .collect(java.util.stream.Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)));
  }

  private List<TechnicalDataMaterialPriceQuery.PriceRequirement> priceRequirements(
      ElectronicDrawingWorkContext context, Manufacturing saved, Assessment source) {
    var existing = prices.check(context, applicableRaw(saved, source));
    if (source == null) return existing;
    var codes = new java.util.LinkedHashSet<String>();
    for (var node : source.nodes()) {
      if (node.recipeComponents() == null) continue;
      for (var component : node.recipeComponents()) {
        if (component.materialNo() != null) codes.add(component.materialNo());
        else component.candidates().forEach(candidate -> codes.add(candidate.materialNo()));
      }
    }
    var result = new ArrayList<>(existing);
    if (!codes.isEmpty()) result.addAll(prices.checkDrawingPurchases(context, codes));
    if (saved != null && saved.evidence() != null && Objects.equals(saved.evidence().drawingSourceVersionId(), source.sourceVersionId()))
      result.addAll(prices.checkDrawingPurchaseModels(context, saved));
    return List.copyOf(result);
  }

  private Manufacturing applicableRaw(Manufacturing saved, Assessment source) {
    if (source == null || saved == null || saved.items() == null || saved.evidence() == null
        || !Objects.equals(saved.evidence().drawingSourceVersionId(), source.sourceVersionId())) return null;
    var applicable = saved.items().stream().filter(raw -> TechnicalDataManufacturingRules.drawingRawIssue(raw) == null)
        .filter(raw -> source.nodes().stream().anyMatch(node ->
        node.state() == State.MISSING_RAW && node.sourceNodeId().toString().equals(raw.parentSourceNodeId())
            && Objects.equals(node.parentMaterialNo(), raw.parentMaterialNo()))).toList();
    return new Manufacturing(applicable, saved.evidence());
  }

  public MaterialOption material(Long productId, String materialNo, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    var row = material(context(scope), materialNo);
    return new MaterialOption(row.getMaterialCode(), row.getMaterialName(), row.getDrawingNo(), row.getMaterialSpec(), row.getUnit());
  }

  public TechnicalDataManufacturingResponse save(Long productId, TechnicalDataManufacturingSaveRequest request, TechnicalDataActor actor) {
    boolean changed = Boolean.TRUE.equals(transaction.execute(status -> saveDraft(productId, request, actor)));
    return afterSave(productId, actor, changed);
  }

  private TechnicalDataManufacturingResponse afterSave(Long productId, TechnicalDataActor actor, boolean changed) {
    var saved = read(productId, null, actor);
    if (changed && saved.issues().isEmpty()) {
      var context = context(scope(productId, actor, null));
      try {
        workflow.resumeAfterManufacturingSave(context.workflowId(), context.businessUnitType(),
            context.applicableOrgCode(), context.accountingMonth());
      } catch (RuntimeException exception) {
        // 草稿已提交，后续组树失败不得谎报“保存失败”或恢复已删掉的旧关系。
        log.warn("manufacturing saved; BOM check pending: productId={} itemId={} month={}",
            productId, context.oaFormItemId(), context.accountingMonth(), exception);
      }
      return read(productId, null, actor);
    }
    return saved;
  }

  private boolean saveDraft(Long productId, TechnicalDataManufacturingSaveRequest request, TechnicalDataActor actor) {
    if (request == null || !request.getUnknownFields().isEmpty() || request.getExpectedVersion() == null
        || request.getExpectedVersion() < 0 || request.getItems() == null) throw invalid("制造件输入或并发版本不完整，不能修改来源字段");
    var scope = scope(productId, actor, request.getExpectedVersion());
    boolean discovered = !Integer.valueOf(1).equals(scope.module().getRequiredFlag())
        && discoveredMissing(scope, actor, sources.inspect(context(scope)));
    if (!Objects.equals(scope.product().getActiveFlag(), 1) || !Objects.equals(scope.product().getContentSchemaVersion(), 2)
        || !(actor.canEditModule(scope.task(), scope.module()) || discovered)) throw forbidden("当前制造件模块未分派给本人或已提交审批");
    sharedModules.requireOwnership(productId, "MANUFACTURING");
    if (reuse.save(scope.product(), scope.module(), request, actor.userId())) return false;
    if (!discovered && !"MISSING".equals(scope.module().getSourceAvailability())) throw invalid("制造件缺口尚未确认，请先检查来源并分派");
    var prepared=previewInput(scope.task(),scope.product(),request,actor);
    var context=prepared.context();var assessment=prepared.source();var content=prepared.content();
    var issues=prepared.issues();var now=prepared.checkedAt();
    if (request.getEditedSourceNodeId() != null) gapNode(assessment, request.getEditedSourceNodeId());
    scope = openModule(scope, actor, assessment, now, discovered);
    retireSavedNotices(scope, actor, context, content, request.getEditedSourceNodeId(), request.getEditedNoticeId());
    // 仅原材料被退回时，已确认的图库仍只读；重建使用独立来源，不能删除已发布树。
    var revision = revisions.prepare(context);
    if (!revision.sourceNodeIds().isEmpty()) {
      carryGapNotices(scope, revision.sourceNodeIds(), revision.context(), actor);
      context = revision.context();
      var revisedSource = sources.inspect(context);
      var revisedLines = new ArrayList<RawMaterial>();
      for (var row : content.items()) {
        Long nodeId = revision.sourceNodeIds().get(Long.valueOf(row.parentSourceNodeId()));
        if (nodeId == null) throw invalid("制造件原材料没有对应的修订来源节点");
        revisedLines.add(new RawMaterial("RAW:" + nodeId, nodeId.toString(), context.sourceVersionId(),
            row.parentMaterialNo(), row.rawMaterialNo(), row.rawMaterialDrawingNo(), row.netWeightKg(),
            row.quantityPerParent(), row.unit(), row.sourceReference(), row.grossWeightKg(), row.netLengthMm(), row.evidence()));
      }
      content = new Manufacturing(revisedLines, new ManufacturingEvidence(scope.product().getOaFormItemId(),
          scope.product().getAccountingMonth(), context.sourceVersionId(), revisedSource.fingerprint(), now), supplies(revisedSource, content, revision.sourceNodeIds(), null),
          TechnicalMakePartDetails.revisedUsages(content, assessment.sourceVersionId(), revisedSource.sourceVersionId(), revision.sourceNodeIds()));
      issues = validate(scope.product(), content, revisedSource);
      assessment = revisedSource;
    }
    hybridBom.invalidateDraftComposition(context);
    persist(scope, actor, content, assessment, issues, now);
    return true;
  }

  private Scope openModule(Scope scope, TechnicalDataActor actor, Assessment assessment, LocalDateTime now, boolean discovered) {
    if (discovered) {
      if (scope.task().getOaAssignmentVersion() != null && scope.task().getOaAssignmentVersion() > 0)
        recipients.discoveredManufacturingScope(scope.task().getId(), actor.userId());
      if (moduleMapper.openDiscoveredManufacturing(scope.module().getId(), scope.module().getRowVersion(),
          actor.userId(), actor.name(), assessment.fingerprint(), now) != 1) throw conflict("制造件办理范围已变化，请刷新后重试");
      return scope(scope.product().getId(), actor, scope.product().getRowVersion());
    }
    return scope;
  }

  public record SupplyRequest(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
      Long sourceNodeId, String mode, String itemNo, TechnicalDataManufacturingSaveRequest.Item raw,
      List<ElectronicDrawingRecipe.Entry> components, String pricingUnit, BigDecimal quantityPerPiece) {
    public SupplyRequest(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
        Long sourceNodeId, String mode, String itemNo, TechnicalDataManufacturingSaveRequest.Item raw,
        List<ElectronicDrawingRecipe.Entry> components) {
      this(expectedVersion, sourceVersionId, sourceFingerprint, sourceNodeId, mode, itemNo, raw, components, null, null);
    }
    public SupplyRequest(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
        Long sourceNodeId, String mode, String itemNo, TechnicalDataManufacturingSaveRequest.Item raw) {
      this(expectedVersion, sourceVersionId, sourceFingerprint, sourceNodeId, mode, itemNo, raw, null);
    }
    public SupplyRequest(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
        Long sourceNodeId, String mode, String itemNo) {
      this(expectedVersion, sourceVersionId, sourceFingerprint, sourceNodeId, mode, itemNo, null);
    }
  }

  public TechnicalDataManufacturingResponse saveSupply(Long productId, SupplyRequest request, TechnicalDataActor actor) {
    if (request == null || request.expectedVersion() == null || request.sourceNodeId() == null
        || !Set.of("MANUFACTURE", "OUTSOURCE", "PURCHASE", "RECIPE").contains(Objects.toString(request.mode(), "")))
      throw invalid("请选择供货方式");
    transaction.executeWithoutResult(status -> updateSupply(productId, request, actor));
    return afterSave(productId, actor, true);
  }

  @org.springframework.transaction.annotation.Transactional(readOnly = true)
  public TechnicalRecipeHistory.Target recipeTarget(Long productId, Integer expectedVersion, Long sourceVersionId,
      String fingerprint, Long sourceNodeId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    if (!Objects.equals(scope.product().getRowVersion(), expectedVersion)) throw conflict("资料已被其他会话修改，请刷新后重试");
    var context = context(scope);
    var source = editSource(scope, actor, context).source();
    var node = editableSupplyNode(scope, actor, source, discoveredMissing(scope, actor, source),
        sourceVersionId, fingerprint, sourceNodeId);
    return new TechnicalRecipeHistory.Target(context.businessUnitType(), context.priceOrgCode(),
        context.materialOrgCode(), context.accountingMonth(), node.recipeComponents());
  }

  private TechnicalDataManufacturingSourceQuery.Node editableSupplyNode(Scope scope, TechnicalDataActor actor,
      Assessment source, boolean discovered, Long sourceVersionId, String fingerprint, Long sourceNodeId) {
    if (!Integer.valueOf(1).equals(scope.product().getActiveFlag()) || !Integer.valueOf(2).equals(scope.product().getContentSchemaVersion())
        || !(actor.canEditModule(scope.task(), scope.module()) && "MISSING".equals(scope.module().getSourceAvailability()) || discovered))
      throw forbidden("当前补录未分派给本人或已提交");
    sharedModules.requireOwnership(scope.product().getId(), "MANUFACTURING");
    if (!Objects.equals(source.sourceVersionId(), sourceVersionId)
        || !Objects.equals(source.fingerprint(), fingerprint)) throw conflict("图库明细已变化，请刷新");
    var target = source.nodes().stream().filter(n -> n.sourceNodeId().equals(sourceNodeId))
        .findFirst().orElseThrow(() -> conflict("当前图库没有这个待补节点"));
    if (!ElectronicDrawingRecipe.models(target.drawingNo(), target.name(), target.specification()).isEmpty()
        && (target.state() == State.WAIT_FINANCE || target.state() == State.DRAWING_READY))
      throw forbidden("图库配方由报价员在核算页填写用量");
    return target;
  }

  private void updateSupply(Long productId, SupplyRequest request, TechnicalDataActor actor) {
    var scope = scope(productId, actor, request.expectedVersion());
    var context = context(scope);
    var edit = editSource(scope, actor, context);
    var source = edit.source();
    boolean discovered = discoveredMissing(scope, actor, source);
    var target = editableSupplyNode(scope, actor, source, discovered, request.sourceVersionId(),
        request.sourceFingerprint(), request.sourceNodeId());
    boolean recipe = "RECIPE".equals(request.mode());
    if (recipe != (target.recipeComponents() != null && !target.recipeComponents().isEmpty()))
      throw invalid("配方需分别确认各组分的料号和用量");
    if (recipe && (request.raw() != null || request.itemNo() != null)
        || !recipe && request.components() != null)
      throw invalid("本次输入与图库节点类型不一致");
    if (!recipe && source.nodes().stream().anyMatch(parent -> parent.recipeComponents() != null
        && !parent.recipeComponents().isEmpty() && parent.sourceSequence().equals(target.parentSourceSequence())))
      throw invalid("请在配方原行修改各组分的料号和用量");
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).truncatedTo(ChronoUnit.SECONDS);
    scope = openModule(scope, actor, source, now, discovered);
    // 锁定本报价的图库草稿，与财务修正互斥。已发布的版本先复制为新的修订。
    var revision = revisions.prepare(context);
    carryGapNotices(scope, revision.sourceNodeIds(), revision.context(), actor);
    Long nodeId = revision.sourceNodeIds().getOrDefault(target.sourceNodeId(), target.sourceNodeId());
    context = revision.context();
    var row = drawingNodes.selectById(nodeId);
    if (row == null || !context.sourceVersionId().equals(row.getSupplementVersionId())
        || !Objects.equals(target.supplyMode(), row.supplyMode())
        || row.supplyMode() == null && !Set.of("UNMATCHED", "AMBIGUOUS").contains(row.getMatchStatus()))
      throw conflict("图库节点已经更新，请刷新");
    if (revision.sourceNodeIds().isEmpty() && !source.fingerprint().equals(sources.inspect(context).fingerprint())) throw conflict("图库来源已经更新，请刷新");
    if (recipe) {
      saveRecipe(context, row, target, request.components(), actor, now);
    } else {
      var direct = source.purchaseUsage().get(target.sourceNodeId());
      String requested = DrawingPartIdentity.itemNo(request.itemNo(), target.drawingNo(), target.name(), target.specification());
      if ("PURCHASE".equals(request.mode()) && direct != null
          && (Objects.equals(requested, target.drawingNo()) || Objects.equals(requested, direct.materialNo()))) {
        if (request.quantityPerPiece() != null || request.pricingUnit() != null)
          throw invalid("已有对应父件的 U9 用量，请刷新后按 U9 料号确认");
        requested = direct.materialNo();
      }
      saveSingleSupply(context, row, target, request, requested, actor, now);
    }
    if ("PURCHASE".equals(request.mode())) gapLog.change(productId, scope.task().getId(), context, nodeId, null, actor);
    var updated = sources.inspect(context);
    var changed = updated.nodes().stream().filter(n -> n.sourceNodeId().equals(nodeId)).findFirst()
        .orElseThrow(() -> invalid("此节点已被当前核算规则排除"));
    if (changed.state() == State.ERROR || (recipe ? changed.state() != State.DRAWING_READY
        : !Objects.equals(changed.supplyMode(), request.mode())))
      throw invalid(changed.message());
    if (recipe && updated.nodes().stream().filter(n -> changed.sourceSequence().equals(n.parentSourceSequence()))
        .anyMatch(n -> n.state() != State.PURCHASE))
      throw invalid("组分的有效供货形态不是采购，请核实当前组织的料品及形态规则");
    var changedSupply = recipe ? null : purchaseInput(changed, row, request);
    var previous = edit.saved();
    var lines = new ArrayList<RawMaterial>();
    if (previous != null && previous.evidence() != null && Objects.equals(previous.evidence().drawingSourceVersionId(), source.sourceVersionId())) {
      for (var raw : previous.items()) {
        Long original = Long.valueOf(raw.parentSourceNodeId());
        Long key = revision.sourceNodeIds().getOrDefault(original, original);
        var parent = updated.nodes().stream().filter(n -> n.sourceNodeId().equals(key) && n.state() == State.MISSING_RAW
            && n.parentMaterialNo().equals(raw.parentMaterialNo())).findFirst();
        if (parent.isPresent()) lines.add(new RawMaterial("RAW:" + key, key.toString(), context.sourceVersionId(),
            raw.parentMaterialNo(), raw.rawMaterialNo(), raw.rawMaterialDrawingNo(), raw.netWeightKg(), raw.quantityPerParent(),
            raw.unit(), raw.sourceReference(), raw.grossWeightKg(), raw.netLengthMm(), raw.evidence()));
      }
    }
    if (request.raw() != null) {
      if (changed.state() != State.MISSING_RAW) throw invalid("当前节点无需填写原材料");
      var raw = request.raw();
      if (raw.getParentSourceNodeId() != null && !target.sourceNodeId().equals(raw.getParentSourceNodeId()))
        throw invalid("原材料不属于所选图号");
      raw.setParentSourceNodeId(nodeId);
      var rawRequest = new TechnicalDataManufacturingSaveRequest();
      rawRequest.setSourceVersionId(context.sourceVersionId()); rawRequest.setSourceFingerprint(updated.fingerprint());
      rawRequest.setItems(List.of(raw));
      // 当前节点和用料在同一事务中保存，校验失败时一起撤销。兄弟节点保留自身单件用量。
      var prepared = prepareRows(scope, rawRequest, actor, context, updated, false, new Manufacturing(lines, null));
      lines.removeIf(item -> item.parentSourceNodeId().equals(nodeId.toString()));
      lines.addAll(prepared.content().items());
    }
    var content = new Manufacturing(TechnicalDataManufacturingRules.samePartWeights(lines), new ManufacturingEvidence(scope.product().getOaFormItemId(),
        scope.product().getAccountingMonth(), context.sourceVersionId(), updated.fingerprint(), now), supplies(
            updated, previous, revision.sourceNodeIds(), changedSupply),
        TechnicalMakePartDetails.revisedUsages(previous, source.sourceVersionId(), updated.sourceVersionId(), revision.sourceNodeIds()));
    contexts.record(context, "TECH_DRAWING_SUPPLY", recipe
        ? actor.name() + "：" + row.getSourceName() + " 配方组分 " + changed.recipeComponents()
        : actor.name() + "：" + row.getDrawingCode() + " " + changed.itemNo() + " " + changed.supplyMode());
    if (request.raw() != null) gapLog.change(productId, scope.task().getId(), context, nodeId, null, actor);
    hybridBom.invalidateDraftComposition(context);
    persist(scope, actor, content, updated, validate(scope.product(), content, updated), now);
  }

  private void saveSingleSupply(ElectronicDrawingWorkContext context, ElectronicDrawingSourceNode row,
      TechnicalDataManufacturingSourceQuery.Node target, SupplyRequest request, String requested, TechnicalDataActor actor, LocalDateTime now) {
    if (target.state() != State.SUPPLY_NEEDED && target.supplyMode() == null)
      throw invalid("仅能填写待确认的末级图号");
    String id = itemNo(requested);
    // 名称和材质只能提供候选，不能因为它与另一件料的型号或规格相同而自动选中。
    boolean descriptionOnly = DrawingPartIdentity.value(target.drawingNo()) == null
        && id.equals(DrawingPartIdentity.description(target.name(), target.specification()));
    var candidates = descriptionOnly ? List.<MaterialMasterRaw>of() : exact(context, id);
    if (!descriptionOnly && candidates.isEmpty() && "PURCHASE".equals(request.mode())) {
      candidates = materials.selectDrawingRecipeCandidates(Set.of(id), context.materialOrgCode()).stream()
          .filter(material -> ElectronicDrawingRecipe.matches(material, id)).toList();
    }
    if (candidates.size() > 1) throw invalid("型号对应多个料号，请选择具体料号");
    MaterialMasterRaw matched = candidates.isEmpty() ? null : candidates.getFirst();
    if (matched != null && !Nature.parse(matched.getShapeAttr()).name().equals(request.mode()))
      throw invalid("所选供货方式与该料号的档案形态不一致，请核对");
    String code = matched == null ? null : matched.getMaterialCode();
    if (drawingNodes.updateSupply(row.getId(), context.sourceVersionId(), row.getMatchStatus(), "TECH_" + request.mode(),
        code == null ? id : code, code, Long.toString(actor.userId()), now) != 1) throw conflict("图库节点已被修改，请刷新");
  }

  private void saveRecipe(ElectronicDrawingWorkContext context, ElectronicDrawingSourceNode parent,
      TechnicalDataManufacturingSourceQuery.Node target, List<ElectronicDrawingRecipe.Entry> entries,
      TechnicalDataActor actor, LocalDateTime now) {
    var children = drawingNodes.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.<ElectronicDrawingSourceNode>lambdaQuery()
        .eq(ElectronicDrawingSourceNode::getSupplementVersionId, context.sourceVersionId())
        .eq(ElectronicDrawingSourceNode::getParentSourceSequence, parent.getSourceSequence()));
    if (!children.isEmpty() && !ElectronicDrawingRecipe.savedGroup(parent, children))
      throw conflict("图库配方的下级关系已变化，请刷新");
    List<ElectronicDrawingSourceNode> resolved;
    try {
      resolved = ElectronicDrawingRecipe.resolve(parent, target.recipeComponents(), entries,
          code -> material(context, code));
    } catch (IllegalArgumentException error) {
      throw invalid(error.getMessage());
    }
    var additions = new ArrayList<ElectronicDrawingSourceNode>();
    for (var part : resolved) {
      var child = children.stream().filter(row -> part.getDrawingCode().equals(row.getDrawingCode())).findFirst().orElse(null);
      if (child == null) {
        if (part.getResolvedMaterialCode() != null) {
          part.setResolvedBy(Long.toString(actor.userId()));
          part.setResolvedAt(now);
        }
        additions.add(part);
      } else if (drawingNodes.updateRecipeComponent(child.getId(), context.sourceVersionId(), parent.getSourceSequence(),
          part.getTechnicalItemNo(), part.getResolvedMaterialCode(), part.getSourceName(), part.getQty(),
          part.getQuantityUnit(), Long.toString(actor.userId()), now) != 1)
        throw conflict("配方组分已变化，请刷新");
    }
    if (!additions.isEmpty() && drawingNodes.insertBatch(additions) != additions.size())
      throw conflict("配方组分未完整保存");
  }

  private void carryGapNotices(Scope scope, Map<Long, Long> replacement, ElectronicDrawingWorkContext context,
      TechnicalDataActor actor) {
    if (replacement.isEmpty()) return;
    for (var entry : gapLog.lockCurrentProduct(scope.product().getId()).entrySet()) {
      Long newNode = replacement.get(entry.getKey());
      if (newNode != null && !newNode.equals(entry.getKey())) {
        gapLog.change(scope.product().getId(), scope.task().getId(), context, newNode, entry.getValue().notice(), actor);
        gapLog.change(scope.product().getId(), scope.task().getId(), context, entry.getKey(), null, actor);
      }
    }
  }

  /** 单件计价依据只在保存时接收。已有 unit 和 quantityPerParent 保存采购单位及每个父件的实际用量。 */
  private DrawingSupply purchaseInput(TechnicalDataManufacturingSourceQuery.Node node,
      ElectronicDrawingSourceNode row, SupplyRequest request) {
    String unit = request.pricingUnit();
    var perPiece = request.quantityPerPiece();
    if (!"PURCHASE".equals(request.mode()) || node.catalogMatched() || row.getQuantityUnit() != null) {
      if (unit != null || perPiece != null) throw invalid("已确定的料品或用量不能另填计价单位");
      return null;
    }
    // 兼容旧客户端的整件采购请求。重量只从锁定的图库行取，不能用客户端的换算结果覆盖。
    if (unit == null || "件".equals(unit)) {
      if (perPiece != null) throw invalid("整件计价无需填写单件用量");
      return new DrawingSupply(node.sourceNodeId(), node.drawingNo(), node.name(), "PURCHASE",
          "件", node.itemNo(), false);
    }
    switch (unit) {
      case "千克", "克" -> {
        if (perPiece != null) throw invalid("按重量计价自动取图库单重，无需重复填写");
        var weight = row.getReferenceWeight();
        var basis = com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler
            .weightUnit(row.getReferenceWeightUnit());
        if (weight == null || weight.signum() <= 0 || basis == null)
          throw invalid("按重量计价需要有效的图库单重，请核对图号和单重单位");
        var grams = "kg".equals(basis) ? weight.movePointRight(3) : weight;
        perPiece = "千克".equals(unit) ? grams.movePointLeft(3) : grams;
      }
      case "卷", "米", "升", "毫升", "平方米" -> {
        if (perPiece == null || perPiece.signum() <= 0 || perPiece.stripTrailingZeros().scale() > 12)
          throw invalid("请填写大于 0 的单件计价用量，最多 12 位小数");
      }
      default -> throw invalid("计价单位仅支持件、卷、千克、克、米、升、毫升、平方米");
    }
    if (row.getQty() == null || row.getQty().signum() <= 0) throw invalid("图库数量必须大于 0");
    var actual = row.getQty().multiply(perPiece).stripTrailingZeros();
    if (actual.scale() > 8 || actual.precision() - actual.scale() > 12)
      throw invalid("实际用量最多支持 12 位整数和 8 位小数，请核对计价单位和数量");
    return new DrawingSupply(node.sourceNodeId(), node.drawingNo(), node.name(), "PURCHASE",
        unit, node.itemNo(), false, actual);
  }

  private List<DrawingSupply> supplies(Assessment source, Manufacturing previous,
      Map<Long, Long> revisedIds, DrawingSupply changed) {
    var retained = new java.util.HashMap<Long, DrawingSupply>();
    if (previous != null) for (var supply : previous.supplies()) {
      if ("PURCHASE".equals(supply.mode()) && !supply.catalogMatched() && supply.quantityPerParent() != null)
        retained.put(revisedIds.getOrDefault(supply.sourceNodeId(), supply.sourceNodeId()), supply);
    }
    if (changed != null) retained.put(changed.sourceNodeId(), changed);
    var recipeSequences = source.nodes().stream().filter(n -> n.recipeComponents() != null && !n.recipeComponents().isEmpty())
        .map(TechnicalDataManufacturingSourceQuery.Node::sourceSequence).collect(java.util.stream.Collectors.toSet());
    return source.nodes().stream().filter(n -> n.supplyMode() != null).map(n -> {
      boolean recipe = recipeSequences.contains(n.parentSourceSequence());
      var prior = retained.get(n.sourceNodeId());
      boolean measured = !recipe && prior != null && !n.catalogMatched() && "PURCHASE".equals(n.supplyMode())
          && Objects.equals(prior.itemNo(), n.itemNo()) && Objects.equals(prior.drawingNo(), n.drawingNo());
      return new DrawingSupply(n.sourceNodeId(), n.drawingNo(), n.name(), n.supplyMode(),
          measured ? prior.unit() : n.supplyUnit(), n.itemNo(), n.catalogMatched(),
          recipe ? n.quantityPerParent() : measured ? prior.quantityPerParent() : null);
    }).toList();
  }

  private void retireSavedNotices(Scope scope, TechnicalDataActor actor, ElectronicDrawingWorkContext context,
      Manufacturing content, Long edited, Long expectedNoticeId) {
    Long productId = scope.product().getId();
    if (edited != null) {
      boolean saved = content.items().stream().anyMatch(row -> edited.toString().equals(row.parentSourceNodeId()));
      if (saved) gapLog.change(productId, scope.task().getId(), context, edited, null, actor);
      else if (expectedNoticeId != null) {
        var current = gapLog.lockCurrent(productId, edited);
        if (current != null && expectedNoticeId.equals(current.id()))
          gapLog.change(productId, scope.task().getId(), context, edited, null, actor);
      }
      return;
    }
    // 旧表单保存会携带其他节点的旧用料。只有真正改变的用料才取代该节点的通知。
    var notices = gapLog.lockCurrentProduct(productId);
    if (notices.isEmpty()) return;
    var prior = scope.product().getCurrentEditVersionId() == null ? null
        : codec.manufacturing(repository.findVersion(scope.product().getCurrentEditVersionId()).orElseThrow());
    for (var row : content.items()) {
      Long node = Long.valueOf(row.parentSourceNodeId());
      if (!notices.containsKey(node)) continue;
      boolean unchanged = prior != null && prior.items().stream().anyMatch(old -> old.parentSourceNodeId().equals(row.parentSourceNodeId())
          && Objects.equals(old.rawMaterialNo(), row.rawMaterialNo()) && old.evidence() != null
          && Objects.equals(old.evidence().scrapMappings(), row.evidence().scrapMappings()));
      if (!unchanged) gapLog.change(productId, scope.task().getId(), context, node, null, actor);
    }
  }

  record UsageTarget(QuoteTechTask task, QuoteTechProduct product, Assessment source, Manufacturing saved,
      TechnicalMakePartCorrection correction) {}

  UsageTarget usageTarget(Long productId, TechnicalDataActor actor) {
    var scope = scope(productId, actor, null);
    return usageTarget(scope, actor, context(scope));
  }

  private UsageTarget usageTarget(Scope scope, TechnicalDataActor actor, ElectronicDrawingWorkContext context) {
    var product = scope.product();
    var assigned = actor.canEditModule(scope.task(), scope.module());
    var correction = assigned ? null : TechnicalMakePartCorrection.forTask(scope.task(),
        tasks.findModules(product.getId()), recipients.current(scope.task().getId()), actor);
    if (!Objects.equals(product.getActiveFlag(), 1) || !Objects.equals(product.getContentSchemaVersion(), 2)
        || !assigned && correction == null)
      throw forbidden("当前制造件模块未分派给本人或已提交审批");
    var id = product.getCurrentEditVersionId();
    if (context.compositionFingerprint() == null || context.sourceVersionId() == null)
      throw conflict("请先核实当前制造件关系");
    var draft = id == null ? null : repository.findVersion(id).orElseThrow();
    if (draft != null && (!"DRAFT".equals(draft.getVersionStatus()) || !product.getId().equals(draft.getProductId())))
      throw conflict("当前资料已提交，不能覆盖");
    var edit = editSource(scope, actor, context, draft, codec.manufacturing(draft));
    var saved = edit.saved();
    if (correction != null && saved == null && !edit.source().hasMissing() && !edit.source().hasUnresolved())
      return new UsageTarget(scope.task(), product, edit.source(), new Manufacturing(List.of(), null), correction);
    if (!assigned || id == null || !Objects.equals(scope.module().getCurrentVersionId(), id)
        || saved == null || saved.evidence() == null || edit.source().unavailableReason() != null
        || !Objects.equals(saved.evidence().drawingSourceVersionId(), edit.source().sourceVersionId()))
      throw conflict("图库版本已变化，请先核实当前制造件关系");
    return new UsageTarget(scope.task(), product, edit.source(), saved, null);
  }

  void saveUsage(Long productId, TechnicalDataActor actor, TechnicalMakePartDetails.Line line,
      TechnicalMakePartDetails.Change request) {
    transaction.executeWithoutResult(status -> {
      var scope = scope(productId, actor, request.expectedVersion());
      var context = context(scope);
      var target = usageTarget(scope, actor, context);
      sharedModules.requireOwnership(productId, "MANUFACTURING");
      var source = target.source();
      if (!Objects.equals(source.sourceVersionId(), request.sourceVersionId())
          || !Objects.equals(source.fingerprint(), request.sourceFingerprint()))
        throw conflict("制造件来源已变化，请刷新后核实");
      var previous = target.saved();
      var uses = new ArrayList<>(previous.makePartUsages());
      uses.removeIf(row -> line.parentPath().equals(row.parentPath())
          && line.originalMaterialNo().equals(row.originalMaterialNo()));
      var material = usageMaterial(context, line, request);
      uses.add(new MakePartUsage(line.parentPath(), line.originalMaterialNo(), material));
      var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).truncatedTo(ChronoUnit.MICROS);
      var evidence = new ManufacturingEvidence(scope.product().getOaFormItemId(), scope.product().getAccountingMonth(),
          source.sourceVersionId(), source.fingerprint(), now);
      var content = new Manufacturing(previous.items(), evidence, previous.supplies(), uses);
      if (target.correction() != null) {
        target.correction().include(scope.task(), scope.module(), source.fingerprint(), now, moduleMapper, recipients);
        scope = scope(productId, actor, request.expectedVersion());
      }
      // 只改本单自制件的计价输入。已确认的图库关系不作废、不复制。
      persist(scope, actor, content, source, validate(scope.product(), content, source), now);
    });
  }

  private RawMaterial usageMaterial(ElectronicDrawingWorkContext context, TechnicalMakePartDetails.Line line,
      TechnicalMakePartDetails.Change request) {
    var input = request.material();
    var raw = material(context, input.getRawMaterialNo());
    var code = raw.getMaterialCode();
    var net = input.getNetWeightG();
    var gross = input.getGrossWeightKg();
    if (net == null || net.signum() <= 0 || TechnicalDataManufacturingUnits.grossWeightG(gross).compareTo(net) < 0)
      throw invalid("单件净重必须大于 0，毛重不能小于净重");
    var process = processTypes.resolve(raw.getUnit()).getItemProcessType();
    var quantity = TechnicalDataManufacturingUnits.purchasingQuantity(gross, raw.getUnit(), process);
    if (MakePartProcessTypePolicy.PROCESS_TYPE_BLANK.equals(process) && Objects.equals(line.unit(), raw.getUnit())
        && line.quantityPerParent() != null && quantity.compareTo(line.quantityPerParent()) != 0)
      throw invalid("毛坯用量不是每件一只，请在 BOM 中核实单件用量");
    Recovery recovery;
    if (request.explicitScrap()) {
      var selected = catalog.resolve(context.businessUnitType(), context.accountingMonth(), context.materialOrgCode(),
          input.getScrapMaterialNo(), input.getScrapText(), Boolean.TRUE.equals(input.getNoScrap()));
      recovery = selected == null ? new Recovery("NO_SCRAP_CONFIRMED", List.of(), true)
          : new Recovery("MATCHED", List.of(selected), true);
    } else {
      recovery = recovery(code, false, input, context);
    }
    var model = input.getRawMaterialModel() == null ? raw.getMaterialModel()
        : materialIdentifier(null, input.getRawMaterialModel());
    var evidence = new ManufacturingNodeEvidence(line.parentName(), line.parentModel(), BigDecimal.ONE,
        net, "g", raw.getMaterialName(), raw.getMaterialSpec(), recovery.status(), recovery.mappings(), false,
        true, recovery.selected(), process, model, false, !Objects.equals(raw.getMaterialModel(), model));
    return new RawMaterial(MakePartUsage.key(line.parentPath(), line.originalMaterialNo()), line.parentPath(),
        context.sourceVersionId(), line.parentMaterialNo(), code, raw.getDrawingNo(), net.movePointLeft(3),
        quantity, raw.getUnit(), null, gross, request.netLengthFor(line.netLengthMm()), evidence);
  }

  private void persist(Scope scope, TechnicalDataActor actor, Manufacturing content,
      Assessment assessment, List<String> issues, LocalDateTime now) {
    var draft = draft(scope.product(), actor, now);
    draft.setManufacturingJson(codec.manufacturingJson(content)); draft.setUpdatedBy(actor.userId());
    if (repository.updateDraftVersion(draft, draft.getRowVersion(), now) != 1) throw conflict("制造件草稿已变化，请刷新后保存");
    var module = scope.module();
    module.setCurrentVersionId(draft.getId()); module.setEntryMode("MANUAL");
    module.setModuleStatus(issues.isEmpty() ? "READY" : "EDITING");
    module.setReferenceSourceType(sources.sourceKind(assessment.sourceVersionId()));
    module.setReferenceSourceId(assessment.sourceVersionId().toString()); module.setReferenceFingerprint(assessment.fingerprint());
    module.setReferencedAt(now); module.setLastValidationCode(issues.isEmpty() ? "MANUFACTURING_VERIFIED" : "MANUFACTURING_INCOMPLETE");
    module.setLastValidationMessage(issues.isEmpty() ? "制造件原材料关系已核实，资料按单件保存" : issues.getFirst());
    if (repository.updateModule(module, module.getRowVersion(), now) != 1) throw conflict("制造件模块已变化");
    scope.product().setCurrentEditVersionId(draft.getId()); scope.product().setProductStatus("EDITING");
    if (repository.updateProductPointers(scope.product(), scope.product().getRowVersion(), now) != 1) throw conflict("产品资料已变化");
    if ("PENDING".equals(scope.task().getTaskStatus())) repository.markTaskInProgress(scope.task().getId(), actor.userId(), now);
    missingPrices.refresh(scope.task(), scope.product(), actor, now);
    // Save and invalidate together. The later BOM/price check deliberately runs after
    // this transaction commits, so an unavailable scrap relationship cannot undo input.
    var changedMaterials = tasks.findProducts(scope.task().getId()).stream()
        .map(QuoteTechProduct::getMaterialNo).filter(Objects::nonNull)
        .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    content.items().stream().map(RawMaterial::rawMaterialNo).forEach(changedMaterials::add);
    content.makePartUsages().forEach(use -> {
      changedMaterials.add(use.originalMaterialNo());
      changedMaterials.add(use.material().rawMaterialNo());
      use.material().evidence().scrapMappings().forEach(row -> changedMaterials.add(row.materialNo()));
    });
    pending.changed(new TechnicalDataPendingState.Change(Set.of("MANUFACTURING", "PRICE"),
        scope.task().getBusinessUnitType(), changedMaterials, Set.of()));

  }

  /** 送 OA 前按当前来源再次核查，不能只信上次保存时的 READY 标志。 */
  public List<String> validateCurrent(QuoteTechProduct product, Manufacturing content) {
    var rawIssues = TechnicalDataManufacturingRules.drawingRawIssues(content);
    if (!rawIssues.isEmpty()) return rawIssues;
    var scrapIssues = missingScrap(content);
    if (!scrapIssues.isEmpty()) return scrapIssues;
    var notices = gapLog.current(product.getId());
    if (!notices.isEmpty()) {
      var owner = repository.findTask(product.getTaskId()).orElseThrow();
      var ctx = contexts.load(product.getOaFormItemId(), owner.getBusinessUnitType(), owner.getApplicableOrgCode(), product.getAccountingMonth());
      var open = currentGaps(notices, sources.inspect(ctx), ctx).stream()
          .filter(ScrapMappingGap::missing).map(gap -> gap.materialNo() + " 缺少回收废料映射").toList();
      if (!open.isEmpty()) return open;
    }
    var saved = product.getCurrentEditVersionId() == null ? null : repository.findVersion(product.getCurrentEditVersionId()).orElse(null);
    if (saved != null && codec.sameSourceEvidence(content, codec.manufacturing(saved))
        && reuse.unchanged(product, saved, "MANUFACTURING")) return TechnicalDataManufacturingRules.validate(content, product);
    var task = repository.findTask(product.getTaskId()).orElseThrow(() -> invalid("制造件任务不存在"));
    var context = contexts.load(product.getOaFormItemId(), task.getBusinessUnitType(),
        task.getApplicableOrgCode(), product.getAccountingMonth());
    var issues = new ArrayList<>(validate(product, content, sources.inspect(context)));
    if (context.compositionFingerprint() == null) issues.add("制造件原材料尚未通过本产品 BOM 组树检查，请保存并重新检查后提交");
    if (issues.isEmpty()) {
      for (var row : content.pricingMaterials()) {
        try {
          if (row.evidence().manualRaw() && rawCandidates(context, row.rawMaterialNo()).isEmpty()) continue;
          var raw = material(context, row.rawMaterialNo());
          TechnicalDataManufacturingUnits.purchasingQuantity(row.grossWeightKg(), raw.getUnit(), row.evidence().processType());
          if (!Objects.equals(raw.getUnit(), row.unit())) issues.add("原材料采购单位已变化，请重新核实后提交");
        } catch (IllegalArgumentException | TechnicalDataTaskException exception) {
          issues.add(exception.getMessage());
        }
      }
    }
    return List.copyOf(issues);
  }

  private List<String> missingScrap(Manufacturing content) {
    if (content == null || content.items() == null) return List.of();
    return content.pricingMaterials().stream().filter(row -> row != null && row.evidence() != null
        && row.evidence().processType() != null
        && !Set.of("MATCHED", "NO_SCRAP_CONFIRMED").contains(Objects.toString(row.evidence().scrapStatus(), "")))
        .map(row -> row.evidence().parentName() + "：请补充或确认废料").toList();
  }

  private List<String> validate(QuoteTechProduct product, Manufacturing content, Assessment source) {
    var issues = new ArrayList<>(TechnicalDataManufacturingRules.validate(content, product));
    if (!issues.isEmpty()) return issues;
    if (!Objects.equals(source.fingerprint(), content.evidence().sourceFingerprint())
        && !sources.matchesFingerprint(source, content.evidence().sourceFingerprint())) {
      issues.add("图库料号或下级 BOM 已变化，请重新核实制造件资料");
    }
    if (source.nodes().stream().anyMatch(n -> n.state() == State.SUPPLY_NEEDED)) issues.add("请确认剩余图号的供货方式");
    if (source.unavailableReason() != null || source.nodes().stream().anyMatch(n -> n.state() == State.WAIT_FINANCE || n.state() == State.ERROR))
      issues.add("仍有节点待财务确认或下级查询未成功，不能提交不完整的制造件资料");
    Set<String> required = source.nodes().stream().filter(row -> row.state() == State.MISSING_RAW)
        .map(row -> row.sourceNodeId().toString()).collect(java.util.stream.Collectors.toSet());
    Set<String> provided = content.items().stream().map(RawMaterial::parentSourceNodeId).collect(java.util.stream.Collectors.toSet());
    issues.addAll(missingScrap(content));
    if (!required.equals(provided)) issues.add("请按当前缺口补齐原材料，已有下级关系的节点无需补录");
    return List.copyOf(issues);
  }

  private MaterialMasterRaw material(ElectronicDrawingWorkContext context, String code) {
    if (code == null || code.isBlank()) throw invalid("请填写采购原材料料号");
    var rows = materials.selectByLatestBatchAndCodes(Set.of(code.trim()), null, context.materialOrgCode());
    if (rows.size() != 1) throw invalid("当前物料组织未找到唯一原材料料号，请核实料品档案");
    var material = rows.getFirst();
    if (Nature.parse(material.getShapeAttr()) != Nature.PURCHASE) throw invalid("原材料必须选择采购件料号");

    return material;
  }

  private static String itemNo(String value) {
    String code = Objects.toString(value, "").trim();
    if (DrawingPartIdentity.value(code) == null || code.length() > 128 || code.chars().anyMatch(Character::isISOControl))
      throw invalid("请填写有效型号或料号（最多 128 字符）");
    return code;
  }

  private List<MaterialMasterRaw> exact(ElectronicDrawingWorkContext context, String code) {
    var byCode = materials.selectByLatestBatchAndCodes(Set.of(code), null, context.materialOrgCode());
    return byCode.isEmpty() ? materials.selectDrawingProductCandidates(null, code, null, context.materialOrgCode()) : byCode;
  }

  private static String materialIdentifier(String archived, String entered) {
    if (archived != null && !archived.isBlank()) return archived;
    return entered == null || entered.isBlank() ? null : itemNo(entered);
  }

  private List<MaterialMasterRaw> rawCandidates(ElectronicDrawingWorkContext context, String keyword) {
    String org = context.materialOrgCode();
    var codes = materials.selectByLatestBatchAndCodes(Set.of(keyword), null, org);
    if (!codes.isEmpty()) return codes;
    var matches = new java.util.LinkedHashMap<Long, MaterialMasterRaw>();
    materials.selectDrawingProductCandidates(null, keyword, null, org).forEach(row -> matches.put(row.getId(), row));
    materials.selectByDrawingNumbers(Set.of(keyword.toUpperCase(java.util.Locale.ROOT)), org)
        .forEach(row -> matches.putIfAbsent(row.getId(), row));
    return List.copyOf(matches.values());
  }

  public record DrawingPartOption(String materialNo, String name, String model, String specification,
      String material, String drawingNo, String unit, String shapeAttr) {}

  public List<DrawingPartOption> partSuggestions(Long productId, String keyword, TechnicalDataActor actor) {
    var context = context(scope(productId, actor, null));
    String term = DrawingPartIdentity.value(keyword);
    if (term == null) return List.of();
    if (term.length() > 512) throw invalid("查询内容请控制在 512 字符以内");
    return materials.selectDrawingPartSuggestions(term, context.materialOrgCode()).stream()
        .map(m -> new DrawingPartOption(m.getMaterialCode(), m.getMaterialName(), m.getMaterialModel(),
            m.getMaterialSpec(), m.getGlobalSeg4Material(), m.getDrawingNo(), m.getUnit(), m.getShapeAttr()))
        .toList();
  }

  public record DrawingMaterialOption(String materialNo, String name, String drawingNo, String specification, String unit,
      String model, String shapeAttr, String scrapStatus, List<ManufacturingScrap> scrapMappings,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean manualRaw) {}

  public List<DrawingMaterialOption> options(Long productId, String keyword, boolean raw, TechnicalDataActor actor) {
    return options(productId, keyword, raw, false, actor);
  }

  public List<DrawingMaterialOption> options(Long productId, String keyword, boolean raw, boolean includeManual,
      TechnicalDataActor actor) {
    var context = context(scope(productId, actor, null));
    String code = itemNo(keyword);
    var matches = raw ? rawCandidates(context, code) : exact(context, code);
    if (raw && includeManual && matches.isEmpty()) {
      var mappings = scrapMappings(code, context);
      return List.of(new DrawingMaterialOption(code, null, null, null, null, null, null,
          scrapStatus(code, context, mappings), mappings, true));
    }
    return matches.stream().map(m -> {
      var mappings = raw ? scrapMappings(m.getMaterialCode(), context) : List.<ManufacturingScrap>of();
      return new DrawingMaterialOption(m.getMaterialCode(), m.getMaterialName(), m.getDrawingNo(), m.getMaterialSpec(), m.getUnit(),
          m.getMaterialModel(), m.getShapeAttr(), raw ? scrapStatus(m.getMaterialCode(), context, mappings) : null, mappings, false);
    }).toList();
  }

  public List<TechnicalScrapCatalog.Option> recoveryOptions(Long productId, String keyword, TechnicalDataActor actor) {
    var context = context(scope(productId, actor, null));
    return catalog.search(context.businessUnitType(), context.accountingMonth(), context.materialOrgCode(), keyword);
  }

  private List<ManufacturingScrap> scrapMappings(String code, ElectronicDrawingWorkContext context) {
    return scraps.listMappings(code, context.businessUnitType(), context.accountingMonth()).stream()
        .map(ManufacturingScrap::fromMapping).toList();
  }

  private record Recovery(String status, List<ManufacturingScrap> mappings, boolean selected) {}

  private Recovery recovery(String code, boolean bySpec, TechnicalDataManufacturingSaveRequest.Item input,
      ElectronicDrawingWorkContext context) {
    var mappings = scrapMappings(code, context);
    String status = scrapStatus(code, context, mappings);
    String choice = input.getScrapMaterialNo();
    String text = input.getScrapText();
    boolean typed = text != null && !text.isBlank();
    boolean chosen = choice != null && !choice.isBlank();
    if ("NO_SCRAP_CONFIRMED".equals(status)) {
      if (typed || chosen) throw invalid("该原材料已确认无废料，请刷新用料信息");
      return new Recovery(status, mappings, false);
    }
    if (Boolean.TRUE.equals(input.getNoScrap())) {
      if (typed || chosen) throw invalid("已选无废料，不能同时填写回收废料");
      return new Recovery("NO_SCRAP_CONFIRMED", List.of(), true);
    }
    if (typed && chosen) throw invalid("请选择或手填一种回收废料");
    if ("MISSING".equals(status)) {
      if (!chosen && !typed) throw invalid(code + " 缺少回收废料，请选择或手工填写");
      if (bySpec && chosen) {
        var candidate = materialScraps.find(context.businessUnitType(), context.accountingMonth(), code).stream()
            .filter(row -> row.materialNo().equals(choice)).findFirst();
        if (candidate.isPresent()) {
          var row = candidate.get();
          return new Recovery("MATCHED", List.of(new ManufacturingScrap(row.materialNo(), row.name(), row.unit())), true);
        }
      }
      var selected = catalog.resolve(context.businessUnitType(), context.accountingMonth(), context.materialOrgCode(), choice, text, false);
      return new Recovery("MATCHED", List.of(selected), true);
    }
    if ("AMBIGUOUS".equals(status)) {
      var selected = mappings.stream().filter(m -> m.materialNo().equals(choice)).toList();
      if (selected.size() != 1) throw invalid("请选择当前用料对应的一项废料");
      return new Recovery("MATCHED", selected, true);
    }
    if ((typed || chosen) && !Objects.equals(typed ? text.strip() : choice, mappings.getFirst().materialNo()))
      throw invalid("回收废料映射已变化，请重新选择");
    return new Recovery(status, mappings, false);
  }

  private String scrapStatus(String code, ElectronicDrawingWorkContext context, List<ManufacturingScrap> mappings) {
    if (!mappings.isEmpty()) return mappings.size() == 1 ? "MATCHED" : "AMBIGUOUS";
    var confirmation = noScrap.findEffective(code, context.accountingMonth(), context.businessUnitType());
    return confirmation != null && "ACTIVE".equals(confirmation.getStatus()) ? "NO_SCRAP_CONFIRMED" : "MISSING";
  }

  private boolean discoveredMissing(Scope scope, TechnicalDataActor actor, Assessment source) {
    if (source == null || scope.module().getCurrentVersionId() != null
        || !actor.canPreviewModule(scope.task(), scope.module())
        || !Integer.valueOf(0).equals(scope.module().getRequiredFlag())
        || !source.hasMissing()) return false;
    if (scope.task().getOaAssignmentVersion() == null || scope.task().getOaAssignmentVersion() == 0) return true;
    var own = recipients.current(scope.task().getId()).stream()
        .filter(row -> row.userId() == actor.userId()).toList();
    return own.size() == 1 && "OPEN".equals(own.getFirst().todoStatus())
        && own.getFirst().latestSubmissionId() == null && own.getFirst().revisionModules() == null;
  }

  private Scope scope(Long productId, TechnicalDataActor actor, Integer expected) {
    var found = repository.findProduct(productId).orElseThrow(() -> invalid("补录产品不存在"));
    var task = (expected == null ? repository.findTask(found.getTaskId()) : repository.lockTask(found.getTaskId())).orElseThrow();
    var product = expected == null ? found : repository.lockProduct(productId).orElseThrow();
    if (expected != null && product.getCurrentEditVersionId() != null) repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
    var modules = expected == null ? tasks.findModules(productId) : repository.lockModules(productId);
    if (actor == null || !actor.canReadTask(task, modules)) throw forbidden("无权读取此补录产品");
    var module = modules.stream().filter(row -> "MANUFACTURING".equals(row.getModuleType())).findFirst().orElseThrow(() -> invalid("产品没有制造件模块"));
    if (expected != null && !Objects.equals(product.getRowVersion(), expected)) throw conflict("资料已被其他会话修改，请刷新后重试");
    return new Scope(task, product, module);
  }

  private QuoteTechDataVersion draft(QuoteTechProduct product, TechnicalDataActor actor, LocalDateTime now) {
    if (product.getCurrentEditVersionId() != null) {
      var draft = repository.lockVersion(product.getCurrentEditVersionId()).orElseThrow();
      if (!Objects.equals(draft.getProductId(), product.getId()) || !"DRAFT".equals(draft.getVersionStatus())) throw conflict("当前资料已提交，不能覆盖");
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

  private ElectronicDrawingWorkContext context(Scope scope) {
    return contexts.load(scope.product().getOaFormItemId(), scope.task().getBusinessUnitType(), scope.task().getApplicableOrgCode(), scope.product().getAccountingMonth());
  }

  public record ScrapGapRequest(Integer expectedVersion, Long sourceVersionId, String sourceFingerprint,
      Long sourceNodeId, String rawMaterialNo, String materialBasis, List<String> rejectedCandidates,
      String action, Long expectedNoticeId) {}
  public record ScrapGapResult(boolean missing, Long noticeId) {}

  public ScrapGapResult reportScrapGap(Long productId, ScrapGapRequest request, TechnicalDataActor actor) {
    if (request == null || request.expectedVersion() == null || request.sourceNodeId() == null)
      throw invalid("请刷新后确认当前图库节点和原材料");
    if (request.action() == null) {
      // Older tabs sent writes automatically after a lookup, selection, or clear.
      // They may continue working, but cannot publish or withdraw a quotation notice.
      scope(productId, actor, null);
      return new ScrapGapResult(false, null);
    }
    if (!Set.of("NOTIFY", "WITHDRAW").contains(request.action())) throw invalid("通知操作无效");
    return transaction.execute(status -> {
      var scope = scope(productId, actor, request.expectedVersion());
      var context = context(scope);
      var assessment = editSource(scope, actor, context).source();
      if (!Integer.valueOf(1).equals(scope.product().getActiveFlag()) || !Integer.valueOf(2).equals(scope.product().getContentSchemaVersion())
          || !(actor.canEditModule(scope.task(), scope.module()) || discoveredMissing(scope, actor, assessment)))
        throw forbidden("当前制造件模块不可编辑");
      sharedModules.requireOwnership(productId, "MANUFACTURING");
      if (!Objects.equals(request.sourceVersionId(), assessment.sourceVersionId())
          || !Objects.equals(request.sourceFingerprint(), assessment.fingerprint())) throw conflict("图库节点已变化，请刷新");
      var node = gapNode(assessment, request.sourceNodeId());
      if (!Set.of("CODE", "SPEC").contains(Objects.toString(request.materialBasis(), ""))) throw invalid("请填写原材料料号");
      String code = itemNo(request.rawMaterialNo());
      var before = gapLog.lockCurrent(productId, node.sourceNodeId());
      Long currentId = before == null ? null : before.id();
      if ("WITHDRAW".equals(request.action())) {
        if (before == null) return new ScrapGapResult(false, null);
        if (!Objects.equals(currentId, request.expectedNoticeId()) || !code.equals(before.notice().materialNo())
            || !request.materialBasis().equals(before.notice().materialBasis())) throw conflict("原通知已变化，请刷新后再撤回");
        gapLog.change(productId, scope.task().getId(), context, node.sourceNodeId(), null, actor);
        return new ScrapGapResult(false, null);
      }

      String issue = TechnicalDataManufacturingRules.rawIdentityIssue(node.name(), node.parentMaterialNo(),
          node.drawingNo(), code, request.materialBasis());
      if (issue != null) throw invalid(issue);
      if (!"MISSING".equals(scrapStatus(code, context, scrapMappings(code, context)))) {
        return new ScrapGapResult(false, currentId);
      }
      var notice = new Notice(code, request.materialBasis(), node.drawingNo(), node.parentMaterialNo(), List.of());
      if (before != null && notice.equals(before.notice())) return new ScrapGapResult(true, currentId);
      if (!Objects.equals(currentId, request.expectedNoticeId())) throw conflict("原通知已变化，请刷新后再通知");
      var sent = gapLog.change(productId, scope.task().getId(), context, node.sourceNodeId(), notice, actor);
      return new ScrapGapResult(true, sent.id());
    });
  }

  public List<ScrapMappingGap> quoteScrapGaps(Long itemId, String accountingMonth, TechnicalDataActor actor) {
    if (actor == null || !actor.canViewSupplementOverview()) throw forbidden("无权查看报价产品");
    String month;
    try { month = java.time.YearMonth.parse(accountingMonth).toString(); }
    catch (RuntimeException ex) { throw invalid("核算月份应为 YYYY-MM"); }
    var context = contexts.loadForCurrentBusinessUnit(itemId, month);
    if (!actor.canAccessForm(context.oaFormId())) throw forbidden("无权查看当前报价");
    var product = repository.findActiveProduct(itemId, month).orElse(null);
    if (product == null) return List.of();
    var task = repository.findTask(product.getTaskId()).orElseThrow();
    if (!actor.canCoordinateTask(task) || !Objects.equals(task.getBusinessUnitType(), context.businessUnitType())
        || !Objects.equals(task.getApplicableOrgCode(), context.applicableOrgCode())) throw forbidden("无权查看该组织的报价缺口");
    var notices = gapLog.current(product.getId());
    if (notices.isEmpty() || context.sourceVersionId() == null) return List.of();
    return currentGaps(notices, sources.inspect(context), context).stream().filter(ScrapMappingGap::missing).toList();
  }

  private List<String> candidateCodes(ElectronicDrawingWorkContext context, String spec) {
    return materialScraps.find(context.businessUnitType(), context.accountingMonth(), spec).stream()
        .map(TechnicalDrawingScrapCandidates.Candidate::materialNo).distinct().sorted().toList();
  }

  private static String trimSpec(String spec) { return spec == null ? "" : spec.trim(); }

  private static TechnicalDataManufacturingSourceQuery.Node gapNode(Assessment source, Long nodeId) {
    return source.nodes().stream().filter(node -> Objects.equals(node.sourceNodeId(), nodeId)
        && (node.state() == State.MISSING_RAW || node.state() == State.SUPPLY_NEEDED)).findFirst()
        .orElseThrow(() -> invalid("当前图库没有需要补用料的这个节点"));
  }

  private List<ScrapMappingGap> currentGaps(Map<Long, Registered> notices, Assessment source, ElectronicDrawingWorkContext context) {
    if (notices.isEmpty()) return List.of();
    var result = new ArrayList<ScrapMappingGap>();
    for (var node : source.nodes()) {
      var registered = notices.get(node.sourceNodeId());
      if (registered == null) continue;
      var notice = registered.notice();
      if (node.state() != State.MISSING_RAW && node.state() != State.SUPPLY_NEEDED
          || !Objects.equals(notice.drawingNo(), node.drawingNo())
          || !Objects.equals(notice.parentMaterialNo(), node.parentMaterialNo())) continue;
      boolean missing;
      if ("SPEC".equals(notice.materialBasis())) {
        if (!notice.materialNo().equals(trimSpec(node.specification()))) continue;
        missing = notice.rejectedCandidates().containsAll(candidateCodes(context, notice.materialNo()));
      } else {
        missing = "MISSING".equals(scrapStatus(notice.materialNo(), context, scrapMappings(notice.materialNo(), context)));
      }
      result.add(new ScrapMappingGap(node.sourceNodeId(), node.drawingNo(), node.name(), notice.materialNo(), notice.materialBasis(), missing, registered.id(), notice.rejectedCandidates()));
    }
    return List.copyOf(result);
  }

  public record MaterialOption(String materialNo, String name, String drawingNo, String specification, String unit) {}
  private static boolean sameNumber(BigDecimal left, BigDecimal right) {
    return left == null ? right == null : right != null && left.compareTo(right) == 0;
  }
  private record Scope(QuoteTechTask task, QuoteTechProduct product, QuoteTechModule module) {}
  private static TechnicalDataTaskException invalid(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message); }
  private static TechnicalDataTaskException forbidden(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, message); }
  private static TechnicalDataTaskException conflict(String message) { return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, message); }
  record Prepared(ElectronicDrawingWorkContext context,Assessment source,Manufacturing content,
      List<String> issues,LocalDateTime checkedAt) {}

  /** The same source/field validation as save, with no revision, composition or draft writes. */
  Prepared previewInput(QuoteTechTask task,QuoteTechProduct product,
      TechnicalDataManufacturingSaveRequest request,TechnicalDataActor actor) {
    if(request==null || !request.getUnknownFields().isEmpty() || request.getItems()==null)
      throw invalid("制造件输入不完整，不能修改来源字段");
    var scope=new Scope(task,product,null);
    var context = context(scope);
    var edit = editSource(scope, actor, context);
    var assessment = edit.source();
    if (!Objects.equals(assessment.sourceVersionId(), request.getSourceVersionId())
        || !Objects.equals(assessment.fingerprint(), request.getSourceFingerprint())) {
      throw conflict("图库料号或下级关系已变化，请刷新后核实；已有原材料资料保留");
    }
    return prepareRows(scope, request, actor, context, assessment, false, edit.saved());
  }

  /** 只复用制造件校验和单位换算。上传、参考从本单的 BOM 取父节点，不写图库版本。 */
  List<RawMaterial> prepareForBom(QuoteTechTask task, QuoteTechProduct product,
      Assessment assessment, List<TechnicalDataManufacturingSaveRequest.Item> items,
      List<RawMaterial> previous, TechnicalDataActor actor) {
    var scope = new Scope(task, product, null);
    var request = new TechnicalDataManufacturingSaveRequest();
    request.setItems(items);
    var prepared = prepareRows(scope, request, actor, context(scope), assessment, true, new Manufacturing(previous, null));
    if (!prepared.issues().isEmpty()) throw invalid(prepared.issues().getFirst());
    return prepared.content().items();
  }

  private Prepared prepareRows(Scope scope, TechnicalDataManufacturingSaveRequest request, TechnicalDataActor actor,
      ElectronicDrawingWorkContext context, Assessment assessment, boolean completeBom, Manufacturing previous) {
    var references = request.getItems().stream().anyMatch(row -> row != null && row.getReuseReference() != null)
        ? componentReuse.find(scope.task(), scope.product(), assessment, previous, actor) : List.<TechnicalDataManufacturingResponse.ReusedItem>of();
    Long assessedSourceId = assessment.sourceVersionId();
    var now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE).truncatedTo(ChronoUnit.SECONDS);
    var previousRows = new java.util.HashMap<String, RawMaterial>();
    // 重新验证已保存的完整 BOM 时按原证据重建，不能因别的报价采用了新单重改写原稿。
    Map<String, NetWeightChange> adopted = actor == null ? Map.of()
        : netWeights.findAll(scope.task().getBusinessUnitType(), scope.task().getApplicableOrgCode(),
            assessment.nodes().stream().filter(n -> n.state() == State.MISSING_RAW)
                .map(TechnicalDataManufacturingSourceQuery.Node::parentMaterialNo).toList());
    if (previous != null) for (var row : previous.items()) {
      if (completeBom || Objects.equals(row.sourceVersionId(), assessedSourceId))
        previousRows.put(row.parentSourceNodeId(), row);
    }
    var lines = new ArrayList<RawMaterial>();
    for (var input : request.getItems()) {
      if (input == null || !input.getUnknownFields().isEmpty()) throw invalid("原材料输入不能修改图库净重等来源字段");
      var parent = assessment.nodes().stream().filter(row -> Objects.equals(row.sourceNodeId(), input.getParentSourceNodeId()))
          .findFirst().orElseThrow(() -> invalid("原材料必须绑定本次图库的制造件节点"));
      if (parent.state() != State.MISSING_RAW) throw invalid("该节点已有下级关系、待财务确认或查询异常，不能补原材料");
      var prior = previousRows.get(parent.sourceNodeId().toString());
      if (prior != null && !Objects.equals(prior.parentMaterialNo(), parent.parentMaterialNo())) prior = null;
      String sourceReference = null;
      String processType = input.getProcessType();
      String basis = input.getMaterialBasis();
      if (basis != null && !Set.of("SPEC", "CODE").contains(basis)) throw invalid("用料依据无效");
      String drawingNo = input.getRawMaterialDrawingNo();
      String model = input.getRawMaterialModel();
      if (input.getReuseReference() != null) {
        var reference = references.stream().filter(row -> Objects.equals(row.parentSourceNodeId(), parent.sourceNodeId())
            && Objects.equals(row.sourceReference(), input.getReuseReference())).findFirst()
            .orElseThrow(() -> conflict("引用的制造件资料已变化，请刷新后重新保存"));
        if (!Objects.equals(input.getRawMaterialNo(), reference.rawMaterialNo())
            || !sameNumber(input.getGrossWeightKg(), reference.grossWeightKg())
            || !sameNumber(input.getNetLengthMm(), reference.netLengthMm())) {
          throw invalid("引用的原料、毛重和净长应与已保存的制造件资料一致");
        }
        if (processType != null && !Objects.equals(processType, reference.evidence().processType()))
          throw invalid("引用资料的加工方式已变化");
        if (drawingNo != null && !Objects.equals(drawingNo, reference.rawMaterialDrawingNo())
            || model != null && !Objects.equals(model, reference.evidence().rawMaterialModel()))
          throw invalid("引用资料的原材料图号或型号已变化");
        drawingNo = reference.rawMaterialDrawingNo();
        model = reference.evidence().rawMaterialModel();
        processType = reference.evidence().processType();
        if (basis != null && !basis.equals(Objects.toString(reference.evidence().materialBasis(), "CODE")))
          throw invalid("引用用料依据已变化");
        basis = reference.evidence().materialBasis();
        sourceReference = reference.sourceReference();
      } else if (!completeBom && prior != null && Objects.equals(prior.rawMaterialNo(), input.getRawMaterialNo())) {
        // Older open forms omit both identifiers. An explicit empty string clears a technical entry.
        String priorModel = prior.evidence() == null ? null : prior.evidence().rawMaterialModel();
        if (basis == null && prior.evidence() != null) basis = prior.evidence().materialBasis();
        if (drawingNo == null) drawingNo = prior.rawMaterialDrawingNo();
        if (model == null) model = priorModel;
        if (Objects.equals(drawingNo, prior.rawMaterialDrawingNo()) && Objects.equals(model, priorModel)
            && sameNumber(prior.grossWeightKg(), input.getGrossWeightKg()) && sameNumber(prior.netLengthMm(), input.getNetLengthMm()))
          sourceReference = prior.sourceReference();
      }
      String code = itemNo(input.getRawMaterialNo());
      boolean bySpec = "SPEC".equals(basis);
      String issue = TechnicalDataManufacturingRules.rawIdentityIssue(parent.name(), parent.parentMaterialNo(),
          parent.drawingNo(), code, completeBom ? null : basis);
      if (issue != null) throw invalid(issue);
      if (bySpec && !code.equals(trimSpec(parent.specification()))) throw invalid("请使用本节点的完整 BOM 材料");
      if (bySpec && !materials.selectByLatestBatchAndCodes(Set.of(code), null, context.materialOrgCode()).isEmpty())
        throw invalid("该输入为档案料号，请按料号查回收废料映射");
      var matches = bySpec ? List.<MaterialMasterRaw>of() : rawCandidates(context, code);
      if (matches.size() > 1) throw invalid("原材料图号或型号对应多个料号，请选择具体料号");
      boolean manualRaw = matches.isEmpty();
      if (manualRaw && !completeBom && code.equalsIgnoreCase(trimSpec(parent.specification())))
        throw invalid(parent.name() + "（" + parent.parentMaterialNo() + "）请填写实际原材料料号并确认回收废料");
      if (manualRaw && (input.getRawUnit() == null || code.length() > 64))
        throw invalid("未匹配到原材料，请填写本次核算料号（最多 64 字符）和采购单位");
      var raw = manualRaw ? new MaterialMasterRaw() : matches.getFirst();
      if (manualRaw) {
        raw.setMaterialCode(code); raw.setMaterialName(code); raw.setUnit(input.getRawUnit()); raw.setShapeAttr("采购件");
      }
      if (Nature.parse(raw.getShapeAttr()) != Nature.PURCHASE)
        throw invalid(parent.name() + "（" + parent.parentMaterialNo() + "）的原材料必须为采购件，请核实原材料料号 " + code);
      drawingNo = materialIdentifier(raw.getDrawingNo(), drawingNo);
      model = materialIdentifier(raw.getMaterialModel(), model);
      var recovery = recovery(raw.getMaterialCode(), bySpec, input, context);
      boolean manualNet = parent.sourceNetWeight() == null;
      BigDecimal sourceG = manualNet ? null
          : TechnicalDataManufacturingUnits.sourceWeightG(parent.sourceNetWeight(), parent.sourceNetWeightUnit());
      var previousChange = prior == null || prior.evidence() == null ? null : prior.evidence().netWeightChange();
      var effective = TechnicalDataManufacturingRules.effectiveChange(previousChange, adopted.get(parent.parentMaterialNo()));
      var change = actor == null ? previousChange
          : TechnicalDataManufacturingRules.change(sourceG, input.getNetWeightG(), effective, actor, now);
      boolean editedWeight = change != null && change != effective;
      if (input.getReuseReference() != null && editedWeight) throw invalid("引用资料的单件净重不能单独修改");
      BigDecimal netG = change != null ? change.afterG() : manualNet ? input.getNetWeightG() : sourceG;
      if (netG == null || netG.signum() <= 0) throw invalid("单件净重必须大于 0 g");
      if (editedWeight) sourceReference = null;
      var evidence = new ManufacturingNodeEvidence(parent.name(), parent.drawingNo(), parent.quantityPerParent(),
          manualNet ? netG : parent.sourceNetWeight(), manualNet ? "g" : parent.sourceNetWeightUnit(),
          raw.getMaterialName(), raw.getMaterialSpec(), recovery.status(), recovery.mappings(), manualRaw, manualNet,
          recovery.selected(), processType, model,
          drawingNo != null && !Objects.equals(drawingNo, raw.getDrawingNo()),
          model != null && !Objects.equals(model, raw.getMaterialModel()), bySpec ? "SPEC" : null, change);
      lines.add(new RawMaterial("RAW:" + parent.sourceNodeId(), parent.sourceNodeId().toString(), assessment.sourceVersionId(),
          parent.parentMaterialNo(), raw.getMaterialCode(), drawingNo, netG.movePointLeft(3),
          TechnicalDataManufacturingUnits.purchasingQuantity(input.getGrossWeightKg(), raw.getUnit(), processType), raw.getUnit(), sourceReference,
          input.getGrossWeightKg(), input.getNetLengthMm(), evidence));
    }
    var content = new Manufacturing(TechnicalDataManufacturingRules.samePartWeights(lines), new ManufacturingEvidence(scope.product().getOaFormItemId(),
        scope.product().getAccountingMonth(), assessment.sourceVersionId(), assessment.fingerprint(), now), supplies(assessment, previous, Map.of(), null),
        TechnicalMakePartDetails.revisedUsages(previous, assessment.sourceVersionId(), assessment.sourceVersionId(), Map.of()));
    var invalid = TechnicalDataManufacturingRules.validate(content, scope.product());
    if (!invalid.isEmpty()) throw invalid(invalid.getFirst());
    var issues = validate(scope.product(), content, assessment);
    return new Prepared(context,assessment,content,List.copyOf(issues),now);
  }

}
