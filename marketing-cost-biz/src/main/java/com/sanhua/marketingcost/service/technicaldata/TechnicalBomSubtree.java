package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.SubBomQuery;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.SubBomResult;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort.U9Node;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Node;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Pending;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 将图库和 U9 共同使用的有效子 BOM 挂到本单位置。源行与母件底数仍可追溯。 */
@Component
public final class TechnicalBomSubtree {
  private final ElectronicDrawingU9SubBomPort subtrees;
  private final MaterialMasterRawMapper materials;

  TechnicalBomSubtree(ElectronicDrawingU9SubBomPort subtrees, MaterialMasterRawMapper materials) {
    this.subtrees = subtrees;
    this.materials = materials;
  }

  SubBomResult lookup(QuoteBomReadContext context, String code) {
    return subtrees.query(new SubBomQuery(context.oaNo(), context.oaFormItemId(), code, context.accountingMonth(),
        context.priceOrgCode(), context.materialOrganizationCode(), context.businessUnitType(), null, context.bomEffectiveDate()));
  }

  Map<String, MaterialMasterRaw> catalog(QuoteBomReadContext context, Collection<String> codes) {
    if (codes.isEmpty()) return Map.of();
    return materials.selectByLatestBatchAndCodes(codes, null, context.materialOrganizationCode()).stream()
        .collect(Collectors.toMap(MaterialMasterRaw::getMaterialCode, row -> row, (a,b) -> {
          throw new IllegalArgumentException("本组织料号重复，请核对料品档案 " + a.getMaterialCode());
        }));
  }

  List<Node> children(QuoteBomReadContext context, Node parent, SubBomResult result,
      Map<String, MaterialMasterRaw> catalog) {
    if (result == null || result.status() == ElectronicDrawingU9SubBomPort.Status.NOT_FOUND) return List.of();
    if (result.status() != ElectronicDrawingU9SubBomPort.Status.AVAILABLE || result.nodes().isEmpty()
        || !Objects.equals(result.parentMaterialCode(), parent.resolvedMaterialCode())
        || !Objects.equals(result.materialOrganizationCode(), context.materialOrganizationCode())
        || !Objects.equals(result.priceOrgCode(), context.priceOrgCode()))
      throw new IllegalArgumentException(parent.input().name() + " 的 U9 下级未查清，请重试");
    Map<String,List<U9Node>> byParent = new HashMap<>();
    Set<String> keys = new HashSet<>();
    for (var row : result.nodes()) {
      if (row.nodeKey() == null || !keys.add(row.nodeKey())) throw new IllegalArgumentException("U9 下级行标识重复或缺失");
      byParent.computeIfAbsent(row.parentNodeKey(), ignored -> new ArrayList<>()).add(row);
    }
    var nodes = new ArrayList<Node>();
    append(parent, null, byParent, catalog, new HashSet<>(), nodes);
    if (nodes.size() != result.nodes().size()) throw new IllegalArgumentException("U9 下级存在未连接的子件");
    return nodes;
  }

  private void append(Node parent, String key, Map<String,List<U9Node>> byParent, Map<String,MaterialMasterRaw> catalog,
      Set<String> ancestors, List<Node> result) {
    if (!ancestors.add(parent.resolvedMaterialCode())) throw new IllegalArgumentException("U9 子件循环引用 " + parent.resolvedMaterialCode());
    int index = 0;
    for (var source : byParent.getOrDefault(key, List.of())) {
      var path = parent.input().hierarchy() + "." + (++index);
      if (path.split("\\.").length > TechnicalBomRows.MAX_DEPTH || result.size() >= TechnicalBomRows.MAX_ROWS)
        throw new IllegalArgumentException("U9 下级超过 BOM 层数或行数限制");
      var code = source.materialCode();
      if (code == null || ancestors.contains(code)) throw new IllegalArgumentException("U9 料号缺失或循环引用 " + path);
      var master = catalog.get(code);
      var relative = TechnicalBomReferenceQuery.relative(source.qtyPerParent(), source.parentBaseQty());
      var total = parent.quantityPerTop().multiply(relative);
      var shape = TechnicalBomReferenceQuery.attribute(source.shapeAttr());
      if (shape == null || source.unit() == null) throw new IllegalArgumentException("请核对 " + code + " 的 U9 属性和单位");
      String category = master == null ? null : master.getMainCategoryName();
      boolean leaf = !byParent.containsKey(source.nodeKey());
      if (!leaf && "采购件".equals(shape)) throw new IllegalArgumentException("U9 采购件不应有子件 " + code);
      var net = master == null ? null : TechnicalBomReferenceQuery.netWeight(master);
      var input = new TechnicalBomRows.Row(parent.input().lineNo(), path, code, source.materialName(), source.materialModel(),
          source.materialSpec(), relative, source.unit(), shape, master == null ? null : master.getGlobalSeg4Material(),
          net, net == null ? null : "g");
      var evidence = new TechnicalBomContent.ReferenceLine(source.sourceRawHierarchyId(), source.sourceU9BomId(),
          source.nodeKey(), source.bomVersion(), source.qtyPerParent(), source.parentBaseQty(), relative);
      Pending pending = leaf && total.signum() > 0 && needsMaterial(shape, category) ? Pending.raw() : null;
      String mainCategory = master == null ? source.mainCategoryCode() : master.getMainCategoryCode();
      if (TechnicalBomRows.blank(mainCategory)) pending = new Pending("RETRY", "请核对料品主分类后重新检查", List.of());
      var node = new Node(input, code, mainCategory, category, source.costElementCode(), source.unit(), relative,
          total, evidence, pending, null);
      result.add(node);
      if (!leaf) append(node, source.nodeKey(), byParent, catalog, ancestors, result);
    }
    ancestors.remove(parent.resolvedMaterialCode());
  }

  static boolean needsMaterial(String shape, String category) {
    return ("制造件".equals(shape) || "委外加工件".equals(shape)) && !"包装组件".equals(category);
  }
}
