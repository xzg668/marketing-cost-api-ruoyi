package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSharedModuleInfo;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSolderSaveRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Solder;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class TechnicalVacuumPowerTest {
  private static final String MODEL = "S11AH-62L-04";
  private final PlateVacuumCatalog catalog = mock(PlateVacuumCatalog.class);

  private QuoteBomReadContext context(String organization, String model) {
    return new QuoteBomReadContext(1L, 2L, "Q", "2026-12", "COMMERCIAL", "M1", "名称",
        "规格", model, "210", organization, null, null);
  }

  private List<TechnicalDataModuleRequirement> source(boolean missing) {
    return List.of(new TechnicalDataModuleRequirement("AUXILIARY", missing, "AUXILIARY_CHECK", "原始辅料",
        missing ? TechnicalDataAvailability.MISSING : TechnicalDataAvailability.AVAILABLE, "BOM", null));
  }

  @Test void needsOnlyTheMissingQuestionsAndChecksTheExactModelEvenWithSharedAuxiliary() {
    var context = context("PLATE", " " + MODEL + " ");
    var only = TechnicalVacuumPower.check(context, catalog, source(false), List.of(), () -> false).requirements().getFirst();
    assertThat(only.required()).isTrue();
    assertThat(only.reasonCode()).isEqualTo(TechnicalVacuumPower.ONLY);
    assertThat(only.reason()).contains(MODEL);
    var both = TechnicalVacuumPower.check(context, catalog, source(true), List.of(), () -> false).requirements().getFirst();
    assertThat(both.reasonCode()).isEqualTo(TechnicalVacuumPower.AUX_BOTH);
    var owner = new TechnicalDataSharedModuleInfo("AUXILIARY","SUBMITTED",3L,4L,5L,"abc","王工","已提交");
    var reused = TechnicalVacuumPower.check(context, catalog, source(true), List.of(owner), () -> false);
    assertThat(reused.requirements()).containsExactly(only);
    assertThat(reused.shared()).isEmpty();
    assertThat(TechnicalDataSharedModuleQuery.applySharedSources(reused.requirements(), List.of(owner))).containsExactly(only);
    var retained = TechnicalVacuumPower.check(context, catalog, source(true), List.of(), () -> true);
    assertThat(retained.requirements().getFirst().reasonCode()).isEqualTo(TechnicalVacuumPower.AUX_RETAINED);
    assertThat(retained.requirements().getFirst().reason()).startsWith("沿用原提交辅料");
    verify(catalog, times(4)).find(MODEL);
  }

  @ParameterizedTest @ValueSource(booleans = {true, false})
  void eitherRecordedDecisionAvoidsAskingAgainWithoutSuppressingMissingAuxiliary(boolean required) {
    when(catalog.find(MODEL)).thenReturn(new PlateVacuumEntry(3L, MODEL, required, required ? 240 : null));
    var context = context("220", MODEL);
    for (boolean auxiliary : List.of(true, false)) {
      assertThat(TechnicalVacuumPower.check(context, catalog, source(auxiliary), List.of(), () -> false).requirements()).isEqualTo(source(auxiliary));
    }
  }

  @Test void noFallbackToProductCodeOrSpecificationOrNonPlateModel() {
    var other = TechnicalVacuumPower.check(context("COMMERCIAL", MODEL), catalog, source(false), List.of(), () -> false);
    assertThat(other.requirements()).isEqualTo(source(false));
    var plate = TechnicalVacuumPower.check(context("PLATE", " "), catalog, source(false), List.of(), () -> false);
    assertThat(plate.requirements().getFirst().availability()).isEqualTo(TechnicalDataAvailability.ERROR);
    assertThat(plate.requirements().getFirst().reason()).contains("型号");
    verifyNoInteractions(catalog);
  }

  @Test void oldAdminCheckAddsPowerToAuxiliaryAndLeavesSolderUntouched() {
    var weld = new TechnicalDataModuleRequirement("SOLDER", true, "U9_ORIGINAL_NOT_FOUND", "请填写焊料",
        TechnicalDataAvailability.MISSING, null, null);
    var review = TechnicalVacuumPower.check(context("220", MODEL), catalog,
        List.of(source(true).getFirst(), weld), List.of(), () -> false);
    assertThat(review.requirements().getFirst().moduleType()).isEqualTo("AUXILIARY");
    assertThat(review.requirements().getFirst().reason()).contains("辅料", MODEL, "真空炉用电");
    assertThat(review.requirements().getLast()).isSameAs(weld);
  }

  @Test void inputRequiresAnExplicitDecisionAndRejectsFractionalOrInvalidCounts() {
    var input = new TechnicalDataSolderSaveRequest();
    input.setEntryMode(TechnicalVacuumPower.ONLY);
    assertThatThrownBy(() -> TechnicalVacuumPower.input(TechnicalVacuumPower.ONLY, MODEL, input)).hasMessageContaining("请选择");
    input.setVacuumChoice("YES");
    for (String value : new String[]{null, "0", "-2", "12.5", "2147483648"}) {
      input.setVacuumQuantity(value == null ? null : new BigDecimal(value));
      assertThatThrownBy(() -> TechnicalVacuumPower.input(TechnicalVacuumPower.ONLY, MODEL, input)).hasMessageContaining("正整数");
    }
    input.setVacuumQuantity(new BigDecimal("240"));
    var saved = TechnicalVacuumPower.input(TechnicalVacuumPower.ONLY, MODEL, input);
    assertThat(TechnicalVacuumPower.unchanged(input, saved)).isTrue();
    input.setVacuumChoice("NO");
    assertThat(TechnicalVacuumPower.unchanged(input, saved)).isFalse();
    assertThatThrownBy(() -> TechnicalVacuumPower.input(TechnicalVacuumPower.ONLY, MODEL, input)).hasMessageContaining("不能填写");
    input.setVacuumQuantity(null);
    assertThat(TechnicalVacuumPower.input(TechnicalVacuumPower.ONLY, MODEL, input)).isEqualTo(new PlateVacuumEntry(null, MODEL, false, null));
    assertThatThrownBy(() -> TechnicalVacuumPower.input(TechnicalVacuumPower.BOTH, MODEL, input)).hasMessageContaining("焊料");
  }

  @Test void legacyFingerprintsKeepIdenticalContentAndNewDecisionsAreFrozen() {
    var codec = new TechnicalDataVersionContentCodec(new ObjectMapper());
    assertThat(codec.solderJson(new Solder(List.of(), "NONE", null))).isEqualTo("{\"entryMode\":\"NONE\",\"items\":[]}");
    var frozen = new Solder(List.of(), TechnicalVacuumPower.ONLY, null, new PlateVacuumEntry(null, MODEL, true, 240));
    var version = new QuoteTechDataVersion();
    version.setSolderItemsJson(codec.solderJson(frozen));
    assertThat(codec.solder(version)).isEqualTo(frozen);
  }
}
