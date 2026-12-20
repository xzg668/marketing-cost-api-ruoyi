package com.sanhua.marketingcost.dto;

/** Exact public-source scopes after resolving each consumer's applicable context. */
public final class CostRunFeeQuery {
  private CostRunFeeQuery() {}

  public record Department(int year, String division, String subject, String businessUnitType) {
    public Department { businessUnitType = optionalUnit(businessUnitType); }
  }
  public record Manufacture(int year, String matchLevel, String matchKey, String businessUnitType) {
    public Manufacture { businessUnitType = optionalUnit(businessUnitType); }
  }
  /** 同一批中按报价行隔离专用费率，行号不参与相同核算条件的归并。 */
  public record CompressorOemSelection(@com.fasterxml.jackson.annotation.JsonIgnore Long itemId, String businessUnitType) {}
  public record ThreeExpense(int year, String productCategory, String productLine, String businessUnitType) {}
  /** All normalized dimensions used to select one row from the annual three-expense table. */
  public record ThreeExpenseSelection(ThreeExpense scope, String department, String office,
      String commercialOverseasFlag, String householdSalesMode, String matchedDepartment,
      String specialDepartment) {}
  public record OtherExpense(String productCode) {}
  public record Property(Integer year, String productCode, String businessUnitType) {
    public Property { businessUnitType = optionalUnit(businessUnitType); }
  }
  public record PropertyModel(int year, String productModel, String businessUnitType) {}
  public record U9PropertyModel(String model, String organizationCode) {}
  /** 行号用于精确取数和批内隔离；月度调价按实际属性、用量与单位分组，不按行号拆分。 */
  public record PropertyContext(@com.fasterxml.jackson.annotation.JsonIgnore Long itemId,
      String businessUnitType, String model) {
    public PropertyContext {
      model = modelKey(model);
    }
    public static String modelKey(String model) {
      return model == null || model.isBlank() ? null : model.strip().toUpperCase(java.util.Locale.ROOT);
    }
  }
  public record PropertyFacts(int slot, Long specialId, String specialAttribute,
      java.math.BigDecimal annualVolume, String annualUnit) {}
  public record PropertyRule(int year, String productAttr, String businessUnitType) {}
  public record QualityLoss(int year, String bareProductCode, String businessUnitType) {}
  public record Dimension(String dimensionType, String sourceSystem, String sourceValue, String businessUnitType) {}
  public record Rule(String ruleCode, String pricingMonth, String businessUnitType) {}
  public record Material(String materialCode, String organizationCode) {}
  public record ManufactureModel(String model, String organizationCode) {}
  public record NetLossModel(String model, String organizationCode) {}

  private static String optionalUnit(String value) {
    return value == null || value.isBlank() ? null : value.trim();
  }
}
