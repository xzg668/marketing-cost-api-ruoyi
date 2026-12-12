package com.sanhua.marketingcost.service.pricing.inquiry;

import com.sanhua.marketingcost.service.pricing.FactorPriceUnit;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.List;

/** One quotation's complete, non-overlapping market-price bands; lower exclusive, upper inclusive. */
public record InquiryRangePricing(String factorKey, String marketUnit, List<Band> bands) {
  public record Band(BigDecimal lower, BigDecimal upper, BigDecimal price, int sourceRow) {
    public Band {
      if (lower == null || lower.signum() < 0 || upper != null && upper.compareTo(lower) <= 0)
        throw new IllegalArgumentException("区间下限须非负，上限须大于下限；最后一档上限可以留空");
      InquiryWorkbookParser.amount(price);
    }
  }

  public InquiryRangePricing {
    if (factorKey == null || factorKey.isBlank()) throw new IllegalArgumentException("区间价缺少行情因素");
    FactorPriceUnit.require(marketUnit);
    if (bands == null || bands.isEmpty()) throw new IllegalArgumentException("区间价至少填写一档");
    bands = bands.stream().sorted(Comparator.comparing(Band::lower)).toList();
    for (int index = 1; index < bands.size(); index++) {
      var previous = bands.get(index - 1);
      if (previous.upper() == null || previous.upper().compareTo(bands.get(index).lower()) > 0)
        throw new IllegalArgumentException("同一询价的行情区间重叠，请检查第" + bands.get(index).sourceRow() + "行");
    }
  }

  public BigDecimal price(BigDecimal marketPrice) {
    if (marketPrice == null) throw new IllegalArgumentException("区间询价缺少行情价");
    for (var band : bands) {
      if (marketPrice.compareTo(band.lower()) > 0
          && (band.upper() == null || marketPrice.compareTo(band.upper()) <= 0)) return band.price();
    }
    var last = bands.getLast();
    if (last.upper() != null && marketPrice.compareTo(last.upper()) > 0) {
      BigDecimal step = last.upper().subtract(last.lower());
      BigDecimal minDelta = null, maxDelta = null;
      int first = bands.size() - 1;
      while (first > 0) {
        var previous = bands.get(first - 1);
        var current = bands.get(first);
        if (previous.upper().compareTo(current.lower()) != 0
            || previous.upper().subtract(previous.lower()).compareTo(step) != 0) break;
        var delta = current.price().subtract(previous.price());
        minDelta = minDelta == null ? delta : minDelta.min(delta);
        maxDelta = maxDelta == null ? delta : maxDelta.max(delta);
        first--;
      }
      int intervals = bands.size() - 1 - first;
      if (intervals >= 3 && minDelta.signum() >= 0
          && maxDelta.subtract(minDelta).compareTo(new BigDecimal("0.001")) <= 0) {
        var steps = marketPrice.subtract(last.upper()).divide(step, 0, RoundingMode.CEILING);
        var count = BigDecimal.valueOf(intervals);
        return last.price().multiply(count).add(last.price().subtract(bands.get(first).price()).multiply(steps))
            .divide(count, 4, RoundingMode.HALF_UP);
      }
    }
    throw new MissingBand("行情价" + marketPrice.stripTrailingZeros().toPlainString() + marketUnit
        + "未命中询价区间");
  }

  public static final class MissingBand extends IllegalArgumentException {
    private MissingBand(String message) { super(message); }

    public MissingBand customerDifference(BigDecimal financialPrice, String unit) {
      return new MissingBand("财务未税单价 " + financialPrice.stripTrailingZeros().toPlainString() + " 元/" + unit
          + "，客户侧" + getMessage() + "，材料差异待核价");
    }
  }
}
