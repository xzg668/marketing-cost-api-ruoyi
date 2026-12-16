package com.sanhua.marketingcost.service.quotebom;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

class QuoteModelBomPreviewTest {
  private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
  private final LiveU9BomGateway live = mock(LiveU9BomGateway.class);
  private final com.sanhua.marketingcost.service.costing.QuoteItemOemStore oem =
      mock(com.sanhua.marketingcost.service.costing.QuoteItemOemStore.class);
  private final QuoteModelBomProducts products = new QuoteModelBomProducts(jdbc, live, oem);
  private final OaForm form = new OaForm();
  private final OaFormItem item = new OaFormItem();
  private static final String MONTH = "2026-12";

  @BeforeEach void modelOnlyQuoteWithOneCandidate() {
    form.setId(10L);
    form.setOaNo("FI-SC-006-20261205-001");
    form.setBusinessUnitType("COMMERCIAL");
    item.setId(31L);
    item.setBusinessUnitType("COMMERCIAL");
    item.setSunlModel("SENSOR");
    doReturn(List.of(new QuoteModelBomProducts.Candidate("P", "压力变送器", null, null, "SENSOR")))
        .when(jdbc).query(contains("lp_material_master_raw"), any(RowMapper.class),
            eq("COMMERCIAL"), eq("SENSOR"), eq("SENSOR"));
  }

  @Test void compressorModelBypassesEvenExistingBomChoices() {
    when(oem.directPurchase(eq(form), eq(item), any())).thenReturn(true);
    assertThat(products.inspect(form, item, MONTH)).isNull();
    assertThat(products.resolve(form, item, MONTH)).isSameAs(item);
    verifyNoInteractions(jdbc, live);
  }

  @Test void checksMissingOnceAndSeesNewBomOnTheNextPreview() {
    when(live.readLive(any())).thenReturn(CurrentU9BomResult.notFound("查无"),
        CurrentU9BomResult.available("U9", "F001", "BATCH", 6));
    products.duringPreview(() -> {
      assertThat(products.inspect(form, item, MONTH).candidates()).isEmpty();
      return products.duringPreview(() -> products.inspect(form, item, MONTH));
    });
    verify(live).readLive(any());
    assertThat(products.duringPreview(() -> products.inspect(form, item, MONTH)).selected()).isEqualTo("P");
    assertThat(products.inspect(form, item, MONTH).selected()).isEqualTo("P");
    verify(live, times(3)).readLive(any());
  }

  @Test void doesNotReuseAnotherMonthOrItemAndReleasesAfterFailure() {
    when(live.readLive(any())).thenReturn(CurrentU9BomResult.notFound("查无"));
    assertThatThrownBy(() -> products.duringPreview(() -> {
      products.inspect(form, item, MONTH);
      products.inspect(form, item, "2026-11");
      item.setId(32L);
      products.inspect(form, item, MONTH);
      throw new IllegalStateException("预览中断");
    })).hasMessage("预览中断");
    products.duringPreview(() -> products.inspect(form, item, MONTH));
    verify(live, times(4)).readLive(any());
  }

  @Test void timeoutCanBeRetriedAndAnExistingMonthlyBomKeepsPriority() {
    when(live.readLive(any())).thenReturn(CurrentU9BomResult.timeout("超时"),
        CurrentU9BomResult.notFound("查无"));
    products.duringPreview(() -> {
      assertThatThrownBy(() -> products.inspect(form, item, MONTH)).isInstanceOf(QuoteModelBomProducts.Unresolved.class);
      assertThat(products.inspect(form, item, MONTH).candidates()).isEmpty();
      return null;
    });
    doReturn(true).when(jdbc).queryForObject(contains("lp_quote_bom_monthly_snapshot"), eq(Boolean.class), anyString());
    assertThat(products.duringPreview(() -> products.inspect(form, item, MONTH)).selected()).isEqualTo("P");
    verify(live, times(2)).readLive(any());
  }
}
