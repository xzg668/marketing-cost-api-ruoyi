package com.sanhua.marketingcost.service.reprice;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;

class MonthlyCostComparisonProjectionTest {
  final MonthlyCostComparisonProjection projection=new MonthlyCostComparisonProjection(new MonthlyCostComparisonSalary(new ObjectMapper()));
  MonthlyCostComparisonInputs.Loaded legacy(boolean savedPath) {
    var v=new QuoteCostRunVersion();v.setId(1L);v.setOaNo("OA");v.setOaFormItemId(1L);v.setProductCode("000A");v.setBusinessUnitType("COMMERCIAL");v.setPricingMonth("2026-10");v.setTrialFinishedAt(LocalDateTime.now());
    var p=new CostRunPartItem();p.setId(2L);p.setPartCode("000B");p.setPartName("B");p.setBomRowId(77L);p.setPricePrepareItemId(88L);p.setQty(BigDecimal.ONE);p.setAmount(new BigDecimal("12.30"));
    var bom=new BomCostingRow();bom.setId(77L);bom.setPath("000A/000B");bom.setUnit("件");
    return new MonthlyCostComparisonInputs.Loaded(new MonthlyCostVersionService.Stored(v,null,List.of(p),List.of()),null,
        savedPath?Map.of(77L,bom):Map.of(),List.of(),List.of(),Map.of());
  }
  @Test void savedOemAdjustmentWinsOverAnUnappliedTechnicalClassificationOnlyOnThatVersion() {
    var old = legacy(true);
    var tech = new EffectiveTechnicalDataInput(1L, 22L, 1, "2026-10", "TECH", "approved", null,
        false, false, false, null, null, null, List.of(), List.of(), List.of(), null, null,
        "非标品", List.of(), List.of());
    var calc = new MonthlyProductCost.Result("saved", "saved", null, null, List.of(), List.of(), Set.of(),
        List.of(), List.of(), null, null, null, null, null, null, null, tech);
    var snapshot = new MonthlyCostVersionService.Snapshot(1, "COMMERCIAL", 1L, "RUN1", "OA", 1L, "000A",
        "2026-10", calc, List.of(), Map.of());
    var adjusted = new CostRunCostItem();
    adjusted.setCostCode("ADJUSTED_MANUFACTURE_COST");
    adjusted.setSourceTable("lp_quote_item_oem");
    adjusted.setRemark("报价行已选 OEM，按标准品核算，系数 1.0；属性=标准品");
    var saved = new MonthlyCostVersionService.Stored(old.saved().version(), snapshot, old.saved().parts(), List.of(adjusted));
    var input = new MonthlyCostComparisonInputs.Loaded(saved, null, old.bomRows(), List.of(), List.of(), Map.of());
    assertThat(projection.product(input).productProperty()).isEqualTo("标准品");
    adjusted.setSourceTable("lp_quote_tech_data_version");
    adjusted.setRemark("补录资料；属性=非标品");
    assertThat(projection.product(input).productProperty()).isEqualTo("非标品");
  }

  @Test void missingHistoricalPathRetainsItsSavedAmountWithoutGuessingFromThePreparationId(){
    var result=projection.project(legacy(false));
    assertThat(result.lines()).singleElement().satisfies(line->{
      assertThat(line.key().pricingPaths()).isEmpty();
      assertThat(line.key().unmatchedKey()).isEqualTo("LEGACY:1:2");
      assertThat(line.amounts().get(MonthlyCostComparison.Metric.MATERIAL)).isEqualByComparingTo("12.30");
    });
  }
  @Test void nullHistoricalBomReferenceDoesNotBlockTheOtherProductsInAReport(){
    var input=legacy(false);input.saved().parts().getFirst().setBomRowId(null);
    assertThat(projection.project(input).lines()).singleElement().satisfies(line->{
      assertThat(line.key().unmatchedKey()).isEqualTo("LEGACY:1:2");
      assertThat(line.amounts().get(MonthlyCostComparison.Metric.MATERIAL)).isEqualByComparingTo("12.30");
    });
  }
  @Test void savedHistoricalPathAndMaterialAmountArePreservedWithoutInventingProductFees(){
    var p=projection.project(legacy(true));assertThat(p.lines().getFirst().key().pricingPaths()).containsExactly("000A/000B");
    assertThat(p.lines().getFirst().amounts().get(MonthlyCostComparison.Metric.MATERIAL)).isEqualByComparingTo("12.30");
    assertThat(p.product().amounts().get(MonthlyCostComparison.Metric.DIRECT_LABOR)).isNull();
  }
}
