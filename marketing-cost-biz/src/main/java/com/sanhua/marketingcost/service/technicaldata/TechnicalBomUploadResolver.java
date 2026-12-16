package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSelection;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.service.electronicdrawing.*;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope.Branch;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope.State;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.ElectronicNode;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialMatcher.Match;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Node;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Pending;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomRows.Row;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 九列明细只在内存中还原为图库行。既不创建取图任务，也不写入图库版本。 */
@Component
public final class TechnicalBomUploadResolver {
  private final ElectronicDrawingMaterialMatcher matcher;
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final ElectronicDrawingBomScope scope;
  private final TechnicalBomSubtree subtrees;

  TechnicalBomUploadResolver(ElectronicDrawingMaterialMatcher matcher, ElectronicDrawingWorkflowContextPort contexts,
      ElectronicDrawingBomScope scope, TechnicalBomSubtree subtrees) {
    this.matcher = matcher;
    this.contexts = contexts;
    this.scope = scope;
    this.subtrees = subtrees;
  }

  List<Node> resolve(QuoteBomReadContext context, List<Row> rows, Map<String, TechnicalBomSelection> selections) {
    var choices = selections == null ? Map.<String, TechnicalBomSelection>of() : selections;
    var matches = matcher.match(context.materialOrganizationCode(), rows.stream()
        .map(row -> new ElectronicDrawingMaterialMatcher.Input(row.hierarchy(), row.lineNo(), row.drawing().code(), row.name()))
        .toList()).stream().collect(Collectors.toMap(Match::sourceSequence, Function.identity()));
    if (!matches.keySet().containsAll(choices.keySet()) || choices.values().stream().anyMatch(Objects::isNull))
      throw new IllegalArgumentException("选择的零件已变化，请刷新 BOM 后再选");
    var sources = rows.stream().map(row -> source(row, matches.get(row.hierarchy()), choices.get(row.hierarchy()))).toList();
    var work = contexts.load(context.oaFormItemId(), context.businessUnitType(), context.priceOrgCode(), context.accountingMonth());
    var plan = scope.inspect(work, sources, context.bomEffectiveDate());
    var actual = plan.nodes().stream().collect(Collectors.toMap(ElectronicNode::sourceNodeId, Function.identity()));
    var codes = new LinkedHashSet<String>();
    for (var branch : plan.branches().values()) {
      if (branch.source().getResolvedMaterialCode() != null) codes.add(branch.source().getResolvedMaterialCode());
      if (branch.subBom() != null) branch.subBom().nodes().forEach(node -> codes.add(node.materialCode()));
    }
    var catalog = subtrees.catalog(context, codes);
    var occurrences = TechnicalBomRows.cumulativeQuantities(rows);
    var result = new ArrayList<Node>();
    for (var row : rows) {
      long id = row.lineNo();
      var branch = plan.branches().get(id);
      if (branch != null && branch.state() == State.EXCLUDED) continue;
      var choice = choices.get(row.hierarchy());
      var match = matches.get(row.hierarchy());
      var parent = TechnicalBomRows.parent(row.hierarchy());
      var count = parent == null ? BigDecimal.ONE : occurrences.get(parent);
      var node = resolveLine(row, choice, match, branch, actual.get(id), count, catalog);
      result.add(node);
      if (node.pending() == null && branch.state() == State.U9_READY)
        result.addAll(subtrees.children(context, node, branch.subBom(), catalog));
      if (result.size() > TechnicalBomRows.MAX_ROWS) throw new IllegalArgumentException("展开后 BOM 超过 5000 个节点");
    }
    if (result.isEmpty()) throw new IllegalArgumentException("按本单核算规则过滤后没有可用子件，请核对明细");
    return List.copyOf(result);
  }

  private ElectronicDrawingSourceNode source(Row row, Match match, TechnicalBomSelection choice) {
    var source = new ElectronicDrawingSourceNode();
    source.setId((long) row.lineNo());
    source.setSourceRowNo(row.lineNo());
    source.setSourceSequence(row.hierarchy());
    source.setParentSourceSequence(TechnicalBomRows.parent(row.hierarchy()));
    source.setDrawingCode(row.drawing().code());
    source.setSourceName(row.name());
    source.setMaterial(row.material());
    source.setQty(row.drawing().count());
    source.setReferenceWeight(row.netWeight());
    source.setReferenceWeightUnit(row.netWeightUnit());
    source.setResolvedMaterialCode(match.selectedMaterialCode());
    source.setMatchStatus(match.status().name());
    if (choice == null) return source;
    if (choice.unitUsage() != null && (choice.unitUsage().signum() <= 0 || choice.unitUsage().scale() > 12
        || choice.unitUsage().precision() > 24 || choice.unitUsage().scale() < -12))
      throw new IllegalArgumentException(row.name() + " 的计价用量须大于 0，最多 12 位小数");
    if (choice.materialCode() != null) {
      if (choice.materialCode().isBlank() || choice.materialCode().length() > 64
          || !match.options().isEmpty() && match.options().stream().noneMatch(o -> o.materialCode().equals(choice.materialCode())))
        throw new IllegalArgumentException(row.name() + " 的候选料号已变化，请重新选择");
      source.setResolvedMaterialCode(choice.materialCode());
      source.setMatchStatus(ElectronicDrawingSourceNode.MATCH_MANUAL);
    }
    if (choice.supplyMode() != null) {
      if (source.getResolvedMaterialCode() != null || !match.options().isEmpty()
          || !Set.of("PURCHASE", "MANUFACTURE", "OUTSOURCE").contains(choice.supplyMode())
          || TechnicalBomRows.blank(choice.itemNo()) || choice.itemNo().length() > 128
          || TechnicalBomRows.blank(choice.unit()) || choice.unit().length() > 20)
        throw new IllegalArgumentException(row.name() + " 请先核对料号、供货方式和用量单位");
      source.setMatchStatus("TECH_" + choice.supplyMode());
      source.setTechnicalItemNo(choice.itemNo().trim());
      source.setQuantityUnit(choice.unit().trim());
    }
    return source;
  }

  private Node resolveLine(Row row, TechnicalBomSelection choice, Match match, Branch branch, ElectronicNode actual,
      BigDecimal parentCount, Map<String,MaterialMasterRaw> catalog) {
    if (branch == null) return waiting(row, choice, new Pending("PARENT", "请先确认上级零件", List.of()));
    if (branch.state() == State.ERROR)
      return waiting(row, choice, new Pending("RETRY", branch.message(), List.of()));
    if (actual == null) {
      if (choice != null && choice.materialCode() != null)
        throw new IllegalArgumentException(row.name() + " 所选料号在当前组织无效，请重选");
      var options = candidates(match);
      return waiting(row, choice, options.isEmpty() ? new Pending("SUPPLY", "请选料号或确认供货方式", options)
          : new Pending("MATERIAL", "查到 " + options.size() + " 个料号，请选一个", options));
    }
    var material = actual.material();
    var master = catalog.get(material.materialCode());
    String categoryName = master == null ? null : master.getMainCategoryName();
    String category = material.mainCategoryCode();
    if (ElectronicDrawingBomScope.DRAWING_NODE.equals(material.sourceCategory())) category = material.sourceCategory();
    if (TechnicalBomRows.blank(category))
      return waiting(row, choice, new Pending("RETRY", "请核对 " + material.materialCode() + " 的主分类", List.of()));
    BigDecimal usage;
    try {
      usage = choice != null && choice.unitUsage() != null ? choice.unitUsage()
          : ElectronicDrawingHybridBomAssembler.electronicQuantity(actual).divide(actual.quantity());
    } catch (ElectronicDrawingHybridBomException missing) {
      if (TechnicalBomRows.blank(material.unit()))
        return waiting(row, choice, new Pending("RETRY", "请核对料品档案的单位", List.of()));
      usage = null;
    }
    String attribute = switch (actual.effectiveNature()) {
      case PURCHASE -> "采购件";
      case MANUFACTURE -> "制造件";
      case OUTSOURCE -> "委外加工件";
      case VIRTUAL -> "虚拟件";
    };
    var src = row.drawing();
    var drawing = new TechnicalBomRows.Drawing(src.code(), src.count(), src.importance(), src.risk(), src.note(), usage);
    var net = row.netWeight() == null && master != null ? TechnicalBomReferenceQuery.netWeight(master) : row.netWeight();
    var input = new Row(row.lineNo(), row.hierarchy(), material.materialCode(), row.name(), material.materialModel(),
        material.materialSpec(), src.count(), material.unit(), attribute, row.material(), net, net == null ? null : "g", drawing);
    var quantity = usage == null ? null : src.count().multiply(usage);
    Pending pending = null;
    if (usage == null) pending = new Pending("USAGE", "请填写每个零件的计价用量（" + material.unit() + "）", List.of());
    else if (branch.state() == State.MISSING_RAW && TechnicalBomSubtree.needsMaterial(attribute, categoryName)) pending = Pending.raw();
    return new Node(input, material.materialCode(), category, categoryName, material.costElementCode(),
        material.unit(), quantity, quantity == null ? null : parentCount.multiply(quantity), null, pending, choice);
  }

  static List<TechnicalBomReferenceQuery.Candidate> candidates(Match match) {
    return match.options().stream().map(option -> new TechnicalBomReferenceQuery.Candidate(option.materialCode(),
        option.materialName(), option.materialModel(), option.materialSpec())).toList();
  }

  private static Node waiting(Row row, TechnicalBomSelection choice, Pending action) {
    return new Node(row, null, null, null, null, null, null, null, null, action, choice);
  }
}
