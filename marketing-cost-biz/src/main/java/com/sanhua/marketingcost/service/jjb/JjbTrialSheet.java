package com.sanhua.marketingcost.service.jjb;

import static com.sanhua.marketingcost.service.jjb.JjbProjection.decimal;
import static com.sanhua.marketingcost.service.jjb.JjbProjection.money;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.*;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.*;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import java.math.BigDecimal;
import java.util.*;

/** 只派生受参数影响的展示行。其余行、顺序及取价依据完整沿用已验证的正式见机表。 */
final class JjbTrialSheet {
  private final JjbProjection projection;
  private final JjbCalculationExplanation explanation;

  JjbTrialSheet(JjbProjection projection, ObjectMapper json) {
    this.projection = projection;
    this.explanation = new JjbCalculationExplanation(json);
  }

  JjbReadModel project(JjbReadService.TrialSource source, MonthlyProductCost.Result calc, String property) {
    var sheet = source.sheet();
    var input = calc.ordinaryInputs();
    var amounts = JjbProjection.monthlyAmounts(calc);
    var coefficient = decimal(input.coefficient());
    var rate = JjbProjection.threeExpenseRate(input);
    var separate = new HashMap<String, MaterialLine>();
    for (var line : input.materials()) if (line.separateRule() != null) separate.put(line.path(), line);
    var household = new HashMap<Long, HouseholdLine>();
    for (var line : calc.household()) household.put(line.monthlyPriceId(), line);
    var rows = new ArrayList<Row>(sheet.rows().size());
    for (var row : sheet.rows()) {
      if ("PROPERTY".equals(row.kind())) {
        rows.add(row.toBuilder().remark(property == null ? row.remark() : property).coefficient(coefficient).build());
      } else if ("THREE_SUBTOTAL".equals(row.key())) {
        rows.add(row.toBuilder().rate(rate).amount(money(calc.ordinary().management()
            .add(calc.ordinary().sales()).add(calc.ordinary().finance()))).remark("试算的三项费用合计").build());
      } else if ("SEPARATE_PART_SUBTOTAL".equals(row.key()) || "HOUSEHOLD_SUBTOTAL".equals(row.key())) {
        rows.add(row.toBuilder().amount(money(amounts.get(row.key()))).build());
      } else if ("HOUSEHOLD_CONTRIBUTION".equals(row.key())) {
        rows.add(row.toBuilder().amount(money(calc.householdContribution())).coefficient(coefficient).build());
      } else if ("HOUSEHOLD".equals(row.kind())) {
        var line = household.get(row.monthlyPriceIds().getFirst());
        rows.add(row.toBuilder().amount(money(line.amount())).salesRate(decimal(line.salesRate()))
            .coefficient(coefficient).householdCalculation(projection.householdCalculation(source.snapshot(), line)).build());
      } else if ("SEPARATE_PARTS".equals(row.section()) && "PART".equals(row.kind())) {
        var result = row.toBuilder();
        JjbProjection.separatePart(result, separate.get(row.paths().getFirst()), input, rate);
        rows.add(result.build());
      } else if ("COST".equals(row.kind()) && ("ORDINARY".equals(row.section()) || "THREE_EXPENSES".equals(row.section()))) {
        rows.add(expense(row, calc, amounts, property));
      } else rows.add(row);
    }
    var h = sheet.header();
    var header = new Header(h.productName(), h.productModel(), h.customerName(), h.customerCode(),
        h.customerDrawing(), "单价与用量沿用所选正式版本。调整后的费用和产品属性仅供分析。",
        h.financeCuPrice(), h.customerCuPrice(), h.copperUnit(), property, coefficient, h.quotation(), h.bareCode());
    var totals = new Totals(money(calc.totalCost()), money(calc.cuMaterialAdjustment()), money(calc.finalQuoteAmount()));
    return new JjbReadModel(sheet.identity(), header, rows, sheet.monthlyPrices(), totals, sheet.warnings(),
        explanation.describe(source.snapshot(), rows, calc));
  }

  private static Row expense(Row row, MonthlyProductCost.Result calc, Map<String, BigDecimal> amounts,
      String property) {
    var ordinary = calc.ordinary();
    BigDecimal base = switch (row.code()) {
      case "LOSS" -> ordinary.lossBase();
      case "MANUFACTURE", "ADJUSTED_MANUFACTURE_COST" -> ordinary.manufactureCost();
      case "MGMT_EXP", "SALES_EXP", "FIN_EXP" -> ordinary.adjustedManufactureCost();
      default -> null;
    };
    if (base == null && !"MANUFACTURE_COST".equals(row.code())) return row;
    var updated = row.toBuilder().amount(money(amounts.get(row.code()))).baseAmount(money(base))
        .rate(decimal(JjbProjection.effectiveRate(row.code(), calc.ordinaryInputs(), null)));
    if ("ADJUSTED_MANUFACTURE_COST".equals(row.code())) {
      updated.remark("财务试算，属性=" + Objects.toString(property, "沿用原值") + "，系数=" + decimal(calc.ordinaryInputs().coefficient()));
    } else if ("LOSS".equals(row.code()) || "THREE_EXPENSES".equals(row.section())) {
      boolean oem = "SALES_EXP".equals(row.code()) && row.remark() != null && row.remark().contains(QuoteItemOem.RATE_NOTE);
      updated.remark("财务试算" + (oem ? QuoteItemOem.RATE_NOTE : ""));
    }
    return updated.sources(List.of()).build();
  }
}
