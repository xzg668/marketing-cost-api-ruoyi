package com.sanhua.marketingcost.service.pricing.monthly;

import java.math.BigDecimal;
import java.util.Collection;
import java.util.Map;

/** Calculation-local price inputs shared by normal, manufacturing and packaging consumers. */
public interface QuotationPriceSession {
  /** Shared only within one explicit preparation context; never a thread-local or a global cache. */
  final class Scope {
    private QuotationPriceSession session;
    private boolean inspection;
    public boolean inspection() { return inspection; }
    public void enableInspection() {
      if(session!=null) throw new IllegalStateException("价格读取开始后不能改变检查模式");
      inspection=true;
    }
    public QuotationPriceSession get() { return session; }
    public QuotationPriceSession initialize(java.util.function.Supplier<QuotationPriceSession> factory) {
      if (session == null) session = java.util.Objects.requireNonNull(factory.get());
      return session;
    }
  }

  enum Purpose { MATERIAL, SCRAP, PACKAGE, OUTSOURCE_PROCESS_FEE }

  /** Null tax retains the existing raw source amount; no implicit tax conversion is allowed. */
  record Input(String materialCode, String organization, String unit, String specification,
      TaxBasis taxBasis, String supplier, NonCuConditions conditions, BigDecimal basisQuantity,
      Purpose purpose) {}

  record Value(MonthlyPriceRequest request, MonthlyAdoptionPlan.Selection selection,
      BigDecimal financialPrice, BigDecimal customerPrice) {}

  record Read(Map<Input, Value> values, Map<Input, MonthlyMaterialPrices.Problem> problems) {
    public Read { values = Map.copyOf(values); problems = Map.copyOf(problems); }
  }

  Read read(Collection<Input> inputs);

  /** Actual inputs already read by the original consumers; does not initiate another lookup. */
  default Read inspected() { throw new UnsupportedOperationException("Price inspection is not available"); }


  MonthlyMaterialPrices.Context context();

  /** 同一次报价使用的客户基价，未指定时不推断客户行情。 */
  default com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices customerPrices() {
    return com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices.copperAndZinc(null, null);
  }

  NonCuConditions conditions(String organization);

  /** Bind the original BOM's selected pricing paths to this preparation attempt. */
  void bindScope(MonthlyBomPricingScope.Scope scope);

  /** The immutable original-tree selection for this attempt; never inferred from old settlement IDs. */
  default java.util.Optional<MonthlyBomPricingScope.Scope> bomScope() {
    return java.util.Optional.empty();
  }

  /** Record a priced occurrence only after the existing consumer accepts its calculation input. */
  void consume(String path, Input input, BigDecimal effectiveQuantity);

  /** Restores a base input captured by an existing aggregate calculator. */
  void consume(String path, Value value, BigDecimal effectiveQuantity);

  MonthlyAdoptionPlan plan();
}
