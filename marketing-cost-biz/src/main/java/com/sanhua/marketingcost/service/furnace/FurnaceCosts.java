package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.service.furnace.FurnaceQuota.plain;
import static java.math.RoundingMode.HALF_UP;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Line;
import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.dto.FurnaceCostSheet.Rate;
import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceType;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;

/** 预览、导出和保存共用此处的计算。上浮前先分别舍入两项单价，班产不先取整。 */
@Service
public class FurnaceCosts {
  static final int MAX_LINES = 500;
  static final int SPEED_HZ = 28;
  static final int HOURS = 7;
  private static final BigDecimal SHIFT_SECONDS = BigDecimal.valueOf(3600L * HOURS);
  private final FurnaceQuotaStore quotas;
  private final QuotePricingPeriod periods;

  // 节拍试算可先于名称和规格。保存必须校验完整工艺并锁定该月价格。
  private enum Use { ESTIMATE, COST, SAVE }

  public FurnaceCosts(FurnaceQuotaStore quotas, QuotePricingPeriod periods) {
    this.quotas = quotas;
    this.periods = periods;
  }

  /** 未传沿用原资料，空列表为技术员明确选否。价格只能从服务端取，客户端只回传预览版本。 */
  public record Input(String year, Map<FurnaceType, String> versions, List<Part> parts) {
    public boolean matchesRate(FurnaceCostSheet saved) {
      return saved != null && saved.year().equals(year) && saved.versions().equals(versions);
    }

    public boolean matches(FurnaceCostSheet saved) {
      return matchesRate(saved) && saved.parts().equals(parts);
    }
  }

  public FurnaceCostSheet preview(String businessUnit, List<Part> parts) {
    return priced(YearMonth.parse(periods.currentMonth(businessUnit)), parts, Use.ESTIMATE);
  }

  public FurnaceCostSheet forCost(String month, List<Part> parts) {
    return priced(YearMonth.parse(month), parts, Use.COST);
  }

  public FurnaceCostSheet resolve(String businessUnit, Input input, FurnaceCostSheet saved, boolean saving) {
    if (saved != null && input.matches(saved)) return saved;
    var calculated = priced(YearMonth.parse(periods.currentMonth(businessUnit)), input.parts(), saving ? Use.SAVE : Use.COST);
    if (!input.matchesRate(calculated)) {
      throw new IllegalArgumentException("年度定额已更新，请在炉焊明细中重新计算，核对金额后再保存");
    }
    return calculated;
  }

  private FurnaceCostSheet priced(YearMonth month, List<Part> parts, Use use) {
    checkSize(parts);
    var rates = new EnumMap<FurnaceType, FurnaceQuotaStore.Entry>(FurnaceType.class);
    // 每种炉型只取一次，固定顺序，避免两份混合明细以相反顺序锁定同一组定额。
    for (var type : FurnaceType.values()) {
      if (parts.stream().noneMatch(p -> p != null && p.furnaceType() == type)) continue;
      var entry = quotas.effective(type, month, use == Use.SAVE);
      if (entry == null) {
        throw new IllegalArgumentException("缺少 " + month.getYear() + " 年" + month.getMonthValue() + "月适用的"
            + type.label() + "单班能耗定额，请在核算基础配置中维护该炉型的定额");
      }
      rates.put(type, entry);
    }
    return calculate(parts, rates, use);
  }

  private static void checkSize(List<Part> parts) {
    if (parts == null || parts.isEmpty()) throw new IllegalArgumentException("请填写或上传炉焊退火明细");
    if (parts.size() > MAX_LINES) throw new IllegalArgumentException("炉焊明细不能超过 " + MAX_LINES + " 行");
  }

  static FurnaceCostSheet calculate(List<Part> parts, Map<FurnaceType, FurnaceQuotaStore.Entry> rates) {
    return calculate(parts, rates, Use.COST);
  }

  private static FurnaceCostSheet calculate(List<Part> parts, Map<FurnaceType, FurnaceQuotaStore.Entry> rates, Use use) {
    // 500 行是单次技术补录的限制。财务导出汇集多个成品的工序，可能超过这个数量。
    if (parts == null || parts.isEmpty()) throw new IllegalArgumentException("请填写或上传炉焊退火明细");
    var lines = new ArrayList<Line>();
    var used = new EnumMap<FurnaceType, Rate>(FurnaceType.class);
    BigDecimal total = BigDecimal.ZERO;
    for (var row : parts) {
      var part = normalize(row, lines.size() + 1, use);
      if (part.furnaceType() == null) throw new IllegalArgumentException("炉焊第 " + (lines.size() + 1) + " 行请选择炉型");
      var entry = rates.get(part.furnaceType());
      if (entry == null) throw new IllegalArgumentException("缺少" + part.furnaceType().label() + "单班能耗定额");
      var quota = entry.quota();
      used.computeIfAbsent(part.furnaceType(), type -> new Rate(quota.start().toString(), entry.revision(),
          quota.ammoniaShift(), quota.electricityShift(), plain(quota.upliftRatio())));
      var line = calculateLine(part, quota);
      lines.add(line);
      total = total.add(new BigDecimal(line.after()));
    }
    if (total.precision() - total.scale() > 12) throw new IllegalArgumentException("炉焊费用合计超出核算金额范围，请核对节拍和定额");
    var distance = BigDecimal.valueOf(69L * 60 * SPEED_HZ).divide(BigDecimal.valueOf(3L * 28), 6, HALF_UP);
    String year = used.values().iterator().next().period().substring(0, 4);
    return new FurnaceCostSheet(year, null, null, null, SPEED_HZ, plain(distance), HOURS, null, lines, total.toPlainString(), used);
  }

  private static Line calculateLine(Part part, FurnaceQuota quota) {
    var seconds = new BigDecimal(part.seconds());
    var output = SHIFT_SECONDS.divide(seconds, 8, HALF_UP);
    // 直接用单班费乘节拍再除以全班秒数，避免先将班产取整引入误差。
    var ammonia = new BigDecimal(quota.ammoniaShift()).multiply(seconds).divide(SHIFT_SECONDS, 4, HALF_UP);
    var power = new BigDecimal(quota.electricityShift()).multiply(seconds).divide(SHIFT_SECONDS, 4, HALF_UP);
    var before = ammonia.add(power);
    var after = before.multiply(BigDecimal.ONE.add(quota.upliftRatio())).setScale(4, HALF_UP);
    return new Line(part, plain(output), ammonia.toPlainString(), power.toPlainString(), before.toPlainString(), after.toPlainString());
  }

  static Part normalize(Part row, int number) {
    return normalize(row, number, Use.COST);
  }

  private static Part normalize(Part row, int number, Use use) {
    String prefix = "炉焊第 " + number + " 行";
    if (row == null) throw new IllegalArgumentException(prefix + "明细为空");
    boolean estimating = use == Use.ESTIMATE;
    String name = text(row.name(), prefix + "零部名称", estimating);
    String spec = text(row.specification(), prefix + "规格", estimating);
    String process = text(row.process(), prefix + "工序", estimating);
    if (!process.isEmpty() && !"退火".equals(process) && !"炉焊".equals(process)) throw new IllegalArgumentException(prefix + "工序请选择炉焊或退火");
    String raw = text(row.seconds(), prefix + "节拍", false);
    if (!raw.matches("(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)")) throw new IllegalArgumentException(prefix + "节拍请填写正数（秒）");
    BigDecimal seconds = new BigDecimal(raw).stripTrailingZeros();
    if (seconds.signum() <= 0 || seconds.scale() > 6 || seconds.precision() - seconds.scale() > 8) {
      throw new IllegalArgumentException(prefix + "节拍须大于 0，最多 8 位整数和 6 位小数");
    }
    return new Part(name, spec, process, plain(seconds), row.furnaceType());
  }

  private static String text(String value, String field, boolean optional) {
    if (value == null || value.isBlank()) {
      if (optional) return "";
      throw new IllegalArgumentException(field + "必填");
    }
    if (value.strip().length() > 255) throw new IllegalArgumentException(field + "不能超过 255 个字符");
    return value.strip();
  }
}
