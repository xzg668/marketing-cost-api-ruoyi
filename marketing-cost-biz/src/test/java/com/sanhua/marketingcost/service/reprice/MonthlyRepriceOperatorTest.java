package com.sanhua.marketingcost.service.reprice;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.config.MonthlyRepriceProperties;
import com.sanhua.marketingcost.entity.MonthlyRepriceBatch;
import com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper;
import com.sanhua.marketingcost.mapper.MonthlyRepriceWorkflowMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.PlatformTransactionManager;

class MonthlyRepriceOperatorTest {
  @AfterEach void clear() { SecurityContextHolder.clearContext(); }

  @ParameterizedTest @ValueSource(strings={"ROLE_ADMIN","ROLE_admin","ROLE_BU_DIRECTOR","ROLE_bu_director"})
  void operatorQualificationAndPageViewUseTheSameRoleAndBusinessUnit(String role) {
    auth(role, "COMMERCIAL");
    assertThat(MonthlyRepriceContractService.requireOperator("COMMERCIAL")).isEqualTo("operator");
    assertThat(MonthlyRepriceContractService.canOperate("HOUSEHOLD")).isFalse();
    assertThatThrownBy(() -> MonthlyRepriceContractService.requireOperator("HOUSEHOLD"))
        .isInstanceOf(AccessDeniedException.class);
    var workflow=mock(MonthlyRepriceWorkflowMapper.class);
    var control=mock(MonthlyQuotationControl.class);
    var batch=new MonthlyRepriceBatch();
    batch.setId(1L);batch.setRepriceNo("saved-batch");batch.setCheckResultJson("{\"problems\":[]}");
    when(workflow.active("COMMERCIAL")).thenReturn(batch);
    when(workflow.problems("saved-batch")).thenReturn(List.of());
    var service=new MonthlyRepriceWorkflowService(control,mock(MonthlyRepriceContractService.class),
        mock(MonthlyRepriceContractMapper.class),workflow,mock(MonthlyRepricePublicationService.class),
        new MonthlyRepriceProperties(),mock(PlatformTransactionManager.class),
        mock(com.sanhua.marketingcost.mapper.MonthlyRepriceUncalculatedMapper.class),
        mock(com.sanhua.marketingcost.mapper.MonthlyPriceImportMapper.class));
    var view=service.current();
    assertThat(view.canOperate()).isTrue();
    assertThat(view.batch().getCheckResultJson()).isEqualTo("{\"problems\":[]}");
    verify(workflow).problems("saved-batch");
  }

  @Test void publishedBaseIsRequiredBeforeStartingOrRetryingEvenFromAnOldPage() {
    auth("ROLE_ADMIN", "COMMERCIAL");
    var imports = mock(com.sanhua.marketingcost.mapper.MonthlyPriceImportMapper.class, CALLS_REAL_METHODS);
    var control = mock(MonthlyQuotationControl.class);
    when(control.serialized(eq("COMMERCIAL"), any())).thenAnswer(call ->
        ((java.util.function.Supplier<?>) call.getArgument(1)).get());
    var batches = mock(MonthlyRepriceContractMapper.class);
    var contracts = mock(MonthlyRepriceContractService.class);
    var workflow = mock(MonthlyRepriceWorkflowMapper.class);
    var service = new MonthlyRepriceWorkflowService(control, contracts, batches, workflow,
        mock(MonthlyRepricePublicationService.class), new MonthlyRepriceProperties(),
        mock(PlatformTransactionManager.class), mock(com.sanhua.marketingcost.mapper.MonthlyRepriceUncalculatedMapper.class), imports);
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var old = new MonthlyRepriceBatch();
    old.setBusinessUnitType("COMMERCIAL");
    old.setPricingMonth("2020-01");
    when(batches.lock("old")).thenReturn(old);
    var selection = new com.sanhua.marketingcost.dto.MonthlyRepriceUncalculated.RetrySelection(List.of(1L), List.of());
    assertThat(service.current().financeBase().isReady()).isFalse();
    assertThatThrownBy(service::start).hasMessageContaining(month);
    assertThatThrownBy(() -> service.retry("old", selection)).hasMessageContaining("2020-01");
    verifyNoInteractions(contracts);
    when(imports.publishedBaseOrgs("COMMERCIAL", month)).thenReturn(List.of("210", "220"));
    assertThat(service.current().financeBase().isReady()).isTrue();
    service.start();
    verify(contracts).enqueue("COMMERCIAL", java.time.YearMonth.parse(month));
    assertThatThrownBy(() -> service.retry("old", selection)).hasMessageContaining("2020-01");
  }

  @ParameterizedTest @ValueSource(strings={"*:*:*","price:monthly-reprice:operate","ROLE_BU_STAFF"})
  void genericPermissionsAndOrdinaryStaffDoNotGrantOperationAuthority(String role) {
    auth(role,"COMMERCIAL");
    assertThat(MonthlyRepriceContractService.canOperate("COMMERCIAL")).isFalse();
    assertThatThrownBy(() -> MonthlyRepriceContractService.requireOperator("COMMERCIAL"))
        .isInstanceOf(AccessDeniedException.class);
  }

  @Test void missingOrUnauthenticatedOperatorIsRejected() {
    assertThat(MonthlyRepriceContractService.canOperate("COMMERCIAL")).isFalse();
    var token=auth("ROLE_ADMIN","COMMERCIAL");token.setAuthenticated(false);
    assertThat(MonthlyRepriceContractService.canOperate("COMMERCIAL")).isFalse();
    assertThatThrownBy(() -> MonthlyRepriceContractService.requireOperator("COMMERCIAL"))
        .isInstanceOf(AccessDeniedException.class);
  }

  private static UsernamePasswordAuthenticationToken auth(String role,String unit) {
    var token=new UsernamePasswordAuthenticationToken("operator",null,List.of(new SimpleGrantedAuthority(role)));
    token.setDetails(Map.of("businessUnitType",unit));
    SecurityContextHolder.getContext().setAuthentication(token);return token;
  }
}
