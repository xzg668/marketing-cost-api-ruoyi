package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.CostAmountComposition;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCharge;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;

/** 报价按完整型号复用满炉数，按核算月选年度。已存成本只消费本次保存的结果。 */
public interface PlateVacuumPower {
  String CMS_ELECTRICITY = "0216";
  String CODE = "PLATE_VACUUM_POWER";
  String SOURCE = "lp_plate_vacuum_model";
  String FORMULA = "整炉耗电量 ÷ 满炉摆放总数量 N × 电费单价 × 1.05，最后四舍五入至 4 位小数";

  /** 退回、旧任务和整单复用没有本轮辅料明细，按一致的报价来源规则只读复核。 */
  interface CmsCoverage {
    boolean usesCmsElectricity(Long itemId, String month);
  }

  PlateVacuumCharge charge(String model, int year);

  Query forQuote(OaForm form, OaFormItem item, String month);

  class MissingConfig extends IllegalArgumentException {
    public MissingConfig(String message) { super(message); }
  }

  static boolean applies(String materialOrganizationCode) {
    return ProductPropertyCoefficients.isPlateOrganization(materialOrganizationCode);
  }

  record Query(String model, int year) {
    public Query {
      model = model == null ? "" : model.strip();
    }
  }

  /** 查缺和整单输入修订都允许看见缺项，单款实际取费时才阻断。 */
  record Input(Query query, PlateVacuumCharge charge, String problem) {
    public PlateVacuumCharge requireCharge() {
      if (problem != null) throw new IllegalArgumentException(problem);
      return charge.entry().required() ? charge : null;
    }
  }

  default Input inspect(Query query) {
    if (query.model().isEmpty()) return new Input(query, null, "报价需求单缺少板换产品型号，无法匹配真空炉用电费用");
    try {
      var value = charge(query.model(), query.year());
      return new Input(query, value, value == null
          ? "型号 " + query.model() + " 未维护真空炉用电，请在技术补录的辅料下确认是否用电及满炉数" : null);
    } catch (MissingConfig missing) {
      return new Input(query, null, missing.getMessage());
    }
  }

  static CostAmountComposition composition(PlateVacuumCharge charge) {
    var row = new LinkedHashMap<String,String>();
    row.put("model", charge.entry().model());
    row.put("year", Integer.toString(charge.year()));
    row.put("kwh", number(charge.kwh()));
    row.put("quantity", charge.entry().quantity().toString());
    row.put("unitPrice", number(charge.unitPrice()));
    row.put("amountYuan", number(charge.amount()));
    String note = charge.year() + " 年，" + row.get("kwh") + " 度 ÷ " + row.get("quantity")
        + " 只 × " + row.get("unitPrice") + " 元/度 × 1.05 ≈ " + row.get("amountYuan") + " 元/只";
    return new CostAmountComposition(CODE, FORMULA, row.get("amountYuan"), "0", note, List.of(), List.of(row));
  }

  private static String number(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString();
  }
}
