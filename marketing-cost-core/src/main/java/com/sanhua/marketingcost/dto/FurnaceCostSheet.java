package com.sanhua.marketingcost.dto;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.math.BigDecimal;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/** 整张炉焊费用表随该产品的辅料版本冻结。十进制字符串保留小数位，历史展示不查现行定额。 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record FurnaceCostSheet(String year, Integer revision, String ammoniaShift, String electricityShift,
    int speedHz, String distanceCm, int hours, String uplift, List<Line> lines, String total, Map<FurnaceType, Rate> rates) {
  public static final String COST_CODE = "AUX_FURNACE_ANNEAL";
  public static final String COST_NAME = "炉焊退火费用-汇总";

  public FurnaceCostSheet {
    lines = List.copyOf(lines);
    if (rates != null) rates = java.util.Collections.unmodifiableMap(new EnumMap<>(rates));
  }

  // 旧版冻结快照只含一组头部费率，重开原单时必须保持保存时的金额和字段，不套用当前定额。
  public FurnaceCostSheet(String year, int revision, String ammoniaShift, String electricityShift,
      int speedHz, String distanceCm, int hours, String uplift, List<Line> lines, String total) {
    this(year, revision, ammoniaShift, electricityShift, speedHz, distanceCm, hours, uplift, lines, total, null);
  }

  @JsonInclude(JsonInclude.Include.NON_NULL)
  public record Part(String name, String specification, String process, String seconds, FurnaceType furnaceType) {
    public Part(String name, String specification, String process, String seconds) {
      this(name, specification, process, seconds, null);
    }
    public Part withType(FurnaceType type) { return new Part(name, specification, process, seconds, type); }
  }

  public record Rate(String period, int revision, String ammoniaShift, String electricityShift, String uplift) {
    public String percentage() {
      return new BigDecimal(uplift).movePointRight(2).stripTrailingZeros().toPlainString() + "%";
    }
  }

  public Rate rate(Part part) {
    if (rates == null) return new Rate(year, revision, ammoniaShift, electricityShift, uplift);
    Rate value = rates.get(part.furnaceType());
    if (value == null) throw new IllegalStateException("炉焊明细缺少对应炉型的定额");
    return value;
  }

  public Map<FurnaceType, String> versions() {
    var result = new EnumMap<FurnaceType, String>(FurnaceType.class);
    if (rates != null) rates.forEach((type, rate) -> result.put(type, rate.period() + "/" + rate.revision()));
    return result;
  }

  public record Line(Part part, String output, String ammonia, String electricity, String before, String after) {}

  public List<Part> parts() {
    return lines.stream().map(Line::part).toList();
  }

  public String note() {
    if (rates != null) {
      return rates.entrySet().stream().map(entry -> {
        var value = entry.getValue();
        return entry.getKey().label() + "（" + value.period() + " 起）液氨 " + value.ammoniaShift()
            + "、电费 " + value.electricityShift() + " 元/班，上浮 " + value.percentage();
      }).collect(Collectors.joining("；")) + "。青铜焊膏按 0，逐行上浮后合计。";
    }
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
    var rate = rate(line.part());
    var row = new LinkedHashMap<String, String>();
    if (line.part().furnaceType() != null) row.put("furnaceName", line.part().furnaceType().label());
    row.put("materialName", line.part().name());
    row.put("specification", line.part().specification());
    row.put("processName", line.part().process());
    row.put("speedHz", Integer.toString(speedHz));
    row.put("distanceCm", distanceCm);
    row.put("seconds", line.part().seconds());
    row.put("hours", Integer.toString(hours));
    row.put("output", line.output());
    row.put("ammoniaShift", rate.ammoniaShift());
    row.put("electricityShift", rate.electricityShift());
    row.put("ammonia", line.ammonia());
    row.put("electricity", line.electricity());
    row.put("paste", rates == null ? "" : "0");
    row.put("before", line.before());
    row.put("uplift", rate.percentage());
    row.put("after", line.after());
    return row;
  }
}
