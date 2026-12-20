package com.sanhua.marketingcost.service.pricing.monthly;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.QuoteTechDataVersion;
import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import com.sanhua.marketingcost.mapper.QuoteTechPackageItemMapper;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.*;
import com.sanhua.marketingcost.service.technicaldata.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.*;

class ApprovedPackagePricesTest {
  private final TechnicalDataSharedModuleRepository owners = mock(TechnicalDataSharedModuleRepository.class);
  private final TechnicalDataCostingSources approvals = mock(TechnicalDataCostingSources.class);
  private final QuoteTechPackageItemMapper lines = mock(QuoteTechPackageItemMapper.class);
  private final TechnicalDataVersionContentCodec content = mock(TechnicalDataVersionContentCodec.class);
  private final ApprovedPackagePrices prices = new ApprovedPackagePrices(owners, approvals, lines, content,
      new MonthlyPriceDocumentCodec(new ObjectMapper().findAndRegisterModules()));
  private final TechnicalDataSharedModuleRepository.Owner owner = new TechnicalDataSharedModuleRepository.Owner(
      8, 138, 138, 322, "P", "PACKAGE", "SUBMITTED", "SUBMITTED", 20L, "T", 42L, "SUBMITTED",
      "COMMERCIAL", "220", "2026-12");
  private final Item box = item("S", "只", Purpose.PACKAGE);
  private final Context own = context(322), peer = context(7322);
  private final QuoteTechPackageItem line = new QuoteTechPackageItem();

  private static Context context(long id) {
    return new Context("COMMERCIAL", "OA" + id, id, "P", YearMonth.of(2026, 12),
        LocalDateTime.of(2026, 12, 15, 8, 0), "finance", "220");
  }

  private static Item item(String spec, String unit, Purpose purpose) {
    return new Item("BOX", "220", unit, spec, null, null, NonCuConditions.empty(), new BigDecimal("0.1"), purpose);
  }

  @BeforeEach void setup() {
    var version = new QuoteTechDataVersion();
    version.setId(45L);
    version.setContentFingerprint("f".repeat(64));
    line.setId(563L);
    line.setComponentMaterialNo("BOX");
    line.setComponentSpec("S");
    line.setOriginalUnit("只");
    when(owners.packagePrices("COMMERCIAL", "220", "2026-12", List.of("BOX"))).thenReturn(List.of(owner));
    when(approvals.approvedPackagePrice(eq(owner), anyLong())).thenReturn(
        new TechnicalDataCostingSources.Source("PACKAGE", null, null, version, 42L));
    when(content.packaging(version)).thenReturn(new Packaging(null, null, null, null, null, null, "UPLOAD",
        null, BigDecimal.TEN, "ORIGINAL"));
    when(lines.selectByVersionId(45L)).thenReturn(List.of(line));
    when(content.packageEvidence(line)).thenReturn(new PackageItemEvidence("MANUAL", "S", null, null,
        null, null, null, null, null, null, new BigDecimal("12")));
  }

  @Test void originalQuoteUsesConfirmedPriceWithoutReplacingPublicPrice() {
    var selected = prices.select(own, List.of(box), Map.of()).get(box);
    verify(approvals).approvedPackagePrice(owner, 322L);
    assertThat(selected.fixedPrice()).isEqualByComparingTo("12");
    var family = prices.request(own, box, selected).family();
    var ordinary = new MonthlyPriceFamilyKey(own.month(), "COMMERCIAL", "BOX", "S", "只", "CNY", TaxBasis.EXCLUDED, null);
    assertThat(ordinary.confirmedPackageItemId()).isNull();
    assertThat(family.confirmedPackageItemId()).isEqualTo(563L);
    assertThat(family.canonical()).isNotEqualTo(ordinary.canonical());
    assertThat(prices.candidate(selected).selection().fact().evidence().json()).contains("TECH_PACKAGE", "563");
    assertThat(prices.select(peer, List.of(box), Map.of())).isEmpty();
  }

  @Test void peerOnlyFallsBackOnGenuineAbsence() {
    for (var reason : Failure.values()) {
      var result = prices.select(peer, List.of(box), Map.of(box, new Problem(reason, "pending")));
      assertThat(result.containsKey(box)).as(reason.name()).isEqualTo(reason == Failure.MISSING);
    }
    verify(approvals).approvedPackagePrice(owner, 7322L);
  }

  @Test void cannotUseAnotherPurposeSpecificationOrUnit() {
    var other = List.of(item("S", "只", Purpose.MATERIAL), item("S", "只", Purpose.SCRAP),
        item("S", "只", Purpose.OUTSOURCE_PROCESS_FEE), item("M", "只", Purpose.PACKAGE),
        item("S", "箱", Purpose.PACKAGE));
    assertThat(prices.select(own, other, Map.of())).isEmpty();
  }

  @Test void pendingApprovalIsNotAPriceEvenWhenAllSourcesAreMissing() {
    for (var status : List.of("TECH_DATA_FINANCE_CONFIRMATION_REQUIRED", "TECH_DATA_APPROVAL_REQUIRED",
        "TECH_DATA_TASK_NOT_SUBMITTED")) {
      doThrow(new EffectiveTechnicalDataException(status, 322L, "2026-12", List.of("PACKAGE"), "pending"))
          .when(approvals).approvedPackagePrice(eq(owner), anyLong());
      for (var context : List.of(own, peer))
        assertThat(prices.select(context, List.of(box), Map.of(box, new Problem(Failure.MISSING, "missing")))).isEmpty();
    }
    verifyNoInteractions(lines);
  }

  @Test void originalQuoteMustNotSilentlyIgnoreCorruptedEvidence() {
    doThrow(new EffectiveTechnicalDataException("TECH_DATA_CONTENT_FINGERPRINT_MISMATCH", 322L,
        "2026-12", List.of("PACKAGE"), "changed")).when(approvals).approvedPackagePrice(eq(owner), anyLong());
    assertThatThrownBy(() -> prices.select(own, List.of(box), Map.of())).isInstanceOf(EffectiveTechnicalDataException.class);
    assertThat(prices.select(peer, List.of(box), Map.of(box, new Problem(Failure.MISSING, "missing")))).isEmpty();
  }
}
