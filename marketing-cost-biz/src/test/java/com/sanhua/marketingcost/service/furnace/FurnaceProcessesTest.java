package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.service.furnace.FurnaceProcesses.Component;
import java.util.List;
import org.junit.jupiter.api.Test;

class FurnaceProcessesTest {
  private final Part tube = new Part("接管","A-01","炉焊","1",PART_BRASS);
  private final Part valve = new Part("阀体","φ28","退火","1",PART_STAINLESS);
  private final Part anneal = new Part("接管","A-01","退火","2",PART_BRASS);
  private final Part stainless = tube.withType(VALVE_STAINLESS);

  @Test void 成品共用接管只保留最新确认的节拍并保留不同工序和炉型() {
    var older = new Part("接管","A-01","炉焊","2",PART_BRASS);
    assertThat(FurnaceProcesses.distinct(List.of(tube,anneal,stainless,older,tube)))
        .containsExactly(tube,anneal,stainless);
  }

  @Test void 甲命中两行乙重复用接管只带一行丙无匹配不补空白行() {
    var history = List.of(tube,valve,stainless);
    var pipe = new Component(" a-01 ", null, null);
    var body = new Component(null, null, "Φ28");
    assertThat(FurnaceProcesses.match(FurnaceDivision.PARTS, List.of(pipe,body),history))
        .containsExactly(tube,valve);
    assertThat(FurnaceProcesses.match(FurnaceDivision.PARTS,List.of(pipe,pipe),history)).containsExactly(tube);
    assertThat(FurnaceProcesses.match(FurnaceDivision.PARTS,List.of(new Component("A-010",null,"")),history)).isEmpty();
    assertThat(FurnaceProcesses.match(FurnaceDivision.VALVE,List.of(pipe,body),history)).containsExactly(stainless);
  }

  @Test void 每个零件按清单图号档案图号档案规格依次匹配且不同工序全部保留() {
    var history = List.of(tube,anneal,valve);
    for (var key : List.of(new Component("A-01","φ28","φ28"),new Component("无","A-01","φ28"),
        new Component(null,"无","A-01"))) {
      assertThat(FurnaceProcesses.match(FurnaceDivision.PARTS, List.of(key),history)).containsExactly(tube,anneal);
    }
  }
}
