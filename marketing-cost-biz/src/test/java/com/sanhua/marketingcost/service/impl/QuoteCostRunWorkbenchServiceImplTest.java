package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.CostRunCostItemDto;
import com.sanhua.marketingcost.dto.CostRunObjectResult;
import com.sanhua.marketingcost.dto.CostRunPartItemDto;
import com.sanhua.marketingcost.dto.CostRunResultDto;
import com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest;
import com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateResult;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareReadinessResult;
import com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunTrialRequest;
import com.sanhua.marketingcost.entity.CostRunCostItem;
import com.sanhua.marketingcost.entity.CostRunPartItem;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.entity.QuoteCostingWorkspace;
import com.sanhua.marketingcost.mapper.CostRunCostItemMapper;
import com.sanhua.marketingcost.mapper.CostRunPartItemMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteCostRunVersionMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.CostInputRevisionService;
import com.sanhua.marketingcost.service.CostRunResultService;
import com.sanhua.marketingcost.service.PricePrepareReadinessService;
import com.sanhua.marketingcost.service.PricePrepareService;
import com.sanhua.marketingcost.service.QuoteCostRunVersionNoGenerator;
import com.sanhua.marketingcost.service.QuoteCostingWorkspaceService;
import com.sanhua.marketingcost.service.QuoteCuAdjustmentCalcService;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.apache.poi.ss.usermodel.WorkbookFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

@DisplayName("QWB-07 成本核算 tab service")
class QuoteCostRunWorkbenchServiceImplTest {

  private static final String CURRENT_PERIOD = CostPricingPeriodUtils.currentPricingMonth();

  private OaFormMapper oaFormMapper;
  private OaFormItemMapper oaFormItemMapper;
  private QuoteCostRunVersionMapper versionMapper;
  private CostRunResultService resultService;
  private CostRunPartItemMapper partItemMapper;
  private CostRunCostItemMapper costItemMapper;
  private PricePrepareService pricePrepareService;
  private PricePrepareReadinessService readinessService;
  private QuoteCostRunVersionNoGenerator versionNoGenerator;
  private QuoteCuAdjustmentCalcService cuAdjustmentCalcService;
  private QuoteCostingWorkspaceService workspaceService;
  private QuoteCostRunWorkbenchServiceImpl service;
  private com.sanhua.marketingcost.service.JjbExportService sheetExporter;

  @BeforeAll
  static void initTableInfo() {
    MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
    TableInfoHelper.initTableInfo(assistant, OaForm.class);
    TableInfoHelper.initTableInfo(assistant, OaFormItem.class);
    TableInfoHelper.initTableInfo(assistant, QuoteCostRunVersion.class);
    TableInfoHelper.initTableInfo(assistant, CostRunPartItem.class);
    TableInfoHelper.initTableInfo(assistant, CostRunCostItem.class);
  }

  private final java.util.List<Object> publishedEvents = new java.util.ArrayList<>();

  @BeforeEach
  void setUp() {
    authenticate("COMMERCIAL");
    oaFormMapper = mock(OaFormMapper.class);
    oaFormItemMapper = mock(OaFormItemMapper.class);
    versionMapper = mock(QuoteCostRunVersionMapper.class);
    resultService = mock(CostRunResultService.class);
    partItemMapper = mock(CostRunPartItemMapper.class);
    costItemMapper = mock(CostRunCostItemMapper.class);
    pricePrepareService = mock(PricePrepareService.class);
    readinessService = mock(PricePrepareReadinessService.class);
    versionNoGenerator = mock(QuoteCostRunVersionNoGenerator.class);
    cuAdjustmentCalcService = mock(QuoteCuAdjustmentCalcService.class);
    workspaceService = mock(QuoteCostingWorkspaceService.class);
    when(oaFormMapper.selectOne(any(Wrapper.class))).thenReturn(form());
    when(oaFormItemMapper.selectById(101L)).thenReturn(item(101L, "TOP-A"));
    when(oaFormItemMapper.selectOne(any(Wrapper.class))).thenReturn(item(101L, "TOP-A"));
    when(oaFormItemMapper.selectForCostCompletion(anyLong(), anyLong(), anyString()))
        .thenReturn(item(101L, "TOP-A"));
    QuoteCostingWorkspace workspace = workspace();
    when(workspaceService.find(101L, CURRENT_PERIOD)).thenReturn(Optional.of(workspace));
    when(workspaceService.lockOrCreate(
            anyString(), anyLong(), anyString(), anyString(), anyString()))
        .thenReturn(workspace);
    when(workspaceService.update(any(QuoteCostingWorkspace.class), any(Integer.class)))
        .thenAnswer(invocation -> invocation.getArgument(0));
    when(readinessService.check(anyString(), anyLong(), anyString(), anyString()))
        .thenReturn(PricePrepareReadinessResult.ready("PPR-1", CURRENT_PERIOD, "SUCCESS"));
    PricePrepareGenerateResult prepareResult = new PricePrepareGenerateResult();
    prepareResult.setPrepareNo("PPR-1");
    prepareResult.setOaNo("OA-001");
    prepareResult.setOaFormItemId(101L);
    prepareResult.setTopProductCode("TOP-A");
    prepareResult.setPeriodMonth(CURRENT_PERIOD);
    prepareResult.setStatus("SUCCESS");
    when(pricePrepareService.generate(any())).thenReturn(prepareResult);
    sheetExporter = mock(com.sanhua.marketingcost.service.JjbExportService.class);
    service =
        new QuoteCostRunWorkbenchServiceImpl(
            oaFormMapper,
            oaFormItemMapper,
            versionMapper,
            resultService,
            partItemMapper,
            costItemMapper,
            readinessService,
            versionNoGenerator,
            cuAdjustmentCalcService,
            workspaceService, null, mockSheetReader(), sheetExporter, unit -> com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth(), publishedEvents::add);
  }

  @AfterEach
  void tearDown() {
    SecurityContextHolder.clearContext();
  }

  @Test
  @DisplayName("查询页不再接受旧兼容的带缺口继续标记")
  void getCostRunBlocksLegacyAllowContinueFlag() {
    when(readinessService.check("OA-001", 101L, "TOP-A", CURRENT_PERIOD))
        .thenReturn(
            PricePrepareReadinessResult.notReady(
                "PARTIAL",
                true,
                false,
                "价格准备未完成，实时成本将继续，结果可能缺价",
                "PPR-1",
                CURRENT_PERIOD,
                "PARTIAL",
                1,
                List.of("MAT-1 缺价")));

    var response = service.getCostRun("OA-001", 101L, CURRENT_PERIOD);

    assertThat(response.isCanStartTrial()).isFalse();
    assertThat(response.getBlockingReasons()).containsExactly("价格准备未完成，实时成本将继续，结果可能缺价");
  }

  @Test
  @DisplayName("统一流水线成本核算在同一事务内自动形成 SUCCESS")
  void runToSuccessCompletesAutomatically() {
    QuoteCostRunVersion version = version(88L, "RUNNING-1", "RUNNING", "TOP-A");
    stubCalculation(version, "123.450000");
    when(versionNoGenerator.nextVersionNo(101L, "TOP-A")).thenReturn("COST-AUTO-V1");
    when(versionMapper.update(any(QuoteCostRunVersion.class), any(Wrapper.class))).thenReturn(1);
    when(versionMapper.selectById(88L)).thenReturn(version);
    when(versionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(version));
    when(partItemMapper.selectCount(any(Wrapper.class))).thenReturn(1L);
    when(costItemMapper.selectCount(any(Wrapper.class))).thenReturn(1L);
    CostRunPartItem storedPart = new CostRunPartItem();
    storedPart.setPartCode("PART-1");
    storedPart.setAmount(BigDecimal.TEN);
    storedPart.setRemark("单一供应商价格，已按审批价格计算；联动价底稿[沿用历史价=否]");
    CostRunCostItem storedTotal = new CostRunCostItem();
    storedTotal.setCostCode("TOTAL");
    storedTotal.setAmount(new BigDecimal("123.450000"));
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(storedPart));
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(storedTotal));
    when(oaFormItemMapper.countRunnableItems(10L)).thenReturn(1L);
    when(oaFormItemMapper.countCalculatedRunnableItems(10L)).thenReturn(1L);

    var response =
        service.runToSuccess("OA-001", 101L, new QuoteCostRunTrialRequest(), "pipeline-user");
    assertThat(publishedEvents).containsExactly(new com.sanhua.marketingcost.service.reprice.report.OrdinaryCostSaved(88));

    assertThat(response.getCurrentDisplayVersion().getStatus()).isEqualTo("SUCCESS");
    assertThat(response.getCurrentDisplayVersion().getVersionNo()).isEqualTo("COST-AUTO-V1");
    assertThat(version.getDataQualityStatus()).isEqualTo("COMPLETE");
    assertThat(version.getDataQualityWarningCount()).isZero();
    assertThat(response.getVersions())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getDisplayStatus()).isEqualTo("当前成功");
              assertThat(row.isCurrentConfirmed()).isTrue();
              assertThat(row.isStale()).isFalse();
            });
    ArgumentCaptor<QuoteCuAdjustmentCalcRequest> requestCaptor =
        ArgumentCaptor.forClass(QuoteCuAdjustmentCalcRequest.class);
    verify(cuAdjustmentCalcService).calculate(requestCaptor.capture());
    assertThat(requestCaptor.getValue().automaticCompletion()).isTrue();
    verify(oaFormItemMapper).update(eq(null), any(Wrapper.class));
    verify(workspaceService).update(any(QuoteCostingWorkspace.class), any(Integer.class));
  }

  @Test
  @DisplayName("完成时只持久化真正的明细告警，不把普通说明误报为告警")
  void runToSuccessPersistsDataQualityWarning() {
    QuoteCostRunVersion version = version(89L, "RUNNING-2", "RUNNING", "TOP-A");
    stubCalculation(version, "123.450000");
    when(versionNoGenerator.nextVersionNo(101L, "TOP-A")).thenReturn("COST-AUTO-V2");
    when(versionMapper.update(any(QuoteCostRunVersion.class), any(Wrapper.class))).thenReturn(1);
    when(versionMapper.selectById(89L)).thenReturn(version);
    when(versionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(version));
    CostRunPartItem storedPart = new CostRunPartItem();
    storedPart.setPartCode("PART-1");
    storedPart.setAmount(BigDecimal.TEN);
    storedPart.setRemark("沿用历史价");
    CostRunCostItem storedTotal = new CostRunCostItem();
    storedTotal.setCostCode("TOTAL");
    storedTotal.setAmount(new BigDecimal("123.450000"));
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(storedPart));
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(storedTotal));
    when(oaFormItemMapper.countRunnableItems(10L)).thenReturn(1L);
    when(oaFormItemMapper.countCalculatedRunnableItems(10L)).thenReturn(1L);

    service.runToSuccess("OA-001", 101L, new QuoteCostRunTrialRequest(), "pipeline-user");

    assertThat(version.getDataQualityStatus()).isEqualTo("WARNING");
    assertThat(version.getDataQualityWarningCount()).isEqualTo(1);
    assertThat(version.getDataQualitySummary()).contains("PART-1", "沿用历史价");
  }

  @Test
  void approvedFallbacksAndOptionalBlanksAreCompleteOnSave() {
    var version = version(89L, "RUNNING-2", "RUNNING", "TOP-A");
    stubCalculation(version, "123.450000");
    var costs = resolvedFallbackCosts();
    version.setCostItemCount(costs.size());
    when(versionMapper.update(any(QuoteCostRunVersion.class), any(Wrapper.class))).thenReturn(1);
    when(versionMapper.selectById(89L)).thenReturn(version);
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(costs);
    var part = new CostRunPartItem();
    part.setAmount(BigDecimal.TEN);
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(part));

    service.runToSuccess("OA-001", 101L, new QuoteCostRunTrialRequest(), "pipeline-user");

    assertThat(version.getDataQualityStatus()).isEqualTo("COMPLETE");
    assertThat(version.getDataQualityWarningCount()).isZero();
  }

  @Test
  void savedWarningIsReassessedWithoutChangingHistoryOrAmounts() {
    var saved = savedQualityVersion(resolvedFallbackCosts());
    var response = service.getCostRun("OA-001", 101L, CURRENT_PERIOD);

    assertThat(response.getCurrentDisplayVersion().getDataQualityStatus()).isEqualTo("COMPLETE");
    assertThat(response.getLatestConfirmed().getDataQualityWarningCount()).isZero();
    assertThat(response.getCurrentDisplayVersion().getTotalCost()).isEqualByComparingTo("123.45");
    assertThat(saved.getDataQualityStatus()).isEqualTo("WARNING");
    assertThat(response.getCostItems()).anySatisfy(row ->
        assertThat(row.getRemark()).contains("按OA事业部"));
    verify(versionMapper, never()).update(any(QuoteCostRunVersion.class), any(Wrapper.class));
    verify(workspaceService, never()).update(any(), any(Integer.class));
    verify(cuAdjustmentCalcService, never()).calculate(any());
  }

  @Test
  void resolvedFallbackDoesNotHideRealWarningInSameRemark() {
    var costs = resolvedFallbackCosts();
    costs.get(1).setRemark(costs.get(1).getRemark() + "；来源已过期，请财务关注");
    savedQualityVersion(costs);
    var quality = service.getCostRun("OA-001", 101L, CURRENT_PERIOD).getCurrentDisplayVersion();
    assertThat(quality.getDataQualityStatus()).isEqualTo("WARNING");
    assertThat(quality.getDataQualityWarningCount()).isEqualTo(1);
    assertThat(quality.getDataQualitySummary()).contains("来源已过期").doesNotContain("公共净损失率缺失");
  }

  @Test
  void missingRequiredRateCannotBeHiddenByOldZeroAmount() {
    var costs = resolvedFallbackCosts();
    costs.add(storedCost("WATER_POWER", "0", null, null));
    savedQualityVersion(costs);
    var quality = service.getCostRun("OA-001", 101L, CURRENT_PERIOD).getCurrentDisplayVersion();
    assertThat(quality.getDataQualityStatus()).isEqualTo("WARNING");
    assertThat(quality.getDataQualitySummary()).contains("WATER_POWER", "费率缺失");
  }

  @Test
  void missingRequiredAmountAndInvalidOptionalConfigurationRemainWarnings() {
    var costs = resolvedFallbackCosts();
    costs.add(storedCost("SALARY", null, null, null));
    costs.get(costs.size() - 2).setRemark("费用配置异常");
    savedQualityVersion(costs);
    var quality = service.getCostRun("OA-001", 101L, CURRENT_PERIOD).getCurrentDisplayVersion();
    assertThat(quality.getDataQualityStatus()).isEqualTo("WARNING");
    assertThat(quality.getDataQualitySummary()).contains("SALARY 金额为空", "费用配置异常");
  }

  private QuoteCostRunVersion savedQualityVersion(List<CostRunCostItem> costs) {
    var version = version(88L, "SAVED-1", "SUCCESS", "TOP-A");
    version.setTotalCost(new BigDecimal("123.45"));
    version.setPartItemCount(0);
    version.setCostItemCount(costs.size());
    version.setDataQualityStatus("WARNING");
    version.setDataQualityWarningCount(12);
    version.setDataQualitySummary("旧的误报警告");
    when(versionMapper.selectOne(any(Wrapper.class))).thenReturn(null, version);
    when(versionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(version));
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(costs);
    return version;
  }

  private List<CostRunCostItem> resolvedFallbackCosts() {
    var costs = new java.util.ArrayList<CostRunCostItem>();
    costs.add(storedCost("TOTAL", "123.45", null, null));
    costs.add(storedCost("LOSS", "0.2", "0.01", "公共净损失率缺失，采用已审批补录版本 154"));
    costs.add(storedCost("MANUFACTURE", "0.6", "0.15",
        "成品料号 1145100050625 未找到 U9 主档，按OA事业部 电子产品事业部 匹配制造费用率"));
    costs.add(storedCost("OVERHAUL", "0.04", "0.004304",
        "成品料号 1145100050625 未找到 U9 主档，按OA事业部 电子产品事业部 匹配部门经费"));
    for (String code : List.of("OTHER_EXP_TECH_MOULD", "OTHER_EXP_TECH_CERTIFICATION",
        "OTHER_EXP_TECH_DEPRECIATION", "OTHER_EXP_TECH_TOOLING", "DEPT_OTHER")) {
      costs.add(storedCost(code, null, null, null));
    }
    return costs;
  }

  private CostRunCostItem storedCost(String code, String amount, String rate, String remark) {
    var cost = new CostRunCostItem();
    cost.setCostCode(code);
    cost.setAmount(amount == null ? null : new BigDecimal(amount));
    cost.setRate(rate == null ? null : new BigDecimal(rate));
    cost.setRemark(remark);
    return cost;
  }

  @Test
  @DisplayName("提交后上游输入修订发生变化时回滚结果")
  void runToSuccessRejectsChangedSourceRevision() {
    CostInputRevisionService inputRevisionService = mock(CostInputRevisionService.class);
    QuoteCostRunWorkbenchServiceImpl revisionAwareService =
        new QuoteCostRunWorkbenchServiceImpl(
            oaFormMapper,
            oaFormItemMapper,
            versionMapper,
            resultService,
            partItemMapper,
            costItemMapper,
            readinessService,
            versionNoGenerator,
            cuAdjustmentCalcService,
            workspaceService,
            inputRevisionService, mockSheetReader(), sheetExporter, unit -> com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth(), event -> {});
    QuoteCostRunVersion version = version(90L, "RUNNING-3", "RUNNING", "TOP-A");
    stubCalculation(version, "123.450000");
    when(inputRevisionService.pricedRevision(
            any(OaForm.class), any(OaFormItem.class), anyString(), anyString()))
        .thenReturn("changed-revision");
    QuoteCostRunTrialRequest request = new QuoteCostRunTrialRequest();
    request.setSourceRevision("submitted-revision");
    var prepared = PricePrepareReadinessResult.ready("PPR-1", CURRENT_PERIOD, "SUCCESS");
    prepared.setSourceRevision("submitted-revision");
    when(readinessService.check(anyString(), anyLong(), anyString(), anyString()))
        .thenReturn(prepared);

    assertThatThrownBy(
            () -> revisionAwareService.runToSuccess("OA-001", 101L, request, "pipeline-user"))
        .isInstanceOf(org.springframework.dao.ConcurrencyFailureException.class)
        .hasMessageContaining("上游业务输入已变化");

    verify(versionMapper, never()).update(any(QuoteCostRunVersion.class), any(Wrapper.class));
  }

  @Test
  void directCostRequestWithoutRevisionStillRejectsInputsChangedDuringCalculation() {
    var revisions = mock(CostInputRevisionService.class);
    var guarded =
        new QuoteCostRunWorkbenchServiceImpl(
            oaFormMapper,
            oaFormItemMapper,
            versionMapper,
            resultService,
            partItemMapper,
            costItemMapper,
            readinessService,
            versionNoGenerator,
            cuAdjustmentCalcService,
            workspaceService,
            revisions, mockSheetReader(), sheetExporter, unit -> com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth(), event -> {});
    stubCalculation(version(90L, "RUNNING-3", "RUNNING", "TOP-A"), "123.450000");
    var prepared = PricePrepareReadinessResult.ready("PPR-1", CURRENT_PERIOD, "SUCCESS");
    prepared.setSourceRevision("prepared-input");
    when(readinessService.check(anyString(), anyLong(), anyString(), anyString()))
        .thenReturn(prepared);
    when(revisions.pricedRevision(any(), any(), anyString(), anyString()))
        .thenReturn("prepared-input", "changed-input");
    assertThatThrownBy(() -> guarded.runToSuccess("OA-001", 101L, null, "pipeline-user"))
        .isInstanceOf(org.springframework.dao.ConcurrencyFailureException.class)
        .hasMessageContaining("上游业务输入已变化");
    verify(cuAdjustmentCalcService).calculate(any());
    verify(versionMapper, never()).update(any(QuoteCostRunVersion.class), any(Wrapper.class));
  }

  @Test
  @DisplayName("统一流水线成本异常时不切换旧成功版本或工作区指针")
  void runToSuccessKeepsCurrentVersionWhenCalculationFails() {
    OaFormItem currentItem = item(101L, "TOP-A");
    currentItem.setConfirmedCostVersionId(77L);
    when(oaFormItemMapper.selectById(101L)).thenReturn(currentItem);
    when(cuAdjustmentCalcService.calculate(any()))
        .thenThrow(new IllegalStateException("cost engine failed"));

    assertThatThrownBy(
            () ->
                service.runToSuccess(
                    "OA-001", 101L, new QuoteCostRunTrialRequest(), "pipeline-user"))
        .isInstanceOf(IllegalStateException.class)
        .hasMessageContaining("cost engine failed");

    verify(oaFormItemMapper, never()).update(eq(null), any(Wrapper.class));
    verify(oaFormMapper, never()).update(eq(null), any(Wrapper.class));
    verify(workspaceService, never()).update(any(QuoteCostingWorkspace.class), any(Integer.class));
    assertThat(publishedEvents).isEmpty();
  }

  @Test
  @DisplayName("查询默认展示最新 CONFIRMED 并读取版本结果")
  void getCostRunDisplaysLatestConfirmed() {
    QuoteCostRunVersion trial = version(77L, "TRIAL-1", "TRIAL", "TOP-A");
    trial.setTotalCost(new BigDecimal("98.00"));
    QuoteCostRunVersion confirmed = version(88L, "TRIAL-2", "CONFIRMED", "TOP-A");
    confirmed.setVersionNo("COST-20260609-0001-V1");
    confirmed.setTotalCost(new BigDecimal("123.45"));
    when(versionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(confirmed));
    when(versionMapper.selectOne(any(Wrapper.class))).thenReturn(null, confirmed);
    when(resultService.getResult(88L)).thenReturn(result("123.45"));
    CostRunPartItem part = new CostRunPartItem();
    part.setPartCode("PART-1");
    part.setAmount(BigDecimal.TEN);
    part.setPriceOrgCode("210");
    part.setMaterialOrganizationCode("COMMERCIAL");
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(part));
    CostRunCostItem cost = new CostRunCostItem();
    cost.setCostCode("TOTAL");
    cost.setAmount(new BigDecimal("123.45"));
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(cost));

    var response = service.getCostRun("OA-001", 101L, CURRENT_PERIOD);

    assertThat(response.getLatestTrial()).isNull();
    assertThat(response.getLatestConfirmed().getVersionNo()).isEqualTo("COST-20260609-0001-V1");
    assertThat(response.getPartItems())
        .singleElement()
        .satisfies(
            row -> {
              assertThat(row.getPriceOrgCode()).isEqualTo("210");
              assertThat(row.getMaterialOrganizationCode()).isEqualTo("COMMERCIAL");
            });
    assertThat(response.getCurrentDisplayVersion().getId()).isEqualTo(88L);
    assertThat(response.getResultHeader().getTotalCost()).isEqualByComparingTo("123.45");
    assertThat(response.getPartItems()).hasSize(1);
    assertThat(response.getCostItems()).hasSize(1);
    assertThat(response.isCanStartTrial()).isTrue();
  }

  @Test
  @DisplayName("查询返回最新试算、当前已确认和历史版本，且查询过程不修改版本")
  void getCostRunReturnsSortedVersionRows() {
    OaFormItem currentItem = item(101L, "TOP-A");
    currentItem.setConfirmedCostVersionId(99L);
    when(oaFormItemMapper.selectById(101L)).thenReturn(currentItem);
    QuoteCostRunVersion trial = version(77L, "TRIAL-2", "TRIAL", "TOP-A");
    trial.setTotalCost(new BigDecimal("138.00"));
    trial.setPartItemCount(26);
    trial.setCostItemCount(24);
    trial.setTrialFinishedAt(LocalDateTime.of(2026, 6, 18, 9, 6, 37));
    QuoteCostRunVersion oldTrial = version(66L, "TRIAL-OLD", "TRIAL", "TOP-A");
    oldTrial.setTotalCost(new BigDecimal("130.00"));
    oldTrial.setTrialFinishedAt(LocalDateTime.of(2026, 6, 18, 8, 30, 0));
    QuoteCostRunVersion current = version(99L, "TRIAL-3", "CONFIRMED", "TOP-A");
    current.setVersionNo("COST-20260618-0001-V2");
    current.setTotalCost(new BigDecimal("139.00"));
    current.setTrialFinishedAt(LocalDateTime.of(2026, 6, 18, 10, 0, 0));
    current.setConfirmedAt(LocalDateTime.of(2026, 6, 18, 10, 5, 0));
    current.setConfirmedBy("bob");
    QuoteCostRunVersion history = version(88L, "TRIAL-1", "VOIDED", "TOP-A");
    history.setVersionNo("COST-20260615-0001-V1");
    history.setTotalCost(new BigDecimal("123.45"));
    history.setTrialFinishedAt(LocalDateTime.of(2026, 6, 15, 15, 15, 23));
    history.setConfirmedAt(LocalDateTime.of(2026, 6, 15, 15, 36, 2));
    history.setConfirmedBy("alice");
    when(versionMapper.selectOne(any(Wrapper.class))).thenReturn(trial, current);
    when(versionMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(oldTrial, history, current, trial));
    when(resultService.getResult(77L)).thenReturn(result("138.00"));
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

    var response = service.getCostRun("OA-001", 101L, CURRENT_PERIOD);

    assertThat(response.getLatestTrial().getId()).isEqualTo(77L);
    assertThat(response.getCurrentDisplayVersion().getId()).isEqualTo(77L);
    assertThat(response.getVersions()).extracting("id").containsExactly(77L, 99L, 88L);
    assertThat(response.getVersions().get(0).getDisplayStatus()).isEqualTo("历史试算");
    assertThat(response.getVersions().get(1).getDisplayStatus()).isEqualTo("当前成功");
    assertThat(response.getVersions().get(1).isCurrentConfirmed()).isTrue();
    assertThat(response.getVersions().get(2).getDisplayStatus()).isEqualTo("历史版本");
    assertThat(response.getVersions().get(2).isStale()).isTrue();
    assertThat(response.getVersions().get(2).isCanViewSheet()).isTrue();
    assertThat(response.getVersions().get(2).isCanViewTrace()).isTrue();
    verify(versionMapper, never()).update(any(QuoteCostRunVersion.class), any(Wrapper.class));
    verify(versionMapper, never()).delete(any(Wrapper.class));
  }

  @Test
  @DisplayName("查询时保留最新试算，没有 CONFIRMED 时也展示待确认版本")
  void getCostRunDisplaysLatestTrialWhenNoConfirmed() {
    QuoteCostRunVersion trial = version(77L, "TRIAL-1", "TRIAL", "TOP-A");
    trial.setTotalCost(new BigDecimal("137.806"));
    trial.setPartItemCount(26);
    trial.setCostItemCount(24);
    trial.setTrialFinishedAt(LocalDateTime.of(2026, 6, 18, 9, 6, 37));
    when(versionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(trial));
    when(versionMapper.selectOne(any(Wrapper.class))).thenReturn(trial, (QuoteCostRunVersion) null);
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

    var response = service.getCostRun("OA-001", 101L, CURRENT_PERIOD);

    assertThat(response.getLatestTrial().getId()).isEqualTo(77L);
    assertThat(response.getLatestConfirmed()).isNull();
    assertThat(response.getCurrentDisplayVersion().getId()).isEqualTo(77L);
    assertThat(response.getVersions()).extracting("id").containsExactly(77L);
    assertThat(response.getPartItems()).isEmpty();
    assertThat(response.getCostItems()).isEmpty();
  }

  @Test
  @DisplayName("历史版本按 versionId 定向读取并返回完整冻结汇总")
  void getCostRunReadsHistoricalVersionSnapshot() {
    QuoteCostRunVersion selected = version(88L, "TRIAL-HISTORY", "VOIDED", "TOP-OLD");
    selected.setPricingMonth("2026-05");
    selected.setVersionNo("COST-HISTORY-V1");
    selected.setFinanceCuPrice(new BigDecimal("90.00000000"));
    selected.setOaCuPrice(new BigDecimal("102.03900000"));
    selected.setFinanceMaterialCost(new BigDecimal("261.12800000"));
    selected.setOaMaterialCost(new BigDecimal("285.20600000"));
    selected.setCuMaterialAdjustment(new BigDecimal("24.07800000"));
    selected.setTotalCost(new BigDecimal("1000.00000000"));
    selected.setFinalQuoteAmount(new BigDecimal("1024.07800000"));
    selected.setOaPricePrepareNo("PPR-OA-HISTORY");
    selected.setFinancePricePrepareNo("PPR-FIN-HISTORY");
    when(versionMapper.selectById(88L)).thenReturn(selected);
    when(versionMapper.selectOne(any(Wrapper.class)))
        .thenReturn((QuoteCostRunVersion) null, (QuoteCostRunVersion) null);
    when(versionMapper.selectList(any(Wrapper.class))).thenReturn(List.of(selected));
    when(partItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(costItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

    when(readinessService.check(anyString(), anyLong(), anyString(), anyString()))
        .thenThrow(new org.springframework.dao.DataAccessResourceFailureException("Current preparation sort memory unavailable"));
    var response = service.getCostRun("OA-001", 101L, null, 88L);

    assertThat(response.getPeriodMonth()).isEqualTo("2026-05");
    assertThat(response.getProductCode()).isEqualTo("TOP-OLD");
    assertThat(response.getCurrentDisplayVersion().getId()).isEqualTo(88L);
    assertThat(response.getCurrentDisplayVersion().getFinanceCuPricePerTon())
        .isEqualByComparingTo("90000.00000000");
    assertThat(response.getCurrentDisplayVersion().getOaCuPricePerTon())
        .isEqualByComparingTo("102039.00000000");
    assertThat(response.getCurrentDisplayVersion().getFinanceBaseTotalCost())
        .isEqualByComparingTo("1000.00000000");
    assertThat(response.getCurrentDisplayVersion().getFinalQuoteAmount())
        .isEqualByComparingTo("1024.07800000");
    assertThat(response.getCurrentDisplayVersion().getOaPricePrepareNo())
        .isEqualTo("PPR-OA-HISTORY");
    assertThat(response.getCurrentDisplayVersion().getFinancePricePrepareNo())
        .isEqualTo("PPR-FIN-HISTORY");
    verify(cuAdjustmentCalcService, never()).calculate(any());
    verify(readinessService, never()).check(anyString(), anyLong(), anyString(), anyString());
    assertThat(response.isCanStartTrial()).isFalse();
  }

  @Test
  @DisplayName("单产品查询显式拒绝跨业务单元访问")
  void getCostRunRejectsCrossBusinessUnit() {
    authenticate("HOUSEHOLD");

    assertThatThrownBy(() -> service.getCostRun("OA-001", 101L, CURRENT_PERIOD))
        .isInstanceOf(QuoteIngestException.class)
        .hasMessageContaining("无权访问");

    verify(versionMapper, never()).selectOne(any(Wrapper.class));
  }

  @Test
  @DisplayName("工作台将明确版本交给统一导出服务，不重复查询或计算")
  void exportReadsVersionRows() throws Exception {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    when(sheetExporter.exportVersion("OA-001", 101L, 88L, out)).thenReturn(17);
    assertThat(service.exportVersion("OA-001", 101L, 88L, out)).isEqualTo(17);
    verify(sheetExporter).exportVersion("OA-001", 101L, 88L, out);
    verify(cuAdjustmentCalcService, never()).calculate(any());
    verify(partItemMapper, never()).selectList(any(Wrapper.class));
    verify(costItemMapper, never()).selectList(any(Wrapper.class));
  }

  private static OaForm form() {
    OaForm form = new OaForm();
    form.setId(10L);
    form.setOaNo("OA-001");
    form.setCustomer("客户A");
    form.setBusinessUnitType("COMMERCIAL");
    form.setAccountingPeriodMonth(CURRENT_PERIOD);
    return form;
  }

  private static OaFormItem item(Long id, String materialNo) {
    OaFormItem item = new OaFormItem();
    item.setId(id);
    item.setOaFormId(10L);
    item.setMaterialNo(materialNo);
    item.setPackageMethod("BOX");
    item.setBusinessUnitType("COMMERCIAL");
    return item;
  }

  private static QuoteCostingWorkspace workspace() {
    QuoteCostingWorkspace workspace = new QuoteCostingWorkspace();
    workspace.setId(501L);
    workspace.setOaNo("OA-001");
    workspace.setOaFormItemId(101L);
    workspace.setProductCode("TOP-A");
    workspace.setPeriodMonth(CURRENT_PERIOD);
    workspace.setBusinessUnitType("COMMERCIAL");
    workspace.setWorkspaceStatus("PRICE_READY");
    workspace.setCurrentStep("COST_RUN");
    workspace.setCurrentPrepareNo("PPR-1");
    workspace.setInputFingerprint("INPUT-FINGERPRINT");
    workspace.setLockVersion(0);
    return workspace;
  }

  private static QuoteCostRunVersion version(
      Long id, String costRunNo, String status, String productCode) {
    QuoteCostRunVersion version = new QuoteCostRunVersion();
    version.setId(id);
    version.setCostRunNo(costRunNo);
    version.setOaNo("OA-001");
    version.setBusinessUnitType("COMMERCIAL");
    version.setOaFormItemId(101L);
    version.setProductCode(productCode);
    version.setPricingMonth(CURRENT_PERIOD);
    version.setResultPeriod(CURRENT_PERIOD);
    version.setOaPricePrepareNo("PPR-1");
    version.setStatus(status);
    return version;
  }

  private void authenticate(String businessUnitType) {
    UsernamePasswordAuthenticationToken authentication =
        new UsernamePasswordAuthenticationToken("fcq10.user", null, List.of());
    authentication.setDetails(Map.of(BusinessUnitContext.KEY_BUSINESS_UNIT_TYPE, businessUnitType));
    SecurityContextHolder.getContext().setAuthentication(authentication);
  }

  private static CostRunResultDto result(String totalCost) {
    CostRunResultDto result = new CostRunResultDto();
    result.setOaNo("OA-001");
    result.setProductCode("TOP-A");
    result.setPeriod(CURRENT_PERIOD);
    result.setTotalCost(new BigDecimal(totalCost));
    result.setCalcStatus("SUCCESS");
    return result;
  }

  private static CostRunPartItemDto part(String partCode) {
    CostRunPartItemDto item = new CostRunPartItemDto();
    item.setProductCode("TOP-A");
    item.setPartCode(partCode);
    item.setAmount(BigDecimal.TEN);
    return item;
  }

  private void stubCalculation(QuoteCostRunVersion version, String totalAmount) {
    BigDecimal totalCost = new BigDecimal(totalAmount);
    BigDecimal adjustment = new BigDecimal("2.000000");
    BigDecimal finalQuoteAmount = totalCost.add(adjustment);
    version.setOaPricePrepareNo("PPR-1");
    version.setFinancePricePrepareNo("PPR-FIN-1");
    version.setFinanceMaterialCost(new BigDecimal("100.000000"));
    version.setOaMaterialCost(new BigDecimal("102.000000"));
    version.setCuMaterialAdjustment(adjustment);
    version.setTotalCost(totalCost);
    version.setFinalQuoteAmount(finalQuoteAmount);
    version.setPartItemCount(1);
    version.setCostItemCount(1);
    CostRunContext context =
        CostRunContext.quote(
            "OA-001", 101L, "TOP-A", "BOX", "ACME", "COMMERCIAL", CURRENT_PERIOD, "QUOTE:101");
    context.setCostRunVersionId(version.getId());
    context.setCostRunNo(version.getCostRunNo());
    CostRunResultDto resultDto = new CostRunResultDto();
    resultDto.setTotalCost(totalCost);
    resultDto.setFinanceMaterialCost(new BigDecimal("100.000000"));
    resultDto.setOaMaterialCost(new BigDecimal("102.000000"));
    resultDto.setCuMaterialAdjustment(adjustment);
    resultDto.setFinalQuoteAmount(finalQuoteAmount);
    CostRunObjectResult costResult =
        CostRunObjectResult.of(
            context, null, resultDto, List.of(part("PART-1")), List.of(total(totalAmount)));
    when(cuAdjustmentCalcService.calculate(any(QuoteCuAdjustmentCalcRequest.class)))
        .thenReturn(
            new QuoteCuAdjustmentCalcResult(
                version,
                costResult,
                null,
                new BigDecimal("100.000000"),
                new BigDecimal("102.000000"),
                totalCost,
                adjustment,
                finalQuoteAmount));
  }

  private static CostRunCostItemDto total(String amount) {
    CostRunCostItemDto item = new CostRunCostItemDto();
    item.setCostCode("TOTAL");
    item.setCostName("不含税总成本");
    item.setAmount(new BigDecimal(amount));
    return item;
  }
  private static com.sanhua.marketingcost.service.jjb.JjbReadService mockSheetReader() {
    var reader = mock(com.sanhua.marketingcost.service.jjb.JjbReadService.class);
    when(reader.read(any(), any(), any())).thenReturn(new com.sanhua.marketingcost.service.jjb.JjbReadService.View(null, List.of(), List.of()));
    return reader;
  }
}
