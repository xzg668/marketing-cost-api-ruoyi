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

/** 预览、保存、再提交都从同一份参考来源按层级重建。编辑仅描述与原树的差异，不接受客户端提交整棵树。 */
final class TechnicalBomReferenceTree {
  record Input(List<Row> rows, TechnicalBomContent.Reference reference, Map<String,ReferenceLine> lines,
      Map<String,String> manualCodes) {}

  private final Map<String,Row> rows = new LinkedHashMap<>();
  private final Map<String,ReferenceLine> lines;
  private final Map<String,String> manualCodes = new HashMap<>();
  private final TechnicalBomReferenceQuery references;
  private final QuoteBomReadContext context;

  private TechnicalBomReferenceTree(TechnicalBomReferenceQuery references, QuoteBomReadContext context,
      TechnicalBomReferenceQuery.Result source) {
    this.references = references;
    this.context = context;
    source.rows().forEach(row -> rows.put(row.hierarchy(), row));
    lines = new LinkedHashMap<>(source.sourceLines());
  }

  static Input build(TechnicalBomReferenceQuery references, QuoteBomReadContext context,
      TechnicalBomReferenceQuery.Result source, TechnicalBomSaveRequest request, boolean preview) {
    var tree = new TechnicalBomReferenceTree(references, context, source);
    var edits = changes(request);
    var amounts = request.getQuantities();
    if (amounts == null) throw invalid("请填写参考 BOM 用量");
    // 父件先换，才知道新的下级有哪些。旧草稿的换件也在同一棵树上处理。
    for (String path : edits.keySet().stream().sorted().toList()) {
      tree.apply(path, edits.get(path), amounts.get(path));
    }
    if (!tree.rows.keySet().containsAll(amounts.keySet()) || !preview && !amounts.keySet().equals(tree.rows.keySet()))
      throw invalid("参考BOM节点不完整，请重新核对替换物料和用量");
    var keys = tree.rows.keySet().stream();
    if (!edits.isEmpty()) keys = keys.sorted(TechnicalBomReferenceTree::comparePaths);
    var ordered = new ArrayList<Row>();
    for (var path : keys.toList()) {
      var row = tree.rows.get(path);
      int line = edits.isEmpty() ? row.lineNo() : ordered.size() + 2;
      ordered.add(withQuantity(row, path, line, amounts.getOrDefault(path, row.quantity())));
    }
    return new Input(List.copyOf(ordered), source.evidence(), Map.copyOf(tree.lines), Map.copyOf(tree.manualCodes));
  }

  private static Map<String,TechnicalBomReferenceEdit> changes(TechnicalBomSaveRequest request) {
    var edits = new LinkedHashMap<String,TechnicalBomReferenceEdit>();
    if (request.getEdits() != null) edits.putAll(request.getEdits());
    if (request.getReplacements() != null) request.getReplacements().forEach((path, code) -> {
      if (edits.containsKey(path)) throw invalid("同一层级不能重复换件：" + path);
      edits.put(path, new TechnicalBomReferenceEdit("REPLACE", code, null));
    });
    if (edits.size() > TechnicalBomRows.MAX_ROWS || edits.containsValue(null) || edits.containsKey(null))
      throw invalid("参考BOM编辑节点无效");
    return edits;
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
      if (edit.manual() == null && Objects.equals(original.materialCode(), edit.materialCode())) return;
      removeBranch(path);
    }
    if ((edit.manual() == null) == (edit.materialCode() == null)) throw invalid("请选择一个 U9 料号或手工填写零件");
    if (quantity == null || quantity.signum() <= 0 && (adding || edit.manual() != null))
      throw invalid("层级 " + path + " 请填写大于 0 的实际用量");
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
