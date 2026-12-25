package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSelection;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomScope;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomAssembler.ElectronicNode;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Node;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomRows.Row;
import java.util.*;
import org.springframework.stereotype.Component;

/** 上传原表只保存技术确认值，候选、价格及组分行均按本单组织和原始型号重新取得。 */
@Component
public final class TechnicalBomRecipes {
  private final MaterialMasterRawMapper materials;
  private final TechnicalBomSubtree subtrees;
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final TechnicalDataMaterialPriceQuery prices;

  TechnicalBomRecipes(MaterialMasterRawMapper materials, TechnicalBomSubtree subtrees,
      ElectronicDrawingWorkflowContextPort contexts, TechnicalDataMaterialPriceQuery prices) {
    this.materials = materials;
    this.subtrees = subtrees;
    this.contexts = contexts;
    this.prices = prices;
  }

  public record Options(List<ElectronicDrawingRecipe.Component> recipeComponents,
      List<TechnicalDataMaterialPriceQuery.PriceRequirement> priceRequirements) {}

  static List<String> models(Row row) {
    return row.drawing() == null ? List.of()
        : ElectronicDrawingRecipe.models(row.drawing().code(), row.name(), row.material());
  }

  Options options(TechnicalBomContent.Scope scope, Node node) {
    var parts = components(scope, node);
    var codes = new LinkedHashSet<String>();
    for (var part : parts) {
      if (part.materialNo() != null) codes.add(part.materialNo());
      part.candidates().forEach(candidate -> codes.add(candidate.materialNo()));
    }
    var work = contexts.load(scope.oaFormItemId(), scope.businessUnit(), scope.priceOrgCode(), scope.accountingMonth());
    return new Options(parts, prices.checkDrawingPurchases(work, codes));
  }

  List<ElectronicDrawingRecipe.Component> components(TechnicalBomContent.Scope scope, Node node) {
    var models = models(node.input());
    var saved = node.selection() == null ? null : node.selection().components();
    if (models.isEmpty() || saved == null && (node.pending() == null || !"RECIPE".equals(node.pending().kind())))
      throw new IllegalArgumentException("请选择上传明细中的配方行");
    var catalog = materials.selectDrawingRecipeCandidates(models, scope.materialOrgCode());
    var parts = new ArrayList<ElectronicDrawingRecipe.Component>();
    for (String model : models) {
      var part = ElectronicDrawingRecipe.component(model, catalog, null);
      var entry = saved == null ? null : saved.stream().filter(value -> model.equals(value.model())).findFirst().orElse(null);
      if (entry != null) {
        var selected = catalog.stream().filter(raw -> raw.getMaterialCode().equals(entry.materialNo())).findFirst().orElse(null);
        if (selected != null || part.candidates().isEmpty())
          part = new ElectronicDrawingRecipe.Component(model, entry.materialNo(), selected == null ? model : selected.getMaterialName(),
              selected == null ? entry.unit() : selected.getUnit(), entry.quantityPerParent(), part.candidates(), entry.materialNo());
      }
      parts.add(part);
    }
    return List.copyOf(parts);
  }

  record Group(List<ElectronicDrawingSourceNode> parts) {
    TechnicalBomSelection selection() {
      var confirmed = parts.stream().map(part -> new ElectronicDrawingRecipe.Entry(part.getDrawingCode(),
          part.getResolvedMaterialCode(), part.getQty(), part.getQuantityUnit())).toList();
      return new TechnicalBomSelection(null, null, null, null, null, confirmed);
    }
  }

  /** 只拆原表末级。负数节点号仅用于本次内存组树，与原表行号和正式图库 ID 隔离。 */
  Map<Long,Group> expand(QuoteBomReadContext context,
      List<ElectronicDrawingSourceNode> sources, Map<String,TechnicalBomSelection> choices) {
    var parents = new HashSet<String>();
    for (var node : sources) parents.add(node.getParentSourceSequence());
    var groups = new LinkedHashMap<ElectronicDrawingSourceNode,List<String>>();
    var codes = new LinkedHashSet<String>();
    for (var node : sources) {
      var choice = choices.get(node.getSourceSequence());
      if (choice == null) continue;
      var models = parents.contains(node.getSourceSequence()) ? List.<String>of()
          : ElectronicDrawingRecipe.models(node.getDrawingCode(), node.getSourceName(), node.getMaterial());
      if (models.isEmpty()) {
        if (choice.components() != null) throw new IllegalArgumentException("只有末级配方可以填写组分用料");
        continue;
      }
      if (choice.components() == null || choice.materialCode() != null || choice.supplyMode() != null
          || choice.itemNo() != null || choice.unitUsage() != null || choice.unit() != null)
        throw new IllegalArgumentException(node.getSourceName() + " 请按配方分别确认组分用料");
      groups.put(node, models);
      for (var entry : choice.components())
        if (entry != null && entry.materialNo() != null && !entry.materialNo().isBlank()) codes.add(entry.materialNo().trim());
    }
    if (groups.isEmpty()) return Map.of();
    var catalog = materials.selectDrawingRecipeCandidates(groups.values().stream().flatMap(List::stream).distinct().toList(),
        context.materialOrganizationCode());
    var selected = subtrees.catalog(context, codes);
    var expanded = new LinkedHashMap<Long,Group>();
    groups.forEach((parent, models) -> {
      String path = parent.getSourceSequence();
      var expected = models.stream().map(model -> ElectronicDrawingRecipe.component(model, catalog, null)).toList();
      var parts = ElectronicDrawingRecipe.resolve(parent, expected, choices.get(path).components(), selected::get);
      for (int i = 0; i < parts.size(); i++) parts.get(i).setId(-(parent.getId() * 2 + i));
      expanded.put(parent.getId(), new Group(parts));
    });
    return expanded;
  }

  static Node child(Node parent, int index, ElectronicDrawingSourceNode part, ElectronicNode actual,
      Map<String,MaterialMasterRaw> catalog) {
    if (actual == null || actual.effectiveNature() != ElectronicDrawingHybridBomAssembler.Nature.PURCHASE)
      throw new IllegalArgumentException(part.getDrawingCode() + " 未能按采购件核算，请核对料号及核算规则");
    var material = actual.material();
    var raw = catalog.get(material.materialCode());
    var qty = ElectronicDrawingHybridBomAssembler.electronicQuantity(actual);
    String category = raw == null ? ElectronicDrawingBomScope.DRAWING_NODE : material.mainCategoryCode();
    if (TechnicalBomRows.blank(category)) throw new IllegalArgumentException(part.getDrawingCode() + " 请核对料品主分类");
    var input = new Row(parent.input().lineNo(), parent.input().hierarchy() + "." + index, material.materialCode(),
        material.materialName(), part.getDrawingCode(), material.materialSpec(), qty, material.unit(), "采购件",
        part.getDrawingCode(), null, null);
    return new Node(input, material.materialCode(), category, raw == null ? null : raw.getMainCategoryName(),
        material.costElementCode(), material.unit(), qty, parent.quantityPerTop().multiply(qty), null);
  }
}
