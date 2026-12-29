package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest.Item;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Node;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingSourceQuery.Assessment;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingSourceQuery.State;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 把原材料和毛坯挂在本次确实缺下级的节点。相同料号在两个位置可以使用不同的用料。 */
@Component
public final class TechnicalBomManufacturing {
  private final TechnicalDataManufacturingApplicationService manufacturing;
  private final TechnicalBomSubtree subtrees;
  private final OaMessageCodec json;

  TechnicalBomManufacturing(TechnicalDataManufacturingApplicationService manufacturing,
      TechnicalBomSubtree subtrees, OaMessageCodec json) {
    this.manufacturing = manufacturing;
    this.subtrees = subtrees;
    this.json = json;
  }

  TechnicalBomContent attach(QuoteTechTask task, QuoteTechProduct product, Long versionId,
      QuoteBomReadContext context, TechnicalBomContent bom, TechnicalBomContent previous, Map<String,Item> changes,
      TechnicalDataActor actor) {
    Map<String,Item> edits = changes == null ? Map.of() : changes;
    var prior = new HashMap<String, Node>();
    if (sameSource(bom, previous)) {
      for (var node : previous.nodes()) if (node.rawMaterial() != null) prior.put(node.input().hierarchy(), node);
    }
    // 已补用料独占 .1。后来新增普通下级时，仍需按原母件复核并重新挂接这份用料。
    var expanded = new HashSet<String>();
    bom.edits().forEach((path, edit) -> {
      if ("ADD".equals(edit.action())) expanded.add(TechnicalBomRows.parent(path));
    });
    var missing = bom.nodes().stream().filter(n -> n.pending() != null && "RAW".equals(n.pending().kind())
        || expanded.contains(n.input().hierarchy()) && compatible(n, prior.get(n.input().hierarchy())))
        .collect(Collectors.toMap(n -> n.input().hierarchy(), n -> n, (a,b) -> {
          throw new IllegalArgumentException("自制件层级重复");
        }, LinkedHashMap::new));
    if (!missing.keySet().containsAll(edits.keySet()) || edits.values().stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("用料对应的零件已变化，请重新核对 BOM");
    if (missing.isEmpty()) return bom;

    var parents = new ArrayList<TechnicalDataManufacturingSourceQuery.Node>();
    var items = new ArrayList<Item>();
    var previousRows = new ArrayList<RawMaterial>();
    var pathById = new HashMap<String,String>();
    for (var entry : missing.entrySet()) {
      var path = entry.getKey();
      var node = entry.getValue();
      var item = edits.get(path);
      if (compatible(node, prior.get(path))) {
        var priorMaterial = prior.get(path).rawMaterial();
        previousRows.add(priorMaterial);
        if (item == null) item = restore(priorMaterial);
      }
      if (item == null) continue;
      if (item.getReuseReference() != null || !Set.of("毛坯加工", "原材料加工").contains(Objects.toString(item.getProcessType(), "")))
        throw new IllegalArgumentException(path + " 请选择原材料加工或毛坯加工");
      // 客户端指定树位置和本次录入值。母件、原始单重及用量均由服务端重新读取。
      var row = node.input();
      long id = Long.parseLong(json.dataFingerprint(List.of(path,node.resolvedMaterialCode())).substring(0,12),16);
      if (pathById.put(Long.toString(id), path) != null) throw new IllegalArgumentException("自制件位置重复，请核对 BOM");
      var drawing = row.drawing() == null ? row.model() : row.drawing().code();
      parents.add(new TechnicalDataManufacturingSourceQuery.Node(id, path, TechnicalBomRows.parent(path), row.name(),
          drawing, row.material(), row.quantity(), row.netWeight(), row.netWeightUnit(), node.resolvedMaterialCode(),
          State.MISSING_RAW, TechnicalBomContent.Pending.raw().message(), List.of()));
      item.setParentSourceNodeId(id);
      items.add(item);
    }
    if (items.isEmpty()) return bom;
    var assessment = new Assessment(versionId, context.accountingMonth(), json.dataFingerprint(parents), parents, null);
    var materials = manufacturing.prepareForBom(task, product, assessment, items, previousRows, actor);
    var catalog = subtrees.catalog(context, materials.stream().filter(raw -> !raw.evidence().manualRaw())
        .map(RawMaterial::rawMaterialNo).collect(Collectors.toSet()));
    var byPath = materials.stream().collect(Collectors.toMap(raw -> pathById.get(raw.parentSourceNodeId()), raw -> raw));
    var result = new ArrayList<Node>();
    for (var node : bom.nodes()) {
      var path = node.input().hierarchy();
      if (path.endsWith(".1") && byPath.containsKey(TechnicalBomRows.parent(path)))
        throw new IllegalArgumentException("层级 " + path + " 已有补录用料，请刷新后再新增");
    }
    if (bom.nodes().size() + materials.size() > TechnicalBomRows.MAX_ROWS)
      throw new IllegalArgumentException("补用料后 BOM 超过 5000 个节点");
    for (var node : bom.nodes()) {
      var raw = byPath.get(node.input().hierarchy());
      if (raw == null) result.add(node);
      else {
        result.add(node.withMaterial(raw));
        result.add(child(node, raw, catalog.get(raw.rawMaterialNo())));
      }
    }
    return bom.withNodes(result);
  }

  static boolean sameSource(TechnicalBomContent bom, TechnicalBomContent previous) {
    if (previous == null || !Objects.equals(bom.scope(), previous.scope())) return false;
    if (bom.upload() != null) return previous.upload() != null && bom.upload().sha256().equals(previous.upload().sha256());
    return previous.reference() != null && bom.reference().productCode().equals(previous.reference().productCode());
  }

  private static boolean compatible(Node node, Node previous) {
    if (previous == null || !Objects.equals(previous.resolvedMaterialCode(), node.resolvedMaterialCode())) return false;
    var a = node.input();
    var b = previous.input();
    return Objects.equals(a.material(), b.material()) && Objects.equals(a.attribute(), b.attribute())
        && Objects.equals(a.model(), b.model()) && Objects.equals(a.specification(), b.specification())
        && Objects.equals(a.netWeightUnit(), b.netWeightUnit()) && (a.netWeight() == null
            ? b.netWeight() == null : b.netWeight() != null && a.netWeight().compareTo(b.netWeight()) == 0);
  }

  private static Item restore(RawMaterial raw) {
    var item = new Item();
    var evidence = raw.evidence();
    item.setRawMaterialNo(raw.rawMaterialNo());
    item.setRawMaterialDrawingNo(raw.rawMaterialDrawingNo());
    item.setRawMaterialModel(evidence.rawMaterialModel());
    item.setRawUnit(raw.unit());
    item.setMaterialBasis(evidence.materialBasis());
    item.setProcessType(evidence.processType());
    item.setGrossWeightKg(raw.grossWeightKg());
    item.setNetLengthMm(raw.netLengthMm());
    if (evidence.manualNetWeight()) item.setNetWeightG(raw.netWeightKg().movePointRight(3));
    if (evidence.scrapMappings().size() == 1) {
      var scrap = evidence.scrapMappings().getFirst();
      if ("MANUAL".equals(scrap.entryMode())) item.setScrapText(scrap.materialNo());
      else item.setScrapMaterialNo(scrap.materialNo());
    }
    item.setNoScrap("NO_SCRAP_CONFIRMED".equals(evidence.scrapStatus()));
    return item;
  }

  private static Node child(Node parent, RawMaterial raw, MaterialMasterRaw master) {
    var path = parent.input().hierarchy() + ".1";
    if (path.split("\\.").length > TechnicalBomRows.MAX_DEPTH) throw new IllegalArgumentException("补用料后层级过深");
    if (Objects.equals(raw.parentMaterialNo(), raw.rawMaterialNo())) throw new IllegalArgumentException("用料不能是母件自身");
    var evidence = raw.evidence();
    var row = new TechnicalBomRows.Row(parent.input().lineNo(), path, raw.rawMaterialNo(), evidence.rawMaterialName(),
        evidence.rawMaterialModel(), evidence.rawMaterialSpec(), raw.quantityPerParent(), raw.unit(), "采购件",
        master == null ? null : master.getGlobalSeg4Material(), null, null);
    var category = master == null ? ElectronicDrawingBomScope.DRAWING_NODE : master.getMainCategoryCode();
    if (TechnicalBomRows.blank(category)) throw new IllegalArgumentException("请核对 " + raw.rawMaterialNo() + " 的主分类");
    return new Node(row, raw.rawMaterialNo(), category, master == null ? null : master.getMainCategoryName(),
        master == null ? null : master.getCostElement(), raw.unit(), raw.quantityPerParent(),
        parent.quantityPerTop().multiply(raw.quantityPerParent()), null);
  }
}
