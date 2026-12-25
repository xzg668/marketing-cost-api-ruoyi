package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import com.sanhua.marketingcost.service.BomSettlementRuleQueryService;
import com.sanhua.marketingcost.service.PackageComponentIdentifyService;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomPolicyActionResolver;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomShapeDecision;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.ElectronicNode;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.MaterialSnapshot;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.SubBomQuery;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.SubBomResult;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.U9Node;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeRequest;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeResolver;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeSource;
import com.sanhua.marketingcost.service.materialshape.SupplierRatioShapeResolver;
import com.sanhua.marketingcost.service.rule.BomRuleNodeContext;
import com.sanhua.marketingcost.service.rule.BomRuleMaterialAttributeResolver;
import com.sanhua.marketingcost.service.rule.BomSettlementRuleMatcher;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.time.LocalDate;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** 财务料号确认、制造缺口检查和组树共用的图库可达范围；原始来源节点始终保留。 */
@Service
public class ElectronicDrawingBomScope {
  public static final String DRAWING_NODE = "E_DRAWING_NODE";
  private static final Pattern DRAWING_SPACES = Pattern.compile("(?U)\\s+|\\\\[rn]");
  public enum State { PURCHASE, U9_READY, DRAWING_READY, MISSING_RAW, SUPPLY_NEEDED, RECIPE_NEEDED, WAIT_FINANCE, EXCLUDED, ERROR }
  public record Branch(ElectronicDrawingSourceNode source, MaterialSnapshot material,
      State state, String message, SubBomResult subBom) {}
  public record Plan(List<ElectronicNode> nodes, Map<Long, Branch> branches, Set<Long> pendingIds,
      Map<Long, DrawingPurchaseUsage.Basis> purchaseUsage) {
    public Plan(List<ElectronicNode> nodes, Map<Long, Branch> branches, Set<Long> pendingIds) {
      this(nodes, branches, pendingIds, Map.of());
    }
  }

  private final ElectronicDrawingU9UsageMapper usage;
  private final MaterialMasterRawMapper materials;
  private final ElectronicDrawingU9SubBomPort u9;
  private final MaterialQuoteShapeResolver shapes;
  private final SupplierRatioShapeResolver suppliers;
  private final EffectiveBomPolicyActionResolver actions;
  private final BomSettlementRuleQueryService rules;
  private final BomSettlementRuleMatcher matcher;
  private final BomRuleMaterialAttributeResolver attributes;
  private final PackageComponentIdentifyService packageComponents;

  public ElectronicDrawingBomScope(MaterialMasterRawMapper materials, ElectronicDrawingU9SubBomPort u9,
      MaterialQuoteShapeResolver shapes, SupplierRatioShapeResolver suppliers,
      EffectiveBomPolicyActionResolver actions, BomSettlementRuleQueryService rules,
      BomSettlementRuleMatcher matcher, BomRuleMaterialAttributeResolver attributes,
      ElectronicDrawingU9UsageMapper usage,
      PackageComponentIdentifyService packageComponents) {
    this.usage = usage;
    this.packageComponents = packageComponents;
    this.materials = materials; this.u9 = u9; this.shapes = shapes; this.suppliers = suppliers;
    this.actions = actions; this.rules = rules; this.matcher = matcher; this.attributes = attributes;
  }

  /** 已发布树依旧只读，只补充采购数量的展示依据，不重查已采用的制造件下级。 */
  public Map<Long, DrawingPurchaseUsage.Basis> adoptedPurchases(
      ElectronicDrawingWorkContext context, List<ElectronicDrawingSourceNode> rows) {
    var parents = new LinkedHashMap<String, String>();
    for (var row : rows) parents.put(row.getSourceSequence(), row.getResolvedMaterialCode());
    var purchases = rows.stream().filter(row -> "TECH_PURCHASE".equals(row.getMatchStatus())
        && parents.get(row.getParentSourceSequence()) != null && row.getQuantityUnit() == null).toList();
    var codes = purchases.stream().map(row -> parents.get(row.getParentSourceSequence())).collect(Collectors.toSet());
    var issues = DrawingPurchaseUsage.issues(usage, codes, context.priceOrgCode(),
        context.materialOrgCode(), CostPricingPeriodUtils.currentPricingDate());
    var result = new LinkedHashMap<Long, DrawingPurchaseUsage.Basis>();
    for (var row : purchases) {
      var match = DrawingPurchaseUsage.match(row, row.getResolvedMaterialCode(),
          issues.get(parents.get(row.getParentSourceSequence())));
      if (match != null) result.put(row.getId(), match.basis());
    }
    return result;
  }

  public Plan inspect(ElectronicDrawingWorkContext context, List<ElectronicDrawingSourceNode> rows,
      LocalDate date) {
    return inspect(context, rows, date, Source.GALLERY);
  }

  public enum Source { GALLERY, TECHNICAL_UPLOAD }

  public Plan inspect(ElectronicDrawingWorkContext context, List<ElectronicDrawingSourceNode> rows,
      LocalDate date, Source source) {
    var bySequence = new LinkedHashMap<String, ElectronicDrawingSourceNode>();
    var ids = new HashSet<Long>();
    var valveAssemblySequences = new HashSet<String>();
    for (var row : rows) {
      if (row.getId() == null || !ids.add(row.getId()) || row.getSourceSequence() == null
          || bySequence.putIfAbsent(row.getSourceSequence(), row) != null)
        throw new IllegalArgumentException("图库来源节点身份缺失或重复");
      if (isValveBodyAssembly(row)) valveAssemblySequences.add(row.getSourceSequence());
    }
    var branches = new LinkedHashMap<Long, Branch>();
    var children = new LinkedHashMap<String, List<ElectronicDrawingSourceNode>>();
    var roots = new ArrayList<ElectronicDrawingSourceNode>();
    var codes = new LinkedHashSet<String>();
    for (var row : rows) {
      var seen = new HashSet<String>();
      boolean excluded = false;
      for (var current = row; current != null;) {
        if (!seen.add(current.getSourceSequence())) throw new IllegalArgumentException("图库存在循环父子关系");
        if (valveAssemblySequences.contains(current.getSourceSequence())) excluded = true;
        String parent = text(current.getParentSourceSequence());
        if (parent == null) break;
        current = bySequence.get(parent);
        if (current == null) throw new IllegalArgumentException("图库存在未找到父节点的明细");
      }
      // 总成行可能匹配成品自身。保留原图证据，在建立核算父子关系和展开 U9 之前排除该分支。
      if (excluded) {
        branches.put(row.getId(), new Branch(row, null, State.EXCLUDED, "图库阀体总成不参与成本核算", null));
        continue;
      }
      if (text(row.getResolvedMaterialCode()) != null) codes.add(row.getResolvedMaterialCode());
      if (text(row.getParentSourceSequence()) == null) roots.add(row);
      else children.computeIfAbsent(row.getParentSourceSequence(), ignored -> new ArrayList<>()).add(row);
    }
    if (roots.isEmpty() && !valveAssemblySequences.isEmpty())
      throw new IllegalArgumentException("电子图库排除阀体总成后没有可核算的明细，请核对图纸");
    if (roots.isEmpty()) throw new IllegalArgumentException("图库明细缺少根节点");
    var catalog = codes.isEmpty() ? Map.<String, List<MaterialMasterRaw>>of()
        : materials.selectByLatestBatchAndCodes(codes, null, context.materialOrgCode()).stream()
            .collect(Collectors.groupingBy(row -> row.getMaterialCode().toUpperCase(java.util.Locale.ROOT)));
    var requests = catalog.values().stream().filter(found -> found.size() == 1).map(found -> {
      var raw = found.getFirst();
      return new MaterialQuoteShapeRequest(context.materialOrgCode(), raw.getMaterialCode(),
          context.accountingMonth(), raw.getShapeAttr());
    }).toList();
    var resolved = shapes.resolveAll(requests);
    var supplierResults = suppliers.resolveAll(resolved.values().stream()
        .filter(result -> result.source() == MaterialQuoteShapeSource.SUPPLIER_RATIO).toList());
    var decisions = new HashMap<String, EffectiveBomShapeDecision>();
    resolved.forEach((code, result) -> decisions.put(code, result.source() == MaterialQuoteShapeSource.SUPPLIER_RATIO
        ? supplierResults.containsKey(code) ? EffectiveBomShapeDecision.from(supplierResults.get(code), result.sourceU9Shape())
            : EffectiveBomShapeDecision.blocked(code, "供货比例形态尚未确定")
        : EffectiveBomShapeDecision.from(result)));
    var attr = attributes.resolve(codes, context.materialOrgCode());
    var excludes = rules.listEnabledCandidates().stream()
        .filter(rule -> "EXCLUDE".equals(rule.getSettlementAction())).toList();
    var pending = new LinkedHashSet<Long>();
    var retained = new ArrayList<ElectronicNode>();
    var cache = new HashMap<String, SubBomResult>();
    var amounts = new HashMap<Long, ElectronicDrawingU9UsageMapper.PurchaseAmount>();
    if (rows.stream().anyMatch(row -> "TECH_PURCHASE".equals(row.getMatchStatus())
        && row.getResolvedMaterialCode() == null && row.getQuantityUnit() == null)) {
      for (var amount : usage.purchaseAmounts(context.oaFormItemId(), context.accountingMonth(), context.sourceVersionId()))
        amounts.put(amount.nodeId(), amount);
    }
    var usageDate = CostPricingPeriodUtils.currentPricingDate();
    var parentCodes = rows.stream().filter(row -> row.getParentSourceSequence() != null)
        .map(row -> bySequence.get(row.getParentSourceSequence())).filter(Objects::nonNull)
        .map(ElectronicDrawingSourceNode::getResolvedMaterialCode).filter(Objects::nonNull).collect(Collectors.toSet());
    var issues = DrawingPurchaseUsage.issues(usage, parentCodes, context.priceOrgCode(),
        context.materialOrgCode(), usageDate);
    var purchaseUsage = new LinkedHashMap<Long, DrawingPurchaseUsage.Basis>();
    class Walker {
      MaterialSnapshot snapshot(ElectronicDrawingSourceNode row) {
        String code = text(row.getResolvedMaterialCode());
        if (code != null && (row.supplyMode() != null || Set.of(ElectronicDrawingSourceNode.MATCH_AUTO, ElectronicDrawingSourceNode.MATCH_MANUAL)
            .contains(Objects.toString(row.getMatchStatus(), "")))) {
          var found = catalog.getOrDefault(code.toUpperCase(java.util.Locale.ROOT), List.of());
          if (found.size() != 1) return null;
          var raw = found.getFirst();
          return new MaterialSnapshot(raw.getMaterialCode(), raw.getMaterialName(), raw.getMaterialSpec(),
              raw.getMaterialModel(), row.getDrawingCode(), raw.getShapeAttr(), raw.getMainCategoryCode(),
              raw.getProductionCategory(), raw.getCostElement(), raw.getUnit());
        }
        if (code == null && ElectronicDrawingRecipe.componentRow(row)
            && ElectronicDrawingSourceNode.MATCH_MANUAL.equals(row.getMatchStatus())) {
          String model = row.getDrawingCode();
          return new MaterialSnapshot(ElectronicDrawingSupplyMode.costingCode("PURCHASE", model),
              row.getSourceName(), ElectronicDrawingSupplyMode.priceSpecification("PURCHASE", model),
              null, model, "采购件", null, DRAWING_NODE, null, row.getQuantityUnit());
        }
        if (row.supplyMode() != null && text(row.getTechnicalItemNo()) != null) {
          String id = row.getTechnicalItemNo();
          String shape = switch (row.supplyMode()) {
            case "MANUFACTURE" -> "制造件";
            case "OUTSOURCE" -> "委外加工件";
            default -> "采购件";
          };
          return new MaterialSnapshot(ElectronicDrawingSupplyMode.costingCode(row.supplyMode(), id),
              row.getSourceName(), ElectronicDrawingSupplyMode.priceSpecification(row.supplyMode(), id),
              null, row.getDrawingCode(), shape, null, DRAWING_NODE, null,
              text(row.getQuantityUnit()) == null ? "件" : row.getQuantityUnit());
        }
        if (ElectronicDrawingRecipe.savedGroup(row, children.getOrDefault(row.getSourceSequence(), List.of()))) {
          return new MaterialSnapshot("DRAWING:RECIPE:" + row.getSourceSequence(), row.getSourceName(),
              row.getMaterial(), null, row.getDrawingCode(), "虚拟件", null, DRAWING_NODE, null, "件");
        }
        // 无唯一 U9 对应的装配/自制结构采用图库下级。多候选仍必须由财务确认。
        // DRAWING: 是报价内部身份，resolved_material_code 保持为空，不写入 U9 料品档案。
        if (ElectronicDrawingSourceNode.MATCH_UNMATCHED.equals(row.getMatchStatus())
            && !children.getOrDefault(row.getSourceSequence(), List.of()).isEmpty())
          return new MaterialSnapshot(QuoteProductIdentityUtils.resolveCostingCode(null, null,
              DrawingPartIdentity.itemNo(null, row.getDrawingCode(), row.getSourceName(), row.getMaterial())),
              row.getSourceName(), row.getMaterial(), null, row.getDrawingCode(), "制造件", null,
              DRAWING_NODE, null, "件");
        return null;
      }
      BomRuleNodeContext ruleContext(ElectronicDrawingSourceNode row, MaterialSnapshot material) {
        var extra = material == null || attr == null ? null : attr.get(material.materialCode());
        return new BomRuleNodeContext(material == null ? row.getResolvedMaterialCode() : material.materialCode(),
            material == null ? row.getSourceName() : material.materialName(), material == null ? null : material.mainCategoryCode(),
            extra == null ? null : extra.mainCategoryCode(), null, extra == null ? null : extra.purchaseCategory(),
            material == null ? null : material.shapeAttr(), material == null ? null : material.costElementCode(),
            material == null ? null : material.sourceCategory(), context.businessUnitType(), "主制造");
      }
      void exclude(ElectronicDrawingSourceNode row, String reason) {
        branches.put(row.getId(), new Branch(row, snapshot(row), State.EXCLUDED, reason, null));
        for (var child : children.getOrDefault(row.getSourceSequence(), List.of())) exclude(child, reason);
      }
      SubBomResult readU9(String materialCode) {
        return cache.computeIfAbsent(materialCode, code -> u9.query(new SubBomQuery(context.oaNo(),
            context.oaFormItemId(), code, context.accountingMonth(), context.priceOrgCode(), context.materialOrgCode(),
            context.businessUnitType(), null, date)));
      }

      void visit(ElectronicDrawingSourceNode row, BomRuleNodeContext parent, Set<String> excludedCodes) {
        var lower = children.getOrDefault(row.getSourceSequence(), List.of());
        var material = snapshot(row);
        var nodeContext = ruleContext(row, material);
        var hit = matcher.match(nodeContext, parent, lower.stream().map(child -> ruleContext(child, snapshot(child))).toList(),
            "主制造", date, excludes);
        boolean auxiliaryLeaf = material != null && lower.isEmpty() && "采购件".equals(material.shapeAttr());
        if ((text(row.getResolvedMaterialCode()) != null && excludedCodes.contains(row.getResolvedMaterialCode()))
            || (hit.isPresent() && (!"AUXILIARY_EXCLUDE".equals(hit.get().getRuleCategory()) || auxiliaryLeaf))) {
          exclude(row, "按现有核算规则排除，无需确认料号或补原材料"); return;
        }
        var directParent = bySequence.get(row.getParentSourceSequence());
        String parentCode = directParent == null ? null : directParent.getResolvedMaterialCode();
        var match = parentCode == null || !lower.isEmpty()
            || ElectronicDrawingSourceNode.MATCH_AMBIGUOUS.equals(row.getMatchStatus()) ? null
            : DrawingPurchaseUsage.match(row, row.getResolvedMaterialCode(), issues.get(parentCode));
        if (material == null) {
          if (lower.isEmpty() && !ElectronicDrawingRecipe.models(row).isEmpty()) {
            if (source == Source.GALLERY) pending.add(row.getId());
            branches.put(row.getId(), new Branch(row, null, State.RECIPE_NEEDED, source == Source.GALLERY
                ? "请报价员选择参考成品带入用量，或直接填写两种材料的用量"
                : "请按配方各组分确认采购料号和实际用量", null));
            return;
          }
          pending.add(row.getId());
          boolean leaf = lower.isEmpty() && row.getResolvedMaterialCode() == null
              && Set.of("UNMATCHED", "AMBIGUOUS").contains(Objects.toString(row.getMatchStatus(), ""));
          if (leaf && match != null) purchaseUsage.put(row.getId(), match.basis());
          branches.put(row.getId(), new Branch(row, null, leaf ? State.SUPPLY_NEEDED : State.WAIT_FINANCE,
              leaf ? "可确认料号，或由技术补录供货方式" : "待财务确认 U9 料号，确认后检查实际下级", null)); return;
        }
        var decision = DRAWING_NODE.equals(material.sourceCategory())
            ? EffectiveBomShapeDecision.u9(material.materialCode(), material.shapeAttr(), QuoteMaterialShape.valueOf(ElectronicDrawingHybridBomAssembler.Nature.parse(material.shapeAttr()).name()))
            : decisions.get(material.materialCode());
        if (decision == null || decision.blocked()) {
          branches.put(row.getId(), new Branch(row, material, State.ERROR,
              decision == null ? "物料形态未确定" : decision.blockingReason(), null)); return;
        }
        if (match != null && decision.effectiveShape() == QuoteMaterialShape.PURCHASE)
          purchaseUsage.put(row.getId(), match.basis());
        boolean matchedMake = decision.effectiveShape() == QuoteMaterialShape.MANUFACTURE
            && !DRAWING_NODE.equals(material.sourceCategory())
            && Set.of(ElectronicDrawingSourceNode.MATCH_AUTO, ElectronicDrawingSourceNode.MATCH_MANUAL)
                .contains(row.getMatchStatus());
        boolean needsU9 = matchedMake && source == Source.GALLERY
            || lower.isEmpty() && decision.effectiveShape() != QuoteMaterialShape.PURCHASE
                && !DRAWING_NODE.equals(material.sourceCategory());
        // 技术上传保留明确填写的层级，仍按原规则识别「一个普通件 + 一个包装件」。
        var bom = matchedMake || needsU9 ? readU9(material.materialCode()) : null;
        SubBomResult selectedU9 = matchedMake ? singlePartBesidePackaging(context, material.materialCode(), bom) : null;
        if (needsU9 && selectedU9 == null) {
          if (bom == null || bom.status() == null) throw new IllegalStateException("U9 下级查询返回空结果");
          if (bom.status() == ElectronicDrawingU9SubBomPort.Status.AVAILABLE) {
            if (bom.nodes().isEmpty() || !Objects.equals(material.materialCode(), bom.parentMaterialCode())
                || !Objects.equals(context.priceOrgCode(), bom.priceOrgCode())
                || !Objects.equals(context.materialOrgCode(), bom.materialOrganizationCode()))
              throw new IllegalStateException("U9 下级返回的产品、组织或明细无效");
            selectedU9 = bom;
          } else if (bom.status() != ElectronicDrawingU9SubBomPort.Status.NOT_FOUND) {
            branches.put(row.getId(), new Branch(row, material, State.ERROR,
                bom.message() == null ? "U9 下级查询未取得明确结论" : bom.message(), bom));
            for (var child : lower) exclude(child, "母件的 U9 下级查询尚未确定");
            return;
          }
        }
        var amount = decision.effectiveShape() == QuoteMaterialShape.PURCHASE ? amounts.get(row.getId()) : null;
        if (purchaseUsage.containsKey(row.getId()) && row.getResolvedMaterialCode() != null) {
          var basis = purchaseUsage.get(row.getId());
          amount = new ElectronicDrawingU9UsageMapper.PurchaseAmount(row.getId(), basis.unit(), basis.actual());
        }
        var priced = amount == null ? material : new MaterialSnapshot(material.materialCode(), material.materialName(),
            material.materialSpec(), material.materialModel(), material.drawingNo(), material.shapeAttr(),
            material.mainCategoryCode(), material.sourceCategory(), material.costElementCode(), amount.unit());
        // 来源和原始件数参与补录指纹，组树单独使用已换算的实际数量，不能再乘单重。
        retained.add(new ElectronicNode(row.getId(), row.getSourceRowNo(), row.getSourceSequence(),
            row.getParentSourceSequence(), row.getDrawingCode(), row.getSourceName(),
            amount == null ? row.getQty() : amount.actual(), row.getReferenceWeight(), row.getReferenceWeightUnit(),
            row.getMatchStatus(), priced,
            ElectronicDrawingHybridBomAssembler.Nature.valueOf(decision.effectiveShape().name()),
            amount == null ? row.getQuantityUnit() : amount.unit(), selectedU9));
        if (selectedU9 != null) {
          branches.put(row.getId(), new Branch(row, material, State.U9_READY,
              selectedU9 == bom ? "沿用 U9 下级，无需补录" : "按 U9 主制造 BOM 采用普通子件", selectedU9));
          for (var child : lower) exclude(child, "本分支已采用母件的 U9 下级");
          return;
        }
        if (decision.effectiveShape() == QuoteMaterialShape.PURCHASE) {
          branches.put(row.getId(), new Branch(row, material, State.PURCHASE, "采购件直接取价，不展开下级", null));
          for (var child : lower) exclude(child, "采购形态已截断下级，无需补录"); return;
        }
        var action = decision.effectiveShape() == QuoteMaterialShape.OUTSOURCE
            ? actions.resolve(decision).excludedDirectChildMaterialCodes() : Set.<String>of();
        // 已匹配的图库制造件只有在 U9 明确无下级时才沿用图纸。
        if (!lower.isEmpty()) {
          branches.put(row.getId(), new Branch(row, material, State.DRAWING_READY,
              DRAWING_NODE.equals(material.sourceCategory()) ? "无 U9 料号，保留图号并沿图库下级处理" : "按图纸下级及数量继续处理", null));
          for (var child : lower) visit(child, nodeContext, action);
          if (lower.stream().allMatch(child -> branches.get(child.getId()) != null
              && branches.get(child.getId()).state() == State.EXCLUDED)) {
            branches.put(row.getId(), new Branch(row, material, State.ERROR,
                "图纸下级均被现有核算规则排除，请核实图纸及物料属性", null));
          }
          return;
        }
        var state = (decision.effectiveShape() == QuoteMaterialShape.MANUFACTURE
            || decision.effectiveShape() == QuoteMaterialShape.OUTSOURCE) ? State.MISSING_RAW : State.ERROR;
        branches.put(row.getId(), new Branch(row, material, state,
            state == State.MISSING_RAW ? "请补单件原材料和废料" : "虚拟件缺少可用下级", bom));
      }
    }
    var walker = new Walker();
    for (var root : roots) walker.visit(root, null, Set.of());
    return new Plan(List.copyOf(retained), Map.copyOf(branches), Set.copyOf(pending), Map.copyOf(purchaseUsage));
  }

  private SubBomResult singlePartBesidePackaging(ElectronicDrawingWorkContext context, String parentCode, SubBomResult bom) {
    if (bom == null || bom.status() != ElectronicDrawingU9SubBomPort.Status.AVAILABLE
        || !Objects.equals(parentCode, bom.parentMaterialCode())
        || !Objects.equals(context.priceOrgCode(), bom.priceOrgCode())
        || !Objects.equals(context.materialOrgCode(), bom.materialOrganizationCode())) return null;
    var direct = bom.nodes().stream().filter(node -> text(node.parentNodeKey()) == null).toList();
    if (direct.size() != 2 || direct.stream().anyMatch(node -> !"主制造".equals(node.bomPurpose()))) return null;
    var packaging = packageComponents.batchIdentify(direct.stream().map(node -> node.materialCode()).toList(),
        context.materialOrgCode());
    var ordinary = direct.stream().filter(node -> !Boolean.TRUE.equals(packaging.get(node.materialCode()))).toList();
    if (ordinary.size() != 1) return null;

    var byParent = bom.nodes().stream().filter(node -> text(node.parentNodeKey()) != null)
        .collect(Collectors.groupingBy(node -> node.parentNodeKey()));
    var selected = new ArrayList<U9Node>();
    var queue = new ArrayDeque<>(ordinary);
    var visited = new HashSet<String>();
    while (!queue.isEmpty()) {
      var node = queue.removeFirst();
      if (!visited.add(node.nodeKey())) return null;
      selected.add(node);
      queue.addAll(byParent.getOrDefault(node.nodeKey(), List.of()));
    }
    return SubBomResult.available(parentCode, bom.priceOrgCode(), bom.materialOrganizationCode(), selected);
  }

  static boolean isValveBodyAssembly(ElectronicDrawingSourceNode row) {
    String name = row.getSourceName();
    return name != null && "阀体总成".equals(DRAWING_SPACES.matcher(name).replaceAll(""));
  }

  private static String text(String value) { return value == null || value.isBlank() ? null : value.trim(); }
}
