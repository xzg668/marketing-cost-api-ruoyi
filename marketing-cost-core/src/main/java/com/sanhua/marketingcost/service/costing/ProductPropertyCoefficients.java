package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.entity.ProductPropertyRule;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.ModelAttribute;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.math.BigDecimal;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.function.Function;
import java.util.function.Supplier;

/** Annual product-property coefficients used by master data and costing. */
public final class ProductPropertyCoefficients {
  private static final BigDecimal STANDARD_USAGE_THRESHOLD_WAN = BigDecimal.TEN;
  public static final String CUSTOM_PRODUCT = "定制品";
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

  /** 对照表中的定制品有独立年度规则。技术员手工补录仍只选标准品或非标品。 */
  static boolean isCostingClassification(String attribute) {
    return isStandardClassification(attribute) || CUSTOM_PRODUCT.equals(attribute);
  }

  /** U9 存的是类别代码，年度上浮规则用中文类别名。兼容已同步的中文值。 */
  public static String u9Classification(String value) {
    if (value == null) return null;
    return switch (value.trim()) {
      case "101", "标准品" -> "标准品";
      case "102", "非标准品", "非标品" -> "非标品";
      default -> null;
    };
  }

  public record U9Match(String attribute, String rawValue, boolean byModel, boolean conflicting) {
    public String conflictMessage(String model) {
      return "U9 料品档案中型号 " + model + " 的产品属性不一致，请核实标准品或非标品分类";
    }
  }

  /** 料号的有效分类优先，型号不能覆盖它。 */
  public static U9Match matchU9(String codeAttribute, String model, Supplier<List<ModelAttribute>> readModel) {
    String attribute = u9Classification(codeAttribute);
    if (attribute != null) return new U9Match(attribute, codeAttribute.trim(), false, false);
    if (model == null || model.isBlank()) return new U9Match(null, null, false, false);
    var values = new LinkedHashSet<String>();
    for (var row : readModel.get()) {
      String candidate = u9Classification(row.productAttr());
      if (candidate == null) continue;
      if (attribute != null && !attribute.equals(candidate)) return new U9Match(null, null, true, true);
      attribute = candidate;
      values.add(row.productAttr().trim());
    }
    return new U9Match(attribute, String.join("/", values), true, false);
  }

  /** 纯型号核算的临时身份不能当成真实料号查询。 */
  public static boolean isModelOnly(String costingCode, String productModel) {
    return productModel != null && !productModel.isBlank()
        && (costingCode == null || costingCode.isBlank()
            || costingCode.equals(QuoteProductIdentityUtils.resolveCostingCode(null, productModel, null)));
  }

  public record ModelMatch(BigDecimal coefficient, String attribute, boolean conflicting) {
    public boolean suppliesClassification() {
      return coefficient != null && (attribute == null || isCostingClassification(attribute));
    }
  }

  /** 型号重复时只采用一致的有效系数，类别不一致时保留共同系数和型号来源。 */
  public static ModelMatch byModel(List<ProductProperty> candidates, Function<String, BigDecimal> annualCoefficient) {
    return byModel(candidates, annualCoefficient, false);
  }

  public static ModelMatch byModel(List<ProductProperty> candidates, Function<String, BigDecimal> annualCoefficient,
      boolean highQuoteUsage) {
    if (candidates.isEmpty()) return new ModelMatch(null, null, false);
    BigDecimal common = null;
    var ruleCoefficients = new HashMap<String, BigDecimal>();
    var attributes = new LinkedHashSet<String>();
    for (var candidate : candidates) {
      boolean plate = isPlate(candidate);
      boolean standardByUsage = !plate && "非标品".equals(candidate.getProductAttr())
          && (highQuoteUsage || reachesUsageThreshold(candidate));
      var coefficient = plate || standardByUsage ? BigDecimal.ONE
          : ruleCoefficients.computeIfAbsent(candidate.getProductAttr(), annualCoefficient);
      if (coefficient == null) return new ModelMatch(null, null, false);
      if (common != null && common.compareTo(coefficient) != 0) return new ModelMatch(null, null, true);
      common = coefficient;
      attributes.add(plate || standardByUsage ? "标准品" : candidate.getProductAttr());
    }
    return new ModelMatch(common, attributes.size() == 1 ? attributes.getFirst() : null, false);
  }

  public static boolean usesSupplementalClassification(ProductProperty property,
      com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput technical) {
    return (property == null || !isCostingClassification(property.getProductAttr()))
        && technical != null && technical.moduleSources().stream()
            .anyMatch(com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.ModuleSource::suppliesStandardClassification);
  }

  public static boolean qualifiesAsStandardByUsage(ProductProperty property) {
    return property != null && "非标品".equals(property.getProductAttr())
        && reachesUsageThreshold(property);
  }

  public static boolean reachesUsageThreshold(ProductProperty property) {
    return property != null && property.getEstimatedAnnualUsageWan() != null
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
