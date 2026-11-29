package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.QuoteProductBomCostingBuildService;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomPreview;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.util.Map;

/** Authorized in-memory BOM evidence for the original price preparation strategies. */
public record TechnicalBomCalculationInput(QuoteBomReadContext context,EffectiveBomPreview effective,
    QuoteProductBomCostingBuildService.Preview settlement,
    Map<String,TechnicalManufacturingInputs.Input> manufacturing,TechnicalBomContent completeBom,
    java.util.List<TechnicalDataSourceFact> materialSources) {
  public TechnicalBomCalculationInput(QuoteBomReadContext context,EffectiveBomPreview effective,
      QuoteProductBomCostingBuildService.Preview settlement,
      Map<String,TechnicalManufacturingInputs.Input> manufacturing,TechnicalBomContent completeBom) {
    this(context,effective,settlement,manufacturing,completeBom,java.util.List.of());
  }
  public TechnicalBomCalculationInput { manufacturing=Map.copyOf(manufacturing);materialSources=java.util.List.copyOf(materialSources); }
}
