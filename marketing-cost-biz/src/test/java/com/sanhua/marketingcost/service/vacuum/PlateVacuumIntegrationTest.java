package com.sanhua.marketingcost.service.vacuum;

import static com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.*;
import static com.sanhua.marketingcost.service.vacuum.PlateVacuumWorkbook.*;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;

@Tag("integration")
@Sql("/db/V441__plate_vacuum.sql")
class PlateVacuumIntegrationTest extends BomMapperTestBase {
  @Autowired PlateVacuumCatalog catalog;
  @Autowired PlateVacuumImport imports;
  @Autowired JdbcTemplate db;
  private final Actor actor = new Actor(18L, "核算员");
  private final Input current = new Input(2026, "2232.700", "0.55", 0);
  private final Input next = new Input(2027, "2232.7", "0.60", 0);
  private final String model = "S11AH-62L-04";

  @BeforeEach void reset() {
    db.update("DELETE FROM lp_business_change_log WHERE biz_domain='PLATE_VACUUM'");
    db.update("DELETE FROM lp_plate_vacuum_model");
    db.update("DELETE FROM lp_plate_vacuum_config");
  }

  @Test void annualPriceReusesCapacityAndChangesNeitherOtherYearNorSavedAmount() {
    assertThat(catalog.charge(model, 2026)).isNull();
    catalog.approve(model, true, 240, 101L);
    var unpriced = catalog.list(2026, model, 1, 20);
    assertThat(unpriced.configured()).isFalse();
    assertThat(unpriced.rows().getFirst().amount()).isNull();
    assertThatThrownBy(() -> catalog.charge(model, 2026)).isInstanceOf(PlateVacuumPower.MissingConfig.class);
    assertThatThrownBy(() -> catalog.export(2026, "")).isInstanceOf(PlateVacuumPower.MissingConfig.class);
    catalog.save(null, current, actor);
    var saved = catalog.charge(model, 2026);
    assertThat(saved.amount()).isEqualByComparingTo("5.3724");
    var rows = catalog.list(2026, "S11AH", 1, 20);
    assertThat(rows.configured()).isTrue();
    assertThat(rows.rows().getFirst()).isEqualTo(new Row(saved.entry().id(), model, true, 240, "2232.7",
        "9.303", "0.55", "5.117", "5.3724"));
    assertThatThrownBy(() -> catalog.charge(model, 2027)).isInstanceOf(PlateVacuumPower.MissingConfig.class);
    catalog.save(null, next, actor);
    assertThat(catalog.charge(model, 2027).amount()).isEqualByComparingTo("5.8608");
    catalog.save(2026, new Input(2026, "1200", "0.50", 1), actor);
    assertThat(catalog.charge(model, 2026).amount()).isEqualByComparingTo("2.625");
    assertThat(catalog.charge(model, 2027).amount()).isEqualByComparingTo("5.8608");
    assertThat(saved.amount()).isEqualByComparingTo("5.3724");
    assertThat(catalog.list(2027, "", 1, 20).total()).isEqualTo(1);
  }

  @Test void approvalIdempotentExactMatchAndExemptWithoutAnnualConfig() throws Exception {
    catalog.approve(" " + model + " ", false, null, 1L);
    catalog.approve(model, false, null, 1L);
    catalog.approve(model, true, 999, 2L);
    assertThat(catalog.find(model.toLowerCase())).isNull();
    assertThat(catalog.find("S11AH")).isNull();
    assertThat(catalog.charge(model, 2028).entry().required()).isFalse();
    assertThat(catalog.list(2028, "", 1, 20).total()).isOne();
    var exported = parse("用电.xlsx", catalog.export(2028, ""));
    assertThat(exported.lines().getFirst().entry().required()).isFalse();
    assertThat(imports.preview(2028, exported).unchanged()).isOne();
    assertThat(audits()).isOne();
  }

  @Test void preventsInvalidConfigAndConcurrentEdit() {
    for (String value : List.of("0", "-2", "1.123456789", "1e300", "1000000", "")) {
      assertThatIllegalArgumentException().isThrownBy(() -> catalog.save(null, new Input(2026, "15", value, 0), actor));
    }
    catalog.save(null, current, actor);
    assertThatThrownBy(() -> catalog.save(null, current, actor)).isInstanceOf(OptimisticLockingFailureException.class);
    assertThatIllegalArgumentException().isThrownBy(() -> catalog.save(2026, next, actor));
    catalog.save(2026, new Input(2026, "2232.70", "0.550", 1), actor);
    assertThat(audits()).isOne();
    catalog.save(2026, new Input(2026, "1200", "0.50", 1), actor);
    assertThatThrownBy(() -> catalog.save(2026, new Input(2026, "1200", "0.70", 1), actor))
        .isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(catalog.configs().getFirst().revision()).isEqualTo(2);
  }

  @Test void previewOnlyAndStalePlanRejectedThenImportPreservesProcessValues() throws Exception {
    var full = new Upload("满炉数.xlsx", List.of(
        new Line(4, new PlateVacuumEntry(null, model, true, 240), List.of(new Field(31, "102.6", true))),
        new Line(5, new PlateVacuumEntry(null, "0001", false, null), List.of())), List.of());
    var original = imports.preview(2026, full);
    assertThat(original.added()).isEqualTo(2);
    assertThat(catalog.find(model)).isNull();
    catalog.approve(model, true, 300, 10L);
    assertThatThrownBy(() -> imports.confirm(2026, full, original.fingerprint(), actor))
        .isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(catalog.find("0001")).isNull();
    var second = imports.preview(2026, full);
    assertThat(second.updated()).isOne();
    assertThat(second.added()).isOne();
    imports.confirm(2026, full, second.fingerprint(), actor);
    assertThat(imports.preview(2026, full).unchanged()).isEqualTo(2);
    var adjustment = new Upload("调整.xlsx", List.of(
        new Line(4, new PlateVacuumEntry(null, model, true, 333), List.of())), List.of());
    imports.confirm(2026, adjustment, imports.preview(2026, adjustment).fingerprint(), actor);
    catalog.approve(model, true, 300, 10L);
    catalog.save(null, current, actor);
    var exported = parse("导出.xlsx", catalog.export(2026, "62L"));
    assertThat(exported.lines()).hasSize(1);
    assertThat(exported.lines().getFirst().fields()).contains(new Field(31, "102.6", true));
    assertThat(exported.lines().getFirst().entry().quantity()).isEqualTo(333);
    assertThat(audits()).isEqualTo(5);
  }

  @Test void failedChangeLogRollsBackModelAndConfig() {
    db.execute("""
        CREATE TRIGGER reject_vacuum BEFORE INSERT ON lp_business_change_log FOR EACH ROW
        BEGIN IF NEW.biz_domain='PLATE_VACUUM' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='test'; END IF; END
        """);
    try {
      assertThatThrownBy(() -> catalog.save(null, current, actor)).isInstanceOf(DataAccessException.class);
      assertThatThrownBy(() -> catalog.approve(model, true, 240, 1L)).isInstanceOf(DataAccessException.class);
      assertThat(catalog.configs()).isEmpty();
      assertThat(catalog.find(model)).isNull();
    } finally {
      db.execute("DROP TRIGGER reject_vacuum");
    }
  }

  private int audits() {
    return db.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE biz_domain='PLATE_VACUUM'", Integer.class);
  }
}
