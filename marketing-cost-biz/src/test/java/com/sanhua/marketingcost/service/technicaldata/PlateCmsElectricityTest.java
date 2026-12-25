package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class PlateCmsElectricityTest {
  private final AuxCostItemMapper costs = mock(AuxCostItemMapper.class);
  private final TechnicalDataProductMaterialCheck materials =
      new TechnicalDataProductMaterialCheck(null, null, costs, null, null);
  private final PlateVacuumCatalog catalog = mock(PlateVacuumCatalog.class);
  private final LocalDateTime now = LocalDateTime.of(2026, 12, 1, 10, 0);

  @ParameterizedTest
  @ValueSource(strings = {"1.461302", "0"})
  void effectivePowerIncludingZeroNeedsNeitherModelNorSupplement(String amount) {
    supply("A", item("0208", "油类", "0.35"), item("0216", "电费类", amount));
    assertThat(check("PLATE", "S6CH-34H-05", null).required()).isFalse();
    assertThat(check("220", "", null).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
  }

  @Test void onlyTheSelectedAuxiliarySourceCanCoverPower() {
    var ref = new TechnicalBomContent.Reference("B", "参考品", "型号B", "", "PLATE", "220",
        "生产", List.of(), now.toLocalDate(), "f");
    var bom = new TechnicalBomContent(1, "REFERENCE", null, null, List.of(), ref, null, null, now);
    supply("B", item("0216", "电费类", "4"));
    assertThat(check("220", "M", bom).required()).isFalse();
    supply("A", item("0208", "油类", "0"));
    assertThat(check("220", "M", bom).reasonCode()).isEqualTo(TechnicalVacuumPower.ONLY);
  }

  @Test void departmentElectricityAndNamesDoNotReplaceTheAuxiliaryCode() {
    supply("A", item("0402", "电费", "2"), item("0217", "水费类", "1"), item("0208", "电费类", "1"));
    assertThat(check("PLATE", "M", null).reasonCode()).isEqualTo(TechnicalVacuumPower.ONLY);
    assertThat(check("COMMERCIAL", "M", null).required()).isFalse();
  }

  @Test void invalidCmsAmountRemainsAnError() {
    supply("A", item("0216", "电费类", "-1"));
    assertThat(check("PLATE", "M", null).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  private TechnicalDataModuleRequirement check(String org, String model, TechnicalBomContent bom) {
    var context = new QuoteBomReadContext(1L, 2L, "OA", "2026-12", "COMMERCIAL", "A", "换热器",
        "", model, "220", org, now.toLocalDate(), now);
    var fact = materials.auxiliary(context, bom);
    var original = new TechnicalDataModuleRequirementEvaluator().evaluate(List.of(fact));
    return TechnicalVacuumPower.check(context, catalog, original, List.of(), () -> false).requirements()
        .stream().filter(row -> "AUXILIARY".equals(row.moduleType())).findFirst().orElseThrow();
  }

  private void supply(String code, AuxCostItemDto... rows) {
    when(costs.selectEffectiveAuxCostItems(2026, List.of(code), "COMMERCIAL", "2026-12")).thenReturn(List.of(rows));
  }

  private static AuxCostItemDto item(String code, String name, String price) {
    var row = new AuxCostItemDto();
    row.setAuxSubjectCode(code);
    row.setAuxSubjectName(name);
    row.setUnitPrice(new BigDecimal(price));
    row.setSource("CMS_EFFECTIVE");
    return row;
  }
}
