package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.service.furnace.FurnaceProcesses.normalized;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceType;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.technicaldata.TechnicalFurnaceCatalog;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 财务按炉型查工序，分页和导出均在去重、筛选后按指定月份重新试算。 */
@Service
@Transactional(readOnly = true)
public class FurnaceProcessSheet {
  public record Page(String month, boolean hasProcesses, boolean missingQuota, int total, FurnaceCostSheet sheet) {}

  private final TechnicalFurnaceCatalog catalog;
  private final FurnaceQuotaStore store;
  private final QuotePricingPeriod periods;

  public FurnaceProcessSheet(TechnicalFurnaceCatalog catalog, FurnaceQuotaStore store, QuotePricingPeriod periods) {
    this.catalog = catalog;
    this.store = store;
    this.periods = periods;
  }

  public Page page(FurnaceType type, String month, String keyword, int page, int size) {
    if (page < 1 || size < 1 || size > 100) throw new IllegalArgumentException("请检查明细页码和每页行数");
    return query(type, month, keyword, (long) (page - 1) * size, size);
  }

  public byte[] export(FurnaceType type, String month, String keyword) {
    var data = query(type, month, keyword, 0, Long.MAX_VALUE);
    if (data.missingQuota()) throw new IllegalArgumentException(data.month() + " 未维护" + type.label() + "单班能耗定额");
    if (data.sheet() == null) throw new IllegalArgumentException("当前没有可导出的炉焊明细");
    return FurnaceCostWorkbook.processes(type.label() + "（" + data.month() + "）", data.sheet());
  }

  private Page query(FurnaceType type, String month, String keyword, long offset, long limit) {
    YearMonth period;
    try {
      period = YearMonth.parse(month == null || month.isBlank() ? periods.currentMonth("COMMERCIAL") : month);
    } catch (DateTimeParseException ex) {
      throw new IllegalArgumentException("试算月份应为年和月，例如 2026-01");
    }
    var parts = catalog.processes().stream().filter(part -> part.furnaceType() == type).toList();
    if (parts.isEmpty()) return new Page(period.toString(), false, false, 0, null);
    String search = normalized(keyword);
    var matches = parts.stream().filter(part -> normalized(part.name()).contains(search)
        || normalized(part.specification()).contains(search) || normalized(part.process()).contains(search)).toList();
    var rate = store.effective(type, period, false);
    if (rate == null) return new Page(period.toString(), true, true, matches.size(), null);
    var selected = matches.stream().skip(offset).limit(limit).toList();
    var sheet = selected.isEmpty() ? null : FurnaceCosts.calculate(selected, Map.of(type, rate));
    return new Page(period.toString(), true, false, matches.size(), sheet);
  }
}
