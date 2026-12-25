package com.sanhua.marketingcost.service.impl;

import static org.mockito.ArgumentMatchers.anyString;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.dto.CostRunCostItemDto;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.CostRunPartItem;
import com.sanhua.marketingcost.entity.DepartmentFundRate;
import com.sanhua.marketingcost.entity.MaterialMaster;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.entity.QualityLossRate;
import com.sanhua.marketingcost.entity.ThreeExpenseDimensionMapping;
import com.sanhua.marketingcost.entity.ThreeExpenseRate;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.CostRunCostItemMapper;
import com.sanhua.marketingcost.mapper.CostRunPartItemMapper;
import com.sanhua.marketingcost.mapper.DepartmentFundRateMapper;
import com.sanhua.marketingcost.mapper.ManufactureRateMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.CmsCostEffectiveSourceEnsureService;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.OtherExpenseRateMapper;
import com.sanhua.marketingcost.mapper.QualityLossRateMapper;
import com.sanhua.marketingcost.mapper.ThreeExpenseRateMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Year;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 成本汇总口径校准测试 (Task #9)。
 *
 * <p>本测试聚焦在新接入的产品属性系数查询逻辑——金标产品 1079900000536 是标准品，
 * coefficient = 1.0；未维护属性的兜底料号必须回落到 1（与 V11 DEFAULT 对齐）。
 * 整链路（含 calculateItems 12 个 mapper）的金标断言由 GoldenSampleRegressionTest 兜底。
 */
class CostRunCostItemServiceImplTest {

  @Test
  @DisplayName("T9 CMS 公共生效辅料：正式核算只取公共生效来源并乘 1.05")
  void auxCmsEffectiveUsesEffectiveAmountAndDisplayOrder() {
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    AuxCostItemDto cmsSecond = newAuxCost("0202", "表面处理类", "0.600000", "9.9900", "DIRECT");
    cmsSecond.setMaterialCode("P-1");
    cmsSecond.setSource("CMS_EFFECTIVE");
    cmsSecond.setDisplayOrder(20);
    AuxCostItemDto cmsFirst = newAuxCost("0201", "辅助焊料类", "0.400000", "9.9900", "DIRECT");
    cmsFirst.setMaterialCode("P-1");
    cmsFirst.setSource("CMS_EFFECTIVE");
    cmsFirst.setDisplayOrder(10);
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-1")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of(cmsSecond, cmsFirst));

    CostRunCostItemServiceImpl svc = buildWithAuxMapper(auxMapper);
    List<CostRunCostItemDto> items = svc.buildAuxItems(Set.of("P-1"), "2026-09", "COMMERCIAL");

    assertThat(items).extracting(CostRunCostItemDto::getCostCode)
        .containsExactly("AUX_0201", "AUX_0202");
    assertThat(items.get(0).getBaseAmount()).isEqualByComparingTo("0.400000");
    assertThat(items.get(0).getRate()).isEqualByComparingTo("1.05");
    assertThat(items.get(0).getAmount()).isEqualByComparingTo("0.420000");
    assertThat(items.get(1).getBaseAmount()).isEqualByComparingTo("0.600000");
    assertThat(items.get(1).getRate()).isEqualByComparingTo("1.05");
    assertThat(items.get(1).getAmount()).isEqualByComparingTo("0.630000");
  }

  @Test
  @DisplayName("T9 包装辅料不进入成本计算辅料项")
  void packagingAuxSubjectExcludedFromCostItems() {
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    AuxCostItemDto packagingCms = newAuxCost("0215", "包装辅料", "0.020000", "9.9900", "DIRECT");
    packagingCms.setMaterialCode("P-1");
    packagingCms.setSource("CMS_EFFECTIVE");
    AuxCostItemDto normalCms = newAuxCost("0201", "辅助焊料类", "0.400000", "9.9900", "DIRECT");
    normalCms.setMaterialCode("P-1");
    normalCms.setSource("CMS_EFFECTIVE");
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-1")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of(packagingCms, normalCms));

    CostRunCostItemServiceImpl svc = buildWithAuxMapper(auxMapper);
    List<CostRunCostItemDto> items = svc.buildAuxItems(Set.of("P-1"), "2026-09", "COMMERCIAL");

    assertThat(items).extracting(CostRunCostItemDto::getCostName)
        .containsExactly("辅助焊料类")
        .doesNotContain("包装辅料");
    assertThat(items.get(0).getCostCode()).isEqualTo("AUX_0201");
  }

  @Test
  @DisplayName("T15 核算只读取当前料号 CMS 公共生效来源，不触发全量成本源生成")
  void calculationUsesCmsEffectiveSalarySources() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-1");
    form.setApplyDate(LocalDate.of(2026, 5, 1));
    form.setBusinessUnitType("COMMERCIAL");
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("P-1");
    item.setShippingFee(new BigDecimal("222.732000"));
    item.setValidDate(LocalDate.of(2026, 6, 1));
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any())).thenReturn(form);
    when(formItemMapper.selectList(any())).thenReturn(List.of(item));

    CmsCostSourceEffective direct = effective("SALARY_DIRECT", "P-1", "0301", "4.000000");
    CmsCostSourceEffective indirect = effective("SALARY_INDIRECT", "P-1", "0302", "0.220000");
    when(effectiveMapper.selectList(any())).thenReturn(List.of(direct, indirect));
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-1")), eq("COMMERCIAL"), anyString())).thenReturn(List.of());
    when(partMapper.selectList(any())).thenReturn(List.of());
    when(masterMapper.selectList(any())).thenReturn(List.of());
    when(rawMapper.selectList(any())).thenReturn(List.of());
    when(bomMapper.selectList(any())).thenReturn(List.of());
    CmsCostEffectiveSourceEnsureService ensureService = mock(CmsCostEffectiveSourceEnsureService.class);

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper,
            formItemMapper,
            effectiveMapper,
            ensureService,
            auxMapper,
            partMapper,
            masterMapper,
            rawMapper,
            bomMapper);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-1", "P-1", Set.of("P-1"), commercialContext("OA-1", "P-1"), null, true,
            ignored -> {});

    CostRunCostItemDto directItem = findItem(items, "DIRECT_LABOR");
    CostRunCostItemDto indirectItem = findItem(items, "INDIRECT_LABOR");
    assertThat(directItem.getAmount()).isEqualByComparingTo("4.000000");
    assertThat(directItem.getRemark()).isNull();
    assertThat(indirectItem.getAmount()).isEqualByComparingTo("0.220000");
    assertThat(indirectItem.getRemark()).isNull();
    assertThat(items)
        .extracting(CostRunCostItemDto::getCostCode)
        .doesNotContain("OTHER_EXP_FREIGHT");
    var finance = mock(com.sanhua.marketingcost.mapper.FinanceDirectWageMapper.class);
    var saved = new com.sanhua.marketingcost.mapper.FinanceDirectWageMapper.Wage(18L,
        "P-1", 2026, new BigDecimal("9.800000"), "按工艺估算", 1L);
    when(finance.find("P-1", 2026)).thenReturn(saved);
    org.springframework.test.util.ReflectionTestUtils.setField(svc, "financeWages", finance);
    var planZero = effective("SALARY_DIRECT", "P-1", "0301", "0.000000");
    planZero.setSourceTable("cms_plan_cost_raw");
    planZero.setSourceRowIds("71");
    planZero.setPeriod("2025-12");
    when(effectiveMapper.selectList(any())).thenReturn(List.of(planZero));
    var zeroItems = svc.listByMaterialCodes(
        "OA-1", "P-1", Set.of("P-1"), commercialContext("OA-1", "P-1"), null, true, ignored -> {});
    var zeroWage = findItem(zeroItems, "DIRECT_LABOR");
    assertThat(zeroWage.getAmount()).isEqualByComparingTo("0");
    assertThat(findItem(zeroItems, "INDIRECT_LABOR").getAmount()).isEqualByComparingTo("0");
    assertThat(zeroWage.getComposition().sources()).singleElement().satisfies(source -> {
      assertThat(source.table()).isEqualTo("cms_plan_cost_raw");
      assertThat(source.rowIds()).isEqualTo("71");
    });
    when(effectiveMapper.selectList(any())).thenReturn(List.of(indirect));
    var manual = svc.listByMaterialCodes("OA-1", "P-1", Set.of("P-1"),
        commercialContext("OA-1", "P-1"), null, true, ignored -> {});
    assertThat(findItem(manual, "DIRECT_LABOR").getAmount()).isEqualByComparingTo("9.800000");
    assertThat(findItem(manual, "INDIRECT_LABOR").getAmount()).isEqualByComparingTo("0.220000");
    assertThat(findItem(manual, "DIRECT_LABOR").getComposition().note()).contains("按工艺估算");
    verifyNoInteractions(ensureService);
  }

  @Test
  @DisplayName("T11 审核生效V2的包装、辅料、工资优先进入成本并可追溯")
  void effectiveTechnicalV2OverridesCmsAndStandardPackage() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("E2E-EDRAW-J40AH-20260830-T8-002");
    form.setApplyDate(LocalDate.of(2026, 8, 1));
    form.setAccountingPeriodMonth("2026-08");
    form.setBusinessUnitType("COMMERCIAL");
    OaFormItem formItem = new OaFormItem();
    formItem.setId(1053100052030L);
    formItem.setOaFormId(1L);
    formItem.setMaterialNo("205686641");
    formItem.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any())).thenReturn(form);
    when(formItemMapper.selectList(any())).thenReturn(List.of(formItem));
    when(partMapper.selectList(any())).thenReturn(List.of());
    when(masterMapper.selectList(any())).thenReturn(List.of());
    when(rawMapper.selectList(any())).thenReturn(List.of());
    when(bomMapper.selectList(any())).thenReturn(List.of());

    CostRunCostItemServiceImpl svc = buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        mock(CmsCostEffectiveSourceEnsureService.class),
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper);
    CostRunContext context = CostRunContext.quote(
        form.getOaNo(),
        formItem.getId(),
        formItem.getMaterialNo(),
        null,
        null,
        "COMMERCIAL",
        "2026-08",
        "ITEM:1053100052030:MONTH:2026-08");
    context.setPriceOrgCode("210");
    context.setMaterialOrganizationCode("COMMERCIAL");
    context.setEffectiveTechnicalData(effectiveTechnicalV2());

    List<CostRunCostItemDto> items = svc.listByMaterialCodes(
        form.getOaNo(), formItem.getMaterialNo(), Set.of(formItem.getMaterialNo()),
        context, null, false, ignored -> {});

    CostRunCostItemDto salary = findItem(items, "DIRECT_LABOR");
    CostRunCostItemDto auxiliary = findItem(items, "AUX_TECH_0201");
    CostRunCostItemDto packaging = findItem(items, "OTHER_EXP_PACKAGE");
    CostRunCostItemDto material = findItem(items, "MATERIAL");
    assertThat(salary.getAmount()).isEqualByComparingTo("18.900000");
    assertThat(salary.getSourceTable()).isEqualTo("lp_quote_tech_data_version");
    assertThat(salary.getSourceId()).isEqualTo(9002L);
    assertThat(auxiliary.getAmount()).isEqualByComparingTo("0.704000");
    assertThat(auxiliary.getSourceTable()).isEqualTo("lp_quote_tech_data_version");
    assertThat(auxiliary.getSourceId()).isEqualTo(9002L);
    assertThat(auxiliary.getRemark()).contains("302=0.35", "304=0.354");
    assertThat(packaging.getAmount()).isEqualByComparingTo("3.500000");
    assertThat(packaging.getSourceTable()).isEqualTo("lp_quote_tech_data_version");
    assertThat(packaging.getSourceId()).isEqualTo(9002L);
    assertThat(material.getAmount()).isEqualByComparingTo("4.204000");
    assertThat(items).filteredOn(row -> "BOM_BUCKET_PACKAGE".equals(row.getCostCode()))
        .singleElement().satisfies(row -> {
          assertThat(row.getAmount()).isEqualByComparingTo("3.500000");
          assertThat(row.getSourceId()).isEqualTo(9002L);
        });
    var manufactureMapper = (ManufactureRateMapper)
        org.springframework.test.util.ReflectionTestUtils.getField(svc, "manufactureRateMapper");
    var manufactureRate = new com.sanhua.marketingcost.entity.ManufactureRate();
    manufactureRate.setFeeRate(new BigDecimal("0.10"));
    when(manufactureMapper.selectOne(any())).thenReturn(manufactureRate);
    // This fixture isolates optional PROFILE fees; required department subjects are
    // explicitly configured at zero, rather than relying on missing rates becoming zero.
    form.setSourceBusinessDivision("商用部品事业部");
    var departmentMapper = (DepartmentFundRateMapper)
        org.springframework.test.util.ReflectionTestUtils.getField(svc, "departmentFundRateMapper");
    when(departmentMapper.selectOne(any())).thenReturn(departmentRate("0", "1"));
    var original = context.getEffectiveTechnicalData();
    var manualAuxiliary = List.of(new EffectiveTechnicalDataInput.AuxiliaryLine(
        9010L, 1, null, null, "辅料合计（直接填写）", null, null, null, null, new BigDecimal("0.317")));
    context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
        original.productId(), original.versionId(), original.versionNo(), original.accountingMonth(),
        original.sourceType(), original.contentFingerprint(), original.retrievedAt(),
        original.packageRequired(), original.auxiliaryRequired(), original.salaryRequired(),
        original.packageTotalAmount(), new BigDecimal("0.317"), original.salaryTotalAmount(),
        original.packageItems(), manualAuxiliary, original.salaryItems(), original.productFees(), original.netLossRate()));
    var withManualAuxiliary = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    assertThat(withManualAuxiliary).filteredOn(row -> row.getCostCode().startsWith("AUX_"))
        .singleElement().satisfies(row -> {
          assertThat(row.getAmount()).isEqualByComparingTo("0.317");
          assertThat(row.getCostName()).isEqualTo("辅料合计（直接填写）");
          assertThat(row.getSourceId()).isEqualTo(9010L);
        });
    assertThat(findItem(withManualAuxiliary, "MATERIAL").getAmount()).isEqualByComparingTo("3.817");
    var manual = context.getEffectiveTechnicalData();
    var sheet = new com.sanhua.marketingcost.dto.FurnaceCostSheet("2026", 1, "228", "274", 28, "1380", 7, "0.05",
        List.of(new com.sanhua.marketingcost.dto.FurnaceCostSheet.Line(
            new com.sanhua.marketingcost.dto.FurnaceCostSheet.Part("接管", "001", "炉焊", "1"),
            "25200", "0.0090", "0.0109", "0.0199", "0.0209")), "0.0209");
    context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
        manual.productId(), manual.versionId(), manual.versionNo(), manual.accountingMonth(),
        manual.sourceType(), manual.contentFingerprint(), manual.retrievedAt(),
        manual.packageRequired(), manual.auxiliaryRequired(), manual.salaryRequired(),
        manual.packageTotalAmount(), manual.auxiliaryTotalAmount(), manual.salaryTotalAmount(),
        manual.packageItems(), manual.auxiliaryItems(), manual.salaryItems(), manual.productFees(), manual.netLossRate(),
        manual.productProperty(), manual.moduleSources(), manual.materialItems(), manual.priceSources(), null, null, sheet));
    var combined = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(), Set.of(formItem.getMaterialNo()),
        context, null, false, ignored -> {});
    assertThat(combined).filteredOn(row -> row.getCostCode().startsWith("AUX_"))
        .extracting(CostRunCostItemDto::getCostName).containsExactly("辅料合计（直接填写）", "炉焊退火费用-汇总");
    assertThat(findItem(combined, "AUX_TECH_LINE_1").getAmount()).isEqualByComparingTo("0.317");
    var furnace = findItem(combined, "AUX_FURNACE_ANNEAL");
    assertThat(furnace.getAmount()).isEqualByComparingTo("0.0209");
    assertThat(furnace.getComposition().rows().getFirst()).containsEntry("seconds", "1");
    assertThat(findItem(combined, "MATERIAL").getAmount()).isEqualByComparingTo("3.8379");
    // 用同额普通辅料作对照，所有下游基数及结果都要一样。
    context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
        manual.productId(), manual.versionId(), manual.versionNo(), manual.accountingMonth(),
        manual.sourceType(), manual.contentFingerprint(), manual.retrievedAt(),
        manual.packageRequired(), manual.auxiliaryRequired(), manual.salaryRequired(),
        manual.packageTotalAmount(), new BigDecimal("0.3379"), manual.salaryTotalAmount(),
        manual.packageItems(), List.of(new EffectiveTechnicalDataInput.AuxiliaryLine(9010L, 1, null, null,
            "辅料合计（直接填写）", null, null, null, null, new BigDecimal("0.3379"))), manual.salaryItems(),
        manual.productFees(), manual.netLossRate()));
    var control = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(), Set.of(formItem.getMaterialNo()),
        context, null, false, ignored -> {});
    for (String code : List.of("MATERIAL", "LOSS", "MANUFACTURE", "MANUFACTURE_COST", "MGMT_EXP", "SALES_EXP", "FIN_EXP", "TOTAL")) {
      var expected = findItem(control, code);
      assertThat(findItem(combined, code).getBaseAmount()).as(code).isEqualTo(expected.getBaseAmount());
      assertThat(findItem(combined, code).getAmount()).as(code).isEqualTo(expected.getAmount());
    }
    context.setEffectiveTechnicalData(original);
    var withoutFees = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
        original.productId(), original.versionId(), original.versionNo(), original.accountingMonth(),
        original.sourceType(), original.contentFingerprint(), original.retrievedAt(),
        original.packageRequired(), original.auxiliaryRequired(), original.salaryRequired(),
        original.packageTotalAmount(), original.auxiliaryTotalAmount(), original.salaryTotalAmount(),
        original.packageItems(), original.auxiliaryItems(), original.salaryItems(),
        new EffectiveTechnicalDataInput.ProductFees(true, new BigDecimal("0.10"),
            new BigDecimal("0.30"), new BigDecimal("0.05"), "CNY", new BigDecimal("1.234567"), 2), original.netLossRate()));
    var withFees = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    assertThat(findItem(withFees, "OTHER_EXP_TECH_TOOLING").getAmount()).isEqualByComparingTo("0.10");
    assertThat(findItem(withFees, "OTHER_EXP_TECH_MOULD").getAmount()).isEqualByComparingTo("0.30");
    assertThat(findItem(withFees, "OTHER_EXP_TECH_CERTIFICATION").getAmount()).isEqualByComparingTo("0.05");
    assertThat(findItem(withFees, "OTHER_EXP_TECH_TOOLING").getSourceId()).isEqualTo(9002L);
    assertThat(findItem(withFees, "MATERIAL").getAmount()).isEqualByComparingTo(material.getAmount());
    assertThat(findItem(withFees, "LOSS").getBaseAmount()).isEqualByComparingTo(findItem(items, "LOSS").getBaseAmount());
    assertThat(findItem(withFees, "TOTAL").getAmount().subtract(findItem(withoutFees, "TOTAL").getAmount()))
        .isEqualByComparingTo("1.684567");
    var withFeesInput = context.getEffectiveTechnicalData();
    for (String materialValue : List.of("水氟SUS304", "水氟316L", "氟氟SUS304", "氟氟316L", "水水SUS304", "水水316L")) {
      context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
          withFeesInput.productId(), withFeesInput.versionId(), withFeesInput.versionNo(), withFeesInput.accountingMonth(),
          withFeesInput.sourceType(), withFeesInput.contentFingerprint(), withFeesInput.retrievedAt(),
          withFeesInput.packageRequired(), withFeesInput.auxiliaryRequired(), withFeesInput.salaryRequired(),
          withFeesInput.packageTotalAmount(), withFeesInput.auxiliaryTotalAmount(), withFeesInput.salaryTotalAmount(),
          withFeesInput.packageItems(), withFeesInput.auxiliaryItems(), withFeesInput.salaryItems(),
          withFeesInput.productFees(), withFeesInput.netLossRate(), withFeesInput.productProperty(),
          withFeesInput.moduleSources(), withFeesInput.materialItems(), withFeesInput.priceSources(),
          new EffectiveTechnicalDataInput.PlateMaterialEvidence("MANUAL_REQUIRED", materialValue,
              "a".repeat(64), "COMMERCIAL", "PMM-COST", "PLATE", null, null, List.of(1L))));
      var materialItems = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
          Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
      assertThat(materialItems).as(materialValue).extracting(CostRunCostItemDto::getCostCode,
          CostRunCostItemDto::getAmount, CostRunCostItemDto::getBaseAmount)
          .containsExactlyElementsOf(withFees.stream().map(row -> org.assertj.core.groups.Tuple.tuple(
              row.getCostCode(), row.getAmount(), row.getBaseAmount())).toList());
    }
    context.setEffectiveTechnicalData(withFeesInput);
    var lookup = (CostRunCacheLookupService)
        org.springframework.test.util.ReflectionTestUtils.getField(svc, "cacheLookup");
    var publicMouldFee = new com.sanhua.marketingcost.entity.OtherExpenseRate();
    publicMouldFee.setId(888L);
    publicMouldFee.setExpenseType("模具费");
    publicMouldFee.setExpenseAmount(new BigDecimal("0.70"));
    when(lookup.findOtherExpenseRates(formItem.getMaterialNo())).thenReturn(List.of(publicMouldFee));
    var withPublicFee = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    assertThat(withPublicFee).filteredOn(row -> "模具费".equals(row.getCostName()))
        .singleElement().satisfies(row -> assertThat(row.getAmount()).isEqualByComparingTo("0.30"));
    assertThat(findItem(withPublicFee, "TOTAL").getAmount().subtract(findItem(withoutFees, "TOTAL").getAmount()))
        .isEqualByComparingTo("1.684567");
    publicMouldFee.setExpenseAmount(null);
    var ignoredPublicFee = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    assertThat(findItem(ignoredPublicFee, "TOTAL").getAmount()).isEqualByComparingTo(findItem(withFees, "TOTAL").getAmount());
    assertThat(findItem(withFees, "OTHER_EXP_TECH_DEPRECIATION").getAmount()).isEqualByComparingTo("1.234567");
    assertThat(withoutFees).noneMatch(row -> row.getCostCode().startsWith("OTHER_EXP_TECH_"));
    verifyNoInteractions(auxMapper);

    var indirect = effective("SALARY_INDIRECT", formItem.getMaterialNo(), "0302", "2");
    when(effectiveMapper.selectList(any())).thenReturn(List.of(indirect));
    var mixed = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    assertThat(findItem(mixed,"DIRECT_LABOR").getAmount()).isEqualByComparingTo("18.90");
    assertThat(findItem(mixed,"INDIRECT_LABOR").getAmount()).isEqualByComparingTo("2");
    assertThat(findItem(mixed,"INDIRECT_LABOR").getSourceTable()).isNull();
    assertThat(findItem(mixed,"INDIRECT_LABOR").getComposition()).isNotNull();

    var direct = effective("SALARY_DIRECT", formItem.getMaterialNo(), "0301", "0");
    when(effectiveMapper.selectList(any())).thenReturn(List.of(direct, indirect));
    var current = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(),
        Set.of(formItem.getMaterialNo()), context, null, false, ignored -> {});
    assertThat(findItem(current,"DIRECT_LABOR").getAmount()).isZero();
    assertThat(findItem(current,"INDIRECT_LABOR").getAmount()).isEqualByComparingTo("2");
    // 即使旧输入带有炉焊快照，采用公共辅料时也不能再追加一次。
    context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
        manual.productId(), manual.versionId(), manual.versionNo(), manual.accountingMonth(),
        manual.sourceType(), manual.contentFingerprint(), manual.retrievedAt(),
        manual.packageRequired(), false, manual.salaryRequired(),
        manual.packageTotalAmount(), BigDecimal.ZERO, manual.salaryTotalAmount(),
        manual.packageItems(), List.of(), manual.salaryItems(), manual.productFees(), manual.netLossRate(),
        manual.productProperty(), List.of(new EffectiveTechnicalDataInput.ModuleSource("FURNACE", 111L, 222L, 222L, "f", false)),
        manual.materialItems(), manual.priceSources(), null, null, sheet));
    var publicAuxiliary = svc.listByMaterialCodes(form.getOaNo(), formItem.getMaterialNo(), Set.of(formItem.getMaterialNo()),
        context, null, false, ignored -> {});
    assertThat(publicAuxiliary).noneMatch(row -> "AUX_FURNACE_ANNEAL".equals(row.getCostCode()));
  }

  @Test
  @DisplayName("部门经费：CMS 生效工资金额可作为计算基数，且水电计入材料费")
  void departmentFeesUseCmsEffectiveSalaryTotals() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    DepartmentFundRateMapper departmentMapper = mock(DepartmentFundRateMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-DEPT");
    form.setApplyDate(LocalDate.of(2026, 5, 1));
    form.setBusinessUnitType("COMMERCIAL");
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("1001900001090");
    item.setValidDate(LocalDate.of(2026, 6, 1));
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any())).thenReturn(form);
    when(formItemMapper.selectList(any())).thenReturn(List.of(item));

    CmsCostSourceEffective direct =
        effective("SALARY_DIRECT", "1001900001090", "0301", "12.491320");
    CmsCostSourceEffective indirect =
        effective("SALARY_INDIRECT", "1001900001090", "0302", "0.322200");
    when(effectiveMapper.selectList(any())).thenReturn(List.of(direct, indirect));

    MaterialMasterRaw raw = new MaterialMasterRaw();
    raw.setMaterialCode("1001900001090");
    raw.setProductionDivision("商用部品事业部");
    when(rawMapper.selectByLatestBatchAndCodes(any(), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(raw));
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("1001900001090")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());
    when(partMapper.selectList(any())).thenReturn(List.of());
    when(masterMapper.selectList(any())).thenReturn(List.of());
    when(bomMapper.selectList(any())).thenReturn(List.of());
    when(departmentMapper.selectOne(any()))
        .thenReturn(
            departmentRate("0.005100", "1.100000"),
            departmentRate("0.028300", "1.100000"),
            departmentRate("0.053000", "1.100000"),
            departmentRate("0.000000", "1.000000"),
            null);

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper,
            formItemMapper,
            effectiveMapper,
            mock(CmsCostEffectiveSourceEnsureService.class),
            auxMapper,
            partMapper,
            masterMapper,
            rawMapper,
            bomMapper,
            mock(QualityLossRateMapper.class),
            mock(CostRunCacheLookupService.class),
            mock(ThreeExpenseRateMapper.class),
            departmentMapper);

    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-DEPT",
            "1001900001090",
            Set.of("1001900001090"),
            commercialContext("OA-DEPT", "1001900001090"),
            null,
            true,
            ignored -> {});

    verify(auxMapper).selectEffectiveAuxCostItems(2026, Set.of("1001900001090"), "COMMERCIAL", "2026-06");
    CostRunCostItemDto overhaul = findItem(items, "OVERHAUL");
    CostRunCostItemDto tooling = findItem(items, "TOOLING_REPAIR");
    CostRunCostItemDto water = findItem(items, "WATER_POWER");
    CostRunCostItemDto material = findItem(items, "MATERIAL");
    assertThat(overhaul.getBaseAmount()).isEqualByComparingTo("30.156554");
    assertThat(overhaul.getRate()).isEqualByComparingTo("0.005610");
    assertThat(overhaul.getAmount()).isEqualByComparingTo("0.169178");
    assertThat(tooling.getRate()).isEqualByComparingTo("0.031130");
    assertThat(tooling.getAmount()).isEqualByComparingTo("0.938774");
    assertThat(water.getRate()).isEqualByComparingTo("0.058300");
    assertThat(water.getAmount()).isEqualByComparingTo("1.758127");
    assertThat(water.getComposition().rows().getFirst())
        .containsEntry("directLabor", "12.491320").containsEntry("indirectLabor", "0.322200")
        .containsEntry("baseAmount", "30.156554");
    assertThat(new BigDecimal(water.getComposition().rows().getFirst().get("rate"))).isEqualByComparingTo("0.058300");
    assertThat(water.getComposition().formula()).contains("工时工资率", "本次有效费率");
    assertThat(water.getRemark()).isNull();
    assertThat(material.getAmount()).isEqualByComparingTo("2.866079");
  }

  @Test
  @DisplayName("成本核算年度：按核算当天年份，不按 OA 申请日期年份")
  void calculationCostYearUsesCurrentYearInsteadOfApplyDateYear() {
    int currentYear = java.time.Year.now().getValue();
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    CmsCostEffectiveSourceEnsureService ensureService = mock(CmsCostEffectiveSourceEnsureService.class);

    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-OLD-APPLY");
    form.setApplyDate(LocalDate.of(currentYear - 1, 12, 31));
    form.setBusinessUnitType("COMMERCIAL");
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("P-CURRENT-YEAR");
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any(Wrapper.class))).thenReturn(form);
    when(formItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));
    when(effectiveMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(auxMapper.selectEffectiveAuxCostItems(eq(currentYear), eq(Set.of("P-CURRENT-YEAR")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of());
    when(bomMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper,
            formItemMapper,
            effectiveMapper,
            ensureService,
            auxMapper,
            partMapper,
            masterMapper,
            rawMapper,
            bomMapper);

    svc.listByMaterialCodes(
        "OA-OLD-APPLY",
        "P-CURRENT-YEAR",
        Set.of("P-CURRENT-YEAR"),
        commercialContext("OA-OLD-APPLY", "P-CURRENT-YEAR"),
        null,
        true,
        ignored -> {});

    verifyNoInteractions(ensureService);
    verify(auxMapper).selectEffectiveAuxCostItems(eq(currentYear), eq(Set.of("P-CURRENT-YEAR")), eq("COMMERCIAL"), anyString());
  }

  @Test
  @DisplayName("T15 工资正式核算：只取当前料号公共生效来源，不跨料号兜底")
  void calculationDoesNotFallbackToAnotherEffectiveMaterial() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-REF");
    form.setApplyDate(LocalDate.of(2026, 5, 1));
    form.setBusinessUnitType("COMMERCIAL");
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("P-NEW");
    item.setValidDate(LocalDate.of(2026, 6, 1));
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any())).thenReturn(form);
    when(formItemMapper.selectList(any())).thenReturn(List.of(item));

    CmsCostSourceEffective direct = effective("SALARY_DIRECT", "P-REF", "0301", "4.000000");
    CmsCostSourceEffective indirect = effective("SALARY_INDIRECT", "P-REF", "0302", "0.220000");
    when(effectiveMapper.selectList(any())).thenReturn(List.of(direct, indirect));
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-NEW")), eq("COMMERCIAL"), anyString())).thenReturn(List.of());
    when(partMapper.selectList(any())).thenReturn(List.of());
    when(masterMapper.selectList(any())).thenReturn(List.of());
    when(rawMapper.selectList(any())).thenReturn(List.of());
    when(bomMapper.selectList(any())).thenReturn(List.of());

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper,
            formItemMapper,
            effectiveMapper,
            auxMapper,
            partMapper,
            masterMapper,
            rawMapper,
            bomMapper);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-REF", "P-NEW", Set.of("P-NEW"), commercialContext("OA-REF", "P-NEW"), null, true,
            ignored -> {});

    CostRunCostItemDto directItem = findItem(items, "DIRECT_LABOR");
    CostRunCostItemDto indirectItem = findItem(items, "INDIRECT_LABOR");
    assertThat(directItem.getAmount()).isEqualByComparingTo("0.000000");
    assertThat(indirectItem.getAmount()).isEqualByComparingTo("0.000000");
    assertThat(directItem.getRemark()).contains("CMS 公共生效直接人工工资");
    assertThat(indirectItem.getRemark()).contains("CMS 公共生效辅助员工工资");
  }

  @Test
  @DisplayName("报价净损失率：裸品报价料号直接按裸品料号命中")
  void calculationLossRateUsesBareQuoteMaterialCode() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    QualityLossRateMapper qualityMapper = mock(QualityLossRateMapper.class);
    stubBasicCalculationInputs(
        formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper, masterMapper,
        rawMapper, bomMapper, "P-LOSS");
    when(effectiveMapper.selectList(any(Wrapper.class))).thenReturn(List.of(
        effective("SALARY_DIRECT", "P-LOSS", "0301", "4.0"),
        effective("SALARY_INDIRECT", "P-LOSS", "0302", "0.2")));
    MaterialMasterRaw bare = new MaterialMasterRaw();
    bare.setMaterialCode("P-LOSS");
    bare.setMainCategoryCode("11");
    when(rawMapper.selectByLatestBatchAndCodes(any(), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(bare));
    QualityLossRate rate = new QualityLossRate();
    rate.setId(10L);
    rate.setBareProductCode("P-LOSS");
    rate.setLossRate(new BigDecimal("0.010000"));
    when(qualityMapper.selectOne(any(Wrapper.class))).thenReturn(rate);

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper,
            masterMapper, rawMapper, bomMapper, qualityMapper);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-LOSS",
            "P-LOSS",
            Set.of("P-LOSS"),
            commercialContext("OA-LOSS", "P-LOSS"),
            null,
            true,
            ignored -> {});

    CostRunCostItemDto lossItem = findItem(items, "LOSS");
    assertThat(lossItem.getRate()).isEqualByComparingTo("0.010000");
    assertThat(lossItem.getRemark()).isNull();
    assertThat(findItem(items, "DIRECT_LABOR").getAmount()).isEqualByComparingTo("4.0");
    assertThat(findItem(items, "INDIRECT_LABOR").getAmount()).isEqualByComparingTo("0.2");
    assertThat(lossItem.getAmount()).isEqualByComparingTo(
        findItem(items, "MATERIAL").getAmount().add(new BigDecimal("4.2")).multiply(new BigDecimal("0.01")));
    var context = commercialContext("OA-LOSS", "P-LOSS");
    context.setEffectiveTechnicalData(new EffectiveTechnicalDataInput(
        9001L, 9002L, 2, "2026-06", EffectiveTechnicalDataInput.SOURCE_EFFECTIVE_VERSION,
        "f".repeat(64), LocalDateTime.now(), false, false, false,
        BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, List.of(), List.of(), List.of(), null,
        new BigDecimal("0.00475")));
    var preferred = svc.listByMaterialCodes("OA-LOSS", "P-LOSS", Set.of("P-LOSS"), context, null, true, ignored -> {});
    assertThat(findItem(preferred, "LOSS").getRate()).isEqualByComparingTo("0.01");
    when(qualityMapper.selectOne(any(Wrapper.class))).thenReturn(null);
    var fallback = svc.listByMaterialCodes("OA-LOSS", "P-LOSS", Set.of("P-LOSS"), context, null, true, ignored -> {});
    assertThat(findItem(fallback, "LOSS").getRate()).isEqualByComparingTo("0.00475");
    assertThat(findItem(fallback, "LOSS").getRemark()).contains("9002");
    assertThat(findItem(fallback, "LOSS").getAmount()).isEqualByComparingTo(
        findItem(fallback, "MATERIAL").getAmount().add(new BigDecimal("4.2"))
            .multiply(new BigDecimal("0.00475")).setScale(6, java.math.RoundingMode.HALF_UP));
    when(qualityMapper.selectOne(any(Wrapper.class))).thenReturn(rate);
    rate.setLossRate(BigDecimal.ZERO);
    var zero = svc.listByMaterialCodes("OA-LOSS", "P-LOSS", Set.of("P-LOSS"), context, null, true, ignored -> {});
    assertThat(findItem(zero, "LOSS").getRate()).isZero();
    assertThat(findItem(zero, "LOSS").getAmount()).isZero();
    assertThat(findItem(zero, "LOSS").getRemark()).isNull();
    rate.setLossRate(new BigDecimal("-0.01"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.listByMaterialCodes("OA-LOSS", "P-LOSS", Set.of("P-LOSS"),
        context, null, true, ignored -> {})).hasMessageContaining("必须大于等于 0%");
    when(qualityMapper.selectOne(any(Wrapper.class))).thenThrow(new IllegalStateException("公共费率查询异常"));
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> svc.listByMaterialCodes("OA-LOSS", "P-LOSS", Set.of("P-LOSS"),
        context, null, true, ignored -> {})).hasMessageContaining("公共费率查询异常");
  }

  @Test
  @DisplayName("报价净损失率：非裸品报价料号按 raw 主档 bare_code 命中")
  void calculationLossRateUsesRawBareProductCode() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    QualityLossRateMapper qualityMapper = mock(QualityLossRateMapper.class);
    stubBasicCalculationInputs(
        formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper, masterMapper,
        rawMapper, bomMapper, "P-FINISHED");
    MaterialMasterRaw raw = new MaterialMasterRaw();
    raw.setMaterialCode("P-FINISHED");
    raw.setMainCategoryCode("12");
    raw.setBareCode("P-BARE");
    when(rawMapper.selectByLatestBatchAndCodes(any(), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(raw));
    QualityLossRate bareRate = new QualityLossRate();
    bareRate.setId(11L);
    bareRate.setBareProductCode("P-BARE");
    bareRate.setLossRate(new BigDecimal("0.020000"));
    when(qualityMapper.selectOne(any(Wrapper.class))).thenReturn(bareRate);

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper,
            masterMapper, rawMapper, bomMapper, qualityMapper);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-LOSS",
            "P-FINISHED",
            Set.of("P-FINISHED"),
            commercialContext("OA-LOSS", "P-FINISHED"),
            null,
            true,
            ignored -> {});

    CostRunCostItemDto lossItem = findItem(items, "LOSS");
    assertThat(lossItem.getRate()).isEqualByComparingTo("0.020000");
    assertThat(lossItem.getRemark()).isNull();
  }

  @Test
  @DisplayName("Q10 三项费用：按报价单核算维度和维度映射命中费率")
  void threeExpenseRateUsesQuoteAccountingContext() {
    verifyThreeExpenseRates(false, new BigDecimal("0.120000"));
    verifyThreeExpenseRates(false, null);
  }

  @Test
  void oemQuoteUsesOnlyMatchedOemColumnIncludingZeroAndZeroesOtherRates() {
    verifyThreeExpenseRates(true, new BigDecimal("0.120000"));
    verifyThreeExpenseRates(true, BigDecimal.ZERO);
    assertThatThrownBy(() -> verifyThreeExpenseRates(true, null))
        .isInstanceOf(QuoteItemOem.MissingRate.class)
        .hasMessageContaining("三项费用率表补齐").hasMessageNotContaining("OEM产品配置表");
  }

  private void verifyThreeExpenseRates(boolean oem, BigDecimal oemRate) {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    ThreeExpenseRateMapper threeExpenseRateMapper = mock(ThreeExpenseRateMapper.class);

    OaForm form = quoteFormWithAccountingContext();
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("P-Q10");
    item.setValidDate(LocalDate.of(2026, 6, 1));
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any(Wrapper.class))).thenReturn(form);
    when(formItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));
    when(effectiveMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-Q10")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of());
    when(bomMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    form.setProcessCode("FI-SC-006");
    form.setOverseasSalesMode("否");
    ThreeExpenseRate rate = new ThreeExpenseRate();
    rate.setPeriodYear(2026);
    rate.setProductCategory("商用直销产品");
    rate.setProductLine("国内产线");
    rate.setApplicantDepartment("欧洲业务管理部-直销");
    rate.setApplicantOffice("");
    rate.setManagementExpenseRate(new BigDecimal("0.080000"));
    rate.setFinanceExpenseRate(new BigDecimal("0.020000"));
    rate.setSalesExpenseRate(new BigDecimal("0.200000"));
    rate.setId(73L);
    rate.setOemExpenseRate(oemRate);
    when(threeExpenseRateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(rate));

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper,
            masterMapper, rawMapper, bomMapper, mock(QualityLossRateMapper.class), lookup,
            threeExpenseRateMapper);
    var selections = mock(QuoteItemOemStore.class);
    when(selections.forItem(1L)).thenReturn(new QuoteItemOem(oem, false));
    org.springframework.test.util.ReflectionTestUtils.setField(svc, "quoteItemOem", selections);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-Q10",
            "P-Q10",
            Set.of("P-Q10"),
            commercialContext("OA-Q10", "P-Q10"),
            null,
            true,
            ignored -> {});

    assertThat(findItem(items, "MGMT_EXP").getRate()).isEqualByComparingTo(oem ? "0" : "0.080000");
    var sales = findItem(items, "SALES_EXP");
    assertThat(sales.getRate()).isEqualByComparingTo(oem ? oemRate : new BigDecimal("0.200000"));
    assertThat(sales.getSourceTable()).isEqualTo(oem ? "lp_three_expense_rate" : null);
    assertThat(sales.getSourceId()).isEqualTo(oem ? 73L : null);
    assertThat(sales.getRemark()).isEqualTo(oem ? "（OEM）" : null);
    assertThat(findItem(items, "FIN_EXP").getRate()).isEqualByComparingTo(oem ? "0" : "0.020000");
    if (oem) assertThat(findItem(items, "MANUFACTURE").getRate()).isEqualByComparingTo("0");
    assertThat(findItem(items, "MGMT_EXP").getRemark()).isNull();
    assertThat(findItem(items, "FIN_EXP").getRemark()).isNull();
    verify(threeExpenseRateMapper).selectList(any(Wrapper.class));
  }

  @Test
  @DisplayName("真实 FI-SC-006：海外仓终端客户命中商用国内产线海外部门费率")
  void realFiSc006OverseasWarehouseMatchesCommercialDomesticOverseasRate() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    ThreeExpenseRateMapper threeExpenseRateMapper = mock(ThreeExpenseRateMapper.class);

    OaForm form = quoteFormWithAccountingContext();
    form.setOaNo("FI-SC-006-20260327-037");
    form.setProcessCode("FI-SC-006");
    form.setSourceBusinessDivision("商用压缩事业部");
    form.setOverseasSalesMode("是");
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("1079900000536");
    item.setValidDate(LocalDate.of(2026, 6, 1));
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any(Wrapper.class))).thenReturn(form);
    when(formItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));
    when(effectiveMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("1079900000536")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of());
    when(bomMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    ThreeExpenseRate rate = new ThreeExpenseRate();
    rate.setPeriodYear(2026);
    rate.setBusinessUnitType("COMMERCIAL");
    rate.setProductCategory("商用直销产品");
    rate.setProductLine("国内产线");
    rate.setApplicantDepartment("欧洲业务管理部-海外");
    rate.setApplicantOffice("/");
    rate.setManagementExpenseRate(new BigDecimal("0.100000"));
    rate.setFinanceExpenseRate(new BigDecimal("0.020000"));
    rate.setSalesExpenseRate(new BigDecimal("0.250000"));
    rate.setThreeExpenseTotalRate(new BigDecimal("0.370000"));
    when(threeExpenseRateMapper.selectList(any(Wrapper.class))).thenReturn(List.of(rate));

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper,
            masterMapper, rawMapper, bomMapper, mock(QualityLossRateMapper.class), lookup,
            threeExpenseRateMapper);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "FI-SC-006-20260327-037",
            "1079900000536",
            Set.of("1079900000536"),
            commercialContext("FI-SC-006-20260327-037", "1079900000536"),
            null,
            true,
            ignored -> {});

    assertThat(findItem(items, "MGMT_EXP").getRate()).isEqualByComparingTo("0.100000");
    assertThat(findItem(items, "SALES_EXP").getRate()).isEqualByComparingTo("0.250000");
    assertThat(findItem(items, "FIN_EXP").getRate()).isEqualByComparingTo("0.020000");
    assertThat(findItem(items, "MGMT_EXP").getRemark()).isNull();
    verify(threeExpenseRateMapper).selectList(any(Wrapper.class));
  }

  @Test
  @DisplayName("Q10 三项费用：报价单核算维度缺失时返回明确 remark")
  void threeExpenseRateMissingDimensionReturnsRemark() {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    CmsCostSourceEffectiveMapper effectiveMapper = mock(CmsCostSourceEffectiveMapper.class);
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);

    OaForm form = quoteFormWithAccountingContext();
    form.setApplicantOffice(null);
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo("P-Q10");
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any(Wrapper.class))).thenReturn(form);
    when(formItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));
    when(effectiveMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-Q10")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of());
    when(bomMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

    CostRunCostItemServiceImpl svc =
        buildForCalculation(
            formMapper, formItemMapper, effectiveMapper, auxMapper, partMapper,
            masterMapper, rawMapper, bomMapper, mock(QualityLossRateMapper.class), lookup);
    List<CostRunCostItemDto> items =
        svc.listByMaterialCodes(
            "OA-Q10",
            "P-Q10",
            Set.of("P-Q10"),
            commercialContext("OA-Q10", "P-Q10"),
            null,
            true,
            ignored -> {});

    assertThat(findItem(items, "MGMT_EXP").getRate()).isNull();
    assertThat(findItem(items, "MGMT_EXP").getRemark())
        .contains("三项费用未命中")
        .contains("periodYear")
        .contains("sourceOffice");
  }

  @Test
  @DisplayName("TER-06 三项费用上下文：FI-SC-020/FI-SC-006 按事业部推导国内产线和商用后缀")
  void threeExpenseMatchContextCommercialDirectAndOverseas() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));

    CostRunCostItemServiceImpl.ThreeExpenseMatchContext sc020 =
        svc.buildThreeExpenseMatchContext(threeExpenseForm("FI-SC-020", "商用四通阀事业部", "是"));
    assertThat(sc020.periodYear).isEqualTo(Year.now().getValue());
    assertThat(sc020.productCategory).isEqualTo("商用直销产品");
    assertThat(sc020.productLine).isEqualTo("国内产线");
    assertThat(sc020.commercialOverseasFlag).isEqualTo("是");
    assertThat(sc020.matchedDepartment).isEqualTo("欧美业务管理部-海外");

    CostRunCostItemServiceImpl.ThreeExpenseMatchContext sc006 =
        svc.buildThreeExpenseMatchContext(threeExpenseForm("FI-SC-006", "商用四通阀事业部", "否"));
    assertThat(sc006.productCategory).isEqualTo("商用直销产品");
    assertThat(sc006.productLine).isEqualTo("国内产线");
    assertThat(sc006.commercialOverseasFlag).isEqualTo("否");
    assertThat(sc006.matchedDepartment).isEqualTo("欧美业务管理部-直销");
  }

  @Test
  @DisplayName("TER-06 三项费用上下文：FI-SC-005 产品事业部越南推导为越南事业部")
  void threeExpenseMatchContextCommercialVietnamProductDivision() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));

    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(threeExpenseForm("FI-SC-005", "越南产品事业部", "否"));

    assertThat(context.productCategory).isEqualTo("商用直销产品");
    assertThat(context.productLine).isEqualTo("越南事业部");
  }

  @Test
  @DisplayName("TER-06 三项费用上下文：家用单据所属事业部推导墨西哥产线，按代销/直销后缀")
  void threeExpenseMatchContextHouseholdMexicoSalesMode() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));

    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(threeExpenseForm("FI-SR-005", "墨西哥所属事业部", "是"));

    assertThat(context.productCategory).isEqualTo("家代商代销产品");
    assertThat(context.productLine).isEqualTo("墨西哥产线");
    assertThat(context.homeApplianceSalesModeFlag).isEqualTo("是");
    assertThat(context.matchedDepartment).isEqualTo("欧美业务管理部-代销");
    assertThat(context.commercialOverseasFlag).isNull();
  }

  @Test
  @DisplayName("TER-06 三项费用上下文：流程号缺失时按申请单位识别家代商口径")
  void threeExpenseMatchContextFallsBackToApplicantUnit() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("UNKNOWN", "板换事业部", "否");
    form.setOaNo("OA-UNKNOWN");
    form.setProcessCode(null);
    form.setBusinessUnitType("COMMERCIAL");
    form.setApplicantUnit("家用制冷事业本部（总部）");

    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);

    assertThat(context.productCategory).isEqualTo("家代商代销产品");
    assertThat(context.matchedDepartment).isEqualTo("欧美业务管理部-直销");
  }

  @Test
  @DisplayName("商用 006 单选和多选均空时按国内产线匹配，不替换原事业部或其他单据口径")
  void sc006WithNoDivisionUsesDomesticLineOnlyForThreeExpenses() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SC-006", null, null);
    form.setApplicantDept("亚太营销本部");
    form.setApplicantOffice("华南业务部");
    var context = svc.buildThreeExpenseMatchContext(form);
    assertThat(context.missingReason).isNull();
    assertThat(context.productLine).isEqualTo("国内产线");
    assertThat(context.productCategory).isEqualTo("商用直销产品");
    assertThat(context.matchedDepartment).isEqualTo("华南业务部-直销");
    var south = threeExpenseCandidate("华南业务部", "亚太营销本部", "0.100000");
    var north = threeExpenseCandidate("华北业务部", "亚太营销本部", "0.080000");
    assertThat(svc.matchThreeExpenseRateCandidate(context, List.of(north, south))).isSameAs(south);
    assertThat(form.getSourceBusinessDivision()).isNull();
    for (String division : List.of("商用四通阀事业部", "商用部品事业部", "电子产品事业部")) {
      form.setSourceBusinessDivision(division);
      var explicit = svc.buildThreeExpenseMatchContext(form);
      assertThat(explicit.selection("COMMERCIAL")).isEqualTo(context.selection("COMMERCIAL"));
    }
    form.setSourceBusinessDivision("越南事业部");
    assertThat(svc.buildThreeExpenseMatchContext(form).productLine).isEqualTo("越南事业部");
    form.setSourceBusinessDivision("墨西哥事业部");
    assertThat(svc.buildThreeExpenseMatchContext(form).productLine).isEqualTo("墨西哥产线");
    for (String process : List.of("FI-SC-005", "FI-SC-020", "FI-SR-005")) {
      var missing = svc.buildThreeExpenseMatchContext(threeExpenseForm(process, null, "否"));
      assertThat(missing.missingReason).contains("缺少事业部字段");
    }
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：配置处室有具体值时优先按 OA 申请处室命中")
  void threeExpenseCandidatePrefersOfficeMatch() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SC-006", "商用四通阀事业部", "否");
    form.setApplicantOffice("欧洲业务管理部");
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);

    ThreeExpenseRate departmentRate = threeExpenseCandidate("", "欧美业务管理部-直销", "0.080000");
    ThreeExpenseRate officeRate = threeExpenseCandidate("欧洲业务管理部", "其他部门-直销", "0.090000");

    ThreeExpenseRate matched = svc.matchThreeExpenseRateCandidate(context, List.of(departmentRate, officeRate));

    assertThat(matched).isSameAs(officeRate);
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：同一事务所同时有直销和代销时按 OA 销售模式命中")
  void threeExpenseCandidateMatchesOfficeAndSalesModeTogether() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SR-005", "板换事业部", "是");
    form.setApplicantDept("亚太区业务部");
    form.setApplicantOffice("泰国事务所");
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);
    ThreeExpenseRate directRate =
        threeExpenseCandidate("泰国事务所", "亚太区业务部-直销", "0.100000");
    ThreeExpenseRate agencyRate =
        threeExpenseCandidate("泰国事务所", "亚太区业务部-代销", "0.110000");

    ThreeExpenseRate matched =
        svc.matchThreeExpenseRateCandidate(context, List.of(directRate, agencyRate));

    assertThat(context.homeApplianceSalesModeFlag).isEqualTo("是");
    assertThat(matched).isSameAs(agencyRate);
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：旧 FI-SR 申请部门中的事务所按直销配置命中")
  void threeExpenseCandidateMatchesLegacyOfficeFromDepartmentForDirectSales() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SR-005", "板换事业部", "否");
    form.setApplicantDept("泰国事务所");
    form.setApplicantOffice("/");
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);
    ThreeExpenseRate staleDepartmentRate =
        threeExpenseCandidate("/", "泰国事务所-直销", "0.250000");
    ThreeExpenseRate agencyRate =
        threeExpenseCandidate("泰国事务所", "亚太区业务部-代销", "0.030000");
    ThreeExpenseRate directRate =
        threeExpenseCandidate("泰国事务所", "亚太区业务部-直销", "0.025000");
    staleDepartmentRate.setSalesExpenseRate(new BigDecimal("0.250000"));
    agencyRate.setSalesExpenseRate(new BigDecimal("0.030000"));
    directRate.setSalesExpenseRate(new BigDecimal("0.025000"));

    ThreeExpenseRate matched = svc.matchThreeExpenseRateCandidate(
        context, List.of(staleDepartmentRate, agencyRate, directRate));

    assertThat(context.sourceOffice).isEmpty();
    assertThat(context.homeApplianceSalesModeFlag).isEqualTo("否");
    assertThat(matched).isSameAs(directRate);
    assertThat(matched.getSalesExpenseRate()).isEqualByComparingTo("0.025000");
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：旧 FI-SR 申请部门中的事务所按代销配置命中")
  void threeExpenseCandidateMatchesLegacyOfficeFromDepartmentForAgencySales() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SR-005", "板换事业部", "是");
    form.setApplicantDept("泰国事务所");
    form.setApplicantOffice(null);
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);
    ThreeExpenseRate directRate =
        threeExpenseCandidate("泰国事务所", "亚太区业务部-直销", "0.025000");
    ThreeExpenseRate agencyRate =
        threeExpenseCandidate("泰国事务所", "亚太区业务部-代销", "0.030000");
    directRate.setSalesExpenseRate(new BigDecimal("0.025000"));
    agencyRate.setSalesExpenseRate(new BigDecimal("0.030000"));

    ThreeExpenseRate matched =
        svc.matchThreeExpenseRateCandidate(context, List.of(directRate, agencyRate));

    assertThat(context.homeApplianceSalesModeFlag).isEqualTo("是");
    assertThat(matched).isSameAs(agencyRate);
    assertThat(matched.getSalesExpenseRate()).isEqualByComparingTo("0.030000");
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：配置处室为空或 / 时按申请部门后缀命中")
  void threeExpenseCandidateFallsBackToMatchedDepartment() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(threeExpenseForm("FI-SC-006", "商用四通阀事业部", "否"));

    ThreeExpenseRate slashOfficeRate = threeExpenseCandidate("/", "欧美业务管理部-直销", "0.080000");

    ThreeExpenseRate matched = svc.matchThreeExpenseRateCandidate(context, List.of(slashOfficeRate));

    assertThat(matched).isSameAs(slashOfficeRate);
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：带模式后缀未命中时回退到无后缀公共部门")
  void threeExpenseCandidateFallsBackToBaseDepartment() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SR-005", "商用四通阀事业部", "否");
    form.setBusinessUnitType("COMMERCIAL");
    form.setApplicantDept("营业一部");
    form.setApplicantOffice("/");
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);
    ThreeExpenseRate commonRate = threeExpenseCandidate("/", "营业一部", "0.100000");

    ThreeExpenseRate matched = svc.matchThreeExpenseRateCandidate(context, List.of(commonRate));

    assertThat(context.matchedDepartment).isEqualTo("营业一部-直销");
    assertThat(matched).isSameAs(commonRate);
  }

  @Test
  @DisplayName("TER-07 三项费用匹配：板换直销产品优先命中特殊配置行")
  void threeExpenseCandidateMatchesPlateTechnologySpecialRate() {
    CostRunCostItemServiceImpl svc = buildForCalculation(
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(MaterialMasterMapper.class),
        mock(MaterialMasterRawMapper.class),
        mock(BomRawHierarchyMapper.class));
    OaForm form = threeExpenseForm("FI-SC-020", "板换事业部-直销产品", "否");
    form.setBusinessUnitType("COMMERCIAL");
    form.setApplicantDept("浙江三花板换科技有限公司");
    form.setApplicantOffice("营销部");
    CostRunCostItemServiceImpl.ThreeExpenseMatchContext context =
        svc.buildThreeExpenseMatchContext(form);
    ThreeExpenseRate officeRate = threeExpenseCandidate("营销部", "其他部门", "0.090000");
    ThreeExpenseRate plateRate =
        threeExpenseCandidate("/", "板换科技（仅原锦直销产品）", "0.100000");

    ThreeExpenseRate matched =
        svc.matchThreeExpenseRateCandidate(context, List.of(officeRate, plateRate));

    assertThat(context.specialApplicantDepartment)
        .isEqualTo("板换科技（仅原锦直销产品）");
    assertThat(matched).isSameAs(plateRate);
  }

  @Test
  @DisplayName("T15 辅料正式核算：只取当前料号的 CMS 公共生效来源")
  void auxCmsEffectiveDoesNotFallbackToReferenceMaterial() {
    AuxCostItemMapper auxMapper = mock(AuxCostItemMapper.class);
    AuxCostItemDto referenceSelection = newAuxCost("0201", "旧复制辅料", "99.000000", "0.1000", "RATE");
    referenceSelection.setMaterialCode("P-NEW");
    referenceSelection.setRefMaterialCode("P-REF");
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-NEW")), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());

    CostRunCostItemServiceImpl svc = buildWithAuxMapper(auxMapper);
    List<CostRunCostItemDto> items = svc.buildAuxItems(Set.of("P-NEW"), "2026-09", "COMMERCIAL");

    assertThat(items).isEmpty();
    verify(auxMapper).selectEffectiveAuxCostItems(eq(2026), eq(Set.of("P-NEW")), eq("COMMERCIAL"), anyString());
  }

  @Test
  @DisplayName("PPA-06 产品属性系数：按年度和业务单元查询，避免跨年复用")
  void coefficientHitByYearAndBusinessUnit() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    ProductProperty property = new ProductProperty();
    property.setProductCode("P-ANNUAL");
    property.setPropertyYear(2026);
    property.setBusinessUnitType("COMMERCIAL");
    property.setCoefficient(new BigDecimal("1.3500"));
    property.setProductAttr("定制品");
    when(lookup.findProductProperty("P-ANNUAL", 2026, "COMMERCIAL")).thenReturn(property);

    CostRunCostItemServiceImpl svc = buildWithLookup(lookup);
    CostRunCostItemServiceImpl.ProductCoefficientLookup result =
        svc.lookupProductCoefficient("P-ANNUAL", 2026, "COMMERCIAL");

    assertThat(result.coefficient()).isEqualByComparingTo("1.3500");
    assertThat(result.remark()).contains("产品属性来源=lp_product_property", "属性=定制品", "规则年度=2026");
    verify(lookup).findProductProperty("P-ANNUAL", 2026, "COMMERCIAL");
  }

  @Test
  void approvedStandardClassificationSuppliesMissingClassificationUntilPublicTableHasOne() {
    var lookup = mock(CostRunCacheLookupService.class);
    var raw = mock(MaterialMasterRawMapper.class);
    when(raw.selectActiveProductAttr("P", "COMMERCIAL")).thenReturn("OEM");
    var property = new ProductProperty(); property.setProductAttr("OEM"); property.setCoefficient(BigDecimal.ONE);
    when(lookup.findProductProperty("P", 2026, "COMMERCIAL")).thenReturn(property);
    when(lookup.findProductPropertyCoefficient("非标品", 2026, "COMMERCIAL")).thenReturn(new BigDecimal("1.05"));
    var source = new com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.ModuleSource("PROFILE",1L,22L,22L,"accepted",true);
    var input = new com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput(1L,22L,1,"2026-12","TECH","accepted",
        null,false,false,false,null,null,null,List.of(),List.of(),List.of(),null,null,"非标品",List.of(source),List.of());
    var svc = buildWithLookupAndRawMapper(lookup, raw);
    var result = svc.lookupProductCoefficient("P", "COMMERCIAL", 2026, "COMMERCIAL", input);
    assertThat(result.coefficient()).isEqualByComparingTo("1.05");
    assertThat(result.technicalVersionId()).isEqualTo(22L);
    property.setProductAttr("标准品"); property.setPropertyYear(2026); property.setBusinessUnitType("COMMERCIAL");
    var publicResult = svc.lookupProductCoefficient("P", "COMMERCIAL", 2026, "COMMERCIAL", input);
    assertThat(publicResult.coefficient()).isEqualByComparingTo("1");
    assertThat(publicResult.technicalVersionId()).isNull();
    property.setProductAttr("定制品");
    property.setCoefficient(new BigDecimal("1.08"));
    property.setEstimatedAnnualUsageWan(BigDecimal.TEN);
    var custom = svc.lookupProductCoefficient("P", "COMMERCIAL", 2026, "COMMERCIAL", input);
    assertThat(custom.coefficient()).isEqualByComparingTo("1.08");
    assertThat(custom.remark()).contains("属性=定制品", "属性匹配料号=P");
    assertThat(custom.technicalVersionId()).isNull();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"PLATE,商用事业部,非标品", "220,商用事业部,非标品", "COMMERCIAL,板换事业部,定制品", "PLATE,板换事业部,OEM"})
  void plateCostsAsStandardWithoutChangingTheImportedRow(String org, String division, String attr) {
    var lookup = mock(CostRunCacheLookupService.class);
    var raw = mock(MaterialMasterRawMapper.class);
    when(raw.selectActiveBareCode("P", org)).thenReturn("BODY");
    var property = new ProductProperty();
    property.setBusinessDivision(division);
    property.setProductAttr(attr);
    property.setCoefficient(new BigDecimal("1.05"));
    property.setEstimatedAnnualUsageWan(BigDecimal.TEN);
    when(lookup.findProductProperty("BODY", 2026, "COMMERCIAL")).thenReturn(property);
    var result = buildWithLookupAndRawMapper(lookup, raw).lookupProductCoefficient("P", org, 2026, "COMMERCIAL", null);
    assertThat(result.coefficient()).isEqualByComparingTo("1");
    assertThat(result.remark()).contains("属性=标准品", "板换");
    if ("COMMERCIAL".equals(org)) assertThat(result.remark()).contains("属性匹配料号=BODY");
    else verifyNoInteractions(lookup, raw);
    assertThat(property.getProductAttr()).isEqualTo(attr);
  }

  @Test void plateDoesNotDependOnU9AnnualUpliftRule() {
    var lookup = mock(CostRunCacheLookupService.class);
    var raw = mock(MaterialMasterRawMapper.class);
    when(raw.selectActiveProductAttr("P-RAW", "PLATE")).thenReturn(" 非标品 ");
    var result = buildWithLookupAndRawMapper(lookup, raw).lookupProductCoefficient("P-RAW", "PLATE", 2027, "COMMERCIAL", null);
    assertThat(result.coefficient()).isEqualByComparingTo("1.0");
    assertThat(result.remark()).contains("属性=标准品", "板换").doesNotContain("非标品");
  }

  @Test
  @DisplayName("U9中文属性兼容原有档案，并按当前业务年度取属性规则")
  void rawProductAttributeSupportsLegacyChineseValues() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    when(rawMapper.selectActiveProductAttr("P-RAW", "COMMERCIAL")).thenReturn(" 非标品 ");
    when(lookup.findProductPropertyCoefficient("非标品", 2026, "COMMERCIAL"))
        .thenReturn(new BigDecimal("1.050000"));

    CostRunCostItemServiceImpl svc = buildWithLookupAndRawMapper(lookup, rawMapper);
    CostRunCostItemServiceImpl.ProductCoefficientLookup result =
        svc.lookupProductCoefficient("P-RAW", "COMMERCIAL", 2026, "COMMERCIAL", null);

    assertThat(result.coefficient()).isEqualByComparingTo("1.05");
    assertThat(result.remark()).contains("U9料品档案", "非标品", "2026");
    verify(lookup).findProductProperty("P-RAW", 2026, "COMMERCIAL");
  }

  @Test
  @DisplayName("中台产品属性为空时按当前年度回退财务导入")
  void blankRawProductAttributeFallsBackToFinanceImport() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    when(rawMapper.selectActiveProductAttr("P-FINANCE", "COMMERCIAL")).thenReturn("  ");
    ProductProperty finance = new ProductProperty();
    finance.setCoefficient(new BigDecimal("1.120000"));
    when(lookup.findProductProperty("P-FINANCE", 2026, "COMMERCIAL")).thenReturn(finance);

    CostRunCostItemServiceImpl svc = buildWithLookupAndRawMapper(lookup, rawMapper);
    CostRunCostItemServiceImpl.ProductCoefficientLookup result =
        svc.lookupProductCoefficient("P-FINANCE", "COMMERCIAL", 2026, "COMMERCIAL", null);

    assertThat(result.coefficient()).isEqualByComparingTo("1.12");
    verify(lookup).findProductProperty("P-FINANCE", 2026, "COMMERCIAL");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"标准品,1", "非标品,1.05", "标准品,1.12"})
  @DisplayName("报价成品先解析同组织U9裸品码，再按裸品码命中年度产品属性表")
  void finishedProductUsesBareCodeForAnnualProperty(String attribute, String coefficient) {
    var lookup = mock(CostRunCacheLookupService.class);
    var rawMapper = mock(MaterialMasterRawMapper.class);
    when(rawMapper.selectActiveProductAttr("1006900000885", "COMMERCIAL")).thenReturn("");
    when(rawMapper.selectActiveBareCode("1006900000885", "COMMERCIAL")).thenReturn(" 101500549 ");
    var property = new ProductProperty(); property.setProductCode("101500549");
    property.setProductAttr(attribute); property.setPropertyYear(2026);
    property.setBusinessUnitType("COMMERCIAL"); property.setCoefficient(new BigDecimal(coefficient));
    when(lookup.findProductProperty("101500549", 2026, "COMMERCIAL")).thenReturn(property);
    var svc = buildWithLookupAndRawMapper(lookup, rawMapper);
    var result = svc.lookupProductCoefficient("1006900000885", "COMMERCIAL", 2026, "COMMERCIAL", null);
    assertThat(result.coefficient()).isEqualByComparingTo(coefficient);
    assertThat(result.remark()).contains("属性=" + attribute, "属性匹配料号=101500549");
    verify(lookup).findProductProperty("101500549", 2026, "COMMERCIAL");
    verify(lookup, never()).findProductProperty("1006900000885", 2026, "COMMERCIAL");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "101,非标品,2,标准品,1", "102,标准品,2,非标品,1.05",
      "102,非标品,9.999999,非标品,1.05", "102,非标品,10,标准品,1", "102,标准品,11,标准品,1"})
  void u9ClassifiesFirstAndOnlyNonStandardUsesImportedDemand(String u9, String imported, BigDecimal demand,
      String expected, String coefficient) {
    var lookup = mock(CostRunCacheLookupService.class);
    var raw = mock(MaterialMasterRawMapper.class);
    when(raw.selectActiveProductAttr("P", "COMMERCIAL")).thenReturn(u9);
    when(raw.selectActiveBareCode("P", "COMMERCIAL")).thenReturn("BARE");
    var row = new ProductProperty();
    row.setProductAttr(imported);
    row.setEstimatedAnnualUsageWan(demand);
    row.setCoefficient(new BigDecimal("标准品".equals(imported) ? "1" : "1.05"));
    when(lookup.findProductProperty("BARE", 2026, "COMMERCIAL")).thenReturn(row);
    when(lookup.findProductPropertyCoefficient("标准品", 2026, "COMMERCIAL")).thenReturn(BigDecimal.ONE);
    when(lookup.findProductPropertyCoefficient("非标品", 2026, "COMMERCIAL")).thenReturn(new BigDecimal("1.05"));
    var result = buildWithLookupAndRawMapper(lookup, raw).lookupProductCoefficient("P", "COMMERCIAL", 2026, "COMMERCIAL", null);
    assertThat(result.coefficient()).isEqualByComparingTo(coefficient);
    assertThat(result.remark()).contains("U9料品档案", "属性=" + expected, "档案值=" + u9);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({"101,标准品,1", "102,非标品,1.05", "102,非标品,1.12"})
  void u9CodeUsesTheAnnualRuleForTheClassifiedAttribute(String code, String attribute, String expected) {
    var lookup = mock(CostRunCacheLookupService.class);
    var raw = mock(MaterialMasterRawMapper.class);
    when(raw.selectActiveProductAttr("FINISHED", "COMMERCIAL")).thenReturn(" " + code + " ");
    when(lookup.findProductPropertyCoefficient(attribute, 2026, "COMMERCIAL")).thenReturn(new BigDecimal(expected));
    var result = buildWithLookupAndRawMapper(lookup, raw)
        .lookupProductCoefficient("FINISHED", "COMMERCIAL", 2026, "COMMERCIAL", null);
    assertThat(result.coefficient()).isEqualByComparingTo(expected);
    assertThat(result.remark()).contains("U9料品档案", "属性=" + attribute, "属性匹配料号=FINISHED", code);
  }

  @Test
  void currentU9ClassificationAppliesAcrossYearsWithEachYearsOwnRule() {
    var lookup = mock(CostRunCacheLookupService.class);
    var raw = mock(MaterialMasterRawMapper.class);
    when(raw.selectActiveProductAttr("P", "COMMERCIAL")).thenReturn("102");
    when(lookup.findProductPropertyCoefficient("非标品", 2026, "COMMERCIAL")).thenReturn(new BigDecimal("1.05"));
    when(lookup.findProductPropertyCoefficient("非标品", 2027, "COMMERCIAL")).thenReturn(new BigDecimal("1.08"));
    var service = buildWithLookupAndRawMapper(lookup, raw);
    var before = service.lookupProductCoefficient("P", "COMMERCIAL", 2026, "COMMERCIAL", null);
    var after = service.lookupProductCoefficient("P", "COMMERCIAL", 2027, "COMMERCIAL", null);
    assertThat(before.coefficient()).isEqualByComparingTo("1.05");
    assertThat(after.coefficient()).isEqualByComparingTo("1.08");
    assertThat(after.remark()).contains("规则年度=2027", "属性=非标品", "档案值=102");
  }

  @Test
  @DisplayName("中台给出属性但缺少对应年度规则时明确失败")
  void rawProductAttributeWithoutRuleFailsClearly() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    when(rawMapper.selectActiveProductAttr("P-INVALID", "COMMERCIAL")).thenReturn("非标品");

    CostRunCostItemServiceImpl svc = buildWithLookupAndRawMapper(lookup, rawMapper);

    assertThatThrownBy(() -> svc.lookupProductCoefficient(
        "P-INVALID", "COMMERCIAL", 2026, "COMMERCIAL", null))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining("P-INVALID")
        .hasMessageContaining("非标品");
    verify(lookup).findProductProperty("P-INVALID", 2026, "COMMERCIAL");
  }

  @Test
  @DisplayName("产品属性系数：查无记录 → 回落 1（标准品兜底）")
  void coefficientMissDefault() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    when(lookup.findProductProperty("P-UNKNOWN", 2026, "COMMERCIAL")).thenReturn(null);

    CostRunCostItemServiceImpl svc = buildWithLookup(lookup);
    assertThat(svc.lookupProductCoefficient("P-UNKNOWN", 2026, "COMMERCIAL").coefficient())
        .isEqualByComparingTo(BigDecimal.ONE);
  }

  @Test
  @DisplayName("产品属性系数：coefficient 字段为 null → 也回落 1")
  void coefficientNullDefault() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    ProductProperty property = new ProductProperty();
    property.setProductCode("P-NULL-COEF");
    property.setCoefficient(null);
    when(lookup.findProductProperty("P-NULL-COEF", 2026, "COMMERCIAL")).thenReturn(property);

    CostRunCostItemServiceImpl svc = buildWithLookup(lookup);
    assertThat(svc.lookupProductCoefficient("P-NULL-COEF", 2026, "COMMERCIAL").coefficient())
        .isEqualByComparingTo(BigDecimal.ONE);
  }

  @Test
  @DisplayName("产品属性系数：productCode 为空 → 直接返回 1，不查库")
  void coefficientBlankCode() {
    CostRunCacheLookupService lookup = mock(CostRunCacheLookupService.class);
    CostRunCostItemServiceImpl svc = buildWithLookup(lookup);

    assertThat(svc.lookupProductCoefficient(null, 2026, "COMMERCIAL").coefficient())
        .isEqualByComparingTo(BigDecimal.ONE);
    assertThat(svc.lookupProductCoefficient("  ", 2026, "COMMERCIAL").coefficient())
        .isEqualByComparingTo(BigDecimal.ONE);
    // 没有任何查库行为
    org.mockito.Mockito.verifyNoInteractions(lookup);
  }

  // -------- T11 splitPartAmount --------

  @Test
  @DisplayName("T11 splitPartAmount: 多部品按 cost_element 拆分包装/非包装")
  void splitPartAmount_buckets() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);

    // 4 个部品：2 包装 + 2 非包装；amount 含 1 个 NULL（验证 NULL 跳过）
    CostRunPartItem p1 = newPart("PKG-001", new BigDecimal("10.000000"));
    CostRunPartItem p2 = newPart("PKG-002", new BigDecimal("5.500000"));
    CostRunPartItem p3 = newPart("RAW-001", new BigDecimal("20.000000"));
    CostRunPartItem p4 = newPart("RAW-002", null); // NULL 应被跳过
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of(p1, p2, p3, p4));

    // 主档：PKG-001 / PKG-002 是包装材料，RAW-* 不返回（被 .eq(cost_element=包装) 过滤掉）
    when(masterMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(newMaster("PKG-001"), newMaster("PKG-002")));

    CostRunCostItemServiceImpl svc = buildWith(partMapper, masterMapper, mock(OaFormMapper.class), mock(OaFormItemMapper.class));
    var split = svc.splitPartAmount("OA-1", "P-1");

    // 包装总额 = 10 + 5.5 = 15.5；非包装 = 20.0（NULL 跳）
    assertThat(split.packageTotal()).isEqualByComparingTo(new BigDecimal("15.500000"));
    assertThat(split.nonPackageTotal()).isEqualByComparingTo(new BigDecimal("20.000000"));
  }

  @Test
  @DisplayName("T11 splitPartAmount: 主档查无包装件 → 全部归非包装")
  void splitPartAmount_noPackageRow() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);

    when(partMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(newPart("RAW-A", new BigDecimal("3.000000"))));
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of()); // 无包装

    CostRunCostItemServiceImpl svc = buildWith(partMapper, masterMapper, mock(OaFormMapper.class), mock(OaFormItemMapper.class));
    var split = svc.splitPartAmount("OA-1", "P-1");

    assertThat(split.packageTotal()).isEqualByComparingTo(BigDecimal.ZERO);
    assertThat(split.nonPackageTotal()).isEqualByComparingTo(new BigDecimal("3.000000"));
  }

  // -------- T24 BOM_BUCKET 焊料 / 包装聚合 --------

  @Test
  @DisplayName("T24 焊料聚合：part 7 行命中焊料子件 → SUM amount")
  void bucketWeld_happyPath() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);

    // mock part_item：3 行焊料 + 1 行非焊料
    CostRunPartItem p1 = newPart("301010012", new BigDecimal("1.625677"));
    CostRunPartItem p2 = newPart("301020895", new BigDecimal("1.101030"));
    CostRunPartItem p3 = newPart("301030001", new BigDecimal("0.200252"));
    CostRunPartItem pOther = newPart("203250606", new BigDecimal("0.788363"));
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of(p1, p2, p3, pOther));

    // mock material_master：只返焊料 3 行（master 已经被 cost_element=焊料 过滤）
    when(masterMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(newWeldMaster("301010012"), newWeldMaster("301020895"), newWeldMaster("301030001")));

    CostRunCostItemServiceImpl svc = buildWith(partMapper, masterMapper, mock(OaFormMapper.class), mock(OaFormItemMapper.class));
    BigDecimal sum = svc.sumPartByCostElement("OA-1", "P-1", "主要材料-焊料");

    // 1.625677 + 1.101030 + 0.200252 = 2.926959；非焊料 part 不计入
    assertThat(sum).isEqualByComparingTo(new BigDecimal("2.926959"));
  }

  @Test
  @DisplayName("T24 焊料聚合：part 没有焊料子件 → 返 0（buildBucketItems 跳过此行）")
  void bucketWeld_emptyMaster() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterMapper masterMapper = mock(MaterialMasterMapper.class);

    when(partMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(newPart("RAW-001", new BigDecimal("5.000000"))));
    // 主档查无焊料命中
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of());

    CostRunCostItemServiceImpl svc = buildWith(partMapper, masterMapper, mock(OaFormMapper.class), mock(OaFormItemMapper.class));
    assertThat(svc.sumPartByCostElement("OA-1", "P-1", "主要材料-焊料"))
        .isEqualByComparingTo(BigDecimal.ZERO);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void componentPackagingKeepsIndependentLabelInMaterialCost(boolean currentInputs) {
    var form = mock(OaFormMapper.class);
    var formItem = mock(OaFormItemMapper.class);
    var salary = mock(CmsCostSourceEffectiveMapper.class);
    var auxiliary = mock(AuxCostItemMapper.class);
    var parts = mock(CostRunPartItemMapper.class);
    var master = mock(MaterialMasterMapper.class);
    var raw = mock(MaterialMasterRawMapper.class);
    var bom = mock(BomRawHierarchyMapper.class);
    stubBasicCalculationInputs(form, formItem, salary, auxiliary, parts, master, raw, bom, "P-1");
    var rows = List.of(newPart("NORMAL", new BigDecimal("17.33169545")),
        newPart("9830000025711", new BigDecimal("0.3089")),
        newPart("251010070", new BigDecimal("0.00515398")));
    when(parts.selectList(any())).thenReturn(rows);
    when(master.selectList(any())).thenReturn(List.of(newMaster("251010070")));
    when(raw.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(newRawMaster("9830000025711", "包装组件")));
    var svc = buildForCalculation(form, formItem, salary, auxiliary, parts, master, raw, bom);
    var context = commercialContext("OA-LOSS", "P-1");
    java.util.List<com.sanhua.marketingcost.dto.CostRunPartItemDto> inputs = currentInputs ? rows.stream().map(row -> {
      var dto = new com.sanhua.marketingcost.dto.CostRunPartItemDto();
      org.springframework.beans.BeanUtils.copyProperties(row, dto); return dto;
    }).toList() : null;
    var calculated = svc.listByMaterialCodes("OA-LOSS", "P-1", Set.of("P-1"), context, inputs, true, ignored -> {});
    // 实际 006 的独立标签不是包装组件的子件，不能被包装组件汇总替换掉。
    assertThat(findItem(calculated, "MATERIAL").getAmount()).isEqualByComparingTo("17.661194");
    assertThat(findItem(calculated, "OTHER_EXP_PACKAGE").getAmount()).isEqualByComparingTo("0.324345");
    assertThat(findItem(calculated, "BOM_BUCKET_PACKAGE").getAmount()).isEqualByComparingTo("0.324345");
  }

  @Test
  @DisplayName("T24 包装聚合：包装组件父件金额 × 1.05")
  void bucketPackage_happyPath() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(newRawMaster("9830000026238", "包装组件")));
    when(partMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(
            newPart("9830000026238", new BigDecimal("1.113105")),
            newPart("NORMAL", new BigDecimal("5.000000"))));

    CostRunCostItemServiceImpl svc = buildBucketSvc(partMapper, rawMapper, bomMapper);
    assertThat(svc.sumPackageComponentParentAmount("OA-1", "1079900000536"))
        .isEqualByComparingTo(new BigDecimal("1.113105"));
    assertThat(svc.calculatePackageBucketAmount("OA-1", "1079900000536"))
        .isEqualByComparingTo(new BigDecimal("1.168760"));
  }

  @Test
  void workbookPackagingAddsFivePercentOnceAtFinalBucket() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(newRawMaster("9830000025598", "包装组件")));
    // 原表五行合计 21.5318 / 底数 6，正式单价保留六位；最终包装成本为 3.768065。
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of(newPart("9830000025598", new BigDecimal("3.588633"))));
    assertThat(buildBucketSvc(partMapper, rawMapper, bomMapper).calculatePackageBucketAmount("OA-1", "P-1"))
        .isEqualByComparingTo("3.768065");
  }

  @Test
  @DisplayName("T24 包装聚合：板换部品按 PLATE 组织识别包装组件父件")
  void bucketPackageUsesPlateOrganization() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("PLATE")))
        .thenReturn(List.of(newRawMaster("9830000026238", "包装组件")));
    when(partMapper.selectList(any(Wrapper.class)))
        .thenReturn(List.of(newPart("9830000026238", new BigDecimal("2.000000"), "220", "PLATE")));

    CostRunCostItemServiceImpl svc = buildBucketSvc(partMapper, rawMapper, bomMapper);

    assertThat(svc.sumPackageComponentParentAmount("OA-1", "1079900000536"))
        .isEqualByComparingTo(new BigDecimal("2.000000"));
    verify(rawMapper).selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("PLATE"));
  }

  @Test
  @DisplayName("T24 包装聚合：BOM 找不到包装组件父件 → 返 0（buildBucketItems 跳过此行）")
  void bucketPackage_noParent() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    // raw 主档无包装组件
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of());

    CostRunCostItemServiceImpl svc = buildBucketSvc(partMapper, rawMapper, bomMapper);
    assertThat(svc.sumPackageComponentParentAmount("OA-1", "P-1"))
        .isEqualByComparingTo(BigDecimal.ZERO);
  }

  @Test
  @DisplayName("T24 包装聚合：raw 有包装父件但 part_item 没父件金额 → 返 0")
  void bucketPackage_noBomChildren() {
    CostRunPartItemMapper partMapper = mock(CostRunPartItemMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    BomRawHierarchyMapper bomMapper = mock(BomRawHierarchyMapper.class);

    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of(newRawMaster("9830000026238", "包装组件")));
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of(newPart("NORMAL", BigDecimal.ONE)));

    CostRunCostItemServiceImpl svc = buildBucketSvc(partMapper, rawMapper, bomMapper);
    assertThat(svc.sumPackageComponentParentAmount("OA-1", "P-1"))
        .isEqualByComparingTo(BigDecimal.ZERO);
  }

  // ---------- 辅助 ----------

  private static CostRunPartItem newPart(String code, BigDecimal amount) {
    return newPart(code, amount, "210", "COMMERCIAL");
  }

  private static CostRunContext commercialContext(String oaNo, String productCode) {
    CostRunContext context =
        CostRunContext.quote(oaNo, 1L, productCode, null, null, "COMMERCIAL", "2026-06", "OBJ");
    context.setPriceOrgCode("210");
    context.setMaterialOrganizationCode("COMMERCIAL");
    return context;
  }

  private static EffectiveTechnicalDataInput effectiveTechnicalV2() {
    return new EffectiveTechnicalDataInput(
        9001L,
        9002L,
        2,
        "2026-08",
        EffectiveTechnicalDataInput.SOURCE_EFFECTIVE_VERSION,
        "f".repeat(64),
        LocalDateTime.of(2026, 8, 31, 8, 0),
        true,
        true,
        true,
        new BigDecimal("3.50"),
        new BigDecimal("0.704"),
        new BigDecimal("18.90"),
        List.of(new EffectiveTechnicalDataInput.PackageLine(
            301L, 1, "PKG-BOX-041", "外包装箱", BigDecimal.ONE, "只",
            new BigDecimal("3.50"), new BigDecimal("3.50"))),
        List.of(new EffectiveTechnicalDataInput.AuxiliaryLine(
            302L, 1, "0201", "辅助焊料类", "银基焊环",
            new BigDecimal("0.00022"), "KG", new BigDecimal("3200"), BigDecimal.ZERO,
            new BigDecimal("0.35")),
            new EffectiveTechnicalDataInput.AuxiliaryLine(304L,2,"0201","辅助焊料类","第二条辅料",
                null,null,null,null,new BigDecimal("0.354"))),
        List.of(new EffectiveTechnicalDataInput.SalaryLine(
            303L, 1, "DIRECT", new BigDecimal("18.90"))), null, null);
  }

  private static CostRunPartItem newPart(
      String code, BigDecimal amount, String priceOrgCode, String materialOrganizationCode) {
    CostRunPartItem p = new CostRunPartItem();
    p.setPartCode(code);
    p.setAmount(amount);
    p.setPriceOrgCode(priceOrgCode);
    p.setMaterialOrganizationCode(materialOrganizationCode);
    return p;
  }

  private static MaterialMaster newMaster(String code) {
    MaterialMaster m = new MaterialMaster();
    m.setMaterialCode(code);
    m.setCostElement("主要材料-包装材料");
    return m;
  }

  /** T24：焊料 master mock — cost_element=主要材料-焊料 */
  private static MaterialMaster newWeldMaster(String code) {
    MaterialMaster m = new MaterialMaster();
    m.setMaterialCode(code);
    m.setCostElement("主要材料-焊料");
    return m;
  }

  /** T24：raw 主档 mock — main_category_name=指定值（用于包装组件父件） */
  private static MaterialMasterRaw newRawMaster(String code, String mainCategoryName) {
    MaterialMasterRaw m = new MaterialMasterRaw();
    m.setMaterialCode(code);
    m.setMainCategoryName(mainCategoryName);
    return m;
  }

  /** T24：BOM hierarchy mock — material_code=指定值（视为父件下挂的子件） */
  private static BomRawHierarchy newBomChild(String materialCode) {
    BomRawHierarchy h = new BomRawHierarchy();
    h.setMaterialCode(materialCode);
    return h;
  }

  private void stubBasicCalculationInputs(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      String productCode) {
    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-LOSS");
    form.setApplyDate(LocalDate.of(2026, 5, 1));
    form.setBusinessUnitType("COMMERCIAL");
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    item.setMaterialNo(productCode);
    item.setValidDate(LocalDate.of(2026, 6, 1));
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any(Wrapper.class))).thenReturn(form);
    when(formItemMapper.selectList(any(Wrapper.class))).thenReturn(List.of(item));
    when(effectiveMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(auxMapper.selectEffectiveAuxCostItems(eq(2026), eq(Set.of(productCode)), eq("COMMERCIAL"), anyString()))
        .thenReturn(List.of());
    when(partMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(masterMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
    when(rawMapper.selectPackageComponentParentsByCodes(eq("包装组件"), any(), eq("COMMERCIAL")))
        .thenReturn(List.of());
    when(bomMapper.selectList(any(Wrapper.class))).thenReturn(List.of());
  }

  /** T24 单测专用：注入 part / raw / bom 3 个 mapper（包装聚合用），其余 mock 兜底 */
  private CostRunCostItemServiceImpl buildBucketSvc(
      CostRunPartItemMapper partMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper) {
    return new CostRunCostItemServiceImpl(
        mock(CostRunCostItemMapper.class),
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(DepartmentFundRateMapper.class),
        mock(AuxCostItemMapper.class),
        partMapper,
        mock(QualityLossRateMapper.class),
        mock(ManufactureRateMapper.class),
        mock(ThreeExpenseRateMapper.class),
        mock(OtherExpenseRateMapper.class),
        mock(MaterialMasterMapper.class),
        rawMapper,
        bomMapper,
        mock(CostRunCacheLookupService.class));
  }

  /** T19：T19 之前的 4 个 coefficient test 走这个 helper（直接 mock cacheLookup） */
  private CostRunCostItemServiceImpl buildWithLookup(CostRunCacheLookupService lookup) {
    return buildWithLookupAndRawMapper(lookup, mock(MaterialMasterRawMapper.class));
  }

  private CostRunCostItemServiceImpl buildWithLookupAndRawMapper(
      CostRunCacheLookupService lookup, MaterialMasterRawMapper rawMapper) {
    return new CostRunCostItemServiceImpl(
        mock(CostRunCostItemMapper.class),
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(DepartmentFundRateMapper.class),
        mock(AuxCostItemMapper.class),
        mock(CostRunPartItemMapper.class),
        mock(QualityLossRateMapper.class),
        mock(ManufactureRateMapper.class),
        mock(ThreeExpenseRateMapper.class),
        mock(OtherExpenseRateMapper.class),
        mock(MaterialMasterMapper.class),
        rawMapper,
        mock(com.sanhua.marketingcost.mapper.BomRawHierarchyMapper.class),
        lookup);
  }

  private CostRunCostItemServiceImpl buildWithAuxMapper(AuxCostItemMapper auxMapper) {
    return new CostRunCostItemServiceImpl(
        mock(CostRunCostItemMapper.class),
        mock(OaFormMapper.class),
        mock(OaFormItemMapper.class),
        mock(CmsCostSourceEffectiveMapper.class),
        mock(DepartmentFundRateMapper.class),
        auxMapper,
        mock(CostRunPartItemMapper.class),
        mock(QualityLossRateMapper.class),
        mock(ManufactureRateMapper.class),
        mock(ThreeExpenseRateMapper.class),
        mock(OtherExpenseRateMapper.class),
        mock(MaterialMasterMapper.class),
        mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class),
        mock(com.sanhua.marketingcost.mapper.BomRawHierarchyMapper.class),
        mock(CostRunCacheLookupService.class));
  }

  private static AuxCostItemDto newAuxCost(
      String code, String name, String unitPrice, String floatRate, String amountCalcMode) {
    AuxCostItemDto dto = new AuxCostItemDto();
    dto.setAuxSubjectCode(code);
    dto.setAuxSubjectName(name);
    dto.setUnitPrice(new BigDecimal(unitPrice));
    dto.setFloatRate(new BigDecimal(floatRate));
    dto.setAmountCalcMode(amountCalcMode);
    return dto;
  }

  private static CmsCostSourceEffective effective(
      String sourceType, String parentCode, String subjectCode, String amount) {
    CmsCostSourceEffective effective = new CmsCostSourceEffective();
    effective.setCostYear(2026);
    effective.setSourceType(sourceType);
    effective.setParentCode(parentCode);
    effective.setSubjectCode(subjectCode);
    effective.setAmountYuan(new BigDecimal(amount));
    effective.setBusinessUnitType("COMMERCIAL");
    return effective;
  }

  private static DepartmentFundRate departmentRate(String quoteRatio, String upliftRatio) {
    DepartmentFundRate rate = new DepartmentFundRate();
    rate.setManhourRate(new BigDecimal("0.424900"));
    rate.setQuoteRatio(new BigDecimal(quoteRatio));
    rate.setUpliftRatio(new BigDecimal(upliftRatio));
    return rate;
  }

  private static CostRunCostItemDto findItem(List<CostRunCostItemDto> items, String costCode) {
    return items.stream()
        .filter(item -> costCode.equals(item.getCostCode()))
        .findFirst()
        .orElseThrow();
  }

  private static OaForm quoteFormWithAccountingContext() {
    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-Q10");
    form.setApplyDate(LocalDate.of(2026, 3, 27));
    form.setBusinessUnitType("COMMERCIAL");
    form.setAccountingPeriodMonth("2026-03");
    form.setSourceCompany("浙江三花商用制冷有限公司");
    form.setSourceBusinessDivision("商用四通阀事业部");
    form.setApplicantDept("欧美业务管理部");
    form.setApplicantOffice("欧洲业务管理部");
    form.setExpenseProductCategory("商用直销产品");
    return form;
  }

  private static ThreeExpenseDimensionMapping mapping(String standardValue) {
    ThreeExpenseDimensionMapping mapping = new ThreeExpenseDimensionMapping();
    mapping.setStandardValue(standardValue);
    return mapping;
  }

  private static OaForm threeExpenseForm(String processCode, String division, String overseasSalesMode) {
    OaForm form = new OaForm();
    form.setOaNo(processCode + "-20260525-001");
    form.setProcessCode(processCode);
    form.setBusinessUnitType(processCode.startsWith("FI-SC") ? "COMMERCIAL" : "HOUSEHOLD");
    form.setSourceBusinessDivision(division);
    form.setApplicantDept("欧美业务管理部");
    form.setApplicantOffice("/");
    form.setOverseasSalesMode(overseasSalesMode);
    return form;
  }

  private static ThreeExpenseRate threeExpenseCandidate(
      String applicantOffice, String applicantDepartment, String managementRate) {
    ThreeExpenseRate rate = new ThreeExpenseRate();
    rate.setApplicantOffice(applicantOffice);
    rate.setApplicantDepartment(applicantDepartment);
    rate.setManagementExpenseRate(new BigDecimal(managementRate));
    rate.setFinanceExpenseRate(new BigDecimal("0.020000"));
    rate.setSalesExpenseRate(new BigDecimal("0.030000"));
    rate.setOemExpenseRate(new BigDecimal("0.990000"));
    return rate;
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        mock(QualityLossRateMapper.class));
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        mock(CmsCostEffectiveSourceEnsureService.class),
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        qualityMapper);
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      CmsCostEffectiveSourceEnsureService ensureService,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        ensureService,
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        mock(QualityLossRateMapper.class));
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      CmsCostEffectiveSourceEnsureService ensureService,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        ensureService,
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        qualityMapper,
        mock(CostRunCacheLookupService.class));
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper,
      CostRunCacheLookupService lookup) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        mock(CmsCostEffectiveSourceEnsureService.class),
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        qualityMapper,
        lookup);
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      CmsCostEffectiveSourceEnsureService ensureService,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper,
      CostRunCacheLookupService lookup) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        ensureService,
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        qualityMapper,
        lookup,
        mock(ThreeExpenseRateMapper.class));
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper,
      CostRunCacheLookupService lookup,
      ThreeExpenseRateMapper threeExpenseRateMapper) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        mock(CmsCostEffectiveSourceEnsureService.class),
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        qualityMapper,
        lookup,
        threeExpenseRateMapper);
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      CmsCostEffectiveSourceEnsureService ensureService,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper,
      CostRunCacheLookupService lookup,
      ThreeExpenseRateMapper threeExpenseRateMapper) {
    return buildForCalculation(
        formMapper,
        formItemMapper,
        effectiveMapper,
        ensureService,
        auxMapper,
        partMapper,
        masterMapper,
        rawMapper,
        bomMapper,
        qualityMapper,
        lookup,
        threeExpenseRateMapper,
        mock(DepartmentFundRateMapper.class));
  }

  private CostRunCostItemServiceImpl buildForCalculation(
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper,
      CmsCostSourceEffectiveMapper effectiveMapper,
      CmsCostEffectiveSourceEnsureService ensureService,
      AuxCostItemMapper auxMapper,
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      MaterialMasterRawMapper rawMapper,
      BomRawHierarchyMapper bomMapper,
      QualityLossRateMapper qualityMapper,
      CostRunCacheLookupService lookup,
      ThreeExpenseRateMapper threeExpenseRateMapper,
      DepartmentFundRateMapper departmentFundRateMapper) {
    // 费用专项场景显式提供标准品，避免用过去的缺资料默认值掩盖报价缺项。
    when(rawMapper.selectActiveProductAttr(anyString(), anyString())).thenReturn("101");
    when(lookup.findProductPropertyCoefficient(eq("标准品"), any(), any())).thenReturn(BigDecimal.ONE);
    org.mockito.Mockito.doCallRealMethod().when(effectiveMapper).selectSalarySources(
        org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyString(),
        org.mockito.ArgumentMatchers.anyCollection());
    return new CostRunCostItemServiceImpl(
        mock(CostRunCostItemMapper.class),
        formMapper,
        formItemMapper,
        effectiveMapper,
        departmentFundRateMapper,
        auxMapper,
        partMapper,
        qualityMapper,
        mock(ManufactureRateMapper.class),
        threeExpenseRateMapper,
        mock(OtherExpenseRateMapper.class),
        masterMapper,
        rawMapper,
        bomMapper,
        lookup);
  }

  /** T11 单测专用：只关心 part / master / oaForm* 4 个 mapper，其余 mock 兜底 */
  private CostRunCostItemServiceImpl buildWith(
      CostRunPartItemMapper partMapper,
      MaterialMasterMapper masterMapper,
      OaFormMapper formMapper,
      OaFormItemMapper formItemMapper) {
    return new CostRunCostItemServiceImpl(
        mock(CostRunCostItemMapper.class),
        formMapper,
        formItemMapper,
        mock(CmsCostSourceEffectiveMapper.class),
        mock(DepartmentFundRateMapper.class),
        mock(AuxCostItemMapper.class),
        partMapper,
        mock(QualityLossRateMapper.class),
        mock(ManufactureRateMapper.class),
        mock(ThreeExpenseRateMapper.class),
        mock(OtherExpenseRateMapper.class),
        masterMapper,
        mock(com.sanhua.marketingcost.mapper.MaterialMasterRawMapper.class),
        mock(com.sanhua.marketingcost.mapper.BomRawHierarchyMapper.class),
        mock(CostRunCacheLookupService.class));
  }
}
