package com.sanhua.marketingcost.service.jjb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.dto.jjb.JjbReadModel;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomNodeResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomResponse;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.mapper.CostRunTraceSnapshotMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.PricePrepareItemMapper;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class JjbReadServiceManufacturingNetWeightTest {
  private static final String STEEL = "301210230";
  private static final String RAW = "301240292";
  private static final String PIPE = "301210311";
  private static final String BODY = "203259762";
  private static final String STEEL_PATH = "assembly/body/pipe/steel";

  @Test void savedViewUsesPairedWeightsFromTheHighestSoleInputManufactureBeforeTheAssembly() {
    var before = savedRow(STEEL_PATH);
    var result = read(before, branch(), List.of(weight(BODY, "COMMERCIAL", "143.9000"),
        unit(PIPE, "COMMERCIAL", "千克"), unit(PIPE, "PLATE", "克"),
        weight(BODY, "PLATE", "999"), weight("assembly", "COMMERCIAL", "700")));

    assertThat(result).isEqualTo(before.toBuilder().grossWeight("157.01682").netWeight("143.9").build());
    assertThat(result.manufacturing().getFirst()).containsEntry("netWeightG", "1000")
        .containsEntry("grossWeightG", "1001.79292");
  }

  @Test void missingWeightInTheSavedBranchOrganizationLeavesTheOriginalDisplay() {
    var before = savedRow(STEEL_PATH);
    assertThat(read(before, branch(), List.of(weight(BODY, "PLATE", "999"), unit(PIPE, "COMMERCIAL", "千克"),
        weight(PIPE, "COMMERCIAL", "200")))).isEqualTo(before);
  }

  @Test void aCountedInputLeavesBothSavedWeightsTogether() {
    var before = savedRow(STEEL_PATH);
    assertThat(read(before, branch(), List.of(weight(BODY, "COMMERCIAL", "143.9"),
        unit(PIPE, "COMMERCIAL", "只")))).isEqualTo(before);
  }

  @Test void aTopFinishedWeightAboveItsInputLeavesBothSavedWeightsTogether() {
    var before = savedRow(STEEL_PATH);
    assertThat(read(before, branch(), List.of(weight(BODY, "COMMERCIAL", "200"),
        unit(PIPE, "COMMERCIAL", "千克")))).isEqualTo(before);
  }

  @Test void unavailableSavedOccurrenceDoesNotUseAnotherOccurrenceOfTheSameMaterial() {
    var before = savedRow("another/steel");
    assertThat(read(before, branch(), List.of(weight(BODY, "COMMERCIAL", "143.9"),
        unit(PIPE, "COMMERCIAL", "千克")))).isEqualTo(before);
  }

  private static JjbReadModel.Row read(JjbReadModel.Row before, List<QuoteEffectiveBomNodeResponse> nodes,
      List<MaterialMasterRaw> master) {
    var version = new QuoteCostRunVersion();
    version.setId(8L);
    version.setProductCode("assembly");
    var form = new OaForm();
    var item = new OaFormItem();
    var bom = new QuoteEffectiveBomResponse("READY", "OA", 1L, "2026-11", "assembly", null, null,
        null, "210", "COMMERCIAL", null, null, null, null, null, nodes, null, null, null, null);
    var snapshot = new MonthlyCostVersionService.Snapshot(1, "COMMERCIAL", 8L, "run", "OA", 1L,
        "assembly", "2026-11", null, List.of(), Map.of(), bom);
    var stored = new MonthlyCostVersionService.Stored(version, snapshot, List.of(), List.of());
    var access = mock(JjbVersionAccess.class);
    when(access.read("OA", 1L, 8L)).thenReturn(new JjbVersionAccess.Owned(version, form, item, "COMMERCIAL"));
    var versions = mock(MonthlyCostVersionService.class);
    when(versions.read("COMMERCIAL", 8L)).thenReturn(stored);
    var projection = mock(JjbProjection.class);
    when(projection.project(stored, form, item, List.of(), List.of(), null))
        .thenReturn(new JjbReadModel(null, null, List.of(before), List.of(), null, List.of()));
    var materials = mock(MaterialMasterRawMapper.class);
    when(materials.selectByLatestBatchAndCodes(anyCollection(), isNull(), eq("COMMERCIAL"))).thenReturn(master);
    var reader = new JjbReadService(access, versions, projection, mock(CostRunTraceSnapshotMapper.class),
        mock(PricePrepareItemMapper.class), new JjbMeasurementUnits(materials), materials, null);
    return reader.read("OA", 1L, 8L).sheet().rows().getFirst();
  }

  private static JjbReadModel.Row savedRow(String path) {
    return JjbReadModel.Row.builder().key("part").kind("PART").code(STEEL).displayCode(STEEL + "\n【" + RAW + "】")
        .paths(List.of(path)).unit("千克").grossWeight("1001.79292").netWeight("1000")
        .quantity("0.15701682").unitPrice("14.771936").amount("2.319442")
        .manufacturing(List.of(Map.of("childMaterialNo", RAW, "processType", "原材料加工", "netWeightG", "1000",
            "grossWeightG", "1001.79292")))
        .build();
  }

  private static List<QuoteEffectiveBomNodeResponse> branch() {
    return List.of(node("assembly", null, "assembly", "assembly", "MANUFACTURE"),
        node("body", "assembly", "assembly/body", BODY, "MANUFACTURE"),
        node("pipe", "body", "assembly/body/pipe", PIPE, "MANUFACTURE"),
        node("steel", "pipe", "/" + STEEL_PATH + "/", STEEL, "MANUFACTURE"),
        node("raw", "steel", STEEL_PATH + "/raw", RAW, "PURCHASE"),
        node("other", "assembly", "assembly/other", "other", "PURCHASE"));
  }

  private static QuoteEffectiveBomNodeResponse node(String key, String parent, String path, String code, String shape) {
    var quantity = PIPE.equals(code) ? new BigDecimal("0.15701682") : BigDecimal.ONE;
    return new QuoteEffectiveBomNodeResponse(key, parent, null, null, path, code, null, null, quantity, null,
        shape, shape, null, null, null, null, null, null, null, null, null, null, null, null, null, null, null,
        "210", false, List.of(), 0, "MANUFACTURE".equals(shape), null);
  }

  private static MaterialMasterRaw weight(String code, String org, String grams) {
    var row = new MaterialMasterRaw();
    row.setMaterialCode(code);
    row.setOrganizationCode(org);
    row.setGlobalSeg3TheoreticalNetWeight(grams);
    return row;
  }

  private static MaterialMasterRaw unit(String code, String org, String unit) {
    var row = weight(code, org, null);
    row.setUnit(unit);
    return row;
  }
}
