package com.sanhua.marketingcost.service.jjb;

import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomNodeResponse;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Displays the single-input branch's finished weight alongside the saved cost. */
final class JjbManufacturingNetWeights {
  private record Material(String organization, String code) {}

  private final MaterialMasterRawMapper materials;

  JjbManufacturingNetWeights(MaterialMasterRawMapper materials) {
    this.materials = materials;
  }

  JjbReadModel complete(JjbReadModel sheet, List<QuoteEffectiveBomNodeResponse> nodes) {
    if (nodes.isEmpty()) return sheet;
    var byKey = new HashMap<String, QuoteEffectiveBomNodeResponse>();
    var byPath = new HashMap<String, List<QuoteEffectiveBomNodeResponse>>();
    var children = new HashMap<String, List<QuoteEffectiveBomNodeResponse>>();
    for (var node : nodes) {
      byKey.put(node.nodeKey(), node);
      if (node.nodePath() != null) byPath.computeIfAbsent(path(node.nodePath()), ignored -> new ArrayList<>()).add(node);
      if (node.parentNodeKey() != null) children.computeIfAbsent(node.parentNodeKey(), ignored -> new ArrayList<>()).add(node);
    }
    var targets = new HashMap<String, Material>();
    var codesByOrg = new HashMap<String, Set<String>>();
    for (var row : sheet.rows()) {
      var target = target(row, byKey, byPath, children);
      if (target == null) continue;
      targets.put(row.key(), target);
      codesByOrg.computeIfAbsent(target.organization(), ignored -> new LinkedHashSet<>()).add(target.code());
    }
    if (targets.isEmpty()) return sheet;

    var weights = new HashMap<Material, String>();
    codesByOrg.forEach((organization, codes) -> {
      var list = new ArrayList<>(codes);
      for (int start = 0; start < list.size(); start += 256) {
        var batch = list.subList(start, Math.min(start + 256, list.size()));
        for (var raw : materials.selectByLatestBatchAndCodes(batch, null, organization)) {
          if (!organization.equals(raw.getOrganizationCode()) || !codes.contains(raw.getMaterialCode())) continue;
          var weight = positiveGrams(raw.getGlobalSeg3TheoreticalNetWeight());
          if (weight != null) weights.put(new Material(organization, raw.getMaterialCode()), weight);
        }
      }
    });
    var rows = sheet.rows().stream().map(row -> {
      var weight = weights.get(targets.get(row.key()));
      return weight == null ? row : row.toBuilder().netWeight(weight).build();
    }).toList();
    return new JjbReadModel(sheet.identity(), sheet.header(), rows, sheet.monthlyPrices(), sheet.totals(),
        sheet.warnings(), sheet.explanation());
  }

  private static Material target(JjbReadModel.Row row, Map<String, QuoteEffectiveBomNodeResponse> byKey,
      Map<String, List<QuoteEffectiveBomNodeResponse>> byPath, Map<String, List<QuoteEffectiveBomNodeResponse>> children) {
    if (!"PART".equals(row.kind()) || row.netWeight() == null || row.paths().size() != 1
        || row.manufacturing().size() != 1) return null;
    var evidence = row.manufacturing().getFirst();
    var type = evidence.get("processType");
    if (!"原材料加工".equals(type) && !"毛坯加工".equals(type)) return null;

    var matches = byPath.getOrDefault(path(row.paths().getFirst()), List.of());
    if (matches.size() != 1) return null;
    var node = matches.getFirst();
    var inputs = children.getOrDefault(node.nodeKey(), List.of());
    if (!"MANUFACTURE".equals(node.effectiveMaterialShape()) || !Objects.equals(row.code(), node.materialCode())
        || inputs.size() != 1 || !Objects.equals(evidence.get("childMaterialNo"), inputs.getFirst().materialCode())) return null;

    var top = node;
    var visited = new HashSet<String>();
    visited.add(node.nodeKey());
    var parent = byKey.get(top.parentNodeKey());
    // An assembly with other inputs owns another level of material, outside this processing branch.
    while (parent != null && "MANUFACTURE".equals(parent.effectiveMaterialShape())
        && children.getOrDefault(parent.nodeKey(), List.of()).size() == 1) {
      if (!visited.add(parent.nodeKey())) return null;
      top = parent;
      parent = byKey.get(top.parentNodeKey());
    }
    if (top == node || top.materialCode() == null || top.materialCode().isBlank()) return null;
    try {
      return new Material(MaterialOrganization.fromPriceOrgCode(top.priceOrgCode()).getCode(), top.materialCode());
    } catch (IllegalArgumentException unresolvedOrganization) {
      return null;
    }
  }

  private static String path(String value) {
    return value.trim().replaceAll("^/+|/+$", "");
  }

  private static String positiveGrams(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      var grams = new BigDecimal(value.trim());
      return grams.signum() > 0 ? grams.stripTrailingZeros().toPlainString() : null;
    } catch (NumberFormatException invalidWeight) {
      return null;
    }
  }
}
