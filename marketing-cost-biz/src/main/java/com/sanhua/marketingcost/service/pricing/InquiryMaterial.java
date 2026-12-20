package com.sanhua.marketingcost.service.pricing;

import java.text.Normalizer;
import java.util.Locale;

/** 两类询价的料号列都必须填写。把型号抄到料号列时，仍按原型号取价。 */
public final class InquiryMaterial {
  public static final String REQUIRED = "料号必填，只有型号时请将型号填入料号列";

  private InquiryMaterial() {}

  public static String header(String label) {
    return "*料号".equals(label) || "＊料号".equals(label) ? "料号" : label;
  }

  public static boolean missing(String value) {
    // 复制进 Excel 的不换行空格也属于空白。只对空值判断做规范化，保留原始编码。
    return value == null || switch (Normalizer.normalize(value, Normalizer.Form.NFKC).strip().toUpperCase(Locale.ROOT)) {
      case "", "#N/A", "N/A", "NA" -> true;
      default -> false;
    };
  }

  public static boolean isRepeatedModel(String material, String specification) {
    return material != null && !material.isEmpty() && material.equals(specification);
  }
}
