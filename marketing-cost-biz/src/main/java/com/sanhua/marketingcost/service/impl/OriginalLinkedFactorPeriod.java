package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.service.impl.OriginalLinkedWorkbookParser.FactorInput;
import com.sanhua.marketingcost.service.impl.OriginalLinkedWorkbookParser.Rule;
import java.util.Collections;
import java.util.LinkedHashMap;

/** 商用磁粉按目标核算月切换财务依据，保留原稿格和原始公式。 */
public final class OriginalLinkedFactorPeriod {
  static final String NEOLET_SOURCE = "联动价|NEOLET-6HR";
  static final String DERIVED_POWDER = "CONFIRMED_NEOLET_FINISHED_POWDER";
  public static final String MONTHLY_POWDER = "FINANCE_NEOLET_MONTHLY_POWDER";
  private static final String OXIDE_KEY = "AVG|氧化钕";
  private static final String POWDER_KEY = "AVG|NEOLET-6HR";

  private OriginalLinkedFactorPeriod() {}

  static boolean applies(String businessUnit, String org, String targetMonth) {
    return "COMMERCIAL".equals(businessUnit) && "210".equals(org)
        && targetMonth != null && targetMonth.compareTo("2026-12") >= 0;
  }

  private static boolean priorBinding(FactorInput factor) {
    return NEOLET_SOURCE.equals(factor.sourceKey()) && DERIVED_POWDER.equals(factor.bindingBasis())
        && OXIDE_KEY.equals(factor.canonicalKey());
  }

  public static boolean usesMonthlyPowder(Rule rule, String targetMonth) {
    return applies(rule.identity().businessUnitType(), rule.identity().orgCode(), targetMonth)
        && rule.factors().values().stream().anyMatch(f -> priorBinding(f)
            || (NEOLET_SOURCE.equals(f.sourceKey()) && MONTHLY_POWDER.equals(f.bindingBasis())
                && POWDER_KEY.equals(f.canonicalKey())));
  }

  public static Rule forMonth(Rule rule, String targetMonth) {
    if (!applies(rule.identity().businessUnitType(), rule.identity().orgCode(), targetMonth)
        || rule.factors().values().stream().noneMatch(OriginalLinkedFactorPeriod::priorBinding))
      return rule;
    var bindings = new LinkedHashMap<>(rule.factors());
    bindings.replaceAll((variable, f) -> priorBinding(f)
        ? new FactorInput(POWDER_KEY, f.address(), f.unit(), f.sourceUnit(), f.sourceKey(), MONTHLY_POWDER) : f);
    return new Rule(rule.identity(), rule.materialName(), rule.sheet(), rule.row(), rule.cell(),
        rule.sourceFormula(), rule.sourceFormulaText(), rule.numberFormat(), rule.taxIncluded(),
        rule.compiled(), Collections.unmodifiableMap(bindings), rule.originalPrice());
  }
}
