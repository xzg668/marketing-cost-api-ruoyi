package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirement;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.ElectronicDrawingSourceNodeMapper;
import com.sanhua.marketingcost.mapper.BomCostingRowMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.impl.MakePartMaterialPriceResolveServiceImpl;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceScope;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Problem;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSessions;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class TechnicalDataPriceRequirementsTest {
  private final PricePrepareService preparation = mock(PricePrepareService.class);
  private final MakePartMaterialPriceResolveService prices = mock(MakePartMaterialPriceResolveService.class);
  private final MaterialMasterRawMapper materials = mock(MaterialMasterRawMapper.class);
  private final QuoteTechnicalDataRepository repository = mock(QuoteTechnicalDataRepository.class);
  private final TechnicalDataTaskRepository tasks = mock(TechnicalDataTaskRepository.class);
  private final TechnicalDataVersionContentCodec content = mock(TechnicalDataVersionContentCodec.class);
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final TechnicalDataPriceOwnership ownership = mock(TechnicalDataPriceOwnership.class);
  private final ElectronicDrawingSourceNodeMapper drawingNodes = mock(ElectronicDrawingSourceNodeMapper.class);
  private final BomCostingRowMapper costingRows = mock(BomCostingRowMapper.class);
  private final TechnicalDataPriceRequirements service = new TechnicalDataPriceRequirements(preparation, prices, materials,
      repository, tasks, content, new OaMessageCodec(new ObjectMapper().findAndRegisterModules()), jdbc, ownership, drawingNodes, costingRows);
  private final QuoteTechTask task = new QuoteTechTask();
  private final QuoteTechProduct product = new QuoteTechProduct();
  private final QuoteTechDataVersion draft = new QuoteTechDataVersion();

  @BeforeEach void setup() {
    task.setId(1L); task.setApplicableOrgCode("210"); task.setBusinessUnitType("COMMERCIAL"); task.setOaNo("OA");
    product.setId(2L); product.setAccountingMonth("2026-09"); draft.setId(3L); draft.setProductId(2L);
    when(repository.findVersion(3L)).thenReturn(Optional.of(draft));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL"))).thenAnswer(call -> {
      var master = new MaterialMasterRaw(); master.setMaterialCode(((List<String>)call.getArgument(0)).getFirst());
      master.setMaterialName("料件"); master.setUnit("只"); return List.of(master);
    });
    when(prices.calculateMaterialUnitPrice(anyString(),eq("2026-09"),any(),any(),eq("OA"),eq("COMMERCIAL"),any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenAnswer(call -> MakePartMaterialPriceResolveResult.miss(call.getArgument(0),"MISSING_PRICE","缺价",null));
  }

  @Test void supplementalSolderUsesTheSettlementSpecificationAtSaveAndBeforeCosting() {
    String code = "301020037";
    var material = new MaterialMasterRaw();
    material.setMaterialCode(code);
    material.setMaterialSpec("CD521 Φ6.25×0.6-B");
    material.setUnit("千克");
    when(materials.selectByLatestBatchAndCodes(List.of(code), null, "COMMERCIAL")).thenReturn(List.of(material));
    var solder = new Solder(List.of(new SolderItem(code, code, null, new BigDecimal("0.0023"),
        "kg", null, null, null)), "MANUAL", null);
    product.setOaFormItemId(1102L);
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder);
    var resolver = spy(new MakePartMaterialPriceResolveServiceImpl(null, materials, null));
    var observed = new ArrayList<String>();
    doAnswer(call -> {
      observed.add(call.getArgument(2));
      return MakePartMaterialPriceResolveResult.missingPrice(code, "缺价");
    }).when(resolver).calculateDrawingUnitPrice(eq(code), eq("千克"), any(), eq("2026-09"), any(),
        eq("OA"), eq("COMMERCIAL"), argThat(s -> "210".equals(s.supplierReviews().priceOrgCode())
            && Long.valueOf(1102L).equals(s.supplierReviews().oaFormItemId())),
        eq(MakePartMaterialPriceResolveService.Purpose.MATERIAL));
    var requirements = new TechnicalDataPriceRequirements(preparation, resolver, materials, repository, tasks,
        content, new OaMessageCodec(new ObjectMapper()), jdbc, ownership, drawingNodes, costingRows);

    assertThat(new TechnicalDataMaterialPriceQuery(resolver).check(task, product, solder))
        .extracting(TechnicalDataMaterialPriceQuery.PriceRequirement::status).containsExactly("MISSING_PRICE");
    assertThat(requirements.checkModuleReferences(task, product).items())
        .extracting(TechnicalDataPriceRequirement::status).containsExactly("MISSING");
    resolver.calculateMaterialUnitPrice(code, "2026-09", null, null, "OA", "COMMERCIAL",
        PricePrepareScenarioContext.oaLocked(1102L, "210"), MakePartMaterialPriceResolveService.Purpose.MATERIAL);

    assertThat(observed).containsExactly(null, null, material.getMaterialSpec());
  }

  @Test void deletedPurchaseDoesNotReturnFromManufacturingOrAnOlderPriceCheck() {
    product.setOaFormItemId(1187L);
    var price = module("PRICE");
    price.setSourceReference("""
        {"kind":"CURRENT_BOM_PRICE_DEMANDS","items":[
          {"materialNo":"DRAW-P:TF34H-815001","roles":["DRAWING_PURCHASE"]},
          {"materialNo":"DRAW-P:BALL","roles":["DRAWING_PURCHASE"]}]}
        """.strip());
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING"), price));
    var saved = new Manufacturing(List.of(), new ManufacturingEvidence(1187L, "2026-09", 189L, "abc", null), List.of(
        new DrawingSupply(5309L, "TF34H-815001", "阀体毛坯", "PURCHASE", "件", "TF34H-815001", false),
        new DrawingSupply(5294L, "BALL", "钢球", "PURCHASE", "件", "BALL", false)));
    when(content.manufacturing(draft)).thenReturn(saved);
    when(drawingNodes.removedPurchaseNodes(1187L, "OA", "2026-09", "210", 189L)).thenReturn(Set.of(5309L));
    when(prices.calculateDrawingUnitPrice(anyString(),anyString(),nullable(String.class),anyString(),any(),any(),any(),any(),any()))
        .thenAnswer(call -> MakePartMaterialPriceResolveResult.miss(call.getArgument(0),"MISSING_PRICE","缺价",null));
    for (var checked : List.of(service.checkModuleReferences(task, product),
        service.checkManufacturingReferences(task, product), service.checkComposedBom(task, product),
        service.checkAfterBomFailure(task, product, "重量待核对"))) {
      assertThat(checked.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("DRAW-P:BALL");
    }
    assertThat(saved.supplies()).hasSize(2);
    verify(prices, never()).calculateDrawingUnitPrice(eq("DRAW-P:TF34H-815001"),any(),any(),any(),any(),any(),any(),any(),any());
  }

  @Test void requiresSupplementUntilEveryOccurrenceOfTheSameDrawingWasRecovered() {
    product.setOaFormItemId(1187L);
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING")));
    when(content.manufacturing(draft)).thenReturn(new Manufacturing(List.of(),
        new ManufacturingEvidence(1187L, "2026-09", 189L, "abc", null), List.of(
            new DrawingSupply(11L, "R", "焊环", "PURCHASE", "件", "R", false),
            new DrawingSupply(12L, "R", "焊环", "PURCHASE", "件", "R", false))));
    when(prices.calculateDrawingUnitPrice(anyString(),anyString(),nullable(String.class),anyString(),any(),any(),any(),any(),any()))
        .thenAnswer(call -> MakePartMaterialPriceResolveResult.miss(call.getArgument(0),"MISSING_PRICE","缺价",null));
    var first = new BomCostingRowMapper.DrawingPurchase(11L, "DRAW-P:R", "301", "千克");
    when(costingRows.currentDrawingPurchases("OA",1187L,"2026-09","210")).thenReturn(List.of(first));
    assertThat(service.checkModuleReferences(task,product).items()).extracting(TechnicalDataPriceRequirement::materialNo)
        .containsExactly("DRAW-P:R");
    when(costingRows.currentDrawingPurchases("OA",1187L,"2026-09","210")).thenReturn(List.of(first,
        new BomCostingRowMapper.DrawingPurchase(12L, "DRAW-P:R", "301", "千克")));
    assertThat(service.checkModuleReferences(task,product).items()).isEmpty();
  }

  @Test void aSecondOccurrenceKeepsItsOwnUnitAndCatalogDemand() {
    product.setOaFormItemId(1187L);
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING")));
    when(drawingNodes.removedPurchaseNodes(1187L, "OA", "2026-09", "210", 189L)).thenReturn(Set.of(1L, 3L, 5L));
    when(content.manufacturing(draft)).thenReturn(new Manufacturing(List.of(),
        new ManufacturingEvidence(1187L, "2026-09", 189L, "abc", null), List.of(
            new DrawingSupply(1L, "M", "弹簧", "PURCHASE", "包", "M", false),
            new DrawingSupply(2L, "M", "弹簧", "PURCHASE", "件", "M", false),
            new DrawingSupply(3L, "D", "垫片", "PURCHASE", "件", "U9-1", true),
            new DrawingSupply(4L, "D", "垫片", "PURCHASE", "件", "U9-1", true),
            new DrawingSupply(5L, "X", "毛坯", "PURCHASE", "件", "U9-2", true))));
    when(prices.calculateDrawingUnitPrice(anyString(),anyString(),nullable(String.class),anyString(),any(),any(),any(),any(),any()))
        .thenAnswer(call -> MakePartMaterialPriceResolveResult.miss(call.getArgument(0),"MISSING_PRICE","缺价",null));
    var checked = service.checkModuleReferences(task, product);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.items()).extracting(TechnicalDataPriceRequirement::materialNo)
        .containsExactlyInAnyOrder("U9-1", "DRAW-P:M");
    verify(prices).calculateDrawingUnitPrice(eq("DRAW-P:M"),eq("件"),any(),any(),any(),any(),any(),any(),any());
  }

  @Test void removingTheDrawingOccurrenceKeepsOtherRolesAndDoesNotChangeAnotherMonth() {
    product.setOaFormItemId(1187L);
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING"), module("SOLDER")));
    when(drawingNodes.removedPurchaseNodes(1187L, "OA", "2026-09", "210", 189L)).thenReturn(Set.of(5309L));
    when(content.solder(draft)).thenReturn(solder("R"));
    when(content.manufacturing(draft)).thenReturn(new Manufacturing(List.of(),
        new ManufacturingEvidence(1187L, "2026-09", 189L, "abc", null), List.of(
            new DrawingSupply(5309L, "D", "焊环", "PURCHASE", "只", "R", true))));
    assertThat(service.checkModuleReferences(task, product).items()).singleElement()
        .satisfies(row -> assertThat(row.roles()).containsExactly("SOLDER"));
    product.setAccountingMonth("2026-10");
    when(prices.calculateMaterialUnitPrice(eq("R"),eq("2026-10"),any(),any(),eq("OA"),eq("COMMERCIAL"),any(),
        any(MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(MakePartMaterialPriceResolveResult.miss("R","MISSING_PRICE","缺价",null));
    assertThat(service.checkModuleReferences(task, product).items()).singleElement()
        .satisfies(row -> assertThat(row.roles()).containsExactlyInAnyOrder("SOLDER", "DRAWING_PURCHASE"));
  }

  @Test void olderEmptyManufacturingDraftHasNoDrawingPriceDemands() throws Exception {
    var old = new ObjectMapper().findAndRegisterModules().readValue("{}", Manufacturing.class);
    assertThat(TechnicalDataDrawingPriceInputs.from(old)).isEmpty();
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING")));
    when(content.manufacturing(draft)).thenReturn(old);
    assertThat(service.checkManufacturingReferences(task, product).items()).isEmpty();
  }

  @Test void materialMasterMatchUsesItsOriginalCodeAndRoutesAnOutsourceFeeToFinanceReview() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING")));
    when(content.manufacturing(draft)).thenReturn(new Manufacturing(List.of(),null,List.of(
        new DrawingSupply(1L,"D1","零件","OUTSOURCE","只","U9-1",true))));
    var result = service.checkManufacturingReferences(task,product);
    assertThat(result.items()).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo("U9-1"); assertThat(row.unit()).isEqualTo("只");
    });
    verify(prices).calculateMaterialUnitPrice(eq("U9-1"),any(),any(),any(),any(),any(),any(),
        eq(MakePartMaterialPriceResolveService.Purpose.OUTSOURCE_PROCESS_FEE));
  }

  @Test void longDrawingNumbersKeepAFullSpecificationAndFitExistingPriceTables() {
    var number = "part-" + "1234567890".repeat(12);
    String code = com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.costingCode("OUTSOURCE", number);
    String spec = com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.priceSpecification("OUTSOURCE", number);
    var item = new PriceItem("key",code,"210","件","CNY","FIXED",BigDecimal.ONE,null,null,null,null,null,null,spec,"膜片");
    assertThat(code).hasSize(64).startsWith("DRAW-F#");
    assertThat(item.specification()).endsWith(number);
    assertThat(TechnicalDataPricePublication.publishedSpecification(item)).isEqualTo(code);
    assertThat(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.costingCode("PURCHASE", number))
        .startsWith("DRAW-P#").isNotEqualTo(code);
  }

  @Test void drawingPurchaseFeeAndManualWeightsCreateSeparateEditableDemandsAndRespectFinance() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING")));
    when(materials.selectByLatestBatchAndCodes(anyList(), isNull(), eq("COMMERCIAL"))).thenReturn(List.of());
    var raw = new RawMaterial("R", "2", 5L, "PART", "HAND-RAW", null, null, BigDecimal.ONE, "千克", null,
        null, null, new ManufacturingNodeEvidence("膜片", "D1", BigDecimal.ONE, null, null, "手填板料", null,
            "MATCHED", List.of(new ManufacturingScrap("HAND-SCRAP", "手填废料", "千克")), true, false, true));
    when(content.manufacturing(draft)).thenReturn(new Manufacturing(List.of(raw), null, List.of(
        new DrawingSupply(1L,"D1","膜片","PURCHASE","件","TECH-123",false),
        new DrawingSupply(2L,"D2","膜片","OUTSOURCE","件","TECH-123",false))));
    when(prices.calculateDrawingUnitPrice(anyString(),anyString(),nullable(String.class),anyString(),any(),any(),any(),any(),any()))
        .thenAnswer(call -> MakePartMaterialPriceResolveResult.miss(call.getArgument(0),"MISSING_PRICE","缺价",null));
    var checked = service.checkManufacturingReferences(task, product);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.items()).extracting(TechnicalDataPriceRequirement::materialNo)
        .containsExactlyInAnyOrder("DRAW-P:TECH-123","DRAW-F:TECH-123","HAND-RAW","HAND-SCRAP");
    assertThat(checked.items()).extracting(TechnicalDataPriceRequirement::itemKey).doesNotHaveDuplicates();
    assertThat(checked.items()).allMatch(TechnicalDataPriceRequirement::requiresEntry);
    verify(prices).calculateDrawingUnitPrice(eq("HAND-SCRAP"),eq("KG"),eq("图库补录废料 · HAND-SCRAP"),any(),any(),any(),any(),any(),
        eq(MakePartMaterialPriceResolveService.Purpose.SCRAP));
    var finance = MakePartMaterialPriceResolveResult.miss("DRAW-F:TECH-123","ERROR","多个独立加工费来源待财务确认",null);
    finance.setFailureReason("OUTSOURCE_FEE_CONFIRMATION_REQUIRED");
    when(prices.calculateDrawingUnitPrice(eq("DRAW-F:TECH-123"),eq("件"),eq("委外加工费 · TECH-123"),any(),any(),any(),any(),any(),
        eq(MakePartMaterialPriceResolveService.Purpose.OUTSOURCE_PROCESS_FEE))).thenReturn(finance);
    assertThat(service.checkManufacturingReferences(task, product).items())
        .filteredOn(row -> "DRAW-F:TECH-123".equals(row.materialNo())).singleElement()
        .satisfies(row -> { assertThat(row.status()).isEqualTo("WAIT_FINANCE_SOURCE"); assertThat(row.requiresEntry()).isFalse(); assertThat(row.message()).contains("财务确认"); });
  }

  @Test void onlyActualPackageGapsCanBeFilledUsingOneReadWithoutAdoption() {
    product.setOaFormItemId(42L);
    var sessions = mock(QuotationPriceSessions.class);
    var session = mock(QuotationPriceSession.class);
    org.springframework.test.util.ReflectionTestUtils.setField(service, "sessions", sessions);
    when(sessions.open(any())).thenAnswer(call -> {
      var request = call.getArgument(0, QuotationPriceSessions.Request.class);
      assertThat(request.scope().inspection()).isTrue();
      assertThat(request.supplierReviews().oaFormItemId()).isEqualTo(42L);
      var scope = new SupplierPriceScope("COMMERCIAL", "OA", 42L, "2026-09",
          java.time.LocalDate.of(2026, 9, 1), "210", "RATIO", "SRM_PURCHASE");
      request.supplierReviews().add(new SupplierPriceReview(
          "RATIO", "fingerprint", scope, List.of(), "PENDING", null, null, "待选供"));
      return session;
    });
    var pack = new Packaging(null, null, null, null, null, null, "UPLOAD", null, BigDecimal.TEN,
        TechnicalDataPackageRules.QUANTITY_BASIS);
    var rows = new ArrayList<QuoteTechPackageItem>();
    for (var code : List.of("BOX", "RATIO", "APPROVAL", "FAILURE", "UNTOUCHED")) {
      var row = new QuoteTechPackageItem();
      row.setLineNo(rows.size() + 1);
      row.setComponentMaterialNo(code);
      row.setOriginalUnit("只");
      row.setQuantity(new BigDecimal("2"));
      rows.add(row);
      var evidence = new PackageItemEvidence("MODEL_CODE", code, null, null, null, null, null, null, null, null);
      when(content.packageEvidence(row)).thenReturn("UNTOUCHED".equals(code) ? evidence : evidence.withPrice(BigDecimal.ONE));
    }
    when(session.read(anyCollection())).thenAnswer(call -> {
      List<QuotationPriceSession.Input> inputs = call.getArgument(0);
      assertThat(inputs).extracting(QuotationPriceSession.Input::materialCode)
          .containsExactly("BOX", "RATIO", "APPROVAL", "FAILURE");
      assertThat(inputs).allSatisfy(input -> {
        assertThat(input.purpose()).isEqualTo(QuotationPriceSession.Purpose.PACKAGE);
        assertThat(input.basisQuantity()).isEqualByComparingTo("0.2");
      });
      return new QuotationPriceSession.Read(Map.of(), Map.of(
          inputs.get(0), new Problem(Failure.MISSING, "缺价"),
          inputs.get(1), new Problem(Failure.MISSING, "待选供"),
          inputs.get(2), new Problem(Failure.WAITING, "审批中"),
          inputs.get(3), new Problem(Failure.EVIDENCE_UNAVAILABLE, "查价失败")));
    });
    assertThat(service.validatePackagePrices(task, product, pack, rows))
        .hasSize(3).satisfiesExactly(r -> assertThat(r).contains("RATIO", "待选供"),
            r -> assertThat(r).contains("APPROVAL", "审批中"), r -> assertThat(r).contains("FAILURE", "查价失败"));
    verify(session).read(anyCollection());
  }

  @Test void returnedPackagePriceReplacesOnlyItsOwnPriceRevisionWithoutRequiringAMaster() {
    var price = module("PRICE");
    price.setId(4L);
    price.setModuleStatus("RETURNED");
    price.setSourceReference("""
        {"kind":"CURRENT_BOM_PRICE_DEMANDS","items":[
          {"materialNo":"BOX","roles":["PACKAGE","SOURCE_REVISION"]}]}
        """.strip());
    product.setLatestSubmittedVersionId(3L);
    when(tasks.findModules(2L)).thenReturn(List.of(module("PACKAGE"), price));
    String key = new OaMessageCodec(new ObjectMapper()).canonicalHash(List.of("BOX", "210", "COMMERCIAL", "只", "CNY"));
    when(content.prices(draft)).thenReturn(new Prices(List.of(new PriceItem(key, "BOX", "210", "只", "CNY",
        "FIXED", BigDecimal.TEN, null, null, null, null, null, null))));
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("BOX"), anyString(), anyString(), eq(4L),
        eq("210"), eq("COMMERCIAL"), eq("只"), eq("CNY"))).thenReturn(1);
    var line = new QuoteTechPackageItem();
    line.setComponentMaterialNo("BOX");
    line.setOriginalUnit("只");
    var evidence = new PackageItemEvidence("MODEL_CODE", "BOX", null, null, null, null, null, null, null, null);
    when(repository.findPackageItems(3L)).thenReturn(List.of(line));
    when(content.packageEvidence(line)).thenReturn(evidence.withPrice(BigDecimal.ONE));

    for (var checked : List.of(service.check(task, product), service.checkComposedBom(task, product),
        service.checkModuleReferences(task, product))) {
      assertThat(checked.issues()).isEmpty();
      assertThat(checked.items()).isEmpty();
    }
    assertThat(service.checkAfterBomFailure(task, product, "BOM待核实").issues()).containsExactly("BOM待核实");
    verifyNoInteractions(materials, prices);

    // 清空该项后原价格仍可办理。其他用途、另一单位不能被包装补价消掉。
    when(content.packageEvidence(line)).thenReturn(evidence);
    when(prices.calculateDrawingUnitPrice(eq("BOX"), eq("只"), isNull(), any(), any(), any(), any(), any(), any()))
        .thenReturn(MakePartMaterialPriceResolveResult.miss("BOX", "MISSING_PRICE", "缺价", null));
    assertThat(service.check(task, product).items()).singleElement()
        .satisfies(row -> assertThat(row.status()).isEqualTo("REVISION"));
    when(content.packageEvidence(line)).thenReturn(evidence.withPrice(BigDecimal.ONE));
    line.setOriginalUnit("张");
    assertThat(service.check(task, product).items()).singleElement()
        .satisfies(row -> assertThat(row.roles()).containsExactly("SOURCE_REVISION"));
    line.setOriginalUnit("只");
    when(tasks.findModules(2L)).thenReturn(List.of(module("PACKAGE"), price, module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("BOX"));
    assertThat(service.check(task, product).items()).singleElement().satisfies(row -> {
      assertThat(row.requiresEntry()).isTrue();
      assertThat(row.roles()).contains("SOLDER").doesNotContain("PACKAGE");
    });
  }

  @Test void packageModelsWithoutMasterAreDistinctCodedPriceDemandsEvenWithTheSameSpecification() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("PACKAGE")));
    when(content.packaging(draft)).thenReturn(new Packaging(null,null,null,null,null,null,"UPLOAD",null,
        BigDecimal.TEN,TechnicalDataPackageRules.QUANTITY_BASIS));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),anyString())).thenReturn(List.of());
    var lines = new ArrayList<QuoteTechPackageItem>();
    var models = List.of("MODEL-A","MODEL-B","MODEL-C","MODEL-D");
    for (String code : models) {
      var line = new QuoteTechPackageItem();
      line.setComponentMaterialNo(code);line.setComponentName("垫板");line.setOriginalUnit("只");
      line.setComponentSpec("同规格");line.setQuantity(BigDecimal.ONE);
      lines.add(line);
      when(content.packageEvidence(line)).thenReturn(new PackageItemEvidence("MODEL_CODE",code,null,null,null,null,null,null,null,null));
    }
    when(repository.findPackageItems(3L)).thenReturn(lines);
    when(prices.calculateDrawingUnitPrice(anyString(),eq("只"),eq("同规格"),eq("2026-09"),any(),eq("OA"),eq("COMMERCIAL"),any(),
        eq(MakePartMaterialPriceResolveService.Purpose.PACKAGE))).thenAnswer(call -> {
          String code = call.getArgument(0);
          return "MODEL-A".equals(code) ? MakePartMaterialPriceResolveResult.ok(code,"FIXED",BigDecimal.ONE,"已取价","MONTHLY")
              : MakePartMaterialPriceResolveResult.miss(code,"MISSING_PRICE","缺价",null);
        });
    var result = service.checkModuleReferences(task,product);
    verifyNoInteractions(materials);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactlyElementsOf(models);
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::itemKey).doesNotHaveDuplicates();
    assertThat(result.items()).filteredOn(TechnicalDataPriceRequirement::requiresEntry)
        .extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("MODEL-B","MODEL-C","MODEL-D");
  }

  @Test void manualPackageSpecificationsUseRealUnitsAndStayDistinctWithoutMasterCodes() {
    var specPrices=mock(TechnicalDataSpecificationPrices.class);
    org.springframework.test.util.ReflectionTestUtils.setField(service,"specificationPrices",specPrices);
    when(tasks.findModules(2L)).thenReturn(List.of(module("PACKAGE")));
    var packaging=new Packaging(null,null,null,null,null,null,"MANUAL",null,new BigDecimal("150"),TechnicalDataPackageRules.QUANTITY_BASIS);
    when(content.packaging(draft)).thenReturn(packaging);
    var lines=new ArrayList<QuoteTechPackageItem>();
    for(String spec:List.of("SPEC-A","SPEC-B")) {
      var line=new QuoteTechPackageItem();line.setComponentMaterialNo("ONE-MODEL");line.setComponentSpec(spec);line.setOriginalUnit("只");line.setQuantity(new BigDecimal("3"));lines.add(line);
      when(content.packageEvidence(line)).thenReturn(new PackageItemEvidence("MANUAL","ONE-MODEL",null,null,null,null,null,null,null,null));
    }
    when(repository.findPackageItems(3L)).thenReturn(lines);
    when(materials.selectByLatestBatchAndCodes(List.of("ONE-MODEL"),null,"COMMERCIAL")).thenReturn(List.of());
    var a=new com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Input("","210","只","SPEC-A",null,null,com.sanhua.marketingcost.service.pricing.monthly.NonCuConditions.empty(),TechnicalDataPackageRules.perProduct(packaging,lines.getFirst()),com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Purpose.PACKAGE);
    var b=new com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Input("","210","只","SPEC-B",null,null,a.conditions(),a.basisQuantity(),a.purpose());
    when(specPrices.read(eq(task),eq(product),anyList())).thenReturn(new com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Read(
        Map.of(a,new com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Value(null,null,null,new BigDecimal("3.5"))),
        Map.of(b,new com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Problem(com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure.MISSING,"SPEC-B缺价"))));
    var result=service.checkModuleReferences(task,product);assertThat(result.issues()).isEmpty();
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsOnly("");
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::specification).containsExactly("SPEC-A","SPEC-B");
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::status).containsExactly("AVAILABLE","MISSING");
    assertThat(result.items().getFirst().itemKey()).isNotEqualTo(result.items().getLast().itemKey());
    verifyNoInteractions(prices,preparation);
    verify(materials).selectByLatestBatchAndCodes(List.of("ONE-MODEL"),null,"COMMERCIAL");
  }

  @Test void unsavedPackageChecksOnlyCurrentRowsAndDistinguishesActualMissingFromAnError() {
    when(prices.calculateMaterialUnitPrice(eq("BOX"),eq("2026-09"),any(),any(),eq("OA"),eq("COMMERCIAL"),any(),
        eq(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.PACKAGE)))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("BOX","FIXED",new BigDecimal("2.50"),"月价",null));
    when(materials.selectByLatestBatchAndCodes(List.of("UNKNOWN"),null,"COMMERCIAL")).thenReturn(List.of());
    var preview = service.previewPackage(task,product,List.of("BOX","PAD","BOX","UNKNOWN"));
    assertThat(preview.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("BOX","PAD");
    assertThat(preview.items().getFirst().unitPrice()).isEqualByComparingTo("2.50");
    assertThat(preview.items().getLast().requiresEntry()).isTrue();
    assertThat(preview.issues()).singleElement().asString().contains("UNKNOWN");
    assertThat(service.previewPackage(task,product,List.of("BOX")).items()).hasSize(1);
    verifyNoInteractions(tasks,preparation);
  }

  @Test void packageUsesTheOtherArchivesUnitButStillChecksTheQuoteOrganizationPrice() {
    task.setApplicableOrgCode("220");
    when(materials.selectByLatestBatchAndCodes(List.of("250030015"), null, "COMMERCIAL"))
        .thenAnswer(call -> {
          var board = new MaterialMasterRaw();
          board.setMaterialCode("250030015");
          board.setMaterialName("垫板");
          board.setUnit("块");
          return List.of(board);
        });
    var result = service.previewPackage(task, product, List.of("250030015"));
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo("250030015");
      assertThat(row.organizationCode()).isEqualTo("220");
      assertThat(row.unit()).isEqualTo("块");
      assertThat(row.status()).isEqualTo("MISSING");
    });
    verify(prices).calculateMaterialUnitPrice(eq("250030015"), eq("2026-09"), any(), any(), eq("OA"),
        eq("COMMERCIAL"), argThat(scenario -> "220".equals(scenario.supplierReviews().priceOrgCode())),
        eq(MakePartMaterialPriceResolveService.Purpose.PACKAGE));
  }

  @Test void failedBomRetainsPurchasedDemandsWithoutFormalPreparation() {
    var price = module("PRICE");
    price.setRequirementReasonCode("TECHNICAL_BOM_PRICE_FAILED");
    price.setRequirementReason("本轮来源查询失败");
    price.setSourceReference("""
        {"kind":"CURRENT_BOM_PRICE_DEMANDS","items":[{"materialNo":"PURCHASED","roles":["BOM"]}],"issues":[]}
        """);
    when(tasks.findModules(2L)).thenReturn(List.of(price));
    var result = service.check(task, product);
    assertThat(result.issues()).containsExactly("本轮来源查询失败");
    assertThat(result.items()).singleElement().satisfies(row -> {
      assertThat(row.materialNo()).isEqualTo("PURCHASED");
      assertThat(row.requiresEntry()).isTrue();
    });
    verifyNoInteractions(preparation, jdbc);
  }

  @Test void failedBomRetainsIndependentSolderPricesAndFailureWithoutPreparingABom() {
    var price = module("PRICE");
    price.setRequirementReasonCode("TECHNICAL_BOM_PRICE_FAILED");
    price.setRequirementReason("制造件原料废料关系尚未唯一确认");
    when(tasks.findModules(2L)).thenReturn(List.of(price, module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("KNOWN", "MISSING"));
    when(prices.calculateMaterialUnitPrice(eq("KNOWN"), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("KNOWN", "FIXED", new BigDecimal("351.25"), "已有价格", null));

    var result = service.check(task, product);
    assertThat(result.issues()).containsExactly("制造件原料废料关系尚未唯一确认");
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("KNOWN", "MISSING");
    assertThat(result.items().getFirst().requiresEntry()).isFalse();
    assertThat(result.items().getFirst().unitPrice()).isEqualByComparingTo("351.25");
    assertThat(result.items().getLast().requiresEntry()).isTrue();

    when(content.solder(draft)).thenReturn(solder("KNOWN"));
    var removed = service.check(task, product);
    assertThat(removed.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("KNOWN");
    assertThat(removed.issues()).isEqualTo(result.issues());
    assertThat(removed.fingerprint()).isNotEqualTo(result.fingerprint());
    verifyNoInteractions(preparation, jdbc);
  }

  @Test void aggregatesRawScrapSolderAndPackageButNeverAuxiliary() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("MANUFACTURING"),module("SOLDER"),module("PACKAGE"),module("AUXILIARY")));
    var evidence = new ManufacturingNodeEvidence("制造件",null,BigDecimal.ONE,null,null,"原料",null,"MATCHED",
        List.of(new ManufacturingScrap("SCRAP","废料","只")));
    when(content.manufacturing(draft)).thenReturn(new Manufacturing(List.of(new RawMaterial("raw","parent",null,"MAKE","RAW",null,
        null,BigDecimal.ONE,"只",null,null,null,evidence)),null));
    when(content.solder(draft)).thenReturn(solder("RAW","SOLDER"));
    var packaging = new QuoteTechPackageItem(); packaging.setComponentMaterialNo("PACK");
    when(repository.findPackageItems(3L)).thenReturn(List.of(packaging));
    var result = service.checkModuleReferences(task,product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("PACK","RAW","SCRAP","SOLDER");
    assertThat(result.items().get(1).roles()).containsExactly("RAW","SOLDER");
    verifyNoInteractions(preparation);
    verify(repository,never()).findAuxItems(anyLong());
  }

  @Test void deletingLastReferenceRemovesDemandAndChangesFingerprint() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("SOLDER"));
    var first=service.checkModuleReferences(task,product);
    when(content.solder(draft)).thenReturn(solder());
    var second=service.checkModuleReferences(task,product);
    assertThat(second.items()).isEmpty(); assertThat(second.fingerprint()).isNotEqualTo(first.fingerprint());
  }

  @Test void anotherProductsDraftLeavesAnIndependentPriceGap() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("PART"));
    var owner = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner(
        "PART", 41L, 42L, 43L, "王工", "READY", "PENDING", 44L, "210", "COMMERCIAL", "只", "CNY", "SOURCE-PRODUCT");
    when(ownership.source("PART","210","COMMERCIAL","只","CNY")).thenReturn(owner);
    var original = new QuoteTechDataVersion(); original.setId(44L); original.setProductId(42L); original.setVersionStatus("DRAFT");
    when(repository.findVersion(44L)).thenReturn(Optional.of(original));
    when(content.prices(original)).thenReturn(new Prices(List.of(new PriceItem("original", "PART", "210", "只", "CNY",
        "FIXED", new BigDecimal("12.5"), null, null, null, null, null, null))));
    var result = service.checkModuleReferences(task, product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).singleElement().satisfies(row -> {
      assertThat(row.status()).isEqualTo("MISSING");
      assertThat(row.requiresEntry()).isTrue();
      assertThat(row.unitPrice()).isNull();
      assertThat(row.message()).contains("本单可独立补价");
    });
    var waiting = MakePartMaterialPriceResolveResult.miss("PART", "ERROR", "原补录尚未提交", null);
    waiting.setFailureReason("WAITING");
    when(prices.calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(), any())).thenReturn(waiting);
    assertThat(service.checkModuleReferences(task, product).items()).singleElement()
        .satisfies(row -> assertThat(row.status()).isEqualTo("MISSING"));
    waiting.setFailureReason("INVALID_INPUT");
    assertThat(service.checkModuleReferences(task, product).issues()).isNotEmpty();
    when(prices.calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("PART", "FIXED", new BigDecimal("12.5"), "已确认补录价", null));
    assertThat(service.checkModuleReferences(task, product).items()).singleElement()
        .satisfies(row -> assertThat(row.status()).isEqualTo("AVAILABLE"));
  }

  @Test void onlyFailedOwnedEditableDraftCanResumeAsSupplementRatherThanEffectivePrice() {
    var priceModule = module("PRICE"); priceModule.setId(4L); priceModule.setModuleStatus("PENDING");
    priceModule.setRequirementReasonCode("TECHNICAL_BOM_PRICE_FAILED"); draft.setVersionStatus("DRAFT");
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER"), priceModule));
    when(content.solder(draft)).thenReturn(solder("PART"));
    when(ownership.source("PART","210","COMMERCIAL","只","CNY")).thenReturn(new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner(
        "PART", 4L, 2L, 1L, "王工", "PENDING", "PENDING", 3L, "210", "COMMERCIAL", "只", "CNY", "SOURCE-PRODUCT"));
    when(content.prices(draft)).thenReturn(new Prices(List.of(new PriceItem("original", "PART", "210", "只", "CNY",
        "FIXED", new BigDecimal("12.5"), null, null, null, null, null, null))));
    var waiting = MakePartMaterialPriceResolveResult.miss("PART", "ERROR", "原补录尚未提交", null);
    waiting.setFailureReason("WAITING");
    when(prices.calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(), any())).thenReturn(waiting);
    var resumed = service.checkModuleReferences(task, product);
    assertThat(resumed.issues()).isEmpty();
    assertThat(resumed.items()).singleElement().satisfies(row -> {
      assertThat(row.status()).isEqualTo("MISSING"); assertThat(row.requiresEntry()).isTrue();
      assertThat(row.unitPrice()).isNull();
    });
    draft.setVersionStatus("SUBMITTED");
    assertThat(service.checkModuleReferences(task, product).issues()).isNotEmpty();
    draft.setVersionStatus("DRAFT"); priceModule.setModuleStatus("SUBMITTED");
    assertThat(service.checkModuleReferences(task, product).issues()).isNotEmpty();
    priceModule.setModuleStatus("PENDING"); priceModule.setRequirementReasonCode("OTHER_FAILURE");
    assertThat(service.checkModuleReferences(task, product).issues()).isNotEmpty();
    priceModule.setRequirementReasonCode("TECHNICAL_BOM_PRICE_FAILED"); waiting.setFailureReason("INVALID_INPUT");
    assertThat(service.checkModuleReferences(task, product).issues()).isNotEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void onlyOriginalOwnedPriceRemainsEditableAfterMonthlyPriceResolvesTheGap(boolean owned) {
    product.setLatestSubmittedVersionId(3L);
    var module = module("PRICE"); module.setId(4L); module.setModuleStatus("RETURNED");
    when(tasks.findModules(2L)).thenReturn(List.of(module));
    String key = new OaMessageCodec(new ObjectMapper()).canonicalHash(List.of("PART", "210", "COMMERCIAL", "只", "CNY"));
    when(content.prices(draft)).thenReturn(new Prices(List.of(new PriceItem(key, "PART", "210", "只", "CNY",
        "FIXED", new BigDecimal("13.75"), null, null, null, null, null, null))));
    when(jdbc.queryForObject(anyString(), eq(Integer.class), eq("PART"), anyString(), anyString(), eq(4L), eq("210"), eq("COMMERCIAL"), eq("只"), eq("CNY")))
        .thenReturn(owned ? 1 : 0);
    when(prices.calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("PART", "MONTHLY_PRICE", new BigDecimal("13.75"), "已采用", null));
    var rows = service.check(task, product).items();
    if (owned) assertThat(rows).singleElement().satisfies(row -> {
      assertThat(row.status()).isEqualTo("REVISION"); assertThat(row.requiresEntry()).isTrue();
      assertThat(row.unitPrice()).isEqualByComparingTo("13.75");
      assertThat(row.message()).contains("月价保持不变");
    });
    else assertThat(rows).isEmpty();
    assertThat(service.checkModuleReferences(task, product).items()).isEmpty();
    verify(preparation, never()).generate(any());
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PENDING", "WAIT_IMPORT"})
  void submittedPackagingWithPendingSupplierChoiceDoesNotReopenTechnicalEntry(String reviewStatus) {
    product.setOaFormItemId(42L);
    var packaging = module("PACKAGE");
    packaging.setModuleStatus("SUBMITTED");
    when(tasks.findModules(2L)).thenReturn(List.of(packaging));
    var lines = List.of("LOWER", "UPPER", "MISSING").stream().map(code -> {
      var line = new QuoteTechPackageItem();
      line.setComponentMaterialNo(code);
      return line;
    }).toList();
    when(repository.findPackageItems(3L)).thenReturn(lines);
    when(prices.calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(),
        eq(MakePartMaterialPriceResolveService.Purpose.PACKAGE))).thenAnswer(call -> {
          String code = call.getArgument(0);
          if ("MISSING".equals(code)) return MakePartMaterialPriceResolveResult.miss(code, "MISSING_PRICE", "缺价", null);
          var scenario = call.getArgument(6, com.sanhua.marketingcost.service.PricePrepareScenarioContext.class);
          var scope = new com.sanhua.marketingcost.service.pricing.SupplierPriceScope(
              "COMMERCIAL", "OA", 42L, "2026-09", java.time.LocalDate.of(2026, 9, 1), "210", code, "SRM_PURCHASE");
          scenario.supplierReviews().add(new com.sanhua.marketingcost.service.pricing.SupplierPriceReview(
              code, "fingerprint", scope, List.of(), reviewStatus, null, null, "待选供"));
          var result = MakePartMaterialPriceResolveResult.miss(code, "ERROR", "待选供", null);
          result.setFailureReason("WAITING");
          return result;
        });
    var result = service.checkModuleReferences(task, product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).filteredOn(TechnicalDataPriceRequirement::requiresEntry)
        .extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("MISSING");
    assertThat(result.items()).filteredOn(row -> !row.requiresEntry()).hasSize(2)
        .allMatch(row -> "WAIT_FINANCE_RATIO".equals(row.status()) && row.unitPrice() == null);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "COMMERCIAL,OA,43,2026-09,210,LOWER,PENDING",
      "COMMERCIAL,OA,42,2026-09,220,LOWER,PENDING",
      "COMMERCIAL,OA,42,2026-09,210,UPPER,PENDING",
      "COMMERCIAL,OA,42,2026-08,210,LOWER,PENDING",
      "COMMERCIAL,OTHER,42,2026-09,210,LOWER,PENDING",
      "HOUSEHOLD,OA,42,2026-09,210,LOWER,PENDING",
      "COMMERCIAL,OA,42,2026-09,210,LOWER,CONFIRMED"
  })
  void unrelatedOrCompletedSupplierChoiceCannotHideAnUnexplainedWait(
      String unit, String order, long item, String month, String org, String code, String reviewStatus) {
    product.setOaFormItemId(42L);
    var packaging = module("PACKAGE");
    packaging.setModuleStatus("SUBMITTED");
    when(tasks.findModules(2L)).thenReturn(List.of(packaging));
    var line = new QuoteTechPackageItem();
    line.setComponentMaterialNo("LOWER");
    when(repository.findPackageItems(3L)).thenReturn(List.of(line));
    when(prices.calculateMaterialUnitPrice(eq("LOWER"), any(), any(), any(), any(), any(), any(),
        eq(MakePartMaterialPriceResolveService.Purpose.PACKAGE))).thenAnswer(call -> {
          var scenario = call.getArgument(6, com.sanhua.marketingcost.service.PricePrepareScenarioContext.class);
          var scope = new com.sanhua.marketingcost.service.pricing.SupplierPriceScope(
              unit, order, item, month, java.time.YearMonth.parse(month).atDay(1), org, code, "SRM_PURCHASE");
          scenario.supplierReviews().add(new com.sanhua.marketingcost.service.pricing.SupplierPriceReview(
              code, "fingerprint", scope, List.of(), reviewStatus, null, null, "待选供"));
          var result = MakePartMaterialPriceResolveResult.miss("LOWER", "ERROR", "未知等待", null);
          result.setFailureReason("WAITING");
          return result;
        });
    var result = service.checkModuleReferences(task, product);
    assertThat(result.issues()).containsExactly("LOWER：未知等待");
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::status).containsExactly("ERROR");
  }

  @Test void packagePriceCheckPreservesQuoteItemAndPriceOrganizationAcrossBusinessUnits() {
    task.setApplicableOrgCode("220");
    product.setOaFormItemId(42L);
    when(tasks.findModules(2L)).thenReturn(List.of(module("PACKAGE")));
    var packaging = new QuoteTechPackageItem(); packaging.setComponentMaterialNo("PACK");
    when(repository.findPackageItems(3L)).thenReturn(List.of(packaging));
    var master = new MaterialMasterRaw(); master.setMaterialCode("PACK"); master.setUnit("只");
    when(materials.selectByLatestBatchAndCodes(List.of("PACK"), null, "PLATE")).thenReturn(List.of(master));
    when(prices.calculateMaterialUnitPrice(eq("PACK"), eq("2026-09"), any(), any(), eq("OA"), eq("COMMERCIAL"),
        argThat(scope -> scope != null && Long.valueOf(42L).equals(scope.supplierReviews().oaFormItemId())
            && "220".equals(scope.supplierReviews().priceOrgCode())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("PACK", "固定价", BigDecimal.TEN, "有效固定价", null));
    var result = service.checkModuleReferences(task, product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).singleElement().satisfies(item -> {
      assertThat(item.status()).isEqualTo("AVAILABLE");
      assertThat(item.organizationCode()).isEqualTo("220");
      assertThat(item.unitPrice()).isEqualByComparingTo(BigDecimal.TEN);
    });
  }

  @Test void sourceChangesAvailabilityWithoutCreatingAnotherPriceItem() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("SOLDER"));
    var missing=service.checkModuleReferences(task,product);
    when(prices.calculateMaterialUnitPrice(anyString(),any(),any(),any(),any(),any(),any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("SOLDER","FIXED",BigDecimal.TEN,"公共固定价",null));
    var available=service.checkModuleReferences(task,product);
    assertThat(available.items().getFirst().itemKey()).isEqualTo(missing.items().getFirst().itemKey());
    assertThat(available.items().getFirst().status()).isEqualTo("AVAILABLE");
    assertThat(available.fingerprint()).isNotEqualTo(missing.fingerprint());
  }

  @Test void invalidPriceAndQueryFailureAreErrorsRatherThanMissing() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("SOLDER"));
    for (var price : List.of(BigDecimal.ZERO,BigDecimal.ONE.negate())) {
      when(prices.calculateMaterialUnitPrice(anyString(),any(),any(),any(),any(),any(),any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
          .thenReturn(MakePartMaterialPriceResolveResult.ok("SOLDER","FIXED",price,"价格异常",null));
      var result=service.checkModuleReferences(task,product);
      assertThat(result.items().getFirst().status()).isEqualTo("ERROR"); assertThat(result.issues()).isNotEmpty();
    }
    when(prices.calculateMaterialUnitPrice(anyString(),any(),any(),any(),any(),any(),any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class))).thenThrow(new IllegalStateException("查询失败"));
    assertThat(service.checkModuleReferences(task,product).items().getFirst().status()).isEqualTo("ERROR");
  }

  @Test void unitAmbiguityDoesNotInventApplicablePriceUnit() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("SOLDER"));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),anyString())).thenReturn(List.of());
    assertThat(service.checkModuleReferences(task,product).issues()).anyMatch(value -> value.contains("采购单位"));
    verifyNoInteractions(prices);
  }

  @Test void failedResolutionWithAnAmountCannotClearThePriceGap() {
    when(tasks.findModules(2L)).thenReturn(List.of(module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("SOLDER"));
    var failed = MakePartMaterialPriceResolveResult.miss("SOLDER","ERROR","来源校验失败",null);
    failed.setUnitPrice(BigDecimal.TEN);
    when(prices.calculateMaterialUnitPrice(anyString(),any(),any(),any(),any(),any(),any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class))).thenReturn(failed);
    var result = service.checkModuleReferences(task,product);
    assertThat(result.items().getFirst().status()).isEqualTo("ERROR");
    assertThat(result.issues()).contains("SOLDER：来源校验失败");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"PENDING", "WAIT_IMPORT"})
  void supplierConfirmationDoesNotBecomeATechnicianPriceDemand(String reviewStatus) {
    var prepared = bomGaps();
    var scope = new com.sanhua.marketingcost.service.pricing.SupplierPriceScope(
        "COMMERCIAL", "OA", null, "2026-09", java.time.LocalDate.of(2026, 9, 1), "210", "GLASS", "FIXED");
    prepared.setSupplierPriceReviews(List.of(new com.sanhua.marketingcost.service.pricing.SupplierPriceReview(
        "scope", "fingerprint", scope, List.of(), reviewStatus, null, null, "待确认")));
    var result = service.check(task, product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("MISSING");
    verify(prices, never()).calculateMaterialUnitPrice(eq("GLASS"), any(), any(), any(), any(), any(), any(), any());
    assertThat(prepared.getGaps()).hasSize(2);
  }

  @Test void unexplainedWaitingGapStillBlocksDispatch() {
    bomGaps();
    when(prices.calculateMaterialUnitPrice(eq("GLASS"), any(), any(), any(), any(), any(), any(), any()))
        .thenReturn(MakePartMaterialPriceResolveResult.miss("GLASS", "ERROR", "来源状态异常", null));
    assertThat(service.check(task, product).issues()).contains("GLASS：来源状态异常");
  }

  @Test void ordinaryPriceEntryOnlyRequestsMissingPricesWhenOtherMaterialsNeedSourceMaintenance() {
    var prepared = bomGaps();
    var missing = prepared.getGaps().getFirst();
    var weight = new PricePrepareGap(); weight.setGapMaterialCode("WEIGHT");
    weight.setGapType("MISSING_STRUCTURE"); weight.setMessage("缺净重");
    var exited = new PricePrepareGap(); exited.setGapMaterialCode("EXITED");
    exited.setGapType("PRICE_SOURCE_ERROR"); exited.setReasonCode("RAW_PRICE_ERROR");
    exited.setMessage("供应商已明确退出供货");
    prepared.setGaps(List.of(missing,weight,exited));
    var result = service.check(task,product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo).containsExactly("MISSING");
    verify(prices,never()).calculateMaterialUnitPrice(eq("EXITED"),any(),any(),any(),any(),any(),any(),any());
    assertThat(service.checkComposedBom(task,product).issues()).contains("缺净重");
  }

  @Test void specialFinanceImportRequirementDoesNotCreateTechnicalPriceEntry() {
    var prepared=bomGaps();prepared.getGaps().get(1).setReasonCode("SPECIAL_PRICE_REQUIRED");
    assertThat(TechnicalDataPriceRequirements.technicalGaps(prepared)).containsExactly(prepared.getGaps().getFirst());
  }

  @Test void recoveredScrapMappingBelongsToFinanceAndOtherGapsRetainTheirOriginalOwner() {
    var prepared = bomGaps();
    var missingPrice = prepared.getGaps().getFirst();
    var mapping = new PricePrepareGap();
    mapping.setGapType("MISSING_STRUCTURE");
    mapping.setSourceTable("lp_material_scrap_ref");
    mapping.setGapMaterialCode("202052303");
    mapping.setMessage("材料202052303未维护对应废料料号，请核实CMS废料映射");
    var weight = new PricePrepareGap();
    weight.setGapType("MISSING_STRUCTURE");
    weight.setSourceTable("MakePartWeightService");
    weight.setMessage("制造件缺少毛重");
    prepared.setGaps(List.of(mapping, missingPrice, weight));

    assertThat(TechnicalDataPriceRequirements.technicalGaps(prepared)).containsExactly(missingPrice, weight);
    assertThat(service.checkComposedBom(task, product).issues()).containsExactly(weight.getMessage());
    assertThat(prepared.getGaps()).containsExactly(mapping, missingPrice, weight);
  }

  @Test void manufacturingWrappedSupplierReviewIsAlsoExcludedFromTechnicalPriceEntry() {
    var prepared = bomGaps();
    var waiting = prepared.getGaps().get(1);
    waiting.setGapType("PRICE_SOURCE_ERROR"); waiting.setReasonCode("RAW_PRICE_ERROR");
    var scope = new com.sanhua.marketingcost.service.pricing.SupplierPriceScope(
        "COMMERCIAL","OA",null,"2026-09",java.time.LocalDate.of(2026,9,1),"210","GLASS","FIXED");
    prepared.setSupplierPriceReviews(List.of(new com.sanhua.marketingcost.service.pricing.SupplierPriceReview(
        "scope","fingerprint",scope,List.of(),"PENDING",null,null,"财务确认")));
    assertThat(TechnicalDataPriceRequirements.technicalGaps(prepared)).containsExactly(prepared.getGaps().getFirst());
    assertThat(service.checkComposedBom(task,product).issues()).isEmpty();
    verify(prices,never()).calculateMaterialUnitPrice(eq("GLASS"),any(),any(),any(),any(),any(),any(),any());
  }

  @Test void composedBomUsesActualPricingGapsInsteadOfUnfilteredModuleMaterials() {
    var price = module("PRICE"); price.setRequirementReasonCode("TECHNICAL_BOM_PRICE_CHECKED");
    when(tasks.findModules(2L)).thenReturn(List.of(price, module("SOLDER")));
    when(content.solder(draft)).thenReturn(solder("EXCLUDED_CHILD"));
    bomGaps();
    var result = service.check(task, product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).extracting(TechnicalDataPriceRequirement::materialNo)
        .containsExactly("GLASS", "MISSING");
    verify(prices, never()).calculateMaterialUnitPrice(eq("EXCLUDED_CHILD"), any(), any(), any(), any(), any(), any(), any());
    verify(preparation, never()).generate(any());
  }

  @Test void emptyPricingScopeIsNotReportedAsAllPricesAvailable() {
    var prepared = bomGaps(); prepared.setGaps(List.of()); prepared.getSummary().setStatus("SUCCESS");
    assertThat(service.checkComposedBom(task, product).issues()).contains("尚未生成实际计价物料，不能判定价格已齐全");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"RAW_PRICE_ERROR", "SCRAP_PRICE_ERROR"})
  void composedManufacturingDependencyCanBeFilledWhileAnotherQuoteWaitsForApproval(String reason) {
    var prepared = bomGaps();
    var gap = new PricePrepareGap(); gap.setGapMaterialCode("PART"); gap.setGapType("PRICE_SOURCE_ERROR");
    gap.setReasonCode(reason); gap.setMessage("原补录尚未全部提交：价格"); prepared.setGaps(List.of(gap));
    var waiting = MakePartMaterialPriceResolveResult.miss("PART", "ERROR", "原补录尚未全部提交：价格", null);
    waiting.setFailureReason("WAITING");
    when(prices.calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(), any())).thenReturn(waiting);
    when(ownership.source("PART","210","COMMERCIAL","只","CNY")).thenReturn(new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceOwner(
        "PART", 41L, 42L, 43L, "王工", "READY", "PENDING", 44L, "210", "COMMERCIAL", "只", "CNY", "SOURCE-PRODUCT"));
    var original = new QuoteTechDataVersion(); original.setId(44L); original.setProductId(42L); original.setVersionStatus("DRAFT");
    when(repository.findVersion(44L)).thenReturn(Optional.of(original));
    when(content.prices(original)).thenReturn(new Prices(List.of(new PriceItem("source", "PART", "210", "只", "CNY",
        "FIXED", BigDecimal.TEN, null, null, null, null, null, null))));
    var result = service.checkComposedBom(task, product);
    assertThat(result.issues()).isEmpty();
    assertThat(result.items()).singleElement().satisfies(row -> {
      assertThat(row.status()).isEqualTo("MISSING"); assertThat(row.unitPrice()).isNull();
    });
    verify(prices).calculateMaterialUnitPrice(eq("PART"), any(), any(), any(), any(), any(), any(),
        eq("SCRAP_PRICE_ERROR".equals(reason) ? MakePartMaterialPriceResolveService.Purpose.SCRAP : MakePartMaterialPriceResolveService.Purpose.MATERIAL));
    waiting.setFailureReason("INVALID_INPUT");
    assertThat(service.checkComposedBom(task, product).issues()).isNotEmpty();
    gap.setReasonCode("SOURCE_CONFLICT");
    assertThat(service.checkComposedBom(task, product).issues()).isNotEmpty();
    verify(preparation, never()).generate(any());
  }

  private com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult bomGaps() {
    product.setMaterialNo("TOP");
    when(jdbc.queryForList(anyString(), nullable(Long.class), eq("2026-09")))
        .thenReturn(List.of(Map.of("current_bom_build_batch_id", "build")));
    var prepared = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareCalculationResult();
    var summary = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateResult();
    summary.setStatus("PARTIAL"); prepared.setSummary(summary);
    var missing = new PricePrepareGap(); missing.setGapMaterialCode("MISSING");
    missing.setGapType("MISSING_PRICE"); missing.setReasonCode("MISSING");
    var waiting = new PricePrepareGap(); waiting.setGapMaterialCode("GLASS");
    waiting.setGapType("MISSING_PRICE"); waiting.setReasonCode("WAITING"); waiting.setPriceType("FIXED");
    prepared.setGaps(List.of(missing, waiting));
    when(preparation.calculateForTechnical(any())).thenReturn(prepared);
    return prepared;
  }

  private QuoteTechModule module(String type) {
    var value=new QuoteTechModule(); value.setModuleType(type); value.setCurrentVersionId(3L); return value;
  }
  private Solder solder(String... codes) {
    return new Solder(Arrays.stream(codes).map(code -> new SolderItem(code,code,null,BigDecimal.ONE,"只",null,null,null)).toList(),"MANUAL",null);
  }
}
