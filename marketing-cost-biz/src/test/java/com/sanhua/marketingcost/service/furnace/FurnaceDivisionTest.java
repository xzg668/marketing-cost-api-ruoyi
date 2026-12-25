package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import java.util.List;
import org.junit.jupiter.api.Test;

class FurnaceDivisionTest {
  private final Part row = new Part("接头", "001", "炉焊", "1");

  @Test void 四通阀自动带炉型且不能冒用部品价格() {
    var valve = FurnaceDivision.from(List.of("商用四通阀事业部"));
    assertThat(valve.assign(List.of(row))).containsExactly(row.withType(VALVE_STAINLESS));
    assertThatThrownBy(() -> valve.assign(List.of(row.withType(PART_BRASS)))).hasMessageContaining("四通阀");
  }

  @Test void 部品必须逐行选炉且支持一件两炉() {
    var parts = FurnaceDivision.from(List.of("商用部品事业部", "商用部品事业部"));
    var mixed = List.of(row.withType(PART_BRASS), row.withType(PART_STAINLESS));
    assertThat(parts.assign(mixed)).isEqualTo(mixed);
    assertThatThrownBy(() -> parts.assign(List.of(row))).hasMessageContaining("第 1 行");
    assertThatThrownBy(() -> parts.assign(List.of(mixed.getFirst(), row.withType(VALVE_STAINLESS))))
        .hasMessageContaining("第 2 行");
  }

  @Test void 无档案或跨部门同型号不得猜测炉型() {
    for (var division : List.of(FurnaceDivision.from(List.of()), FurnaceDivision.from(List.of("商用部品事业部","商用四通阀事业部")))) {
      assertThat(division).isEqualTo(FurnaceDivision.UNKNOWN);
      assertThatThrownBy(() -> division.assign(List.of(row))).hasMessageContaining("料品档案");
    }
  }
}
