package com.sanhua.marketingcost.service.jjb;

import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.Row;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** 见机表按原料列示自制件。保存的部品、成本计算说明和财务报表仍按原组件核对。 */
final class JjbManufacturingLines {
  private JjbManufacturingLines() {}

  static JjbReadModel display(JjbReadModel sheet) {
    var details = new HashMap<Long, List<Row>>();
    for (var row : sheet.rows()) {
      if ("EXPLANATION".equals(row.kind()) && row.manufacturing().size() == 1
          && row.partItemIds().size() == 1 && "ORDINARY_PARTS".equals(row.section())) {
        details.computeIfAbsent(row.partItemIds().getFirst(), id -> new ArrayList<>()).add(row);
      }
    }
    if (details.isEmpty()) return sheet;

    var replacements = new HashMap<String, Row>();
    for (var parent : sheet.rows()) {
      if (!"PART".equals(parent.kind()) || parent.partItemIds().size() != 1) continue;
      var children = details.get(parent.partItemIds().getFirst());
      if (children == null || children.size() < 2) continue;
      var lines = split(parent, children);
      if (lines.isEmpty()) continue;
      replacements.put(parent.key(), null);
      for (var line : lines) replacements.put(line.key(), line);
    }
    if (replacements.isEmpty()) return sheet;
    var rows = new ArrayList<Row>();
    for (var row : sheet.rows()) {
      var displayed = replacements.getOrDefault(row.key(), row);
      if (displayed != null) rows.add(displayed);
    }
    return new JjbReadModel(sheet.identity(), sheet.header(), rows, sheet.monthlyPrices(),
        sheet.totals(), sheet.warnings(), sheet.explanation());
  }

  private static List<Row> split(Row parent, List<Row> children) {
    if (parent.quantity() == null || parent.amount() == null
        || (!parent.manufacturing().isEmpty() && parent.manufacturing().size() != children.size())) return List.of();
    var quantity = new BigDecimal(parent.quantity());
    var lines = new ArrayList<Row>();
    var cumulative = BigDecimal.ZERO;
    var displayed = BigDecimal.ZERO;
    for (var child : children) {
      String price = child.manufacturing().getFirst().get("costPrice");
      if (price == null) return List.of();
      // 先用保存的完整单价乘组件用量，再取累计金额的六位差额，避免逐行舍入造成尾差。
      cumulative = cumulative.add(new BigDecimal(price).multiply(quantity));
      var rounded = cumulative.setScale(6, RoundingMode.HALF_UP);
      var amount = rounded.subtract(displayed);
      displayed = rounded;
      lines.add(child.toBuilder().code(parent.code()).displayCode(child.code()).displayName(child.name())
          .quantity(parent.quantity()).unit(parent.unit()).amount(amount.toPlainString())
          .shape(parent.shape()).priceSource(parent.priceSource()).multiPriceSource(parent.multiPriceSource())
          .paths(parent.paths())
          .remark("每件原料成本 " + price + " 元 × 组件用量 " + parent.quantity() + "，按组件金额保留六位小数")
          .build());
    }
    // 历史依据不齐或无法还原原金额时，保留原组件及其说明，不能把未解释费用摊入原料。
    return displayed.compareTo(new BigDecimal(parent.amount())) == 0 ? lines : List.of();
  }
}
