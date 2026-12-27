package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class TechnicalDataOaDispatchRemarkTest {
  private static final String URL = "https://quote.example/collaboration/technical-data/forms/52";
  private static final String LINK = "<a href=\"" + URL + "\">补录链接</a>";

  @Test void putsTheEscapedLinkFirstAndEscapesTheDescription() {
    String result = TechnicalDataOaDispatchService.dispatchRemark(
        "技术补录：产品A<B>：张三（0002）补工资。", "https://quote.example/A&B/forms/52", 1);

    assertThat(result).isEqualTo("<a href=\"https://quote.example/A&amp;B/forms/52\">补录链接</a>\n"
        + "技术补录：产品A&lt;B&gt;：张三（0002）补工资。");
  }

  @Test void shortensTheDescriptionAndKeepsTheFullLinkWhenHtmlWouldExceedTheLimit() {
    int available = 200 - LINK.length() - 1;
    String atLimit = "测".repeat(available - 1) + "🔧";
    assertThat(TechnicalDataOaDispatchService.dispatchRemark(atLimit, URL, 8)).isEqualTo(LINK + "\n" + atLimit);

    assertThat(TechnicalDataOaDispatchService.dispatchRemark(atLimit + "试", URL, 8))
        .isEqualTo(LINK + "\n技术补录：8个产品。");
    assertThat(TechnicalDataOaDispatchService.dispatchRemark("测".repeat(201), URL, 18))
        .isEqualTo(LINK + "\n技术补录：18个产品。");
  }

  @Test void keepsTheLinkAloneWhenThereIsNoSpaceLeftForTheShortDescription() {
    String suffix = "x".repeat(200 - LINK.length());
    assertThat(TechnicalDataOaDispatchService.dispatchRemark("说明", URL + suffix, 1))
        .isEqualTo(LINK.replace(URL, URL + suffix))
        .hasSize(200);
  }

  @Test void neverReplacesTheClickableTextWithABareAddress() {
    String longUrl = URL + "x".repeat(201 - LINK.length());
    assertThatThrownBy(() -> TechnicalDataOaDispatchService.dispatchRemark("说明", longUrl, 1))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("201", "200");
  }
}
