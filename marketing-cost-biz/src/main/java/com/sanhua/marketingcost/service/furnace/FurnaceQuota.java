package com.sanhua.marketingcost.service.furnace;

import com.sanhua.marketingcost.dto.FurnaceType;
import java.math.BigDecimal;
import java.time.YearMonth;

/** 财务以元/班和百分数填报。只有单只费用要四舍五入，不能先抹去单班金额的小数。 */
public record FurnaceQuota(String year, FurnaceType furnaceType, Integer effectiveMonth,
    String ammoniaShift, String electricityShift, String upliftPercent, String remark) {

  public static FurnaceQuota validate(FurnaceQuota raw) {
    if (raw == null || raw.furnaceType == null) throw new IllegalArgumentException("请选择炉型");
    if (raw.year == null || !raw.year.matches("[1-9][0-9]{3}")) throw new IllegalArgumentException("年度请填四位年份");
    int month = raw.effectiveMonth == null ? 1 : raw.effectiveMonth;
    if (month < 1 || month > 12) throw new IllegalArgumentException("生效月份须为 1 至 12 月");
    String remark = raw.remark == null || raw.remark.isBlank() ? null : raw.remark.strip();
    if (remark != null && remark.length() > 500) throw new IllegalArgumentException("备注不能超过 500 个字符");
    return new FurnaceQuota(raw.year, raw.furnaceType, month,
        decimal(raw.ammoniaShift, "液氨费", 12), decimal(raw.electricityShift, "电费", 12),
        decimal(raw.upliftPercent, "上浮比例", 6), remark);
  }

  public YearMonth start() { return YearMonth.of(Integer.parseInt(year), effectiveMonth); }

  public BigDecimal upliftRatio() { return new BigDecimal(upliftPercent).movePointLeft(2); }

  private static String decimal(String raw, String label, int digits) {
    if (raw == null || raw.isBlank()) throw new IllegalArgumentException("请填写" + label);
    if (!raw.strip().matches("(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)")) {
      throw new IllegalArgumentException(label + "请填写非负数");
    }
    var number = new BigDecimal(raw.strip()).stripTrailingZeros();
    if (number.precision() - number.scale() > digits || number.scale() > 6) {
      throw new IllegalArgumentException(label + "最多 " + digits + " 位整数、6 位小数");
    }
    return plain(number);
  }

  static String plain(BigDecimal value) { return value.stripTrailingZeros().toPlainString(); }
}
