package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Solder;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.SolderItem;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalDataMaterialPriceQueryTest {
  private final MakePartMaterialPriceResolveService prices = mock(MakePartMaterialPriceResolveService.class);
  private final TechnicalDataMaterialPriceQuery query = new TechnicalDataMaterialPriceQuery(prices);
  private final ElectronicDrawingWorkContext context = new ElectronicDrawingWorkContext(11L, 1, 21L, 31L, 1L, 11L,
      "TASK", "OA", "TOP", null, null, null, null, null, "FULL_BOM", "2026-09", "210", "COMMERCIAL", "COMMERCIAL", "210",
      true, true, "NEED_TECH", "MATERIALS_MATCHED", null, null, null);

  @Test void sharedRawAndCmsScrapAreCheckedOnceAndRemovingLastReferenceRemovesDemand() throws Exception {
    when(prices.calculateMaterialUnitPrice(eq("RAW"), eq("2026-09"), any(), any(), eq("OA"), eq("COMMERCIAL"), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("RAW", "固定价", new BigDecimal("66"), "现有价格", null));
    when(prices.calculateMaterialUnitPrice(eq("SCRAP"), eq("2026-09"), any(), any(), eq("OA"), eq("COMMERCIAL"), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(MakePartMaterialPriceResolveResult.miss("SCRAP", "MISSING_PRICE", "缺价格", null));
    var content = content("MATCHED");
    var result = query.check(context, content);
    assertThat(result).extracting(row -> row.materialNo() + ":" + row.status()).containsExactly("RAW:OK", "SCRAP:MISSING_PRICE");
    verify(prices, times(2)).calculateMaterialUnitPrice(any(), eq("2026-09"), any(), any(), eq("OA"), eq("COMMERCIAL"),
        argThat(scope -> scope != null && "210".equals(scope.supplierReviews().priceOrgCode())
            && Long.valueOf(11L).equals(scope.supplierReviews().oaFormItemId())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
    verify(prices, times(2)).calculateMaterialUnitPrice(any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class));
    assertThat(query.check(context, new Manufacturing(List.of(content.items().getFirst()), null))).hasSize(2);
    clearInvocations(prices);
    assertThat(query.check(context, new Manufacturing(List.of(), null))).isEmpty();
    verifyNoInteractions(prices);
  }

  @Test void AmbiguousMappingAndFailedLookupNeverBecomeInventedScrapOrZeroPrice() throws Exception {
    when(prices.calculateMaterialUnitPrice(any(), any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class))).thenThrow(new IllegalStateException("source timeout"));
    var result = query.check(context, content("AMBIGUOUS"));
    assertThat(result).hasSize(1);
    assertThat(result.getFirst().materialNo()).isEqualTo("RAW");
    assertThat(result.getFirst().status()).isEqualTo("ERROR");
    assertThat(result.getFirst().unitPrice()).isNull();
  }

  @Test void drawingComponentsCheckRealCodesInTheOrdersPriceContextAndKeepFailuresSeparate() {
    var purchase = MakePartMaterialPriceResolveService.Purpose.MATERIAL;
    when(prices.calculateMaterialUnitPrice(anyString(), eq("2026-09"), any(), any(), eq("OA"), eq("COMMERCIAL"),
        argThat(s -> s != null && "210".equals(s.supplierReviews().priceOrgCode())
            && Long.valueOf(11).equals(s.supplierReviews().oaFormItemId())), eq(purchase)))
        .thenAnswer(call -> switch ((String) call.getArgument(0)) {
          case "301300203" -> MakePartMaterialPriceResolveResult.ok("301300203", "固定价", new BigDecimal("62.9"), "已有价格", null);
          case "741300023" -> MakePartMaterialPriceResolveResult.missingPrice("741300023", "缺价格");
          case "301300030" -> MakePartMaterialPriceResolveResult.miss("301300030", "ERROR", "待核对供货比率", null);
          default -> throw new IllegalStateException("查询失败");
        });
    var rows = query.checkDrawingPurchases(context, List.of("301300203", "741300023", "301300030", "301300031", "301300203"));
    assertThat(rows).extracting(TechnicalDataMaterialPriceQuery.PriceRequirement::status)
        .containsExactly("OK", "MISSING_PRICE", "ERROR", "ERROR");
    assertThat(rows).allMatch(row -> row.role().equals("DRAWING_PURCHASE"));
    assertThat(rows.getFirst().unitPrice()).isEqualByComparingTo("62.9");
    assertThat(rows.get(1).unitPrice()).isNull();
    assertThat(rows.get(2).message()).contains("供货比率");
    verify(prices, times(4)).calculateMaterialUnitPrice(anyString(), any(), any(), any(), any(), any(), any(), eq(purchase));
  }

  @Test void manualRawAndScrapKeepTheirEnteredIdentifiersAndUnitsWithoutMaterialMaster() throws Exception {
    var content = new ObjectMapper().readValue("""
        {"items":[{"rawMaterialNo":"RAW","unit":"KG","evidence":{"manualRaw":true,"rawMaterialSpec":"卷料",
        "manualScrap":true,"scrapStatus":"MATCHED","scrapMappings":[{"materialNo":"SCRAP","unit":"KG"}]}}]}
        """, Manufacturing.class);
    when(prices.calculateDrawingUnitPrice(anyString(),eq("KG"),anyString(),eq("2026-09"),any(),eq("OA"),eq("COMMERCIAL"),any(),any()))
        .thenReturn(MakePartMaterialPriceResolveResult.miss("RAW", "MISSING_PRICE", "待补价格", null));
    assertThat(query.check(context, content)).extracting(TechnicalDataMaterialPriceQuery.PriceRequirement::status)
        .containsExactly("MISSING_PRICE", "MISSING_PRICE");
    verify(prices).calculateDrawingUnitPrice(eq("RAW"),eq("KG"),eq("卷料"),any(),any(),any(),any(),any(),
        eq(MakePartMaterialPriceResolveService.Purpose.MATERIAL));
    verify(prices).calculateDrawingUnitPrice(eq("SCRAP"),eq("KG"),any(),any(),any(),any(),any(),any(),
        eq(MakePartMaterialPriceResolveService.Purpose.SCRAP));
  }

  @Test void savedModelOnlyComponentsUseTheDrawingPriceAndActualPurchaseUnit() throws Exception {
    var saved = new ObjectMapper().readValue("""
        {"items":[],"supplies":[
          {"mode":"PURCHASE","itemNo":"UF-A","unit":"千克","quantityPerParent":0.01},
          {"mode":"PURCHASE","itemNo":"UF-A","unit":"克","quantityPerParent":5},
          {"mode":"PURCHASE","itemNo":"PREVIOUS","unit":"件"},
          {"mode":"PURCHASE","itemNo":"U9","unit":"千克","quantityPerParent":0.1,"catalogMatched":true}]}
        """, Manufacturing.class);
    when(prices.calculateDrawingUnitPrice(eq("DRAW-P:UF-A"), anyString(), eq("整件采购价 · UF-A"), eq("2026-09"),
        any(), eq("OA"), eq("COMMERCIAL"), any(), eq(MakePartMaterialPriceResolveService.Purpose.MATERIAL)))
        .thenAnswer(call -> MakePartMaterialPriceResolveResult.ok("DRAW-P:UF-A", "固定价",
            "克".equals(call.getArgument(1)) ? new BigDecimal("0.012") : new BigDecimal("12"), "型号采购价", null));
    var result = query.checkDrawingPurchaseModels(context, saved);
    assertThat(result).extracting(TechnicalDataMaterialPriceQuery.PriceRequirement::priceUnit).containsExactly("千克", "克");
    assertThat(result).extracting(TechnicalDataMaterialPriceQuery.PriceRequirement::unitPrice)
        .containsExactly(new BigDecimal("12"), new BigDecimal("0.012"));
    assertThat(result).allMatch(row -> "DRAW-P:UF-A".equals(row.materialNo()) && "OK".equals(row.status()));
    verify(prices, times(2)).calculateDrawingUnitPrice(anyString(), anyString(), anyString(), anyString(),
        any(), anyString(), anyString(), any(), eq(MakePartMaterialPriceResolveService.Purpose.MATERIAL));
    verifyNoMoreInteractions(prices);
  }

  @Test void solderUsesTheTaskOrganizationRatherThanTheLoginBusinessUnit() {
    var task = new QuoteTechTask();
    task.setOaNo("OA"); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("220");
    var product = new QuoteTechProduct();
    product.setOaFormItemId(77L); product.setAccountingMonth("2026-10");
    var content = new Solder(List.of(new SolderItem("solder", "SOLDER", null, BigDecimal.ONE, "kg", null, null, null)), "MANUAL", null);
    when(prices.calculateMaterialUnitPrice(eq("SOLDER"), eq("2026-10"), any(), any(), eq("OA"), eq("COMMERCIAL"),
        argThat(scope -> scope != null && "220".equals(scope.supplierReviews().priceOrgCode())
            && Long.valueOf(77L).equals(scope.supplierReviews().oaFormItemId())), org.mockito.ArgumentMatchers.any(com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.class)))
        .thenReturn(MakePartMaterialPriceResolveResult.ok("SOLDER", "固定价", BigDecimal.TEN, "有效固定价", null));
    assertThat(query.check(task, product, content)).singleElement().satisfies(item -> {
      assertThat(item.status()).isEqualTo("OK");
      assertThat(item.unitPrice()).isEqualByComparingTo(BigDecimal.TEN);
    });
  }

  private Manufacturing content(String status) throws Exception {
    String row = "{\"rawMaterialNo\":\"RAW\",\"evidence\":{\"scrapStatus\":\"" + status
        + "\",\"scrapMappings\":[{\"materialNo\":\"SCRAP\",\"unit\":\"kg\"}]}}";
    return new ObjectMapper().readValue("{\"items\":[" + row + "," + row + "]}", Manufacturing.class);
  }
}
