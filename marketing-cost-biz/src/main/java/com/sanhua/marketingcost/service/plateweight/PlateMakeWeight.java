package com.sanhua.marketingcost.service.plateweight;

import java.math.BigDecimal;
import java.util.Locale;

/** 计算和保存均使用原表的 mm、cm³、g/cm³ 和 kg。小数以十进制文本往返网页，避免二进制舍入。 */
public record PlateMakeWeight(Input input, String grossVolume, String grossWeight,
    String netWeight, String scrapVolume, String scrapWeight) {

  public record Input(String sequenceNo, String category, String processType, String partNo,
      String partName, String partModel, String materialNo, String materialSpec, String length, String allowance,
      String width, String thickness, String radius, String pieces, String density, String netVolume, String remark) {}

  public static PlateMakeWeight calculate(Input raw) {
    if (raw == null) throw new IllegalArgumentException("请填写自制件重量数据");
    String model = text(raw.partModel(), "零部件型号", 255);
    String code = text(raw.materialNo(), "原材料料号", 128);
    if (code == null && model == null) throw new IllegalArgumentException("原材料料号和零部件型号至少填一项");

    BigDecimal length = positive(raw.length(), "长度 L", 8, 6);
    BigDecimal width = positive(raw.width(), "宽度 W", 8, 6);
    BigDecimal thickness = positive(raw.thickness(), "厚度 t", 8, 6);
    BigDecimal density = positive(raw.density(), "材料密度", 8, 6);
    BigDecimal netVolume = positive(raw.netVolume(), "产品净体积", 12, 9);
    // 模板的加工余量、R 和一出几仅作记录，不另加余量或分摊重量。
    BigDecimal grossVolume = length.multiply(width).multiply(thickness).movePointLeft(3);
    BigDecimal scrapVolume = grossVolume.subtract(netVolume);
    if (scrapVolume.signum() < 0) {
      throw new IllegalArgumentException("产品净体积不能大于毛体积 " + plain(grossVolume) + " cm³");
    }
    Input input = new Input(text(raw.sequenceNo(), "序号", 64), text(raw.category(), "大类", 128),
        text(raw.processType(), "加工类型", 128), text(raw.partNo(), "零件料号", 128),
        text(raw.partName(), "零部件名称", 255), model, code, text(raw.materialSpec(), "原材料规格", 512),
        plain(length), optional(raw.allowance(), "加工余量"), plain(width), plain(thickness),
        optional(raw.radius(), "半径 R"), blank(raw.pieces()) ? null : plain(positive(raw.pieces(), "一出几", 9, 0)),
        plain(density), plain(netVolume), text(raw.remark(), "备注", 1000));
    return new PlateMakeWeight(input, plain(grossVolume), kg(grossVolume, density), kg(netVolume, density),
        plain(scrapVolume), kg(scrapVolume, density));
  }

  String key() {
    return input.materialNo() == null ? modelKey() : "C:" + input.materialNo().toUpperCase(Locale.ROOT);
  }

  String modelKey() {
    return input.partModel() == null ? null : "M:" + input.partModel().toUpperCase(Locale.ROOT);
  }

  private static String kg(BigDecimal volume, BigDecimal density) {
    return plain(volume.multiply(density).movePointLeft(3));
  }

  static String plain(BigDecimal value) {
    return value == null ? null : value.stripTrailingZeros().toPlainString();
  }

  private static boolean blank(String value) {
    return value == null || value.isBlank();
  }

  private static String text(String value, String field, int max) {
    if (blank(value)) return null;
    String result = value.strip();
    if (result.length() > max) throw new IllegalArgumentException(field + "不能超过 " + max + " 个字符");
    return result;
  }

  private static String optional(String raw, String field) {
    if (blank(raw)) return null;
    var value = decimal(raw, field, 8, 6);
    if (value.signum() < 0) throw new IllegalArgumentException(field + "不能为负数");
    return plain(value);
  }

  private static BigDecimal positive(String raw, String field, int integers, int scale) {
    if (blank(raw)) throw new IllegalArgumentException(field + "必填");
    var value = decimal(raw, field, integers, scale);
    if (value.signum() <= 0) throw new IllegalArgumentException(field + "必须大于 0");
    return value;
  }

  private static BigDecimal decimal(String raw, String field, int integers, int scale) {
    try {
      BigDecimal value = new BigDecimal(raw.strip()).stripTrailingZeros();
      if (value.scale() > scale || (long) value.precision() - value.scale() > integers) {
        throw new IllegalArgumentException(field + "最多 " + integers + " 位整数"
            + (scale == 0 ? "，不能有小数" : "和 " + scale + " 位小数"));
      }
      return value;
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException(field + "请填写数字");
    }
  }
}
