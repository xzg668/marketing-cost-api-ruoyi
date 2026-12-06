package com.sanhua.marketingcost.service.technicaldata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import java.util.List;
import org.junit.jupiter.api.Test;

class RequestedProductFeesTest {
  private final TechnicalDataSharedModuleRepository repo = mock(TechnicalDataSharedModuleRepository.class);
  private final TechnicalDataSharedModules shared = new TechnicalDataSharedModules(repo);

  @Test void optionalFeesBelongToOneQuoteLineAndMonthAndDoNotClaimTheSharedProfile() {
    var owner = new TechnicalDataSharedModuleRepository.Owner(31, 41, 51, 492, "1003900000371",
        "PROFILE", "UNASSIGNED", "PENDING", null, null, null, null, "COMMERCIAL", "210", "2026-12");
    when(repo.module(41, "PROFILE")).thenReturn(owner);
    when(repo.requestedFees(492, "2026-12")).thenReturn(owner);
    shared.requireOwnership(41, "PROFILE");
    assertEquals(owner, shared.requestedFees(492, "2026-12"));
    assertNull(shared.requestedFees(493, "2026-12"));
    assertNull(shared.requestedFees(492, "2026-11"));
    verify(repo, never()).lockOrInsert(anyString(), anyString(), anyLong());
  }

  @Test void aPriorEmptySharedClaimCanMoveToTheNextGenuineProfile() {
    var normal = new TechnicalDataSharedModuleRepository.Owner(32, 42, 52, 493, "1003900000371",
        "PROFILE", "UNASSIGNED", "PENDING", null, null, null, null, "COMMERCIAL", "210", "2026-12");
    when(repo.module(42, "PROFILE")).thenReturn(normal);
    when(repo.lockOrInsert("MATERIAL:1003900000371", "PROFILE", 32)).thenReturn(31L);
    when(repo.isRequestedFeeClaim(31)).thenReturn(true);
    shared.requireOwnership(42, "PROFILE");
    verify(repo).transfer("MATERIAL:1003900000371", "PROFILE", 31, 32);
  }

  @Test void optionalFeeRequirementSurvivesSharedSourcesWithoutReadingOtherOwners() {
    var query = new TechnicalDataSharedModuleQuery(shared, null, null, null, null, null, null, null, null);
    var fact = new TechnicalDataSourceFact(TechnicalDataModuleType.PROFILE, TechnicalDataAvailability.MISSING,
        "JJB_PRODUCT_FEES_REQUESTED", "本次报价需补录新品费用", "JJB_PRODUCT_FEES:492:2026-12",
        java.time.LocalDateTime.of(2026, 12, 5, 12, 0));
    assertTrue(query.describe(null, "2026-12", List.of(fact)).isEmpty());
    assertTrue(query.current(492L, "2026-12", List.of(new TechnicalDataModuleRequirement("PROFILE", true,
        fact.reasonCode(), fact.reason(), fact.availability(), fact.sourceReference(), null))).isEmpty());
    verifyNoInteractions(repo);
  }
}
