package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 仅在曾以 UTC 运行的环境配置旧 JVM 的截止时刻。只用于已确认由旧 JVM 写入的展示字段。
 * 数据库 NOW()、外部时间、业务月份和计算底稿均不走此处。
 */
@Component
public final class BusinessTimeHistory {
  public static final BusinessTimeHistory NONE = new BusinessTimeHistory("", "");
  private final LocalDateTime utcBefore;
  private final Set<Long> utcFinanceBatches;

  public BusinessTimeHistory(
      @Value("${business.time.legacy-utc-before:}") String boundary,
      @Value("${business.time.legacy-utc-finance-batches:}") String financeBatches) {
    utcBefore = boundary.isBlank() ? null : LocalDateTime.ofInstant(Instant.parse(boundary), ZoneOffset.UTC);
    utcFinanceBatches = Arrays.stream(financeBatches.split(","))
        .map(String::trim).filter(value -> !value.isEmpty()).map(Long::valueOf)
        .collect(Collectors.toUnmodifiableSet());
  }

  public LocalDateTime utcBefore() {
    return utcBefore;
  }

  public LocalDateTime fromOldJvm(LocalDateTime time) {
    if (utcBefore == null || time == null || !time.isBefore(utcBefore)) return time;
    return time.atOffset(ZoneOffset.UTC).atZoneSameInstant(CostPricingPeriodUtils.BUSINESS_ZONE).toLocalDateTime();
  }

  /** 财务发布曾使用不同时区的运行环境，只处理现场核实过的批次。 */
  public LocalDateTime financePublication(Long batchId, LocalDateTime time) {
    return batchId != null && utcFinanceBatches.contains(batchId) ? fromOldJvm(time) : time;
  }

  /** 普通核算和调价均由 Java 记录试算时间。 */
  public LocalDateTime trial(QuoteCostRunVersion version, LocalDateTime time) {
    String number = version.getVersionNo();
    return number != null && (number.startsWith("COST-") || number.startsWith("MRP-"))
        ? fromOldJvm(time) : time;
  }

  /** 普通核算由 Java 确认，月度调价的确认时间由数据库生成。 */
  public LocalDateTime confirmation(QuoteCostRunVersion version) {
    String number = version.getVersionNo();
    LocalDateTime time = version.getConfirmedAt();
    return number != null && number.startsWith("COST-") ? fromOldJvm(time) : time;
  }
}
