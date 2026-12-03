package com.sanhua.marketingcost.service.pricing;

import com.sanhua.marketingcost.service.pricing.monthly.MaterialShapePriceScope;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceFamilyKey;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceRequest;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 单次计算内收集待确认事项；只读预检查不因此写入数据库。 */
public final class SupplierPriceReviewContext {
  private final Long oaFormItemId;
  private final String priceOrgCode;
  private final boolean packagingHighestFallback;
  private final Set<SupplierPriceScope> repriceHighestPriceScopes;
  private final Map<ProcessingFeeScope, ProcessingFeePreference> repriceProcessingFeeSources;
  private final Map<String, SupplierPriceReview> reviews;
  public record SuccessfulReview(SupplierPriceReview review, String evidenceSha256) {}
  public record ProcessingFeeScope(MonthlyPriceFamilyKey family, String priceOrgCode) {
    public static ProcessingFeeScope of(MonthlyPriceRequest request) {
      return new ProcessingFeeScope(request.family(), request.priceOrgCode());
    }
  }
  public record ProcessingFeePreference(long sourceCostVersionId, String sourceType, boolean legacyFixedPriceFallback) {
    public ProcessingFeePreference(long sourceCostVersionId, String sourceType) {
      this(sourceCostVersionId, sourceType, false);
    }
    public ProcessingFeePreference {
      if (sourceCostVersionId <= 0 || !("FIXED".equals(sourceType) || "ORDER".equals(sourceType))
          || (legacyFixedPriceFallback && !"FIXED".equals(sourceType)))
        throw new IllegalArgumentException("委外加工费沿用需要有效的原成本版本和来源类型");
    }
  }
  private record ReviewEvidenceKey(String scopeKey, String evidenceSha256) {}
  private final Map<ReviewEvidenceKey, SuccessfulReview> successfulReviews;

  public SupplierPriceReviewContext(Long oaFormItemId) {
    this(oaFormItemId, null, new LinkedHashMap<>(), new LinkedHashMap<>(), false, Set.of(), Map.of());
  }

  private SupplierPriceReviewContext(Long itemId, String orgCode,
      Map<String, SupplierPriceReview> reviews, Map<ReviewEvidenceKey, SuccessfulReview> successfulReviews,
      boolean packagingHighestFallback, Set<SupplierPriceScope> repriceHighestPriceScopes,
      Map<ProcessingFeeScope, ProcessingFeePreference> repriceProcessingFeeSources) {
    this.oaFormItemId = itemId;
    this.priceOrgCode = orgCode;
    this.reviews = reviews;
    this.successfulReviews = successfulReviews;
    this.packagingHighestFallback = packagingHighestFallback;
    this.repriceHighestPriceScopes = repriceHighestPriceScopes;
    this.repriceProcessingFeeSources = repriceProcessingFeeSources;
  }

  public SupplierPriceReviewContext forOrganization(String orgCode) {
    return new SupplierPriceReviewContext(oaFormItemId, orgCode, reviews, successfulReviews,
        packagingHighestFallback, repriceHighestPriceScopes, repriceProcessingFeeSources);
  }

  public SupplierPriceReviewContext forSupplementalPackaging() {
    return new SupplierPriceReviewContext(oaFormItemId, priceOrgCode, reviews, successfulReviews,
        true, repriceHighestPriceScopes, repriceProcessingFeeSources);
  }
  public boolean packagingHighestFallback() { return packagingHighestFallback; }

  public SupplierPriceReviewContext withRepriceHighestPriceScopes(Set<SupplierPriceScope> scopes) {
    return new SupplierPriceReviewContext(oaFormItemId, priceOrgCode, reviews, successfulReviews,
        packagingHighestFallback, Set.copyOf(scopes), repriceProcessingFeeSources);
  }

  public SupplierPriceReviewContext withRepriceProcessingFeeSources(
      Map<ProcessingFeeScope, ProcessingFeePreference> sources) {
    return new SupplierPriceReviewContext(oaFormItemId, priceOrgCode, reviews, successfulReviews,
        packagingHighestFallback, repriceHighestPriceScopes, Map.copyOf(sources));
  }

  public ProcessingFeePreference repriceProcessingFeeSource(MonthlyPriceRequest request) {
    return MaterialShapePriceScope.isProcessingFee(request.conditions().materialShapeScope())
        ? repriceProcessingFeeSources.get(ProcessingFeeScope.of(request)) : null;
  }

  boolean repriceHighestFallback(SupplierPriceScope scope) { return repriceHighestPriceScopes.contains(scope); }

  public Long oaFormItemId() { return oaFormItemId; }
  public String priceOrgCode() { return priceOrgCode; }
  public void add(SupplierPriceReview review) {
    reviews.put(review.scopeKey(), review);
  }
  /** Binds a successful consumer decision to its precise public candidate, without publishing the decision. */
  public void add(SupplierPriceReview review, String evidenceSha256) {
    if (evidenceSha256 == null || !evidenceSha256.matches("[0-9a-f]{64}"))
      throw new IllegalArgumentException("Price evidence SHA-256 is required");
    add(review);
    successfulReviews.put(new ReviewEvidenceKey(review.scopeKey(), evidenceSha256),
        new SuccessfulReview(review, evidenceSha256));
  }
  /** Successful choices remain available if the same scope is read again in this plan. */
  public List<SuccessfulReview> successfulReviews() { return List.copyOf(successfulReviews.values()); }
  /** Start another candidate plan in the same operation without retaining a losing selection. */
  public void clear() { reviews.clear(); successfulReviews.clear(); }
  public List<SupplierPriceReview> reviews() { return List.copyOf(reviews.values()); }
}
