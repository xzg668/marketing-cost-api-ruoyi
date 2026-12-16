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

/** 图库有时在总装明细中重复列出制造分支已经消耗的采购件。 */
final class ElectronicDrawingPurchaseDuplicates {
  private ElectronicDrawingPurchaseDuplicates() {}

  private record Occurrence(String parent, String identity, String organization, BigDecimal perProduct) {
    static Occurrence at(String parent, EffectiveBomNodeDraft leaf) {
      return new Occurrence(parent, leaf.materialCode(), leaf.priceOrgCode(), leaf.qtyPerTop().stripTrailingZeros());
    }

    Occurrence byName(String name) {
      return new Occurrence(parent, name, organization, perProduct);
    }
  }

  static void exclude(List<EffectiveBomNodeDraft> nodes, List<EffectiveBomExclusion> exclusions) {
    match(nodes, exclusions, false, Set.of());
  }

  static Set<String> review(List<EffectiveBomNodeDraft> nodes, List<EffectiveBomExclusion> exclusions,
      Set<String> removedPaths) {
    return match(nodes, exclusions, true, removedPaths);
  }

  private static Set<String> match(List<EffectiveBomNodeDraft> nodes, List<EffectiveBomExclusion> exclusions,
      boolean financeReview, Set<String> removedPaths) {
    if (nodes.isEmpty() || !"E_DRAWING".equals(nodes.getFirst().sourceBomType())) return Set.of();
    Map<String, EffectiveBomNodeDraft> byKey = new HashMap<>();
    nodes.forEach(node -> byKey.put(node.nodeKey(), node));
    var parents = new HashSet<String>();
    nodes.forEach(node -> parents.add(node.parentNodeKey()));
    var purchases = nodes.stream().filter(node -> node.effectiveMaterialShape() == QuoteMaterialShape.PURCHASE
        && "E_DRAWING".equals(node.sourceBomType()) && !node.materialCode().isBlank()
        && (!financeReview || !parents.contains(node.nodeKey()))
        && (financeReview || !ElectronicDrawingSupplyMode.isPriceCode(node.materialCode()))
        && node.qtyPerTop().signum() > 0)
        .sorted(Comparator.comparingInt(EffectiveBomNodeDraft::nodeLevel).reversed()).toList();

    // 按实际父节点与累计用量逐只配对。已去掉的中间层不能再充当另一只实物。
    Map<Occurrence, ArrayDeque<EffectiveBomNodeDraft>> deeperUses = new HashMap<>();
    var unmatched = new ArrayList<EffectiveBomNodeDraft>();
    var excluded = new HashSet<String>();
    var reviewPaths = new HashSet<String>();
    for (var purchase : purchases) {
      var matches = deeperUses.get(Occurrence.at(purchase.parentNodeKey(), purchase));
      boolean canPair = purchase.nodeKey().startsWith("SOURCE:E_DRAWING|")
          && (!financeReview || purchase.nodeLevel() == 1);
      if (canPair && matches != null && !matches.isEmpty()) {
        var kept = matches.removeFirst();
        if (financeReview) {
          reviewPaths.add(purchase.sourceNodePath());
        } else {
          excluded.add(purchase.nodeKey());
          exclusions.add(new EffectiveBomExclusion("DRAWING_PURCHASE_ALREADY_IN_MANUFACTURE",
              kept.materialCode(), kept.sourceNodePath(), purchase.materialCode(), purchase.sourceNodePath(), 1,
              "制造件下已计入相同料号及用量，去掉图库上层重复采购行"));
        }
        continue;
      }
      if (financeReview && canPair) {
        unmatched.add(purchase);
        continue;
      }
      var parent = byKey.get(purchase.parentNodeKey());
      boolean insideManufacture = false;
      while (parent != null && parent.parentNodeKey() != null) {
        insideManufacture |= parent.effectiveMaterialShape() == QuoteMaterialShape.MANUFACTURE;
        if (insideManufacture) {
          deeperUses.computeIfAbsent(Occurrence.at(parent.parentNodeKey(), purchase), k -> new ArrayDeque<>())
              .addLast(purchase);
        }
        parent = byKey.get(parent.parentNodeKey());
      }
    }
    if (financeReview) {
      reviewByName(unmatched, deeperUses, reviewPaths);
      reviewPaths.removeAll(removedPaths);
      for (var purchase : purchases) {
        if (purchase.nodeLevel() == 1 && removedPaths.contains(purchase.sourceNodePath())
            && purchase.nodeKey().startsWith("SOURCE:E_DRAWING|")) {
          excluded.add(purchase.nodeKey());
          exclusions.add(new EffectiveBomExclusion("FINANCE_DRAWING_PURCHASE_REMOVED", purchase.materialCode(),
              purchase.sourceNodePath(), purchase.materialCode(), purchase.sourceNodePath(), 1, "报价单中删除图库采购行"));
        }
      }
    }
    nodes.removeIf(node -> excluded.contains(node.nodeKey()));
    return reviewPaths;
  }

  // 料号优先。只用尚未配对的制造用料提示报价员，已删除的直挂行仍占用一次配对。
  private static void reviewByName(List<EffectiveBomNodeDraft> direct,
      Map<Occurrence, ArrayDeque<EffectiveBomNodeDraft>> unused, Set<String> reviewPaths) {
    if (direct.isEmpty()) return;
    Map<Occurrence, Integer> available = new HashMap<>();
    unused.forEach((key, uses) -> {
      for (var use : uses) {
        String name = reviewName(use.materialName());
        if (name != null) available.merge(key.byName(name), 1, Integer::sum);
      }
    });
    for (var row : direct) {
      String name = reviewName(row.materialName());
      if (name == null) continue;
      var key = Occurrence.at(row.parentNodeKey(), row).byName(name);
      int count = available.getOrDefault(key, 0);
      if (count > 0) {
        reviewPaths.add(row.sourceNodePath());
        available.put(key, count - 1);
      }
    }
  }

  private static String reviewName(String value) {
    if (value == null) return null;
    String name = value.strip();
    return switch (name) {
      case "", "-", "/", "—" -> null;
      // 仅在重复提示中兼容这两种叫法，不改变料品档案和取价身份。
      case "阀体(半成品)", "阀体（半成品）" -> "阀体毛坯";
      default -> name;
    };
  }
}
