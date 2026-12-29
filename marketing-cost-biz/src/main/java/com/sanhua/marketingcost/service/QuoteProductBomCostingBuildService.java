package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.quotebom.QuoteBomCostingBuildResponse;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope;
import com.sanhua.marketingcost.service.settlement.BomScrapMappingGap;
import java.util.List;

public interface QuoteProductBomCostingBuildService {
  Preview previewInput(com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext context,
      com.sanhua.marketingcost.service.effectivebom.EffectiveBomPreview bom,
      java.util.Map<String,com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.Input> manufacturing);
  record Preview(List<BomCostingRow> rows, MonthlyBomPricingScope.Scope pricingScope,
      List<String> inputIssues, List<OutsourceScrapIssue> outsourceScrapIssues,
      List<BomScrapMappingGap> missingScrapMappings) {
    public Preview(List<BomCostingRow> rows, MonthlyBomPricingScope.Scope pricingScope,
        List<String> inputIssues, List<OutsourceScrapIssue> outsourceScrapIssues) {
      this(rows, pricingScope, inputIssues, outsourceScrapIssues, List.of());
    }
    public Preview(List<BomCostingRow> rows, MonthlyBomPricingScope.Scope pricingScope) {
      this(rows, pricingScope, List.of(), List.of());
    }
    public Preview {
      missingScrapMappings = List.copyOf(missingScrapMappings);
      inputIssues=List.copyOf(inputIssues);
      outsourceScrapIssues = List.copyOf(outsourceScrapIssues);
      rows = List.copyOf(rows);
      java.util.Objects.requireNonNull(pricingScope);
    }
  }

  Preview previewForReprice(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation input,
      String effectiveBuildBatchId);

  void buildForReprice(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation input,
      String effectiveBuildBatchId);

  /** 从同一不可变有效树只读规划当前计价行；不更新结算行、准备记录或月价。 */
  Preview previewFromEffectiveBom(
      Long oaFormItemId, String effectiveBuildBatchId);

  /** 只从不可变最终有效BOM生成当前OA产品行的第2步结算行。 */
  QuoteBomCostingBuildResponse buildFromEffectiveBom(
      Long oaFormItemId, String effectiveBuildBatchId);
}
