package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;

class SinteredBaseSurfaceCostsTest {
  private final org.springframework.jdbc.core.JdbcTemplate jdbc = mock(org.springframework.jdbc.core.JdbcTemplate.class);
  private final CmsCompositionReader reader = new CmsCompositionReader(jdbc);
  private java.util.Map<String,Object> path(long id, String parent, String period, String path, BigDecimal amount) {
    return java.util.Map.of("id",id,"parent_code",parent,"period",period,"path",path,"cents",amount.movePointRight(2),"subject_code","0202");
  }
  @Test void removesOnlyMatchingSubtreeBeforeUpliftAndPreservesOtherBranchesAndSubjects() {
    var mapper=mock(AuxCostItemMapper.class);var surface=row("0202","1.593273");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(
      path(1L,"P","2026-02","P(×1)→ASSEMBLY(×1)→BASE(×1)→020201(自身)(115.9882152)",new BigDecimal("1.159882")),
      path(2L,"P","2026-02","P(×1)→BASE(×1)→0202(自身)(35.56869347);P(×1)→BASE(×1)→RAW(×1)→0202(自身)(0.04965205);P(×1)→BASE(×1)→BLANK(×1)→0202(自身)(0.142);P(×1)→OTHER(×1)→0202(自身)(7.5788)",new BigDecimal("0.433391"))));
    when(mapper.sinteredBaseCodes(eq("COMMERCIAL"),any())).thenReturn(List.of("BASE"));
    var other=row("0201","12");
    SinteredBaseSurfaceCosts.apply(List.of(surface,other),"COMMERCIAL",mapper,reader,null);
    assertThat(surface.getUnitPrice()).isEqualByComparingTo("0.075788");
    assertThat(surface.getExcludedSurfaceAmount()).isEqualByComparingTo("1.517485");
    assertThat(surface.getUnitPrice().multiply(new BigDecimal("1.05")).setScale(6,java.math.RoundingMode.HALF_UP)).isEqualByComparingTo("0.079577");
    assertThat(surface.getExclusionEvidence()).contains("BASE","BLANK").doesNotContain("OTHER");
    assertThat(other.getUnitPrice()).isEqualByComparingTo("12");
    SinteredBaseSurfaceCosts.apply(List.of(surface),"COMMERCIAL",mapper,reader,null);
    assertThat(surface.getUnitPrice()).isEqualByComparingTo("0.075788");
  }
  @Test void noBaseKeepsAmountAndMissingReferencedPathCannotSilentlyInventADeduction() {
    var mapper=mock(AuxCostItemMapper.class);var surface=row("0202","2");
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of());
    assertThatThrownBy(()->SinteredBaseSurfaceCosts.apply(List.of(surface),"COMMERCIAL",mapper,reader,null))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("表面处理费").hasMessageContaining("明细").hasMessageNotContaining("#");
    assertThat(surface.getUnitPrice()).isEqualByComparingTo("2");
  }
  private AuxCostItemDto row(String code,String amount) {
    var row=new AuxCostItemDto();row.setMaterialCode("P");row.setAuxSubjectCode(code);
    row.setSourceTable("cms_product_subject_cost_raw");
    row.setSource("CMS_EFFECTIVE");row.setSourceRowIds("1,2");row.setSourcePeriod("2026-02");row.setUnitPrice(new BigDecimal(amount));return row;
  }

  @Test void cms002SharedPreparationDoesNotRequireSurfaceDetailsBeforeTheProductBomExists() {
    var mapper=mock(com.sanhua.marketingcost.mapper.CostRunManufacturingSourceMapper.class);
    var raw=new com.sanhua.marketingcost.mapper.CostRunManufacturingSourceMapper.BatchAuxRow();
    org.springframework.beans.BeanUtils.copyProperties(row("0202","0.147922"),raw);
    raw.setReadSlot(0);
    when(mapper.selectEffectiveAuxCostItemsBatch(any())).thenReturn(List.of(raw));
    var demand=new CostRunManufacturingSources.Demand(2026,"COMMERCIAL","2026-12",java.util.Set.of("P"),false,true);
    var result=new CostRunManufacturingSources(mapper).readBatch(List.of(demand,demand));
    assertThat(result.getFirst().auxiliary().getFirst().getUnitPrice()).isEqualByComparingTo("0.147922");
    assertThat(result.getFirst().auxiliary().getFirst()).isNotSameAs(result.getLast().auxiliary().getFirst());
  }

  private static final SinteredBaseSurfaceCosts.BomScope QUOTE =
      new SinteredBaseSurfaceCosts.BomScope(1893L, "2026-12", null);

  @Test void noBaseNeedsNoSurfaceBreakdownEvenIfOldSourceIsGone() {
    var mapper = mock(AuxCostItemMapper.class);
    var surface = row("0202", "0.147922");
    surface.setSourceRowIds("1121441");
    when(mapper.surfaceBom("COMMERCIAL", 1893L, "2026-12", null)).thenReturn(List.of(
        new AuxCostItemMapper.BomMaterial("VALVE", "阀座"),
        new AuxCostItemMapper.BomMaterial("ROUGH", "烧结基座毛坯")));
    SinteredBaseSurfaceCosts.apply(List.of(surface), "COMMERCIAL", mapper, reader, QUOTE);
    assertThat(surface.getUnitPrice()).isEqualByComparingTo("0.147922");
    assertThat(surface.getExcludedSurfaceAmount()).isNull();
    verifyNoInteractions(jdbc);
    verify(mapper, never()).sinteredBaseCodes(any(), any());
  }

  @Test void onlyAnActualSinteredBaseCanRemoveChargesFromOldCostPaths() {
    var mapper = mock(AuxCostItemMapper.class);
    var surface = row("0202", "3");
    when(mapper.surfaceBom("COMMERCIAL", 1893L, "2026-12", null)).thenReturn(List.of(
        new AuxCostItemMapper.BomMaterial("BASE", "烧结基座组件")));
    when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(
        path(1L,"P","2026-02","P(×1)→BASE(×1)→GOLD(×1)(100)", BigDecimal.ONE),
        path(2L,"P","2026-02","P(×1)→OLD(×1)(200)", new BigDecimal("2"))));
    SinteredBaseSurfaceCosts.apply(List.of(surface), "COMMERCIAL", mapper, reader, QUOTE);
    assertThat(surface.getUnitPrice()).isEqualByComparingTo("2");
    assertThat(surface.getExclusionEvidence()).contains("GOLD").doesNotContain("→OLD(");
    verify(mapper, never()).sinteredBaseCodes(any(), any());
  }

  @Test void actualBaseWithAbsentOrWrongDetailsStillBlocksOnlyThatProduct() {
    var mapper = mock(AuxCostItemMapper.class);
    when(mapper.surfaceBom("COMMERCIAL", 1893L, "2026-12", null)).thenReturn(List.of(
        new AuxCostItemMapper.BomMaterial("BASE", null)));
    when(mapper.sinteredBaseCodes("COMMERCIAL", List.of("BASE"))).thenReturn(List.of("BASE"));
    for (var detail : List.of(
        path(1L, "OTHER", "2026-02", "BASE(×1)(200)", new BigDecimal("2")),
        path(2L, "P", "2026-02", " ", new BigDecimal("2")),
        path(3L, "P", "2026-03", "BASE(×1)(200)", new BigDecimal("2")),
        path(4L, "P", "2026-02", "BASE(×1)(100)", BigDecimal.ONE))) {
      var surface = row("0202", "2");
      when(jdbc.queryForList(anyString(),any(Object[].class))).thenReturn(List.of(detail));
      assertThatThrownBy(() -> SinteredBaseSurfaceCosts.apply(List.of(surface), "COMMERCIAL", mapper, reader, QUOTE))
          .hasMessageContaining("烧结基座").hasMessageContaining("表面处理费").hasMessageContaining("系统管理员")
          .hasMessageNotContaining("CMS").hasMessageNotContaining("#");
      assertThat(surface.getUnitPrice()).isEqualByComparingTo("2");
    }
  }
}
