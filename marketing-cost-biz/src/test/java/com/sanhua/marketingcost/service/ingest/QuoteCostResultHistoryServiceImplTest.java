package com.sanhua.marketingcost.service.ingest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sanhua.marketingcost.dto.ingest.QuoteCostResultHistoryResponse;
import com.sanhua.marketingcost.dto.ingest.QuoteMonthlyCostResultDetailResponse;
import com.sanhua.marketingcost.entity.MonthlyRepriceBatch;
import com.sanhua.marketingcost.dto.MonthlyRepriceCostItemDto;
import com.sanhua.marketingcost.dto.MonthlyRepricePartItemDto;
import com.sanhua.marketingcost.entity.MonthlyRepriceResult;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.mapper.MonthlyRepriceBatchMapper;
import com.sanhua.marketingcost.service.MonthlyRepriceQueryService;
import com.sanhua.marketingcost.mapper.MonthlyRepriceResultMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteCostRunVersionMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class QuoteCostResultHistoryServiceImplTest {
  private OaFormMapper formMapper;
  private OaFormItemMapper itemMapper;
  private QuoteCostRunVersionMapper versionMapper;
  private MonthlyRepriceBatchMapper batchMapper;
  private MonthlyRepriceResultMapper resultMapper;
  private MonthlyRepriceQueryService monthlyQuery;
  private QuoteCostResultHistoryServiceImpl service;

  @BeforeEach
  void setUp() {
    formMapper = mock(OaFormMapper.class);
    itemMapper = mock(OaFormItemMapper.class);
    versionMapper = mock(QuoteCostRunVersionMapper.class);
    batchMapper = mock(MonthlyRepriceBatchMapper.class);
    resultMapper = mock(MonthlyRepriceResultMapper.class);
    monthlyQuery = mock(MonthlyRepriceQueryService.class);
    service =
        new QuoteCostResultHistoryServiceImpl(
            formMapper, itemMapper, versionMapper, batchMapper, resultMapper, monthlyQuery);

    UsernamePasswordAuthenticationToken authentication =
        new UsernamePasswordAuthenticationToken("finance", null, List.of());
    authentication.setDetails(Map.of(BusinessUnitContext.KEY_BUSINESS_UNIT_TYPE, "COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(authentication);

    when(formMapper.selectOne(any())).thenReturn(form());
    when(itemMapper.selectById(9L)).thenReturn(item());
    when(itemMapper.selectCount(any())).thenReturn(1L);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  void defaultsToTheOnlySavedQuoteAndShowsConfirmedMonthlyResultSeparately() {
    QuoteCostRunVersion quote = quoteVersion();
    quote.setCuMaterialAdjustment(new BigDecimal("-0.92920427"));
    quote.setFinalQuoteAmount(new BigDecimal("150.13413673"));
    MonthlyRepriceResult monthly = monthlyResult();
    when(versionMapper.selectList(any())).thenReturn(List.of(quote));
    when(resultMapper.publishedLegacyResults(any(),any(),any())).thenReturn(List.of(monthly));
    when(batchMapper.selectList(any())).thenReturn(List.of(confirmedBatch()));

    QuoteCostResultHistoryResponse response =
        service.listHistory("FI-SC-006-20260327-037", 9L);

    assertThat(response.getResults()).hasSize(2);
    assertThat(response.getResults().get(0).getResultTypeLabel()).isEqualTo("原报价结果");
    assertThat(response.getResults().get(0).getPeriodMonth()).isEqualTo("2026-03");
    assertThat(response.getResults().get(0).getTotalCost()).isEqualByComparingTo("151.063341");
    assertThat(response.getResults().get(0).getCuMaterialAdjustment()).isEqualByComparingTo("-0.92920427");
    assertThat(response.getResults().get(0).getFinalQuoteAmount()).isEqualByComparingTo("150.13413673");
    assertThat(response.getResults().get(0).isDefaultResult()).isTrue();
    assertThat(response.getResults().get(1).getResultTypeLabel()).isEqualTo("月度调价结果");
    assertThat(response.getResults().get(1).getPeriodMonth()).isEqualTo("2026-05");
    assertThat(response.getResults().get(1).getTotalCost()).isEqualByComparingTo("151.063345");
    assertThat(response.getResults().get(1).getCuMaterialAdjustment()).isNull();
    assertThat(response.getResults().get(1).getFinalQuoteAmount()).isNull();
    assertThat(response.getResults().get(1).isDefaultResult()).isFalse();
  }

  @Test
  void defaultsToLatestSavedQuoteWhenOriginalAndRecalculationsAreAvailable() {
    QuoteCostRunVersion original = quoteVersion();
    QuoteCostRunVersion second = quoteVersion();
    second.setId(8L);
    second.setTrialFinishedAt(original.getTrialFinishedAt().plusDays(1));
    QuoteCostRunVersion latest = quoteVersion();
    latest.setId(9L);
    latest.setTrialFinishedAt(second.getTrialFinishedAt().plusHours(1));
    when(versionMapper.selectList(any())).thenReturn(List.of(original, second, latest));

    var rows = service.listHistory(form().getOaNo(), 9L).getResults();

    assertThat(rows).filteredOn(row -> row.isDefaultResult())
        .extracting("versionId").containsExactly(9L);
    assertThat(rows).extracting("versionId").containsExactly(9L, 8L, 7L);
    assertThat(rows).extracting("resultTypeLabel")
        .containsExactly("报价重新核算结果", "报价重新核算结果", "原报价结果");
  }

  @Test
  void queriesTheExactSavedLineEvenWhenCostingResolvesAModelToAnotherMaterialCode() {
    OaFormItem modelOnly = item();
    modelOnly.setMaterialNo(null);
    modelOnly.setSunlModel("S211AL-300M2-01");
    when(itemMapper.selectById(9L)).thenReturn(modelOnly);
    TableInfoHelper.initTableInfo(new MapperBuilderAssistant(new MybatisConfiguration(), ""), QuoteCostRunVersion.class);

    QuoteCostRunVersion saved = quoteVersion();
    saved.setProductCode("1053100052587");
    when(versionMapper.selectList(any())).thenAnswer(call -> {
      Wrapper<?> query = call.getArgument(0);
      assertThat(query.getSqlSegment()).contains("oa_form_item_id =", "OR product_code =");
      return List.of(saved);
    });
    var results = service.listHistory(form().getOaNo(), 9L).getResults();
    assertThat(results).extracting("versionId").containsExactly(saved.getId());

    when(itemMapper.selectCount(any())).thenReturn(2L);
    doAnswer(call -> {
      Wrapper<?> query = call.getArgument(0);
      assertThat(query.getSqlSegment()).contains("oa_form_item_id =").doesNotContain("product_code =");
      return List.of(saved);
    }).when(versionMapper).selectList(any());
    assertThat(service.listHistory(form().getOaNo(), 9L).getResults())
        .extracting("versionId").containsExactly(saved.getId());
  }

  @Test
  void readsSavedHistoryWhenSpecificationIsTheOnlyQuoteProductIdentity() {
    OaFormItem specificationOnly = item();
    specificationOnly.setMaterialNo(null);
    specificationOnly.setSpec("050~060 卷宽");
    when(itemMapper.selectById(9L)).thenReturn(specificationOnly);
    QuoteCostRunVersion saved = quoteVersion();
    when(versionMapper.selectList(any())).thenReturn(List.of(saved));

    var result = service.listHistory(form().getOaNo(), 9L);

    assertThat(result.getProductCode()).isEqualTo("SPEC:050~060 卷宽");
    assertThat(result.getResults()).extracting("versionId").containsExactly(saved.getId());
  }

  @Test
  void readsMonthlyDetailsForDeletedLegacyItemWhenOneActiveProductMatches() {
    MonthlyRepriceResult monthly = monthlyResult();
    MonthlyRepricePartItemDto part = new MonthlyRepricePartItemDto();
    part.setPartCode("PART-1");
    MonthlyRepriceCostItemDto cost = new MonthlyRepriceCostItemDto();
    cost.setCostItemCode("TOTAL");
    when(resultMapper.selectById(6L)).thenReturn(monthly);
    when(resultMapper.publishedResult(monthly.getRepriceNo(),6L)).thenReturn(monthly);
    when(batchMapper.selectOne(any())).thenReturn(confirmedBatch());
    when(monthlyQuery.listPublishedPartItems(monthly.getRepriceNo(), 6L)).thenReturn(List.of(part));
    when(monthlyQuery.listPublishedCostItems(monthly.getRepriceNo(), 6L)).thenReturn(List.of(cost));

    QuoteMonthlyCostResultDetailResponse response =
        service.getMonthlyResult("FI-SC-006-20260327-037", 9L, 6L);

    assertThat(response.getResult().getResultType()).isEqualTo("MONTHLY_REPRICE");
    assertThat(response.getPartItems()).extracting("partCode").containsExactly("PART-1");
    assertThat(response.getCostItems()).extracting("costItemCode").containsExactly("TOTAL");
  }

  @Test
  void doesNotExposeUnconfirmedMonthlyResult() {
    when(versionMapper.selectList(any())).thenReturn(List.of(quoteVersion()));
    when(resultMapper.publishedLegacyResults(any(),any(),any())).thenReturn(List.of(monthlyResult()));
    when(batchMapper.selectList(any())).thenReturn(List.of());

    QuoteCostResultHistoryResponse response =
        service.listHistory("FI-SC-006-20260327-037", 9L);

    assertThat(response.getResults()).hasSize(1);
    assertThat(response.getResults().get(0).getResultType()).isEqualTo("QUOTE_COST");
  }

  @Test
  void rejectsMonthlyResultFromAnotherProduct() {
    MonthlyRepriceResult monthly = monthlyResult();
    monthly.setProductCode("OTHER");
    when(resultMapper.selectById(6L)).thenReturn(monthly);
    when(resultMapper.publishedResult(monthly.getRepriceNo(),6L)).thenReturn(monthly);

    assertThatThrownBy(
            () -> service.getMonthlyResult("FI-SC-006-20260327-037", 9L, 6L))
        .isInstanceOf(QuoteIngestException.class)
        .hasMessageContaining("不属于当前报价产品行");
  }

  @Test void mergedOaHistoryUsesExactSavedMembershipAndSharedDetailReader() {
    var monthly=monthlyResult();monthly.setReuseBatchId(17L);monthly.setContractVersion(1);
    monthly.setOaNo("SELECTED-OTHER-OA");monthly.setOaFormItemId(20L);
    when(resultMapper.confirmedForSource("COMMERCIAL",form().getOaNo(),9L,"1079900000536"))
        .thenReturn(List.of(monthly));
    when(batchMapper.selectList(any())).thenReturn(List.of(confirmedBatch()));
    assertThat(service.listHistory(form().getOaNo(),9L).getResults())
        .extracting("sourceId").containsExactly(6L);
    when(resultMapper.selectById(6L)).thenReturn(monthly);
    when(resultMapper.publishedResult(monthly.getRepriceNo(),6L)).thenReturn(monthly);
    when(batchMapper.selectOne(any())).thenReturn(confirmedBatch());
    when(resultMapper.sourceMembership(17L,6L,form().getOaNo(),9L)).thenReturn(1L);
    var part=new MonthlyRepricePartItemDto();part.setPartCode("SAVED-PART");
    when(monthlyQuery.listPublishedPartItems(monthly.getRepriceNo(),6L)).thenReturn(List.of(part));
    assertThat(service.getMonthlyResult(form().getOaNo(),9L,6L).getPartItems())
        .extracting("partCode").containsExactly("SAVED-PART");
    org.mockito.Mockito.verify(monthlyQuery).listPublishedCostItems(monthly.getRepriceNo(),6L);
  }

  @Test void newScopeCannotUseLegacySingleProductFallbackToClaimAnotherOaResult() {
    var monthly=monthlyResult();monthly.setReuseBatchId(17L);monthly.setContractVersion(1);
    when(resultMapper.selectById(6L)).thenReturn(monthly);
    when(resultMapper.publishedResult(monthly.getRepriceNo(),6L)).thenReturn(monthly);
    // Old history permits a reimported unique item; a new scope requires its saved source link.
    when(itemMapper.selectCount(any())).thenReturn(1L);
    assertThatThrownBy(() -> service.getMonthlyResult(form().getOaNo(),9L,6L))
        .isInstanceOf(QuoteIngestException.class).hasMessageContaining("不属于当前报价产品行");
    org.mockito.Mockito.verifyNoInteractions(monthlyQuery);
  }

  private OaForm form() {
    OaForm form = new OaForm();
    form.setId(8L);
    form.setOaNo("FI-SC-006-20260327-037");
    form.setAccountingPeriodMonth("2026-03");
    form.setBusinessUnitType("COMMERCIAL");
    return form;
  }

  private OaFormItem item() {
    OaFormItem item = new OaFormItem();
    item.setId(9L);
    item.setOaFormId(8L);
    item.setMaterialNo("1079900000536");
    item.setBusinessUnitType("COMMERCIAL");
    return item;
  }

  private QuoteCostRunVersion quoteVersion() {
    QuoteCostRunVersion version = new QuoteCostRunVersion();
    version.setId(7L);
    version.setOaNo("FI-SC-006-20260327-037");
    version.setOaFormItemId(9L);
    version.setProductCode("1079900000536");
    version.setPricingMonth("2026-03");
    version.setResultPeriod("2026-03");
    version.setCostRunNo("LEGACY-RESULT-7");
    version.setStatus("HISTORY");
    version.setTotalCost(new BigDecimal("151.063341"));
    version.setTrialFinishedAt(LocalDateTime.of(2026, 3, 27, 12, 0));
    return version;
  }

  private MonthlyRepriceResult monthlyResult() {
    MonthlyRepriceResult result = new MonthlyRepriceResult();
    result.setId(6L);
    result.setRepriceNo("MRP20260527194551835e704decb");
    result.setPricingMonth("2026-05");
    result.setBusinessUnitType("COMMERCIAL");
    result.setOaNo("FI-SC-006-20260327-037");
    result.setOaFormItemId(8L);
    result.setProductCode("1079900000536");
    result.setCalcObjectKey("OA:8:1079900000536");
    result.setCalcStatus("SUCCESS");
    result.setTotalCost(new BigDecimal("151.063345"));
    result.setMaterialCost(new BigDecimal("100"));
    result.setUpdatedAt(LocalDateTime.of(2026, 5, 27, 19, 45));
    return result;
  }

  private MonthlyRepriceBatch confirmedBatch() {
    MonthlyRepriceBatch batch = new MonthlyRepriceBatch();
    batch.setRepriceNo("MRP20260527194551835e704decb");
    batch.setPricingMonth("2026-05");
    batch.setBusinessUnitType("COMMERCIAL");
    batch.setStatus("CONFIRMED");
    return batch;
  }
}
