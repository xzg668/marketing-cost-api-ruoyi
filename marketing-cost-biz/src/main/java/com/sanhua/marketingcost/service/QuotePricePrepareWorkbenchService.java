package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotePriceRenewal;
import java.util.Optional;

public interface QuotePricePrepareWorkbenchService {

  QuotePricePrepareWorkbenchResponse getPricePrepare(
      String oaNo, Long oaFormItemId, String periodMonth);

  QuotePricePrepareWorkbenchResponse checkPriceSources(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request);

  QuotePricePrepareWorkbenchResponse checkSupplierReviewCandidates(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request);

  /** Returns only a complete, still-current preparation; null means use normal preparation. */
  QuotePricePrepareWorkbenchResponse currentForCosting(
      String oaNo, Long oaFormItemId, String periodMonth);

  Optional<MonthlyQuotePriceRenewal.Result> renewMonthlyPrices(
      String oaNo, Long oaFormItemId, String periodMonth);

  QuotePricePrepareWorkbenchResponse generate(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request);

  /** Generates both price scenarios for the product pipeline, retaining detailed blocking results. */
  QuotePricePrepareWorkbenchResponse generateForCosting(
      String oaNo, Long oaFormItemId, QuotePricePrepareGenerateRequest request);
}
