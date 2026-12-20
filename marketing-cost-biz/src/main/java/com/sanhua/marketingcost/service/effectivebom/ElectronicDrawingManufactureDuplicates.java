package com.sanhua.marketingcost.service.effectivebom;

import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import java.math.BigDecimal;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 总装图库与同层组件的 U9 展开中，逐个匹配完全相同的制造分支。 */
final class ElectronicDrawingManufactureDuplicates {
  private ElectronicDrawingManufactureDuplicates() {}

  static void exclude(List<EffectiveBomNodeDraft> nodes, List<EffectiveBomExclusion> exclusions) {
    if (nodes.isEmpty() || !"E_DRAWING".equals(nodes.getFirst().sourceBomType())) return;
    Map<String, List<EffectiveBomNodeDraft>> children = new HashMap<>();
    for (var node : nodes) {
      children.computeIfAbsent(node.parentNodeKey(), key -> new ArrayList<>()).add(node);
    }
    Set<String> removed = new HashSet<>();
    project(nodes.getFirst(), children, new HashMap<>(), removed, exclusions);
    nodes.removeIf(node -> removed.contains(node.nodeKey()));
  }

  private static void project(
      EffectiveBomNodeDraft parent, Map<String, List<EffectiveBomNodeDraft>> children,
      Map<String, Branch> branches, Set<String> removed, List<EffectiveBomExclusion> exclusions) {
    var siblings = children.getOrDefault(parent.nodeKey(), List.of());
    for (var child : siblings) {
      project(child, children, branches, removed, exclusions);
    }
    excludeSiblingDuplicates(siblings, children, branches, removed, exclusions);
    branches.put(parent.nodeKey(), signature(parent, branches, siblings, removed));
  }

  private static void excludeSiblingDuplicates(
      List<EffectiveBomNodeDraft> siblings, Map<String, List<EffectiveBomNodeDraft>> children,
      Map<String, Branch> branches, Set<String> removed, List<EffectiveBomExclusion> exclusions) {
    // 分支有更多节点的组件先保留。被裁掉的组件无法再提供覆盖其他图纸行的证据。
    var ordered = siblings.stream().filter(node -> branches.get(node.nodeKey()) != null)
        .sorted(Comparator.<EffectiveBomNodeDraft>comparingInt(node -> branches.get(node.nodeKey()).size()).reversed())
        .toList();
    var covered = new HashMap<Branch, ArrayDeque<EffectiveBomNodeDraft>>();
    for (var child : ordered) {
      if (child.effectiveMaterialShape() != QuoteMaterialShape.MANUFACTURE) continue;
      var branch = branches.get(child.nodeKey());
      var matches = covered.get(branch);
      var retained = child;
      if (child.nodeKey().startsWith("SOURCE:E_DRAWING|") && matches != null && !matches.isEmpty()) {
        retained = matches.removeFirst();
        removeBranch(child, children, removed);
        exclusions.add(new EffectiveBomExclusion("DRAWING_MANUFACTURE_ALREADY_IN_ASSEMBLY",
            retained.materialCode(), retained.sourceNodePath(), child.materialCode(), child.sourceNodePath(),
            branch.size(), "同层组件的 U9 BOM 已计入用量及下级组成相同的制造分支"));
      }
      // 只有中间件本身逐只匹配成功，才沿实际保留的分支继续核对下一层。
      // 不能用已删除的副本，或无对应中间件的深层节点，抵扣成品另列的用量。
      for (var nested : children.getOrDefault(retained.nodeKey(), List.of())) {
        if (removed.contains(nested.nodeKey()) || nested.effectiveMaterialShape() != QuoteMaterialShape.MANUFACTURE
            || !nested.nodeKey().startsWith("SOURCE:U9_EXPANDED|")) continue;
        var match = branches.get(nested.nodeKey());
        if (match != null) covered.computeIfAbsent(match, key -> new ArrayDeque<>()).addLast(nested);
      }
    }
  }

  private static Branch signature(EffectiveBomNodeDraft node, Map<String, Branch> branches,
      List<EffectiveBomNodeDraft> children, Set<String> removed) {
    if (!"E_DRAWING".equals(node.sourceBomType()) || node.materialCode().isBlank()
        || ElectronicDrawingSupplyMode.isPriceCode(node.materialCode()) || node.qtyPerTop().signum() == 0
        || node.alternativeGroupKey() != null || node.effectiveMaterialShape() == QuoteMaterialShape.OUTSOURCE) return null;
    Map<Branch, Integer> parts = new HashMap<>();
    int size = 1;
    for (var child : children) {
      if (removed.contains(child.nodeKey())) continue;
      var part = branches.get(child.nodeKey());
      if (part == null) return null;
      parts.merge(part, 1, Integer::sum);
      size += part.size();
    }
    if (node.effectiveMaterialShape() == QuoteMaterialShape.MANUFACTURE
        && (parts.isEmpty() || node.qtyPerTop().signum() < 0)) return null;
    return new Branch(node.materialCode(), node.priceOrgCode(), node.materialUnit(),
        node.effectiveMaterialShape(), node.qtyPerTop().stripTrailingZeros(), node.selectedSupplierCode(),
        node.selectedSupplyRatio() == null ? null : node.selectedSupplyRatio().stripTrailingZeros(), parts, size);
  }

  private static void removeBranch(
      EffectiveBomNodeDraft node, Map<String, List<EffectiveBomNodeDraft>> children, Set<String> removed) {
    removed.add(node.nodeKey());
    for (var child : children.getOrDefault(node.nodeKey(), List.of())) removeBranch(child, children, removed);
  }

  private record Branch(String material, String organization, String unit, QuoteMaterialShape shape,
      BigDecimal quantity, String supplier, BigDecimal supplyRatio, Map<Branch, Integer> parts, int size) {}
}
