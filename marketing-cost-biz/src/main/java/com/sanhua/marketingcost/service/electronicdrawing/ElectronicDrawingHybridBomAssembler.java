package com.sanhua.marketingcost.service.electronicdrawing;

import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.BOM_GAP;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.COMMAND_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.MAPPING_INCOMPLETE;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.STRUCTURE_INVALID;
import static com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException.U9_QUERY_BLOCKED;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.service.PackageComponentIdentifyService;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 电子图库骨架与制造节点 U9 子 BOM 的纯合成领域服务。 */
@Component
public class ElectronicDrawingHybridBomAssembler {
  public static final String SOURCE_ELECTRONIC_DRAWING = "E_DRAWING";
  public static final String SOURCE_U9_EXPANDED = "U9_EXPANDED";
  public static final String MAPPING_U9_EXPANDED = "U9_EXPANDED";
  public static final String SOURCE_TECHNICAL_RAW = "TECH_RAW";
  private static final BigDecimal ONE = BigDecimal.ONE;
  private static final int DIVISION_SCALE = 16;

  private final ElectronicDrawingU9SubBomPort u9SubBomPort;
  private final PackageComponentIdentifyService packageComponents;

  public ElectronicDrawingHybridBomAssembler(ElectronicDrawingU9SubBomPort u9SubBomPort,
      PackageComponentIdentifyService packageComponents) {
    this.u9SubBomPort = u9SubBomPort;
    this.packageComponents = packageComponents;
  }

  public HybridBom assemble(AssembleCommand command) {
    return assemble(command, false).bom();
  }

  public record PreviewIssue(Long sourceNodeId,String sourceSequence,String code,String message) {}
  public record Preview(HybridBom bom,List<PreviewIssue> issues) {
    public Preview { issues=List.copyOf(issues); }
  }

  /** Complete branches use the same recursion; an unresolved branch remains an explicit dependency. */
  public Preview preview(AssembleCommand command) { return assemble(command,true); }

  private Preview assemble(AssembleCommand command,boolean partial) {
    ValidCommand valid = validate(command,partial);
    EdTree electronicTree = validateElectronicTree(valid.electronicNodes());
    List<Node> output = new ArrayList<>();
    MaterialSnapshot root = valid.rootMaterial();
    String rootKey = "ROOT:" + root.materialCode();
    // raw_hierarchy / effective BOM 的既有消费链以 /顶层料号/ 识别根节点。
    // nodeKey 继续保留 ROOT: 前缀用于节点身份，结构 path 则遵守全局 BOM 路径契约；
    // U9 子节点使用业务行键作为段值，避免重导入改变路径和组合指纹。
    String rootPath = "/" + root.materialCode() + "/";
    output.add(new Node(
        rootKey, null, 0, root.materialCode(), root.materialName(), root.materialSpec(),
        root.materialModel(), root.drawingNo(), root.shapeAttr(), root.mainCategoryCode(),
        root.sourceCategory(), root.costElementCode(), null, null, ONE, ONE, ONE,
        root.unit(), rootPath, 1, SOURCE_ELECTRONIC_DRAWING, null, null, null, null));

    ComposeStats stats = new ComposeStats();
    Set<String> rootAncestors = new LinkedHashSet<>();
    rootAncestors.add(normalizeCode(root.materialCode()));
    var issues=new ArrayList<PreviewIssue>();
    for (ElectronicNode child : electronicTree.roots()) {
      composeBranch(valid, electronicTree, child, rootKey, rootPath, ONE,
          rootAncestors, output, stats, partial ? issues : null);
    }
    if (partial && output.size() == 1 && !issues.isEmpty()) {
      return new Preview(new HybridBom(List.of(), fingerprint(List.of()), 0, 0, stats.u9QueryCount), issues);
    }
    validateFinalTree(output, valid.materialOrganizationCode());
    String fingerprint = fingerprint(output);
    return new Preview(new HybridBom(
        List.copyOf(output), fingerprint, stats.u9PurchaseLeaves,
        stats.electronicPurchaseLeaves,
        stats.u9QueryCount),issues);
  }

  private void composeBranch(
      ValidCommand command,
      EdTree tree,
      ElectronicNode source,
      String parentKey,
      String parentPath,
      BigDecimal parentOccurrencesToTop,
      Set<String> ancestorMaterialCodes,
      List<Node> output,
      ComposeStats stats, List<PreviewIssue> issues) {
    int start = output.size();
    int u9Leaves = stats.u9PurchaseLeaves;
    int drawingLeaves = stats.electronicPurchaseLeaves;
    try {
      composeElectronic(command, tree, source, parentKey, parentPath, parentOccurrencesToTop,
          ancestorMaterialCodes, output, stats, issues);
    } catch (ElectronicDrawingHybridBomException error) {
      if (issues == null) throw error;
      output.subList(start, output.size()).clear();
      stats.u9PurchaseLeaves = u9Leaves;
      stats.electronicPurchaseLeaves = drawingLeaves;
      issues.add(new PreviewIssue(source.sourceNodeId(), source.sourceSequence(), error.code(), error.getMessage()));
    }
  }

  private void composeElectronic(
      ValidCommand command,
      EdTree tree,
      ElectronicNode source,
      String parentKey,
      String parentPath,
      BigDecimal parentOccurrencesToTop,
      Set<String> ancestorMaterialCodes,
      List<Node> output,
      ComposeStats stats, List<PreviewIssue> issues) {
    MaterialSnapshot material = source.material();
    if (material == null) throw invalid(MAPPING_INCOMPLETE, "实际参与核算的图库物料未确认 U9 料号：" + source.drawingCode());
    if (!ElectronicDrawingBomScope.DRAWING_NODE.equals(material.sourceCategory())
        && !Set.of(ElectronicDrawingSourceNode.MATCH_AUTO, ElectronicDrawingSourceNode.MATCH_MANUAL, "TECH_PURCHASE", "TECH_MANUFACTURE", "TECH_OUTSOURCE").contains(source.matchStatus()))
      throw invalid(MAPPING_INCOMPLETE, "实际参与核算的图库物料未确认 U9 料号：" + source.drawingCode());
    validateMaterial(material, "电子图库当前可达节点");
    Nature nature = source.effectiveNature() == null ? Nature.parse(material.shapeAttr()) : source.effectiveNature();
    String normalizedCode = normalizeCode(material.materialCode());
    if (ancestorMaterialCodes.contains(normalizedCode)) {
      throw invalid(STRUCTURE_INVALID,
          "电子图库分支存在循环料号：" + material.materialCode());
    }
    BigDecimal occurrencesToTop = parentOccurrencesToTop.multiply(source.quantity());
    BigDecimal quantity = electronicQuantity(source);
    BigDecimal toTop = parentOccurrencesToTop.multiply(quantity);
    String nodeKey = "ED:" + source.sourceNodeId();
    String path = checkedPath(parentPath + nodeKey + "/");
    List<ElectronicNode> children = tree.children().getOrDefault(source.sourceSequence(), List.of());
    output.add(new Node(
        nodeKey, parentKey, level(path), material.materialCode(), material.materialName(),
        material.materialSpec(), material.materialModel(), source.drawingCode(),
        material.shapeAttr(), material.mainCategoryCode(), material.sourceCategory(),
        material.costElementCode(), null, null, quantity, toTop, ONE,
        required(material.unit(), "电子图库节点单位"), path, source.sourceRowNo(),
        SOURCE_ELECTRONIC_DRAWING, source.sourceNodeId(), null, null, source.matchStatus()));
    if (nature == Nature.PURCHASE) {
      stats.electronicPurchaseLeaves++;
      return;
    }

    var selectedU9 = source.selectedU9();
    if (selectedU9 != null) {
      validateAvailableResult(command, material.materialCode(), selectedU9);
      stats.u9QueryCount++;
      attachU9Tree(selectedU9.nodes(), command.materialOrganizationCode(), source, nodeKey, path, toTop,
          withAncestor(ancestorMaterialCodes, normalizedCode), output, stats);
      return;
    }

    // 未命中制造件专用选件规则时，先沿图纸下级，再按原逻辑读取叶节点的 U9 下级。
    if (!children.isEmpty()) {
      // Structural drawing groups carry quantities. Each confirmed child can advance independently.
      // A priced manufacturing parent still requires its whole branch for a valid settlement row.
      boolean structural = ElectronicDrawingBomScope.DRAWING_NODE.equals(material.sourceCategory())
          && !java.util.Objects.toString(source.matchStatus(), "").startsWith("TECH_");
      int parentSize = output.size();
      var ancestors = withAncestor(ancestorMaterialCodes, normalizedCode);
      for (var child : children) composeBranch(command, tree, child, nodeKey, path, occurrencesToTop,
          ancestors, output, stats, structural ? issues : null);
      if (structural && issues != null && output.size() == parentSize) output.removeLast();
      return;
    }

    if (ElectronicDrawingBomScope.DRAWING_NODE.equals(material.sourceCategory())) {
      var raw = command.manufacturingRawNodes().get(source.sourceNodeId());
      if (raw != null) {
        attachTechnicalRaw(raw, source, nodeKey, path, occurrencesToTop, withAncestor(ancestorMaterialCodes, normalizedCode), output);
        return;
      }
      throw invalid(BOM_GAP, "图库结构节点没有下级：" + source.drawingCode());
    }

    ElectronicDrawingU9SubBomPort.SubBomQuery query =
        new ElectronicDrawingU9SubBomPort.SubBomQuery(
            command.oaNo(), command.oaFormItemId(), material.materialCode(),
            command.periodMonth(), command.priceOrgCode(), command.materialOrganizationCode(),
            command.businessUnitType(), command.bomPurpose(), command.effectiveDate());
    ElectronicDrawingU9SubBomPort.SubBomResult result = u9SubBomPort.query(query);
    stats.u9QueryCount++;
    if (result == null || result.status() == null) {
      throw invalid(U9_QUERY_BLOCKED,
          "制造节点 U9 子 BOM 查询返回空结果：" + material.materialCode());
    }
    switch (result.status()) {
      case AVAILABLE -> {
        validateAvailableResult(command, material.materialCode(), result);
        Set<String> nextAncestors = withAncestor(ancestorMaterialCodes, normalizedCode);
        attachU9Tree(result.nodes(), command.materialOrganizationCode(), source, nodeKey, path, toTop,
            nextAncestors, output, stats);
      }
      case NOT_FOUND -> {
        var savedRaw = command.manufacturingRawNodes().get(source.sourceNodeId());
        if ((nature == Nature.MANUFACTURE || nature == Nature.OUTSOURCE) && savedRaw != null) {
          attachTechnicalRaw(savedRaw, source, nodeKey, path, occurrencesToTop, withAncestor(ancestorMaterialCodes, normalizedCode), output);
          return;
        }
        throw invalid(BOM_GAP,
            "制造/委外/虚拟件既无 U9 子 BOM，也无电子图库下级：" + material.materialCode());
      }
      case MULTIPLE -> throw invalid(U9_QUERY_BLOCKED,
          "制造节点存在多个当前有效 U9 子 BOM：" + material.materialCode());
      case ORGANIZATION_MISMATCH -> throw invalid(U9_QUERY_BLOCKED,
          "制造节点 U9 子 BOM 组织不一致：" + material.materialCode());
      case TIMEOUT, ERROR -> throw invalid(U9_QUERY_BLOCKED,
          "制造节点 U9 子 BOM 查询失败，不能降级使用电子图库分支："
              + material.materialCode());
    }
  }

  private void attachTechnicalRaw(ManufacturingRawNode source, ElectronicNode parent, String parentKey,
      String parentPath, BigDecimal parentQtyToTop, Set<String> ancestors, List<Node> output) {
    MaterialSnapshot material = source.material();
    if (ancestors.contains(normalizeCode(material.materialCode()))) throw invalid(STRUCTURE_INVALID, "补录原材料不能形成循环料号");
    String key = "TECH:" + source.technicalVersionId() + ":" + source.itemKey();
    String path = checkedPath(parentPath + key + "/");
    output.add(new Node(key, parentKey, level(path), material.materialCode(), material.materialName(),
        material.materialSpec(), material.materialModel(), material.drawingNo(), material.shapeAttr(),
        material.mainCategoryCode(), material.sourceCategory(), material.costElementCode(), null, null,
        source.quantityPerParent(), parentQtyToTop.multiply(source.quantityPerParent()), ONE,
        material.unit(), path, 1, SOURCE_TECHNICAL_RAW, parent.sourceNodeId(), null, null, SOURCE_TECHNICAL_RAW));
  }

  public static BigDecimal electronicQuantity(ElectronicNode source) {
    BigDecimal pieces = positive(source.quantity(), "电子图库节点数量");
    if (text(source.quantityUnit()) != null) {
      if (!source.quantityUnit().trim().equalsIgnoreCase(required(source.material().unit(), "料品用量单位")))
        throw invalid(BOM_GAP, "财务修正用量单位与料品档案不一致：" + source.material().materialCode());
      return pieces;
    }
    return pieces.multiply(quantityPerPiece(source));
  }

  /** 只换算一件，供图库组树和上传明细共用。已确认的发料量由调用方直接使用。 */
  public static BigDecimal quantityPerPiece(ElectronicNode source) {
    String unit = weightUnit(required(source.material().unit(), "电子图库节点单位"));
    if (unit == null) return BigDecimal.ONE;
    BigDecimal weight = source.referenceWeight();
    if (weight == null || weight.signum() <= 0) {
      throw invalid(BOM_GAP, "电子图库按重量计价的物料缺少有效单重：" + source.drawingCode());
    }
    String weightUnit = text(source.referenceWeightUnit());
    if (weightUnit == null) {
      throw invalid(BOM_GAP, "电子图库物料单重缺少单位：" + source.drawingCode());
    }
    BigDecimal grams = switch (weightUnit(weightUnit)) {
      case "g" -> weight;
      case "kg" -> weight.movePointRight(3);
      case null, default -> throw invalid(BOM_GAP, "电子图库物料单重单位无法换算：" + source.drawingCode());
    };
    // 图库数量是件数；只有按重量管理的料品才换成其采购/核算单位。
    // 图库后代仍按部件件数展开，U9 子 BOM 则按转换后的母件计量单位展开。
    return "kg".equals(unit) ? grams.movePointLeft(3) : grams;
  }

  public static String weightUnit(String value) {
    if (value == null) return null;
    return switch (value.trim().toLowerCase(Locale.ROOT)) {
      case "g", "克" -> "g";
      case "kg", "千克", "公斤" -> "kg";
      default -> null;
    };
  }

  private void attachU9Tree(
      List<ElectronicDrawingU9SubBomPort.U9Node> sourceNodes,
      String materialOrganizationCode,
      ElectronicNode anchor,
      String anchorKey,
      String anchorPath,
      BigDecimal anchorQtyToTop,
      Set<String> ancestorMaterialCodes,
      List<Node> output,
      ComposeStats stats) {
    U9Tree tree = validateU9Tree(sourceNodes);
    for (ElectronicDrawingU9SubBomPort.U9Node root : tree.roots()) {
      attachU9Node(tree, root, materialOrganizationCode, anchor, anchorKey, anchorPath, anchorQtyToTop,
          ancestorMaterialCodes, output, stats);
    }
  }

  private void attachU9Node(
      U9Tree tree,
      ElectronicDrawingU9SubBomPort.U9Node source,
      String materialOrganizationCode,
      ElectronicNode anchor,
      String parentKey,
      String parentPath,
      BigDecimal parentQtyToTop,
      Set<String> ancestorMaterialCodes,
      List<Node> output,
      ComposeStats stats) {
    String code = required(source.materialCode(), "U9 子 BOM 料号");
    String normalizedCode = normalizeCode(code);
    if (ancestorMaterialCodes.contains(normalizedCode)) {
      throw invalid(STRUCTURE_INVALID, "U9 子 BOM 存在循环料号：" + code);
    }
    BigDecimal sourceQty = positive(source.qtyPerParent(), "U9 子 BOM 数量");
    BigDecimal baseQty = source.parentBaseQty() == null
        ? ONE : positive(source.parentBaseQty(), "U9 子 BOM 母件底数");
    BigDecimal relative = sourceQty.divide(baseQty, DIVISION_SCALE, RoundingMode.HALF_UP)
        .stripTrailingZeros();
    BigDecimal toTop = parentQtyToTop.multiply(relative);
    String sourceIdentity = sourceIdentity(source);
    String nodeKey = "ED:" + anchor.sourceNodeId() + "/" + sourceIdentity;
    String path = checkedPath(parentPath + sourceIdentity + "/");
    List<ElectronicDrawingU9SubBomPort.U9Node> children =
        tree.children().getOrDefault(source.nodeKey(), List.of());
    Nature nature = Nature.parse(source.shapeAttr());
    if (nature == Nature.PURCHASE && !children.isEmpty()) {
      throw invalid(STRUCTURE_INVALID, "U9 采购件不能有子级：" + code);
    }
    // 包装母件由现有包装流程检查下级、补录并汇总成本；U9 原始树可能只带母件。
    // 保留母件身份和用量，不能在图库组树阶段误判为制造件缺原材料，也不能丢弃包装成本。
    boolean packageParent = nature == Nature.VIRTUAL
        && packageComponents.isPackageComponent(code, materialOrganizationCode);
    if (nature != Nature.PURCHASE && !packageParent && children.isEmpty()) {
      throw invalid(BOM_GAP, "U9 制造/委外/虚拟件没有子级：" + code);
    }
    output.add(new Node(
        nodeKey, parentKey, level(path), code, text(source.materialName()),
        text(source.materialSpec()), text(source.materialModel()), anchor.drawingCode(),
        required(source.shapeAttr(), "U9 子 BOM 物料形态"), text(source.mainCategoryCode()),
        text(source.sourceCategory()), text(source.costElementCode()),
        text(source.bomPurpose()), text(source.bomVersion()), sourceQty, toTop, baseQty,
        required(source.unit(), "U9 子 BOM 单位"), path,
        source.sortSeq() == null ? Integer.MAX_VALUE : source.sortSeq(),
        SOURCE_U9_EXPANDED, anchor.sourceNodeId(), source.sourceRawHierarchyId(),
        source.sourceU9BomId(), MAPPING_U9_EXPANDED));
    if (nature == Nature.PURCHASE) {
      stats.u9PurchaseLeaves++;
      return;
    }
    Set<String> nextAncestors = withAncestor(ancestorMaterialCodes, normalizedCode);
    for (ElectronicDrawingU9SubBomPort.U9Node child : children) {
      attachU9Node(tree, child, materialOrganizationCode, anchor, nodeKey, path, toTop,
          nextAncestors, output, stats);
    }
  }

  private ValidCommand validate(AssembleCommand command,boolean temporary) {
    if (command == null || command.oaFormItemId() == null || command.oaFormItemId() <= 0) {
      throw invalid(COMMAND_INVALID, "报价产品行不能为空");
    }
    // 顶层是本报价的结构根，不直接参与材料取价。缺档案属性不阻断已明确子件的检查。
    MaterialSnapshot root = validateRoot(command.rootMaterial());
    Nature rootNature = text(root.shapeAttr()) == null ? null : Nature.parse(root.shapeAttr());
    if (rootNature == Nature.PURCHASE) {
      throw invalid(STRUCTURE_INVALID, "电子图库顶层产品不能是采购件");
    }
    List<ElectronicNode> nodes = command.electronicNodes() == null
        ? List.of() : List.copyOf(command.electronicNodes());
    if (nodes.isEmpty()) throw invalid(COMMAND_INVALID, "电子图库源节点不能为空");
    for (ElectronicNode node : nodes) {
      if (node == null || node.sourceNodeId() == null || node.sourceNodeId() <= 0
          || node.sourceRowNo() == null || node.sourceRowNo() <= 0
          || text(node.sourceSequence()) == null || text(node.drawingCode()) == null) {
        throw invalid(COMMAND_INVALID, "电子图库源节点身份、源行和图号不能为空");
      }
      positive(node.quantity(), "电子图库节点数量");
    }
    Map<Long, ManufacturingRawNode> rawByParent = new LinkedHashMap<>();
    for (var raw : command.manufacturingRawNodes()) {
      if (raw == null || raw.technicalVersionId() == null || (raw.technicalVersionId() < 0 || !temporary && raw.technicalVersionId() == 0)
          || text(raw.itemKey()) == null || raw.itemKey().contains("/") || raw.parentSourceNodeId() == null
          || rawByParent.putIfAbsent(raw.parentSourceNodeId(), raw) != null) {
        throw invalid(COMMAND_INVALID, "补录原材料缺少稳定身份或同一制造件存在多条原料");
      }
      var parent = nodes.stream().filter(node -> Objects.equals(node.sourceNodeId(), raw.parentSourceNodeId())).findFirst()
          .orElseThrow(() -> invalid(STRUCTURE_INVALID, "补录原材料不属于当前图库源节点"));
      if (parent.material() == null || !same(parent.material().materialCode(), raw.parentMaterialCode())) throw invalid(STRUCTURE_INVALID, "补录制造件核算身份已变化");
      validateMaterial(raw.material(), "补录原材料");
      if (Nature.parse(raw.material().shapeAttr()) != Nature.PURCHASE) throw invalid(STRUCTURE_INVALID, "补录原材料必须为采购件");
      positive(raw.quantityPerParent(), "补录原材料用量");
    }
    return new ValidCommand(
        required(command.oaNo(), "报价单号"), command.oaFormItemId(), root,
        required(command.periodMonth(), "核算月份"), required(command.priceOrgCode(), "报价组织"),
        required(command.materialOrganizationCode(), "物料组织"),
        required(command.businessUnitType(), "业务单元"), text(command.bomPurpose()),
        Objects.requireNonNull(command.effectiveDate(), "BOM 生效日期不能为空"), nodes, Map.copyOf(rawByParent));
  }

  private EdTree validateElectronicTree(List<ElectronicNode> nodes) {
    Map<Long, ElectronicNode> byId = new LinkedHashMap<>();
    Map<String, ElectronicNode> bySequence = new LinkedHashMap<>();
    for (ElectronicNode node : nodes) {
      if (byId.put(node.sourceNodeId(), node) != null) {
        throw invalid(STRUCTURE_INVALID, "电子图库存在重复源节点ID：" + node.sourceNodeId());
      }
      if (bySequence.put(node.sourceSequence(), node) != null) {
        throw invalid(STRUCTURE_INVALID, "电子图库存在重复序号：" + node.sourceSequence());
      }
    }
    Map<String, List<ElectronicNode>> children = new LinkedHashMap<>();
    List<ElectronicNode> roots = new ArrayList<>();
    for (ElectronicNode node : nodes) {
      String parent = text(node.parentSourceSequence());
      if (parent == null) {
        roots.add(node);
      } else {
        if (!bySequence.containsKey(parent)) {
          throw invalid(STRUCTURE_INVALID, "电子图库存在孤儿节点：" + node.sourceSequence());
        }
        children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(node);
      }
    }
    if (roots.isEmpty()) throw invalid(STRUCTURE_INVALID, "电子图库没有一级节点");
    Comparator<ElectronicNode> comparator = Comparator
        .comparing(ElectronicNode::sourceRowNo)
        .thenComparing(ElectronicNode::sourceSequence);
    roots.sort(comparator);
    children.values().forEach(rows -> rows.sort(comparator));
    Set<String> visited = new HashSet<>();
    Set<String> visiting = new HashSet<>();
    for (ElectronicNode root : roots) detectEdCycle(root, children, visiting, visited);
    if (visited.size() != nodes.size()) {
      throw invalid(STRUCTURE_INVALID, "电子图库存在循环或未连通节点");
    }
    return new EdTree(List.copyOf(roots), immutableChildren(children));
  }

  private U9Tree validateU9Tree(List<ElectronicDrawingU9SubBomPort.U9Node> nodes) {
    if (nodes == null || nodes.isEmpty()) {
      throw invalid(BOM_GAP, "U9 返回 AVAILABLE 但子 BOM 为空");
    }
    Map<String, ElectronicDrawingU9SubBomPort.U9Node> byKey = new LinkedHashMap<>();
    Set<String> sourceIdentities = new HashSet<>();
    for (ElectronicDrawingU9SubBomPort.U9Node node : nodes) {
      if (node == null || text(node.nodeKey()) == null) {
        throw invalid(STRUCTURE_INVALID, "U9 子 BOM 缺少稳定节点键");
      }
      String sourceIdentity = sourceIdentity(node);
      if (byKey.put(node.nodeKey(), node) != null || !sourceIdentities.add(sourceIdentity)) {
        throw invalid(STRUCTURE_INVALID, "U9 子 BOM 存在重复节点");
      }
      positive(node.qtyPerParent(), "U9 子 BOM 数量");
      if (node.parentBaseQty() != null) positive(node.parentBaseQty(), "U9 子 BOM 母件底数");
      required(node.unit(), "U9 子 BOM 单位");
      Nature.parse(node.shapeAttr());
    }
    Map<String, List<ElectronicDrawingU9SubBomPort.U9Node>> children = new LinkedHashMap<>();
    List<ElectronicDrawingU9SubBomPort.U9Node> roots = new ArrayList<>();
    for (ElectronicDrawingU9SubBomPort.U9Node node : nodes) {
      String parent = text(node.parentNodeKey());
      if (parent == null) {
        roots.add(node);
      } else {
        if (!byKey.containsKey(parent)) {
          throw invalid(STRUCTURE_INVALID, "U9 子 BOM 存在孤儿节点：" + node.nodeKey());
        }
        children.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(node);
      }
    }
    if (roots.isEmpty()) throw invalid(STRUCTURE_INVALID, "U9 子 BOM 没有直接子件");
    Comparator<ElectronicDrawingU9SubBomPort.U9Node> comparator = Comparator
        .comparing((ElectronicDrawingU9SubBomPort.U9Node node) ->
            node.sortSeq() == null ? Integer.MAX_VALUE : node.sortSeq())
        .thenComparing(ElectronicDrawingU9SubBomPort.U9Node::nodeKey);
    roots.sort(comparator);
    children.values().forEach(rows -> rows.sort(comparator));
    Set<String> visited = new HashSet<>();
    Set<String> visiting = new HashSet<>();
    for (ElectronicDrawingU9SubBomPort.U9Node root : roots) {
      detectU9Cycle(root, children, visiting, visited);
    }
    if (visited.size() != nodes.size()) {
      throw invalid(STRUCTURE_INVALID, "U9 子 BOM 存在循环或未连通节点");
    }
    for (var entry : children.entrySet()) {
      Set<String> childCodes = new HashSet<>();
      for (ElectronicDrawingU9SubBomPort.U9Node child : entry.getValue()) {
        if (!childCodes.add(normalizeCode(child.materialCode()))) {
          throw invalid(STRUCTURE_INVALID, "U9 同一父件下存在重复物料：" + child.materialCode());
        }
      }
    }
    return new U9Tree(List.copyOf(roots), immutableU9Children(children));
  }

  private static String sourceIdentity(ElectronicDrawingU9SubBomPort.U9Node node) {
    String key = node.nodeKey();
    if (key != null && !key.isBlank() && !key.contains("/")) {
      return key;
    }
    throw invalid(STRUCTURE_INVALID, "U9 子 BOM 缺少稳定业务行键");
  }

  private void validateAvailableResult(
      ValidCommand command,
      String materialCode,
      ElectronicDrawingU9SubBomPort.SubBomResult result) {
    if (!same(materialCode, result.parentMaterialCode())) {
      throw invalid(U9_QUERY_BLOCKED, "U9 子 BOM 返回了其他父件");
    }
    if (!same(command.priceOrgCode(), result.priceOrgCode())
        || !same(command.materialOrganizationCode(), result.materialOrganizationCode())) {
      throw invalid(U9_QUERY_BLOCKED, "U9 子 BOM 返回组织与任务不一致");
    }
  }

  private void validateFinalTree(List<Node> nodes, String materialOrganizationCode) {
    Map<String, Node> byKey = nodes.stream().collect(Collectors.toMap(Node::nodeKey,
        Function.identity(), (first, ignored) -> {
          throw invalid(STRUCTURE_INVALID, "混合 BOM 存在重复节点键");
        }, LinkedHashMap::new));
    Map<String, List<Node>> children = nodes.stream().filter(node -> node.parentNodeKey() != null)
        .collect(Collectors.groupingBy(Node::parentNodeKey));
    for (Node node : nodes) {
      if (node.parentNodeKey() != null && !byKey.containsKey(node.parentNodeKey())) {
        throw invalid(STRUCTURE_INVALID, "混合 BOM 存在孤儿节点：" + node.nodeKey());
      }
      List<Node> childRows = children.getOrDefault(node.nodeKey(), List.of());
      if (node.level() == 0) {
        if (childRows.isEmpty()) throw invalid(BOM_GAP, "产品结构根没有可用下级");
        positive(node.qtyPerParent(), "结构根相对用量");
        positive(node.qtyPerTop(), "结构根累计用量");
        continue;
      }
      Nature nature = Nature.parse(node.shapeAttr());
      if (node.level() > 0 && nature == Nature.PURCHASE && !childRows.isEmpty()) {
        throw invalid(STRUCTURE_INVALID, "混合 BOM 采购件存在子级：" + node.materialCode());
      }
      if (nature != Nature.PURCHASE && childRows.isEmpty()
          && !(nature == Nature.VIRTUAL
              && packageComponents.isPackageComponent(node.materialCode(), materialOrganizationCode))) {
        throw invalid(BOM_GAP, "混合 BOM 制造/委外/虚拟件没有子级：" + node.materialCode());
      }
      positive(node.qtyPerParent(), "混合 BOM 相对用量");
      positive(node.qtyPerTop(), "混合 BOM 累计用量");
      required(node.unit(), "混合 BOM 单位");
    }
    // 同一父件的不同来源节点可以使用同一料号，数量和路径各自保留。
    // 重复由 nodeKey 校验，循环由祖先料号校验，不能按兄弟料号去重。
  }

  private static MaterialSnapshot validateRoot(MaterialSnapshot root) {
    if (root == null) throw invalid(COMMAND_INVALID, "报价产品身份不能为空");
    if (text(root.shapeAttr()) != null) Nature.parse(root.shapeAttr());
    return new MaterialSnapshot(required(root.materialCode(), "报价产品标识"), text(root.materialName()),
        text(root.materialSpec()), text(root.materialModel()), text(root.drawingNo()),
        text(root.shapeAttr()), text(root.mainCategoryCode()), text(root.sourceCategory()),
        text(root.costElementCode()), text(root.unit()));
  }

  private static MaterialSnapshot validateMaterial(MaterialSnapshot material, String label) {
    if (material == null) throw invalid(COMMAND_INVALID, label + "料品档案不能为空");
    MaterialSnapshot normalized = new MaterialSnapshot(
        required(material.materialCode(), label + "料号"), text(material.materialName()),
        text(material.materialSpec()), text(material.materialModel()), text(material.drawingNo()),
        required(material.shapeAttr(), label + "物料形态"), text(material.mainCategoryCode()),
        text(material.sourceCategory()), text(material.costElementCode()),
        required(material.unit(), label + "单位"));
    Nature.parse(normalized.shapeAttr());
    return normalized;
  }

  private static void detectEdCycle(
      ElectronicNode node,
      Map<String, List<ElectronicNode>> children,
      Set<String> visiting,
      Set<String> visited) {
    if (!visiting.add(node.sourceSequence())) {
      throw invalid(STRUCTURE_INVALID, "电子图库存在循环序号：" + node.sourceSequence());
    }
    for (ElectronicNode child : children.getOrDefault(node.sourceSequence(), List.of())) {
      detectEdCycle(child, children, visiting, visited);
    }
    visiting.remove(node.sourceSequence());
    visited.add(node.sourceSequence());
  }

  private static void detectU9Cycle(
      ElectronicDrawingU9SubBomPort.U9Node node,
      Map<String, List<ElectronicDrawingU9SubBomPort.U9Node>> children,
      Set<String> visiting,
      Set<String> visited) {
    if (!visiting.add(node.nodeKey())) {
      throw invalid(STRUCTURE_INVALID, "U9 子 BOM 存在循环节点：" + node.nodeKey());
    }
    for (ElectronicDrawingU9SubBomPort.U9Node child
        : children.getOrDefault(node.nodeKey(), List.of())) {
      detectU9Cycle(child, children, visiting, visited);
    }
    visiting.remove(node.nodeKey());
    visited.add(node.nodeKey());
  }

  private static Set<String> withAncestor(Set<String> ancestors, String code) {
    Set<String> result = new LinkedHashSet<>(ancestors);
    result.add(code);
    return result;
  }

  private static Map<String, List<ElectronicNode>> immutableChildren(
      Map<String, List<ElectronicNode>> source) {
    Map<String, List<ElectronicNode>> result = new LinkedHashMap<>();
    source.forEach((key, value) -> result.put(key, List.copyOf(value)));
    return Map.copyOf(result);
  }

  private static Map<String, List<ElectronicDrawingU9SubBomPort.U9Node>> immutableU9Children(
      Map<String, List<ElectronicDrawingU9SubBomPort.U9Node>> source) {
    Map<String, List<ElectronicDrawingU9SubBomPort.U9Node>> result = new LinkedHashMap<>();
    source.forEach((key, value) -> result.put(key, List.copyOf(value)));
    return Map.copyOf(result);
  }

  private static String fingerprint(List<Node> nodes) {
    String canonical = nodes.stream().map(node -> String.join("|",
        node.nodeKey(), nullText(node.parentNodeKey()), String.valueOf(node.level()),
        node.materialCode(), nullText(node.materialName()), nullText(node.materialSpec()),
        nullText(node.materialModel()), nullText(node.drawingNo()), node.shapeAttr(),
        nullText(node.mainCategoryCode()), nullText(node.sourceCategory()),
        nullText(node.costElementCode()), nullText(node.bomPurpose()), nullText(node.bomVersion()),
        decimal(node.qtyPerParent()), decimal(node.qtyPerTop()), decimal(node.parentBaseQty()),
        node.unit(), node.path(), String.valueOf(node.sortSeq()), node.nodeSourceType(),
        String.valueOf(node.sourceElectronicNodeId()),
        nullText(node.mappingStatus()))).collect(Collectors.joining("\n"));
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(canonical.getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("JVM 不支持 SHA-256", exception);
    }
  }

  private static String checkedPath(String path) {
    if (path.length() > 1024) throw invalid(STRUCTURE_INVALID, "混合 BOM 路径超过 1024 字符");
    return path;
  }

  private static int level(String path) {
    int separators = 0;
    for (int index = 0; index < path.length(); index++) {
      if (path.charAt(index) == '/') separators++;
    }
    return Math.max(0, separators - 2);
  }

  private static BigDecimal positive(BigDecimal value, String label) {
    if (value == null || value.signum() <= 0) {
      throw invalid(STRUCTURE_INVALID, label + "必须大于0");
    }
    return value.stripTrailingZeros();
  }

  private static boolean same(String left, String right) {
    String a = text(left);
    String b = text(right);
    return a != null && b != null && a.equalsIgnoreCase(b);
  }

  private static String required(String value, String label) {
    String normalized = text(value);
    if (normalized == null) throw invalid(COMMAND_INVALID, label + "不能为空");
    return normalized;
  }

  private static String normalizeCode(String value) {
    return required(value, "料号").toUpperCase(Locale.ROOT);
  }

  private static String text(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static String nullText(String value) {
    return value == null ? "" : value;
  }

  private static String decimal(BigDecimal value) {
    return value == null ? "" : value.stripTrailingZeros().toPlainString();
  }

  private static ElectronicDrawingHybridBomException invalid(String code, String message) {
    return new ElectronicDrawingHybridBomValidationException(code, message);
  }

  public enum Nature {
    PURCHASE,
    MANUFACTURE,
    OUTSOURCE,
    VIRTUAL;

    public static Nature parse(String value) {
      String normalized = required(value, "物料形态");
      Nature nature = identify(normalized);
      if (nature == null) throw invalid(STRUCTURE_INVALID, "无法识别物料形态：" + normalized);
      return nature;
    }

    static Nature identify(String normalized) {
      if (normalized == null) return null;
      String upper = normalized.toUpperCase(Locale.ROOT);
      if (upper.contains("PURCHASE") || normalized.contains("采购")) return PURCHASE;
      if (upper.contains("OUTSOURCE") || normalized.contains("委外")) return OUTSOURCE;
      if (upper.contains("VIRTUAL") || upper.contains("PACKAGE")
          || normalized.contains("虚拟") || normalized.contains("包装")) return VIRTUAL;
      if (upper.contains("MANUFACT") || normalized.contains("制造")
          || normalized.contains("自制")) return MANUFACTURE;
      return null;
    }
  }

  public record AssembleCommand(
      String oaNo,
      Long oaFormItemId,
      MaterialSnapshot rootMaterial,
      String periodMonth,
      String priceOrgCode,
      String materialOrganizationCode,
      String businessUnitType,
      String bomPurpose,
      LocalDate effectiveDate,
      List<ElectronicNode> electronicNodes,
      List<ManufacturingRawNode> manufacturingRawNodes) {

    public AssembleCommand {
      electronicNodes = electronicNodes == null ? List.of() : List.copyOf(electronicNodes);
      manufacturingRawNodes = manufacturingRawNodes == null ? List.of() : List.copyOf(manufacturingRawNodes);
    }
  }

  public record ManufacturingRawNode(Long technicalVersionId, String itemKey, Long parentSourceNodeId,
      String parentMaterialCode, MaterialSnapshot material, BigDecimal quantityPerParent) {}

  public record ElectronicNode(
      Long sourceNodeId,
      Integer sourceRowNo,
      String sourceSequence,
      String parentSourceSequence,
      String drawingCode,
      String sourceName,
      BigDecimal quantity,
      BigDecimal referenceWeight,
      String referenceWeightUnit,
      String matchStatus,
      MaterialSnapshot material,
      Nature effectiveNature,
      String quantityUnit,
      ElectronicDrawingU9SubBomPort.SubBomResult selectedU9) {
    public ElectronicNode(Long sourceNodeId, Integer sourceRowNo, String sourceSequence,
        String parentSourceSequence, String drawingCode, String sourceName, BigDecimal quantity,
        BigDecimal referenceWeight, String referenceWeightUnit, String matchStatus,
        MaterialSnapshot material, Nature effectiveNature, String quantityUnit) {
      this(sourceNodeId, sourceRowNo, sourceSequence, parentSourceSequence, drawingCode, sourceName,
          quantity, referenceWeight, referenceWeightUnit, matchStatus, material, effectiveNature, quantityUnit, null);
    }
    public ElectronicNode(Long sourceNodeId, Integer sourceRowNo, String sourceSequence,
        String parentSourceSequence, String drawingCode, String sourceName, BigDecimal quantity,
        BigDecimal referenceWeight, String referenceWeightUnit, String matchStatus,
        MaterialSnapshot material, Nature effectiveNature) {
      this(sourceNodeId, sourceRowNo, sourceSequence, parentSourceSequence, drawingCode, sourceName,
          quantity, referenceWeight, referenceWeightUnit, matchStatus, material, effectiveNature, null);
    }
  }

  public record MaterialSnapshot(
      String materialCode,
      String materialName,
      String materialSpec,
      String materialModel,
      String drawingNo,
      String shapeAttr,
      String mainCategoryCode,
      String sourceCategory,
      String costElementCode,
      String unit) {}

  public record Node(
      String nodeKey,
      String parentNodeKey,
      int level,
      String materialCode,
      String materialName,
      String materialSpec,
      String materialModel,
      String drawingNo,
      String shapeAttr,
      String mainCategoryCode,
      String sourceCategory,
      String costElementCode,
      String bomPurpose,
      String bomVersion,
      BigDecimal qtyPerParent,
      BigDecimal qtyPerTop,
      BigDecimal parentBaseQty,
      String unit,
      String path,
      Integer sortSeq,
      String nodeSourceType,
      Long sourceElectronicNodeId,
      Long sourceRawHierarchyId,
      Long sourceU9BomId,
      String mappingStatus) {}

  public record HybridBom(
      List<Node> nodes,
      String compositionFingerprint,
      int u9PurchaseLeafCount,
      int electronicDrawingPurchaseLeafCount,
      int u9QueryCount) {

    public HybridBom {
      nodes = nodes == null ? List.of() : List.copyOf(nodes);
    }

    public int quotationLeafCount() {
      return (int) nodes.stream().filter(node -> node.level() > 0).filter(node -> Nature.parse(node.shapeAttr()) == Nature.PURCHASE).count();
    }
  }

  private record ValidCommand(
      String oaNo,
      Long oaFormItemId,
      MaterialSnapshot rootMaterial,
      String periodMonth,
      String priceOrgCode,
      String materialOrganizationCode,
      String businessUnitType,
      String bomPurpose,
      LocalDate effectiveDate,
      List<ElectronicNode> electronicNodes,
      Map<Long, ManufacturingRawNode> manufacturingRawNodes) {}

  private record EdTree(
      List<ElectronicNode> roots, Map<String, List<ElectronicNode>> children) {}

  private record U9Tree(
      List<ElectronicDrawingU9SubBomPort.U9Node> roots,
      Map<String, List<ElectronicDrawingU9SubBomPort.U9Node>> children) {}

  private static final class ComposeStats {
    private int u9PurchaseLeaves;
    private int electronicPurchaseLeaves;
    private int u9QueryCount;
  }
}
