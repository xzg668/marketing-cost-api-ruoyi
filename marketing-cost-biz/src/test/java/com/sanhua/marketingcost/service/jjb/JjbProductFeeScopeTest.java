package com.sanhua.marketingcost.service.jjb;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.mapper.QuoteCostingWorkspaceMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.technicaldata.JjbProductFeeScope;
import com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class JjbProductFeeScopeTest {
  private final JjbVersionAccess access = mock(JjbVersionAccess.class);
  private final QuoteCostingWorkspaceMapper workspaces = mock(QuoteCostingWorkspaceMapper.class);
  private final OaFormItemMapper items = mock(OaFormItemMapper.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final QuotePricingPeriod period = mock(QuotePricingPeriod.class);
  private final MonthlyQuotationControl quotation = mock(MonthlyQuotationControl.class);
  private final OaWorkflowAccessPolicy workflow = mock(OaWorkflowAccessPolicy.class);
  private final JjbProductFeeScope scope = new JjbProductFeeScope(access, workspaces, items, jdbc, period, quotation, workflow);
  private final QuoteCostRunVersion version = new QuoteCostRunVersion();
  private final QuoteCostingWorkspace workspace = new QuoteCostingWorkspace();

  @BeforeEach void setup() {
    var form = new OaForm();
    form.setId(501L);
    var item = new OaFormItem();
    item.setId(492L);
    when(items.selectForCostCompletion(492L, 501L, "COMMERCIAL")).thenReturn(item);
    version.setId(830L);
    version.setStatus("SUCCESS");
    version.setPricingMonth("2026-12");
    workspace.setCurrentCostVersionId(830L);
    when(access.read("OA-004", 492L, 830L)).thenReturn(new JjbVersionAccess.Owned(version, form, item, "COMMERCIAL"));
    when(period.currentMonth("COMMERCIAL")).thenReturn("2026-12");
    when(workspaces.selectByItemAndMonth(492L, "2026-12")).thenReturn(workspace);
  }

  @Test void currentOrdinarySheetCanEnterWithoutChangingAnything() {
    assertNull(read(false).reason());
    verifyNoInteractions(items);
    verify(workflow).requireCosting(501L);
  }

  @Test void writeRechecksAndLocksTheCurrentVersion() {
    workspace.setCurrentCostVersionId(831L);
    assertNotNull(read(true).reason());
    verify(items).selectForCostCompletion(492L, 501L, "COMMERCIAL");
  }

  @Test void currentMonthlyResultCanStartEvenBeforeTheFirstOrdinaryQuote() {
    version.setRepriceNo("MR-12");
    when(workspaces.selectByItemAndMonth(492L, "2026-12")).thenReturn(null);
    when(jdbc.queryForObject(anyString(), eq(Long.class), eq(492L), eq("OA-004"), eq("COMMERCIAL"),
        eq("2026-12"))).thenReturn(830L);
    assertNull(read(false).reason());
  }

  @Test void latestMonthlyResultCannotReplaceAnExistingCurrentOrdinaryResult() {
    workspace.setCurrentCostVersionId(821L);
    version.setRepriceNo("MR-12");
    when(jdbc.queryForObject(anyString(), eq(Long.class), eq(492L), eq("OA-004"), eq("COMMERCIAL"),
        eq("2026-12"))).thenReturn(830L);
    assertNotNull(read(false).reason());
    verifyNoInteractions(jdbc);
  }

  @Test void successWithoutCurrentPointerNeedsAnActualMonthlyReprice() {
    workspace.setCurrentCostVersionId(null);
    when(jdbc.queryForObject(anyString(), eq(Long.class), eq(492L), eq("OA-004"), eq("COMMERCIAL"),
        eq("2026-12"))).thenReturn(830L);
    assertNotNull(read(false).reason());
    verifyNoInteractions(jdbc);
  }

  @Test void closedMonthIsReadOnly() {
    when(period.currentMonth("COMMERCIAL")).thenReturn("2027-01");
    assertNotNull(read(false).reason());
    verifyNoInteractions(workspaces);
  }

  @Test void costingLockAndClosedOaAreRespected() {
    when(quotation.blocked("COMMERCIAL")).thenReturn(true);
    assertNotNull(read(false).reason());
    when(quotation.blocked("COMMERCIAL")).thenReturn(false);
    doThrow(new IllegalArgumentException("本单成本已提交")).when(workflow).requireCosting(501L);
    assertEquals("本单成本已提交", read(false).reason());
  }

  private JjbProductFeeScope.Result read(boolean lock) {
    return scope.read("OA-004", 492L, "2026-12", 830L, lock);
  }
}
