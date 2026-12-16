package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.ThreeExpenseRate;
import java.math.BigDecimal;

/** OEM 由报价行选择。压缩机使用专用费率，其余 OEM 按本次命中的三项费用记录取值。 */
public record QuoteItemOem(boolean enabled, boolean auxiliaryRequired) {
  public static final QuoteItemOem ORDINARY = new QuoteItemOem(false, false);
  public static final String COMPRESSOR = "OEM_COMPRESSOR";
  public static final String RATE_NOTE = "（OEM）";

  public static BigDecimal requireSalesRate(ThreeExpenseRate rule, String productCode) {
    if (rule == null) {
      throw new MissingRate(productCode, "三项费用率表未匹配到本单，请核对核算年度、产品类别、产线、申请部门或处室及销售方式");
    }
    if (rule.getOemExpenseRate() == null) {
      throw new MissingRate(productCode, "请在三项费用率表补齐本单对应的 OEM 费用率后重新核算");
    }
    return rule.getOemExpenseRate();
  }

  public static final class MissingRate extends IllegalArgumentException {
    private MissingRate(String code, String reason) {
      super("产品 " + code + " 缺少OEM费率，" + reason);
    }
  }
}
