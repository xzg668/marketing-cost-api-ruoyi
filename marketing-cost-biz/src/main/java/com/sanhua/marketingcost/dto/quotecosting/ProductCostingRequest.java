package com.sanhua.marketingcost.dto.quotecosting;

/** 整单和单品共用的产品级核算命令。 */
public record ProductCostingRequest(
    String oaNo,
    Long oaFormItemId,
    String periodMonth,
    String initiatedBy,
    boolean force,
    boolean includeSavedCostRun,
    String preparedSourceRevision) {
  public ProductCostingRequest(String oaNo, Long oaFormItemId, String periodMonth, String initiatedBy,
      boolean force, boolean includeSavedCostRun) {
    this(oaNo, oaFormItemId, periodMonth, initiatedBy, force, includeSavedCostRun, null);
  }

  public ProductCostingRequest(String oaNo, Long oaFormItemId, String periodMonth, String initiatedBy, boolean force) {
    this(oaNo, oaFormItemId, periodMonth, initiatedBy, force, false);
  }

  public ProductCostingRequest afterPreparation(String revision) {
    if (revision == null || revision.isBlank()) throw new IllegalArgumentException("缺少本次核算的资料检查版本");
    return new ProductCostingRequest(oaNo, oaFormItemId, periodMonth, initiatedBy, force, includeSavedCostRun, revision);
  }
}
