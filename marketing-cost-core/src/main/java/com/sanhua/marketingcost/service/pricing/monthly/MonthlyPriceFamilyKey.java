package com.sanhua.marketingcost.service.pricing.monthly;

import java.time.YearMonth;
import java.util.Locale;
import java.util.Objects;

/** Stable competition scope, independent of the selected source or adopted price. */
public record MonthlyPriceFamilyKey(
    YearMonth month,
    String businessUnitType,
    String materialCode,
    String specification,
    String unit,
    String currency,
    TaxBasis taxBasis,
    String requestedSupplierCode,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    boolean specificationOnly,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    Long confirmedPackageItemId) implements Comparable<MonthlyPriceFamilyKey> {

  public MonthlyPriceFamilyKey(YearMonth month,String businessUnitType,String materialCode,
      String specification,String unit,String currency,TaxBasis taxBasis,String requestedSupplierCode,
      boolean specificationOnly) {
    this(month,businessUnitType,materialCode,specification,unit,currency,taxBasis,requestedSupplierCode,specificationOnly,null);
  }

  public MonthlyPriceFamilyKey(YearMonth month,String businessUnitType,String materialCode,
      String specification,String unit,String currency,TaxBasis taxBasis,String requestedSupplierCode) {
    this(month,businessUnitType,materialCode,specification,unit,currency,taxBasis,requestedSupplierCode,false);
  }

  public MonthlyPriceFamilyKey {
    Objects.requireNonNull(month, "Accounting month is required");
    if (month.getYear() < 1 || month.getYear() > 9999) {
      throw new IllegalArgumentException("Accounting month must use a four-digit positive year");
    }
    businessUnitType = required(businessUnitType, "Business unit").toUpperCase(Locale.ROOT);
    if (!businessUnitType.equals("COMMERCIAL") && !businessUnitType.equals("HOUSEHOLD")) {
      throw new IllegalArgumentException("Business unit must be COMMERCIAL or HOUSEHOLD");
    }
    materialCode = bounded(specificationOnly ? (materialCode == null ? "" : materialCode.trim()) : required(materialCode, "Material code"), "Material code", 64);
    specification = bounded(optional(specification), "Specification", 512);
    if (specificationOnly && specification == null)
      throw new IllegalArgumentException("Specification is required for a BOM without material code");
    // Unit conversion belongs to the existing adapter; do not guess aliases here.
    unit = bounded(required(unit, "Pricing unit"), "Pricing unit", 255);
    currency = required(currency, "Currency").toUpperCase(Locale.ROOT);
    if (!currency.matches("[A-Z]{3}")) {
      throw new IllegalArgumentException("Currency must be an explicit three-letter code");
    }
    Objects.requireNonNull(taxBasis, "Tax basis is required");
    requestedSupplierCode = bounded(optional(requestedSupplierCode), "Requested supplier code", 64);
    if (confirmedPackageItemId != null && (confirmedPackageItemId <= 0 || specificationOnly
        || requestedSupplierCode != null || taxBasis != TaxBasis.EXCLUDED || !"CNY".equals(currency)))
      throw new IllegalArgumentException("包装手填价必须来自已确认的包装明细，按不含税人民币计价");
  }

  public String canonical() {
    // An approved line can be adopted without competing with any public monthly price.
    if (confirmedPackageItemId != null)
      return MonthlyPriceCanonical.fields("APPROVED_PACKAGE_ITEM_V1", month.toString(), businessUnitType,
          materialCode, specification, unit, currency, taxBasis.name(), confirmedPackageItemId.toString());
    return MonthlyPriceCanonical.fields(specificationOnly ? "MONTHLY_PRICE_SPECIFICATION_FAMILY_V1" : "MONTHLY_PRICE_FAMILY_V1", month.toString(),
        businessUnitType, materialCode, specification, unit, currency, taxBasis.name(),
        requestedSupplierCode);
  }

  @Override
  public int compareTo(MonthlyPriceFamilyKey other) {
    return canonical().compareTo(Objects.requireNonNull(other, "Other family is required").canonical());
  }

  private static String required(String value, String field) {
    String normalized = optional(value);
    if (normalized == null) throw new IllegalArgumentException(field + " is required");
    return normalized;
  }

  private static String optional(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }

  private static String bounded(String value, String field, int maximum) {
    if (value != null && value.length() > maximum) {
      throw new IllegalArgumentException(field + " cannot exceed " + maximum + " characters");
    }
    return value;
  }
}
