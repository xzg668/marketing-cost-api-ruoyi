package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalDataPackageSourceCheckTest {
  private final TechnicalDataPackageSourceQuery sources = mock(TechnicalDataPackageSourceQuery.class);
  private final ElectronicDrawingWorkflowContextPort drawings = mock(ElectronicDrawingWorkflowContextPort.class);
  private final QuoteBomSupplementDetailMapper details = mock(QuoteBomSupplementDetailMapper.class);
  private final MaterialMasterRawMapper materials = mock(MaterialMasterRawMapper.class);
  private final TechnicalDataSharedModules shared = mock(TechnicalDataSharedModules.class);
  private final com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService monthlyDetails = mock(com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService.class);
  private final com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper monthlySnapshots = mock(com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper.class);
  private final com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope repriceBom = new com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope(mock(com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper.class), details, mock(com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher.class));
  private final TechnicalDataPackageSourceCheck check = new TechnicalDataPackageSourceCheck(sources,
      drawings, details, materials, new OaMessageCodec(new ObjectMapper().findAndRegisterModules()), shared,
      repriceBom, monthlyDetails, monthlySnapshots);
  private final QuoteBomReadContext context = new QuoteBomReadContext(1L, 2L, "OA", "2026-09", "COMMERCIAL",
      "PRODUCT", "产品", null, null, "210", "COMMERCIAL", LocalDate.of(2026, 9, 1), LocalDateTime.now());

  @Test void repricingChecksTheChosenU9SnapshotWithoutQueryingOriginalBomAgain() {
    var form=new com.sanhua.marketingcost.entity.OaForm();form.setId(1L);form.setBusinessUnitType("COMMERCIAL");
    var item=new com.sanhua.marketingcost.entity.OaFormItem();item.setId(2L);
    var bom=new com.sanhua.marketingcost.entity.QuoteBomStatus();bom.setSyncRecordId(51L);
    bom.setCostPeriodMonth("2026-09");bom.setBomSource("U9");
    var input=new com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomService.Input(form,item,
        new com.sanhua.marketingcost.service.ingest.QuoteBomContext("2026-09","PRODUCT",null,"",context.organization()));
    var calculation=new com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation(
        "MRP1130-test","a".repeat(64),input,bom,LocalDateTime.of(2026,9,1,0,0));
    var parent=new com.sanhua.marketingcost.entity.BomRawHierarchy();parent.setMaterialCode("PK");
    parent.setPriceOrgCode("210");parent.setPath("/PRODUCT/PK/");parent.setLevel(1);
    var child=new com.sanhua.marketingcost.entity.BomRawHierarchy();child.setMaterialCode("BOX");
    child.setParentCode("PK");child.setPriceOrgCode("210");child.setPath("/PRODUCT/PK/BOX/");child.setLevel(2);
    when(monthlyDetails.load(51L)).thenReturn(List.of(parent,child));
    var master=new com.sanhua.marketingcost.entity.MaterialMasterRaw();master.setMaterialCode("PK");master.setMainCategoryName("包装组件");
    when(materials.selectByLatestBatchAndCodes(anyCollection(),isNull(),eq("COMMERCIAL"))).thenReturn(List.of(master));
    repriceBom.use(calculation,()-> {
      var result=check.check(context,TechnicalDataAvailability.AVAILABLE);
      assertThat(result.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
      assertThat(result.sourceReference()).isEqualTo("MONTHLY_BOM:51");
      return null;
    });
    verifyNoInteractions(sources,drawings);
  }

  @Test void existingBomWithoutPackageIsMissingButReadFailureIsNeverTreatedAsMissing() {
    when(sources.inspectProduct("PRODUCT", "2026-09", "COMMERCIAL", "210"))
        .thenReturn(new TechnicalDataPackageSourceQuery.ProductPackaging(List.of(), List.of()));
    assertThat(check.check(context, TechnicalDataAvailability.AVAILABLE).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    when(sources.inspectProduct(anyString(), anyString(), anyString(), anyString())).thenThrow(new IllegalStateException("timeout"));
    assertThat(check.check(context, TechnicalDataAvailability.AVAILABLE).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  @Test void ordinaryCostingChecksTheFirstMonthlyBomInsteadOfTodaysReplacement() {
    var snapshot=new com.sanhua.marketingcost.entity.QuoteBomMonthlySnapshot();snapshot.setId(61L);
    snapshot.setSyncStatus("SUCCESS");snapshot.setActiveFlag(1);
    when(monthlySnapshots.selectU9MonthlyByIdentity(anyString())).thenReturn(snapshot);
    var parent=new com.sanhua.marketingcost.entity.BomRawHierarchy();parent.setMaterialCode("PK");
    parent.setPriceOrgCode("210");parent.setPath("/PRODUCT/PK/");parent.setLevel(1);
    var child=new com.sanhua.marketingcost.entity.BomRawHierarchy();child.setMaterialCode("OLD-BOX");
    child.setParentCode("PK");child.setPriceOrgCode("210");child.setPath("/PRODUCT/PK/OLD-BOX/");child.setLevel(2);
    when(monthlyDetails.load(61L)).thenReturn(List.of(parent,child));
    var master=new com.sanhua.marketingcost.entity.MaterialMasterRaw();master.setMaterialCode("PK");master.setMainCategoryName("包装组件");
    when(materials.selectByLatestBatchAndCodes(anyCollection(),isNull(),eq("COMMERCIAL"))).thenReturn(List.of(master));
    var result=check.check(context,TechnicalDataAvailability.AVAILABLE);
    assertThat(result.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    assertThat(result.sourceReference()).isEqualTo("MONTHLY_BOM:61");
    verifyNoInteractions(sources,drawings);
  }

  @Test void noU9BomCanSupplementPackagingWithoutRootTypeOrDrawing() {
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(check.check(context, TechnicalDataAvailability.ERROR).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }

  @Test void unconfirmedU9DoesNotBecomeMissingPackaging() {
    assertThat(check.check(context, TechnicalDataAvailability.UNCONFIRMED).availability()).isEqualTo(TechnicalDataAvailability.UNCONFIRMED);
    verifyNoInteractions(drawings, details, materials, sources);
  }

  @Test void sharedDrawingUsesOriginalQuoteItemAndMonthForPackageAssessment() {
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("DRAWING_BOM"))).thenReturn(owner("COMMERCIAL", "210", 90L, "2026-08"));
    verifiedPackage(90L, "2026-08");
    var result = check.check(context, TechnicalDataAvailability.MISSING);
    assertThat(result.availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    assertThat(result.sourceReference()).isEqualTo("DRAWING:42");
    verify(drawings).load(90L, "COMMERCIAL", "210", "2026-08");
    verify(drawings, never()).load(2L, "COMMERCIAL", "210", "2026-09");
  }

  @Test void sameQuoteItemInAnotherMonthStillUsesOriginalDrawingMonth() {
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("DRAWING_BOM"))).thenReturn(owner("COMMERCIAL", "210", 2L, "2026-08"));
    verifiedPackage(2L, "2026-08");
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability())
        .isEqualTo(TechnicalDataAvailability.AVAILABLE);
    verify(drawings).load(2L, "COMMERCIAL", "210", "2026-08");
  }

  @Test void sharedDrawingCannotCrossBusinessUnitOrPriceOrganization() {
    for (var owner : List.of(owner("HOUSEHOLD", "210", 90L, "2026-09"),
        owner("COMMERCIAL", "220", 90L, "2026-09"))) {
      when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("DRAWING_BOM"))).thenReturn(owner);
      var result = check.check(context, TechnicalDataAvailability.MISSING);
      assertThat(result.availability()).isEqualTo(TechnicalDataAvailability.ERROR);
      assertThat(result.reason()).contains("组织与本报价不一致");
    }
    verifyNoInteractions(drawings, details, materials);
  }

  @Test void failedSharedLookupIsAnErrorAndNeverFallsBackToCurrentDrawing() {
    when(shared.find(any(TechnicalDataSharedModules.Scope.class), eq("DRAWING_BOM"))).thenThrow(new IllegalStateException("database failed"));
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability())
        .isEqualTo(TechnicalDataAvailability.ERROR);
    verifyNoInteractions(drawings, details, materials);
  }

  private TechnicalDataSharedModuleRepository.Owner owner(String unit, String org, long item, String month) {
    return new TechnicalDataSharedModuleRepository.Owner(11L, 12L, 13L, item, "PRODUCT", "DRAWING_BOM",
        "SUBMITTED", "SUBMITTED", 100L, "技术员", 21L, "SUBMITTED", unit, org, month);
  }

  private void verifiedPackage(long item, String month) {
    var drawing = new ElectronicDrawingWorkContext(11L, 1, 21L, 42L, 1L, item,
        "TASK", "OA", "PRODUCT", null, "产品", null, null, "NON_BARE", "COMMERCIAL", month,
        "210", "COMMERCIAL", "COMMERCIAL", "210", true, true, "READY_FOR_COSTING", "COSTING",
        null, null, "verified");
    when(drawings.load(item, "COMMERCIAL", "210", month)).thenReturn(drawing);
    var parent = new com.sanhua.marketingcost.entity.QuoteBomSupplementDetail();
    parent.setMaterialCode("PK"); parent.setPath("/PRODUCT/PK/"); parent.setLevel(1);
    var child = new com.sanhua.marketingcost.entity.QuoteBomSupplementDetail();
    child.setMaterialCode("BOX"); child.setParentCode("PK"); child.setPath("/PRODUCT/PK/BOX/"); child.setLevel(2);
    when(details.selectList(any())).thenReturn(List.of(parent, child));
    var material = new com.sanhua.marketingcost.entity.MaterialMasterRaw();
    material.setMaterialCode("PK"); material.setMainCategoryName("包装组件");
    when(materials.selectByLatestBatchAndCodes(java.util.Set.of("PK", "BOX"), null, "COMMERCIAL"))
        .thenReturn(List.of(material));
  }

  @Test void alreadyVerifiedDrawingPackageIsReusedWithoutProductTypeClassification() {
    var drawing = new ElectronicDrawingWorkContext(11L, 1, 21L, 42L, 1L, 2L,
        "TASK", "OA", "PRODUCT", null, "产品", null, null, "BARE", "COMMERCIAL", "2026-09",
        "210", "COMMERCIAL", "COMMERCIAL", "210", true, true, "READY_FOR_COSTING", "COSTING",
        null, null, "verified");
    when(drawings.load(any(), any(), any(), any())).thenReturn(drawing);
    var parent = new com.sanhua.marketingcost.entity.QuoteBomSupplementDetail();
    parent.setMaterialCode("PK"); parent.setPath("/PRODUCT/PK/"); parent.setLevel(1);
    var child = new com.sanhua.marketingcost.entity.QuoteBomSupplementDetail();
    child.setMaterialCode("BOX"); child.setParentCode("PK"); child.setPath("/PRODUCT/PK/BOX/"); child.setLevel(2);
    when(details.selectList(any())).thenReturn(List.of(parent, child));
    var material = new com.sanhua.marketingcost.entity.MaterialMasterRaw(); material.setMaterialCode("PK");
    material.setMainCategoryName("包装组件");
    when(materials.selectByLatestBatchAndCodes(java.util.Set.of("PK", "BOX"), null, "COMMERCIAL")).thenReturn(List.of(material));
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability()).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    verify(materials).selectByLatestBatchAndCodes(java.util.Set.of("PK", "BOX"), null, "COMMERCIAL");
    verify(materials, never()).selectPackageComponentParentsByCodes(any(), any(), any());

    var emptyParent = new com.sanhua.marketingcost.entity.QuoteBomSupplementDetail();
    emptyParent.setMaterialCode("PK"); emptyParent.setPath("/PRODUCT/OTHER/PK/"); emptyParent.setLevel(2);
    when(details.selectList(any())).thenReturn(List.of(parent, child, emptyParent));
    var missing = check.check(context, TechnicalDataAvailability.MISSING);
    assertThat(missing.availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(missing.reason()).contains("PK");
    when(details.selectList(any())).thenReturn(List.of(parent, child));

    material.setMainCategoryName("普通组件");
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    material.setMainCategoryName("包装组件");
    child.setParentCode("OTHER");
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    when(materials.selectByLatestBatchAndCodes(anyCollection(), isNull(), eq("COMMERCIAL")))
        .thenThrow(new IllegalStateException("source unavailable"));
    assertThat(check.check(context, TechnicalDataAvailability.MISSING).availability()).isEqualTo(TechnicalDataAvailability.ERROR);
  }
}
