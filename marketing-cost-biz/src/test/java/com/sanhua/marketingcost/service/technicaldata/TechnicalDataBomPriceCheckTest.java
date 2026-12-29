package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalDataBomPriceCheckTest {
  @Test void pricesKeepTheFullIssueListAndOnlySummarizeTheModuleReason() {
    var first = "原料甲缺少价格";
    assertThat(TechnicalDataBomPriceCheck.failureSummary(List.of(first, first))).isEqualTo(first);
    assertThat(TechnicalDataBomPriceCheck.failureSummary(List.of("价".repeat(500)))).hasSize(500);
    var issues = List.of(first, "料".repeat(501));
    assertThat(TechnicalDataBomPriceCheck.failureSummary(issues)).startsWith(first).contains("2 项", "价格");
    assertThat(issues.getLast()).hasSize(501);
    assertThat(TechnicalDataBomPriceCheck.failureSummary(List.of(issues.getLast()))).contains("1 项").hasSizeLessThan(500);
  }
}
