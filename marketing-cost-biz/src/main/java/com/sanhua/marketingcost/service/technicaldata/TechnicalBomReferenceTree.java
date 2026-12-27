package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomReferenceEdit;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSaveRequest;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingPartIdentity;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.ReferenceLine;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomRows.Row;
import java.math.BigDecimal;
import java.util.*;

/** 首次选用从 U9 展开，续编从本产品保存的树开始。客户端只提供编辑命令和各位置用量。 */
final class TechnicalBomReferenceTree {
  record Input(List<Row> rows, TechnicalBomContent.Reference reference, Map<String,ReferenceLine> lines,
      Map<String,String> manualCodes) {}

  private final Map<String,Row> rows = new LinkedHashMap<>();
  private final Map<String,ReferenceLine> lines = new LinkedHashMap<>();
  private final Map<String,String> manualCodes = new HashMap<>();
  private final TechnicalBomReferenceQuery references;
  private final QuoteBomReadContext context;

  private TechnicalBomReferenceTree(TechnicalBomReferenceQuery references, QuoteBomReadContext context) {
    this.references = references;
    this.context = context;
  }

  static Input build(TechnicalBomReferenceQuery references, QuoteBomReadContext context,
      TechnicalBomReferenceQuery.Result source, TechnicalBomSaveRequest request, boolean preview) {
    var tree = new TechnicalBomReferenceTree(references, context);
    source.rows().forEach(row -> tree.rows.put(row.hierarchy(), row));
    tree.lines.putAll(source.sourceLines());
    return tree.edit(source.evidence(), Map.of(), request, preview);
  }

  static Input resume(TechnicalBomReferenceQuery references, QuoteBomReadContext context,
      TechnicalBomContent saved, TechnicalBomSaveRequest request, boolean preview) {
    var tree = new TechnicalBomReferenceTree(references, context);
    var previous = changes(saved.edits(), saved.replacements());
    // 已补的用料由制造模块挂接，不把它当成可编辑的普通下级。
    for (var node : saved.sourceNodes()) {
      var path = node.input().hierarchy();
      tree.rows.put(path, node.input());
      if (node.reference() != null) tree.lines.put(path, node.reference());
      var edit = previous.get(path);
      if (edit != null && edit.manual() != null) tree.manualCodes.put(path, node.resolvedMaterialCode());
    }
    return tree.edit(saved.reference(), previous, request, preview);
  }

  private Input edit(TechnicalBomContent.Reference evidence, Map<String,TechnicalBomReferenceEdit> previous,
      TechnicalBomSaveRequest request, boolean preview) {
    var edits = changes(request.getEdits(), request.getReplacements());
    var amounts = request.getQuantities();
    if (amounts == null) throw invalid("请填写参考 BOM 用量");
    // 页面每次传全部编辑。删除自增的行表现为撤回 ADD，原树上的行则显式传 REMOVE。
    var paths = new TreeSet<>(previous.keySet());
    paths.addAll(edits.keySet());
    var changed = new HashSet<String>();
    var removedChildren = new HashSet<String>();
    for (String path : paths) {
      var edit = edits.get(path);
      var before = previous.get(path);
      if (hasChangedParent(path, changed)) {
        if (edit != null) apply(path, edit, amounts.get(path));
        continue;
      }
      if (edit != null && edit.equals(before)) {
        requireQuantity(path, edit, amounts.get(path));
        continue;
      }
      changed.add(path);
      if (before != null && "ADD".equals(before.action())) {
        removeBranch(path);
        if (edit == null) {
          String parent = TechnicalBomRows.parent(path);
          if (parent != null) removedChildren.add(parent);
          continue;
        }
      }
      if (edit == null) throw invalid("请保留已保存的编辑，或重新引用 BOM");
      apply(path, edit, amounts.get(path));
    }
    for (var parent : removedChildren) restorePurchase(parent, edits.get(parent));
    if (!rows.keySet().containsAll(amounts.keySet()) || !preview && !amounts.keySet().equals(rows.keySet()))
      throw invalid("参考BOM节点不完整，请重新核对替换物料和用量");
    var keys = rows.keySet().stream();
    if (!edits.isEmpty()) keys = keys.sorted(TechnicalBomReferenceTree::comparePaths);
    var ordered = new ArrayList<Row>();
    for (var path : keys.toList()) {
      var row = rows.get(path);
      int line = edits.isEmpty() ? row.lineNo() : ordered.size() + 2;
      ordered.add(withQuantity(row, path, line, amounts.getOrDefault(path, row.quantity())));
    }
    return new Input(List.copyOf(ordered), evidence, Map.copyOf(lines), Map.copyOf(manualCodes));
  }

  private static boolean hasChangedParent(String path, Set<String> changed) {
    for (String parent = TechnicalBomRows.parent(path); parent != null; parent = TechnicalBomRows.parent(parent))
      if (changed.contains(parent)) return true;
    return false;
  }

  private static Map<String,TechnicalBomReferenceEdit> changes(Map<String,TechnicalBomReferenceEdit> operations,
      Map<String,String> replacements) {
    var edits = new LinkedHashMap<String,TechnicalBomReferenceEdit>();
    if (operations != null) edits.putAll(operations);
    if (replacements != null) replacements.forEach((path, code) -> {
      if (edits.containsKey(path)) throw invalid("同一层级不能重复换件：" + path);
      edits.put(path, new TechnicalBomReferenceEdit("REPLACE", code, null));
    });
    if (edits.size() > TechnicalBomRows.MAX_ROWS || edits.containsValue(null) || edits.containsKey(null))
      throw invalid("参考BOM编辑节点无效");
    return edits;
  }

  private static void requireQuantity(String path, TechnicalBomReferenceEdit edit, BigDecimal quantity) {
    if ("REMOVE".equals(edit.action())) return;
    if (quantity == null || quantity.signum() <= 0 && ("ADD".equals(edit.action()) || edit.manual() != null))
      throw invalid("层级 " + path + " 请填写大于 0 的实际用量");
  }

  private void apply(String path, TechnicalBomReferenceEdit edit, BigDecimal quantity) {
    var original = rows.get(path);
    String parent = TechnicalBomRows.parent(path);
    boolean adding = "ADD".equals(edit.action());
    if (adding) {
      if (original != null) throw invalid("新增位置已存在，请刷新 BOM：" + path);
      if (parent != null && !rows.containsKey(parent)) throw invalid("找不到直接父件：" + parent);
      if (parent != null) expandPurchase(parent);
    } else {
      if (original == null) throw invalid("参考BOM编辑节点不存在：" + path);
      if ("REMOVE".equals(edit.action())) {
        if (edit.manual() != null || edit.materialCode() != null) throw invalid("删除节点不能同时换件");
        removeBranch(path);
        return;
      }
      if (!"REPLACE".equals(edit.action())) throw invalid("请明确新增、换件或删除操作");
      if (edit.manual() == null && !manualCodes.containsKey(path)
          && Objects.equals(original.materialCode(), edit.materialCode())) return;
      removeBranch(path);
    }
    if ((edit.manual() == null) == (edit.materialCode() == null)) throw invalid("请选择一个 U9 料号或手工填写零件");
    requireQuantity(path, edit, quantity);
    if (edit.manual() != null) {
      rows.put(path, manualPart(path, edit.manual(), quantity));
    } else {
      var part = references.catalogBranch(context, path, quantity, edit.materialCode());
      rows.put(path, part.row());
      for (var child : part.children()) {
        String key = path + "." + child.hierarchy();
        rows.put(key, withQuantity(child, key, child.lineNo(), child.quantity()));
        lines.put(key, part.lines().get(child.hierarchy()));
      }
    }
    if (rows.size() > TechnicalBomRows.MAX_ROWS) throw invalid("编辑后BOM子件不能超过5000行");
    String code = rows.get(path).materialCode();
    for (String ancestor = parent; ancestor != null; ancestor = TechnicalBomRows.parent(ancestor)) {
      if (code.equalsIgnoreCase(rows.get(ancestor).materialCode()))
        throw invalid("层级 " + path + " 不能把上级零件 " + code + " 加入自身下级");
    }
  }

  /** 整件采购会截断下级。只在本次新增了直接用料时展开，去掉这些用料后自然恢复原属性。 */
  private void expandPurchase(String path) {
    var row = rows.get(path);
    if (!"采购件".equals(row.attribute())) return;
    if (manualCodes.containsKey(path)) {
      var assembly = new TechnicalBomReferenceEdit.Manual(row.name(), row.model(), "制造件", row.unit());
      rows.put(path, manualPart(path, assembly, row.quantity()));
    } else {
      rows.put(path, new Row(row.lineNo(), path, row.materialCode(), row.name(), row.model(), row.specification(),
          row.quantity(), row.unit(), "制造件", row.material(), row.netWeight(), row.netWeightUnit()));
    }
  }

  /** 撤回最后一个新增用料时才检查母件的原属性，不重新读取或展开参考 BOM。 */
  private void restorePurchase(String path, TechnicalBomReferenceEdit edit) {
    var row = rows.get(path);
    if (!"制造件".equals(row.attribute()) || rows.keySet().stream().anyMatch(k -> k.startsWith(path + "."))) return;
    if (edit != null && edit.manual() != null) {
      rows.put(path, manualPart(path, edit.manual(), row.quantity()));
      return;
    }
    var line = lines.get(path);
    var org = line != null && line.materialOrgCode() != null ? line.materialOrgCode() : context.materialOrganizationCode();
    if (references.purchased(row.materialCode(), org))
      rows.put(path, new Row(row.lineNo(), path, row.materialCode(), row.name(), row.model(), row.specification(),
          row.quantity(), row.unit(), "采购件", row.material(), row.netWeight(), row.netWeightUnit()));
  }

  private Row manualPart(String path, TechnicalBomReferenceEdit.Manual part, BigDecimal quantity) {
    String model = DrawingPartIdentity.value(part.model());
    String name = DrawingPartIdentity.value(part.name());
    String unit = DrawingPartIdentity.value(part.unit());
    if (name == null || name.length() > 128) throw invalid("层级 " + path + " 请填写零件名称，最多128字");
    if (model == null || model.length() > 128) throw invalid("层级 " + path + " 请填写型号或料号，最多128字");
    if (unit == null || unit.length() > 20) throw invalid("层级 " + path + " 请填写用量单位，最多20字");
    String mode = switch (Objects.toString(part.attribute(), "")) {
      case "采购件" -> "PURCHASE";
      case "制造件" -> "MANUFACTURE";
      case "委外加工件" -> "OUTSOURCE";
      default -> throw invalid("层级 " + path + " 请选择采购件、制造件或委外加工件");
    };
    manualCodes.put(path, ElectronicDrawingSupplyMode.costingCode(mode, model));
    return new Row(0, path, model, name, model, ElectronicDrawingSupplyMode.priceSpecification(mode, model),
        quantity, unit, part.attribute(), null, null, null);
  }

  private void removeBranch(String path) {
    String prefix = path + ".";
    rows.keySet().removeIf(key -> key.equals(path) || key.startsWith(prefix));
    lines.keySet().removeIf(key -> key.equals(path) || key.startsWith(prefix));
    manualCodes.keySet().removeIf(key -> key.equals(path) || key.startsWith(prefix));
  }

  private static int comparePaths(String left, String right) {
    var a = left.split("\\.");
    var b = right.split("\\.");
    for (int i = 0; i < Math.min(a.length, b.length); i++) {
      int compared = Integer.compare(a[i].length(), b[i].length());
      if (compared == 0) compared = a[i].compareTo(b[i]);
      if (compared != 0) return compared;
    }
    return Integer.compare(a.length, b.length);
  }

  private static Row withQuantity(Row row, String path, int line, BigDecimal quantity) {
    return new Row(line, path, row.materialCode(), row.name(), row.model(), row.specification(),
        quantity, row.unit(), row.attribute(), row.material(), row.netWeight(), row.netWeightUnit());
  }

  private static TechnicalDataTaskException invalid(String message) {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST, message);
  }
}
