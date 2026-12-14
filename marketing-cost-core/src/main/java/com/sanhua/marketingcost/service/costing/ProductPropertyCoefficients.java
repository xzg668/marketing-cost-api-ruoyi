package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.entity.ProductPropertyRule;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;

/** Annual product-property coefficients used by master data and costing. */
public final class ProductPropertyCoefficients {
  private static final BigDecimal STANDARD_USAGE_THRESHOLD_WAN = BigDecimal.TEN;
  public static final String MISSING_MESSAGE = "请补录产品属性对照表";

  private ProductPropertyCoefficients() {}

  /** 报价业务单元可能仍为商用，板换归属由料品组织或产品属性表判定。 */
  public static boolean isPlateOrganization(String organization) {
    if (organization == null) return false;
    var plate = MaterialOrganization.PLATE;
    String value = organization.trim();
    return plate.getCode().equalsIgnoreCase(value) || plate.getLabel().equals(value)
        || plate.getPriceOrgCode().equals(value);
  }

  public static boolean isPlate(ProductProperty row) {
    if (row == null) return false;
    return isPlateOrganization(row.getBusinessUnitType()) || isPlate(row.getBusinessDivision(),
        row.getProductName(), row.getProductModel(), row.getProductCode());
  }

  public static boolean isPlate(String division, String name, String model, String code) {
    return isPlateOrganization(division)
        || (division != null && "板换事业部".equals(division.trim()))
        || MaterialOrganization.isPlateProduct(name, model, code);
  }

  public static boolean allPlate(List<ProductProperty> rows) {
    return !rows.isEmpty() && rows.stream().allMatch(ProductPropertyCoefficients::isPlate);
  }

  public static boolean fixedAtOne(ProductProperty property) {
    return isPlate(property) || qualifiesAsStandardByUsage(property);
  }

  /** 对照表先查同组织裸品，缺行才查成品。两个料号均未命中时才允许按型号查询。 */
  public static List<String> lookupCodes(String productCode, String bareCode) {
    if (productCode == null || productCode.isBlank()) return List.of();
    String product = productCode.trim();
    if (bareCode == null || bareCode.isBlank() || product.equals(bareCode.trim())) return List.of(product);
    return List.of(bareCode.trim(), product);
  }

  public static boolean isStandardClassification(String attribute) {
    return "标准品".equals(attribute) || "非标品".equals(attribute);
  }

  /** 纯型号核算的临时身份不能当成真实料号查询。 */
  public static boolean isModelOnly(String costingCode, String productModel) {
    return productModel != null && !productModel.isBlank()
        && (costingCode == null || costingCode.isBlank()
            || costingCode.equals(QuoteProductIdentityUtils.resolveCostingCode(null, productModel, null)));
  }

  public record ModelMatch(BigDecimal coefficient, String attribute, boolean conflicting) {
    public boolean suppliesClassification() {
      return coefficient != null && (attribute == null || isStandardClassification(attribute));
    }
  }

  /** 型号重复时只采用一致的有效系数，类别不一致时保留共同系数和型号来源。 */
  public static ModelMatch byModel(List<ProductProperty> candidates, Function<String, BigDecimal> annualCoefficient) {
    if (candidates.isEmpty()) return new ModelMatch(null, null, false);
    BigDecimal common = null;
    var ruleCoefficients = new HashMap<String, BigDecimal>();
    var attributes = new LinkedHashSet<String>();
    for (var candidate : candidates) {
      boolean plate = isPlate(candidate);
      boolean standardByUsage = !plate && qualifiesAsStandardByUsage(candidate);
      var coefficient = plate || standardByUsage ? BigDecimal.ONE
          : ruleCoefficients.computeIfAbsent(candidate.getProductAttr(), annualCoefficient);
      if (coefficient == null) return new ModelMatch(null, null, false);
      if (common != null && common.compareTo(coefficient) != 0) return new ModelMatch(null, null, true);
      common = coefficient;
      attributes.add(standardByUsage ? "标准品" : candidate.getProductAttr());
    }
    return new ModelMatch(common, attributes.size() == 1 ? attributes.getFirst() : null, false);
  }

  public static boolean usesSupplementalClassification(ProductProperty property,
      com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput technical) {
    return (property == null || !isStandardClassification(property.getProductAttr()))
        && technical != null && technical.moduleSources().stream()
            .anyMatch(com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.ModuleSource::suppliesStandardClassification);
  }

  public static boolean qualifiesAsStandardByUsage(ProductProperty property) {
    return property != null && "非标品".equals(property.getProductAttr())
        && property.getEstimatedAnnualUsageWan() != null
        && property.getEstimatedAnnualUsageWan().compareTo(STANDARD_USAGE_THRESHOLD_WAN) >= 0;
  }

  public static BigDecimal from(ProductPropertyRule rule, String attribute, Integer year) {
    if (rule == null) return null;
    var rate = rule.getUpliftRate();
    if (rate == null || rate.signum() < 0 || rate.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException("产品属性上浮规则异常：" + attribute + "／" + year);
    }
    return BigDecimal.ONE.add(rate);
  }
}
