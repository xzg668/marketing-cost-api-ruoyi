package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.service.furnace.FurnaceQuotaTest.input;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;

@Tag("integration")
@Sql("/db/V439__furnace_shift_quota.sql")
class FurnaceQuotaIntegrationTest extends BomMapperTestBase {
  @Autowired FurnaceQuotaService service;
  @Autowired FurnaceQuotaStore store;
  @Autowired JdbcTemplate db;
  private final FurnaceQuotaStore.Operator actor = new FurnaceQuotaStore.Operator(123, "报价员");
  private final FurnaceQuota.Input first = input("2027", "0.54", "15.61", "3");
  private final FurnaceQuota.Input prior = input("2026", "0.55", "-5.13", "3");
  private final FurnaceQuotaWorkbook.Upload file = new FurnaceQuotaWorkbook.Upload("定额.xlsx", List.of(
      new FurnaceQuotaWorkbook.Line(4, FurnaceQuota.calculate(first)), new FurnaceQuotaWorkbook.Line(17, FurnaceQuota.calculate(prior))));

  @BeforeEach void reset() {
    db.update("DELETE FROM lp_business_change_log WHERE biz_domain='FURNACE_SHIFT_QUOTA'");
    db.update("DELETE FROM lp_furnace_shift_quota");
  }

  @Test void oneYearOneRowWithVersionAndHistory() {
    service.create(first, actor);
    assertThatThrownBy(() -> service.create(first, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThatIllegalArgumentException().isThrownBy(() -> service.edit("2027", 1, prior, actor));
    service.edit("2027", 1, first, actor);
    assertThat(store.history(2027)).hasSize(1);
    var next = input("2027", "0.6", "10", "2");
    service.edit("2027", 1, next, actor);
    assertThatThrownBy(() -> service.edit("2027", 1, first, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(store.list()).hasSize(1);
    assertThat(store.history(2027).getFirst().before().input()).isEqualTo(first);
    assertThat(store.history(2027).getFirst().after().input()).isEqualTo(next);
  }

  @Test void realImportOnlyTouchesChangedYearsAndRejectsStalePreview() {
    service.create(input("2025", "1", "0", "3"), actor);
    String original = service.preview(file).fingerprint();
    assertThat(store.list()).hasSize(1);
    assertThat(service.confirm(file, original, actor).inserted()).isEqualTo(2);
    assertThat(service.confirm(file, service.preview(file).fingerprint(), actor).unchanged()).isEqualTo(2);
    String stale = service.preview(file).fingerprint();
    service.edit("2027", 1, input("2027", "0.7", "2", "3"), actor);
    assertThatThrownBy(() -> service.confirm(file, stale, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(service.confirm(file, service.preview(file).fingerprint(), actor).updated()).isEqualTo(1);
    assertThat(store.history(2026)).hasSize(1);
    assertThat(store.history(2027)).hasSize(3);
    assertThat(store.list()).extracting(r -> r.quota().input().year()).containsExactly("2027","2026","2025");
  }

  @Test void secondHistoryFailureRollsBackBothYears() {
    db.execute("""
        CREATE TRIGGER reject_quota BEFORE INSERT ON lp_business_change_log FOR EACH ROW
        BEGIN IF NEW.biz_domain='FURNACE_SHIFT_QUOTA' AND NEW.biz_id=2026 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END
        """);
    try {
      var fp = service.preview(file).fingerprint();
      assertThatThrownBy(() -> service.confirm(file, fp, actor)).isInstanceOf(DataAccessException.class);
      assertThat(store.list()).isEmpty();
      assertThat(store.history(2027)).isEmpty();
    } finally { db.execute("DROP TRIGGER reject_quota"); }
  }
}
