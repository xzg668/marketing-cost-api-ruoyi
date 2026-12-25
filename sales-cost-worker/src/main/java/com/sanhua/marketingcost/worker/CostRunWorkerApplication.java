package com.sanhua.marketingcost.worker;

import com.sanhua.marketingcost.config.AsyncConfig;
import com.sanhua.marketingcost.config.CacheConfig;
import com.sanhua.marketingcost.config.MetaObjectHandlerConfig;
import com.sanhua.marketingcost.config.MybatisPlusConfig;
import com.sanhua.marketingcost.config.PasswordEncodingConfig;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationProperties;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationController;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationHandler;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationService;
import com.sanhua.marketingcost.security.PermissionService;
import com.sanhua.marketingcost.service.impl.BusinessUnitRepriceLockGuardImpl;
import com.sanhua.marketingcost.service.impl.MonthlyRepriceQueryServiceImpl;
import com.sanhua.marketingcost.service.impl.QuoteBatchCostRunServiceImpl;
import com.sanhua.marketingcost.service.quotefinal.QuoteFinalSubmissionService;
import com.sanhua.marketingcost.service.technicaldata.EffectiveTechnicalDataQueryServiceImpl;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAssigneeResolver;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAuditLogService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleRequirementEvaluator;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataQuoteSourceReader;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataRequirementRefreshService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSalarySourceQuery;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSourceCheckService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSourceCheckStore;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSourceSnapshotFactory;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataVersionContentCodec;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.util.Map;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.context.annotation.Import;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication(exclude = SecurityAutoConfiguration.class)
@ComponentScan(
    basePackages = {
        "com.sanhua.marketingcost.worker",
        "com.sanhua.marketingcost.service",
        "com.sanhua.marketingcost.integration",
        "com.sanhua.marketingcost.formula"
    },
    excludeFilters = {
        @ComponentScan.Filter(
            type = FilterType.ASSIGNABLE_TYPE,
            classes = {
                BusinessUnitRepriceLockGuardImpl.class,
                MonthlyRepriceQueryServiceImpl.class,
                com.sanhua.marketingcost.service.ingest.QuoteCostResultHistoryServiceImpl.class,
                QuoteBatchCostRunServiceImpl.class,
                com.sanhua.marketingcost.service.costing.QuoteCostingPreparationService.class,
                QuoteFinalSubmissionService.class,
                // OA 工作流通知与审批由业务后端处理。
                OaWorkflowNotificationController.class,
                OaWorkflowNotificationHandler.class,
                OaWorkflowNotificationService.class
            }),
        @ComponentScan.Filter(
            type = FilterType.REGEX,
            pattern = "com\\.sanhua\\.marketingcost\\.service\\.technicaldata\\..*")
    })
@MapperScan("com.sanhua.marketingcost.mapper")
@EnableScheduling
@Import({
    AsyncConfig.class,
    CacheConfig.class,
    com.sanhua.marketingcost.config.MonthlyRepriceProperties.class,
    DrawingVerificationProperties.class,
    EffectiveTechnicalDataQueryServiceImpl.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalFurnaceCatalog.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataCostingSources.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalPriceCostingSources.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalBomContributions.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.class,
    com.sanhua.marketingcost.service.technicaldata.ElectronicDrawingManufacturingInputs.class,
    com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingPreparationSource.class,
    com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository.class,
    com.sanhua.marketingcost.integration.oa.OaMessageCodec.class,
    MetaObjectHandlerConfig.class,
    MybatisPlusConfig.class,
    PasswordEncodingConfig.class,
    PermissionService.class,
    TechnicalDataVersionContentCodec.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingBomSource.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingSourceQuery.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPackageSourceQuery.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPackageSourceCheck.class,
    com.sanhua.marketingcost.service.technicaldata.MybatisQuoteTechnicalDataRepository.class,
    com.sanhua.marketingcost.service.technicaldata.MybatisTechnicalDataTaskRepository.class,
    TechnicalDataQuoteSourceReader.class,
    com.sanhua.marketingcost.service.technicaldata.AcceptedBarePackaging.class,
    com.sanhua.marketingcost.service.technicaldata.BareQuoteMaterialPreparation.class,
    com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleQuery.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataDependencies.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataUnchangedModuleReuse.class,
    TechnicalDataSourceCheckService.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPublicSourceCheck.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataProductMaterialCheck.class,
    TechnicalDataSalarySourceQuery.class,
    TechnicalDataSourceCheckStore.class,
    TechnicalDataModuleRequirementEvaluator.class,
    TechnicalDataSourceSnapshotFactory.class,
    TechnicalDataRequirementRefreshService.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataReadPolicy.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModules.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceApplicationService.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceRequirements.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataSpecificationPrices.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceReferences.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceOwnership.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataPricePublication.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataAuxiliaryClassificationService.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataAuxiliaryClassificationRepository.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalDataAuxiliarySubjects.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalPriceCorrectionService.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalPriceCorrectionImportService.class,
    com.sanhua.marketingcost.service.technicaldata.TechnicalPriceCorrectionWorkbook.class,
    com.sanhua.marketingcost.service.technicaldata.SecurityTechnicalDataActorProvider.class,
    TechnicalDataAssigneeResolver.class,
    TechnicalDataAuditLogService.class
})
public class CostRunWorkerApplication {

  public static void main(String[] args) {
    CostPricingPeriodUtils.useBusinessTimeZone();
    buildApplication().run(args);
  }

  static SpringApplication buildApplication() {
    return new SpringApplicationBuilder(CostRunWorkerApplication.class)
        .web(WebApplicationType.NONE)
        .properties(Map.of(
            "spring.application.name", "sales-cost-worker",
            "spring.config.additional-location", String.join(",",
                "optional:file:./config/external-integrations.properties",
                "optional:file:../config/external-integrations.properties",
                "optional:file:./marketing-cost-api/config/external-integrations.properties")))
        .build();
  }
}
