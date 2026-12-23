package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.service.furnace.FurnaceQuota.plain;
import static java.math.RoundingMode.HALF_UP;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceCostSheet.Line;
import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Service;

/** 预览、导出和保存共用此处的计算。上浮前先分别舍入两项单价，班产不先取整。 */
@Service
public class FurnaceCosts {
  static final int MAX_LINES = 500;
  static final int SPEED_HZ = 28;
  static final int HOURS = 7;
  static final BigDecimal UPLIFT = new BigDecimal("0.05");
  private static final BigDecimal SHIFT_SECONDS = BigDecimal.valueOf(3600L * HOURS);
  private final FurnaceQuotaStore quotas;

  private final QuotePricingPeriod periods;

  public FurnaceCosts(FurnaceQuotaStore quotas, QuotePricingPeriod periods) {
    this.quotas = quotas;
    this.periods = periods;
  }

  /** null 兼容旧版未传，空列表表示本次明确选否。 */
  public record Input(String year, Integer revision, List<Part> parts) {
    public boolean matchesRate(String savedYear, int savedRevision) {
      return savedYear.equals(year) && Integer.valueOf(savedRevision).equals(revision);
    }

    public boolean matches(FurnaceCostSheet saved) {
      return saved == null ? parts != null && parts.isEmpty()
          : matchesRate(saved.year(), saved.revision()) && saved.parts().equals(parts);
    }
  }

  /** 技术编辑只认本业务单元已生效的调价月，包括跨月仍在办理的旧任务。 */
  public FurnaceCostSheet preview(String businessUnit, List<Part> parts) {
    return forCost(periods.currentMonth(businessUnit), parts);
  }

  /** 正式核算使用报价的生效月，调价批次试算使用其目标月，两者共用取价和公式。 */
  public FurnaceCostSheet forCost(String month, List<Part> parts) {
    return calculate(parts, annual(month, false));
  }

  public FurnaceCostSheet resolve(String businessUnit, Input input, FurnaceCostSheet saved, boolean saving) {
    if (input == null) return saved;
    if (input.parts() != null && input.parts().isEmpty()) return null;
    if (saved != null && input.matches(saved)) return saved;
    var rate = annual(periods.currentMonth(businessUnit), saving);
    if (!input.matchesRate(rate.quota().input().year(), rate.revision())) {
      throw new IllegalArgumentException("年度定额已更新，请在炉焊明细中重新计算，核对金额后再保存");
    }
    return calculate(input.parts(), rate);
  }

  private FurnaceQuotaStore.Entry annual(String month, boolean lock) {
    String year = month.substring(0, 4);
    var rate = quotas.find(year, lock);
    if (rate == null) throw new IllegalArgumentException("缺少 " + year + " 年炉焊单班能耗定额，请先在核算基础配置中维护该年度");
    return rate;
  }

  static FurnaceCostSheet calculate(List<Part> parts, FurnaceQuotaStore.Entry rate) {
    if (parts == null || parts.isEmpty()) throw new IllegalArgumentException("请填写或上传炉焊退火明细");
    if (parts.size() > MAX_LINES) throw new IllegalArgumentException("炉焊明细不能超过 " + MAX_LINES + " 行");
    var ammonia = rate.quota().ammoniaYuan();
    var electricity = rate.quota().electricityYuan();
    var lines = new ArrayList<Line>();
    BigDecimal total = BigDecimal.ZERO;
    for (var row : parts) {
      var part = normalize(row, lines.size() + 1);
      var seconds = new BigDecimal(part.seconds());
      var output = SHIFT_SECONDS.divide(seconds, 8, HALF_UP);
      var nh3 = ammonia.multiply(seconds).divide(SHIFT_SECONDS, 4, HALF_UP);
      var power = electricity.multiply(seconds).divide(SHIFT_SECONDS, 4, HALF_UP);
      var before = nh3.add(power);
      var after = before.multiply(BigDecimal.ONE.add(UPLIFT)).setScale(4, HALF_UP);
      total = total.add(after);
      lines.add(new Line(part, plain(output), nh3.toPlainString(), power.toPlainString(),
          before.toPlainString(), after.toPlainString()));
    }
    if (total.precision() - total.scale() > 12) throw new IllegalArgumentException("炉焊费用合计超出核算金额范围，请核对节拍和定额");
    // 28 Hz 时三分钟 69 cm。网速变化时每小时距离同比例换算。
    var distance = BigDecimal.valueOf(69L * 60 * SPEED_HZ).divide(BigDecimal.valueOf(3L * 28), 6, HALF_UP);
    return new FurnaceCostSheet(rate.quota().input().year(), rate.revision(), plain(ammonia), plain(electricity),
        SPEED_HZ, plain(distance), HOURS, UPLIFT.toPlainString(), lines, total.toPlainString());
  }

  static Part normalize(Part row, int number) {
    String prefix = "炉焊第 " + number + " 行";
    if (row == null) throw new IllegalArgumentException(prefix + "明细为空");
    String name = text(row.name(), prefix + "零部名称");
    String spec = text(row.specification(), prefix + "规格");
    String process = text(row.process(), prefix + "工序");
    if (!"退火".equals(process) && !"炉焊".equals(process)) throw new IllegalArgumentException(prefix + "工序请选择炉焊或退火");
    String raw = text(row.seconds(), prefix + "节拍");
    if (!raw.matches("(?:[0-9]+(?:[.][0-9]*)?|[.][0-9]+)")) throw new IllegalArgumentException(prefix + "节拍请填写正数（秒）");
    BigDecimal seconds = new BigDecimal(raw).stripTrailingZeros();
    if (seconds.signum() <= 0 || seconds.scale() > 6 || seconds.precision() - seconds.scale() > 8) {
      throw new IllegalArgumentException(prefix + "节拍须大于 0，最多 8 位整数和 6 位小数");
    }
    return new Part(name, spec, process, plain(seconds));
  }

  private static String text(String value, String field) {
    if (value == null || value.isBlank()) throw new IllegalArgumentException(field + "必填");
    if (value.strip().length() > 255) throw new IllegalArgumentException(field + "不能超过 255 个字符");
    return value.strip();
  }
}
