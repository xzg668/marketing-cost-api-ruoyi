package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingEvidence;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSourceKind;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialMatcher;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Component;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSourceNodeRepository;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingPurchaseUsage;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.U9Node;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 按精确来源节点检查原材料关系；与混合组树使用同一 U9 查询和物料形态规则。 */
@Service
public class TechnicalDataManufacturingSourceQuery {
  public enum State { U9_READY, DRAWING_READY, MISSING_RAW, SUPPLY_NEEDED, PURCHASE, WAIT_FINANCE, ERROR }

  public record Node(Long sourceNodeId, String sourceSequence, String parentSourceSequence,
      String name, String drawingNo, String specification, BigDecimal quantityPerParent,
      BigDecimal sourceNetWeight, String sourceNetWeightUnit, String parentMaterialNo,
      State state, String message, List<U9Node> existingChildren,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String supplyMode,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String itemNo,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String supplyUnit,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean catalogMatched,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String effectiveShape,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String catalogShape,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
      List<Component> recipeComponents) {
    public Node(Long id, String seq, String parent, String name, String drawingNo, String spec, BigDecimal qty,
        BigDecimal weight, String weightUnit, String material, State state, String message, List<U9Node> children,
        String supplyMode, String itemNo, String supplyUnit, boolean catalogMatched, String effectiveShape, String catalogShape) {
      this(id, seq, parent, name, drawingNo, spec, qty, weight, weightUnit, material, state, message, children,
          supplyMode, itemNo, supplyUnit, catalogMatched, effectiveShape, catalogShape, List.of());
    }
    public Node(Long id, String seq, String parent, String name, String drawingNo, String spec, BigDecimal qty,
        BigDecimal weight, String weightUnit, String material, State state, String message, List<U9Node> children,
        String supplyMode, String itemNo, String supplyUnit, boolean catalogMatched) {
      this(id, seq, parent, name, drawingNo, spec, qty, weight, weightUnit, material, state, message, children,
          supplyMode, itemNo, supplyUnit, catalogMatched, null, null);
    }
    Node inputBasis() { return inputBasis(sourceNodeId); }

    Node inputBasis(Long positionId) {
      return new Node(positionId, sourceSequence, parentSourceSequence, name, drawingNo, specification,
          quantityPerParent, sourceNetWeight, sourceNetWeightUnit, parentMaterialNo, state, message, existingChildren,
          supplyMode, itemNo, supplyUnit, catalogMatched, null, null, recipeComponents);
    }

    public Node(Long id, String seq, String parent, String name, String drawingNo, String spec, BigDecimal qty,
        BigDecimal weight, String weightUnit, String material, State state, String message, List<U9Node> children) {
      this(id, seq, parent, name, drawingNo, spec, qty, weight, weightUnit, material, state, message, children, null, null, null, false);
    }
  }

  public record Assessment(Long sourceVersionId, String accountingMonth, String fingerprint,
      List<Node> nodes, String unavailableReason,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
      Map<Long, DrawingPurchaseUsage.Basis> purchaseUsage) {
    public Assessment(Long sourceVersionId, String accountingMonth, String fingerprint,
        List<Node> nodes, String unavailableReason) {
      this(sourceVersionId, accountingMonth, fingerprint, nodes, unavailableReason, Map.of());
    }
    public boolean hasMissing() { return nodes.stream().anyMatch(node -> node.state() == State.MISSING_RAW || node.state() == State.SUPPLY_NEEDED); }
    public boolean hasUnresolved() {
      return unavailableReason != null || nodes.stream().anyMatch(node -> node.state() == State.SUPPLY_NEEDED || node.state() == State.WAIT_FINANCE || node.state() == State.ERROR);
    }
  }

  private final TechnicalDataManufacturingAdoptedBom adoptedBom;
  private final ElectronicDrawingSourceNodeRepository sources;
  private final ElectronicDrawingBomScope scope;
  private final ElectronicDrawingMaterialMatcher matcher;
  private final OaMessageCodec codec;
  private final QuoteBomSupplementVersionMapper versions;
  private final MaterialMasterRawMapper materials;
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse;

  public TechnicalDataManufacturingSourceQuery(ElectronicDrawingSourceNodeRepository sources,
      ElectronicDrawingBomScope scope, OaMessageCodec codec,
      QuoteBomSupplementVersionMapper versions, MaterialMasterRawMapper materials,
      com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse,
      com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper details,
      ElectronicDrawingMaterialMatcher matcher) {
    this.adoptedBom = new TechnicalDataManufacturingAdoptedBom(details);
    this.drawingReuse = drawingReuse;
    this.sources = sources; this.scope = scope; this.codec = codec; this.versions = versions;
    this.materials = materials;
    this.matcher = matcher;
  }

  record Edit(Assessment source, Manufacturing saved) {}

  Edit forEdit(ElectronicDrawingWorkContext context, Long draftId, Manufacturing saved) {
    var evidence = saved == null ? null : saved.evidence();
    if (draftId == null || evidence == null || saved.items().isEmpty()
        || !Objects.equals(context.oaFormItemId(), evidence.oaFormItemId())
        || !Objects.equals(context.accountingMonth(), evidence.accountingMonth()))
      return new Edit(inspect(context), saved);
    var draft = new TechnicalDataManufacturingAdoptedBom.Draft(draftId, saved);
    var source = inspect(context, draft);
    if (draft.positions.isEmpty() || source.unavailableReason() != null) return new Edit(source, saved);
    if (draft.positions.size() != saved.items().size())
      return new Edit(assessment(context, List.of(), "原料位置未能全部对应，请核对图库修订后再修改"), saved);
    // 图库再核实可生成新节点号。按已采用的 TECH_RAW 路径对应原始行，禁止按料号猜位置。
    var items = saved.items().stream().map(row -> {
      Long id = draft.positions.get(row.parentSourceNodeId());
      return new RawMaterial("RAW:" + id, id.toString(), source.sourceVersionId(), row.parentMaterialNo(),
          row.rawMaterialNo(), row.rawMaterialDrawingNo(), row.netWeightKg(), row.quantityPerParent(),
          row.unit(), row.sourceReference(), row.grossWeightKg(), row.netLengthMm(), row.evidence());
    }).toList();
    return new Edit(source, new Manufacturing(items, new ManufacturingEvidence(context.oaFormItemId(),
        context.accountingMonth(), source.sourceVersionId(), source.fingerprint(), evidence.checkedAt()), saved.supplies(), saved.makePartUsages()));
  }

  public Assessment inspect(ElectronicDrawingWorkContext context) {
    return inspect(context, null);
  }

  private Assessment inspect(ElectronicDrawingWorkContext context, TechnicalDataManufacturingAdoptedBom.Draft draft) {
    if (context.sourceVersionId() == null) return assessment(context, List.of(), "请先取得本产品的电子图库明细");
    var version = versions.selectById(context.sourceVersionId());
    if (version == null || !Objects.equals(version.getOaFormItemId(), context.oaFormItemId())
        || !Objects.equals(version.getPeriodMonth(), context.accountingMonth())
        || !Objects.equals(version.getMaterialOrgCode(), context.materialOrgCode())
        || !Objects.equals(version.getActiveFlag(), 1)
        || !ElectronicDrawingSourceKind.isDrawing(version.getBomSource())) {
      return assessment(context, List.of(), "图库来源与本产品、月份或物料组织不一致");
    }
    // 生效日仍供组树规则使用；未采用分支的当前 U9 下级查询不按此日期过滤。
    LocalDate effectiveDate = version.getEffectiveFrom() == null
        ? YearMonth.parse(context.accountingMonth()).atDay(1) : version.getEffectiveFrom();
    var rows = sources.findByVersionId(context.sourceVersionId());
    if (rows.isEmpty()) return assessment(context, List.of(), "当前图库来源版本没有明细，请重新检查");
    try {
      var adopted = adoptedBom.read(context, version, rows, draft);
      if (adopted != null) {
        var current = assessment(context, withRecipes(context, adopted, rows), null);
        return new Assessment(current.sourceVersionId(), current.accountingMonth(), current.fingerprint(),
            current.nodes(), current.unavailableReason(), scope.adoptedPurchases(context, rows));
      }
      if (!context.published() && "DRAFT".equals(version.getVersionStatus())) {
        rows = ElectronicDrawingMaterialMatcher.project(
            rows, matcher.changedAutomaticMatches(context.materialOrgCode(), rows));
      }
      var plan = scope.inspect(context, rows, effectiveDate);
      var reused = drawingReuse.read(context).stream().map(row -> row.nodeId()).collect(java.util.stream.Collectors.toSet());
      var materialWeights = missingDrawingWeights(context, plan);
      var effectiveShapes = new LinkedHashMap<Long, String>();
      for (var node : plan.nodes()) {
        if (node.effectiveNature() != null) effectiveShapes.put(node.sourceNodeId(), node.effectiveNature().name());
      }
      var result = new ArrayList<Node>();
      for (var source : rows) {
        var branch = plan.branches().get(source.getId());
        if (branch == null || branch.state() == ElectronicDrawingBomScope.State.EXCLUDED
            || branch.state() == ElectronicDrawingBomScope.State.PURCHASE && source.supplyMode() == null) continue;
        // 图库配方由报价员在核算页确认。技术上传的配方在 TechnicalBomUploadResolver 内单独处理。
        State state = branch.state() == ElectronicDrawingBomScope.State.RECIPE_NEEDED
            ? State.WAIT_FINANCE : State.valueOf(branch.state().name());
        String message = branch.message();
        if (state == State.MISSING_RAW && reused.contains(source.getId())) {
          state = State.DRAWING_READY;
          message = "图库节点未变化，沿用已确认的制造件原材料补录";
        }
        var children = branch.subBom() == null ? List.<U9Node>of() : branch.subBom().nodes();
        BigDecimal netWeight = source.getReferenceWeight();
        String weightUnit = source.getReferenceWeightUnit();
        if (netWeight == null && branch.material() != null) {
          netWeight = materialWeights.get(branch.material().materialCode());
          weightUnit = netWeight == null ? null : "g";
        }
        result.add(new Node(source.getId(), source.getSourceSequence(), source.getParentSourceSequence(),
            source.getSourceName(), source.getDrawingCode(), source.getMaterial(), source.getQty(),
            netWeight, weightUnit,
            branch.material() == null ? source.getResolvedMaterialCode() : branch.material().materialCode(),
            state, message, List.copyOf(children), source.supplyMode(), source.getTechnicalItemNo(),
            source.supplyMode() == null || branch.material() == null ? null : branch.material().unit(),
            source.supplyMode() != null && source.getResolvedMaterialCode() != null,
            effectiveShapes.get(source.getId()),
            source.getResolvedMaterialCode() != null && branch.material() != null ? branch.material().shapeAttr() : null));
      }
      var current = assessment(context, withRecipes(context, result, rows), null);
      // 发料依据取当前 U9，不写回已冻结的图库来源指纹。
      return new Assessment(current.sourceVersionId(), current.accountingMonth(), current.fingerprint(),
          current.nodes(), current.unavailableReason(), plan.purchaseUsage());
    } catch (IllegalArgumentException | IllegalStateException exception) {
      return assessment(context, List.of(), exception.getMessage());
    }
  }

  private List<Node> withRecipes(ElectronicDrawingWorkContext context, List<Node> nodes,
      List<ElectronicDrawingSourceNode> rows) {
    // 旧技术版本按当时保存的组分还原，报价员确认的采购件不加入技术供货列表。
    var legacy = rows.stream().filter(row -> ElectronicDrawingRecipe.componentRow(row)
        && "PURCHASE".equals(row.supplyMode())).map(ElectronicDrawingSourceNode::getParentSourceSequence)
        .collect(java.util.stream.Collectors.toSet());
    if (legacy.isEmpty()) return nodes;
    var groups = ElectronicDrawingRecipe.groups(rows, java.util.Set.of(),
        models -> materials.selectDrawingRecipeCandidates(models, context.materialOrgCode()));
    return nodes.stream().map(node -> {
      var components = groups.get(node.sourceNodeId());
      if (components == null || !legacy.contains(node.sourceSequence())) return node;
      var state = node.state() == State.U9_READY ? State.DRAWING_READY : node.state();
      return new Node(node.sourceNodeId(), node.sourceSequence(), node.parentSourceSequence(), node.name(),
          node.drawingNo(), node.specification(), node.quantityPerParent(), node.sourceNetWeight(), node.sourceNetWeightUnit(),
          node.parentMaterialNo(), state, node.message(), node.existingChildren(), node.supplyMode(), node.itemNo(),
          node.supplyUnit(), node.catalogMatched(), node.effectiveShape(), node.catalogShape(), components);
    }).toList();
  }

  /** 图号已匹配的制造件缺少图库净重时，按本物料组织读取其 U9 理论净重（g）。 */
  private Map<String, BigDecimal> missingDrawingWeights(ElectronicDrawingWorkContext context,
      ElectronicDrawingBomScope.Plan plan) {
    var codes = plan.branches().values().stream()
        .filter(branch -> branch.source().getReferenceWeight() == null && branch.material() != null)
        .filter(branch -> branch.state() != ElectronicDrawingBomScope.State.EXCLUDED
            && branch.state() != ElectronicDrawingBomScope.State.PURCHASE)
        .map(branch -> branch.material().materialCode()).distinct().toList();
    if (codes.isEmpty()) return Map.of();
    var result = new LinkedHashMap<String, BigDecimal>();
    for (MaterialMasterRaw material : materials.selectByLatestBatchAndCodes(codes, null, context.materialOrgCode())) {
      String value = material.getGlobalSeg3TheoreticalNetWeight();
      if (value == null || value.isBlank()) continue;
      try {
        BigDecimal weight = new BigDecimal(value.trim().replace(",", ""));
        if (weight.signum() > 0) result.put(material.getMaterialCode(), weight);
      } catch (NumberFormatException ignored) {
        // 无效的档案重量保持缺失，不能用零代替。
      }
    }
    return result;
  }

  /** 同单重新获取相同明细时只核实已有下级。不映射任何手填原料、供货方式或配方。 */
  boolean sameAutomaticRelations(ElectronicDrawingWorkContext context, Manufacturing saved) {
    if (!saved.items().isEmpty() || !saved.supplies().isEmpty()) return false;
    var evidence = saved.evidence();
    var prior = versions.selectById(evidence.drawingSourceVersionId());
    var current = versions.selectById(context.sourceVersionId());
    if (prior == null || current == null || prior.getDrawingResultId() == null || current.getDrawingResultId() == null
        || !Objects.equals(prior.getOaFormItemId(), context.oaFormItemId())
        || !Objects.equals(prior.getPeriodMonth(), context.accountingMonth())
        || !Objects.equals(prior.getMaterialOrgCode(), context.materialOrgCode())
        || !Objects.equals(prior.getPreparationId(), context.preparationId())
        || !Objects.equals(current.getPreparationId(), context.preparationId())
        || !Objects.equals(prior.getElectronicDrawingNo(), current.getElectronicDrawingNo())) return false;

    var before = sources.findByVersionId(prior.getId());
    var after = sources.findByVersionId(current.getId());
    if (before.isEmpty() || before.size() != after.size()) return false;
    Map<Long, Long> originalIds = new LinkedHashMap<>();
    for (int index = 0; index < before.size(); index++) {
      var old = before.get(index);
      var row = after.get(index);
      if (!sameDrawingLine(old, row)) return false;
      originalIds.put(row.getId(), old.getId());
    }

    // 仅在比对时使用原位置 ID。实际组树仍完全采用本轮图库与 U9。
    var now = inspect(context);
    if (now.hasMissing() || now.hasUnresolved() || now.nodes().isEmpty()) return false;
    var positions = now.nodes().stream().map(n -> n.inputBasis(originalIds.get(n.sourceNodeId()))).toList();
    return codec.matchesDataFingerprint(evidence.sourceFingerprint(),
        new Assessment(prior.getId(), context.accountingMonth(), null, positions, null));
  }

  private static boolean sameDrawingLine(ElectronicDrawingSourceNode old, ElectronicDrawingSourceNode row) {
    return ("AUTO_MATCHED".equals(row.getMatchStatus()) || "UNMATCHED".equals(row.getMatchStatus()))
        && Objects.equals(row.getMatchStatus(), old.getMatchStatus())
        && Objects.equals(row.getSourceRowNo(), old.getSourceRowNo())
        && Objects.equals(row.getSourceSequence(), old.getSourceSequence())
        && Objects.equals(row.getParentSourceSequence(), old.getParentSourceSequence())
        && Objects.equals(row.getDrawingCode(), old.getDrawingCode())
        && Objects.equals(row.getSourceName(), old.getSourceName())
        && Objects.equals(row.getMaterial(), old.getMaterial())
        && Objects.equals(row.getResolvedMaterialCode(), old.getResolvedMaterialCode())
        && Objects.equals(row.getQty(), old.getQty())
        && Objects.equals(row.getQuantityUnit(), old.getQuantityUnit())
        && Objects.equals(row.getReferenceWeight(), old.getReferenceWeight())
        && Objects.equals(row.getReferenceWeightUnit(), old.getReferenceWeightUnit())
        && Objects.equals(row.getTechnicalItemNo(), old.getTechnicalItemNo());
  }

  public String sourceKind(Long sourceVersionId) {
    var source = versions.selectById(sourceVersionId);
    if (source == null || !ElectronicDrawingSourceKind.isDrawing(source.getBomSource())) {
      throw new IllegalArgumentException("电子图库来源版本不存在");
    }
    return source.getBomSource();
  }

  private Assessment assessment(ElectronicDrawingWorkContext context, List<Node> nodes, String reason) {
    var immutable = List.copyOf(nodes);
    String hash = codec.dataFingerprint(new Assessment(context.sourceVersionId(), context.accountingMonth(), null, inputBasis(immutable), reason));
    return new Assessment(context.sourceVersionId(), context.accountingMonth(), hash, immutable, reason);
  }

  // Displaying the existing shape decision must not invalidate open drafts or saved material references.
  private static List<Node> inputBasis(List<Node> nodes) {
    return nodes.stream().map(Node::inputBasis).toList();
  }

  public boolean matchesFingerprint(Assessment assessment, String expected) {
    return codec.matchesDataFingerprint(expected, new Assessment(assessment.sourceVersionId(),
        assessment.accountingMonth(), null, inputBasis(assessment.nodes()), assessment.unavailableReason()));
  }

}
