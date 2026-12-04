package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.controller.FinanceReportController;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.prepost.PreAuthorize;

class FinanceReportControllerTest {
  @Test void usesTheAuthenticatedScopeAndSelectedMaterialCategory() throws Exception {
    var scopes=mock(MonthlyCostComparisonService.class);var reader=mock(FinanceReportReader.class);
    var scope=new Scope("COMMERCIAL","2026-11","2026-12",null,null,"201850113",false,0,20);
    when(scopes.financeScope(any())).thenReturn(scope);
    var controller=new FinanceReportController(scopes,reader);
    controller.page("2026-11","2026-12",FinanceReportRows.Category.OUTSOURCE,null,null,"201850113",1,20);
    verify(reader).page(scope,FinanceReportRows.Category.OUTSOURCE);
    var method=java.util.Arrays.stream(FinanceReportController.class.getMethods()).filter(m->m.getName().equals("page")).findFirst().orElseThrow();
    assertThat(method.getAnnotation(PreAuthorize.class)).isNotNull();
  }
}
