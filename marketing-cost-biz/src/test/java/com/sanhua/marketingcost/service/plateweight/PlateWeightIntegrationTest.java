package com.sanhua.marketingcost.service.plateweight;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.plateweight.PlateWeightStore.Operator;
import com.sanhua.marketingcost.service.plateweight.PlateWeightWorkbook.Line;
import com.sanhua.marketingcost.service.plateweight.PlateWeightWorkbook.Upload;
import java.util.List;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.jdbc.Sql;

@Tag("integration")
@Sql({"/db/V432__plate_make_weight.sql", "/db/V434__plate_make_weight_fields.sql"})
class PlateWeightIntegrationTest extends BomMapperTestBase {
  @Autowired PlateWeightService service;
  @Autowired PlateWeightStore store;
  @Autowired PlateWeightHistory history;
  @Autowired JdbcTemplate db;
  private final Operator staff = new Operator(123, "报价员");
  private final Operator director = new Operator(456, "总监");

  @BeforeEach void clean() {
    db.update("DELETE FROM lp_business_change_log WHERE biz_domain='PLATE_MAKE_WEIGHT'");
    db.update("DELETE FROM lp_plate_make_weight");
  }

  @Test void materialNumberWinsAndAddingItToAnUncodedRowKeepsIdentityAndHistory() {
    var original = upload(line(6, "A", null, "100"), line(7, "B", "002", "120"));
    var preview = service.preview(original);
    assertThat(preview.inserted()).isEqualTo(2);
    assertThat(store.list("", 1, 20).total()).isZero();
    var imported = service.confirm(original, preview.fingerprint(), staff);
    assertThat(store.list("", 1, 20).records()).extracting(row -> row.weight().input().partModel())
        .containsExactly("A", "B");
    var first = store.list("A", 1, 20).records().getFirst();
    var second = store.list("002", 1, 20).records().getFirst();
    var addNumber = upload(line(6, "A", "001", "101"));
    assertThat(confirm(addNumber).updated()).isOne();
    var changed = upload(line(6, "A-2", "001", "102"));
    assertThat(confirm(changed).updated()).isOne();
    assertThat(confirm(changed).unchanged()).isOne();
    assertThat(store.list("", 1, 20).total()).isEqualTo(2);
    assertThat(store.list("002", 1, 20).records()).containsExactly(second);
    var updated = store.list("001", 1, 20).records().getFirst();
    assertThat(updated.id()).isEqualTo(first.id());
    assertThat(updated.revision()).isEqualTo(3);
    var changes = history.list(first.id());
    assertThat(changes).hasSize(3);
    assertThat(changes.getLast().batch()).isEqualTo(imported.batch());
    assertThat(changes.getLast().before()).isNull();
    assertThat(changes.getFirst().before().input().partModel()).isEqualTo("A");
    assertThat(changes.getFirst().after()).isEqualTo(updated.weight());
  }

  @Test void newFieldsAreSearchableButCannotSplitOrMergeRecords() {
    confirm(upload(line(5, "S-001", null, "100", "落料", "000086"),
        line(6, "S-002", "RM-1008", "120", "冲压", "000086")));
    var first = store.list("s-001", 1, 20).records().getFirst();
    var second = store.list("rm-1008", 1, 20).records().getFirst();
    assertThat(store.list(" 00008 ", 1, 1).total()).isEqualTo(2);
    assertThat(store.list("冲压", 1, 20).records()).containsExactly(second);
    assertThat(store.list("S-00", 1, 20).total()).isEqualTo(2);
    assertThat(store.list("086", 2, 1).records()).containsExactly(second);
    var update = upload(line(5, "S-001", null, "100", "冲压", "P-0009"),
        line(6, "S-002", "RM-1008", "120", "激光", "P-0009"));
    assertThat(confirm(update).updated()).isEqualTo(2);
    assertThat(confirm(update).unchanged()).isEqualTo(2);
    assertThat(store.list("p-0009", 1, 20).records()).extracting(PlateWeightStore.Entry::id)
        .containsExactly(first.id(), second.id());
    assertThat(store.list("000086", 1, 20).total()).isZero();
    assertThat(store.list("", 1, 20).total()).isEqualTo(2);
    var changes = history.list(first.id());
    assertThat(changes).hasSize(2);
    assertThat(changes.getFirst().before().input().partNo()).isEqualTo("000086");
    assertThat(changes.getFirst().after().input().processType()).isEqualTo("冲压");
    assertThat(changes.getFirst().after().grossWeight()).isEqualTo(first.weight().grossWeight());
    var edit = line(5, "S-001", null, "100", "折弯", "000090").weight();
    service.edit(first.id(), 2, edit.input(), director);
    assertThat(store.list("000090", 1, 20).records().getFirst().id()).isEqualTo(first.id());
    assertThat(history.list(first.id()).getFirst().after()).isEqualTo(edit);
  }

  @Test void editKeepsFullPrecisionAndPreventsStaleEditsAndStaleImports() {
    var file = upload(line(6, "A", null, "100"));
    confirm(file);
    var original = store.list("", 1, 20).records().getFirst();
    var preview = service.preview(file);
    var edit = line(6, "A", null, "100.000000001").weight();
    service.edit(original.id(), 1, edit.input(), director);
    service.edit(original.id(), 2, edit.input(), staff);
    var current = store.list("", 1, 20).records().getFirst();
    assertThat(current.revision()).isEqualTo(2);
    assertThat(current.weight()).isEqualTo(edit);
    assertThat(current.updatedByName()).isEqualTo(director.name());
    assertThatThrownBy(() -> service.edit(current.id(), 1, original.weight().input(), staff))
        .isInstanceOf(OptimisticLockingFailureException.class);
    assertThatThrownBy(() -> service.confirm(file, preview.fingerprint(), staff))
        .isInstanceOf(OptimisticLockingFailureException.class);
    var historyRows = history.list(current.id());
    assertThat(historyRows).hasSize(2);
    assertThat(historyRows.getFirst().before()).isEqualTo(original.weight());
    assertThat(historyRows.getFirst().after()).isEqualTo(edit);
    assertThat(historyRows.getFirst().source()).isEqualTo("MANUAL");
    assertThat(historyRows.getFirst().name()).isEqualTo(director.name());
  }

  @Test void duplicateTargetsOrManualKeyCollisionNeverOverwriteAnotherRow() {
    confirm(upload(line(6, "A", null, "100"), line(7, "B", "002", "101")));
    var collision = upload(line(6, "A", "001", "150"), line(7, "A", "003", "155"));
    assertThat(service.preview(collision).errors()).hasSize(1);
    assertThatThrownBy(() -> service.confirm(collision, "", staff)).isInstanceOf(IllegalArgumentException.class);
    var current = store.list("A", 1, 20).records().getFirst();
    assertThatThrownBy(() -> service.edit(current.id(), 1, line(6, "A", "002", "111").weight().input(), director))
        .isInstanceOf(OptimisticLockingFailureException.class);
    assertThat(store.list("A", 1, 20).records()).containsExactly(current);
    assertThat(history.list(current.id())).hasSize(1);
  }

  @Test void logFailureRollsBackEntireImport() {
    db.execute("""
        CREATE TRIGGER plate_weight_test_fail BEFORE INSERT ON lp_business_change_log FOR EACH ROW
        BEGIN IF NEW.biz_domain='PLATE_MAKE_WEIGHT' AND NEW.change_reason LIKE '%第 7 行'
          THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='failed_log'; END IF; END
        """);
    try {
      assertThatThrownBy(() -> confirm(upload(line(6, "A", null, "100"), line(7, "B", "002", "110"))))
          .isInstanceOf(DataAccessException.class).hasMessageContaining("failed_log");
      assertThat(store.list("", 1, 20).total()).isZero();
      assertThat(db.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE biz_domain='PLATE_MAKE_WEIGHT'",
          Long.class)).isZero();
    } finally {
      db.execute("DROP TRIGGER plate_weight_test_fail");
    }
  }

  private PlateWeightService.Imported confirm(Upload file) {
    return service.confirm(file, service.preview(file).fingerprint(), staff);
  }

  private static Upload upload(Line... rows) {
    return new Upload("清单.xlsx", List.of(rows), List.of());
  }

  private static Line line(int row, String model, String code, String volume) {
    return line(row, model, code, volume, null, null);
  }

  private static Line line(int row, String model, String code, String volume, String processType, String partNo) {
    return new Line(row, PlateMakeWeight.calculate(new PlateMakeWeight.Input(null, "示例", processType, partNo, "端板", model,
        code, "板材", "640", null, "206", "2", null, null, "7.93", volume, null)));
  }
}
