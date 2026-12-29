package com.sanhua.marketingcost.service.jjb;

import static com.sanhua.marketingcost.service.jjb.JjbProjection.money;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.Totals;
import com.sanhua.marketingcost.enums.QuoteCostRunStatus;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 财务分析始终以指定版本为起点。只接收变更的百分数和属性，客户端不能指定价格、系数或结果。 */
@Service
@Transactional(readOnly = true)
public class JjbFinanceTrial {
  public record Changes(String managementPercent, String salesPercent, String financePercent,
      String lossPercent, String productProperty) {}
  public record Preview(JjbReadModel sheet, Totals original, Totals difference,
      List<String> adjustments, String previewKey) {}

  private static final Pattern PERCENT = Pattern.compile("[0-9]{1,3}(?:[.][0-9]{1,18})?");
  private static final Pattern RULE_YEAR = Pattern.compile("(?:^|[；;])规则年度=(\\d{4})(?:[；;]|$)");
  private static final Set<String> PROPERTIES = Set.of("标准品", "非标品", ProductPropertyCoefficients.CUSTOM_PRODUCT);

  private final JjbReadService reader;
  private final CostRunCacheLookupService rules;
  private final JjbTrialSheet sheets;
  private final OaMessageCodec codec;

  public JjbFinanceTrial(JjbReadService reader, CostRunCacheLookupService rules, JjbProjection projection,
      ObjectMapper json, OaMessageCodec codec) {
    this.reader = reader;
    this.rules = rules;
    this.sheets = new JjbTrialSheet(projection, json);
    this.codec = codec;
  }

  public Preview preview(String oaNo, Long itemId, Long versionId, Changes changes) {
    var source = reader.trialSource(oaNo, itemId, versionId);
    var original = source.sheet();
    var status = original.identity().status();
    if (!QuoteCostRunStatus.isCurrentSuccess(status) && !QuoteCostRunStatus.isHistorical(status))
      throw new IllegalArgumentException("请选择已成功核算的成本版本");
    if (source.snapshot() == null)
      throw new IllegalArgumentException("该历史版本未保存完整核算依据，仍可查看和导出正式见机表");
    var calculated = calculate(source, changes);
    var sheet = JjbManufacturingLines.display(calculated);
    var before = original.totals();
    var after = sheet.totals();
    return new Preview(sheet, before, new Totals(delta(before.totalCost(), after.totalCost()),
        delta(before.cuMaterialAdjustment(), after.cuMaterialAdjustment()),
        delta(before.finalQuoteAmount(), after.finalQuoteAmount())),
        adjustments(original, calculated), codec.canonicalHash(sheet));
  }

  public Preview forExport(String oaNo, Long itemId, Long versionId, Changes changes, String previewKey) {
    var result = preview(oaNo, itemId, versionId, changes);
    if (!result.previewKey().equals(previewKey))
      throw new IllegalArgumentException("试算依据有变化，请重新试算后导出");
    return result;
  }

  private JjbReadModel calculate(JjbReadService.TrialSource source, Changes changes) {
    if (changes == null) throw new IllegalArgumentException("缺少财务试算参数");
    var sheet = source.sheet();
    var saved = source.snapshot().calculation();
    var input = saved.ordinaryInputs();
    var management = rate(changes.managementPercent(), input.managementRate(), "管理费用率");
    var sales = rate(changes.salesPercent(), input.salesRate(), "营业费用率");
    var finance = rate(changes.financePercent(), input.financeRate(), "财务费用率");
    var loss = rate(changes.lossPercent(), input.lossRate(), "净损失率");
    String property = sheet.header().productProperty();
    var coefficient = input.coefficient();
    if (changes.productProperty() != null && !changes.productProperty().equals(property)) {
      property = changes.productProperty();
      if (!PROPERTIES.contains(property)) throw new IllegalArgumentException("请选择有效的产品属性");
      // 即使原版为板换或 OEM，也允许财务假设采用另一种分类。未切换时只认保存系数。
      int year = ruleYear(sheet);
      coefficient = rules.findProductPropertyCoefficient(property, year, sheet.identity().businessUnitType());
      if (coefficient == null)
        throw new IllegalArgumentException(year + " 年未维护“" + property + "”的产品属性系数，请选择其他属性或恢复原值");
    } else if (management.compareTo(input.managementRate()) == 0 && sales.compareTo(input.salesRate()) == 0
        && finance.compareTo(input.financeRate()) == 0 && loss.compareTo(input.lossRate()) == 0) {
      return sheet;
    }
    var calculation = MonthlyProductCost.calculateWithRates(saved, loss, coefficient, management, sales, finance);
    return sheets.project(source, calculation, property);
  }

  private static int ruleYear(JjbReadModel sheet) {
    for (var row : sheet.rows()) {
      if (!"ADJUSTED_MANUFACTURE_COST".equals(row.code()) || row.remark() == null) continue;
      var match = RULE_YEAR.matcher(row.remark());
      if (match.find()) return Integer.parseInt(match.group(1));
    }
    return YearMonth.parse(sheet.identity().pricingMonth()).getYear();
  }

  private static BigDecimal rate(String value, BigDecimal saved, String label) {
    if (value == null) return saved;
    if (PERCENT.matcher(value).matches()) {
      var rate = new BigDecimal(value).movePointLeft(2);
      if (rate.compareTo(BigDecimal.ONE) <= 0) return rate;
    }
    throw new IllegalArgumentException(label + "请填写 0 到 100 之间的百分数，最多 18 位小数");
  }

  private static List<String> adjustments(JjbReadModel original, JjbReadModel trial) {
    var changes = new ArrayList<String>();
    for (int index = 0; index < original.rows().size(); index++) {
      var before = original.rows().get(index);
      var after = trial.rows().get(index);
      if ("PROPERTY".equals(before.kind()) && !Objects.equals(before.remark(), after.remark())) {
        changes.add("产品属性　" + before.remark() + "（" + before.coefficient() + "） → "
            + after.remark() + "（" + after.coefficient() + "）");
      } else if ("COST".equals(before.kind()) && ("LOSS".equals(before.code()) || "THREE_EXPENSES".equals(before.section()))
          && !Objects.equals(before.rate(), after.rate())
          && before.rate() != null && after.rate() != null) {
        String label = "LOSS".equals(before.code()) ? "净损失率" : before.name() + "率";
        changes.add(label + "　" + percent(before.rate()) + " → " + percent(after.rate()));
      }
    }
    return List.copyOf(changes);
  }

  private static String percent(String rate) {
    return JjbProjection.decimal(new BigDecimal(rate).movePointRight(2)) + "%";
  }

  private static String delta(String before, String after) {
    return money(new BigDecimal(after).subtract(new BigDecimal(before)));
  }
}
