package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;

@Tag("integration")
class FurnaceQuotaIntegrationTest extends BomMapperTestBase {
  @Autowired FurnaceQuotaService service;
  @Autowired FurnaceQuotaStore store;
  @Autowired JdbcTemplate db;
  private final FurnaceQuotaStore.Operator actor = new FurnaceQuotaStore.Operator(123, "核算员");
  private final FurnaceQuota first = new FurnaceQuota("2040", PART_BRASS, 1, "161", "211", "5", null);
  private final FurnaceQuota july = new FurnaceQuota("2040", PART_BRASS, 7, "161", "235", "6", null);
  private final FurnaceQuota second = new FurnaceQuota("2040", PART_STAINLESS, 1, "161", "291", "5", null);
  private final FurnaceQuotaWorkbook.Upload file = new FurnaceQuotaWorkbook.Upload("定额.xlsx", List.of(
      new FurnaceQuotaWorkbook.Line(2, first), new FurnaceQuotaWorkbook.Line(3, july)));

  @BeforeEach void reset() {
    db.update("DELETE FROM lp_business_change_log WHERE biz_domain='FURNACE_SHIFT_QUOTA' AND biz_id=2040");
    db.update("DELETE FROM lp_furnace_shift_quota WHERE quota_year=2040");
  }

  @Test void 两种炉独立取价且不能跨年或提前采用七月价() {
    service.create(first, actor);
    service.create(second, actor);
    service.create(july, actor);
    assertThatThrownBy(() -> service.create(first, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(store.effective(PART_BRASS, YearMonth.parse("2040-06"), false).quota()).isEqualTo(first);
    assertThat(store.effective(PART_BRASS, YearMonth.parse("2040-07"), false).quota()).isEqualTo(july);
    assertThat(store.effective(PART_STAINLESS, YearMonth.parse("2040-08"), false).quota()).isEqualTo(second);
    assertThat(store.effective(VALVE_STAINLESS, YearMonth.parse("2040-08"), false)).isNull();
    assertThat(store.effective(PART_BRASS, YearMonth.parse("2041-01"), false)).isNull();
    assertThat(store.history(PART_BRASS, 2040)).hasSize(2);
    assertThat(store.history(PART_STAINLESS, 2040)).hasSize(1);
  }

  @Test void 调整只修改指定炉型月份且拒绝过期预览和并发覆盖() {
    String original = service.preview(file).fingerprint();
    assertThat(store.history(PART_BRASS, 2040)).isEmpty();
    assertThat(service.confirm(file, original, actor).inserted()).isEqualTo(2);
    assertThat(service.confirm(file, service.preview(file).fingerprint(), actor).unchanged()).isEqualTo(2);
    String stale = service.preview(file).fingerprint();
    var updated = new FurnaceQuota("2040", PART_BRASS, 7, "161", "241.05", "7.5", null);
    service.edit(1, updated, actor);
    assertThatThrownBy(() -> service.edit(1, july, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThatThrownBy(() -> service.confirm(file, stale, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(store.history(PART_BRASS, 2040).getFirst().before()).isEqualTo(july);
    assertThat(store.history(PART_BRASS, 2040).getFirst().after()).isEqualTo(updated);
    assertThat(store.find(first, false).quota()).isEqualTo(first);
    assertThat(service.confirm(file, service.preview(file).fingerprint(), actor).updated()).isEqualTo(1);
  }

  @Test void 写日志失败整批回滚() {
    db.execute("""
        CREATE TRIGGER reject_quota BEFORE INSERT ON lp_business_change_log FOR EACH ROW
        BEGIN IF NEW.biz_domain='FURNACE_SHIFT_QUOTA' AND NEW.biz_id=2040 AND JSON_EXTRACT(NEW.after_value,'$.effectiveMonth')=7 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END
        """);
    try {
      var fp = service.preview(file).fingerprint();
      assertThatThrownBy(() -> service.confirm(file, fp, actor)).isInstanceOf(DataAccessException.class);
      assertThat(store.find(first, false)).isNull();
      assertThat(store.history(PART_BRASS, 2040)).isEmpty();
    } finally { db.execute("DROP TRIGGER reject_quota"); }
  }
}
