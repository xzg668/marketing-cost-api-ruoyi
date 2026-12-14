package com.sanhua.marketingcost.service.pricing;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.time.LocalDate;

/** 各价格源先确定每家供应商的有效报价，再交给统一的供货比率规则。 */
public record SupplierPriceCandidate(
    String key, String supplierCode, String supplierName, BigDecimal unitPrice,
    LocalDate effectiveFrom, LocalDate effectiveTo,
    @JsonInclude(JsonInclude.Include.NON_NULL) String sourceType,
    @JsonInclude(JsonInclude.Include.NON_NULL) String source,
    @JsonInclude(JsonInclude.Include.NON_NULL) @JsonFormat(shape = JsonFormat.Shape.STRING) LocalDate approvalDate) {
  public SupplierPriceCandidate(String key, String supplierCode, String supplierName, BigDecimal unitPrice,
      LocalDate effectiveFrom, LocalDate effectiveTo) {
    this(key, supplierCode, supplierName, unitPrice, effectiveFrom, effectiveTo, null, null, null);
  }
}
