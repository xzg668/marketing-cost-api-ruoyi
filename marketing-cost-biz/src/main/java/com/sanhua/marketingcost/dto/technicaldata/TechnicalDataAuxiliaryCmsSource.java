package com.sanhua.marketingcost.dto.technicaldata;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.sanhua.marketingcost.service.costing.SinteredBaseSurfaceCosts.Reference;
import java.math.BigDecimal;
import java.util.List;

/** CMS 提供的是每产品科目金额，不是辅料采购单价。 */
public record TechnicalDataAuxiliaryCmsSource(String materialNo, String name, String model,
    String accountingMonth, String businessUnitType, String fingerprint, List<Item> items) {
  public record Item(Long sourceId, String subjectCode, String subjectName,
      String sourcePeriod, BigDecimal sourceAmount,
      @JsonInclude(JsonInclude.Include.NON_NULL) Reference surface) {
    public BigDecimal adopted(BigDecimal input) {
      if (surface == null || input == null || input.compareTo(sourceAmount) != 0) return input;
      if (surface.issue() != null) throw new IllegalArgumentException(surface.issue());
      return surface.remainingAmount();
    }

    public BigDecimal excluded(BigDecimal adopted) {
      return surface != null && surface.excludedAmount() != null && surface.excludedAmount().signum() != 0
          && adopted != null && adopted.compareTo(surface.remainingAmount()) == 0 ? surface.excludedAmount() : null;
    }

    public Item withSurface(Reference value) {
      return new Item(sourceId, subjectCode, subjectName, sourcePeriod, sourceAmount, value);
    }
  }
}
