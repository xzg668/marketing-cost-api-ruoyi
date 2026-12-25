package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionResponse;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomCalculationInput;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession;
import java.util.Set;

/** 按当前 BOM 和正式价格源实时识别物料价格类型；只读，不生成产品级确认副本。 */
public interface QuotePriceTypeRecognitionService {

  QuotePriceTypeRecognitionResponse getRecognition(
      String oaNo, Long oaFormItemId, String periodMonth);

  QuotePriceTypeRecognitionResponse recognizeDrawing(TechnicalBomCalculationInput input,
      Set<QuotationPriceSession.Input> pendingPackages);

  default QuotePriceTypeRecognitionResponse getRecognitionWithProcessingFeeReview(
      String oaNo, Long oaFormItemId, String periodMonth) {
    return getRecognition(oaNo, oaFormItemId, periodMonth);
  }
}
