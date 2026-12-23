package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomResponse;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomCostingCandidate;

/** 核算工作台第 1 步的单产品本次计价 BOM 应用服务。 */
public interface QuoteEffectiveBomApplicationService {

  com.sanhua.marketingcost.service.effectivebom.EffectiveBomPreview previewInput(
      com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext context,
      java.util.List<com.sanhua.marketingcost.entity.BomRawHierarchy> rows);

  com.sanhua.marketingcost.dto.quotebom.QuoteMaterialShapeScope materialShapeScope(String oaNo, Long oaFormItemId);

  /** 只读查看已准备的树或当前可用的 U9 结构，不建卡、不写默认选择。 */
  com.sanhua.marketingcost.dto.quotebom.QuoteMaterialShapeScope previewMaterialChoices(String oaNo, Long itemId);

  QuoteEffectiveBomResponse getEffectiveBom(String oaNo, Long oaFormItemId);

  /** 浏览已准备的来源，不建立月度快照或补写明细。 */
  QuoteEffectiveBomResponse readPreparedBom(String oaNo, Long oaFormItemId);

  QuoteEffectiveBomResponse rebuildPreview(String oaNo, Long oaFormItemId);

  QuoteEffectiveBomResponse removeDrawingPurchase(String oaNo, Long oaFormItemId,
      String sourcePath, String expectedVariantHash);

  QuoteEffectiveBomResponse previewAlternative(
      String oaNo,
      Long oaFormItemId,
      String periodMonth,
      String alternativeGroupKey,
      String selectedMaterialCode);

  QuoteEffectiveBomCostingCandidate prepareRepriceCandidate(
      com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation calculation);


  QuoteEffectiveBomCostingCandidate prepareCostingCandidate(
      String oaNo, Long oaFormItemId);
}
