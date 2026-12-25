package com.sanhua.marketingcost.service.electronicdrawing;

import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.MAPPING_INCOMPLETE;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.PERSISTENCE_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.SOURCE_VERSION_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.TASK_VERSION_CONFLICT;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.AssembleCommand;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.ElectronicNode;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.HybridBom;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.MaterialSnapshot;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.Node;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingBomSource;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 把料号已就绪的电子图库源版本合成为同版本的活动混合 BOM 明细。 */
@Service
public class ElectronicDrawingHybridBomService {
  private static final String VERSION_DRAFT = "DRAFT";

  public record Preview(List<QuoteBomSupplementDetail> details,
      List<ElectronicDrawingHybridBomAssembler.PreviewIssue> issues, String fingerprint) {}

  enum DraftChange { NONE, MATERIAL_MATCH, U9_CHILDREN }

  DraftChange draftChange(ElectronicDrawingWorkContext context) {
    var nodes = sourceNodeRepository.findByVersionId(context.sourceVersionId());
    if (!matcher.changedAutomaticMatches(context.materialOrgCode(), nodes).isEmpty()) return DraftChange.MATERIAL_MATCH;
    return u9ReplacesDrawingChildren(context, nodes) ? DraftChange.U9_CHILDREN : DraftChange.NONE;
  }

  /** 只检查已组树草稿中实际采用过的图库父子关系，按节点身份区分同一料号的不同分支。 */
  boolean u9ReplacesDrawingChildren(ElectronicDrawingWorkContext context, List<ElectronicDrawingSourceNode> nodes) {
    if (context.published() || nodes.stream().noneMatch(node -> node.getParentSourceSequence() != null)) return false;
    var version = versionMapper.selectById(context.sourceVersionId());
    return VERSION_DRAFT.equals(version.getVersionStatus()) && version.getCompositionFingerprint() != null
        && replacesDrawingChildren(context, version, nodes, details(version.getId()));
  }

  private boolean replacesDrawingChildren(ElectronicDrawingWorkContext context, QuoteBomSupplementVersion version,
      List<ElectronicDrawingSourceNode> nodes, List<QuoteBomSupplementDetail> stored) {
    var adopted = stored.stream()
        .filter(row -> ElectronicDrawingHybridBomAssembler.SOURCE_ELECTRONIC_DRAWING.equals(row.getNodeSourceType()))
        .map(QuoteBomSupplementDetail::getSourceElectronicNodeId).collect(Collectors.toSet());
    var parents = nodes.stream().filter(node -> adopted.contains(node.getId()))
        .map(ElectronicDrawingSourceNode::getParentSourceSequence).filter(Objects::nonNull).collect(Collectors.toSet());
    if (parents.isEmpty()) return false;
    var plan = scope.inspect(context, nodes, effectiveDate(version, context));
    return plan.branches().values().stream().anyMatch(branch -> parents.contains(branch.source().getSourceSequence())
        && branch.subBom() != null && (branch.state() == ElectronicDrawingBomScope.State.U9_READY
            || branch.state() == ElectronicDrawingBomScope.State.ERROR));
  }

  /** 当前用料检查与查价使用同一份草稿规则。只读预览不能替换已保存明细或读取其他人的编辑内容。 */
  public List<QuoteBomSupplementDetail> materialDetails(ElectronicDrawingWorkContext context) {
    var stored = details(context.sourceVersionId());
    if (context.published()) return stored;
    var version = validateVersion(context, true);
    var nodes = sourceNodeRepository.findByVersionId(version.getId());
    if (matcher.changedAutomaticMatches(context.materialOrgCode(), nodes).isEmpty()
        && !replacesDrawingChildren(context, version, nodes, stored)) return stored;
    var current = preview(context, List.of());
    if (!current.issues().isEmpty()) throw invalid(MAPPING_INCOMPLETE, current.issues().getFirst().message());
    return current.details();
  }

  /** Explicit temporary inputs; no version update, stage transition or draft detail replacement. */
  public Preview preview(ElectronicDrawingWorkContext context,
      List<ElectronicDrawingHybridBomAssembler.ManufacturingRawNode> currentManufacturing) {
    var version=validateVersion(context, true);
    var sources=sourceNodeRepository.findByVersionId(version.getId());
    if (!context.published() && VERSION_DRAFT.equals(version.getVersionStatus())) {
      sources = ElectronicDrawingMaterialMatcher.project(sources,
          matcher.changedAutomaticMatches(context.materialOrgCode(), sources));
    }
    var plan=scope.inspect(context,sources,effectiveDate(version,context));
    var issues=new java.util.ArrayList<ElectronicDrawingHybridBomAssembler.PreviewIssue>();
    plan.branches().forEach((id,branch)-> {
      if(branch.state()==ElectronicDrawingBomScope.State.ERROR || branch.state()==ElectronicDrawingBomScope.State.WAIT_FINANCE || branch.state()==ElectronicDrawingBomScope.State.SUPPLY_NEEDED || branch.state()==ElectronicDrawingBomScope.State.RECIPE_NEEDED)
        issues.add(new ElectronicDrawingHybridBomAssembler.PreviewIssue(id,branch.source().getSourceSequence(),
            MAPPING_INCOMPLETE,branch.message()));
    });
    // Unconfirmed finance mappings are absent from the reachable plan, not a broken or empty source file.
    if(plan.nodes().isEmpty()) return new Preview(List.of(), List.copyOf(issues), null);
    var built=assembler.preview(command(context,version,plan.nodes(),currentManufacturing));
    issues.addAll(built.issues());
    return new Preview(toDetails(version, built.bom().nodes(), null), List.copyOf(issues), built.bom().compositionFingerprint());
  }

  private final ElectronicDrawingWorkflowContextPort contextPort;
  private final QuoteBomSupplementVersionMapper versionMapper;
  private final QuoteBomSupplementDetailMapper detailMapper;
  private final ElectronicDrawingSourceNodeRepository sourceNodeRepository;
  private final ElectronicDrawingHybridBomAssembler assembler;
  private final TechnicalDataManufacturingBomSource manufacturing;
  private final ElectronicDrawingBomScope scope;
  private final ElectronicDrawingMaterialMatcher matcher;

  public ElectronicDrawingHybridBomService(
      ElectronicDrawingWorkflowContextPort contextPort,
      QuoteBomSupplementVersionMapper versionMapper,
      QuoteBomSupplementDetailMapper detailMapper,
      ElectronicDrawingSourceNodeRepository sourceNodeRepository,
      ElectronicDrawingHybridBomAssembler assembler,
      TechnicalDataManufacturingBomSource manufacturing,
      ElectronicDrawingBomScope scope,
      ElectronicDrawingMaterialMatcher matcher) {
    this.contextPort = contextPort;
    this.versionMapper = versionMapper;
    this.detailMapper = detailMapper;
    this.sourceNodeRepository = sourceNodeRepository;
    this.assembler = assembler;
    this.manufacturing = manufacturing;
    this.scope = scope;
    this.matcher = matcher;
  }

  @Transactional
  public void invalidateDraftComposition(ElectronicDrawingWorkContext context) {
    QuoteBomSupplementVersion version = validateVersion(context);
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    if (versionMapper.updateElectronicDrawingCompositionFingerprint(
            version.getId(),
            version.getCompositionFingerprint(),
            null,
            context.materialOrgCode(),
            now)
        != 1) {
      throw invalid(TASK_VERSION_CONFLICT, "电子图库来源已变化，请刷新后保存原材料");
    }
    detailMapper.deleteElectronicDrawingHybridDraft(version.getId());
    contextPort.updateStage(
        context,
        ElectronicDrawingWorkflowStage.MATCHED,
        context.assigneeUserId(),
        context.assigneeName(),
        now);
  }

  // 组树缺口发生在任何明细写入之前；持久化失败仍须回滚整个替换事务。
  @Transactional(noRollbackFor = ElectronicDrawingHybridBomValidationException.class)
  public CompositionResult compose(
      Long workflowId, String businessUnitType, String applicableOrgCode, String accountingMonth) {
    ElectronicDrawingWorkContext context =
        contextPort.load(workflowId, businessUnitType, applicableOrgCode, accountingMonth);
    QuoteBomSupplementVersion version = validateVersion(context);
    List<ElectronicDrawingSourceNode> sourceNodes =
        sourceNodeRepository.findByVersionId(version.getId());
    if (sourceNodes.isEmpty()) {
      throw invalid(SOURCE_VERSION_INVALID, "电子图库源版本没有原始节点");
    }
    var plan = scope.inspect(context, sourceNodes, effectiveDate(version, context));
    if (!plan.pendingIds().isEmpty()) throw invalid(MAPPING_INCOMPLETE, "实际参与核算的图库物料仍有待确认 U9 料号");
    var blocked =
        plan.branches().values().stream()
            .filter(branch -> branch.state() == ElectronicDrawingBomScope.State.ERROR || branch.state() == ElectronicDrawingBomScope.State.RECIPE_NEEDED)
            .findFirst();
    if (blocked.isPresent()) throw invalid(MAPPING_INCOMPLETE, blocked.get().message());
    HybridBom hybrid = assembler.assemble(command(context,version,plan.nodes(),manufacturing.load(context)));

    List<QuoteBomSupplementDetail> existing = details(version.getId());
    if (Objects.equals(version.getCompositionFingerprint(), hybrid.compositionFingerprint())) {
      if (!sameDetails(existing, hybrid.nodes(), version)) {
        throw invalid(PERSISTENCE_INVALID, "混合 BOM 指纹与已保存明细不一致，禁止静默覆盖");
      }
      return result(context, version, hybrid, true);
    }

    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    List<QuoteBomSupplementDetail> next = toDetails(version, hybrid.nodes(), now);
    detailMapper.deleteElectronicDrawingHybridDraft(version.getId());
    if (detailMapper.insertElectronicDrawingHybridBatch(next) != next.size()) {
      throw invalid(PERSISTENCE_INVALID, "混合 BOM 明细批量写入数量不一致");
    }
    if (versionMapper.updateElectronicDrawingCompositionFingerprint(
            version.getId(), version.getCompositionFingerprint(), hybrid.compositionFingerprint(), context.materialOrgCode(), now) != 1) {
      throw invalid(TASK_VERSION_CONFLICT, "电子图库源版本已变化，请重新合成");
    }
    ElectronicDrawingWorkContext refreshed;
    try { refreshed = contextPort.touch(context, version.getId(), 0L, "SYSTEM", now); }
    catch (ElectronicDrawingWorkflowRetryException exception) {
      throw invalid(TASK_VERSION_CONFLICT, "产品任务版本已变化，请重新合成");
    }
    version.setCompositionFingerprint(hybrid.compositionFingerprint());
    return result(refreshed, version, hybrid, false);
  }

  private AssembleCommand command(ElectronicDrawingWorkContext context,QuoteBomSupplementVersion version,
      List<ElectronicNode> electronicNodes,List<ElectronicDrawingHybridBomAssembler.ManufacturingRawNode> raw) {
    String rootCode = required(context.quoteProductCode(), "报价产品标识");
    // 成品仅提供报价身份，不是本次逐项取价的材料，不能要求其先进入料品档案。
    var root =
        new MaterialSnapshot(
            rootCode,
            context.productName(),
            context.productSpec(),
            context.productModel(),
            version.getElectronicDrawingNo(),
            null,
            null,
            null,
            null,
            null);
    return new AssembleCommand(
                version.getOaNo(),
                version.getOaFormItemId(),
                root,
                context.accountingMonth(),
                context.priceOrgCode(),
                context.materialOrgCode(),
                context.businessUnitType(),
                null,
                effectiveDate(version, context),
                electronicNodes,
                raw);
  }

  private QuoteBomSupplementVersion validateVersion(ElectronicDrawingWorkContext context) {
    return validateVersion(context, false);
  }

  private QuoteBomSupplementVersion validateVersion(ElectronicDrawingWorkContext context, boolean preview) {
    if (context == null
        || context.workflowId() == null
        || !context.active()
        || !context.bomRequired()
        || context.preparationId() == null
        || context.sourceVersionId() == null
        || context.revision() == null
        || text(context.materialOrgCode()) == null
        || text(context.priceOrgCode()) == null) {
      throw invalid(SOURCE_VERSION_INVALID, "当前报价产品没有可合成的电子图库源版本");
    }
    QuoteBomSupplementVersion version = versionMapper.selectById(context.sourceVersionId());
    boolean valid =
        version != null
            && Objects.equals(version.getPreparationId(), context.preparationId())
            && same(version.getTaskNo(), context.taskNo())
            && same(version.getQuoteProductCode(), context.quoteProductCode())
            && same(version.getPeriodMonth(), context.accountingMonth())
            && same(version.getMaterialOrgCode(), context.materialOrgCode())
            && ElectronicDrawingSourceKind.isDrawing(version.getBomSource())
            && (VERSION_DRAFT.equals(version.getVersionStatus())
                || preview && context.published() && "APPROVED".equals(version.getVersionStatus())
                    && Objects.equals(context.oaFormItemId(), version.getOaFormItemId())
                    && Objects.equals(context.oaNo(), version.getOaNo())
                    && Objects.equals(context.compositionFingerprint(), version.getCompositionFingerprint()))
            && Objects.equals(version.getActiveFlag(), 1)
            && text(version.getOaNo()) != null
            && version.getOaFormItemId() != null;
    if (!valid) {
      throw invalid(SOURCE_VERSION_INVALID, "当前电子图库源版本与产品任务不一致或不可编辑");
    }
    return version;
  }

  private List<QuoteBomSupplementDetail> toDetails(
      QuoteBomSupplementVersion version, List<Node> nodes, LocalDateTime now) {
    Map<String, Node> byKey =
        nodes.stream().collect(Collectors.toMap(Node::nodeKey, Function.identity()));
    List<QuoteBomSupplementDetail> result = new java.util.ArrayList<>(nodes.size());
    for (int index = 0; index < nodes.size(); index++) {
      Node node = nodes.get(index);
      Node parent = node.parentNodeKey() == null ? null : byKey.get(node.parentNodeKey());
      QuoteBomSupplementDetail detail = new QuoteBomSupplementDetail();
      detail.setSupplementVersionId(version.getId());
      detail.setPreparationId(version.getPreparationId());
      detail.setOaNo(version.getOaNo());
      detail.setOaFormItemId(version.getOaFormItemId());
      detail.setQuoteProductCode(version.getQuoteProductCode());
      detail.setSupplementScope(version.getSupplementScope());
      detail.setLineNo(index + 1);
      detail.setLevel(node.level());
      detail.setParentCode(parent == null ? null : parent.materialCode());
      detail.setMaterialCode(node.materialCode());
      detail.setMaterialName(node.materialName());
      detail.setMaterialSpec(node.materialSpec());
      detail.setMaterialModel(node.materialModel());
      detail.setDrawingNo(node.drawingNo());
      detail.setShapeAttr(node.shapeAttr());
      detail.setMainCategoryCode(node.mainCategoryCode());
      detail.setSourceCategory(node.sourceCategory());
      detail.setCostElementCode(node.costElementCode());
      detail.setBomPurpose(node.bomPurpose());
      detail.setBomVersion(node.bomVersion());
      detail.setQtyPerParent(node.qtyPerParent());
      detail.setQtyPerTop(node.qtyPerTop());
      detail.setParentBaseQty(node.parentBaseQty());
      detail.setUnit(node.unit());
      detail.setPath(node.path());
      detail.setSortSeq(node.sortSeq());
      detail.setSourceRawHierarchyId(node.sourceRawHierarchyId());
      detail.setSourceU9BomId(node.sourceU9BomId());
      detail.setNodeSourceType(node.nodeSourceType());
      detail.setSourceElectronicNodeId(node.sourceElectronicNodeId());
      detail.setMappingStatus(node.mappingStatus());
      detail.setManualFlag(
          ElectronicDrawingSourceNode.MATCH_MANUAL.equals(node.mappingStatus())
                  || ElectronicDrawingHybridBomAssembler.SOURCE_TECHNICAL_RAW.equals(
                      node.nodeSourceType())
              ? 1
              : 0);
      detail.setRemark(node.nodeSourceType() + ":" + node.nodeKey());
      detail.setCreatedAt(now);
      detail.setUpdatedAt(now);
      result.add(detail);
    }
    return List.copyOf(result);
  }

  private List<QuoteBomSupplementDetail> details(Long versionId) {
    return detailMapper.selectList(
        Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
            .eq(QuoteBomSupplementDetail::getSupplementVersionId, versionId)
            .orderByAsc(QuoteBomSupplementDetail::getLineNo));
  }

  private boolean sameDetails(
      List<QuoteBomSupplementDetail> stored,
      List<Node> assembled,
      QuoteBomSupplementVersion version) {
    if (stored.size() != assembled.size()) return false;
    Map<String, Node> byKey =
        assembled.stream().collect(Collectors.toMap(Node::nodeKey, Function.identity()));
    for (int index = 0; index < stored.size(); index++) {
      QuoteBomSupplementDetail left = stored.get(index);
      Node right = assembled.get(index);
      Node parent = right.parentNodeKey() == null ? null : byKey.get(right.parentNodeKey());
      String expectedRemark = right.nodeSourceType() + ":" + right.nodeKey();
      int expectedManual =
          ElectronicDrawingSourceNode.MATCH_MANUAL.equals(right.mappingStatus())
                  || ElectronicDrawingHybridBomAssembler.SOURCE_TECHNICAL_RAW.equals(
                      right.nodeSourceType())
              ? 1
              : 0;
      // 导入行 ID 仅是当时的来源记录，不参与跨批次业务内容比较。
      if (!Objects.equals(left.getSupplementVersionId(), version.getId())
          || !Objects.equals(left.getPreparationId(), version.getPreparationId())
          || !Objects.equals(left.getOaNo(), version.getOaNo())
          || !Objects.equals(left.getOaFormItemId(), version.getOaFormItemId())
          || !Objects.equals(left.getQuoteProductCode(), version.getQuoteProductCode())
          || !Objects.equals(left.getSupplementScope(), version.getSupplementScope())
          || !Objects.equals(left.getLineNo(), index + 1)
          || !Objects.equals(left.getLevel(), right.level())
          || !Objects.equals(left.getParentCode(), parent == null ? null : parent.materialCode())
          || !Objects.equals(left.getMaterialCode(), right.materialCode())
          || !Objects.equals(left.getMaterialName(), right.materialName())
          || !Objects.equals(left.getMaterialSpec(), right.materialSpec())
          || !Objects.equals(left.getMaterialModel(), right.materialModel())
          || !Objects.equals(left.getDrawingNo(), right.drawingNo())
          || !Objects.equals(left.getShapeAttr(), right.shapeAttr())
          || !Objects.equals(left.getMainCategoryCode(), right.mainCategoryCode())
          || !Objects.equals(left.getSourceCategory(), right.sourceCategory())
          || !Objects.equals(left.getCostElementCode(), right.costElementCode())
          || !Objects.equals(left.getBomPurpose(), right.bomPurpose())
          || !Objects.equals(left.getBomVersion(), right.bomVersion())
          || !decimal(left.getQtyPerParent(), right.qtyPerParent())
          || !decimal(left.getQtyPerTop(), right.qtyPerTop())
          || !decimal(left.getParentBaseQty(), right.parentBaseQty())
          || !Objects.equals(left.getUnit(), right.unit())
          || !Objects.equals(left.getPath(), right.path())
          || !Objects.equals(left.getSortSeq(), right.sortSeq())
          || !Objects.equals(left.getNodeSourceType(), right.nodeSourceType())
          || !Objects.equals(left.getSourceElectronicNodeId(), right.sourceElectronicNodeId())
          || !Objects.equals(left.getMappingStatus(), right.mappingStatus())
          || !Objects.equals(left.getManualFlag(), expectedManual)
          || !Objects.equals(left.getRemark(), expectedRemark)) {
        return false;
      }
    }
    return true;
  }

  private CompositionResult result(
      ElectronicDrawingWorkContext context,
      QuoteBomSupplementVersion version,
      HybridBom hybrid,
      boolean idempotent) {
    return new CompositionResult(
        context.workflowId(),
        context.revision(),
        version.getId(),
        version.getVersionNo(),
        hybrid.compositionFingerprint(),
        hybrid.nodes().size(),
        hybrid.u9PurchaseLeafCount(),
        hybrid.electronicDrawingPurchaseLeafCount(),
        hybrid.quotationLeafCount(),
        hybrid.u9QueryCount(),
        idempotent,
        hybrid.nodes());
  }

  private static LocalDate effectiveDate(
      QuoteBomSupplementVersion version, ElectronicDrawingWorkContext context) {
    if (version.getEffectiveFrom() != null) return version.getEffectiveFrom();
    try {
      return YearMonth.parse(required(context.accountingMonth(), "核算月份")).atDay(1);
    } catch (RuntimeException exception) {
      throw invalid(SOURCE_VERSION_INVALID, "核算月份格式必须为 YYYY-MM");
    }
  }

  private static boolean decimal(BigDecimal left, BigDecimal right) {
    return left == null ? right == null : right != null && left.compareTo(right) == 0;
  }

  private static boolean same(String left, String right) {
    String a = text(left);
    String b = text(right);
    return a != null && b != null && a.equalsIgnoreCase(b);
  }

  private static String required(String value, String label) {
    String normalized = text(value);
    if (normalized == null) throw invalid(SOURCE_VERSION_INVALID, label + "不能为空");
    return normalized;
  }

  private static String text(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static ElectronicDrawingHybridBomException invalid(String code, String message) {
    return new ElectronicDrawingHybridBomException(code, message);
  }

  public record CompositionResult(
      Long productTaskId,
      Integer taskVersion,
      Long sourceVersionId,
      Integer sourceVersionNo,
      String compositionFingerprint,
      int mixedNodeCount,
      int u9PurchaseLeafCount,
      int electronicDrawingPurchaseLeafCount,
      int quotationLeafCount,
      int u9QueryCount,
      boolean idempotent,
      List<Node> nodes) {

    public CompositionResult {
      nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }
  }
}
