package com.sanhua.marketingcost.service.pricing.monthly;

import java.util.*;

/** Source I/O happens before adoption locks; implementations return complete financial evidence. */
@FunctionalInterface
public interface MonthlyPriceCandidateResolver {
  MonthlyMaterialPrices.Candidates resolve(MonthlyMaterialPrices.Context context,Set<MonthlyPriceRequest> requests,
      java.util.function.Function<Set<MonthlyPriceRequest>,MonthlyMaterialPrices.Candidates> dependencies);
  record FormulaSource(String materialCode, String orgCode, String priceType) {}
  /** Single-source readers have no additional price types to compare. */
  default List<FormulaSource> formulaSources(String unit, Set<String> materials) { return List.of(); }
  /** Only return higher-priority matches or blockers. A miss keeps the saved monthly fact. */
  default MonthlyMaterialPrices.Candidates resolveHigher(MonthlyMaterialPrices.Context context,
      java.util.Map<MonthlyPriceRequest,FormulaPricePriority> saved,
      java.util.function.Function<Set<MonthlyPriceRequest>,MonthlyMaterialPrices.Candidates> dependencies) {
    return new MonthlyMaterialPrices.Candidates(java.util.Map.of(),java.util.Map.of());
  }
  default MonthlyMaterialPrices.Candidates resolveScrap(MonthlyMaterialPrices.Context context,Set<MonthlyPriceRequest> requests,
      java.util.function.Function<Set<MonthlyPriceRequest>,MonthlyMaterialPrices.Candidates> dependencies) {
    return resolve(context,requests,dependencies);
  }
}
