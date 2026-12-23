package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.ingest.QuoteRequestDetailResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteMaterialShapeScope;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.service.QuoteEffectiveBomApplicationService;
import com.sanhua.marketingcost.service.QuoteMaterialChoiceReview;
import com.sanhua.marketingcost.service.bomalternative.QuoteBomAlternativeFeatureSwitch;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomQueryException;
import com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs.SelectionKey;
import com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs;
import com.sanhua.marketingcost.service.pricing.MaterialPriceSourceService;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.stereotype.Service;

/** 报价员在本单内尚未明确选定的物料。只决定本次产品是否可以核算。 */
@Service
public class QuoteMaterialChoices implements QuoteMaterialChoiceReview {
  public static final String REQUIRED = "MATERIAL_CHOICE_REQUIRED";
  public record Pending(List<String> shapes, List<String> alternatives) {
    public int count() { return shapes.size() + alternatives.size(); }
    public String message() {
      var parts = new ArrayList<String>();
      if (!shapes.isEmpty()) parts.add(label("多源物料形态", shapes));
      if (!alternatives.isEmpty()) parts.add(label("标准／替代料", alternatives));
      return "请先在报价单中选择并保存" + String.join("、", parts) + "，再核算本产品";
    }

    private static String label(String kind, List<String> materials) {
      var codes = String.join("、", materials.stream().limit(3).toList());
      return kind + "（" + codes + (materials.size() > 3 ? "等 " + materials.size() + " 项" : "") + "）";
    }
  }

  private final QuoteEffectiveBomApplicationService boms;
  private final QuoteBomAlternativeFeatureSwitch alternatives;
  private final QuoteMaterialShapeInputs shapes;
  private final MaterialPriceSourceService sources;

  public QuoteMaterialChoices(QuoteEffectiveBomApplicationService boms, QuoteBomAlternativeFeatureSwitch alternatives,
      QuoteMaterialShapeInputs shapes, MaterialPriceSourceService sources) {
    this.shapes = shapes;
    this.sources = sources;
    this.boms = boms;
    this.alternatives = alternatives;
  }

  public record Product(long itemId, List<String> shapes, List<String> alternatives) {}
  public record Summary(int shapeCount, int alternativeCount, List<Product> products, List<Long> uncheckedItems) {}

  /** 详情页汇总只读。尚无 BOM 的产品保留自己的准备状态，不能遮住其他产品的待选项。 */
  public Summary summary(QuoteRequestDetailResponse detail, Long itemId) {
    var scopes = new LinkedHashMap<Long, QuoteMaterialShapeScope>();
    var unchecked = new ArrayList<Long>();
    for (var item : detail.getItems()) {
      if (itemId != null && !itemId.equals(item.getId())) continue;
      if (item.isOemCompressor() || detail.getMonthClose() != null
          && detail.getMonthClose().lockedVersions().containsKey(item.getId())) continue;
      try {
        var scope = boms.previewMaterialChoices(detail.getOaNo(), item.getId());
        if (scope != null) scopes.put(item.getId(), scope);
      } catch (QuoteEffectiveBomQueryException | IllegalArgumentException unavailable) {
        unchecked.add(item.getId());
      }
    }
    if (scopes.isEmpty()) return new Summary(0, 0, List.of(), unchecked);
    var choices = missingShapes(detail.getBusinessUnitType(), detail.getId(), scopes);
    var missing = new ArrayList<Product>();
    var altKeys = new HashSet<String>();
    scopes.forEach((id, scope) -> {
      var pending = project(id, scope, choices);
      if (pending.count() == 0) return;
      missing.add(new Product(id, pending.shapes(), pending.alternatives()));
      if (!pending.alternatives().isEmpty()) scope.pendingAlternatives().forEach(group -> altKeys.add(group.key()));
    });
    int shapeCount = (int) choices.stream().map(SelectionKey::orderKey).distinct().count();
    return new Summary(shapeCount, altKeys.size(), missing, unchecked);
  }

  @Override
  public boolean canReuse(OaForm form, OaFormItem item, String month) {
    try {
      var scope = boms.previewMaterialChoices(form.getOaNo(), item.getId());
      return scope != null && month.equals(scope.periodMonth()) && pending(form, item.getId(), scope).count() == 0;
    } catch (QuoteEffectiveBomQueryException | IllegalArgumentException unavailable) {
      // 无法确认的产品交给 worker 单独处理，不能据此跳过或阻断其他产品。
      return false;
    }
  }

  /** 真实核算只读取本产品，即使报价员没有打开两个选择页，也必须核对。 */
  public Pending pending(ProductCostingContext product) {
    var scope = boms.previewMaterialChoices(product.oaNo(), product.itemId());
    if (scope == null) scope = boms.materialShapeScope(product.oaNo(), product.itemId());
    return pending(product.form(), product.itemId(), scope);
  }

  private Pending pending(OaForm form, long itemId, QuoteMaterialShapeScope scope) {
    return project(itemId, scope, missingShapes(form.getBusinessUnitType(), form.getId(), Map.of(itemId, scope)));
  }

  private Pending project(long itemId, QuoteMaterialShapeScope scope, Set<SelectionKey> choices) {
    var codes = choices.stream().filter(key -> key.itemId() == itemId)
        .map(SelectionKey::materialCode).distinct().toList();
    var standard = alternatives.isEnabled() ? scope.pendingAlternatives().stream()
        .map(QuoteMaterialShapeScope.Alternative::standardMaterialCode).toList() : List.<String>of();
    return new Pending(codes, standard);
  }

  private Set<SelectionKey> missingShapes(String unit, long formId, Map<Long, QuoteMaterialShapeScope> scopes) {
    if (scopes.values().stream().flatMap(s -> s.materials().stream())
        .noneMatch(QuoteMaterialShapeScope.Material::adjustable) || !shapes.orderInstalled()) return Set.of();
    String month = scopes.values().iterator().next().periodMonth();
    var saved = shapes.savedChoices(unit, formId, month);
    var candidates = new LinkedHashSet<SelectionKey>();
    var codes = new LinkedHashMap<String, Set<String>>();
    var made = new HashMap<String, Set<String>>();
    scopes.forEach((itemId, scope) -> {
      for (var row : scope.materials()) {
        if (!row.adjustable()) continue;
        var key = new SelectionKey(itemId, row.organization(), row.materialCode());
        if (saved.containsKey(key.orderKey()) || saved.containsKey(key)) continue;
        candidates.add(key);
        codes.computeIfAbsent(row.organization(), org -> new TreeSet<>()).add(row.materialCode());
        if ("MANUFACTURE".equals(row.originalShape()))
          made.computeIfAbsent(row.organization(), org -> new HashSet<>()).add(row.materialCode());
      }
    });
    var multiple = new HashMap<String, Set<String>>();
    codes.forEach((org, materials) -> multiple.put(org, sources.multipleForQuotation(
        unit, month, org, materials, made.getOrDefault(org, Set.of()))));
    candidates.removeIf(key -> !multiple.get(key.organization()).contains(key.materialCode()));
    return candidates;
  }
}
