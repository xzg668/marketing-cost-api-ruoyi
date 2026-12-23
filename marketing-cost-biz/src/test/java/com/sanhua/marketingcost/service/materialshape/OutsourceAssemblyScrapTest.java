package com.sanhua.marketingcost.service.materialshape;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.U9BomByproductMasterMapper;
import com.sanhua.marketingcost.service.MakePartScrapMappingService;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.settlement.*;
import com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

class OutsourceAssemblyScrapTest {
  final QuoteMaterialShapeInputs shapes=mock(QuoteMaterialShapeInputs.class);
  final MaterialMasterRawMapper masters=mock(MaterialMasterRawMapper.class);
  final MakePartScrapMappingService scraps=mock(MakePartScrapMappingService.class);
  final TechnicalNetWeights netWeights = mock(TechnicalNetWeights.class);
  final U9BomByproductMasterMapper byproducts = mock(U9BomByproductMasterMapper.class);
  final OutsourceScrapInputs inputs = new OutsourceScrapInputs(masters, scraps, netWeights, byproducts,
      new ObjectMapper().findAndRegisterModules());
  final OutsourceScrapPreparation target = new OutsourceScrapPreparation(shapes, inputs, null,
      null, mock(JdbcTemplate.class), new ObjectMapper());

  @Test void singleInputOutsourceUsesTheAdoptedWeightAndKeepsTheOriginalForFinance() {
    var parent = node("PART", "P", "委外加工件", "/P/PART/");
    when(netWeights.find("COMMERCIAL", "210", "PART")).thenReturn(new NetWeightChange(
        new BigDecimal("64"), new BigDecimal("62"), 7L, "技术员", LocalDateTime.now()));
    var evidence = new LinkedHashMap<String,Object>();
    var net = inputs.parentNetWeight("COMMERCIAL", parent.priceOrgCode(), parent.materialCode(), parent.materialName());
    net.recordIn(evidence);
    assertThat(new BigDecimal("70").subtract(net.grams())).isEqualByComparingTo("8");
    assertThat(evidence).containsEntry("originalNetWeightG", new BigDecimal("64"))
        .containsEntry("netWeightSource", "技术更正净重").doesNotContainKey("netWeightSourceId");
    verifyNoInteractions(masters);
  }
  BomSettlementNode node(String code,String parent,String shape,String path) {
    return new BomSettlementNode(1L,"P",parent,code,1,path,BigDecimal.ONE,BigDecimal.ONE,code,null,
        shape,null,null,null,null,null,"主制造","F001",1,0,null,null,null,"210","COMMERCIAL","COMMERCIAL",null);
  }
  @Test void reportsEachMissingInputAndDoesNotHideAnUnexpectedFailure() {
    when(byproducts.exists(any())).thenReturn(true);
    var record = new QuoteBomPreparationRecord();
    record.setOaFormItemId(160L);
    var first = new QuoteMaterialShapeInputs.Choice("210", "A", "OUTSOURCE", 1);
    var second = new QuoteMaterialShapeInputs.Choice("210", "B", "OUTSOURCE", 1);
    when(shapes.read("COMMERCIAL", "2026-12", 160L)).thenReturn(new QuoteMaterialShapeInputs.Catalog(
        List.of(new QuoteMaterialShapeInputs.Source("210", "A", "LINKED", "OUTSOURCE", 1)),
        List.of(first, second)));
    var nodes = List.of(node("A", "P", "委外加工件", "/P/A/"), node("RA", "A", "采购件", "/P/A/RA/"),
        node("B", "P", "委外加工件", "/P/B/"), node("RB", "B", "采购件", "/P/B/RB/"));
    var built = new BomSettlementRowBuildResult(List.of(), List.of(), List.of(), List.of(), null);
    var date = LocalDateTime.of(2026, 12, 1, 0, 0);
    var result = target.prepare(record, nodes, built, "COMMERCIAL", "2026-12", date);
    assertThat(result.issues()).extracting(OutsourceScrapIssue::materialCode).containsExactly("RA", "RB");
    var failure = new org.springframework.dao.DataAccessResourceFailureException("database unavailable");
    when(byproducts.exists(any())).thenThrow(failure);
    assertThatThrownBy(() -> target.prepare(record, nodes, built, "COMMERCIAL", "2026-12", date))
        .isSameAs(failure);
    doReturn(false).when(byproducts).exists(any());
    when(scraps.listMappings("RB", "COMMERCIAL", "2026-12")).thenThrow(failure);
    assertThatThrownBy(() -> target.prepare(record, nodes, built, "COMMERCIAL", "2026-12", date))
        .isSameAs(failure);
  }

  @Test void zeroAppliesOnlyToTheSingleInputOccurrenceAndLeavesOtherLayersIntact() {
    var record = new QuoteBomPreparationRecord();
    record.setOaFormItemId(160L);
    when(shapes.read("COMMERCIAL", "2026-12", 160L)).thenReturn(new QuoteMaterialShapeInputs.Catalog(
        List.of(new QuoteMaterialShapeInputs.Source("210", "A", "FIXED", "OUTSOURCE", 1)),
        List.of(new QuoteMaterialShapeInputs.Choice("210", "A", "OUTSOURCE", 1))));
    var nodes = List.of(node("A", "P", "委外加工件", "/P/A/"), node("R", "A", "采购件", "/P/A/R/"),
        node("A", "X", "委外加工件", "/P/X/A/"), node("R", "A", "采购件", "/P/X/A/R/"),
        node("S", "A", "采购件", "/P/X/A/S/"));
    var own = byproduct("/P/A/old");
    var upper = byproduct("/P/upper");
    var assembly = byproduct("/P/X/A/kept");
    var built = new BomSettlementRowBuildResult(List.of(own, upper, assembly), List.of(), List.of(), List.of(),
        new BomSettlementRowBuildStats(5, 3, 0, 0, 0, 0, 0, 0, 3));
    var result = target.prepare(record, nodes, built, "COMMERCIAL", "2026-12", LocalDateTime.of(2026, 12, 1, 0, 0));
    assertThat(result.issues()).isEmpty();
    assertThat(result.settlement().costingRows()).containsExactly(upper, assembly);
    assertThat(result.settlement().stats().extraRowBucketCount()).isEqualTo(2);
    verifyNoInteractions(masters, netWeights);
  }

  private BomCostingRow byproduct(String path) {
    var row = new BomCostingRow();
    row.setSettlementRowType("BYPRODUCT_EXTRA");
    row.setPath(path);
    return row;
  }
  @Test void outsourcedAssemblyRetainsManufacturedChildrenAndExistingRecoveriesWithoutDemandingSingleRawWeight() {
    var record=new QuoteBomPreparationRecord();record.setOaFormItemId(160L);
    when(shapes.read("COMMERCIAL","2026-11",160L)).thenReturn(new QuoteMaterialShapeInputs.Catalog(
        List.of(new QuoteMaterialShapeInputs.Source("210","201850113","LINKED","OUTSOURCE",1)),
        List.of(new QuoteMaterialShapeInputs.Choice("210","201850113","OUTSOURCE",1))));
    var nodes=List.of(node("201850113","P","委外加工件","/P/201850113/"),
        node("201850157","201850113","制造件","/P/201850113/201850157/"),
        node("RAW","201850157","采购件","/P/201850113/201850157/RAW/"));
    var recovery = byproduct("/P/201850113/201850157/scrap");
    recovery.setQtyPerTop(new BigDecimal("-0.1312"));
    var built=new BomSettlementRowBuildResult(List.of(recovery),List.of(),List.of(),List.of(),null);
    var prepared = target.prepare(record,nodes,built,"COMMERCIAL","2026-11",LocalDateTime.of(2026,11,14,0,0));
    assertThat(prepared.settlement()).isSameAs(built);
    assertThat(prepared.settlement().costingRows().getFirst().getQtyPerTop()).isEqualByComparingTo("-0.1312");
    assertThat(prepared.issues()).isEmpty();
    verifyNoInteractions(masters,scraps);
  }
}
