package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.priceprepare.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSourceNodeRepository;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage;
import com.sanhua.marketingcost.service.quotebom.*;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TechnicalDataSourceCheckServiceTest {
  private final CurrentU9BomGateway u9 = mock(CurrentU9BomGateway.class);
  private final TechnicalDataSalarySourceQuery salary = mock(TechnicalDataSalarySourceQuery.class);
  private final PricePrepareService prices = mock(PricePrepareService.class);
  private final TechnicalDataPackageSourceCheck packaging = mock(TechnicalDataPackageSourceCheck.class);
  private final com.sanhua.marketingcost.service.NetLossRateQuery netLoss = mock(com.sanhua.marketingcost.service.NetLossRateQuery.class);
  private final OaMessageCodec codec = new OaMessageCodec(new ObjectMapper().findAndRegisterModules());
  private final ElectronicDrawingWorkflowContextPort drawings = mock(ElectronicDrawingWorkflowContextPort.class);
  private final TechnicalDataSharedModules shared = mock(TechnicalDataSharedModules.class);
  private final ElectronicDrawingSourceNodeRepository drawingSources = mock(ElectronicDrawingSourceNodeRepository.class);
  private final TechnicalDataManufacturingSourceQuery manufacturing = mock(TechnicalDataManufacturingSourceQuery.class);
  private final com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper versions = mock(com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper.class);
  private final com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper savedDetails = mock(com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper.class);
  private final com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope scope =
      new com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope(versions, savedDetails, mock(com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher.class));
  private final com.sanhua.marketingcost.service.CostRunCacheLookupService propertyTable = mock(com.sanhua.marketingcost.service.CostRunCacheLookupService.class);
  private final com.sanhua.marketingcost.mapper.MaterialMasterRawMapper masters = mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class);
  private final com.sanhua.marketingcost.mapper.AuxCostItemMapper auxiliary = mock(com.sanhua.marketingcost.mapper.AuxCostItemMapper.class);
  private final MonthlyBomSnapshotDetailService monthly = mock(MonthlyBomSnapshotDetailService.class);
  private final TechnicalBomAbsenceQuery absence = mock(TechnicalBomAbsenceQuery.class);
  private final com.sanhua.marketingcost.service.QuoteProductTypeResolveService productTypes = mock(com.sanhua.marketingcost.service.QuoteProductTypeResolveService.class);
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomService hybrid =
      mock(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomService.class);
  private final TechnicalDataProductMaterialCheck productMaterials = new TechnicalDataProductMaterialCheck(
      propertyTable, masters, auxiliary, monthly, hybrid);
  private final TechnicalDataPublicSourceCheck publicSources = new TechnicalDataPublicSourceCheck(u9, salary, codec,
      drawings, manufacturing, packaging, netLoss, shared, drawingSources, scope, mock(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing.class), mock(TechnicalBomSavedSourceQuery.class), absence, productTypes, productMaterials);
  private final QuoteTechnicalDataRepository tasks = mock(QuoteTechnicalDataRepository.class);
  private final TechnicalDataSourceCheckService service = new TechnicalDataSourceCheckService(publicSources, prices,
      codec, tasks, mock(TechnicalDataPriceRequirements.class), mock(TechnicalDataPriceOwnership.class));
  private final QuoteBomReadContext context = new QuoteBomReadContext(1L, 2L, "OA-1", "2026-09", "COMMERCIAL",
      "PRODUCT", "产品", "SPEC", "MODEL", "210", "211", LocalDate.of(2026,9,15), LocalDateTime.of(2026,9,15,12,0));
  private QuoteCostingWorkspace workspace;

  @BeforeEach void prepare() {
    when(drawingSources.findByVersionId(41L)).thenReturn(List.of(new ElectronicDrawingSourceNode()));
    when(packaging.check(any(), any())).thenReturn(new TechnicalDataSourceFact(TechnicalDataModuleType.PACKAGE,
        TechnicalDataAvailability.UNCONFIRMED, "PACKAGE_PENDING", "由包装专用检查验证", null, context.scanAt()));
    workspace = new QuoteCostingWorkspace(); workspace.setCurrentBomBuildBatchId("BOM-1");
    when(u9.read(any())).thenReturn(CurrentU9BomResult.available("U9", "V1", "BOM-1", 2));
    when(salary.read(anyString(), anyInt(), anyString())).thenReturn(List.of());
    var wire = new BomRawHierarchy();
    wire.setPriceOrgCode("210"); wire.setLevel(1); wire.setMaterialCode("wire");
    wire.setMaterialCategory1("181811432"); wire.setFrozenPricingUnit("g"); wire.setQtyPerTop(BigDecimal.ONE);
    when(monthly.readU9(context,"BOM-1",null)).thenReturn(List.of(wire));
    when(prices.calculate(any())).thenReturn(priceResult(List.of(), "READY"));
  }

  @Test void onlyDispatchWithAnExistingTaskCanCheckPricesInItsSavedMonth() {
    service.checkForDispatch(context, workspace);
    verify(prices).calculate(any());
    verify(prices, never()).calculateForTechnical(any());

    var product = new QuoteTechProduct();
    product.setTaskId(243L);
    when(tasks.findActiveProduct(2L, "2026-09")).thenReturn(java.util.Optional.of(product));
    when(tasks.findTask(243L)).thenReturn(java.util.Optional.of(new QuoteTechTask()));
    when(prices.calculateForTechnical(any())).thenReturn(priceResult(List.of(), "READY"));
    service.checkForDispatch(context, workspace);
    verify(prices).calculateForTechnical(argThat(r -> r.getOaFormItemId() == 2L && "2026-09".equals(r.getPeriodMonth())));
    service.check(context, workspace);
    verify(prices, times(2)).calculate(any());
  }

  @Test void selectedOemIsStandardWithoutLookingUpClassificationOrReopeningSubmittedProfiles() {
    var selection = mock(com.sanhua.marketingcost.service.costing.QuoteItemOemStore.class);
    org.springframework.test.util.ReflectionTestUtils.setField(publicSources, "quoteItemOem", selection);
    var selected = java.util.Set.of(TechnicalDataModuleType.PROFILE);
    var option = new com.sanhua.marketingcost.service.costing.QuoteItemOem(true, true);
    when(selection.forItem(context.oaFormItemId())).thenReturn(option);
    when(masters.selectActiveProductAttr("PRODUCT", "211")).thenReturn("102", null);
    var standard = new com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.ModelAttribute("MODEL", "211", "101");
    var nonstandard = new com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.ModelAttribute("MODEL", "211", "102");
    when(masters.selectModelAttributes(anyList())).thenReturn(List.of(standard, nonstandard), List.of());
    var profile = publicSources.checkDataSources(context, selected).getFirst();
    assertThat(profile.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    assertThat(profile.reason()).contains("OEM", "标准品", "1.0").doesNotContain("未取得");
    assertThat(profile.sourceReference()).isEqualTo("OEM_DEFAULT:标准品");
    verify(masters, never()).selectActiveProductAttr(anyString(), anyString());
    verify(masters, never()).selectModelAttributes(anyList());
    verify(shared, never()).find(any(), eq("PROFILE"));
    when(selection.forItem(context.oaFormItemId())).thenReturn(com.sanhua.marketingcost.service.costing.QuoteItemOem.ORDINARY);
    assertThat(publicSources.checkDataSources(context, selected).getFirst().reason()).contains("U9", "非标品");
    assertThat(publicSources.checkDataSources(context, selected).getFirst().reason()).contains("不一致");
    assertThat(publicSources.checkDataSources(context, selected).getFirst().availability())
        .isEqualTo(TechnicalDataAvailability.MISSING);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"bare", "product", "model"})
  void selectedOemWithOemPropertyStillRequiresOnlyMissingSalary(String match) {
    var selection = mock(com.sanhua.marketingcost.service.costing.QuoteItemOemStore.class);
    org.springframework.test.util.ReflectionTestUtils.setField(publicSources, "quoteItemOem", selection);
    var option = new com.sanhua.marketingcost.service.costing.QuoteItemOem(true, false);
    when(selection.forItem(context.oaFormItemId())).thenReturn(option);
    when(masters.selectActiveBareCode("PRODUCT", "211")).thenReturn("BODY");
    var row = new ProductProperty();
    row.setProductAttr("OEM");
    row.setCoefficient(new BigDecimal("1.06"));
    when(propertyTable.findProductPropertyCoefficient(eq("OEM"), anyInt(), eq("COMMERCIAL")))
        .thenReturn(row.getCoefficient());
    if ("model".equals(match)) {
      when(propertyTable.findProductPropertiesByModel(eq("MODEL"), anyInt(), eq("COMMERCIAL")))
          .thenReturn(List.of(row));
    } else {
      when(propertyTable.findProductProperty(eq("bare".equals(match) ? "BODY" : "PRODUCT"),
          anyInt(), eq("COMMERCIAL"))).thenReturn(row);
    }
    var selected = java.util.Set.of(TechnicalDataModuleType.PROFILE, TechnicalDataModuleType.SALARY);
    var facts = publicSources.checkDataSources(context, selected);
    assertThat(new TechnicalDataModuleRequirementEvaluator().evaluate(facts))
        .filteredOn(TechnicalDataModuleRequirement::required)
        .extracting(TechnicalDataModuleRequirement::reasonCode).containsExactly("SALARY_SOURCE_MISSING");
    assertThat(facts).filteredOn(f -> f.moduleType() == TechnicalDataModuleType.PROFILE)
        .singleElement().satisfies(f -> {
          assertThat(f.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
          assertThat(f.reason()).contains("OEM", "标准品");
        });
    when(selection.forItem(context.oaFormItemId())).thenReturn(com.sanhua.marketingcost.service.costing.QuoteItemOem.ORDINARY);
    assertThat(publicSources.checkDataSources(context, selected))
        .filteredOn(f -> f.moduleType() == TechnicalDataModuleType.PROFILE)
        .singleElement().extracting(TechnicalDataSourceFact::reasonCode).isEqualTo("PRODUCT_PROPERTY_MISSING");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"bare", "product", "model"})
  void customPropertySatisfiesProfileInPreviewAndCostingWithoutClearingMissingSalary(String match) {
    var property = new ProductProperty();
    property.setId(8327L);
    property.setProductAttr("定制品");
    property.setCoefficient(new BigDecimal("1.05"));
    property.setEstimatedAnnualUsageWan(new BigDecimal("20"));
    when(u9.preview(context)).thenReturn(CurrentU9BomResult.available("U9", "V1", "BOM-1", 52));
    when(masters.selectActiveBareCode("PRODUCT", "211")).thenReturn("BODY");
    if ("model".equals(match)) {
      when(propertyTable.findProductPropertiesByModel(eq("MODEL"), anyInt(), eq("COMMERCIAL")))
          .thenReturn(List.of(property));
      when(propertyTable.findProductPropertyCoefficient(eq("定制品"), anyInt(), eq("COMMERCIAL")))
          .thenReturn(new BigDecimal("1.05"));
    } else {
      when(propertyTable.findProductProperty(eq("bare".equals(match) ? "BODY" : "PRODUCT"),
          anyInt(), eq("COMMERCIAL"))).thenReturn(property);
    }
    var selected = java.util.Set.of(TechnicalDataModuleType.PROFILE, TechnicalDataModuleType.SALARY);
    for (var facts : List.of(publicSources.previewDataSources(context, selected),
        publicSources.checkDataSources(context, selected))) {
      assertThat(new TechnicalDataModuleRequirementEvaluator().evaluate(facts))
          .filteredOn(TechnicalDataModuleRequirement::required)
          .extracting(TechnicalDataModuleRequirement::moduleType).containsExactly("SALARY");
      assertThat(facts).filteredOn(f -> f.moduleType() == TechnicalDataModuleType.PROFILE)
          .singleElement().satisfies(profile -> {
            assertThat(profile.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
            assertThat(profile.reason()).contains("定制品");
            assertThat(profile.sourceReference()).endsWith("8327:定制品");
          });
    }
  }

  @Test void plateDoesNotRequireAClassificationToDetermineItsCoefficient() {
    var plate = new QuoteBomReadContext(1L, 2L, "OA-1", "2026-09", "COMMERCIAL",
        "PRODUCT", "板换", "SPEC", "MODEL", "220", "PLATE", LocalDate.of(2026,9,15), LocalDateTime.of(2026,9,15,12,0));
    var result = productMaterials.profile(plate);
    assertThat(result.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    assertThat(result.reason()).contains("板换", "1.0");
    assertThat(productMaterials.profile(context).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
  void bareAndGalleryUseIndependentProductAuxiliaryAndSolderSources(boolean bare) {
    int year = java.time.Year.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    if (bare) {
      when(productTypes.resolve("PRODUCT", "211")).thenReturn(new com.sanhua.marketingcost.dto.quotebom.QuoteProductTypeResolveResult(
          "PRODUCT", com.sanhua.marketingcost.enums.QuoteProductType.BARE, "11", null, null, null, null));
    } else {
      when(u9.read(context)).thenReturn(CurrentU9BomResult.notFound("无 U9"));
      when(absence.read(context)).thenReturn(new TechnicalBomAbsenceQuery.Result("GALLERY", "DRAWING:41", ""));
      when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenReturn(drawing(ElectronicDrawingWorkflowStage.PUBLISHED, 41L, "fp"));
    }
    var selection = java.util.Set.of(TechnicalDataModuleType.PROFILE, TechnicalDataModuleType.AUXILIARY, TechnicalDataModuleType.SOLDER);
    var property = new ProductProperty();
    when(masters.selectActiveBareCode("PRODUCT", "211")).thenReturn("BODY");
    when(propertyTable.findProductProperty("BODY", year, "COMMERCIAL")).thenReturn(property);
    var aux = new com.sanhua.marketingcost.dto.AuxCostItemDto();
    aux.setAuxSubjectCode("0201"); aux.setAuxSubjectName("工艺辅料"); aux.setUnitPrice(BigDecimal.ZERO);
    when(auxiliary.selectEffectiveAuxCostItems(2026, List.of("PRODUCT"), "COMMERCIAL", "2026-09")).thenReturn(List.of(aux));
    var weld = new QuoteBomSupplementDetail();
    weld.setLevel(1); weld.setMaterialCode("W"); weld.setMainCategoryCode("181811432"); weld.setUnit("g");
    var raw = new BomRawHierarchy(); raw.setPriceOrgCode("210"); raw.setMaterialCode("W"); raw.setLevel(1);
    raw.setMaterialCategory1("181811432"); raw.setFrozenPricingUnit("g");
    if (bare) when(monthly.readU9(context,"BOM-1",null)).thenReturn(List.of(raw));
    else {
      when(hybrid.materialDetails(any())).thenReturn(List.of(weld));
    }
    for (String attr : java.util.Arrays.asList(null, "", "OEM", "定制品", "标准品", "非标品")) {
      property.setProductAttr(attr);
      var facts = publicSources.checkDataSources(context, selection);
      var required = new TechnicalDataModuleRequirementEvaluator().evaluate(facts).stream()
          .filter(TechnicalDataModuleRequirement::required).map(TechnicalDataModuleRequirement::moduleType).toList();
      assertThat(facts).filteredOn(f -> f.moduleType() == TechnicalDataModuleType.SOLDER)
          .singleElement().extracting(TechnicalDataSourceFact::availability).isEqualTo(TechnicalDataAvailability.ERROR);
      if ("标准品".equals(attr) || "非标品".equals(attr) || "定制品".equals(attr)) assertThat(required).isEmpty();
      else assertThat(required).containsExactly("PROFILE");
    }
    raw.setQtyPerTop(BigDecimal.ONE); weld.setQtyPerTop(BigDecimal.ONE);
    when(auxiliary.selectEffectiveAuxCostItems(2026, List.of("PRODUCT"), "COMMERCIAL", "2026-09")).thenReturn(List.of());
    var updated = publicSources.checkDataSources(context, selection);
    assertThat(updated).filteredOn(f -> f.availability() == TechnicalDataAvailability.MISSING)
        .extracting(TechnicalDataSourceFact::moduleType).containsExactly(TechnicalDataModuleType.AUXILIARY);
    when(propertyTable.findProductProperty("BODY", year, "COMMERCIAL")).thenThrow(new IllegalStateException("offline"));
    assertThat(publicSources.checkDataSources(context, java.util.Set.of(TechnicalDataModuleType.PROFILE)))
        .singleElement().extracting(TechnicalDataSourceFact::availability).isEqualTo(TechnicalDataAvailability.ERROR);
    verify(propertyTable, never()).findProductProperty(eq("PRODUCT"), anyInt(), anyString());
  }

  @Test void formalCheckReusesOnlyTheCompleteOaBatchForTheSameRevision() {
    var metadata = new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(), "test");
    com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(metadata, PricePrepareItem.class);
    com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(metadata, PricePrepareBatch.class);
    var batches = mock(com.sanhua.marketingcost.mapper.PricePrepareBatchMapper.class);
    var items = mock(com.sanhua.marketingcost.mapper.PricePrepareItemMapper.class);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "preparedBatches", batches);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "preparedItems", items);
    workspace.setCurrentPrepareNo("PPR-1");
    var batch = new PricePrepareBatch();
    batch.setPrepareNo("PPR-1");
    batch.setOaNo(context.oaNo());
    batch.setOaFormItemId(context.oaFormItemId());
    batch.setTopProductCode(context.productCode());
    batch.setBusinessUnitType(context.businessUnitType());
    batch.setPeriodMonth(context.accountingMonth());
    batch.setScenarioType("OA_LOCKED");
    batch.setSourceRevision("current");
    batch.setStatus("SUCCESS");
    batch.setGapCount(0);
    batch.setTotalCount(1);
    var item = new PricePrepareItem();
    item.setStatus("READY");
    item.setMaterialCode("M-1");
    item.setUnitPrice(BigDecimal.ONE);
    when(batches.selectOne(any())).thenReturn(batch);
    when(items.selectList(any())).thenReturn(List.of(item));

    var checked = service.check(context, workspace, "PPR-1", "current");
    assertThat(checked.facts()).filteredOn(fact -> fact.moduleType() == TechnicalDataModuleType.PRICE)
        .extracting(TechnicalDataSourceFact::reasonCode).containsExactly("PRICE_SOURCE_AVAILABLE");
    verify(prices, never()).calculate(any());

    service.check(context, workspace, "PPR-1", "stale");
    verify(prices).calculate(any());
  }

  @Test void groupedPreviewSharesOneOriginalBomAndPreservesEveryModuleFact() {
    var types = java.util.EnumSet.complementOf(java.util.EnumSet.of(TechnicalDataModuleType.PRICE));
    for (var original : List.of(CurrentU9BomResult.available("U9", "V1", "BOM-1", 2),
        CurrentU9BomResult.notFound("无原始 BOM"), CurrentU9BomResult.timeout("超时"))) {
      when(u9.preview(context)).thenReturn(original);
      clearInvocations(u9);
      var individual = types.stream().flatMap(type ->
          publicSources.previewDataSources(context, java.util.Set.of(type)).stream()).toList();
      verify(u9, times(6)).preview(context);
      clearInvocations(u9);
      assertThat(publicSources.previewDataSources(context, types)).containsExactlyInAnyOrderElementsOf(individual);
      verify(u9).preview(context);
      verify(u9, never()).read(any());
    }
  }

  @Test void monthlyRepriceUsesChosenPriorDrawingAndChecksSourcesOnlyOnce() {
    var version = new QuoteBomSupplementVersion();
    version.setId(41L); version.setOaFormItemId(2L); version.setQuoteProductCode("PRODUCT");
    version.setMaterialOrgCode("211"); version.setVersionStatus("APPROVED"); version.setActiveFlag(1);
    version.setPeriodMonth("2026-08"); version.setReuseValidUntil(LocalDate.of(2027,1,31));
    version.setCompositionFingerprint("composition-41");
    when(versions.selectById(41L)).thenReturn(version);
    var form = new OaForm(); form.setId(1L); form.setOaNo("OA-1"); form.setBusinessUnitType("COMMERCIAL");
    var item = new OaFormItem(); item.setId(2L); item.setOaFormId(1L);
    var input = new com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomService.Input(form,item,
        new com.sanhua.marketingcost.service.ingest.QuoteBomContext("2026-09","PRODUCT",
            new com.sanhua.marketingcost.service.ingest.ResolvedCustomerKey("CUSTOMER",
                com.sanhua.marketingcost.service.ingest.ResolvedCustomerKey.Source.OA_HEADER_CUSTOMER,null),
            "",context.organization()));
    var bom = new QuoteBomStatus(); bom.setSyncRecordId(50L); bom.setCostPeriodMonth("2026-09");
    bom.setBomSource("ELECTRONIC_DRAWING_BOM"); bom.setSyncBatchId("SUPPLEMENT_VERSION:41");
    var calculation = new com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation(
        "MRP1130-test", "a".repeat(64),input,bom,context.scanAt());
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("no U9"));
    when(manufacturing.inspect(any())).thenReturn(new TechnicalDataManufacturingSourceQuery.Assessment(
        41L,"2026-08","verified",List.of(),null));
    var parent=new QuoteBomSupplementDetail(); parent.setMaterialCode("MAKE");parent.setShapeAttr("制造件");parent.setLevel(1);parent.setPath("/PRODUCT/MAKE/");
    var child=new QuoteBomSupplementDetail(); child.setMaterialCode("RAW");child.setParentCode("MAKE");child.setLevel(2);child.setPath("/PRODUCT/MAKE/RAW/");
    when(savedDetails.selectList(any())).thenReturn(List.of(parent,child));
    scope.use(calculation, () -> {
      for(int i=0;i<3;i++) {
        var facts=publicSources.checkDataSources(context);
        assertThat(facts).filteredOn(row -> row.moduleType()==TechnicalDataModuleType.MANUFACTURING)
            .allSatisfy(row -> assertThat(row.availability()).as(row.reason()).isEqualTo(TechnicalDataAvailability.AVAILABLE));
      }
      return null;
    });
    verifyNoInteractions(u9,drawings);
    verify(versions,times(1)).selectById(41L);
    verifyNoInteractions(manufacturing,drawingSources);
    verify(savedDetails,times(1)).selectList(any());
    when(savedDetails.selectList(any())).thenReturn(List.of(parent));
    scope.use(calculation, () -> {
      assertThat(publicSources.checkDataSources(context)).filteredOn(row -> row.moduleType()==TechnicalDataModuleType.MANUFACTURING)
          .allSatisfy(row -> assertThat(row.availability()).isEqualTo(TechnicalDataAvailability.MISSING));
      return null;
    });
  }

  @Test void pendingSalaryDoesNotReadBomManufacturingPackagingOrRunAnyPriceCalculation() {
    var result = service.preview(context, workspace, java.util.Set.of(TechnicalDataModuleType.SALARY));
    assertThat(result.facts()).extracting(TechnicalDataSourceFact::moduleType).containsExactly(TechnicalDataModuleType.SALARY);
    verifyNoInteractions(u9, drawings, manufacturing, packaging, netLoss, prices);
    verify(salary).read(anyString(), anyInt(), anyString());
  }

  @Test void readOnlyPendingAndCostInputChecksUseTheU9Preview() {
    when(masters.selectActiveProductAttr("PRODUCT", "211")).thenReturn("101");
    when(u9.read(any())).thenThrow(new IllegalStateException("U9 snapshot locking in a read-only transaction"));
    when(u9.preview(context)).thenReturn(CurrentU9BomResult.available("U9", "V1", "BOM-1", 2));
    var selected = java.util.Set.of(TechnicalDataModuleType.PROFILE);
    org.springframework.transaction.support.TransactionSynchronizationManager.setCurrentTransactionReadOnly(true);
    try {
      var pending = service.preview(context, workspace, selected).facts();
      assertThat(pending).extracting(TechnicalDataSourceFact::availability)
          .containsExactly(TechnicalDataAvailability.AVAILABLE);
      assertThat(publicSources.checkDataSources(context)).filteredOn(row -> row.moduleType() == TechnicalDataModuleType.PROFILE)
          .extracting(TechnicalDataSourceFact::availability).containsExactly(TechnicalDataAvailability.AVAILABLE);
      verify(u9, never()).read(any());
    } finally {
      org.springframework.transaction.support.TransactionSynchronizationManager.setCurrentTransactionReadOnly(false);
    }
  }

  @Test void modelOnlyPropertyCheckUsesAgreedCoefficientsAndPromptsForMissingOrConflictingData() {
    var model = "MODEL";
    var code = com.sanhua.marketingcost.util.QuoteProductIdentityUtils.resolveCostingCode(null, model, null);
    var modelOnly = new QuoteBomReadContext(1L, 2L, "OA-1", "2026-09", "COMMERCIAL", code,
        "产品", "SPEC", model, "210", "211", context.bomEffectiveDate(), context.scanAt());
    assertThat(productMaterials.profile(modelOnly).reason()).contains("请补录产品属性对照表");
    var standard = new com.sanhua.marketingcost.entity.ProductProperty();
    standard.setId(1L);
    standard.setProductAttr("标准品");
    var nonstandard = new com.sanhua.marketingcost.entity.ProductProperty();
    nonstandard.setId(2L);
    nonstandard.setProductAttr("非标品");
    when(propertyTable.findProductPropertiesByModel(eq(model), anyInt(), eq("COMMERCIAL")))
        .thenReturn(List.of(standard, nonstandard));
    when(propertyTable.findProductPropertyCoefficient(eq("标准品"), anyInt(), eq("COMMERCIAL")))
        .thenReturn(java.math.BigDecimal.ONE);
    when(propertyTable.findProductPropertyCoefficient(eq("非标品"), anyInt(), eq("COMMERCIAL")))
        .thenReturn(new java.math.BigDecimal("1.05"));
    assertThat(productMaterials.profile(modelOnly).reason()).contains("系数不一致", "请补录产品属性对照表");
    when(propertyTable.findProductPropertyCoefficient(eq("非标品"), anyInt(), eq("COMMERCIAL")))
        .thenReturn(new java.math.BigDecimal("1.00"));
    assertThat(productMaterials.profile(modelOnly).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    when(propertyTable.findProductPropertyCoefficient(eq("非标品"), anyInt(), eq("COMMERCIAL")))
        .thenReturn(new java.math.BigDecimal("1.05"));
    nonstandard.setEstimatedAnnualUsageWan(java.math.BigDecimal.TEN);
    assertThat(productMaterials.profile(modelOnly).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    when(masters.selectActiveBareCode("PRODUCT", "211")).thenReturn("BODY");
    assertThat(productMaterials.profile(context).reason()).contains("按型号 MODEL 匹配");
    nonstandard.setEstimatedAnnualUsageWan(new BigDecimal("9.99"));
    assertThat(productMaterials.profile(context).reason()).contains("系数不一致");
  }

  @Test void u9SuppliesMissingProfileByCodeOrExactModelAndConflictingModelsNeedReview() {
    when(masters.selectActiveProductAttr("PRODUCT", "211")).thenReturn("102", null);
    assertThat(productMaterials.profile(context).reason()).contains("U9", "非标品", "PRODUCT");
    var standard = new com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.ModelAttribute("MODEL", "211", "101");
    var nonstandard = new com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.ModelAttribute("MODEL", "211", "102");
    when(masters.selectModelAttributes(anyList())).thenReturn(List.of(standard), List.of(standard, nonstandard));
    assertThat(productMaterials.profile(context).reason()).contains("U9", "标准品", "MODEL");
    var conflict = productMaterials.profile(context);
    assertThat(conflict.availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(conflict.reason()).contains("U9", "不一致");
  }

  @Test void productProfileStopsAtTheFirstMaintainedCodeEvenWhenOtherCandidatesDisagree() {
    when(masters.selectActiveBareCode("PRODUCT", "211")).thenReturn(" BODY ");
    var finished = new ProductProperty();
    finished.setProductAttr("非标品");
    when(propertyTable.findProductProperty(eq("PRODUCT"), anyInt(), eq("COMMERCIAL"))).thenReturn(finished);
    assertThat(productMaterials.profile(context).reason()).contains("非标品");
    var bare = new ProductProperty();
    bare.setProductAttr("标准品");
    when(propertyTable.findProductProperty(eq("BODY"), anyInt(), eq("COMMERCIAL"))).thenReturn(bare);
    assertThat(productMaterials.profile(context).reason()).contains("标准品");
    verify(propertyTable, times(1)).findProductProperty(eq("PRODUCT"), anyInt(), eq("COMMERCIAL"));
    verify(propertyTable, never()).findProductPropertiesByModel(anyString(), anyInt(), anyString());
  }

  @Test void pendingPriceStillUsesTheActualCalculatorAndDoesNotPretendMissingPriceWasResolved() {
    when(prices.calculateForTechnical(any())).thenReturn(priceResult(List.of(), "READY"));
    var result = service.preview(context, workspace, java.util.Set.of(TechnicalDataModuleType.PRICE));
    assertThat(result.facts()).extracting(TechnicalDataSourceFact::moduleType).containsExactly(TechnicalDataModuleType.PRICE);
    verify(prices).calculateForTechnical(any());
    verify(prices, never()).calculate(any());
    verifyNoInteractions(u9, drawings, manufacturing, packaging, salary, netLoss);
  }

  @Test void partialSourceReadDoesNotPoisonTheSubsequentFullSourceFacts() {
    publicSources.checkDataSources(context, java.util.Set.of(TechnicalDataModuleType.SALARY));
    var full = publicSources.checkDataSources(context);
    assertThat(full).extracting(TechnicalDataSourceFact::moduleType).contains(TechnicalDataModuleType.PROFILE,
        TechnicalDataModuleType.DRAWING_BOM, TechnicalDataModuleType.PACKAGE, TechnicalDataModuleType.MANUFACTURING,
        TechnicalDataModuleType.NET_LOSS, TechnicalDataModuleType.SALARY);
    verify(u9).read(context);
  }

  @Test void noOriginalBomRequiresProductDrawingAuxiliaryAndSolderEvenWhenReferenceDataExists() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    when(salary.read(anyString(), anyInt(), anyString())).thenReturn(List.of(
        wage(1,"SALARY_DIRECT","2.5"), wage(2,"SALARY_INDIRECT","0.08")));
    var requirements = new TechnicalDataModuleRequirementEvaluator().evaluate(service.check(context, workspace).facts());
    assertThat(requirements).filteredOn(TechnicalDataModuleRequirement::required)
        .extracting(TechnicalDataModuleRequirement::moduleType).containsExactly("PROFILE","DRAWING_BOM","AUXILIARY","SOLDER");
    assertThat(requirements).filteredOn(row -> row.moduleType().equals("PACKAGE")).extracting(TechnicalDataModuleRequirement::availability)
        .containsExactly(TechnicalDataAvailability.UNCONFIRMED);
  }

  @Test void u9FailuresAndEmptyResponsesNeverCreateMissingBomTasks() {
    for (var result : new CurrentU9BomResult[]{CurrentU9BomResult.timeout("超时"),CurrentU9BomResult.organizationMismatch("组织不同"),null}) {
      when(u9.read(any())).thenReturn(result);
      assertThat(service.check(context,workspace).facts()).filteredOn(row -> row.moduleType()==TechnicalDataModuleType.PROFILE)
          .extracting(TechnicalDataSourceFact::availability).containsExactly(TechnicalDataAvailability.ERROR);
    }
  }

  @Test void composedDrawingWithoutU9IsAvailableAndDoesNotHideOtherSupplementGaps() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    for (String stage : List.of(ElectronicDrawingWorkflowStage.COMPOSED, ElectronicDrawingWorkflowStage.PUBLISHED)) {
      when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenReturn(drawing(stage, 41L, "composition-41"));
      var requirements = new TechnicalDataModuleRequirementEvaluator().evaluate(service.check(context, workspace).facts());
      assertThat(requirements).filteredOn(row -> row.moduleType().equals("DRAWING_BOM"))
          .allSatisfy(row -> {
            assertThat(row.required()).isFalse();
            assertThat(row.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
            assertThat(row.sourceReference()).contains("41", "composition-41");
          });
      assertThat(requirements).filteredOn(TechnicalDataModuleRequirement::required)
          .extracting(TechnicalDataModuleRequirement::moduleType).contains("PROFILE", "AUXILIARY", "SOLDER");
    }
  }

  @Test void receivedDrawingExistsBeforeMatchingOrCompositionAndManufacturingGapsRemainRequired() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    when(manufacturing.inspect(any())).thenReturn(new TechnicalDataManufacturingSourceQuery.Assessment(
        41L, "2026-09", "raw-gap", List.of(new TechnicalDataManufacturingSourceQuery.Node(
            221L, "G1:R4", "G1:R2", "接管", "T-JG-0478", "TP2 Y2 Φ6×1.0", BigDecimal.ONE,
            null, null, "9990000051108", TechnicalDataManufacturingSourceQuery.State.MISSING_RAW,
            "缺少原材料关系", List.of())), null));
    workspace.setCurrentBomBuildBatchId(null);
    for (String stage : List.of(ElectronicDrawingWorkflowStage.RECEIVED, ElectronicDrawingWorkflowStage.MAPPING_PENDING,
        ElectronicDrawingWorkflowStage.VALIDATION_FAILED, ElectronicDrawingWorkflowStage.COMPOSED)) {
      when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenReturn(drawing(stage, 41L, null));
      var requirements = new TechnicalDataModuleRequirementEvaluator().evaluate(service.check(context, workspace).facts());
      assertThat(requirements).filteredOn(row -> row.moduleType().equals("DRAWING_BOM"))
          .allSatisfy(row -> {
            assertThat(row.required()).isFalse();
            assertThat(row.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
            assertThat(row.reasonCode()).isEqualTo("DRAWING_SOURCE_AVAILABLE");
          });
      assertThat(requirements).filteredOn(row -> row.moduleType().equals("MANUFACTURING"))
          .allSatisfy(row -> {
            assertThat(row.required()).isTrue();
            assertThat(row.reasonCode()).isEqualTo("MANUFACTURING_RAW_MISSING");
          });
      assertThat(requirements).filteredOn(row -> row.moduleType().equals("PRICE"))
          .extracting(TechnicalDataModuleRequirement::reasonCode).containsExactly("PRICE_BOM_NOT_READY");
    }
    verifyNoInteractions(prices);
  }

  @Test void manufacturingWaitForFinanceIsDistinctFromAFailedLowerLevelRead() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09"))
        .thenReturn(drawing(ElectronicDrawingWorkflowStage.COMPOSED, 41L, "composition-41"));
    var waiting = new TechnicalDataManufacturingSourceQuery.Node(
        166L, "G1:R5", "G1:R4", "烧结基座", "YCQB02-022004", null, BigDecimal.ONE,
        null, null, null, TechnicalDataManufacturingSourceQuery.State.WAIT_FINANCE,
        "待财务确认 U9 料号", List.of());
    when(manufacturing.inspect(any())).thenReturn(new TechnicalDataManufacturingSourceQuery.Assessment(
        41L, "2026-09", "waiting", List.of(waiting), null));
    var waitFact = fact(TechnicalDataModuleType.MANUFACTURING);
    assertThat(waitFact.availability()).isEqualTo(TechnicalDataAvailability.UNCONFIRMED);
    assertThat(waitFact.reasonCode()).isEqualTo("MANUFACTURING_WAIT_FINANCE");

    when(manufacturing.inspect(any())).thenReturn(new TechnicalDataManufacturingSourceQuery.Assessment(
        41L, "2026-09", "failed", List.of(waiting), "U9 下级读取失败"));
    assertThat(fact(TechnicalDataModuleType.MANUFACTURING).reasonCode()).isEqualTo("MANUFACTURING_WAIT_SOURCE");
  }

  @Test void publicationAdapterReadyStatusIsAvailableWithPersistedPublishedStage() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    var published = new ElectronicDrawingWorkContext(2L, 1, 3L, 41L, 1L, 2L, "TASK", "OA-1", "PRODUCT", null,
        "产品", "SPEC", "MODEL", null, "FULL_BOM", "2026-09", "210", "211", "COMMERCIAL", "210",
        true, true, "READY_FOR_COSTING", "PUBLISHED", null, null, "composition-41");
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenReturn(published);
    assertThat(published.published()).isTrue();
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);

    // Having source details does not require the adapter to declare a published, calculable BOM.
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenReturn(drawing("PUBLISHED", 41L, "old-fingerprint"));
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
  }

  @Test void missingDrawingStillRequiresSupplementAndLookupFailureIsAnError() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenReturn(drawing(null, null, null));
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09")).thenThrow(new IllegalStateException("database failure"));
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  @Test void emptyDrawingVersionCannotClaimTheDetailsExistEvenWithAnOldCompositionFingerprint() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09"))
        .thenReturn(drawing(ElectronicDrawingWorkflowStage.COMPOSED, 41L, "old-fingerprint"));
    when(drawingSources.findByVersionId(41L)).thenReturn(List.of());
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).reason()).contains("没有明细");
    when(drawingSources.findByVersionId(41L)).thenThrow(new IllegalStateException("source lookup failure"));
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  @Test void readyDrawingDoesNotBypassExistingTechnicalAssignmentApproval() {
    when(u9.read(any())).thenReturn(CurrentU9BomResult.notFound("无原始 BOM"));
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("DRAWING_BOM")))
        .thenReturn(new TechnicalDataSharedModuleRepository.Owner(8L, 7L, 6L, 2L, "PRODUCT", "DRAWING_BOM",
            "IN_PROGRESS", "READY", 9L, "技术员", 10L, "DRAFT", "COMMERCIAL", "210", "2026-09"));
    when(drawings.load(2L, "COMMERCIAL", "210", "2026-09"))
        .thenReturn(drawing(ElectronicDrawingWorkflowStage.COMPOSED, 41L, "composition-41"));
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
  }

  @Test void publicU9RemainsFirstAndDrawingCannotMaskAnUnknownU9Result() {
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    when(u9.read(any())).thenReturn(CurrentU9BomResult.timeout("U9 查询超时"));
    assertThat(fact(TechnicalDataModuleType.DRAWING_BOM).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
    verifyNoInteractions(drawings);
  }

  private ElectronicDrawingWorkContext drawing(String stage, Long sourceId, String fingerprint) {
    return new ElectronicDrawingWorkContext(2L, 1, 3L, sourceId, 1L, 2L, "TASK", "OA-1", "PRODUCT", null,
        "产品", "SPEC", "MODEL", null, "FULL_BOM", "2026-09", "210", "211", "COMMERCIAL", "210",
        true, true, "NEED_TECH", stage, null, null, fingerprint);
  }

  @Test void directWageEvenZeroIsRequiredAndIndirectAloneDoesNotCompleteSalary() {
    var direct = wage(1,"SALARY_DIRECT","0");
    var indirect = wage(2,"SALARY_INDIRECT","3");
    when(salary.read("PRODUCT",2026,"COMMERCIAL"))
        .thenReturn(List.of(), List.of(indirect), List.of(direct), List.of(direct,indirect));
    assertThat(fact(TechnicalDataModuleType.SALARY).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    var missing = fact(TechnicalDataModuleType.SALARY);
    assertThat(missing.availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(missing.reason()).contains("直接人工");
    assertThat(missing.sourceReference()).contains("SALARY_INDIRECT");
    assertThat(fact(TechnicalDataModuleType.SALARY).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    assertThat(fact(TechnicalDataModuleType.SALARY).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
  }

  @Test void ordinarySolderUsesAllDescendantsAndDistinguishesMissingClassFromBadUsage() {
    var child = new BomRawHierarchy();
    child.setPriceOrgCode("210"); child.setMaterialCode("W"); child.setLevel(3); child.setMaterialCategory1("181811435");
    child.setMaterialName("焊丝"); child.setQtyPerTop(BigDecimal.ONE); child.setFrozenPricingUnit("g");
    when(monthly.readU9(context,"BOM-1",null)).thenReturn(List.of(child));
    assertThat(fact(TechnicalDataModuleType.SOLDER).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    child.setMaterialCategory1("181811432"); child.setMaterialName("线材");
    assertThat(fact(TechnicalDataModuleType.SOLDER).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    child.setQtyPerTop(null);
    assertThat(fact(TechnicalDataModuleType.SOLDER).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
    child.setQtyPerTop(BigDecimal.ONE);
    when(monthly.readU9(context,"BOM-1",null)).thenReturn(List.of(child,child));
    assertThat(fact(TechnicalDataModuleType.SOLDER).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
  }


  @Test void salaryReadFailureCannotCreateTechnicalSalarySupplement() {
    when(salary.read(anyString(),anyInt(),anyString())).thenThrow(new IllegalStateException("source unavailable"));
    assertThat(new TechnicalDataModuleRequirementEvaluator().evaluate(service.check(context, workspace).facts()))
        .filteredOn(row -> row.moduleType().equals("SALARY"))
        .allSatisfy(row -> {
          assertThat(row.required()).isFalse();
          assertThat(row.availability()).isEqualTo(TechnicalDataAvailability.ERROR);
        });
  }

  @Test void completeBomWithoutAnyPropertyStillPromptsForClassification() {
    var missing = service.check(context, workspace).facts();
    assertThat(missing).filteredOn(row -> row.moduleType() == TechnicalDataModuleType.PROFILE)
        .singleElement().satisfies(row -> {
          assertThat(row.availability()).isEqualTo(TechnicalDataAvailability.MISSING);
          assertThat(row.reason()).contains("请补录产品属性对照表");
        });
    when(masters.selectActiveProductAttr("PRODUCT", "211")).thenReturn("102");
    assertThat(service.check(context, workspace).facts()).filteredOn(row -> row.moduleType() == TechnicalDataModuleType.PROFILE)
        .singleElement().extracting(TechnicalDataSourceFact::availability).isEqualTo(TechnicalDataAvailability.AVAILABLE);
  }

  @Test void ordinaryU9NeedsAuxiliaryAndSalaryWhenBothEffectiveSourcesAreMissing() {
    when(masters.selectActiveProductAttr("PRODUCT", "211")).thenReturn("101");
    var facts = service.check(context, workspace).facts();
    assertThat(facts).filteredOn(row -> row.availability() == TechnicalDataAvailability.MISSING)
        .extracting(TechnicalDataSourceFact::moduleType)
        .containsExactlyInAnyOrder(TechnicalDataModuleType.AUXILIARY, TechnicalDataModuleType.SALARY);
    assertThat(facts).filteredOn(row -> row.moduleType() == TechnicalDataModuleType.SOLDER)
        .singleElement().extracting(TechnicalDataSourceFact::reasonCode).isEqualTo("BOM_SOLDER_AVAILABLE");
    assertThat(TechnicalDataProductMaterialCheck.separateMaterials(facts)).isTrue();
    when(salary.read(anyString(), anyInt(), anyString())).thenReturn(List.of(wage(1,"SALARY_DIRECT","1")));
    assertThat(service.check(context, workspace).facts()).filteredOn(row -> row.availability() == TechnicalDataAvailability.MISSING)
        .extracting(TechnicalDataSourceFact::moduleType).containsExactly(TechnicalDataModuleType.AUXILIARY);
  }

  @Test void effectiveZeroAuxiliaryLeavesOnlySalaryGapForOrdinaryU9() {
    when(masters.selectActiveProductAttr("PRODUCT", "211")).thenReturn("101");
    var cost = new com.sanhua.marketingcost.dto.AuxCostItemDto();
    cost.setAuxSubjectCode("0201");
    cost.setAuxSubjectName("工艺辅料");
    cost.setUnitPrice(BigDecimal.ZERO);
    when(auxiliary.selectEffectiveAuxCostItems(2026, List.of("PRODUCT"), "COMMERCIAL", "2026-09"))
        .thenReturn(List.of(cost));
    when(salary.read(anyString(),anyInt(),anyString())).thenReturn(List.of());
    assertThat(service.check(context,workspace).facts()).filteredOn(row -> row.availability()==TechnicalDataAvailability.MISSING)
        .extracting(TechnicalDataSourceFact::moduleType).containsExactly(TechnicalDataModuleType.SALARY);
  }

  @Test void duplicateWageTypeAndInvalidMoneyRemainErrors() {
    for (var values : List.of(List.of(wage(1,"SALARY_DIRECT","-1")),List.of(wage(1,"SALARY_DIRECT","1"),wage(2,"SALARY_DIRECT","2")))) {
      when(salary.read(anyString(),anyInt(),anyString())).thenReturn(values);
      assertThat(fact(TechnicalDataModuleType.SALARY).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
    }
  }

  @Test void existingCandidatePriceIsAvailableAndUsesExactProductMonthScope() {
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    var request = org.mockito.ArgumentCaptor.forClass(PricePrepareGenerateRequest.class);
    verify(prices).calculate(request.capture());
    assertThat(request.getValue().getOaFormItemId()).isEqualTo(2L);
    assertThat(request.getValue().getPeriodMonth()).isEqualTo("2026-09");
    assertThat(request.getValue().getBusinessUnitType()).isEqualTo("COMMERCIAL");
  }

  @Test void genuineMissingPriceDiffersFromConflictOrCalculationFailure() {
    PricePrepareGap gap = new PricePrepareGap(); gap.setGapType("MISSING_PRICE"); gap.setGapMaterialCode("X");
    when(prices.calculate(any())).thenReturn(priceResult(List.of(gap),"MISSING_PRICE"));
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    gap.setReasonCode("PRICE_SOURCE_CONFLICT");
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.UNCONFIRMED);
    when(prices.calculate(any())).thenReturn(priceResult(List.of(gap),"FAILED"));
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  @Test void unknownMaterialBasisDoesNotRunOrPretendPriceLookup() {
    workspace.setCurrentBomBuildBatchId(null);
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.UNCONFIRMED);
    verifyNoInteractions(prices);
  }

  @Test void confirmedMissingPriceSurvivesOtherMaterialsStructureAndSupplierFailures() {
    var missing = new PricePrepareGap(); missing.setGapMaterialCode("301021669");
    missing.setGapType("MISSING_PRICE"); missing.setReasonCode("MISSING");
    var weight = new PricePrepareGap(); weight.setGapMaterialCode("301240292");
    weight.setGapType("MISSING_STRUCTURE"); weight.setMessage("缺制造件净重");
    var supplier = new PricePrepareGap(); supplier.setGapMaterialCode("301200309");
    supplier.setGapType("PRICE_SOURCE_ERROR"); supplier.setReasonCode("RAW_PRICE_ERROR");
    supplier.setMessage("有效报价对应供应商已明确退出供货");
    when(prices.calculate(any())).thenReturn(priceResult(List.of(weight,supplier,missing),"MISSING_PRICE"));
    var price = fact(TechnicalDataModuleType.PRICE);
    assertThat(price.availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(price.reason()).contains("1 项");
    assertThat(new TechnicalDataModuleRequirementEvaluator().evaluate(List.of(price)))
        .filteredOn(TechnicalDataModuleRequirement::required).extracting(TechnicalDataModuleRequirement::moduleType)
        .containsExactly("PRICE");
    when(prices.calculate(any())).thenReturn(priceResult(List.of(weight,supplier),"MISSING_PRICE"));
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.UNCONFIRMED);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"WAITING","INVALID_INPUT","INVALID_SOURCE","SOURCE_CONFLICT"})
  void aPriceLookupBlockDoesNotBecomeTechnicalMissingPrice(String reason) {
    var blocked=new PricePrepareGap();blocked.setGapMaterialCode("SUPPLIER");
    blocked.setGapType("MISSING_PRICE");blocked.setReasonCode(reason);
    when(prices.calculate(any())).thenReturn(priceResult(List.of(blocked),"MISSING_PRICE"));
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.UNCONFIRMED);
  }

  @Test void originalTechnicalBlockEscapesJoinedTransactionInsteadOfBecomingUnexpectedRollback() throws Exception {
    var failure = new com.sanhua.marketingcost.service.EffectiveTechnicalDataException(
        "TECH_DATA_TASK_NOT_SUBMITTED", 2L, "2026-09", List.of("SOLDER"), "原补录尚未全部提交：焊料");
    when(prices.calculate(any())).thenThrow(failure);
    var connection = mock(java.sql.Connection.class);
    when(connection.getAutoCommit()).thenReturn(true);
    var dataSource = mock(javax.sql.DataSource.class);
    when(dataSource.getConnection()).thenReturn(connection);
    var manager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource);
    var attributes = new org.springframework.transaction.interceptor.NameMatchTransactionAttributeSource();
    attributes.addTransactionalMethod("calculate", new org.springframework.transaction.interceptor.DefaultTransactionAttribute());
    var factory = new org.springframework.aop.framework.ProxyFactory(prices);
    factory.addAdvice(new org.springframework.transaction.interceptor.TransactionInterceptor(manager, attributes));
    var checked = new TechnicalDataSourceCheckService(publicSources, (PricePrepareService) factory.getProxy(),
        codec, mock(QuoteTechnicalDataRepository.class), mock(TechnicalDataPriceRequirements.class), mock(TechnicalDataPriceOwnership.class));

    assertThatThrownBy(() -> new org.springframework.transaction.support.TransactionTemplate(manager)
        .execute(status -> checked.check(context, workspace))).isSameAs(failure);
    verify(connection).rollback();
    verify(connection, never()).commit();
  }

  @Test void historicalTypeGapStillChecksPricesWithDefaultPriority() {
    workspace.setWorkspaceStatus("WAIT_PRICE_TYPE");
    assertThat(fact(TechnicalDataModuleType.PRICE).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    verify(prices).calculate(any());
  }

  @Test void netLossPublicZeroPositiveAndMissingAreIndependentOfBomWhileInvalidRatesRemainErrors() {
    var positive = new com.sanhua.marketingcost.service.NetLossRateQuery.Source("AVAILABLE", "NET_LOSS_SOURCE_AVAILABLE", "已有公共费率",
        1L, "PRODUCT", "产品", "MODEL", "BARE", "211", 2026, "COMMERCIAL", 2L, new BigDecimal("0.003"));
    when(netLoss.lookup("PRODUCT", "MODEL", "211", 2026, "COMMERCIAL")).thenReturn(positive);
    assertThat(fact(TechnicalDataModuleType.NET_LOSS).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    var zero = new com.sanhua.marketingcost.service.NetLossRateQuery.Source("AVAILABLE", "NET_LOSS_SOURCE_AVAILABLE", "已有公共费率",
        1L, "PRODUCT", "产品", "MODEL", "BARE", "211", 2026, "COMMERCIAL", 2L, BigDecimal.ZERO);
    when(netLoss.lookup("PRODUCT", "MODEL", "211", 2026, "COMMERCIAL")).thenReturn(zero);
    assertThat(fact(TechnicalDataModuleType.NET_LOSS).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    var invalid = new com.sanhua.marketingcost.service.NetLossRateQuery.Source("ERROR", "NET_LOSS_RATE_INVALID", "公共费率无效",
        1L, "PRODUCT", "产品", "MODEL", "BARE", "211", 2026, "COMMERCIAL", 2L, new BigDecimal("-0.003"));
    when(netLoss.lookup("PRODUCT", "MODEL", "211", 2026, "COMMERCIAL")).thenReturn(invalid);
    assertThat(fact(TechnicalDataModuleType.NET_LOSS).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
    var missing = new com.sanhua.marketingcost.service.NetLossRateQuery.Source("MISSING", "NET_LOSS_BARE_MISSING", "没有裸品",
        1L, "PRODUCT", "产品", "MODEL", null, "211", 2026, "COMMERCIAL", null, null);
    when(netLoss.lookup("PRODUCT", "MODEL", "211", 2026, "COMMERCIAL")).thenReturn(missing);
    assertThat(fact(TechnicalDataModuleType.NET_LOSS).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    when(netLoss.lookup("PRODUCT", "MODEL", "211", 2026, "COMMERCIAL")).thenThrow(new IllegalStateException("SQL unavailable"));
    assertThat(fact(TechnicalDataModuleType.NET_LOSS).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  private TechnicalDataSourceFact fact(TechnicalDataModuleType type) {
    return service.check(context, workspace).facts().stream().filter(row -> row.moduleType()==type).findFirst().orElseThrow();
  }
  private CmsCostSourceEffective wage(long id,String type,String amount) {
    var row=new CmsCostSourceEffective();row.setId(id);row.setSourceType(type);row.setAmountYuan(new BigDecimal(amount));row.setPeriod("2026-01");return row;
  }
  private PricePrepareCalculationResult priceResult(List<PricePrepareGap> gaps,String status) {
    var result=new PricePrepareCalculationResult();var summary=new PricePrepareGenerateResult();summary.setStatus(gaps.isEmpty()?"SUCCESS":"PARTIAL");result.setSummary(summary);
    var item=new PricePrepareItem();item.setMaterialCode("X");item.setUnitPrice(new BigDecimal("12"));item.setPriceSource("FIXED");item.setStatus(status);
    result.setItems(List.of(item));result.setGaps(gaps);return result;
  }
}
