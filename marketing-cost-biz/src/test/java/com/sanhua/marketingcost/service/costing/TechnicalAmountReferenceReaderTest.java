package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.CostAmountComposition;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class TechnicalAmountReferenceReaderTest {
  @Test void manualIndirectWageShowsSavedAmountAndNoteWithoutReadingCms() {
    var jdbc = mock(JdbcTemplate.class);
    var effective = mock(CmsCostSourceEffectiveMapper.class);
    var reader = new TechnicalAmountReferenceReader(jdbc, new ObjectMapper(), effective, new CmsCompositionReader(jdbc));
    String snapshot = """
        {"laborType":"INDIRECT","manual":{"amount":"0.123456","note":"试制辅助工时"}}
        """;
    when(jdbc.queryForList(contains("lp_quote_tech_salary_item"), any(Object[].class))).thenReturn(List.of(
        Map.of("id", 8L, "amount", new BigDecimal("0.123456"), "source_snapshot_json", snapshot)));
    var v = new QuoteCostRunVersion();
    v.setBusinessUnitType("COMMERCIAL");
    var fee = new CostRunCostItem();
    fee.setSourceTable("lp_quote_tech_data_version");
    fee.setSourceId(12L);
    fee.setCostCode("INDIRECT_LABOR");
    fee.setAmount(new BigDecimal("0.123456"));
    var saved = new MonthlyCostVersionService.Stored(v, null, List.of(), List.of(fee));
    var ref = reader.forCost(saved, fee, new CostAmountComposition("SAVED_ROWS", "", "", null, "", List.of(), List.of())).getFirst();
    assertThat(ref.source()).isEqualTo("技术直接填写");
    assertThat(ref.referenceAmount()).isEqualTo("0.123456");
    assertThat(ref.adoptedAmount()).isEqualTo("0.123456");
    assertThat(ref.note()).isEqualTo("试制辅助工时");
    assertThat(ref.materialNo()).isEmpty();
    verifyNoInteractions(effective);
  }

  @Test void frozenSalaryRowsTakePriorityOverAnyRefreshedEffectiveRecord() {
    var jdbc=mock(JdbcTemplate.class);
    var effective=mock(CmsCostSourceEffectiveMapper.class);
    var reader=new TechnicalAmountReferenceReader(jdbc,new ObjectMapper(),effective,new CmsCompositionReader(jdbc));
    String snapshot="""
        {"reference":{"model":"MODEL-A","materialNo":"001","costYear":2026,
         "direct":{"sourceId":45,"subjectCode":"0301","sourceTable":"cms_workshop_labor_raw",
         "sourcePeriod":"2025-12","sourceRowIds":"123","amountYuan":"4.75"}}}
        """;
    when(jdbc.queryForList(contains("lp_quote_tech_salary_item"),any(Object[].class))).thenReturn(List.of(
        Map.of("id",7L,"amount",new BigDecimal("4.50"),"source_snapshot_json",snapshot)));
    when(jdbc.queryForList(contains("FROM cms_workshop_labor_raw"),any(Object[].class))).thenReturn(List.of(
        Map.of("id",123L,"period","2025-12","parent_code","001","workshop_name","装配","yuan",new BigDecimal("4.75"))));
    var v=new QuoteCostRunVersion(); v.setBusinessUnitType("COMMERCIAL");
    var fee=new CostRunCostItem(); fee.setSourceTable("lp_quote_tech_data_version"); fee.setSourceId(12L);
    fee.setCostCode("DIRECT_LABOR"); fee.setAmount(new BigDecimal("4.50"));
    var saved=new MonthlyCostVersionService.Stored(v,null,List.of(),List.of(fee));
    var ref=reader.forCost(saved,fee,new CostAmountComposition("SAVED_ROWS","","",null,"",List.of(),List.of())).getFirst();
    assertThat(ref.source()).isEqualTo("CMS");
    assertThat(ref.model()).isEqualTo("MODEL-A");
    assertThat(ref.referenceAmount()).isEqualTo("4.75");
    assertThat(ref.adoptedAmount()).isEqualTo("4.5");
    assertThat(ref.rows().getFirst()).containsEntry("workshopName","装配").containsEntry("sourceId","123");
    verifyNoInteractions(effective);
  }
}
