package com.sanhua.marketingcost.service.electronicdrawing;

import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.COMMAND_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.MATERIAL_NOT_FOUND;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.SOURCE_NODE_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.SOURCE_VERSION_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.TASK_NOT_FOUND;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException.TASK_VERSION_CONFLICT;

import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionRequest;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionResponse;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionResponse.PricingUsage;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialSearchResponse;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 在产品任务冻结的物料组织内解析电子图库料号。
 *
 * <p>自动匹配只认档案图号的严格唯一值；财务报价员的搜索结果只在主动输入后返回。
 */
@Service
public class ElectronicDrawingMaterialResolutionService {
  private static final String VERSION_DRAFT = "DRAFT";
  private static final int DEFAULT_SEARCH_LIMIT = 30;
  private static final int MAX_SEARCH_LIMIT = 100;

  private final ElectronicDrawingWorkflowContextPort contextPort;
  private final QuoteBomSupplementVersionMapper versionMapper;
  private final ElectronicDrawingSourceNodeRepository sourceNodeRepository;
  private final ElectronicDrawingMaterialMatcher matcher;
  @org.springframework.beans.factory.annotation.Autowired
  private ElectronicDrawingHybridBomService hybridBom;
  private final MaterialMasterRawMapper materialMapper;
  private final ElectronicDrawingActorProvider actorProvider;
  private final ElectronicDrawingBomScope scope;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper details;
  @org.springframework.beans.factory.annotation.Autowired
  private ElectronicDrawingSupplyAcceptance supplyAcceptance;

  public ElectronicDrawingMaterialResolutionService(
      ElectronicDrawingWorkflowContextPort contextPort,
      QuoteBomSupplementVersionMapper versionMapper,
      ElectronicDrawingSourceNodeRepository sourceNodeRepository,
      ElectronicDrawingMaterialMatcher matcher,
      MaterialMasterRawMapper materialMapper,
      ElectronicDrawingActorProvider actorProvider,
      ElectronicDrawingBomScope scope) {
    this.contextPort = contextPort;
    this.versionMapper = versionMapper;
    this.sourceNodeRepository = sourceNodeRepository;
    this.matcher = matcher;
    this.materialMapper = materialMapper;
    this.actorProvider = actorProvider;
    this.scope = scope;
  }

  /** 后台编排器在电子图库源版本入库后调用；不借用当前登录人的身份。 */
  @Transactional
  public ElectronicDrawingMaterialResolutionResponse autoMatch(
      Long workflowId, String businessUnitType, String applicableOrgCode, String accountingMonth) {
    ElectronicDrawingWorkContext context =
        contextPort.load(workflowId, businessUnitType, applicableOrgCode, accountingMonth);
    Target target = target(context, true);
    List<ElectronicDrawingSourceNode> pending =
        sourceNodeRepository.findPendingByVersionId(target.version().getId()).stream()
            .filter(row -> ElectronicDrawingRecipe.models(row).isEmpty()).toList();
    if (pending.isEmpty()) return response(context, target.version(), target.nodes());

    Map<String, ElectronicDrawingSourceNode> nodeBySequence =
        pending.stream()
            .collect(
                Collectors.toMap(
                    ElectronicDrawingSourceNode::getSourceSequence,
                    Function.identity(),
                    (first, ignored) -> first,
                    LinkedHashMap::new));
    List<ElectronicDrawingMaterialMatcher.Input> matchInputs =
        pending.stream().map(ElectronicDrawingMaterialResolutionService::matchInput).toList();
    List<ElectronicDrawingMaterialMatcher.Match> matches =
        matcher.match(context.materialOrgCode(), matchInputs);
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    boolean changed = false;
    for (ElectronicDrawingMaterialMatcher.Match match : matches) {
      ElectronicDrawingSourceNode node = nodeBySequence.get(match.sourceSequence());
      if (node == null) throw error(SOURCE_NODE_INVALID, "自动匹配结果未对应电子图库源节点");
      if (saveAutomaticMatch(node, match, now)) changed = true;
    }
    if (changed) touch(context, target.version().getId(), 0L, "SYSTEM", now);
    ElectronicDrawingWorkContext refreshed = changed ? reload(context) : context;
    return response(
        refreshed,
        target.version(),
        sourceNodeRepository.findByVersionId(target.version().getId()));
  }

  @Transactional(readOnly = true)
  public ElectronicDrawingMaterialResolutionResponse state(
      Long workflowId, String accountingMonth) {
    ElectronicDrawingWorkContext context = userContext(workflowId, accountingMonth);
    Target target = target(context, false);
    var nodes = target.nodes();
    if (!context.published() && VERSION_DRAFT.equals(target.version().getVersionStatus())) {
      nodes = ElectronicDrawingMaterialMatcher.project(
          nodes, matcher.changedAutomaticMatches(context.materialOrgCode(), nodes));
    }
    return response(context, target.version(), nodes);
  }

  /** Apply the same choices as the workbench preview when the user can start costing. */
  @Transactional
  public boolean applyCurrentRulesForCosting(ElectronicDrawingWorkContext context) {
    Target target = target(context, false);
    if (context.published() || !VERSION_DRAFT.equals(target.version().getVersionStatus())) return false;
    var replacements = matcher.changedAutomaticMatches(context.materialOrgCode(), target.nodes());
    if (replacements.isEmpty()) {
      if (target.version().getCompositionFingerprint() == null
          || !hybridBom.u9ReplacesDrawingChildren(context, target.nodes())) return false;
      // 料号未变，仅下级来源变化。新树校验通过后再原子替换旧草稿。
      hybridBom.compose(context.workflowId(), context.businessUnitType(), context.applicableOrgCode(), context.accountingMonth());
      return true;
    }
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    for (var node : target.nodes()) {
      var match = replacements.get(node.getId());
      if (match != null) saveAutomaticMatch(node, match, now);
    }
    if (target.version().getCompositionFingerprint() != null) {
      hybridBom.invalidateDraftComposition(context);
    } else {
      touch(context, target.version().getId(), 0L, "SYSTEM", now);
    }
    return true;
  }

  /** 首次匹配和重新核算均以读取时的状态更新，避免覆盖其间的人工选择。 */
  private boolean saveAutomaticMatch(ElectronicDrawingSourceNode node,
      ElectronicDrawingMaterialMatcher.Match match, LocalDateTime now) {
    String code = switch (match.status()) {
      case AUTO_MATCHED -> required(match.selectedMaterialCode(), "自动匹配料号");
      case AMBIGUOUS, UNMATCHED -> null;
      default -> throw error(SOURCE_NODE_INVALID, "自动匹配产生了不允许的状态");
    };
    String status = match.status().name();
    if (sameResolution(node, status, code)) return false;
    if (!sourceNodeRepository.updateResolution(node.getId(), node.getMatchStatus(), status, code,
        code == null ? null : "SYSTEM", code == null ? null : now)) throw conflict();
    return true;
  }

  @Transactional(readOnly = true)
  public ElectronicDrawingMaterialSearchResponse search(
      Long workflowId,
      Long expectedSourceVersionId,
      String searchType,
      String keyword,
      Integer limit,
      String accountingMonth) {
    ElectronicDrawingWorkContext context = userContext(workflowId, accountingMonth);
    Target target = target(context, true);
    if (!Objects.equals(target.version().getId(), expectedSourceVersionId)) {
      throw error(SOURCE_VERSION_INVALID, "电子图库源版本已变化，请刷新页面后重新搜索");
    }
    SearchType type = SearchType.parse(searchType);
    String query = text(keyword);
    int safeLimit =
        limit == null ? DEFAULT_SEARCH_LIMIT : Math.max(1, Math.min(limit, MAX_SEARCH_LIMIT));
    List<ElectronicDrawingMaterialSearchResponse.Option> options =
        query == null
            ? List.of()
            : materialMapper
                .selectElectronicDrawingOptions(
                    type.name(), query, null, context.materialOrgCode(), safeLimit)
                .stream()
                .map(ElectronicDrawingMaterialResolutionService::searchOption)
                .toList();
    return new ElectronicDrawingMaterialSearchResponse(
        context.workflowId(), target.version().getId(), type.name(), query, options);
  }

  @Transactional
  public ElectronicDrawingMaterialResolutionResponse apply(
      Long workflowId, ElectronicDrawingMaterialResolutionRequest request, String accountingMonth) {
    ElectronicDrawingWorkContext context = userContext(workflowId, accountingMonth);
    ValidRequest valid = validate(request);
    if (!Objects.equals(context.revision(), valid.expectedTaskVersion())) throw conflict();
    Target target = target(context, true);
    if (!Objects.equals(target.version().getId(), valid.expectedSourceVersionId())) {
      throw error(SOURCE_VERSION_INVALID, "电子图库源版本已变化，请刷新页面后重新选择");
    }

    // 全部料号已确认后允许重试下级 BOM 检查，不重写已保存的选择和确认人。
    if (valid.selections().isEmpty()) {
      if (!response(context, target.version(), target.nodes()).complete()) {
        throw error(COMMAND_INVALID, "仍有待确认物料，请至少选择一个 U9 料号");
      }
      return response(context, target.version(), target.nodes());
    }

    Map<Long, ElectronicDrawingSourceNode> nodes =
        target.nodes().stream()
            .collect(Collectors.toMap(ElectronicDrawingSourceNode::getId, Function.identity()));
    Set<Long> selectedNodeIds = new LinkedHashSet<>();
    Set<String> requestedCodes = new LinkedHashSet<>();
    for (ValidSelection selection : valid.selections()) {
      if (!selectedNodeIds.add(selection.sourceNodeId())) {
        throw error(COMMAND_INVALID, "同一个电子图库物料不能在一次保存中重复选择");
      }
      ElectronicDrawingSourceNode node = nodes.get(selection.sourceNodeId());
      if (node == null) {
        throw error(SOURCE_NODE_INVALID, "待确认物料已变化，请刷新页面后重新选择");
      }
      if (ElectronicDrawingRecipe.protectedRow(node, target.nodes()))
        throw error(COMMAND_INVALID, "请在配方用量中分别确认两种材料");
      requestedCodes.add(selection.normalizedMaterialCode());
    }

    List<MaterialMasterRaw> materialRows =
        materialMapper.selectByLatestBatchAndCodes(
            valid.selections().stream().map(ValidSelection::materialCode).toList(),
            null,
            context.materialOrgCode());
    Map<String, List<MaterialMasterRaw>> materialGroups =
        materialRows.stream()
            .filter(row -> text(row.getMaterialCode()) != null)
            .collect(
                Collectors.groupingBy(
                    row -> normalize(row.getMaterialCode()),
                    LinkedHashMap::new,
                    Collectors.toList()));
    if (!materialGroups.keySet().equals(requestedCodes)
        || materialGroups.values().stream().anyMatch(rows -> rows.size() != 1)) {
      throw error(MATERIAL_NOT_FOUND, "所选 U9 料号不是当前物料组织中的唯一正常料品，请重新搜索");
    }

    ElectronicDrawingActor actor = actorProvider.current();
    String resolvedBy = resolvedBy(actor);
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    for (ValidSelection selection : valid.selections()) {
      ElectronicDrawingSourceNode node = nodes.get(selection.sourceNodeId());
      String actualCode =
          materialGroups
              .get(selection.normalizedMaterialCode())
              .getFirst()
              .getMaterialCode()
              .trim();
      if (!sourceNodeRepository.updateResolution(
          node.getId(),
          node.getMatchStatus(),
          ElectronicDrawingSourceNode.MATCH_MANUAL,
          actualCode,
          resolvedBy,
          now)) {
        throw conflict();
      }
    }
    if (target.version().getCompositionFingerprint() != null) {
      if (versionMapper.updateElectronicDrawingCompositionFingerprint(
              target.version().getId(),
              target.version().getCompositionFingerprint(),
              null,
              context.materialOrgCode(),
              now)
          != 1) throw conflict();
      target.version().setCompositionFingerprint(null);
    }
    touch(context, target.version().getId(), actor.userId(), actor.userName(), now);
    ElectronicDrawingWorkContext refreshed = reload(context);
    return response(
        refreshed,
        target.version(),
        sourceNodeRepository.findByVersionId(target.version().getId()));
  }

  private ElectronicDrawingWorkContext userContext(Long workflowId, String accountingMonth) {
    actorProvider.current();
    try {
      return contextPort.loadForCurrentBusinessUnit(workflowId, accountingMonth);
    } catch (IllegalArgumentException exception) {
      throw error(TASK_NOT_FOUND, "电子图库对应的报价产品不存在");
    }
  }

  private Target target(ElectronicDrawingWorkContext context, boolean requireDraft) {
    if (context == null
        || context.workflowId() == null
        || !context.active()
        || !context.bomRequired()
        || context.preparationId() == null
        || context.sourceVersionId() == null
        || context.revision() == null
        || text(context.materialOrgCode()) == null) {
      throw error(SOURCE_VERSION_INVALID, "当前报价产品没有可用的电子图库源版本");
    }
    QuoteBomSupplementVersion version = versionMapper.selectById(context.sourceVersionId());
    boolean valid =
        version != null
            && Objects.equals(version.getId(), context.sourceVersionId())
            && Objects.equals(version.getPreparationId(), context.preparationId())
            && same(version.getTaskNo(), context.taskNo())
            && same(version.getQuoteProductCode(), context.quoteProductCode())
            && same(version.getPeriodMonth(), context.accountingMonth())
            && same(version.getMaterialOrgCode(), context.materialOrgCode())
            && ElectronicDrawingSourceKind.isDrawing(version.getBomSource())
            && Objects.equals(version.getActiveFlag(), 1)
            && (!requireDraft || VERSION_DRAFT.equals(version.getVersionStatus()));
    if (!valid) throw error(SOURCE_VERSION_INVALID, "当前电子图库源版本与产品任务不一致或不可编辑");
    List<ElectronicDrawingSourceNode> nodes = sourceNodeRepository.findByVersionId(version.getId());
    if (nodes.isEmpty()) throw error(SOURCE_VERSION_INVALID, "当前电子图库源版本没有明细节点");
    return new Target(version, nodes);
  }

  private void touch(
      ElectronicDrawingWorkContext context,
      Long sourceVersionId,
      Long updatedBy,
      String updatedByName,
      LocalDateTime updatedAt) {
    try {
      contextPort.touch(
          context, sourceVersionId, updatedBy, required(updatedByName, "操作人名称"), updatedAt);
    } catch (ElectronicDrawingWorkflowRetryException exception) {
      throw conflict();
    }
  }

  private ElectronicDrawingWorkContext reload(ElectronicDrawingWorkContext context) {
    return contextPort.load(
        context.workflowId(),
        context.businessUnitType(),
        context.applicableOrgCode(),
        context.accountingMonth());
  }

  private ElectronicDrawingMaterialResolutionResponse response(
      ElectronicDrawingWorkContext context,
      QuoteBomSupplementVersion version,
      List<ElectronicDrawingSourceNode> nodes) {
    var adopted = ElectronicDrawingAdoptedBom.read(details, context, version);
    var plan = adopted != null ? adopted.displayPlan(context, nodes) : scope.inspect(
            context,
            nodes,
            version.getEffectiveFrom() == null
                ? java.time.YearMonth.parse(context.accountingMonth()).atDay(1)
                : version.getEffectiveFrom());
    Set<String> resolvedCodes =
        nodes.stream()
            .map(ElectronicDrawingSourceNode::getResolvedMaterialCode)
            .map(ElectronicDrawingMaterialResolutionService::text)
            .filter(Objects::nonNull)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    Map<String, MaterialMasterRaw> materials =
        resolvedCodes.isEmpty()
            ? Map.of()
            : materialMapper
                .selectByLatestBatchAndCodes(resolvedCodes, null, context.materialOrgCode())
                .stream()
                .filter(row -> text(row.getMaterialCode()) != null)
                .collect(
                    Collectors.toMap(
                        row -> normalize(row.getMaterialCode()),
                        Function.identity(),
                        (first, ignored) -> first,
                        LinkedHashMap::new));
    String supplyStatus = nodes.stream().anyMatch(n -> n.supplyMode() != null)
        ? supplyAcceptance.status(context.oaFormItemId(), context.accountingMonth(), version.getId()) : null;
    boolean showTechnical = "ACCEPTED".equals(supplyStatus)
        || supplyStatus == null && context.published() && "APPROVED".equals(version.getVersionStatus());
    var technical = showTechnical ? publishedChildren(version, adopted) : Map.<Long,List<ElectronicDrawingMaterialResolutionResponse.U9Child>>of();
    Map<Long, PricingUsage> usageByNode = new LinkedHashMap<>();
    if (adopted != null) adopted.anchors().forEach((id, row) ->
        usageByNode.put(id, new PricingUsage(row.getQtyPerParent(), row.getUnit(), null)));
    for (var node : plan.nodes()) {
      var direct = plan.purchaseUsage().get(node.sourceNodeId());
      if (direct != null) {
        usageByNode.put(node.sourceNodeId(), new PricingUsage(direct.actual(), direct.unit(), null));
        continue;
      }
      String unit = node.material().unit();
      try {
        var quantity = ElectronicDrawingHybridBomAssembler.electronicQuantity(node);
        usageByNode.put(node.sourceNodeId(), new PricingUsage(quantity, unit, null));
      } catch (ElectronicDrawingHybridBomException missing) {
        usageByNode.put(node.sourceNodeId(), new PricingUsage(null, unit, missing.getMessage()));
      }
    }
    boolean editable = VERSION_DRAFT.equals(version.getVersionStatus()) && !context.published();
    var recipeIds = plan.branches().values().stream()
        .filter(branch -> branch.state() == ElectronicDrawingBomScope.State.RECIPE_NEEDED)
        .map(branch -> branch.source().getId()).collect(Collectors.toSet());
    var recipes = ElectronicDrawingRecipe.groups(nodes, recipeIds,
        models -> editable ? materialMapper.selectDrawingRecipeCandidates(models, context.materialOrgCode()) : List.of());
    int auto = 0;
    int manual = 0;
    int unmatched = 0;
    int ambiguous = 0;
    List<ElectronicDrawingMaterialResolutionResponse.Item> items = new ArrayList<>();
    for (ElectronicDrawingSourceNode node : nodes) {
      switch (node.getMatchStatus()) {
        case ElectronicDrawingSourceNode.MATCH_AUTO -> auto++;
        case ElectronicDrawingSourceNode.MATCH_MANUAL -> manual++;
        case ElectronicDrawingSourceNode.MATCH_AMBIGUOUS -> {
          if (plan.pendingIds().contains(node.getId())) ambiguous++;
        }
        default -> {
          if (plan.pendingIds().contains(node.getId())) unmatched++;
        }
      }
      String materialCode = normalize(node.getResolvedMaterialCode());
      MaterialMasterRaw material = materialCode == null ? null : materials.get(materialCode);
      items.add(
          item(
              node,
              material,
              plan.branches().get(node.getId()),
              plan.pendingIds().contains(node.getId()), technical.getOrDefault(node.getId(), List.of()),
              usageByNode.get(node.getId()),
              editable && !ElectronicDrawingRecipe.componentRow(node)
                  && (!recipes.containsKey(node.getId()) || plan.branches().get(node.getId()) != null
                      && plan.branches().get(node.getId()).state() != ElectronicDrawingBomScope.State.EXCLUDED),
              recipes.getOrDefault(node.getId(), List.of())));
    }
    return new ElectronicDrawingMaterialResolutionResponse(
        context.workflowId(),
        context.revision(),
        version.getId(),
        version.getVersionNo(),
        version.getVersionStatus(),
        version.getElectronicDrawingNo(),
        context.materialOrgCode(),
        nodes.size(),
        auto,
        manual,
        unmatched,
        ambiguous,
        plan.pendingIds().isEmpty(),
        items,
        context.accountingMonth(),
        context.workflowStage(),
        version.getCompositionFingerprint() != null,
        context.published(), supplyStatus);
  }

  public static ElectronicDrawingMaterialResolutionResponse.Item editableRecipe(
      ElectronicDrawingMaterialResolutionResponse state, Long sourceNodeId) {
    return state.items().stream()
        .filter(row -> row.sourceNodeId().equals(sourceNodeId) && row.canModify() && row.recipeComponents().size() == 2)
        .findFirst().orElseThrow(() -> error(SOURCE_NODE_INVALID, "请选择本次报价中可填写的配方，来源有变化请刷新"));
  }

  private static ElectronicDrawingMaterialResolutionResponse.Item item(
      ElectronicDrawingSourceNode node,
      MaterialMasterRaw material,
      ElectronicDrawingBomScope.Branch branch,
      boolean requiresAction, List<ElectronicDrawingMaterialResolutionResponse.U9Child> technical,
      PricingUsage pricingUsage, boolean canModify, List<ElectronicDrawingRecipe.Component> recipeComponents) {
    return new ElectronicDrawingMaterialResolutionResponse.Item(
        node.getId(),
        node.getSourceRowNo(),
        node.getSourceSequence(),
        node.getParentSourceSequence(),
        node.getDrawingCode(),
        node.getSourceName(),
        node.getQty(),
        node.getMaterial(),
        node.getMatchStatus(),
        requiresAction,
        node.getResolvedMaterialCode(),
        material == null ? null : material.getMaterialName(),
        material == null ? null : material.getMaterialSpec(),
        material == null ? null : material.getMaterialModel(),
        material == null ? null : material.getDrawingNo(),
        node.supplyMode() != null && branch != null && branch.material() != null ? branch.material().shapeAttr() : material == null ? null : material.getShapeAttr(),
        material == null ? null : material.getUnit(),
        node.getResolvedBy(),
        node.getResolvedAt(),
        !technical.isEmpty() ? "TECH_READY" : branch == null ? null : branch.state().name(),
        !technical.isEmpty() ? "已采用补录原料" : branch == null ? null : branch.message(),
        canModify,
        node.getQuantityUnit(),
        node.getCorrectedFromSourceNodeId(),
        u9Children(branch), technical, node.supplyMode() == null ? null : node.getTechnicalItemNo(), pricingUsage,
        recipeComponents);
  }

  private Map<Long,List<ElectronicDrawingMaterialResolutionResponse.U9Child>> publishedChildren(
      QuoteBomSupplementVersion version, ElectronicDrawingAdoptedBom adopted) {
    if (version.getCompositionFingerprint() == null) return Map.of();
    var rows = adopted != null ? adopted.rows() : details.selectList(
        com.baomidou.mybatisplus.core.toolkit.Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
            .eq(QuoteBomSupplementDetail::getSupplementVersionId, version.getId())
            .eq(QuoteBomSupplementDetail::getNodeSourceType, "TECH_RAW")
            .orderByAsc(QuoteBomSupplementDetail::getLineNo));
    return rows.stream().filter(row -> "TECH_RAW".equals(row.getNodeSourceType()))
        .collect(Collectors.groupingBy(QuoteBomSupplementDetail::getSourceElectronicNodeId,
            Collectors.mapping(row -> new ElectronicDrawingMaterialResolutionResponse.U9Child(
                row.getPath(), null, null, null, row.getMaterialCode(), row.getMaterialName(), row.getMaterialSpec(), row.getDrawingNo(),
                row.getShapeAttr(), row.getQtyPerParent(), row.getParentBaseQty(), row.getUnit(), row.getBomPurpose(), row.getBomVersion(),
                row.getSortSeq()), Collectors.toList())));
  }

  private static List<ElectronicDrawingMaterialResolutionResponse.U9Child> u9Children(
      ElectronicDrawingBomScope.Branch branch) {
    if (branch == null || branch.state() != ElectronicDrawingBomScope.State.U9_READY
        || branch.subBom() == null) return List.of();
    // 复用同一次范围检查已采用的子 BOM，不再次查询或把 U9 行写入图库原文。
    return branch.subBom().nodes().stream().map(child ->
        new ElectronicDrawingMaterialResolutionResponse.U9Child(
            child.nodeKey(), child.parentNodeKey(), child.sourceRawHierarchyId(), child.sourceU9BomId(),
            child.materialCode(), child.materialName(), child.materialSpec(), child.drawingNo(),
            child.shapeAttr(), child.qtyPerParent(), child.parentBaseQty(), child.unit(),
            child.bomPurpose(), child.bomVersion(), child.sortSeq())).toList();
  }

  private static ElectronicDrawingMaterialSearchResponse.Option searchOption(
      MaterialMasterRaw row) {
    return new ElectronicDrawingMaterialSearchResponse.Option(
        text(row.getMaterialCode()),
        text(row.getMaterialName()),
        text(row.getMaterialSpec()),
        text(row.getMaterialModel()),
        text(row.getDrawingNo()),
        text(row.getShapeAttr()),
        text(row.getUnit()),
        text(row.getMainCategoryCode()),
        text(row.getMainCategoryName()));
  }

  private static ElectronicDrawingMaterialMatcher.Input matchInput(
      ElectronicDrawingSourceNode node) {
    return new ElectronicDrawingMaterialMatcher.Input(
        node.getSourceSequence(),
        node.getSourceRowNo(),
        node.getDrawingCode(),
        node.getSourceName());
  }

  private static ValidRequest validate(ElectronicDrawingMaterialResolutionRequest request) {
    if (request == null
        || request.expectedTaskVersion() == null
        || request.expectedTaskVersion() < 0
        || request.expectedSourceVersionId() == null
        || request.expectedSourceVersionId() <= 0) {
      throw error(COMMAND_INVALID, "任务版本和电子图库源版本不能为空");
    }
    List<ValidSelection> selections =
        request.selections().stream()
            .map(
                selection -> {
                  if (selection == null
                      || selection.sourceNodeId() == null
                      || selection.sourceNodeId() <= 0) {
                    throw error(COMMAND_INVALID, "电子图库源节点ID不能为空");
                  }
                  String code = required(selection.materialCode(), "U9料号");
                  return new ValidSelection(selection.sourceNodeId(), code, normalize(code));
                })
            .toList();
    return new ValidRequest(
        request.expectedTaskVersion(), request.expectedSourceVersionId(), selections);
  }

  private static String resolvedBy(ElectronicDrawingActor actor) {
    if (actor == null || actor.userId() == null || actor.userId() <= 0) {
      throw error(COMMAND_INVALID, "当前报价人员身份无效");
    }
    return "USER:" + actor.userId() + ":" + required(actor.userName(), "操作人名称");
  }

  private static boolean sameResolution(
      ElectronicDrawingSourceNode node, String status, String materialCode) {
    return Objects.equals(node.getMatchStatus(), status)
        && Objects.equals(text(node.getResolvedMaterialCode()), text(materialCode));
  }

  private static boolean same(String left, String right) {
    String a = text(left);
    String b = text(right);
    return a != null && b != null && a.equalsIgnoreCase(b);
  }

  private static String required(String value, String label) {
    String normalized = text(value);
    if (normalized == null) throw error(COMMAND_INVALID, label + "不能为空");
    return normalized;
  }

  private static String normalize(String value) {
    String normalized = text(value);
    return normalized == null ? null : normalized.toUpperCase(Locale.ROOT);
  }

  private static String text(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static ElectronicDrawingMaterialResolutionException conflict() {
    return error(TASK_VERSION_CONFLICT, "产品任务或待确认物料已变化，请刷新页面后重试");
  }

  private static ElectronicDrawingMaterialResolutionException error(String code, String message) {
    return new ElectronicDrawingMaterialResolutionException(code, message);
  }

  public enum SearchType {
    DRAWING_NO,
    MATERIAL_CODE,
    MATERIAL_NAME;

    static SearchType parse(String value) {
      String normalized = normalize(value);
      if (normalized == null) throw error(COMMAND_INVALID, "搜索类型不能为空");
      try {
        return valueOf(normalized);
      } catch (IllegalArgumentException exception) {
        throw error(COMMAND_INVALID, "搜索类型仅支持图号、U9料号或物料名称");
      }
    }
  }

  private record Target(
      QuoteBomSupplementVersion version, List<ElectronicDrawingSourceNode> nodes) {}

  private record ValidRequest(
      Integer expectedTaskVersion, Long expectedSourceVersionId, List<ValidSelection> selections) {}

  private record ValidSelection(
      Long sourceNodeId, String materialCode, String normalizedMaterialCode) {}
}
