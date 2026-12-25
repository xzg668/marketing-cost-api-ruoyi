package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.*;

import org.junit.jupiter.api.Test;

class FurnaceDirectRateTest {
  @Test void 财务只填单班金额和百分数时从一月生效() {
    var quota = FurnaceQuota.validate(new FurnaceQuota("2027", PART_BRASS, null, "161.20", "211", "5", null));
    assertThat(quota.effectiveMonth()).isEqualTo(1);
    assertThat(quota.ammoniaShift()).isEqualTo("161.2");
    assertThat(quota.electricityShift()).isEqualTo("211");
    assertThat(quota.upliftRatio()).isEqualByComparingTo("0.05");
  }
  @Test void 生效月份和金额有误时拒绝保存() {
    assertThatThrownBy(() -> FurnaceQuota.validate(new FurnaceQuota("2026", PART_BRASS, 13, "1", "1","5", null)))
        .hasMessageContaining("生效月份");
    assertThatThrownBy(() -> FurnaceQuota.validate(new FurnaceQuota("2026", VALVE_STAINLESS, 1, "-1", "1","5", null)))
        .hasMessageContaining("液氨");
    assertThatThrownBy(() -> FurnaceQuota.validate(new FurnaceQuota("2026", PART_STAINLESS, 1, "1", "1","", null)))
        .hasMessageContaining("上浮");
  }
}
