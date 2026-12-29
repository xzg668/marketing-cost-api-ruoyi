package com.sanhua.marketingcost.service.technicaldata;

import static java.math.BigDecimal.ONE;
import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.Node;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent.ReferenceLine;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TechnicalBomCostingInputsTest {
  @ParameterizedTest
  @ValueSource(strings = {"REFERENCE", "UPLOAD"})
  void weightLookupUsesTheSelectedDirectRelationWhileSnapshotsKeepTheirOwnVersion(String mode) {
    var bom = new TechnicalBomContent(1, mode,
        new TechnicalBomContent.Scope(7L, "OA", "2026-12", "COMMERCIAL", "210", "COMMERCIAL", "TOP"),
        new TechnicalBomRows.Product("TOP", "成品", "M", null),
        List.of(node("1", "CAP", "F008"), node("1.1", "BLANK", "F003"), node("1.2", "NEW", null),
            node("2", "CAP", "F006"), node("2.1", "BLANK", "F009")), null, null, null,
        LocalDateTime.of(2026, 12, 24, 10, 0));
    var rows = TechnicalBomPreparationSource.rows(bom, 37L, "TEST", bom.checkedAt());
    assertThat(rows).allSatisfy(row -> assertThat(row.getBomVersion()).isEqualTo("TB-37"));
    var inputs = new TechnicalBomCostingInputs(null, null, null, null);
    for (long version : List.of(0L, 37L)) {
      assertThat(inputs.children(bom, version, rows.get(1).getPath()))
          .extracting(BomU9Source::getBomVersion).containsExactly("F003", "TB-" + version);
      assertThat(inputs.children(bom, version, rows.get(4).getPath()))
          .extracting(BomU9Source::getBomVersion).containsExactly("F009");
    }
  }

  private static Node node(String hierarchy, String code, String version) {
    var input = new TechnicalBomRows.Row(1, hierarchy, code, code, null, null, ONE, "只",
        "CAP".equals(code) ? "制造件" : "采购件", null, null, null);
    var source = version == null ? null : new ReferenceLine(null, null, hierarchy, version, ONE, ONE, ONE);
    return new Node(input, code, null, null, null, "只", ONE, ONE, source);
  }
}
