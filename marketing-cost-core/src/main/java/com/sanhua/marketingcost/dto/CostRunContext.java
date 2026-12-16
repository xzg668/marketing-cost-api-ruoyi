package com.sanhua.marketingcost.dto;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.LocalDateTime;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
public class CostRunContext {

  public static final String SCENE_QUOTE = "QUOTE";
  public static final String SCENE_MONTHLY_REPRICE = "MONTHLY_REPRICE";
  public static final String BOM_SOURCE_POLICY_HISTORICAL_OA_BOM = "HISTORICAL_OA_BOM";

  @JsonIgnore
  private com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext supplierPriceReviewContext;
  private String scene;
  private String pricingMonth;
  private LocalDateTime priceAsOfTime;
  private String bomSourcePolicy;
  private String repriceNo;
  private String businessUnitType;
  private String priceOrgCode;
  private String materialOrganizationCode;
  private String oaNo;
  private Long oaFormItemId;
  private String productCode;
  /** 仅供本次工资、辅料查询使用。批量解析时沿用准备阶段选定的成品。 */
  @JsonIgnore
  private String cmsProductCode;
  private String packageMethod;
  private String customerName;
  private String calcObjectKey;
  private Long costRunVersionId;
  private String costRunNo;
  private String pricePrepareNo;
  /** 报价价格场景：OA_LOCKED / FINANCE_QUOTE_BASE；空值按 OA_LOCKED 兼容。 */
  private String priceScenarioType;
  /** 只检查价格时，补录联动价也只计算，不写入结果表。 */
  @JsonIgnore
  private boolean priceCheckOnly;
  @JsonIgnore
  private java.util.Map<String, java.math.BigDecimal> priceVariableOverrides = java.util.Map.of();
  /** 当前报价产品/月份经审核生效的技术资料；为空时按既有 CMS/标准包装规则计算。 */
  private EffectiveTechnicalDataInput effectiveTechnicalData;
  /** Material -> actual BOM quantity whose own CMS costs are excluded by this quote's shape choice. */
  private java.util.Map<String,java.math.BigDecimal> cmsShapeExclusions = java.util.Map.of();
  /** 调价已选定的完整OA资料；只供本次执行使用，不重复写入成本快照。 */
  @JsonIgnore
  private CostRunQuotationInput quotationInput;
  /** 本次批量准备的公共输入；不序列化、不作为跨进程缓存。 */
  @JsonIgnore
  private com.sanhua.marketingcost.service.costing.CostRunPreparedInputs preparedInputs;
  /**
   * 核算引擎内部进度回调。
   *
   * <p>这里不进库、不参与接口序列化，只是把单个核算对象的 0-100 子进度交给外层任务映射。
   */
  @JsonIgnore
  private transient java.util.function.IntConsumer progress = p -> {};

  public static CostRunContext quote(
      String oaNo,
      Long oaFormItemId,
      String productCode,
      String packageMethod,
      String customerName,
      String businessUnitType,
      String pricingMonth,
      String calcObjectKey) {
    return quote(
        oaNo,
        oaFormItemId,
        productCode,
        packageMethod,
        customerName,
        businessUnitType,
        pricingMonth,
        null,
        calcObjectKey);
  }

  public static CostRunContext quote(
      String oaNo,
      Long oaFormItemId,
      String productCode,
      String packageMethod,
      String customerName,
      String businessUnitType,
      String pricingMonth,
      LocalDateTime priceAsOfTime,
      String calcObjectKey) {
    CostRunContext context = new CostRunContext();
    context.setScene(SCENE_QUOTE);
    context.setOaNo(oaNo);
    context.setOaFormItemId(oaFormItemId);
    context.setProductCode(productCode);
    context.setPackageMethod(packageMethod);
    context.setCustomerName(customerName);
    context.setBusinessUnitType(businessUnitType);
    context.setPricingMonth(pricingMonth);
    context.setPriceAsOfTime(priceAsOfTime);
    context.setCalcObjectKey(calcObjectKey);
    return context;
  }

  public static CostRunContext monthlyReprice(
      String pricingMonth,
      String repriceNo,
      String businessUnitType,
      String oaNo,
      Long oaFormItemId,
      String productCode,
      String packageMethod,
      String customerName,
      String calcObjectKey) {
    return monthlyReprice(
        pricingMonth,
        repriceNo,
        businessUnitType,
        null,
        BOM_SOURCE_POLICY_HISTORICAL_OA_BOM,
        oaNo,
        oaFormItemId,
        productCode,
        packageMethod,
        customerName,
        calcObjectKey);
  }

  public static CostRunContext monthlyReprice(
      String pricingMonth,
      String repriceNo,
      String businessUnitType,
      LocalDateTime priceAsOfTime,
      String bomSourcePolicy,
      String oaNo,
      Long oaFormItemId,
      String productCode,
      String packageMethod,
      String customerName,
      String calcObjectKey) {
    CostRunContext context = new CostRunContext();
    context.setScene(SCENE_MONTHLY_REPRICE);
    context.setPricingMonth(pricingMonth);
    context.setRepriceNo(repriceNo);
    context.setBusinessUnitType(businessUnitType);
    context.setPriceAsOfTime(priceAsOfTime);
    context.setBomSourcePolicy(bomSourcePolicy);
    context.setOaNo(oaNo);
    context.setOaFormItemId(oaFormItemId);
    context.setProductCode(productCode);
    context.setPackageMethod(packageMethod);
    context.setCustomerName(customerName);
    context.setCalcObjectKey(calcObjectKey);
    return context;
  }
}
