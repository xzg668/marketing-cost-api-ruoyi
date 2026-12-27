package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.dto.AuxCostItemDto;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class CmsShapeCostAdjustmentTest {
  JdbcTemplate jdbc=mock(JdbcTemplate.class);
  CmsShapeCostAdjustment adjustment=new CmsShapeCostAdjustment(jdbc);
  private Map<String,Object> row(String path,String amount) {
    return Map.of("id",10L,"parent_code","P","period","2026-11","path",path,"cents",new BigDecimal(amount).movePointRight(2),"subject_code","0201");
  }
  private CmsCostSourceEffective salary(String amount) {
    var s=new CmsCostSourceEffective();s.setParentCode("P");s.setPeriod("2026-11");
    s.setSourceTable("cms_workshop_labor_raw");s.setSourceRowIds("10");s.setAmountYuan(new BigDecimal(amount));return s;
  }
  private AuxCostItemDto auxiliary(String amount) {
    var s=new AuxCostItemDto();s.setMaterialCode("P");s.setSourcePeriod("2026-11");s.setSource("CMS_EFFECTIVE");
    s.setAuxSubjectCode("0201");s.setSourceTable("cms_product_subject_cost_raw");s.setSourceRowIds("10");s.setUnitPrice(new BigDecimal(amount));return s;
  }
  @Test void deductsChangedMaterialsOwnHoursAndKeepsChildAndOtherBranch() {
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row(
        "P(×1)→A(×2)→WORK(自身)(20);P(×1)→A(×2)→C(×1)→WORK(自身)(10);P(×1)→A10(×1)→WORK(自身)(10)","8")));
    var original=salary("8");var result=adjustment.salary(original,"COMMERCIAL",Map.of("A",new BigDecimal("2")));
    assertThat(result.getAmountYuan()).isEqualByComparingTo("4");
    assertThat(result.getShapeExcludedAmount()).isEqualByComparingTo("4");
    assertThat(result.getShapeExclusionRows().getFirst().get("path")).isEqualTo("P(×1)→A(×2)→WORK(自身)(20)");
    assertThat(original.getAmountYuan()).isEqualByComparingTo("8");assertThat(original.getShapeExcludedAmount()).isNull();
  }
  @Test void quantitiesAlreadyInCmsPathsAreNotMultipliedAgain() {
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row("P(×1)→A(×2)→WORK(自身)(20)","4")));
    var result=adjustment.salary(salary("4"),"COMMERCIAL",Map.of("A",new BigDecimal("2")));
    assertThat(result.getAmountYuan()).isEqualByComparingTo("0");
    assertThat(result.getShapeExcludedAmount()).isEqualByComparingTo("4");
  }
  @Test void auxiliaryOnlyDeductsOwnShareBeforeUplift() {
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row(
        "P(×1)→A(×1)→0201(自身)(200);P(×1)→A(×1)→C(×1)→0201(自身)(300)","5")));
    var original=auxiliary("5");var result=adjustment.auxiliary(original,"COMMERCIAL",Map.of("A",BigDecimal.ONE));
    assertThat(result.getUnitPrice()).isEqualByComparingTo("3");
    assertThat(result.getShapeExcludedAmount()).isEqualByComparingTo("2");
    assertThat(original.getUnitPrice()).isEqualByComparingTo("5");
    assertThat(CmsCostCompositions.auxiliary(result).excludedAmount()).isEqualTo("2.000000");
  }
  @Test void existingSurfaceExclusionIsNotDeductedTwice() {
    String own="P(×1)→A(×1)→0202(自身)(200)";
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row(own+";P(×1)→C(×1)→0202(自身)(300)","5")));
    var source=auxiliary("3");source.setExcludedSurfaceAmount(new BigDecimal("2"));source.setExclusionEvidence("CMS #10："+own);
    assertThat(adjustment.auxiliary(source,"COMMERCIAL",Map.of("A",BigDecimal.ONE))).isSameAs(source);
  }
  @Test void missingSourceIdsBlocksInsteadOfDeductingUnrelatedTotal() {
    var source=salary("2");source.setSourceRowIds(null);
    assertThatThrownBy(()->adjustment.salary(source,"COMMERCIAL",Map.of("A",BigDecimal.ONE)))
        .hasMessageContaining("产品 P").hasMessageContaining("明细不全").hasMessageContaining("重新核算");
  }
  @Test void noShapeChangesRetainsExistingPathWithoutAdditionalReads() {
    var source=salary("8");assertThat(adjustment.salary(source,"COMMERCIAL",Map.of())).isSameAs(source);
    verifyNoInteractions(jdbc);
  }

  @Test void cms002UnrelatedWageIsNotCountedOrIdentifiedByTheOldRecordNumber() {
    var wage=salary("2");
    wage.setSourceType("SALARY_DIRECT");
    wage.setParentCode("1109900000159");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row("other","2")));
    assertThatThrownBy(()->adjustment.salary(wage,"COMMERCIAL",Map.of("202850188",BigDecimal.ONE)))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("1109900000159").hasMessageContaining("直接工资")
        .hasMessageContaining("明细不全").hasMessageContaining("系统管理员").hasMessageContaining("重新核算")
        .hasMessageNotContaining("CMS").hasMessageNotContaining("归属");
  }

  @Test void cms002ShapeChangesStillRequireAuxiliaryEvidenceEvenWithoutSinteredBases() {
    var source=auxiliary("0.147922");source.setAuxSubjectCode("0202");source.setAuxSubjectName("表面处理类");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of());
    assertThatThrownBy(()->adjustment.auxiliary(source,"COMMERCIAL",Map.of("A",BigDecimal.ONE)))
        .hasMessageContaining("表面处理").hasMessageContaining("系统管理员").hasMessageContaining("辅料")
        .hasMessageNotContaining("CMS");
  }

  @Test void reloadWithNewIdsFindsTheSameWageByUnitProductAndAdoptedPeriod() {
    var wage=salary("8");
    wage.setSourceRowIds("98891");
    when(jdbc.queryForList(contains("parent_code=?"),any(Object[].class))).thenReturn(List.of(
        row("P(×1)→A(×1)(20);P(×1)→C(×1)(20)", "8")));
    var result = adjustment.salary(wage,"COMMERCIAL",Map.of("A",BigDecimal.ONE));
    assertThat(result.getAmountYuan()).isEqualByComparingTo("4");
    assertThat(result.getShapeExclusionRows().getFirst()).containsEntry("sourceId","10");
    assertThat(wage.getSourceRowIds()).isEqualTo("98891");
  }

  @Test void partialReloadCannotUseAPartialWageOrDeductFromAnotherSubject() {
    var wage=salary("8");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row("P(×1)→A(×1)(20)", "3")));
    assertThatThrownBy(()->adjustment.salary(wage,"COMMERCIAL",Map.of("A",BigDecimal.ONE)))
        .hasMessageContaining("工资").hasMessageContaining("合计").hasMessageContaining("重新核算");
    var aux=auxiliary("3");aux.setAuxSubjectCode("0202");
    var other=new HashMap<>(row("P(×1)→A(×1)(300)", "3"));other.put("subject_code","0205");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(other));
    assertThatThrownBy(()->adjustment.auxiliary(aux,"COMMERCIAL",Map.of("A",BigDecimal.ONE)))
        .hasMessageContaining("表面处理").hasMessageContaining("明细");
  }

  @Test void directWageUsesThePublishedCentRoundingEvenWhenImportedYuanWasTruncated() {
    var line = new HashMap<>(row("P(×1)→A(×1)(10)", "0.059040"));
    line.put("cents", new BigDecimal("5.904050"));
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(line));
    var result = adjustment.salary(salary("0.059041"),"COMMERCIAL",Map.of("A",BigDecimal.ONE));
    assertThat(result.getShapeExcludedAmount()).isEqualByComparingTo("0.059041");
    assertThat(result.getAmountYuan()).isZero();
  }

  @Test void equalTotalAloneDoesNotIdentifyTheCompleteOriginalGroup() {
    var source = salary("8");
    source.setSourceRowIds("[18,19]");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(row("P(×1)→A(×1)(10)","8")));
    assertThatThrownBy(()->adjustment.salary(source,"COMMERCIAL",Map.of("A",BigDecimal.ONE)))
        .hasMessageContaining("明细").hasMessageContaining("重新核算");
  }
}
