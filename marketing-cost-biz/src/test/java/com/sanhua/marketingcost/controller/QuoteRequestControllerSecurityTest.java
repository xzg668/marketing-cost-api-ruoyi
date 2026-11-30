package com.sanhua.marketingcost.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.sanhua.marketingcost.dto.ingest.QuoteRequestListItemResponse;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingResult;
import com.sanhua.marketingcost.dto.quotecosting.QuoteProductCostRunRequest;
import com.sanhua.marketingcost.security.PermissionService;
import com.sanhua.marketingcost.service.BusinessUnitRepriceLockGuard;
import com.sanhua.marketingcost.service.ProductCostingPipeline;
import com.sanhua.marketingcost.service.QuoteCostRunWorkbenchService;
import com.sanhua.marketingcost.service.QuoteCostingWorkbenchService;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.QuotePriceTypeRecognitionService;
import com.sanhua.marketingcost.service.ingest.QuoteRequestQueryService;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.service.costing.QuoteCostingPreparationService;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

class QuoteRequestControllerSecurityTest {
  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void quoteRequestListDeniesWithoutPermission() {
    try (AnnotationConfigApplicationContext context =
        new AnnotationConfigApplicationContext(TestSecurityConfig.class)) {
      QuoteRequestController controller = context.getBean(QuoteRequestController.class);
      SecurityContextHolder.getContext()
          .setAuthentication(
              new UsernamePasswordAuthenticationToken(
                  "staff", null, List.of(new SimpleGrantedAuthority("other:permission"))));

      assertThatThrownBy(() -> controller.page(1, 20, null, null, null, null, null, null, null))
          .isInstanceOf(AccessDeniedException.class);
    }
  }

  @Test
  void quoteRequestListAllowsWithPermission() {
    try (AnnotationConfigApplicationContext context =
        new AnnotationConfigApplicationContext(TestSecurityConfig.class)) {
      QuoteRequestQueryService service = context.getBean(QuoteRequestQueryService.class);
      when(service.pageRequests(1, 20, null, null, null, null, null, null, null))
          .thenReturn(new PageResult<>(List.of(new QuoteRequestListItemResponse()), 1L));
      QuoteRequestController controller = context.getBean(QuoteRequestController.class);
      SecurityContextHolder.getContext()
          .setAuthentication(
              new UsernamePasswordAuthenticationToken(
                  "finance",
                  null,
                  List.of(new SimpleGrantedAuthority("ingest:quote:list"))));

      assertThat(controller.page(1, 20, null, null, null, null, null, null, null).getData().getTotal()).isEqualTo(1);
    }
  }

  @Test
  void submitProductCostRunDeniesInactiveAccount() {
    try (AnnotationConfigApplicationContext context =
        new AnnotationConfigApplicationContext(TestSecurityConfig.class)) {
      QuoteRequestController controller = context.getBean(QuoteRequestController.class);
      when(context.getBean(OaWorkflowAccessPolicy.class).hasActiveAccount()).thenReturn(false);
      SecurityContextHolder.getContext()
          .setAuthentication(
              new UsernamePasswordAuthenticationToken(
                  "staff", null, List.of(new SimpleGrantedAuthority("other:permission"))));

      assertThatThrownBy(
              () -> controller.submitProductCostRun("OA-1", 1L, new QuoteProductCostRunRequest()))
          .isInstanceOf(AccessDeniedException.class);
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"bu_staff", "bu_director", "admin"})
  void activeAccountsCanUseWholeAndProductCostingWithoutRolePermission(String role) {
    try (var context = new AnnotationConfigApplicationContext(TestSecurityConfig.class)) {
      var authentication = new UsernamePasswordAuthenticationToken("account", null,
          List.of(new SimpleGrantedAuthority("ROLE_" + role)));
      SecurityContextHolder.getContext().setAuthentication(authentication);
      var controller = context.getBean(QuoteRequestController.class);
      assertThat(controller.submitBatchCostRun("OA-1", null).isSuccess()).isTrue();
      assertThat(controller.submitProductCostRun("OA-1", 1L, null).isSuccess()).isTrue();
      var preparation = context.getBean(QuoteCostingPreparationController.class);
      var body = new QuoteCostingPreparationService.Request(null, "2026-10", false);
      assertThat(preparation.state("OA-1", null).isSuccess()).isTrue();
      assertThat(preparation.prepareAndCost("OA-1", body, authentication).isSuccess()).isTrue();
      assertThat(preparation.prepareAndCost("OA-1", new QuoteCostingPreparationService.Request(1L, "2026-10", false), authentication).isSuccess()).isTrue();
    }
  }

  @Test
  void productPreparationReturnsKnownInputErrorToUser() {
    var service = mock(QuoteCostingPreparationService.class);
    var request = new QuoteCostingPreparationService.Request(686L, "2026-11", false);
    var reason = "OA需求缺少有效的海外销售标识，请填写是或否";
    var authentication = new UsernamePasswordAuthenticationToken("account", null);
    when(service.prepareAndCost("OA-1", request, "account"))
        .thenThrow(new com.sanhua.marketingcost.service.ingest.QuoteIngestException(reason));
    var response = new QuoteCostingPreparationController(service).prepareAndCost("OA-1", request, authentication);
    assertThat(response.getCode()).isEqualTo(400);
    assertThat(response.getMsg()).isEqualTo(reason);
  }

  @Test
  void submitProductCostRunAllowsExecutePermissionAndChecksMonthlyRepriceLock() {
    try (AnnotationConfigApplicationContext context =
        new AnnotationConfigApplicationContext(TestSecurityConfig.class)) {
      ProductCostingPipeline pipeline = context.getBean(ProductCostingPipeline.class);
      BusinessUnitRepriceLockGuard lockGuard =
          context.getBean(BusinessUnitRepriceLockGuard.class);
      QuoteProductCostRunRequest request = new QuoteProductCostRunRequest();
      ProductCostingResult response = new ProductCostingResult();
      response.setPipelineStatus("SUCCESS");
      ProductCostingRequest command =
          new ProductCostingRequest("OA-1", 1L, null, "quoter", false);
      when(pipeline.execute(command)).thenReturn(response);
      QuoteRequestController controller = context.getBean(QuoteRequestController.class);
      SecurityContextHolder.getContext()
          .setAuthentication(
              new UsernamePasswordAuthenticationToken(
                  "quoter",
                  null,
                  List.of(new SimpleGrantedAuthority("ingest:quote:cost-run:execute"))));

      assertThat(controller.submitProductCostRun("OA-1", 1L, request).isSuccess()).isTrue();
      verify(lockGuard).assertCostRunAllowed("OA-1");
      verify(pipeline).execute(command);
    }
  }

  @Configuration
  @EnableMethodSecurity
  static class TestSecurityConfig {
    @Bean OaWorkflowAccessPolicy oaWorkflowAccessPolicy() {
      var access = mock(OaWorkflowAccessPolicy.class);
      when(access.hasActiveAccount()).thenReturn(true);
      return access;
    }
    @Bean QuoteCostingPreparationService quoteCostingPreparationService() {
      return mock(QuoteCostingPreparationService.class);
    }
    @Bean QuoteCostingPreparationController quoteCostingPreparationController(QuoteCostingPreparationService service) {
      return new QuoteCostingPreparationController(service);
    }
    @Bean("ss")
    PermissionService permissionService() {
      return new PermissionService();
    }

    @Bean
    QuoteRequestQueryService quoteRequestQueryService() {
      return mock(QuoteRequestQueryService.class);
    }

    @Bean
    QuoteCostingWorkbenchService quoteCostingWorkbenchService() {
      return mock(QuoteCostingWorkbenchService.class);
    }

    @Bean
    QuotePriceTypeRecognitionService quotePriceTypeRecognitionService() {
      return mock(QuotePriceTypeRecognitionService.class);
    }

    @Bean
    QuotePricePrepareWorkbenchService quotePricePrepareWorkbenchService() {
      return mock(QuotePricePrepareWorkbenchService.class);
    }

    @Bean
    QuoteCostRunWorkbenchService quoteCostRunWorkbenchService() {
      return mock(QuoteCostRunWorkbenchService.class);
    }

    @Bean
    ProductCostingPipeline productCostingPipeline() {
      return mock(ProductCostingPipeline.class);
    }

    @Bean
    com.sanhua.marketingcost.service.QuoteBatchCostRunService quoteBatchCostRunService() {
      return mock(com.sanhua.marketingcost.service.QuoteBatchCostRunService.class);
    }

    @Bean
    BusinessUnitRepriceLockGuard businessUnitRepriceLockGuard() {
      return mock(BusinessUnitRepriceLockGuard.class);
    }

    @Bean
    QuoteRequestController quoteRequestController(
        QuoteRequestQueryService service,
        QuoteCostingWorkbenchService workbenchService,
        QuotePriceTypeRecognitionService priceTypeRecognitionService,
        QuotePricePrepareWorkbenchService pricePrepareWorkbenchService,
        QuoteCostRunWorkbenchService costRunWorkbenchService,
        ProductCostingPipeline productCostingPipeline,
        com.sanhua.marketingcost.service.QuoteBatchCostRunService quoteBatchCostRunService,
        BusinessUnitRepriceLockGuard repriceLockGuard) {
      return new QuoteRequestController(
          service,
          workbenchService,
          priceTypeRecognitionService,
          pricePrepareWorkbenchService,
          costRunWorkbenchService,
          productCostingPipeline,
          quoteBatchCostRunService,
          repriceLockGuard);
    }
  }
}
