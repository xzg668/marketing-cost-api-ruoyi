package com.sanhua.marketingcost.service.settlement;

import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.PricePrepareGap;
import java.util.Objects;

/** 完整 BOM 的投料和重量已知，缺的是公共回收关系。只核对本位置独立计价的原料。 */
public record BomScrapMappingGap(@com.fasterxml.jackson.annotation.JsonIgnore String parentPath,
    String hierarchy, String parentCode, String parentName, String materialCode, String materialName,
    java.math.BigDecimal grossWeightG, java.math.BigDecimal netWeightG) {
  public boolean appliesTo(BomCostingRow row) {
    return materialCode.equals(row.getMaterialCode()) && row.getPath().startsWith(parentPath);
  }

  public String message() {
    return "BOM " + hierarchy + " " + Objects.toString(parentName, "制造件") + "（" + parentCode
        + "）的原料 " + materialCode + " 缺少回收废料映射，请财务核实";
  }

  public PricePrepareGap toPriceGap() {
    var gap = new PricePrepareGap();
    gap.setMaterialCode(parentCode);
    gap.setGapMaterialCode(materialCode);
    gap.setMaterialName(materialName);
    gap.setGapType("MISSING_SCRAP_MAPPING");
    gap.setReasonCode("MISSING_SCRAP_MAPPING");
    gap.setSourceTable("lp_material_scrap_ref");
    gap.setItemType("NORMAL");
    gap.setMessage(message());
    gap.setActionType("SUPPLEMENT_SCRAP_MAPPING");
    gap.setActionTarget(materialCode);
    return gap;
  }
}
