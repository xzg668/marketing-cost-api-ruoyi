package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.dto.FurnaceType;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.ItemEvidence;
import com.sanhua.marketingcost.service.furnace.FurnaceMaterialMaster;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository.FurnaceRecord;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository.Owner;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalFurnaceCatalogTest {
  private final TechnicalDataSharedModuleRepository repository = mock(TechnicalDataSharedModuleRepository.class);
  private final TechnicalDataSharedModules shared = mock(TechnicalDataSharedModules.class);
  private final TechnicalDataVersionContentCodec codec = mock(TechnicalDataVersionContentCodec.class);
  private final TechnicalDataCostingSources sources = mock(TechnicalDataCostingSources.class);
  private final FurnaceMaterialMaster master = mock(FurnaceMaterialMaster.class);
  private final TechnicalFurnaceCatalog catalog = new TechnicalFurnaceCatalog(repository,shared,codec,sources,master);

  private FurnaceRecord record(long id, String code, boolean approved, FurnaceType type) {
    var owner = new Owner(id,id,id,id,code,"AUXILIARY","SUBMITTED","SUBMITTED",1L,"技术员",id,
        "SUBMITTED","COMMERCIAL","210","2026-01");
    when(shared.confirmed(owner)).thenReturn(approved);
    String key = Long.toString(id);
    var part = new FurnaceCostSheet.Part("接管", "001", "炉焊", "1", type);
    var line = new FurnaceCostSheet.Line(part, "25200", "0.0064", "0.0084", "0.0148", "0.0155");
    var sheet = type == null ? null : new FurnaceCostSheet(
        "2026", 1, "161", "211", 28, "1380", 7, "0.05", List.of(line), "0.0155");
    when(codec.readAuxiliaryEvidence(key)).thenReturn(
        new ItemEvidence(key, null, null, sheet, type == null ? true : null));
    return new FurnaceRecord(owner,"同型号",key);
  }

  @Test void 先选每个料号最新已确认的工艺再分炉型且明确选否后不回退() {
    var rows = List.of(record(6,"A",true,null), record(5,"B",false,null),
        record(4,"B",true,FurnaceType.PART_STAINLESS), record(3,"B",true,FurnaceType.PART_BRASS),
        record(2,"A",true,FurnaceType.PART_BRASS), record(1,"C",true,FurnaceType.PART_BRASS));
    when(repository.furnaces("210",null)).thenReturn(rows);
    assertThat(catalog.processes()).extracting(FurnaceCostSheet.Part::furnaceType)
        .containsExactly(FurnaceType.PART_STAINLESS, FurnaceType.PART_BRASS);
  }

  @Test void 旧四通阀工艺按料品档案补齐炉型且不改已保存金额或替部品猜炉型() {
    var legacy = new FurnaceCostSheet.Part("阀座", "图号19", "炉焊", "19.5");
    var sheet = new FurnaceCostSheet("2026", 1, "228", "274", 28, "1380", 7, "0.05",
        List.of(new FurnaceCostSheet.Line(legacy, "1292.30769231", "0.1764", "0.2120", "0.3884", "0.4078")), "0.4078");
    var record = record(8, "旧成品", true, FurnaceType.VALVE_STAINLESS);
    when(codec.readAuxiliaryEvidence(record.evidence())).thenReturn(new ItemEvidence("8", null, null, sheet, null));
    when(repository.furnaces("210",null)).thenReturn(List.of(record));
    when(master.division("COMMERCIAL","旧成品","同型号"))
        .thenReturn(com.sanhua.marketingcost.service.furnace.FurnaceDivision.VALVE,
            com.sanhua.marketingcost.service.furnace.FurnaceDivision.PARTS);
    assertThat(catalog.processes()).containsExactly(legacy.withType(FurnaceType.VALVE_STAINLESS));
    assertThat(catalog.processes()).isEmpty();
    assertThat(sheet.total()).isEqualTo("0.4078");
    assertThat(sheet.parts().getFirst().furnaceType()).isNull();
  }

  @Test void 无料号时同一型号多个有效料号不自动选取且板换不查商用工艺() {
    var rows = List.of(record(2,"A",true,FurnaceType.PART_BRASS),record(1,"B",true,FurnaceType.PART_STAINLESS));
    when(repository.furnaces("210",10L)).thenReturn(rows);
    for (String org : List.of("210","220")) {
      var context = new QuoteBomReadContext(1L,10L,"测试","2026-06","COMMERCIAL","MODEL:同型号",
          null,null,"同型号",org,null,null,null);
      assertThat(catalog.forCost(context,null)).isNull();
    }
    verify(repository,only()).furnaces("210",10L);
    verifyNoInteractions(master,sources);
  }
}
