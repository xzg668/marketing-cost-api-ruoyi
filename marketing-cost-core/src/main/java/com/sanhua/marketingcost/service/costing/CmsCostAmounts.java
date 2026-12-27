package com.sanhua.marketingcost.service.costing;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 工资和辅料按原始分值逐行转元，再汇总。导入表的元字段可能已被截尾。 */
public final class CmsCostAmounts {
  private CmsCostAmounts() {}

  public static BigDecimal toYuan(BigDecimal cents) {
    return cents == null ? BigDecimal.ZERO : cents.movePointLeft(2).setScale(6, RoundingMode.HALF_UP);
  }
}
