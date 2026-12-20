package com.sanhua.marketingcost.service.settlement;

import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.pathKey;
import static com.sanhua.marketingcost.service.settlement.BomSettlementRowBuildEngine.isPackageComponentParent;

import com.sanhua.marketingcost.dto.PackageBomSelection;
import com.sanhua.marketingcost.dto.PackageBomSelection.Layer;
import com.sanhua.marketingcost.dto.PackageBomSelection.Material;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.BomCostingRowSubRef;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.BeanUtils;

/** 包装费只结算一次。按本次有效形态展开制造件、虚拟层，整购和独立家用在命中处停止。 */
public final class PackageSettlement {
  private final Map<String, BomSettlementNode> byPath = new HashMap<>();
  private final Map<String, List<BomSettlementNode>> children = new HashMap<>();

  public PackageSettlement(List<BomSettlementNode> nodes) {
    for (var node : nodes) {
      var path = pathKey(node.path());
      byPath.put(path, node);
      int slash = path.lastIndexOf('/');
      if (slash > 0) children.computeIfAbsent(path.substring(0, slash), ignored -> new ArrayList<>()).add(node);
    }
  }

  static boolean householdOnly(BomSettlementNode node, Map<String, List<BomSettlementNode>> children,
      Set<String> householdPaths) {
    if (householdPaths.contains(pathKey(node.path()))) return true;
    var below = children.getOrDefault(node.path(), List.of());
    return expand(node) && !below.isEmpty()
        && below.stream().allMatch(child -> householdOnly(child, children, householdPaths));
  }

  private static boolean expand(BomSettlementNode node) {
    var shape = BomSettlementRowBuildEngine.parseShape(node.shapeAttr());
    return shape == QuoteMaterialShape.MANUFACTURE || shape == QuoteMaterialShape.VIRTUAL;
  }

  /** 只探测本次树可达到的路径，整件采购下面的旧原料不参与家用识别。 */
  public Set<String> pricingPaths() {
    var paths = new HashSet<String>();
    var packaging = new HashSet<String>();
    for (var path : byPath.keySet().stream().sorted().toList()) {
      int slash = path.lastIndexOf('/');
      String parent = slash > 0 ? path.substring(0, slash) : "";
      if (packaging.contains(parent)) {
        packaging.add(path);
        if (!paths.contains(parent) || !expand(byPath.get(parent))) continue;
      } else if (isPackageComponentParent(byPath.get(path))) {
        packaging.add(path);
      }
      paths.add(path);
    }
    return paths;
  }

  public void attach(BomCostingRow row, Map<String, BomRawHierarchy> sources, Map<String, String> units,
      List<BomSettlementSubRefCandidate> refs) {
    var root = pathKey(row.getPath());
    var parent = source(byPath.get(root), sources, units);
    var materials = new ArrayList<Material>();
    collect(root, BigDecimal.ONE, List.of(), sources, units, materials);
    row.setPackageSelection(new PackageBomSelection(parent, materials));
    for (var material : materials) {
      var child = material.source();
      if (child.getPath() != null && row.getHouseholdChildPaths().containsKey(child.getPath())) continue;
      var ref = new BomCostingRowSubRef();
      ref.setRefType("PACKAGE_MATERIAL");
      ref.setSubMaterialCode(child.getMaterialCode());
      ref.setSubMaterialName(child.getMaterialName());
      ref.setSubMaterialCategory(child.getMaterialCategory2());
      ref.setSubQtyPerParent(child.getQtyPerParent());
      var total = row.getQtyPerTop().multiply(child.getQtyPerParent());
      var base = parent.getFrozenU9ParentBaseQty();
      ref.setSubQtyPerTop(base != null && base.signum() > 0 ? total.divide(base, 8, RoundingMode.HALF_UP) : total);
      ref.setSubRawHierarchyId(child.getId());
      ref.setSubPath(material.path());
      ref.setBusinessUnitType(row.getBusinessUnitType());
      refs.add(new BomSettlementSubRefCandidate(row.getPath(), ref));
    }
  }

  private void collect(String parent, BigDecimal factor, List<Layer> layers,
      Map<String, BomRawHierarchy> sources, Map<String, String> units, List<Material> materials) {
    for (var node : children.getOrDefault(parent, List.of())) {
      var child = source(node, sources, units);
      var quantity = factor.multiply(node.qtyPerParent());
      if (expand(node)) {
        var path = pathKey(node.path());
        if (!children.containsKey(path)) {
          throw new IllegalArgumentException("包装内" + node.shapeAttr() + "缺少下级材料：" + node.materialCode());
        }
        var next = new ArrayList<>(layers);
        next.add(new Layer(child.getPath(), child.getMaterialCode(), node.shapeAttr(), node.qtyPerParent()));
        collect(path, quantity, next, sources, units, materials);
      } else {
        child.setQtyPerParent(quantity);
        materials.add(new Material(child, node.path(), layers));
      }
    }
  }

  private static BomRawHierarchy source(BomSettlementNode node, Map<String, BomRawHierarchy> sources,
      Map<String, String> units) {
    var raw = sources.get(node.path());
    if (raw == null) throw new IllegalArgumentException("包装计价节点缺少冻结来源：" + node.materialCode());
    var selected = new BomRawHierarchy();
    BeanUtils.copyProperties(raw, selected);
    selected.setShapeAttr(node.shapeAttr());
    selected.setMaterialSpec(node.materialSpec());
    selected.setQtyPerParent(node.qtyPerParent());
    selected.setQtyPerTop(node.qtyPerTop());
    selected.setFrozenPricingUnit(units.get(pathKey(node.path())));
    selected.setPriceOrgCode(node.priceOrgCode());
    return selected;
  }
}
