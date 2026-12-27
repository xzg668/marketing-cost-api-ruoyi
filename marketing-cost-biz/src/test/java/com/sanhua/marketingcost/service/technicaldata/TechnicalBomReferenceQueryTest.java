package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingU9SubBomPort;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.quotebom.FormalBomReadResult;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomSourceLineDto;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.BomU9SourceMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.FormalBomReadService;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalBomReferenceQueryTest {
  private final FormalBomReadService formal = mock(FormalBomReadService.class);
  private final MaterialMasterRawMapper materials = mock(MaterialMasterRawMapper.class);
  private final BomRawHierarchyMapper hierarchy = mock(BomRawHierarchyMapper.class);
  private final BomU9SourceMapper u9 = mock(BomU9SourceMapper.class);
  private final ElectronicDrawingU9SubBomPort port = query -> ElectronicDrawingU9SubBomPort.SubBomResult.failure(
      ElectronicDrawingU9SubBomPort.Status.NOT_FOUND, query.parentMaterialCode(),"已确认无下级");
  private final TechnicalBomReferenceQuery service = new TechnicalBomReferenceQuery(formal, materials, hierarchy, u9,
      new OaMessageCodec(new ObjectMapper().findAndRegisterModules()), new TechnicalBomSubtree(port, materials));
  private final QuoteBomReadContext context = new QuoteBomReadContext(1L, 2L, "OA-NEW", "2026-11", "COMMERCIAL", "NEW",
      "当前新品", "", "NEW-MODEL", "210", "COMMERCIAL", LocalDate.of(2026,11,1), LocalDateTime.of(2026,11,16,12,0));
  private final java.util.Map<Long, BomRawHierarchy> hierarchyRows = new java.util.HashMap<>();
  private final java.util.Map<String, MaterialMasterRaw> masters = new java.util.HashMap<>();

  @org.junit.jupiter.api.BeforeEach void batchReads() {
    when(hierarchy.selectBatchIds(anyList())).thenAnswer(call ->
        call.<List<Long>>getArgument(0).stream().map(hierarchyRows::get).toList());
    when(materials.selectByLatestBatchAndCodes(anyList(), isNull(), eq("COMMERCIAL"))).thenAnswer(call ->
        call.<List<String>>getArgument(0).stream().map(masters::get).filter(java.util.Objects::nonNull).toList());
  }

  private QuoteBomSourceLineDto line(long id, int level, String parent, String code, String path, String quantity, Long u9Id) {
    var raw = new BomRawHierarchy(); raw.setId(id); raw.setPriceOrgCode("210"); raw.setPath(path); raw.setSourceImportBatchId("BATCH"); raw.setMaterialCode(code); raw.setBomVersion("F001");
    hierarchyRows.put(id, raw);
    var master = new MaterialMasterRaw(); master.setMaterialCode(code); master.setMaterialName(code + "名称"); master.setUnit("kg");
    master.setMaterialModel(code + "-MODEL"); master.setOrganizationCode("COMMERCIAL");
    masters.put(code, master);
    return new QuoteBomSourceLineDto(id, (int) id, level, "TOP", parent, code, code + "名称", "", code + "-MODEL", null,
        level == 1 ? "制造件" : "采购件", "301", "原材料", "kg", "采购件", "主要材料", "主制造", "F001",
        new BigDecimal(quantity), null, null, path, (int) id, id, u9Id, 0, "210", "COMMERCIAL");
  }
  private void source(List<QuoteBomSourceLineDto> lines) {
    when(formal.readReference(eq("TOP"), eq("2026-11"), eq("主制造"), eq(context.bomEffectiveDate()), eq(context.organization())))
        .thenReturn(new FormalBomReadResult("TOP", "2026-11", "主制造", true, lines, null));
  }

  @Test void effectiveDateSelectsTheBomButDoesNotInvalidateUnchangedRows() {
    var root = line(1, 0, "TOP", "TOP", "/TOP/", "1", null);
    var child = line(2, 1, "TOP", "MAKE", "/TOP/MAKE@1/", "3", null);
    source(List.of(root, child));
    var original = service.read(context, "TOP");
    var date = context.bomEffectiveDate().plusDays(2);
    var later = new QuoteBomReadContext(1L, 2L, "OA-NEW", "2026-11", "COMMERCIAL", "NEW",
        "当前新品", "", "NEW-MODEL", "210", "COMMERCIAL", date, date.atStartOfDay());
    var changed = line(2, 1, "TOP", "MAKE", "/TOP/MAKE@1/", "4", null);
    when(formal.readReference("TOP", "2026-11", "主制造", date, context.organization()))
        .thenReturn(new FormalBomReadResult("TOP", "2026-11", "主制造", true, List.of(root, child), null))
        .thenReturn(new FormalBomReadResult("TOP", "2026-11", "主制造", true, List.of(root, changed), null));

    var unchanged = service.read(later, "TOP");
    assertThat(unchanged.evidence().effectiveDate()).isEqualTo(date);
    assertThat(unchanged.evidence().fingerprint()).isEqualTo(original.evidence().fingerprint());
    var revised = service.read(later, "TOP");
    assertThat(revised.rows().getFirst().quantity()).isEqualByComparingTo("4");
    assertThat(revised.evidence().fingerprint()).isNotEqualTo(original.evidence().fingerprint());
  }

  @Test void reimportedHierarchyIdsDoNotInvalidateTheSameBusinessLines() {
    var root = line(1, 0, "TOP", "TOP", "/TOP/", "1", null);
    var child = line(2, 1, "TOP", "PART", "/TOP/PART@1/", "3", null);
    source(List.of(root, child));
    var original = service.read(context, "TOP");
    var reloaded = new ObjectMapper().<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(child);
    reloaded.put("sourceId", 82L).put("sourceRawHierarchyId", 82L).put("lineNo", 99);
    line(82, 1, "TOP", "PART", "/TOP/PART@1/", "3", null);
    source(List.of(root, new ObjectMapper().convertValue(reloaded, QuoteBomSourceLineDto.class)));
    var same = service.read(context, "TOP");
    assertThat(same.sourceLines().get("1").hierarchyId()).isEqualTo(82L);
    assertThat(same.evidence().fingerprint()).isEqualTo(original.evidence().fingerprint());

    reloaded.put("bomVersion", "F002");
    hierarchyRows.get(82L).setBomVersion("F002");
    source(List.of(root, new ObjectMapper().convertValue(reloaded, QuoteBomSourceLineDto.class)));
    assertThat(service.read(context, "TOP").evidence().fingerprint()).isNotEqualTo(original.evidence().fingerprint());
  }

  @Test void onlyAnExplicitlyAbsentReplacementCanAskTheTechnicianForMaterials() {
    var make = new MaterialMasterRaw();
    make.setMaterialCode("NEW-MAKE");
    make.setShapeAttr("制造件");
    make.setMaterialName("替换阀体");
    make.setUnit("只");
    when(materials.selectByLatestBatchAndCodes(List.of("NEW-MAKE"), null, "COMMERCIAL")).thenReturn(List.of(make));
    when(formal.readReference(eq("NEW-MAKE"), any(), any(), any(), any()))
        .thenReturn(new FormalBomReadResult("NEW-MAKE","2026-11","主制造",false,List.of(),"未在 lp_bom_raw_hierarchy 找到正式 BOM"))
        .thenReturn(new FormalBomReadResult("NEW-MAKE","2026-11","主制造",false,List.of(),"跨组织制造 BOM 展开失败"));
    var result = service.catalogBranch(context, "1", new BigDecimal("2"), "NEW-MAKE");
    assertThat(result.row().materialCode()).isEqualTo("NEW-MAKE");
    assertThat(result.children()).isEmpty();
    assertThatThrownBy(() -> service.catalogBranch(context, "1", new BigDecimal("2"), "NEW-MAKE")).hasMessageContaining("跨组织");
  }

  @Test void completeBranchIdentityAndBaseEvidenceArePreservedWithoutOverwritingTarget() {
    var root = line(1, 0, "TOP", "TOP", "/TOP/", "1", null);
    var parent = line(2, 1, "TOP", "MAKE", "/TOP/MAKE@1/", "3", null);
    var raw = line(3, 2, "MAKE", "RAW", "/TOP/MAKE@1/RAW@1/", "2", 10L);
    var duplicateParent = line(4, 1, "TOP", "MAKE", "/TOP/MAKE@2/", "4", null);
    var duplicateRaw = line(5, 2, "MAKE", "RAW", "/TOP/MAKE@2/RAW@1/", "0.5", null);
    source(List.of(root, parent, raw, duplicateParent, duplicateRaw));
    var ods = new BomU9Source(); ods.setId(10L); ods.setPriceOrgCode("210"); ods.setParentMaterialNo("MAKE");
    ods.setChildMaterialNo("RAW"); ods.setBomVersion("F001"); ods.setImportBatchId("BATCH");
    ods.setQtyPerParent(new BigDecimal("2")); ods.setParentBaseQty(new BigDecimal("100")); when(u9.selectBatchIds(List.of(10L))).thenReturn(List.of(ods));
    var result = service.read(context, "TOP");
    assertThat(result.rows()).extracting(TechnicalBomRows.Row::hierarchy).containsExactly("1", "1.1", "2", "2.1");
    assertThat(result.rows().get(1).quantity()).isEqualByComparingTo("0.02");
    var quantities = TechnicalBomRows.cumulativeQuantities(result.rows());
    assertThat(quantities.get("1.1")).isEqualByComparingTo("0.06");
    assertThat(quantities.get("2.1")).isEqualByComparingTo("2");
    assertThat(result.sourceLines().get("1.1").sourceChildQuantity()).isEqualByComparingTo("2");
    assertThat(result.sourceLines().get("1.1").parentBaseQuantity()).isEqualByComparingTo("100");
    assertThat(context.productCode()).isEqualTo("NEW");
    assertThat(ods.getQtyPerParent()).isEqualByComparingTo("2");
    verify(materials, times(2)).selectByLatestBatchAndCodes(anyList(), isNull(), eq("COMMERCIAL"));
    verify(hierarchy).selectBatchIds(List.of(2L, 3L, 4L, 5L));
    verify(u9).selectBatchIds(List.of(10L));
    verify(u9, never()).updateById(any(BomU9Source.class));
  }
  @Test void ambiguousMaterialAndMissingParentAreNotSilentlySelected() {
    var root = line(1, 0, "TOP", "TOP", "/TOP/", "1", null);
    var child = line(2, 2, "MISSING", "RAW", "/TOP/MISSING/RAW/", "1", null);
    source(List.of(root, child));
    assertThatThrownBy(() -> service.read(context, "TOP")).hasMessageContaining("父子关系");
    var master = new MaterialMasterRaw(); master.setMaterialCode("TOP");
    when(materials.selectByLatestBatchAndCodes(List.of("TOP"), null, "COMMERCIAL")).thenReturn(List.of(master, master));
    assertThatThrownBy(() -> service.read(context, "TOP")).hasMessageContaining("唯一有效档案");
  }
  @Test void missingNumericU9IdStillUsesTheExactOriginalBusinessLineBase() {
    com.baomidou.mybatisplus.core.metadata.TableInfoHelper.initTableInfo(
        new org.apache.ibatis.builder.MapperBuilderAssistant(new com.baomidou.mybatisplus.core.MybatisConfiguration(),""),BomU9Source.class);
    var root=line(1,0,"TOP","TOP","/TOP/","1",null);
    var pack=line(2,1,"TOP","PACK","/TOP/PACK@20/","1",null);
    var raw=hierarchyRows.get(2L);raw.setSourceType("U9");raw.setParentCode("TOP");raw.setSortSeq(20);
    raw.setBomPurpose("主制造");raw.setEffectiveFrom(LocalDate.of(2026,10,8));raw.setEffectiveTo(LocalDate.of(9999,12,31));
    var ods=new BomU9Source();ods.setParentBaseQty(new BigDecimal("100"));
    ods.setImportBatchId("BATCH"); ods.setPriceOrgCode("210"); ods.setParentMaterialNo("TOP");
    ods.setChildMaterialNo("PACK"); ods.setChildSeq(20); ods.setBomPurpose("主制造"); ods.setBomVersion("F001");
    ods.setEffectiveFrom(raw.getEffectiveFrom()); ods.setEffectiveTo(raw.getEffectiveTo());
    when(u9.selectList(any())).thenReturn(List.of(ods));source(List.of(root,pack));
    var result=service.read(context,"TOP");
    assertThat(result.rows().getFirst().quantity()).isEqualByComparingTo("0.01");
    assertThat(result.sourceLines().get("1").parentBaseQuantity()).isEqualByComparingTo("100");
    assertThat(result.sourceLines().get("1").u9RowId()).isNull();
    assertThat(raw.getSourceU9RowId()).isNull();
  }

  @Test void baseIsAppliedOnlyToOriginalQuantityAndMustBePositive() {
    assertThat(TechnicalBomReferenceQuery.relative(new BigDecimal("2"), new BigDecimal("100"))).isEqualByComparingTo("0.02");
    assertThat(TechnicalBomReferenceQuery.relative(new BigDecimal("0.02"), null)).isEqualByComparingTo("0.02");
    assertThatThrownBy(() -> TechnicalBomReferenceQuery.relative(BigDecimal.ONE, BigDecimal.ZERO)).hasMessageContaining("底数");
  }
  @Test void formalCrossOrganizationBranchKeepsItsOwnMaterialAndPriceOrganization() {
    var root = line(1, 0, "TOP", "TOP", "/TOP/", "1", null);
    var child = line(2, 1, "TOP", "PLATE-PART", "/TOP/PLATE-PART/", "2", null);
    var mapper = new ObjectMapper();
    var document = mapper.valueToTree(child);
    ((com.fasterxml.jackson.databind.node.ObjectNode) document).put("priceOrgCode", "220").put("materialOrganizationCode", "PLATE");
    child = mapper.convertValue(document, QuoteBomSourceLineDto.class);
    var raw = new BomRawHierarchy(); raw.setId(2L); raw.setPriceOrgCode("220"); raw.setMaterialCode("PLATE-PART"); raw.setBomVersion("F001");
    hierarchyRows.put(2L, raw);
    var master = new MaterialMasterRaw(); master.setMaterialCode("PLATE-PART"); master.setUnit("kg"); master.setOrganizationCode("PLATE");
    when(materials.selectByLatestBatchAndCodes(List.of("PLATE-PART"), null, "PLATE")).thenReturn(List.of(master));
    source(List.of(root, child));
    var result = service.read(context, "TOP");
    assertThat(result.sourceLines().get("1").priceOrgCode()).isEqualTo("220");
    assertThat(result.sourceLines().get("1").materialOrgCode()).isEqualTo("PLATE");
    assertThat(result.rows().getFirst().quantity()).isEqualByComparingTo("2");
    verify(materials, never()).selectByLatestBatchAndCodes(List.of("PLATE-PART"), null, "COMMERCIAL");
  }
}
