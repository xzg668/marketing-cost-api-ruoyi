package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.mapper.FinanceDirectWageMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.math.BigDecimal;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class FinanceDirectWageCorrectionIntegrationTest extends BomMapperTestBase {
  private static final String PRODUCT = "WAGE-OVERRIDE-TEST";
  @Autowired private FinanceDirectWageMapper wages;
  @Autowired private JdbcTemplate jdbc;
  @Autowired private org.apache.ibatis.session.SqlSession session;

  @Test void onlyAnEffectiveChangeForTheSameWageEndsTheLatestCorrection() {
    log("COMMERCIAL", 2026, "DEFAULT", 13, 13);
    long checkpoint = wages.lastCmsChange(PRODUCT, 2026, "COMMERCIAL", BigDecimal.TEN);
    wages.addCorrection(PRODUCT, 2026, "COMMERCIAL", BigDecimal.valueOf(11), "核实后采用11元",
        1L, BigDecimal.TEN, checkpoint, "test", "2026-10");
    log("COMMERCIAL", 2026, "REFRESH", 10, 10);
    log("COMMERCIAL", 2026, "BLOCKED", 10, 12);
    log("HOUSEHOLD", 2026, "DEFAULT", 10, 11);
    log("COMMERCIAL", 2027, "DEFAULT", 10, 11);
    assertThat(wages.latestCorrection(PRODUCT, 2026, "COMMERCIAL").active()).isTrue();
    assertThat(wages.latestCorrection(PRODUCT, 2026, "HOUSEHOLD")).isNull();
    assertThat(wages.latestCorrection(PRODUCT, 2027, "COMMERCIAL")).isNull();
    assertThat(wages.lastCmsChange(PRODUCT, 2026, "COMMERCIAL", BigDecimal.TEN)).isEqualTo(checkpoint);

    log("COMMERCIAL", 2026, "DEFAULT", 10, 12);
    log("COMMERCIAL", 2026, "REFRESH", 12, 10);
    assertThat(wages.latestCorrection(PRODUCT, 2026, "COMMERCIAL").active()).isFalse();
    long nextCheckpoint = wages.lastCmsChange(PRODUCT, 2026, "COMMERCIAL", BigDecimal.TEN);
    wages.addCorrection(PRODUCT, 2026, "COMMERCIAL", BigDecimal.valueOf(13), "再次核实",
        2L, BigDecimal.TEN, nextCheckpoint, "test", "2026-10");
    var latest = wages.latestCorrection(PRODUCT, 2026, "COMMERCIAL");
    assertThat(latest.active()).isTrue();
    assertThat(latest.amountYuan()).isEqualByComparingTo("13");
    log("COMMERCIAL", 2026, "REFRESH", 10, 0);
    assertThat(wages.latestCorrection(PRODUCT, 2026, "COMMERCIAL").active()).isFalse();
  }

  private void log(String unit, int year, String action, int oldAmount, int newAmount) {
    jdbc.update("""
        INSERT INTO cms_cost_source_effective_log(business_unit_type,cost_year,parent_code,
          source_type,old_amount_yuan,new_amount_yuan,action_type)
        VALUES (?,?,?,'SALARY_DIRECT',?,?,?)
        """, unit, year, PRODUCT, oldAmount, newAmount, action);
    session.clearCache();
  }
}
