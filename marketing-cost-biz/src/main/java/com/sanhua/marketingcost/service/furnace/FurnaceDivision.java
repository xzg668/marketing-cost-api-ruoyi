package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.dto.FurnaceType;
import java.util.ArrayList;
import java.util.List;

/** 料品档案决定可用的炉型，不能由浏览器指定事业部。 */
public enum FurnaceDivision {
  PARTS, VALVE, UNKNOWN, OTHER;

  static FurnaceDivision from(List<String> units) {
    var values = units.stream().map(unit -> unit == null ? "" : unit.strip()).distinct().toList();
    if (values.size() != 1) return UNKNOWN;
    return switch (values.getFirst()) {
      case "商用部品事业部", "部品事业部" -> PARTS;
      case "商用四通阀事业部", "四通阀事业部" -> VALVE;
      case "" -> UNKNOWN;
      default -> OTHER;
    };
  }

  boolean accepts(FurnaceType type) {
    return switch (this) {
      case PARTS -> type == PART_BRASS || type == PART_STAINLESS;
      case VALVE -> type == VALVE_STAINLESS;
      default -> false;
    };
  }

  public List<Part> assign(List<Part> parts) {
    if (this == UNKNOWN || this == OTHER) {
      throw new IllegalArgumentException("请先核对报价成品的料品档案，需能唯一确定部品或四通阀事业部");
    }
    if (parts == null) throw new IllegalArgumentException("请填写炉焊退火明细");
    var result = new ArrayList<Part>();
    for (Part part : parts) {
      String row = "炉焊第 " + (result.size() + 1) + " 行";
      if (part == null) throw new IllegalArgumentException(row + "明细为空");
      var type = part.furnaceType();
      if (this == VALVE && type != null && !accepts(type)) {
        throw new IllegalArgumentException(row + "四通阀事业部只能使用四通阀不锈钢炉");
      }
      if (this == PARTS && !accepts(type)) {
        throw new IllegalArgumentException(row + "请选择部品黄铜炉或部品不锈钢炉");
      }
      result.add(this == VALVE ? part.withType(VALVE_STAINLESS) : part);
    }
    return List.copyOf(result);
  }
}
