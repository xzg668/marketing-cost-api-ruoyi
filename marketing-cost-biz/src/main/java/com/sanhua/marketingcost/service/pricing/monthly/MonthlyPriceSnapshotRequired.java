package com.sanhua.marketingcost.service.pricing.monthly;

import java.time.LocalDateTime;
import org.springframework.dao.ConcurrencyFailureException;

/** Newly adopted prices committed independently after the quoting transaction opened its read view. */
public final class MonthlyPriceSnapshotRequired extends ConcurrencyFailureException {
  private final MonthlyAdoptionPlan adopted;
  private final String businessUnit;
  private final String oaNo;
  private final Long itemId;
  private final String productCode;
  private final String bomSource;
  private final String month;
  private final LocalDateTime priceAsOfTime;

  public MonthlyPriceSnapshotRequired(MonthlyAdoptionPlan adopted, MonthlyMaterialPrices.Context context,
      String bomSource) {
    super("首次采用的月价已提交，需在新事务中复核当前报价");
    this.adopted = adopted;
    this.businessUnit = context.businessUnitType();
    this.oaNo = context.oaNo();
    this.itemId = context.oaFormItemId();
    this.productCode = context.productCode();
    this.bomSource = bomSource;
    this.month = context.month().toString();
    this.priceAsOfTime = context.priceAsOfTime();
  }

  public LocalDateTime priceAsOfTime() { return priceAsOfTime; }

  public MonthlyAdoptionPlan planFor(String unit, String order, Long item, String product, String source, String period) {
    if (!businessUnit.equals(unit) || !oaNo.equals(order) || !itemId.equals(item)
        || !productCode.equals(product) || !bomSource.equals(source) || !month.equals(period))
      throw new ConcurrencyFailureException("月价采用后产品、BOM来源或核算月份变化，请重新准备当前报价");
    return adopted;
  }
}
