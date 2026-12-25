package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.electronicdrawing.DrawingPartIdentity;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Component;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 按调用方核实的配方取同组织报价用量，不向表单提供原单、客户或价格。 */
@Service
@Transactional(readOnly = true)
public class TechnicalRecipeHistory {
  private final JdbcTemplate jdbc;

  public TechnicalRecipeHistory(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Target(String businessUnit, String priceOrg, String materialOrg, String month,
      List<Component> components) {}
  public record Choice(String productCode, String productModel, String accountingMonth,
      Map<String, String> quantities) {}

  private record Source(long item, String batch, long snapshot) {}
  private record Position(Source source, String parent) {}
  private record Line(Position position, String productCode, String productModel, String month,
      String material, String unit, BigDecimal quantity) {}
  private record Variant(String code, String model, Map<String, String> quantities) {}

  public List<Choice> find(Target target, String first, String second) {
    return find(target, List.of(first, second));
  }

  /** 每对料号须同母件。一次引用两组时，还须来自同一产品行、批次和快照。 */
  public List<Choice> find(Target target, List<String> materials) {
    var parts = target.components();
    if (parts == null || parts.size() != materials.size() || (parts.size() != 2 && parts.size() != 4)
        || new HashSet<>(materials).size() != materials.size())
      throw new IllegalArgumentException("请按配方分别选择两个不同的采购料号");
    var units = new LinkedHashMap<String, String>();
    for (int i = 0; i < parts.size(); i++)
      units.put(materials.get(i), unit(parts.get(i), materials.get(i)));
    var first = pairs(target, materials.get(0), materials.get(1), units);
    var variants = new LinkedHashSet<Variant>();
    var result = new ArrayList<Choice>();
    if (materials.size() == 2) {
      for (var choices : first.values()) result.addAll(choices);
    } else {
      var second = pairs(target, materials.get(2), materials.get(3), units);
      first.forEach((source, choices) -> {
        var other = second.get(source);
        // 同一成品有多种不同用量时只允许分组选择，不能随意组合。
        if (choices.size() != 1 || other == null || other.size() != 1) return;
        var a = choices.iterator().next();
        var amounts = new LinkedHashMap<>(a.quantities());
        amounts.putAll(other.iterator().next().quantities());
        result.add(new Choice(a.productCode(), a.productModel(), a.accountingMonth(), Map.copyOf(amounts)));
      });
    }
    return result.stream().filter(choice -> variants.add(new Variant(
        choice.productCode(), choice.productModel(), choice.quantities()))).toList();
  }

  private Map<Source, Set<Choice>> pairs(Target target, String first, String second, Map<String, String> units) {
    var groups = new LinkedHashMap<Position, List<Line>>();
    for (var line : quoteLines(target, first, second))
      groups.computeIfAbsent(line.position(), ignored -> new ArrayList<>()).add(line);
    var sources = new LinkedHashMap<Source, Set<Choice>>();
    for (var pair : groups.values()) {
      if (pair.size() != 2) continue;
      var a = pair.getFirst();
      var b = pair.getLast();
      if (a.material().equals(b.material()) || !usable(a, units) || !usable(b, units)
          || a.productCode() == null && a.productModel() == null) continue;
      var quantities = Map.of(a.material(), a.quantity().stripTrailingZeros().toPlainString(),
          b.material(), b.quantity().stripTrailingZeros().toPlainString());
      sources.computeIfAbsent(a.position().source(), ignored -> new LinkedHashSet<>())
          .add(new Choice(a.productCode(), a.productModel(), a.month(), quantities));
    }
    return sources;
  }

  private static String unit(Component component, String material) {
    for (var option : component.candidates())
      if (material.equals(option.materialNo())) return option.unit();
    if (material.equals(component.materialNo()) && component.unit() != null) return component.unit();
    throw new IllegalArgumentException("请核对 " + component.model() + " 当前选择的料号");
  }

  private static boolean usable(Line line, Map<String, String> units) {
    // U9 采购件由料号确定单位。明确冻结了其他单位的旧节点不能当作本次采购单位。
    String unit = units.get(line.material());
    return unit != null && ElectronicDrawingRecipe.validQuantity(line.quantity())
        && (line.unit() == null || line.unit().equals(unit));
  }

  private List<Line> quoteLines(Target target, String first, String second) {
    // 读取第一棵树，后续排除的材料仍可参考。图纸份数和上层数量由本次 BOM 计算。
    return jdbc.query("""
        SELECT i.id, i.material_no, i.sunl_model, n.cost_period_month, n.build_batch_id, n.parent_node_key,
               n.origin_monthly_snapshot_id, n.material_code, n.material_unit, n.qty_per_parent
          FROM lp_quote_effective_bom_node n
          JOIN lp_quote_costing_workspace w ON w.current_bom_build_batch_id=n.build_batch_id
            AND w.period_month=n.cost_period_month AND w.product_code=n.top_product_code
          JOIN lp_quote_bom_monthly_snapshot s ON s.id=n.origin_monthly_snapshot_id
          JOIN oa_form_item i ON i.id=w.oa_form_item_id AND i.deleted=0
          JOIN oa_form f ON f.id=i.oa_form_id AND f.deleted=0
         WHERE n.material_code IN (?,?) AND n.effective_material_shape='PURCHASE' AND n.parent_node_key IS NOT NULL
           AND w.business_unit_type=? AND f.business_unit_type=? AND s.business_unit_type=?
           AND n.price_org_code=? AND s.material_organization_code=? AND n.cost_period_month<=?
           AND s.sync_status='SUCCESS' AND s.active_flag=1
         ORDER BY n.cost_period_month DESC, n.id DESC
        """, (rs, row) -> new Line(new Position(new Source(rs.getLong("id"), rs.getString("build_batch_id"),
            rs.getLong("origin_monthly_snapshot_id")), rs.getString("parent_node_key")),
            DrawingPartIdentity.value(rs.getString("material_no")), DrawingPartIdentity.value(rs.getString("sunl_model")),
            rs.getString("cost_period_month"), rs.getString("material_code"),
            rs.getString("material_unit"), rs.getBigDecimal("qty_per_parent")),
        first, second, target.businessUnit(), target.businessUnit(), target.businessUnit(),
        target.priceOrg(), target.materialOrg(), target.month());
  }
}
