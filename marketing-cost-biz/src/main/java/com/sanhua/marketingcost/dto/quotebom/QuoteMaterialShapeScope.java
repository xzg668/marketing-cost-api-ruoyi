package com.sanhua.marketingcost.dto.quotebom;

import java.util.List;
import java.util.Objects;

/** Frozen selected BOM branches, before a purchased parent cuts off its children. */
public record QuoteMaterialShapeScope(String periodMonth, String productCode, String fingerprint,
    List<Material> materials, List<Alternative> pendingAlternatives) {
  public QuoteMaterialShapeScope(String periodMonth, String productCode, String fingerprint, List<Material> materials) {
    this(periodMonth, productCode, fingerprint, materials, List.of());
  }

  public record Alternative(String key, String standardMaterialCode) {
    /** 同一标准件只有候选集合也相同时，才能在本单中一次确认。 */
    public static String relationKey(String month, String organization, String standard, List<String> candidates) {
      return com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec.sha256(
          month + "|" + organization + "|" + standard + "|" + candidates.stream().sorted().toList());
    }
  }

  public record Material(String organization, String materialCode, String materialName,
      String materialSpec, String sourceShape) {
    public boolean adjustable() {
      return adjustable(originalShape());
    }

    public static boolean adjustable(String shape) {
      return "MANUFACTURE".equals(shape) || "OUTSOURCE".equals(shape);
    }

    public String originalShape() {
      return switch (Objects.toString(sourceShape, "").trim()) {
        case "制造件", "自制件", "MANUFACTURE" -> "MANUFACTURE";
        case "采购件", "PURCHASE" -> "PURCHASE";
        case "委外加工件", "OUTSOURCE" -> "OUTSOURCE";
        default -> "UNKNOWN";
      };
    }
  }
}
