package com.sanhua.marketingcost.service.pricing;

import java.util.Map;

/** A persistent, exclusive source requirement. Price freshness is independent of source type. */
public record MaterialSpecialPricePolicy(long id, String businessUnitType, String priceOrgCode,
    String materialCode, String materialName, String materialSpec, String materialModel,
    String priceType, String refreshMode, boolean enabled, String reminderText, long version,
    String priceUsage) {
  public static final String MATERIAL = "MATERIAL";
  public static final String OUTSOURCE_PROCESS_FEE = "OUTSOURCE_PROCESS_FEE";
  public static final String INQUIRY_FIXED = "INQUIRY_FIXED";
  private static final Map<String, String> FEE_TYPES = Map.of(
      "FIXED", "SRM固定价", "ORDER", "订单价", INQUIRY_FIXED, "询价-固定价");

  public static String feeLabel(String type) {
    return FEE_TYPES.get(type);
  }

  /** 形态分类按原始价格来源判断，固定价是询价内的计价方式。 */
  public String sourceType() {
    return INQUIRY_FIXED.equals(priceType) ? "INQUIRY" : priceType;
  }

  public static final Map<String,String> TYPES = Map.ofEntries(
      Map.entry("INQUIRY","询价"),Map.entry("FIXED","固定价"),Map.entry("LINKED","联动价"),
      Map.entry("RANGE","区间价"),Map.entry("SETTLE_FIXED","结算固定价"),
      Map.entry("SETTLE_LINKED","结算联动价"));

  public MaterialSpecialPricePolicy(long id, String businessUnitType, String priceOrgCode,
      String materialCode, String materialName, String materialSpec, String materialModel,
      String priceType, String refreshMode, boolean enabled, String reminderText, long version) {
    this(id, businessUnitType, priceOrgCode, materialCode, materialName, materialSpec,
        materialModel, priceType, refreshMode, enabled, reminderText, version, MATERIAL);
  }

  public MaterialSpecialPricePolicy {
    validate(priceUsage, priceType, refreshMode);
  }
  static void validate(String usage, String type, String mode) {
    if (OUTSOURCE_PROCESS_FEE.equals(usage)) {
      if ("LATEST_VALID".equals(mode) && type != null && FEE_TYPES.containsKey(type)) return;
      throw new IllegalArgumentException("委外加工费请选择SRM固定价、订单价或询价-固定价，确认跨月有效");
    }
    if (!MATERIAL.equals(usage) || type == null || !TYPES.containsKey(type)
        || !("CURRENT_MONTH".equals(mode) || "LATEST_VALID".equals(mode)))
      throw new IllegalArgumentException("请选择有效的限定价格类型和更新方式");
  }
  public boolean processingFee() { return OUTSOURCE_PROCESS_FEE.equals(priceUsage); }
  public boolean currentMonthOnly() { return "CURRENT_MONTH".equals(refreshMode); }
  public String requiredMessage(String month) {
    if (processingFee()) return materialCode+"委外加工费：缺少已确认的适用"
        +feeLabel(priceType)+"，请财务核对"
        +(reminderText==null||reminderText.isBlank()?"":"；"+reminderText);
    return materialCode+"：请财务导入"+(currentMonthOnly()?month+"的":"适用的")+TYPES.get(priceType)
        +"数据，完成后继续核算"+(reminderText==null||reminderText.isBlank()?"":"；"+reminderText);
  }
}
