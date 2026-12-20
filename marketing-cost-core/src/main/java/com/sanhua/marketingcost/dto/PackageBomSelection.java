package com.sanhua.marketingcost.dto;

import com.sanhua.marketingcost.entity.BomRawHierarchy;
import java.math.BigDecimal;
import java.util.List;

/** 本次计价树中一处包装的结算明细。材料用量已沿路径连乘，包装底数由包装汇总统一处理。 */
public record PackageBomSelection(BomRawHierarchy parent, List<Material> materials) {
  public PackageBomSelection {
    materials = List.copyOf(materials);
  }

  public record Material(BomRawHierarchy source, String path, List<Layer> layers) {
    public Material {
      layers = List.copyOf(layers);
    }
  }

  public record Layer(String sourcePath, String materialCode, String shape, BigDecimal quantity) {}

  public Material line(int lineNo) {
    return materials.get(lineNo - 1);
  }
}
