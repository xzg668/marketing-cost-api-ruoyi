package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataQueryService;
import com.sanhua.marketingcost.service.NetLossRateQuery;
import com.sanhua.marketingcost.service.costing.OemCompressorRates;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

class CostInputRevisionServiceImplTest {

  @Test void draftPublicationInvalidatesSavedResultsOnlyInItsQuoteScope() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var form = form();
    var affected = item(11L, "P-1");
    var other = item(12L, "P-2");
    when(jdbc.queryForList(CostInputRevisionServiceImpl.DRAWING_REMOVALS_SQL, 11L, form.getOaNo(), "2026-12"))
        .thenReturn(List.of(Map.of("id", 4142L)));
    String before = service.currentRevision(form, affected, "2026-12");
    String otherBefore = service.currentRevision(form, other, "2026-12");
    String previousMonth = service.currentRevision(form, affected, "2026-11");

    when(jdbc.queryForList(CostInputRevisionServiceImpl.DRAWING_DRAFT_REMOVAL_SCOPE_SQL, 11L, form.getOaNo(), "2026-12", "210"))
        .thenReturn(List.of(Map.of("1", 1)));
    String after = service.currentRevision(form, affected, "2026-12");
    assertThat(after).isNotEqualTo(before);
    assertThat(service.currentRevision(form, affected, "2026-12")).isEqualTo(after);
    assertThat(service.currentRevision(form, other, "2026-12")).isEqualTo(otherBefore);
    assertThat(service.currentRevision(form, affected, "2026-11")).isEqualTo(previousMonth);
  }

  @Test void onlyTheMatchedPlateProductUsesTheNewPolicyInSingleAndBatchRevisions() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var masters = mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class);
    ReflectionTestUtils.setField(service, "propertyMaterials", masters);
    var form = form();
    var affected = item(11L, "P-1");
    var other = item(12L, "P-2");
    var before = service.currentRevisions(form, List.of(affected, other), "2026-12");
    int year = java.time.Year.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    when(jdbc.queryForList(CostInputRevisionServiceImpl.PROPERTY_FALLBACK_SQL, "COMMERCIAL", year, "P-1",
        "COMMERCIAL", year, "P-1", "COMMERCIAL", year, null))
        .thenReturn(List.of(Map.of("priority", 0, "business_division", "板换事业部")));
    String after = service.currentRevision(form, affected, "2026-12");
    assertThat(after).isNotEqualTo(before.get(11L));
    assertThat(service.currentRevisions(form, List.of(affected, other), "2026-12"))
        .containsEntry(11L, after).containsEntry(12L, before.get(12L));
    when(masters.selectActiveNamesForQuoteOrganization("P-2")).thenReturn(List.of("钎焊板式换热器"));
    assertThat(service.currentRevision(form, other, "2026-12")).isNotEqualTo(before.get(12L));
  }

  @Test void changedCurrentU9ClassificationOnlyRevisesQuotesThatUseIt() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var masters = mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class);
    ReflectionTestUtils.setField(service, "propertyMaterials", masters);
    var quote = form();
    var affected = item(11L, "P-1");
    var imported = item(12L, "P-2");
    int year = java.time.Year.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    when(jdbc.queryForList(CostInputRevisionServiceImpl.PROPERTY_FALLBACK_SQL, "COMMERCIAL", year, "P-2",
        "COMMERCIAL", year, "P-2", "COMMERCIAL", year, null)).thenReturn(List.of(Map.of("priority", 0)));
    when(masters.selectActiveProductAttr(anyString(), anyString())).thenReturn("101");
    var before = service.currentRevisions(quote, List.of(affected, imported), "2027-01");
    when(masters.selectActiveProductAttr("P-1", "COMMERCIAL")).thenReturn("102");
    var after = service.currentRevisions(quote, List.of(affected, imported), "2027-01");
    assertThat(after.get(11L)).isNotEqualTo(before.get(11L));
    assertThat(after.get(12L)).isEqualTo(before.get(12L));
    assertThat(service.currentRevision(quote, affected, "2027-01")).isEqualTo(after.get(11L));
  }

  @Test void newPropertyFallbackInvalidatesOnlyAffectedReusedCosts() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var masters = mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class);
    ReflectionTestUtils.setField(service, "propertyMaterials", masters);
    var form = form();
    var affected = item(11L, "P-1");
    affected.setSunlModel(" Model ");
    var other = item(12L, "P-2");
    when(masters.selectActiveBareCode("P-1", "COMMERCIAL")).thenReturn(" BARE ");
    var before = service.currentRevisions(form, List.of(affected, other), "2026-11");
    int year = java.time.Year.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    when(jdbc.queryForList(CostInputRevisionServiceImpl.PROPERTY_FALLBACK_SQL, "COMMERCIAL", year, "BARE",
        "COMMERCIAL", year, "P-1", "COMMERCIAL", year, "Model")).thenReturn(List.of(Map.of("priority", 1)));
    String after = service.currentRevision(form, affected, "2026-11");
    assertThat(after).isNotEqualTo(before.get(11L));
    assertThat(service.currentRevisions(form, List.of(affected, other), "2026-11"))
        .containsEntry(11L, after).containsEntry(12L, before.get(12L));
  }

  @Test void bomBareRateInvalidatesOnlyTheAffectedQuotationInput() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var quote = form();
    var affected = item(11L, "1064900000157");
    var ordinary = item(12L, "P-2");
    String before = service.currentRevision(quote, affected, "2026-11");
    String otherBefore = service.currentRevision(quote, ordinary, "2026-11");
    var rates = mock(NetLossRateQuery.class);
    ReflectionTestUtils.setField(service, "netLossRates", rates);
    when(rates.lookup("1064900000157", null, "COMMERCIAL", 2026, "COMMERCIAL"))
        .thenReturn(new NetLossRateQuery.Source("AVAILABLE", NetLossRateQuery.BOM_SOURCE_AVAILABLE, "采用 BOM 裸品费率",
            1L, "1064900000157", "膜片式压力控制器", "MPS2AH314", "105700069", "COMMERCIAL", 2026, "COMMERCIAL",
            2L, new BigDecimal("0.012")));
    when(rates.lookup("P-2", null, "COMMERCIAL", 2026, "COMMERCIAL"))
        .thenReturn(new NetLossRateQuery.Source("AVAILABLE", "NET_LOSS_SOURCE_AVAILABLE", "沿用本产品已有净损失率",
            3L, "P-2", null, null, "B-2", "COMMERCIAL", 2026, "COMMERCIAL", 4L, new BigDecimal("0.01")));
    String after = service.currentRevision(quote, affected, "2026-11");
    assertThat(after).isNotEqualTo(before);
    assertThat(service.currentRevisions(quote, List.of(affected, ordinary), "2026-11"))
        .containsEntry(11L, after).containsEntry(12L, otherBefore);
  }

  @Test void selectedOemDoesNotDependOnOrdinaryClassificationButTheSameUnselectedProductStillDoes() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var masters = mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class);
    var selections = mock(QuoteItemOemStore.class);
    ReflectionTestUtils.setField(service, "propertyMaterials", masters);
    ReflectionTestUtils.setField(service, "quoteItemOem", selections);
    when(selections.forItem(11L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.forItem(12L)).thenReturn(QuoteItemOem.ORDINARY);
    var quote = form();
    var affected = item(11L, "P-1");
    var ordinary = item(12L, "P-1");
    var items = List.of(affected, ordinary);
    int year = java.time.Year.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    when(masters.selectActiveBareCode("P-1", "COMMERCIAL")).thenReturn("BARE");
    var row = new java.util.HashMap<String, Object>();
    row.put("priority", 0);
    row.put("product_attr", "标准品");
    when(jdbc.queryForList(CostInputRevisionServiceImpl.PROPERTY_FALLBACK_SQL, "COMMERCIAL", year, "BARE",
        "COMMERCIAL", year, "P-1", "COMMERCIAL", year, null)).thenReturn(List.of(row));
    var before = service.currentRevisions(quote, items, "2026-12");
    row.put("product_attr", "OEM");
    String after = service.currentRevision(quote, affected, "2026-12");
    assertThat(after).isEqualTo(before.get(11L));
    assertThat(service.currentRevisions(quote, items, "2026-12"))
        .containsEntry(11L, after).containsEntry(12L, before.get(12L));
    when(masters.selectActiveProductAttr("P-1", "COMMERCIAL")).thenReturn("102");
    assertThat(service.currentRevision(quote, affected, "2026-12")).isEqualTo(after);
    assertThat(service.currentRevision(quote, ordinary, "2026-12")).isNotEqualTo(before.get(12L));
  }

  @Test void changingCompressorRateInvalidatesOnlyAffectedOemQuotes() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var selections = mock(QuoteItemOemStore.class);
    ReflectionTestUtils.setField(service, "quoteItemOem", selections);
    var quote = form();
    var compressor = item(11L, "C1");
    var other = item(12L, "C2");
    var items = List.of(compressor, other);
    when(selections.forItem(11L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.forItem(12L)).thenReturn(new QuoteItemOem(true, false));
    var previous = service.currentRevisions(quote, items, "2026-12");
    when(selections.compressorRate(quote, compressor, "C1"))
        .thenReturn(new OemCompressorRates.Rate(null, new BigDecimal("0.04"), 0));
    var initial = service.currentRevisions(quote, items, "2026-12");
    assertThat(initial.get(11L)).isNotEqualTo(previous.get(11L));
    when(selections.compressorRate(quote, compressor, "C1"))
        .thenReturn(new OemCompressorRates.Rate(9L, BigDecimal.ZERO, 1));
    var changed = service.currentRevisions(quote, items, "2026-12");
    assertThat(changed.get(11L)).isNotEqualTo(initial.get(11L));
    assertThat(changed.get(12L)).isEqualTo(previous.get(12L));
    assertThat(service.currentRevision(quote, compressor, "2026-12")).isEqualTo(changed.get(11L));
  }

  @Test void onlyTheSelectedRowTracksOemAndAuxiliaryChangesEvenForTheSameProduct() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var selections = mock(QuoteItemOemStore.class);
    ReflectionTestUtils.setField(service, "quoteItemOem", selections);
    var quote = form();
    var configured = item(11L, "1145900000989");
    var other = item(12L, "1145900000989");
    when(selections.forItem(11L)).thenReturn(QuoteItemOem.ORDINARY);
    when(selections.forItem(12L)).thenReturn(QuoteItemOem.ORDINARY);
    String original = service.currentRevision(quote, configured, "2026-11");
    String otherOriginal = service.currentRevision(quote, other, "2026-11");

    when(selections.forItem(11L)).thenReturn(new QuoteItemOem(true, false));
    String updated = service.currentRevision(quote, configured, "2026-11");
    assertThat(updated).isNotEqualTo(original);
    assertThat(service.currentRevisions(quote, List.of(configured, other), "2026-11"))
        .containsEntry(11L, updated).containsEntry(12L, otherOriginal);

    when(selections.forItem(11L)).thenReturn(new QuoteItemOem(true, false, false));
    String noRepair = service.currentRevision(quote, configured, "2026-11");
    assertThat(noRepair).isNotEqualTo(updated);
    assertThat(service.currentRevisions(quote, List.of(configured, other), "2026-11"))
        .containsEntry(11L, noRepair).containsEntry(12L, otherOriginal);
    when(selections.forItem(11L)).thenReturn(new QuoteItemOem(true, true));
    assertThat(service.currentRevision(quote, configured, "2026-11")).isNotIn(updated, noRepair);
    when(selections.forItem(11L)).thenReturn(new QuoteItemOem(true, false));
    assertThat(service.currentRevision(quote, configured, "2026-11")).isEqualTo(updated);
    when(selections.forItem(11L)).thenReturn(QuoteItemOem.ORDINARY);
    assertThat(service.currentRevision(quote, configured, "2026-11")).isEqualTo(original);
  }

  @Test void alternativeAndRestoreInvalidateOnlyTheirProductAndMonthWhileRepeatRemainsStable() {
    var jdbc=mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service=new CostInputRevisionServiceImpl(jdbc,(form,item,month)->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved",java.util.Set.of(),java.util.Set.of(),true));
    var form=form();var affected=item(11L,"P1");var other=item(12L,"P2");
    String original=service.currentRevision(form,affected,"2026-11"), otherOriginal=service.currentRevision(form,other,"2026-11");
    String oldMonth=service.currentRevision(form,affected,"2026-10");
    when(jdbc.queryForList(CostInputRevisionServiceImpl.ALTERNATIVE_SELECTION_SQL,"COMMERCIAL",form.getOaNo(),11L,"2026-11"))
        .thenReturn(List.of(Map.of("selected_material_code","ALT","selection_version",2,"selection_status","ACTIVE")));
    String alternative=service.currentRevision(form,affected,"2026-11");assertThat(alternative).isNotEqualTo(original);
    assertThat(service.currentRevision(form,affected,"2026-11")).isEqualTo(alternative);
    assertThat(service.currentRevision(form,other,"2026-11")).isEqualTo(otherOriginal);
    assertThat(service.currentRevision(form,affected,"2026-10")).isEqualTo(oldMonth);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.ALTERNATIVE_SELECTION_SQL,"COMMERCIAL",form.getOaNo(),11L,"2026-11"))
        .thenReturn(List.of(Map.of("selected_material_code","STD","selection_version",3,"selection_status","ACTIVE")));
    String restored=service.currentRevision(form,affected,"2026-11");assertThat(restored).isNotEqualTo(alternative);
    assertThat(service.currentRevisions(form,List.of(affected,other),"2026-11")).containsEntry(11L,restored).containsEntry(12L,otherOriginal);
    assertThat(CostInputRevisionServiceImpl.ALTERNATIVE_SELECTION_SQL).contains("current_slot=1", "selection_source<>'AUTO_STANDARD'");
  }

  @Test void technicalRollupPolicyOnlyChangesTheAffectedItemAndMonthInSingleAndBatchRuns() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var affected = item(11L, "P-1");
    var other = item(12L, "P-2");
    String before = service.currentRevision(form(), affected, "2026-12");
    String otherBefore = service.currentRevision(form(), other, "2026-12");
    String lastMonth = service.currentRevision(form(), affected, "2026-11");
    when(jdbc.queryForList(CostInputRevisionServiceImpl.TECHNICAL_ROLLUP_SCOPE_SQL, 11L, "2026-12"))
        .thenReturn(List.of(Map.of("1", 1)));
    String corrected = service.currentRevision(form(), affected, "2026-12");
    assertThat(corrected).isNotEqualTo(before);
    assertThat(service.currentRevision(form(), affected, "2026-11")).isEqualTo(lastMonth);
    assertThat(service.currentRevisions(form(), List.of(affected, other), "2026-12"))
        .containsEntry(11L, corrected).containsEntry(12L, otherBefore);
  }

  @Test void purchasedLayerPolicyInvalidatesOldPurchaseResultsOnlyAndStaysStableAfterRebuild() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var affected = item(11L, "P-1"); var other = item(12L, "P-2");
    String before = service.currentRevision(form(), affected, "2026-11");
    String otherBefore = service.currentRevision(form(), other, "2026-11");
    String sql = "SELECT 1 FROM lp_quote_costing_workspace w JOIN lp_quote_effective_bom_node n"
        + " ON n.build_batch_id=w.current_bom_build_batch_id WHERE w.oa_form_item_id=? AND w.period_month=?"
        + " AND n.shape_resolution_source='QUOTATION_SELECTION'"
        + " AND n.effective_material_shape='PURCHASE' LIMIT 1";
    when(jdbc.queryForList(sql, 11L, "2026-11")).thenReturn(List.of(Map.of("1", 1)));
    String corrected = service.currentRevision(form(), affected, "2026-11");
    assertThat(corrected).isNotEqualTo(before);
    assertThat(service.currentRevision(form(), affected, "2026-11")).isEqualTo(corrected);
    assertThat(service.currentRevision(form(), other, "2026-11")).isEqualTo(otherBefore);
    assertThat(service.currentRevisions(form(), List.of(affected, other), "2026-11"))
        .containsEntry(11L, corrected).containsEntry(12L, otherBefore);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void drawingDuplicateInvalidatesOnlyItsOwnOldCostForSingleAndBatchRuns(boolean manufacture) {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope(
            "saved", java.util.Set.of(), java.util.Set.of(), true));
    var affected = item(11L, "P-1");
    var other = item(12L, "P-2");
    var previous = service.currentRevisions(form(), List.of(affected, other), "2026-12");
    String scopeSql = manufacture ? CostInputRevisionServiceImpl.DRAWING_MANUFACTURE_SCOPE_SQL
        : CostInputRevisionServiceImpl.DRAWING_PURCHASE_SCOPE_SQL;
    when(jdbc.queryForList(scopeSql, 11L, "2026-12"))
        .thenReturn(List.of(Map.of("1", 1)));
    var current = service.currentRevision(form(), affected, "2026-12");
    assertThat(current).isNotEqualTo(previous.get(11L));
    assertThat(service.currentRevisions(form(), List.of(affected, other), "2026-12"))
        .containsEntry(11L, current).containsEntry(12L, previous.get(12L));
  }

  @Test void outsourcedBomUsesNewRevisionForSingleAndBatchRecalculation() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var affected = item(11L, "P-1");
    var other = item(12L, "P-2");
    String before = service.currentRevision(form(), affected, "2026-11");
    String unchanged = service.currentRevision(form(), other, "2026-11");
    String sql = "SELECT 1 FROM lp_quote_costing_workspace w JOIN lp_quote_effective_bom_node n"
        + " ON n.build_batch_id=w.current_bom_build_batch_id"
        + " WHERE w.oa_form_item_id=? AND w.period_month=? AND (n.effective_material_shape='OUTSOURCE'"
        + " OR EXISTS (SELECT 1 FROM lp_bom_raw_hierarchy h WHERE h.id=n.source_hierarchy_id"
        + " AND h.source_category IN ('委外加工件','委外加工','委外件','委外','OUTSOURCE'))) LIMIT 1";
    when(jdbc.queryForList(sql, 11L, "2026-11")).thenReturn(List.of(Map.of("1", 1)));

    String corrected = service.currentRevision(form(), affected, "2026-11");
    assertThat(corrected).isNotEqualTo(before);
    assertThat(service.currentRevisions(form(), List.of(affected, other), "2026-11"))
        .containsEntry(11L, corrected).containsEntry(12L, unchanged);
  }

  @Test void correctedSinteredFeePolicyInvalidatesOnlyAffectedProductsAndStaysStableAfterRebuild() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved", java.util.Set.of(), java.util.Set.of(), true));
    var affected = item(11L, "P-1"); var other = item(12L, "P-2");
    var old = service.currentRevision(form(), affected, "2026-11");
    var otherBefore = service.currentRevision(form(), other, "2026-11");
    String sql = "SELECT 1 FROM lp_quote_costing_workspace w JOIN lp_quote_effective_bom_node n"
        + " ON n.build_batch_id=w.current_bom_build_batch_id WHERE w.oa_form_item_id=? AND w.period_month=?"
        + " AND n.material_name LIKE '%烧结基座%' AND n.material_name NOT LIKE '%毛坯%'"
        + " AND n.effective_material_shape IN ('MANUFACTURE','PURCHASE') LIMIT 1";
    when(jdbc.queryForList(sql, 11L, "2026-11")).thenReturn(List.of(Map.of("1", 1)));
    String corrected = service.currentRevision(form(), affected, "2026-11");
    assertThat(corrected).isNotEqualTo(old);
    assertThat(service.currentRevision(form(), other, "2026-11")).isEqualTo(otherBefore);
    assertThat(service.currentRevision(form(), affected, "2026-11")).isEqualTo(corrected);
    var batch = service.currentRevisions(form(), List.of(affected, other), "2026-11");
    assertThat(batch).containsEntry(11L, corrected).containsEntry(12L, otherBefore);
  }

  @Test void configuredPartChangesOnlyItsProductRevisionAndDeletionRestoresOrdinaryInputs() {
    var jdbc=mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service=new CostInputRevisionServiceImpl(jdbc,(form,item,month)->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved",java.util.Set.of(),java.util.Set.of(),true));
    String sql="SELECT id,revision,product_code,part_code,part_model,shape,manufacture_rate FROM lp_product_part_cost_rule"
        +" WHERE business_unit_type=? AND product_code=? ORDER BY id";
    var a=item(11L,"P-1");var b=item(12L,"P-2");
    var before=service.currentRevision(form(),a,"2026-11");var other=service.currentRevision(form(),b,"2026-11");
    when(jdbc.queryForList(sql,"COMMERCIAL","P-1")).thenReturn(List.of(Map.of("id",1,"revision",1,"manufacture_rate",new BigDecimal(".2"))));
    var configured=service.currentRevision(form(),a,"2026-11");assertThat(configured).isNotEqualTo(before);
    assertThat(service.currentRevision(form(),b,"2026-11")).isEqualTo(other);
    when(jdbc.queryForList(sql,"COMMERCIAL","P-1")).thenReturn(List.of(Map.of("id",1,"revision",2,"manufacture_rate",new BigDecimal(".4"))));
    assertThat(service.currentRevision(form(),a,"2026-11")).isNotEqualTo(configured);
    when(jdbc.queryForList(sql,"COMMERCIAL","P-1")).thenReturn(List.of());
    assertThat(service.currentRevision(form(),a,"2026-11")).isEqualTo(before);
  }

  @Test
  void settlementRuleChangePreventsWholeQuoteFromReusingPreRuleCost() {
    var jdbc = mock(JdbcTemplate.class);
    var sourceRows = new java.util.ArrayList<>(checksums(100L).stream()
        .filter(row -> !"test.lp_bom_settlement_rule".equals(row.get("Table"))).toList());
    sourceRows.add(Map.of("Table", "test.lp_bom_settlement_rule", "Checksum", 1L));
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(sourceRows);
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved-price-17", java.util.Set.of(), java.util.Set.of(), true));
    var form = form(); var item = item(11L, "P-1");
    var before = service.currentRevision(form, item, "2026-11");
    sourceRows.set(sourceRows.size() - 1, Map.of("Table", "test.lp_bom_settlement_rule", "Checksum", 2L));
    assertThat(service.currentRevision(form, item, "2026-11")).isNotEqualTo(before);
  }

  @Test
  void adoptedPriceRevisionIgnoresMutablePriceSourcesButStillTracksProductInputs() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("saved-price-17", java.util.Set.of(), java.util.Set.of(), true));
    var form = form();
    var item = item(11L, "P-1");
    var original = service.currentRevision(form, item, "2026-10");
    when(jdbc.queryForList("SELECT * FROM `lp_price_fixed_item` WHERE material_code IN (?) ORDER BY id", "M1"))
        .thenReturn(List.of(Map.of("fixed_price", 999)));
    assertThat(service.currentRevision(form, item, "2026-10")).isEqualTo(original);
    verify(jdbc, org.mockito.Mockito.never()).queryForList(CostInputRevisionServiceImpl.PRIORITY_SCOPES_SQL, 11L, "2026-10", 11L, "2026-10");
    assertThat(CostInputRevisionServiceImpl.SOURCE_TABLES).doesNotContain("lp_supplier_supply_ratio");
    item.setPackageQty(new BigDecimal("2.5"));
    assertThat(service.currentRevision(form, item, "2026-10")).isNotEqualTo(original);
    item.setPackageQty(null);
    form.setCopperPrice(new BigDecimal("98000"));
    assertThat(service.currentRevision(form, item, "2026-10")).isNotEqualTo(original);
  }

  @Test
  void unadoptedHouseholdOrRatioAvailabilityChangesTheRevision() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (form, item, month) ->
        new com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope("missing", java.util.Set.of("M1"), java.util.Set.of(), true));
    var original = service.currentRevision(form(), item(11L, "P-1"), "2026-10");
    when(jdbc.queryForList("SELECT * FROM `lp_supplier_supply_ratio` WHERE business_unit_type=? AND material_code IN (?) ORDER BY id", "COMMERCIAL", "M1"))
        .thenReturn(List.of(Map.of("id", 1, "supply_ratio", 1)));
    assertThat(service.currentRevision(form(), item(11L, "P-1"), "2026-10")).isNotEqualTo(original);
  }

  private static List<Map<String, Object>> checksums(long value) {
    return CostInputRevisionServiceImpl.SOURCE_TABLES.stream()
        .map(table -> Map.<String, Object>of("Table", "test." + table, "Checksum", value)).toList();
  }

  @Test void incompleteSourceCheckCannotBeTreatedAsAValidRevision() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString())).thenReturn(List.of());
    assertThatThrownBy(() -> new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared()).currentRevision(form(), item(11L, "P-1")))
        .isInstanceOf(IllegalStateException.class).hasMessageContaining("公共核算资料校验失败");
  }

  @Test
  void revisionChangesForBusinessInputButIgnoresCalculationOutputState() {
    JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    when(jdbcTemplate.queryForList(anyString()))
        .thenAnswer(
            invocation -> checksums(100L));
    CostInputRevisionServiceImpl service = new CostInputRevisionServiceImpl(jdbcTemplate, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    OaForm form = form();
    OaFormItem item = item(11L, "P-1");

    String original = service.currentRevision(form, item);
    item.setCalcStatus("SUCCESS");
    item.setConfirmedCostVersionId(88L);
    assertThat(service.currentRevision(form, item)).isEqualTo(original);

    form.setCopperPrice(new BigDecimal("90001"));
    assertThat(service.currentRevision(form, item)).isNotEqualTo(original);
  }

  @Test
  void batchRevisionReadsSharedSourceTablesOnlyOnce() {
    JdbcTemplate jdbcTemplate = mock(JdbcTemplate.class);
    when(jdbcTemplate.queryForList(anyString())).thenReturn(checksums(12345L));
    when(jdbcTemplate.queryForList(anyString(), anyString())).thenReturn(List.of());
    when(jdbcTemplate.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL, String.class, 11L, null, 11L, null))
        .thenReturn(List.of("A-M"));
    when(jdbcTemplate.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL, String.class, 12L, null, 12L, null))
        .thenReturn(List.of("B-M"));
    CostInputRevisionServiceImpl service = new CostInputRevisionServiceImpl(jdbcTemplate, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());

    Map<Long, String> revisions =
        service.currentRevisions(form(), List.of(item(11L, "P-1"), item(12L, "P-2")));

    assertThat(revisions).hasSize(2);
    assertThat(revisions.get(11L)).isNotEqualTo(revisions.get(12L));
    verify(jdbcTemplate, times(1)).queryForList(anyString());
    verify(jdbcTemplate, org.mockito.Mockito.never())
        .queryForList(
            org.mockito.ArgumentMatchers.argThat(sql -> sql.contains("lp_finance_base_price")));
  }

  @Test
  @SuppressWarnings("unchecked")
  void missingTechnicalDataIsIsolatedPerProductButSystemFailuresStillAbort() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString())).thenReturn(checksums(12345L));
    var technical = mock(EffectiveTechnicalDataQueryService.class);
    org.springframework.beans.factory.ObjectProvider<EffectiveTechnicalDataQueryService> provider =
        mock(org.springframework.beans.factory.ObjectProvider.class);
    when(provider.getIfAvailable()).thenReturn(technical);
    var missing =
        new EffectiveTechnicalDataException(
            "TECH_DATA_EFFECTIVE_VERSION_MISSING", 11L, "2026-08", List.of("PACKAGE"), "包装未生效");
    when(technical.resolve(11L, "2026-08")).thenThrow(missing);
    var service = new CostInputRevisionServiceImpl(jdbc, provider, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var items = List.of(item(11L, "P-1"), item(12L, "P-2"));

    var revisions = service.currentRevisions(form(), items, "2026-08");
    assertThat(revisions).containsOnlyKeys(12L);
    verify(jdbc, times(5)).queryForList(anyString());
    assertThat(revisions.get(12L))
        .isEqualTo(service.currentRevision(form(), items.get(1), "2026-08"));
    assertThatThrownBy(() -> service.currentRevision(form(), items.get(0), "2026-08"))
        .isSameAs(missing);

    org.mockito.Mockito.doReturn(null).when(technical).resolve(11L, "2026-08");
    assertThat(service.currentRevisions(form(), items, "2026-08")).containsKeys(11L, 12L);
    org.mockito.Mockito.doThrow(new org.springframework.dao.QueryTimeoutException("DB timeout"))
        .when(technical)
        .resolve(11L, "2026-08");
    assertThatThrownBy(() -> service.currentRevisions(form(), items, "2026-08"))
        .isInstanceOf(org.springframework.dao.QueryTimeoutException.class);
  }

  @Test
  void changingAnnualPropertyRulesInvalidatesNewCosting() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString())).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var original = service.currentRevision(form(), item(11L, "P-1"));
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL))
        .thenReturn(checksums(200L));
    assertThat(service.currentRevision(form(), item(11L, "P-1"))).isNotEqualTo(original);
  }

  @Test
  void changingOnlyTheOtherProductsPriceKeepsTheCurrentCostRevision() {
    JdbcTemplate jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString())).thenReturn(checksums(100L));
    when(jdbc.queryForList(anyString(), anyString())).thenReturn(List.of());
    when(jdbc.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL,
            String.class,
            11L,
            "2026-08",
            11L,
            "2026-08"))
        .thenReturn(List.of("A-M"));
    when(jdbc.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL,
            String.class,
            12L,
            "2026-08",
            12L,
            "2026-08"))
        .thenReturn(List.of("B-M"));
    String fixedSql = "SELECT * FROM `lp_price_fixed_item` WHERE material_code IN (?) ORDER BY id";
    when(jdbc.queryForList(fixedSql, "A-M"))
        .thenReturn(List.of(Map.of("id", 1L, "material_code", "A-M", "fixed_price", 10)));
    when(jdbc.queryForList(fixedSql, "B-M"))
        .thenReturn(
            List.of(Map.of("id", 2L, "material_code", "B-M", "fixed_price", 10)),
            List.of(Map.of("id", 2L, "material_code", "B-M", "fixed_price", 15)));
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var form = form();
    var items = List.of(item(11L, "A"), item(12L, "B"));

    var before = service.currentRevisions(form, items, "2026-08");
    var afterBPriceChange = service.currentRevisions(form, items, "2026-08");

    assertThat(afterBPriceChange.get(11L)).isEqualTo(before.get(11L));
    assertThat(afterBPriceChange.get(12L)).isNotEqualTo(before.get(12L));

    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL))
        .thenReturn(checksums(200L));
    var afterSharedRateChange = service.currentRevisions(form, items, "2026-08");
    assertThat(afterSharedRateChange.get(11L)).isNotEqualTo(afterBPriceChange.get(11L));
    assertThat(afterSharedRateChange.get(12L)).isNotEqualTo(afterBPriceChange.get(12L));
  }

  @Test
  void downstreamReturnRequiresNewCostOnlyForTheSameQuotationAndMonth() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    String query =
        "SELECT MAX(id) FROM lp_quote_final_submission WHERE oa_form_id=? AND accounting_month=?"
            + " AND returned_at IS NOT NULL";
    var original = service.currentRevision(form(), item(11L, "P-1"), "2026-09");
    var otherMonth = service.currentRevision(form(), item(11L, "P-1"), "2026-08");
    when(jdbc.queryForObject(query, Long.class, 1L, "2026-09")).thenReturn(91L);
    assertThat(service.currentRevision(form(), item(11L, "P-1"), "2026-09")).isNotEqualTo(original);
    assertThat(service.currentRevision(form(), item(11L, "P-1"), "2026-08")).isEqualTo(otherMonth);
  }

  @Test
  void financialPublicationChangesInvalidateNativeRulesWithoutChangingMaterialFiles() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString())).thenReturn(checksums(100L));
    when(jdbc.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL,
            String.class,
            11L,
            "2026-10",
            11L,
            "2026-10"))
        .thenReturn(List.of("M1"));
    when(jdbc.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL,
            String.class,
            12L,
            "2026-10",
            12L,
            "2026-10"))
        .thenReturn(List.of("FIXED"));
    when(jdbc.queryForList(
            "SELECT * FROM `lp_price_linked_item` WHERE material_code IN (?) ORDER BY id", "M1"))
        .thenReturn(
            List.of(
                Map.of(
                    "id",
                    1L,
                    "material_code",
                    "M1",
                    "business_unit_type",
                    "COMMERCIAL",
                    "org_code",
                    "210",
                    "pricing_month",
                    "2026-10",
                    "expression_version",
                    "ORIGINAL_V1",
                    "rule_status",
                    "PUBLISHED")));
    var publication = new java.util.concurrent.atomic.AtomicLong(38L);
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT b.id"),
            org.mockito.ArgumentMatchers.any(Object[].class)))
        .thenAnswer(
            invocation -> List.of(Map.of("id", publication.get(), "price_org_code", "210")));
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var form = form();
    var nativeItem = item(11L, "NATIVE");
    var fixedItem = item(12L, "FIXED");
    String nativeBefore = service.currentRevision(form, nativeItem, "2026-10");
    String fixedBefore = service.currentRevision(form, fixedItem, "2026-10");
    publication.set(52L);
    assertThat(service.currentRevision(form, nativeItem, "2026-10")).isNotEqualTo(nativeBefore);
    assertThat(service.currentRevision(form, fixedItem, "2026-10")).isEqualTo(fixedBefore);
  }

  @Test
  void financialPublicationChangesInvalidateNativeRangeRulesWithoutChangingMaterialFiles() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(anyString())).thenReturn(checksums(100L));
    when(jdbc.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL,
            String.class,
            11L,
            "2026-10",
            11L,
            "2026-10"))
        .thenReturn(List.of("M1"));
    when(jdbc.queryForList(
            CostInputRevisionServiceImpl.MATERIAL_CODES_SQL,
            String.class,
            12L,
            "2026-10",
            12L,
            "2026-10"))
        .thenReturn(List.of("FIXED"));
    when(jdbc.queryForList(
            "SELECT * FROM `lp_price_range_factor_rule` WHERE material_code IN (?) ORDER BY id",
            "M1"))
        .thenReturn(
            List.of(
                Map.of(
                    "id",
                    1L,
                    "material_code",
                    "M1",
                    "business_unit_type",
                    "COMMERCIAL",
                    "org_code",
                    "210",
                    "pricing_month",
                    "2026-10",
                    "source_upload_batch_id",
                    37L,
                    "rule_status",
                    "PUBLISHED")));
    var publication = new java.util.concurrent.atomic.AtomicLong(38L);
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT b.id"),
            org.mockito.ArgumentMatchers.any(Object[].class)))
        .thenAnswer(
            invocation -> List.of(Map.of("id", publication.get(), "price_org_code", "210")));
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var form = form();
    var nativeItem = item(11L, "NATIVE");
    var fixedItem = item(12L, "FIXED");
    String nativeBefore = service.currentRevision(form, nativeItem, "2026-10");
    String fixedBefore = service.currentRevision(form, fixedItem, "2026-10");
    publication.set(52L);
    assertThat(service.currentRevision(form, nativeItem, "2026-10")).isNotEqualTo(nativeBefore);
    assertThat(service.currentRevision(form, fixedItem, "2026-10")).isEqualTo(fixedBefore);
  }

  @Test
  void sameFinancialRowCorrectionInvalidatesEvenWhenPublicationIdAndHashStayUnchanged() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT b.id"),
            org.mockito.ArgumentMatchers.any(Object[].class)))
        .thenReturn(List.of(Map.of("id", 38L, "content_hash", "unchanged")));
    var price = new java.util.concurrent.atomic.AtomicReference<>(new BigDecimal("90"));
    when(jdbc.queryForList(
            org.mockito.ArgumentMatchers.startsWith("SELECT p.*"),
            org.mockito.ArgumentMatchers.eq(38L)))
        .thenAnswer(
            invocation ->
                List.of(
                    Map.of(
                        "id",
                        101L,
                        "price",
                        price.get(),
                        "unit",
                        "CNY_KG",
                        "tax_included",
                        1,
                        "canonical_factor_key",
                        "Cu")));
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var before = service.financePublicationRevision("COMMERCIAL", "2026-10", null);
    assertThat(service.financePublicationRevision("COMMERCIAL", "2026-10", null)).isEqualTo(before);
    price.set(new BigDecimal("100"));
    assertThat(service.financePublicationRevision("COMMERCIAL", "2026-10", null))
        .isNotEqualTo(before);
  }

  @Test
  void partialNewMonthInvalidatesOlderSuccessEvenWhenThisMaterialsRuleIsUnchanged() {
    var jdbc = mock(JdbcTemplate.class);
    when(jdbc.queryForList(CostInputRevisionServiceImpl.SOURCE_CHECKSUM_SQL)).thenReturn(checksums(100L));
    when(jdbc.queryForList(MATERIAL_CODES_SQL(), String.class, 11L, "2026-11", 11L, "2026-11"))
        .thenReturn(List.of("M1"));
    when(jdbc.queryForList(
            "SELECT * FROM `lp_price_linked_item` WHERE material_code IN (?) ORDER BY id", "M1"))
        .thenReturn(
            List.of(
                Map.of(
                    "id",
                    1L,
                    "business_unit_type",
                    "COMMERCIAL",
                    "org_code",
                    "210",
                    "pricing_month",
                    "2026-10",
                    "expression_version",
                    "ORIGINAL_V1",
                    "rule_status",
                    "PUBLISHED")));
    var month = new java.util.concurrent.atomic.AtomicReference<>("2026-10");
    when(jdbc.queryForObject(
            org.mockito.ArgumentMatchers.startsWith("SELECT MAX(pricing_month)"),
            org.mockito.ArgumentMatchers.eq(String.class),
            org.mockito.ArgumentMatchers.any(Object[].class)))
        .thenAnswer(invocation -> month.get());
    var service = new CostInputRevisionServiceImpl(jdbc, (ignoredForm, ignoredItem, ignoredMonth) -> com.sanhua.marketingcost.service.QuotationMonthlyPriceInputs.Scope.unprepared());
    var before = service.currentRevision(form(), item(11L, "P1"), "2026-11");
    month.set("2026-11");
    assertThat(service.currentRevision(form(), item(11L, "P1"), "2026-11")).isNotEqualTo(before);
  }

  private static String MATERIAL_CODES_SQL() {
    return CostInputRevisionServiceImpl.MATERIAL_CODES_SQL;
  }

  private OaForm form() {
    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-1");
    form.setCustomer("ACME");
    form.setBusinessUnitType("COMMERCIAL");
    form.setCopperPrice(new BigDecimal("90000"));
    return form;
  }

  private OaFormItem item(Long id, String materialNo) {
    OaFormItem item = new OaFormItem();
    item.setId(id);
    item.setMaterialNo(materialNo);
    item.setPackageMethod("BOX");
    item.setBusinessUnitType("COMMERCIAL");
    return item;
  }
}
