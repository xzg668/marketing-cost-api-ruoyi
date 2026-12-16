package com.sanhua.marketingcost.util;

import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.TimeZone;
import org.springframework.util.StringUtils;

/** 中国业务日历及月份格式；普通报价的有效月份由 QuotePricingPeriod 决定。 */
public final class CostPricingPeriodUtils {

  /** All costing dates use the China business calendar, independent of server locale. */
  public static final ZoneId BUSINESS_ZONE = ZoneId.of("Asia/Shanghai");

  private CostPricingPeriodUtils() {}

  /** 两个进程均在创建 Spring 应用和定时器之前设置。只改变日历解释，不改变系统时钟。 */
  public static void useBusinessTimeZone() {
    TimeZone.setDefault(TimeZone.getTimeZone(BUSINESS_ZONE));
  }

  /** 审计记录携带 +08:00 偏移，保留同一瞬间及原有精度。 */
  public static String businessTimestamp(Instant instant) {
    return DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(instant.atZone(BUSINESS_ZONE));
  }

  public static LocalDate currentPricingDate() {
    return LocalDate.now(BUSINESS_ZONE);
  }

  public static String currentPricingMonth() {
    return YearMonth.from(currentPricingDate()).toString();
  }

  public static String normalizePricingMonth(String pricingMonth) {
    if (!StringUtils.hasText(pricingMonth)) {
      return currentPricingMonth();
    }
    try {
      return YearMonth.parse(pricingMonth.trim()).toString();
    } catch (RuntimeException ex) {
      throw new IllegalArgumentException("periodMonth 格式必须是 YYYY-MM", ex);
    }
  }

}
