package com.sanhua.marketingcost.dto.technicaldata;

import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe;
import java.math.BigDecimal;
import java.util.List;

/** 技术员对上传原表中一个位置的明确选择。物料属性、名称和累计用量由服务端推导。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record TechnicalBomSelection(String materialCode, String supplyMode, String itemNo, String unit,
    @JsonFormat(shape = JsonFormat.Shape.STRING) BigDecimal unitUsage, List<ElectronicDrawingRecipe.Entry> components) {
  public TechnicalBomSelection(String materialCode, String supplyMode, String itemNo, String unit, BigDecimal unitUsage) {
    this(materialCode, supplyMode, itemNo, unit, unitUsage, null);
  }
}
