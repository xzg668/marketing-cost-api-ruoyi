package com.sanhua.marketingcost.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeParseException;
import java.util.TimeZone;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.api.parallel.Resources;

class BusinessTimeHistoryTest {
  private final BusinessTimeHistory history =
      new BusinessTimeHistory("2026-12-15T08:15:00Z", "91, 94,95");
  private final LocalDateTime old = LocalDateTime.parse("2026-11-30T16:01:02.345");

  @Test
  void oldJvmCrossesMonthOnceAndKeepsPrecision() {
    assertThat(history.fromOldJvm(old)).isEqualTo("2026-12-01T00:01:02.345");
    assertThat(history.fromOldJvm(null)).isNull();
    assertThat(history.fromOldJvm(history.utcBefore().minusNanos(1)))
        .isEqualTo("2026-12-15T16:14:59.999999999");
    assertThat(history.fromOldJvm(history.utcBefore())).isEqualTo(history.utcBefore());
    assertThat(history.fromOldJvm(old.plusMonths(1))).isEqualTo(old.plusMonths(1));
  }

  @Test
  void noAssumptionsWithoutValidatedCutoff() {
    assertThat(BusinessTimeHistory.NONE.fromOldJvm(old)).isEqualTo(old);
    assertThat(new BusinessTimeHistory("", "95").financePublication(95L, old)).isEqualTo(old);
    assertThatThrownBy(() -> new BusinessTimeHistory("2026-12-15T08:15:00", ""))
        .isInstanceOf(DateTimeParseException.class);
  }

  @Test
  void originalFinanceTimestampsFromOtherProcessesStayIntact() {
    assertThat(history.financePublication(95L, old)).isEqualTo(old.plusHours(8));
    assertThat(history.financePublication(128L, old)).isEqualTo(old);
    assertThat(history.financePublication(130L, old)).isEqualTo(old);
    assertThat(history.financePublication(null, old)).isEqualTo(old);
  }

  @Test
  void sqlConfirmationIsAlreadyBeijingAndNoVersionIsMutated() {
    var version = new QuoteCostRunVersion();
    version.setConfirmedAt(old);
    version.setVersionNo("COST-001");
    assertThat(history.confirmation(version)).isEqualTo(old.plusHours(8));
    assertThat(version.getConfirmedAt()).isEqualTo(old);
    version.setVersionNo("MRP-001");
    assertThat(history.confirmation(version)).isEqualTo(old);
    assertThat(history.trial(version, old)).isEqualTo(old.plusHours(8));
    version.setVersionNo("OTHER");
    assertThat(history.trial(version, old)).isEqualTo(old);
    assertThat(history.confirmation(version)).isEqualTo(old);
  }

  @Test
  @ResourceLock(Resources.TIME_ZONE)
  void apiAndWorkerBootstrapUseBeijingWithoutMovingInstant() {
    TimeZone original = TimeZone.getDefault();
    try {
      TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
      Instant time = Instant.parse("2026-12-31T16:00:00Z");
      CostPricingPeriodUtils.useBusinessTimeZone();
      assertThat(ZoneId.systemDefault()).isEqualTo(ZoneId.of("Asia/Shanghai"));
      var local = time.atZone(ZoneId.systemDefault());
      assertThat(local.toLocalDateTime()).isEqualTo("2027-01-01T00:00:00");
      assertThat(local.toInstant()).isEqualTo(time);
      assertThat(CostPricingPeriodUtils.normalizePricingMonth(" 2026-11 ")).isEqualTo("2026-11");
    } finally {
      TimeZone.setDefault(original);
    }
  }
}
