package com.sanhua.marketingcost.service.settlement;

import java.time.LocalDate;
import java.util.List;

/** 读取 U9 副产品档案和废料映射，并转换为统一引擎可消费的内存候选。 */
public interface BomByproductSettlementAdapter {

  default BomByproductSettlementReadResult read(List<BomSettlementNode> nodes, LocalDate date,
      String org, String unit, String purpose, String month) {
    return read(nodes, date, org, unit, purpose);
  }

  BomByproductSettlementReadResult read(
      List<BomSettlementNode> nodes,
      LocalDate asOfDate,
      String priceOrgCode,
      String businessUnitType,
      String bomPurpose);
}
