package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.QuoteDataOrganization;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TechnicalDataCostingSourcesTest {
  private final OaFormItemMapper items = mock(OaFormItemMapper.class);
  private final OaFormMapper forms = mock(OaFormMapper.class);
  private final QuoteBomContextResolver contexts = mock(QuoteBomContextResolver.class);
  private final TechnicalDataPublicSourceCheck publicSources = mock(TechnicalDataPublicSourceCheck.class);
  private final TechnicalDataSharedModules shared = mock(TechnicalDataSharedModules.class);
  private final QuoteTechnicalDataRepository repository = mock(QuoteTechnicalDataRepository.class);
  private final TechnicalDataVersionContentCodec codec = mock(TechnicalDataVersionContentCodec.class);
  private final TechnicalDataDependencies dependencies = mock(TechnicalDataDependencies.class);
  private final TechnicalDataOaWorkflowRepository workflow = mock(TechnicalDataOaWorkflowRepository.class);
  private final OaMessageCodec json = mock(OaMessageCodec.class);
  private final QuoteTechModuleMapper modules = mock(QuoteTechModuleMapper.class);
  private final TechnicalDataCostingSources service = new TechnicalDataCostingSources(
      items, forms, contexts, publicSources, shared, repository, codec, dependencies, workflow, json, modules);
  private QuoteTechTask task;
  private QuoteTechDataVersion version;

  @BeforeEach void setUp() {
    var item = new OaFormItem(); item.setId(10L); item.setOaFormId(1L); item.setMaterialNo("PRODUCT");
    var form = new OaForm(); form.setId(1L); form.setOaNo("OA-CURRENT"); form.setBusinessUnitType("COMMERCIAL");
    when(items.selectById(10L)).thenReturn(item);
    when(forms.selectById(1L)).thenReturn(form);
    when(contexts.resolveOrganization(form,item)).thenReturn(new QuoteDataOrganization("210","COMMERCIAL"));
    fact("PACKAGE", TechnicalDataAvailability.MISSING);
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("PACKAGE"))).thenReturn(owner("PACKAGE","COMMERCIAL","2026-08"));
    var product = new QuoteTechProduct(); product.setId(20L); product.setTaskId(30L); product.setActiveFlag(1);
    product.setProductStatus("APPROVED"); product.setEffectiveVersionId(40L);
    task = new QuoteTechTask(); task.setId(30L); task.setActiveFlag(1); task.setTaskStatus("APPROVED");
    task.setReviewStatus("PASSED"); task.setOaFlowId(50L);
    version = new QuoteTechDataVersion(); version.setId(40L); version.setProductId(20L);
    version.setVersionStatus("APPROVED"); version.setContentFingerprint("approved");
    var submitted = new QuoteTechDataVersion(); submitted.setId(39L);
    when(repository.findProduct(20L)).thenReturn(Optional.of(product));
    when(repository.findTask(30L)).thenReturn(Optional.of(task));
    when(repository.findVersion(40L)).thenReturn(Optional.of(version));
    when(repository.findVersion(39L)).thenReturn(Optional.of(submitted));
    when(codec.fingerprint(any(),any(),anyList(),anyList(),anyList())).thenReturn("approved");
    when(workflow.findFlow(50L)).thenReturn(flow(true,"confirmed"));
    when(workflow.submissionBasis(50L)).thenReturn("basis");
    when(json.canonicalHash("basis")).thenReturn("confirmed");
    var module = new QuoteTechModule(); module.setModuleType("PACKAGE"); module.setCurrentVersionId(39L);
    when(modules.selectByProductId(20L)).thenReturn(List.of(module));
  }

  @Test void publicSourcePreventsReadingSupplement() {
    fact("PACKAGE", TechnicalDataAvailability.AVAILABLE);
    var selected = service.select(10L,"2026-09");
    selected.requireReady();
    assertThat(selected.sources()).isEmpty();
    verifyNoInteractions(shared,repository,workflow);
  }

  @Test void approvedOriginalProductSourceCanBeUsedAcrossMonths() {
    var selected = service.select(10L,"2026-09");
    selected.requireReady();
    var source = selected.sources().get("PACKAGE");
    assertThat(source.version().getId()).isEqualTo(40L);
    assertThat(source.moduleVersionId()).isEqualTo(39L);
    assertThat(source.product().getId()).isEqualTo(20L);
  }

  @Test void oneTechniciansSubmissionDoesNotActivateOptionalFeesOrBlockOrdinaryCosting() {
    var pendingFees = new TechnicalDataSourceFact(TechnicalDataModuleType.PROFILE,
        TechnicalDataAvailability.MISSING, TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES,
        "本单费用", "JJB_PRODUCT_FEES:10:2026-09", java.time.LocalDateTime.now());
    when(publicSources.checkDataSources(any())).thenReturn(List.of(pendingFees));
    var pending = owner("PROFILE", "COMMERCIAL", "2026-09");
    when(shared.requestedFees(10L, "2026-09")).thenReturn(pending);
    task.setOaFormId(1L);
    task.setTaskStatus("PENDING");
    var selection = service.select(10L, "2026-09");
    selection.requireReady();
    assertThat(selection.sources()).isEmpty();
  }

  @Test void publicQueryErrorMustNotFallBackToApprovedSupplement() {
    fact("PACKAGE", TechnicalDataAvailability.ERROR);
    assertThatThrownBy(() -> service.select(10L,"2026-09").requireReady())
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("公共来源异常");
    verifyNoInteractions(shared,repository);
  }

  @Test void ownSubmittedMaterialIsReadableDuringPreparationBeforeQuoterAcceptance() {
    task.setOaFormId(1L);
    when(workflow.findFlow(50L)).thenReturn(flow(false, null));
    service.select(10L, "2026-09").requireReady();
    task.setTaskStatus("SUBMITTED");
    service.select(10L, "2026-09").requireReady();
  }

  @Test void ownApprovedPackagingCanPassTheFirstPriceCheckBeforeQuoterAcceptance() {
    var owner=new TechnicalDataSharedModuleRepository.Owner(21L,20L,30L,10L,"PRODUCT","PACKAGE",
        "SUBMITTED","SUBMITTED",101L,"张工",39L,"SUBMITTED","COMMERCIAL","210","2026-09");
    task.setOaFormId(1L);
    task.setTaskStatus("SUBMITTED");
    var approval=mock(TechnicalModuleAcceptance.class);
    org.springframework.test.util.ReflectionTestUtils.setField(service,"acceptance",approval);
    when(approval.accepted(task,21L,39L)).thenReturn(true);
    when(workflow.findFlow(50L)).thenReturn(flow(true,null));
    assertThat(service.approvedPackagePrice(owner, 10L).version()).isSameAs(version);
    assertThatThrownBy(() -> service.approvedPackagePrice(owner, 11L))
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("完成资料确认");
    when(workflow.findFlow(50L)).thenReturn(flow(true, "confirmed"));
    assertThat(service.approvedPackagePrice(owner, 11L).version()).isSameAs(version);
    when(approval.accepted(task,21L,39L)).thenReturn(false);
    assertThatThrownBy(() -> service.approvedPackagePrice(owner, 10L))
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("尚未审批通过");
    task.setTaskStatus("RETURN_PENDING");
    assertThatThrownBy(() -> service.approvedPackagePrice(owner, 10L))
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("尚未全部提交");
  }

  @Test void pendingReturnKeepsOwnSubmittedInputsUntilReturnSucceeds() {
    task.setOaFormId(1L); task.setTaskStatus("RETURN_PENDING");
    var selection=service.select(10L,"2026-09");
    selection.requireReady();
    assertThat(selection.sources().get("PACKAGE").version().getId()).isEqualTo(40L);
    task.setOaFormId(2L);
    assertBlocked("TECH_DATA_TASK_NOT_SUBMITTED");
    task.setOaFormId(1L); task.setTaskStatus("PARTIALLY_RETURNED");
    assertBlocked("TECH_DATA_TASK_NOT_SUBMITTED");
  }

  @Test void approvalDoesNotReplaceFinanceConfirmation() {
    when(workflow.findFlow(50L)).thenReturn(flow(true,null));
    assertBlocked("TECH_DATA_FINANCE_CONFIRMATION_REQUIRED");
    when(workflow.findFlow(50L)).thenReturn(flow(false,"confirmed"));
    assertBlocked("TECH_DATA_FINANCE_CONFIRMATION_REQUIRED");
    when(workflow.findFlow(50L)).thenReturn(flow(true,"old-basis"));
    assertBlocked("TECH_DATA_FINANCE_CONFIRMATION_REQUIRED");
  }

  @Test void otherUnsubmittedRequiredParticipantsBlockConsumption() {
    task.setTaskStatus("IN_PROGRESS");
    assertBlocked("TECH_DATA_TASK_NOT_SUBMITTED");
  }

  @Test void materialPriceOwnerUsesTheSameBusinessGateAndReadableErrors() {
    var context = service.select(10L, "2026-09").context();
    var owner = owner("PRICE", "COMMERCIAL", "2026-08");
    when(workflow.findFlow(50L)).thenReturn(flow(true, null));
    assertThatThrownBy(() -> service.requireSource(context, owner))
        .isInstanceOfSatisfying(EffectiveTechnicalDataException.class, error ->
            assertThat(error.errorCode()).isEqualTo("TECH_DATA_FINANCE_CONFIRMATION_REQUIRED"))
        .hasMessageContaining("价格");
    task.setTaskStatus("PREPARED");
    assertThatThrownBy(() -> service.requireSource(context, owner))
        .isInstanceOfSatisfying(EffectiveTechnicalDataException.class, error ->
            assertThat(error.errorCode()).isEqualTo("TECH_DATA_TASK_NOT_SUBMITTED"));
  }

  @Test void organizationAndAnnualDataCannotBeSilentlyReused() {
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("PACKAGE"))).thenReturn(owner("PACKAGE","PLATE","2026-08"));
    assertBlocked("TECH_DATA_SOURCE_SCOPE_MISMATCH");
    fact("SALARY",TechnicalDataAvailability.MISSING);
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("SALARY"))).thenReturn(owner("SALARY","COMMERCIAL","2025-08"));
    assertBlocked("TECH_DATA_SOURCE_SCOPE_MISMATCH");
  }

  @Test void changedFrozenContentAndDependenciesBlockNewCosting() {
    version.setContentFingerprint("changed");
    assertBlocked("TECH_DATA_CONTENT_FINGERPRINT_MISMATCH");
    version.setContentFingerprint("approved");
    when(dependencies.stale(any(),anyList())).thenReturn(List.of(
        new TechnicalDataDependencies.Issue("PACKAGE","DRAWING_BOM","changed")));
    assertBlocked("TECH_DATA_SOURCE_CHANGED");
  }

  @Test void addedModulePreviewsItsDraftAndKeepsPreviousEffectiveVersionForCosting() {
    var product = repository.findProduct(20L).orElseThrow();
    product.setOaFormItemId(10L); product.setAccountingMonth("2026-09");
    task.setTaskStatus("PENDING");
    var draft = repository.findVersion(39L).orElseThrow(); draft.setProductId(20L); draft.setVersionStatus("DRAFT");
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("PACKAGE"))).thenReturn(
        new TechnicalDataSharedModuleRepository.Owner(21L,20L,30L,10L,"PRODUCT","PACKAGE",
            "PENDING","READY",null,null,39L,"DRAFT","COMMERCIAL","210","2026-09"));
    var originalCheck = publicSources.checkDataSources(null);
    when(publicSources.previewDataSources(any())).thenReturn(originalCheck);
    var selected = service.previewPreparationSources(10L,"2026-09",java.util.Set.of("PACKAGE"));
    assertThat(selected.issues()).isEmpty();
    assertThat(selected.sources().get("PACKAGE").version().getId()).isEqualTo(39L);
    assertThat(service.preparationSources(10L,"2026-09").get("PACKAGE").version().getId()).isEqualTo(40L);
    task.setSourceSystem(TechnicalDataAdminDirectSave.SOURCE); task.setAssigneeUserId(1L);
    task.setOaFlowId(null); task.setActiveFlag(1); task.setOaAssignmentVersion(0);
    assertThat(service.preparationSources(10L,"2026-09")).doesNotContainKey("PACKAGE");
    assertBlocked("TECH_DATA_TASK_NOT_SUBMITTED");
  }

  @Test void ownDraftCanPreparePricesButCannotBecomeFinalCostInput() {
    var product = repository.findProduct(20L).orElseThrow();
    product.setOaFormItemId(10L); product.setAccountingMonth("2026-09"); product.setEffectiveVersionId(null);
    task.setTaskStatus("EDITING");
    var draft = repository.findVersion(39L).orElseThrow(); draft.setProductId(20L); draft.setVersionStatus("DRAFT");
    assertThat(service.preparationSources(10L,"2026-09").get("PACKAGE").version().getId()).isEqualTo(39L);
    assertBlocked("TECH_DATA_TASK_NOT_SUBMITTED");
  }

  @Test void barePackageOnlyEntersCostingTreeAfterFinanceConfirmsCurrentSubmission() {
    var product = repository.findProduct(20L).orElseThrow();
    product.setOaFormItemId(10L);
    product.setAccountingMonth("2026-09");
    task.setOaFormId(1L);
    when(publicSources.checkDataSources(any(), anySet())).thenReturn(List.of(new TechnicalDataSourceFact(
        TechnicalDataModuleType.PACKAGE, TechnicalDataAvailability.MISSING, "BARE_PACKAGE_MISSING",
        "裸品需要包装", "U9", LocalDateTime.now())));
    when(workflow.findFlow(50L)).thenReturn(flow(false, null));
    assertThat(service.preparationSources(10L, "2026-09")).doesNotContainKey("PACKAGE");
    when(workflow.findFlow(50L)).thenReturn(flow(true, "confirmed"));
    assertThat(service.preparationSources(10L, "2026-09").get("PACKAGE").version().getId()).isEqualTo(40L);
    task.setTaskStatus("PARTIALLY_RETURNED");
    assertThat(service.preparationSources(10L, "2026-09")).doesNotContainKey("PACKAGE");
  }

  @Test void partiallyAcceptedPackageIsLimitedToThisProductMonthAndSubmission() {
    var product = repository.findProduct(20L).orElseThrow();
    product.setOaFormItemId(10L);
    product.setAccountingMonth("2026-09");
    task.setOaFormId(1L);
    when(publicSources.checkDataSources(any(), anySet())).thenReturn(List.of(new TechnicalDataSourceFact(
        TechnicalDataModuleType.PACKAGE, TechnicalDataAvailability.MISSING, "BARE_PACKAGE_MISSING",
        "裸品需要包装", "U9", LocalDateTime.now())));
    var flow = new TechnicalDataOaWorkflowRepository.Flow(50L,"MOCK","TEST",1L,"2026-09","DOC","FLOW",1L,false,1L,null);
    when(workflow.findFlow(50L)).thenReturn(flow);
    var jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
    var accepted = new com.sanhua.marketingcost.service.costing.CostingItemConfirmations(jdbc, json);
    when(workflow.submissionReadiness(50L)).thenReturn(
        new TechnicalDataOaWorkflowRepository.SubmissionReadiness(java.util.Map.of(10L,true,11L,false)));
    when(workflow.submittedVersions(50L)).thenReturn(List.of(
        new TechnicalDataOaWorkflowRepository.SubmittedVersion(10L,30L,1,40L,"basis")));
    when(json.canonicalHash(any(java.util.Map.class))).thenReturn("accepted-key");
    when(jdbc.queryForList(anyString(),eq(String.class),eq(50L))).thenReturn(List.of("TD-ITEM-COST:accepted-key"));
    org.springframework.test.util.ReflectionTestUtils.setField(service, "itemConfirmations", accepted);
    assertThat(service.preparationSources(10L,"2026-09").get("PACKAGE").version().getId()).isEqualTo(40L);
    product.setAccountingMonth("2026-08");
    assertThat(service.preparationSources(10L,"2026-09")).doesNotContainKey("PACKAGE");
    product.setAccountingMonth("2026-09");
    product.setOaFormItemId(11L);
    assertThat(service.preparationSources(10L,"2026-09")).doesNotContainKey("PACKAGE");
    product.setOaFormItemId(10L);
    task.setOaFormId(2L);
    assertThat(service.preparationSources(10L,"2026-09")).doesNotContainKey("PACKAGE");
    task.setOaFormId(1L);
    when(json.canonicalHash(any(java.util.Map.class))).thenReturn("changed-assignment");
    assertThat(service.preparationSources(10L,"2026-09")).doesNotContainKey("PACKAGE");
  }

  @Test void anotherQuoteCannotUseAnUnapprovedOriginalDraftEvenForPreparation() {
    task.setTaskStatus("EDITING");
    assertThatThrownBy(() -> service.preparationSources(10L,"2026-09"))
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("尚未全部提交");
  }

  @Test void displayingSavedBomOnlyChecksTheMaterialModulesItWillMerge() {
    fact("MANUFACTURING", TechnicalDataAvailability.ERROR);
    assertThat(service.preparationSources(10L, "2026-09", java.util.Set.of("PACKAGE", "SOLDER"))).isEmpty();
    verify(publicSources).checkDataSources(any(), eq(java.util.Set.of(TechnicalDataModuleType.PACKAGE, TechnicalDataModuleType.SOLDER)));
    verify(publicSources, never()).checkDataSources(any());
    assertThatThrownBy(() -> service.preparationSources(10L, "2026-09"))
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("公共来源异常");
    fact("PACKAGE", TechnicalDataAvailability.ERROR);
    assertThatThrownBy(() -> service.preparationSources(10L, "2026-09", java.util.Set.of("PACKAGE", "SOLDER")))
        .isInstanceOf(EffectiveTechnicalDataException.class).hasMessageContaining("公共来源异常");
  }

  @Test void pricePreparationPreservesFinanceWaitingAndActualLookupFailuresSeparately() {
    when(publicSources.checkDataSources(any(), anySet())).thenReturn(List.of(new TechnicalDataSourceFact(
        TechnicalDataModuleType.MANUFACTURING, TechnicalDataAvailability.UNCONFIRMED,
        "MANUFACTURING_WAIT_FINANCE", "图库料号待财务确认", "source", LocalDateTime.now())));
    assertThatThrownBy(() -> service.preparationSources(10L, "2026-09"))
        .isInstanceOfSatisfying(TechnicalDataCostingSources.PreparationWaitingForFinance.class, failure -> {
          assertThat(failure.errorCode()).isEqualTo("TECH_DATA_SOURCE_NOT_CONFIRMED");
          assertThat(failure.modules()).containsExactly("MANUFACTURING");
        });

    fact("MANUFACTURING", TechnicalDataAvailability.ERROR);
    assertThatThrownBy(() -> service.preparationSources(10L, "2026-09"))
        .isExactlyInstanceOf(EffectiveTechnicalDataException.class);
    verifyNoInteractions(shared, repository);
  }

  private void assertBlocked(String code) {
    var selected = service.select(10L,"2026-09");
    assertThat(selected.sources()).isEmpty();
    assertThat(selected.issues()).singleElement().satisfies(issue -> assertThat(issue.code()).isEqualTo(code));
    assertThatThrownBy(selected::requireReady).isInstanceOf(EffectiveTechnicalDataException.class);
  }

  private void fact(String type, TechnicalDataAvailability status) {
    var fact = new TechnicalDataSourceFact(TechnicalDataModuleType.valueOf(type),status,
        "PUBLIC_CHECK","公共来源异常或明确缺失","source",LocalDateTime.now());
    when(publicSources.checkDataSources(any())).thenReturn(List.of(fact));
    when(publicSources.checkDataSources(any(), anySet())).thenAnswer(invocation ->
        invocation.<java.util.Set<TechnicalDataModuleType>>getArgument(1).contains(fact.moduleType()) ? List.of(fact) : List.of());
  }
  private TechnicalDataSharedModuleRepository.Owner owner(String type,String unit,String month) {
    return new TechnicalDataSharedModuleRepository.Owner(21L,20L,30L,9L,"PRODUCT",type,
        "APPROVED","APPROVED",101L,"张工",39L,"APPROVED",unit,"210",month);
  }
  private TechnicalDataOaWorkflowRepository.Flow flow(boolean ready,String fingerprint) {
    return new TechnicalDataOaWorkflowRepository.Flow(50L,"MOCK","TEST",2L,"2026-08","DOC","FLOW",1L,ready,1L,fingerprint);
  }
}
