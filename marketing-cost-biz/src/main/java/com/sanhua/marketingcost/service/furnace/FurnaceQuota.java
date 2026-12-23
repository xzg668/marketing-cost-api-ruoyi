package com.sanhua.marketingcost.service.furnace;

import java.math.BigDecimal;
import java.math.RoundingMode;

/** 所有炉型按年度共用一条定额。功率只作设备资料，日耗用电取实测值，分班前不能先取整。 */
public record FurnaceQuota(Input input, String electricityDay, String ammoniaDay,
    String electricityShift, String ammoniaShift) {
  public record Input(String year, String furnaceType, String tunnelKw, String decomposerKw,
      String electricityKwhDay, String electricityPrice, String adjustmentPercent,
      String ammoniaKgDay, String ammoniaPrice, String shiftsPerDay,
      String ammoniaCode, String electricityCode, String remark) {}

  public static FurnaceQuota calculate(Input raw) {
    if (raw == null) throw new IllegalArgumentException("请填写炉焊定额");
    String year = required(raw.year(), "年度");
    if (!year.matches("[1-9][0-9]{3}")) throw new IllegalArgumentException("年度请填四位年份");
    String type = text(required(raw.furnaceType(), "炉型"), "炉型", 64);
    String shifts = required(raw.shiftsPerDay(), "每日班次");
    if (!shifts.matches("[1-9][0-9]{0,3}")) throw new IllegalArgumentException("每日班次请填正整数（最多四位）");
    var kwh = amount(raw.electricityKwhDay(), "日耗用电");
    var powerPrice = amount(raw.electricityPrice(), "电价");
    var percent = decimal(raw.adjustmentPercent(), "电费调整比例", 6);
    if (percent.compareTo(BigDecimal.valueOf(-100)) < 0) throw new IllegalArgumentException("电费调整比例不能低于 -100%");
    var kg = amount(raw.ammoniaKgDay(), "液氨日用量");
    var ammoniaPrice = amount(raw.ammoniaPrice(), "液氨单价");
    var input = new Input(year, type, plain(amount(raw.tunnelKw(), "隧道炉功率")),
        plain(amount(raw.decomposerKw(), "氨分解炉功率")), plain(kwh), plain(powerPrice), plain(percent),
        plain(kg), plain(ammoniaPrice), shifts, text(raw.ammoniaCode(), "液氨料号", 64),
        text(raw.electricityCode(), "电费料号", 64), text(raw.remark(), "备注", 500));
    var electricity = kwh.multiply(powerPrice).multiply(BigDecimal.ONE.add(percent.movePointLeft(2)));
    var ammonia = kg.multiply(ammoniaPrice);
    var count = new BigDecimal(shifts);
    return new FurnaceQuota(input, plain(electricity), plain(ammonia),
        plain(electricity.divide(count, 12, RoundingMode.HALF_UP)),
        plain(ammonia.divide(count, 12, RoundingMode.HALF_UP)));
  }

  /** 费用计算表 J、K 取原表单班列显示的整元，年度资料仍保存未取整值。 */
  public BigDecimal ammoniaYuan() { return new BigDecimal(ammoniaShift).setScale(0, RoundingMode.HALF_UP); }
  public BigDecimal electricityYuan() { return new BigDecimal(electricityShift).setScale(0, RoundingMode.HALF_UP); }

  static String plain(BigDecimal value) {
    return value.stripTrailingZeros().toPlainString();
  }

  private static BigDecimal amount(String raw, String label) {
    var value = decimal(raw, label, 8);
    if (value.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
    return value;
  }

  private static BigDecimal decimal(String raw, String label, int digits) {
    String value = required(raw, label);
    if (!value.matches("[+-]?(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)")) {
      throw new IllegalArgumentException(label + "请填数字");
    }
    var number = new BigDecimal(value).stripTrailingZeros();
    if (number.scale() > 6 || number.precision() - number.scale() > digits) {
      throw new IllegalArgumentException(label + "最多 " + digits + " 位整数、6 位小数");
    }
    return number;
  }

  private static String required(String raw, String label) {
    if (raw == null || raw.isBlank()) throw new IllegalArgumentException(label + "必填");
    return raw.strip();
  }

  private static String text(String raw, String label, int limit) {
    if (raw == null || raw.isBlank()) return null;
    if (raw.strip().length() > limit) throw new IllegalArgumentException(label + "不能超过 " + limit + " 个字符");
    return raw.strip();
  }
}
