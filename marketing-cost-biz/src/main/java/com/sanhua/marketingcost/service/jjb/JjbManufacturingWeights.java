package com.sanhua.marketingcost.service.jjb;

import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomNodeResponse;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Displays the highest single-input manufacturing step's paired weights alongside the saved cost. */
final class JjbManufacturingWeights {
  private record Material(String organization, String code) {}
  private record Target(Material finished, Material input, BigDecimal quantityPerParent) {}

  private final MaterialMasterRawMapper materials;

  JjbManufacturingWeights(MaterialMasterRawMapper materials) {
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
    var targets = new HashMap<String, Target>();
    var codesByOrg = new HashMap<String, Set<String>>();
    for (var row : sheet.rows()) {
      var target = target(row, byKey, byPath, children);
      if (target == null) continue;
      targets.put(row.key(), target);
      var codes = codesByOrg.computeIfAbsent(target.finished().organization(), ignored -> new LinkedHashSet<>());
      codes.add(target.finished().code());
      codes.add(target.input().code());
    }
    if (targets.isEmpty()) return sheet;

    var master = new HashMap<Material, MaterialMasterRaw>();
    codesByOrg.forEach((organization, codes) -> {
      var list = new ArrayList<>(codes);
      for (int start = 0; start < list.size(); start += 256) {
        var batch = list.subList(start, Math.min(start + 256, list.size()));
        for (var raw : materials.selectByLatestBatchAndCodes(batch, null, organization)) {
          if (!organization.equals(raw.getOrganizationCode()) || !codes.contains(raw.getMaterialCode())) continue;
          master.put(new Material(organization, raw.getMaterialCode()), raw);
        }
      }
    });
    var rows = sheet.rows().stream().map(row -> {
      var target = targets.get(row.key());
      if (target == null) return row;
      var finished = master.get(target.finished());
      var input = master.get(target.input());
      if (finished == null || input == null) return row;
      var net = positiveGrams(finished.getGlobalSeg3TheoreticalNetWeight());
      var gross = inputGrams(target.quantityPerParent(), input.getUnit());
      if (net == null || gross == null || gross.compareTo(net) < 0) return row;
      return row.toBuilder().grossWeight(decimal(gross)).netWeight(decimal(net)).build();
    }).toList();
    return new JjbReadModel(sheet.identity(), sheet.header(), rows, sheet.monthlyPrices(), sheet.totals(),
        sheet.warnings(), sheet.explanation());
  }

  private static Target target(JjbReadModel.Row row, Map<String, QuoteEffectiveBomNodeResponse> byKey,
      Map<String, List<QuoteEffectiveBomNodeResponse>> byPath, Map<String, List<QuoteEffectiveBomNodeResponse>> children) {
    if (!"PART".equals(row.kind()) || row.netWeight() == null || row.paths().size() != 1
        || row.manufacturing().size() != 1) return null;
    var evidence = row.manufacturing().getFirst();
    if (evidence.containsKey("originalNetWeightG")) return null;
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
    var input = children.get(top.nodeKey()).getFirst();
    if (input.materialCode() == null || input.materialCode().isBlank()
        || input.qtyPerParent() == null || input.qtyPerParent().signum() <= 0) return null;
    try {
      var org = MaterialOrganization.fromPriceOrgCode(top.priceOrgCode());
      if (org != MaterialOrganization.fromPriceOrgCode(input.priceOrgCode())) return null;
      return new Target(new Material(org.getCode(), top.materialCode()),
          new Material(org.getCode(), input.materialCode()), input.qtyPerParent());
    } catch (IllegalArgumentException unresolvedOrganization) {
      return null;
    }
  }

  private static String path(String value) {
    return value.trim().replaceAll("^/+|/+$", "");
  }

  private static BigDecimal positiveGrams(String value) {
    if (value == null || value.isBlank()) return null;
    try {
      var grams = new BigDecimal(value.trim());
      return grams.signum() > 0 ? grams : null;
    } catch (NumberFormatException invalidWeight) {
      return null;
    }
  }

  private static BigDecimal inputGrams(BigDecimal quantity, String unit) {
    if (unit == null) return null;
    return switch (unit.trim().toLowerCase(Locale.ROOT)) {
      case "千克", "公斤", "kg", "kgs" -> quantity.movePointRight(3);
      case "克", "g" -> quantity;
      default -> null;
    };
  }

  private static String decimal(BigDecimal grams) {
    return grams.stripTrailingZeros().toPlainString();
  }
}
