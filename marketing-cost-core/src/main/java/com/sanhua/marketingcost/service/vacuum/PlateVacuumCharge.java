package com.sanhua.marketingcost.service.vacuum;

import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;

/** 见机表与费用一览表共用。AH、AJ 的三位小数仅用于显示，AK 只在最终除以满炉数时舍入。 */
public record PlateVacuumCharge(PlateVacuumEntry entry, int year, BigDecimal kwh,
    BigDecimal unitPrice, BigDecimal amount) {
  private static final BigDecimal UPLIFT = new BigDecimal("1.05");

  public static PlateVacuumCharge calculate(PlateVacuumEntry entry, int year, BigDecimal kwh, BigDecimal unitPrice) {
    if (!entry.required()) return new PlateVacuumCharge(entry, year, null, null, BigDecimal.ZERO);
    var amount = kwh.multiply(unitPrice).multiply(UPLIFT)
        .divide(BigDecimal.valueOf(entry.quantity()), 4, RoundingMode.HALF_UP);
    return new PlateVacuumCharge(entry, year, kwh, unitPrice, amount);
  }

  public BigDecimal unitKwh() {
    return kwh.divide(BigDecimal.valueOf(entry.quantity()), MathContext.DECIMAL128);
  }

  public BigDecimal cost() {
    return kwh.multiply(unitPrice).divide(BigDecimal.valueOf(entry.quantity()), MathContext.DECIMAL128);
  }
}
