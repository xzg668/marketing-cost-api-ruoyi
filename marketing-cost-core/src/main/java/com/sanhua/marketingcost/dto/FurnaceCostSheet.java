package com.sanhua.marketingcost.dto;

import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 整张炉焊费用表随该产品的辅料版本冻结。十进制字符串保留小数位，历史展示不查现行定额。 */
public record FurnaceCostSheet(String year, int revision, String ammoniaShift, String electricityShift,
    int speedHz, String distanceCm, int hours, String uplift, List<Line> lines, String total) {
  public static final String COST_CODE = "AUX_FURNACE_ANNEAL";
  public static final String COST_NAME = "炉焊退火费用-汇总";

  public FurnaceCostSheet {
    lines = List.copyOf(lines);
  }

  public record Part(String name, String specification, String process, String seconds) {}

  public record Line(Part part, String output, String ammonia, String electricity, String before, String after) {}

  public List<Part> parts() {
    return lines.stream().map(Line::part).toList();
  }

  public String note() {
    return year + " 年定额，液氨 " + ammoniaShift + "、电费 " + electricityShift + " 元/班，"
        + hours + " 小时/班，青铜焊膏按 0，逐行上浮 "
        + new BigDecimal(uplift).movePointRight(2).stripTrailingZeros().toPlainString() + "% 后合计";
  }

  public CostAmountComposition composition() {
    return new CostAmountComposition("TECH_FURNACE", "逐行将单班液氨费、电费分别除以班产，四舍五入到 4 位，再相加上浮。"
        + "每行上浮后保留 4 位小数，合计计入材料费一次。", total, "0", note(), List.of(),
        lines.stream().map(this::detail).toList());
  }

  private Map<String, String> detail(Line line) {
    var row = new LinkedHashMap<String, String>();
    row.put("materialName", line.part().name());
    row.put("specification", line.part().specification());
    row.put("processName", line.part().process());
    row.put("speedHz", Integer.toString(speedHz));
    row.put("distanceCm", distanceCm);
    row.put("seconds", line.part().seconds());
    row.put("hours", Integer.toString(hours));
    row.put("output", line.output());
    row.put("ammoniaShift", ammoniaShift);
    row.put("electricityShift", electricityShift);
    row.put("ammonia", line.ammonia());
    row.put("electricity", line.electricity());
    row.put("paste", "");
    row.put("before", line.before());
    row.put("uplift", new BigDecimal(uplift).movePointRight(2).stripTrailingZeros().toPlainString() + "%");
    row.put("after", line.after());
    return row;
  }
}
