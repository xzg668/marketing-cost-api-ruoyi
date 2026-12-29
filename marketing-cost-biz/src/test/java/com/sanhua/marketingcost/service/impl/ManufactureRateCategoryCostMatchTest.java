package com.sanhua.marketingcost.service.impl;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.CostRunCostItemDto;
import com.sanhua.marketingcost.entity.ManufactureRate;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.CostRunCostItemMapper;
import com.sanhua.marketingcost.mapper.CostRunPartItemMapper;
import com.sanhua.marketingcost.mapper.DepartmentFundRateMapper;
import com.sanhua.marketingcost.mapper.ManufactureRateMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.OtherExpenseRateMapper;
import com.sanhua.marketingcost.mapper.QualityLossRateMapper;
import com.sanhua.marketingcost.mapper.ThreeExpenseRateMapper;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCharge;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry;
import java.math.BigDecimal;
import java.time.Year;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

class ManufactureRateCategoryCostMatchTest {
  private final PlateVacuumPower power = mock(PlateVacuumPower.class);

  @org.junit.jupiter.api.BeforeEach
  void noVacuumChargeForRateFixtures() {
    var exempt = new PlateVacuumEntry(18L, "S60BH-126HZ-04", false, null);
    var charge = PlateVacuumCharge.calculate(exempt, 2026, null, null);
    when(power.inspect(any())).thenAnswer(invocation ->
        new PlateVacuumPower.Input(invocation.getArgument(0), charge, null));
  }

  @Test
  void addsApprovedPlateElectricityOnceToMaterialWithOriginalModelAndCostingYear() {
    var rates = mock(ManufactureRateMapper.class);
    var model = "S60BH-126HZ-04";
    var query = new PlateVacuumPower.Query(model, 2026);
    var entry = new PlateVacuumEntry(18L, model, true, 240);
    var charge = PlateVacuumCharge.calculate(entry, 2026, new BigDecimal("2232.7"), new BigDecimal("0.55"));
    when(power.inspect(query)).thenReturn(new PlateVacuumPower.Input(query, charge, null));
    var costs = calculate(rates, null, "板换事业部", List.of());
    var adopted = calculate(rates, null, "板换事业部", List.of(), null, model, "1053100052698");
    assertThat(adopted).filteredOn(c -> PlateVacuumPower.CODE.equals(c.getCostCode())).singleElement()
        .satisfies(row -> assertThat(row.getCostName()).isEqualTo(model + "真空炉用电"));
    assertThat(costs).filteredOn(c -> PlateVacuumPower.CODE.equals(c.getCostCode())).singleElement()
        .satisfies(row -> {
          assertThat(row.getCostName()).isEqualTo(model + "真空炉用电");
          assertThat(row.getAmount()).isEqualByComparingTo("5.3724");
          assertThat(row.getSourceId()).isEqualTo(18L);
          assertThat(row.getComposition().note()).contains("2026", "2232.7", "240", "0.55", "1.05", "5.3724");
        });
    assertThat(costs).filteredOn(c -> "MATERIAL".equals(c.getCostCode())).singleElement()
        .satisfies(row -> assertThat(row.getAmount()).isEqualByComparingTo("5.3724"));
    var exempt = PlateVacuumCharge.calculate(new PlateVacuumEntry(18L, model, false, null), 2026, null, null);
    when(power.inspect(query)).thenReturn(new PlateVacuumPower.Input(query, exempt, null));
    var waived = calculate(rates, null, "板换事业部", List.of());
    assertThat(waived).noneMatch(c -> PlateVacuumPower.CODE.equals(c.getCostCode()));
    assertThat(waived).filteredOn(c -> "MATERIAL".equals(c.getCostCode())).singleElement()
        .satisfies(row -> assertThat(row.getAmount()).isZero());
  }

  static {
    TableInfoHelper.initTableInfo(
        new MapperBuilderAssistant(new MybatisConfiguration(), ""), ManufactureRate.class);
  }

  @Test
  @DisplayName("制造费用率核算：板换J生产分类命中J系列12%配置")
  void matchesFinishedProductCategoryPrefix() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    ManufactureRate categoryRate = manufactureRate("0.120000");
    when(rateMapper.selectOne(any())).thenReturn(null, null, null, categoryRate);

    List<CostRunCostItemDto> items =
        calculate(rateMapper, raw("J11AH-18L-02", "J11"));

    CostRunCostItemDto manufacture = findManufacture(items);
    assertThat(manufacture.getRate()).isEqualByComparingTo("0.120000");
    assertThat(manufacture.getRemark()).isNull();
  }

  @Test
  void plateWithoutCategoryPrefixUsesConfiguredSeriesFromTheFinishedU9Model() {
    var rates = seriesRates();
    for (var example : Map.of("J65AH-52HY-02", "0.12", "S338AL-110H-01", "0.16",
        "  ab23C-01 ", "0.073", "H88", "0").entrySet()) {
      var fee = findManufacture(calculate(rates, raw(example.getKey(), "锦欣板换其他")));
      assertThat(fee.getRate()).as(example.getKey()).isEqualByComparingTo(example.getValue());
      assertThat(fee.getRemark()).contains("U9", example.getKey().trim(), "系列");
    }
    assertThat(findManufacture(calculate(rates, raw("J65AH-52HY-02", null))).getRate())
        .isEqualByComparingTo("0.12");
  }

  @Test
  void seriesDoesNotOverrideNamedCategoryOrCrossDivisionsOrGuessMissingRates() {
    var rates = seriesRates();
    assertThat(findManufacture(calculate(rates, raw("S338AL-110H-01", "J60以上"))).getRate())
        .isEqualByComparingTo("0.12");
    for (var other : List.of(raw("J65AH-52HY-02", "其他", "电子产品事业部"),
        raw("J65AH-52HY-02", "X11"), raw("65J", null), raw(null, "其他"))) {
      assertThat(findManufacture(calculate(rates, other)).getRate()).isNull();
    }
    var missing = findManufacture(calculate(rates, raw("E33A", "锦欣板换其他")));
    assertThat(missing.getRate()).isNull();
    assertThat(missing.getRemark()).contains("E33A", "E系列");
  }

  private static ManufactureRateMapper seriesRates() {
    var configured = Map.of("板换事业部::J", "0.12", "板换事业部::S", "0.16",
        "板换事业部::AB", "0.073", "板换事业部::H", "0", "电子产品事业部::J", "0.24");
    var rates = mock(ManufactureRateMapper.class);
    when(rates.selectOne(any())).thenAnswer(invocation -> {
      AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
      query.getSqlSegment();
      var values = query.getParamNameValuePairs().values();
      if (!values.contains("DIVISION_CATEGORY_PREFIX")) return null;
      return configured.entrySet().stream().filter(row -> values.contains(row.getKey()))
          .map(row -> manufactureRate(row.getValue())).findFirst().orElse(null);
    });
    return rates;
  }

  @Test
  @DisplayName("制造费用率核算：S6C具体型号15%优先于S系列16%")
  void exactModelWinsBeforeCategoryPrefix() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    ManufactureRate modelRate = manufactureRate("0.150000");
    when(rateMapper.selectOne(any()))
        .thenAnswer(
            invocation -> {
              AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
              query.getSqlSegment();
              return query.getParamNameValuePairs().containsValue("板换事业部::S6CH-34H-16")
                  ? modelRate
                  : null;
            });

    List<CostRunCostItemDto> items =
        calculate(rateMapper, raw("S6CH-34H-16", "S6"));

    CostRunCostItemDto manufacture = findManufacture(items);
    assertThat(manufacture.getRate()).isEqualByComparingTo("0.150000");
  }

  @Test
  @DisplayName("制造费用率核算：相同型号不能跨事业部命中")
  void sameModelDoesNotCrossDivision() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    ManufactureRate electronicRate = manufactureRate("0.120000");
    when(rateMapper.selectOne(any()))
        .thenAnswer(
            invocation -> {
              AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
              query.getSqlSegment();
              return query.getParamNameValuePairs()
                      .containsValue("电子产品事业部::FQ-A20110-000001")
                  ? electronicRate
                  : null;
            });

    CostRunCostItemDto electronic =
        findManufacture(
            calculate(
                rateMapper,
                raw("FQ-A20110-000001", "FQ", "电子产品事业部")));
    CostRunCostItemDto coil =
        findManufacture(
            calculate(rateMapper, raw("FQ-A20110-000001", "FQ", "线圈事业部")));

    assertThat(electronic.getRate()).isEqualByComparingTo("0.120000");
    assertThat(coil.getRate()).isNull();
    assertThat(coil.getRemark()).contains("线圈事业部/FQ-A20110-000001 无型号级配置");
  }

  private List<CostRunCostItemDto> calculate(
      ManufactureRateMapper rateMapper, MaterialMasterRaw raw) {
    return calculate(rateMapper, raw, null);
  }

  @Test
  @DisplayName("制造费用率核算：成品料品档案不存在时按OA事业部匹配年度和业务单元费率")
  void missingMaterialMasterUsesOaDivision() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    stubDivisionRate(rateMapper, "电子产品事业部", "0.150000");

    CostRunCostItemDto manufacture =
        findManufacture(calculate(rateMapper, null, " 电子产品事业部 "));

    assertThat(manufacture.getRate()).isEqualByComparingTo("0.150000");
    assertThat(manufacture.getRemark()).contains("OA事业部", "电子产品事业部");
  }

  @Test
  @DisplayName("制造费用率核算：有料号级配置时仍优先于OA事业部")
  void materialCodeRateWinsBeforeOaDivision() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    when(rateMapper.selectOne(any())).thenAnswer(invocation -> {
      AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
      query.getSqlSegment();
      assertThat(query.getParamNameValuePairs().values()).doesNotContain("电子产品事业部");
      return manufactureRate("0.200000");
    });

    assertThat(findManufacture(calculate(rateMapper, null, "电子产品事业部")).getRate())
        .isEqualByComparingTo("0.200000");
  }

  @Test
  @DisplayName("制造费用率核算：已有料品档案时保留主档事业部优先级")
  void existingMaterialMasterKeepsItsDivision() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    stubDivisionRate(rateMapper, "板换事业部", "0.180000");

    CostRunCostItemDto manufacture =
        findManufacture(calculate(rateMapper, raw("J11AH", "J11"), "电子产品事业部"));

    assertThat(manufacture.getRate()).isEqualByComparingTo("0.180000");
    assertThat(manufacture.getRemark()).isNull();
  }

  @Test
  @DisplayName("制造费用率核算：主档存在但费率未配置或事业部为空时不能改用OA掩盖缺失")
  void existingMaterialMasterDoesNotFallBackOnRateMiss() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    stubDivisionRate(rateMapper, "电子产品事业部", "0.150000");

    for (String masterDivision : new String[] {"板换事业部", null}) {
      CostRunCostItemDto manufacture = findManufacture(calculate(
          rateMapper, raw("J11AH", "J11", masterDivision), "电子产品事业部"));
      assertThat(manufacture.getRate()).isNull();
      assertThat(manufacture.getRemark()).contains("制造费用率未命中");
    }
  }

  @Test
  @DisplayName("制造费用率核算：无主档且OA事业部为空时给出明确原因")
  void missingMaterialAndOaDivisionRemainMissing() {
    CostRunCostItemDto manufacture = findManufacture(
        calculate(mock(ManufactureRateMapper.class), null, "  "));

    assertThat(manufacture.getRate()).isNull();
    assertThat(manufacture.getRemark()).contains("OA事业部为空");
  }

  @Test
  @DisplayName("制造费用率核算：OA事业部未配置费率时保留缺失并说明匹配维度")
  void unconfiguredOaDivisionRemainsMissing() {
    CostRunCostItemDto manufacture = findManufacture(
        calculate(mock(ManufactureRateMapper.class), null, "电子产品事业部"));

    assertThat(manufacture.getRate()).isNull();
    assertThat(manufacture.getRemark())
        .contains("OA事业部 电子产品事业部 无事业部级配置", "businessUnitType=COMMERCIAL");
  }

  @Test
  @DisplayName("制造费用率核算：OA事业部有效零费率保留为零")
  void zeroOaDivisionRateIsValid() {
    ManufactureRateMapper rateMapper = mock(ManufactureRateMapper.class);
    stubDivisionRate(rateMapper, "电子产品事业部", "0.000000");

    assertThat(findManufacture(calculate(rateMapper, null, "电子产品事业部")).getRate())
        .isEqualByComparingTo("0.000000");
  }

  @Test
  void modelOnlyUsesTheOnlyActiveMasterInItsOrganizationAndDivisionForManufacture() {
    var master = raw("S60BH-126HZ-04", "S60");
    master.setMaterialCode("1053100052698");
    master.setOrganizationCode("PLATE");
    var rates = mock(ManufactureRateMapper.class);
    when(rates.selectOne(any())).thenAnswer(invocation -> {
      AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
      query.getSqlSegment();
      return query.getParamNameValuePairs().containsValue("板换事业部::S") ? manufactureRate("0.16") : null;
    });
    var rows = List.of(master);
    var amount = findManufacture(calculate(rates, null, "板换事业部", rows));
    assertThat(amount.getRate()).isEqualByComparingTo("0.16");
    assertThat(amount.getRemark()).contains("1053100052698", "S60BH-126HZ-04");
    assertThat(findManufacture(calculate(rates, null, "电子产品事业部", rows)).getRate()).isNull();
    assertThat(findManufacture(calculate(rates, null, null, rows)).getRate()).isNull();
    assertThat(findManufacture(calculate(rates, null, "板换事业部", rows, "S60BH-126HZ-04", null)).getRate())
        .isEqualByComparingTo("0.16");
    var realCode = raw("OTHER", "J60");
    realCode.setMaterialCode("S60BH-126HZ-04");
    assertThat(findManufacture(calculate(rates, realCode, "板换事业部", rows, "S60BH-126HZ-04",
        "S60BH-126HZ-04")).getRate()).isNull();
    var second = raw("S60BH-126HZ-04", "J60", "电子产品事业部");
    second.setOrganizationCode("PLATE");
    assertThat(findManufacture(calculate(rates, null, "板换事业部", List.of(master, second))).getRate()).isNull();
    master.setOrganizationCode("COMMERCIAL");
    assertThat(findManufacture(calculate(rates, null, "板换事业部", rows)).getRate()).isNull();
    master.setOrganizationCode("PLATE");
    master.setMaterialModel("S60BH-126HZ-04A");
    assertThat(findManufacture(calculate(rates, null, "板换事业部", rows)).getRate()).isNull();
  }

  @Test
  void modelOnlyRetainsMaterialCodeAndExactModelPriorityAndExistingOaFallback() {
    var master = raw("S60BH-126HZ-04", "S60");
    master.setMaterialCode("1053100052698");
    master.setOrganizationCode("PLATE");
    for (var target : List.of("1053100052698", "板换事业部::S60BH-126HZ-04")) {
      var rates = mock(ManufactureRateMapper.class);
      when(rates.selectOne(any())).thenAnswer(invocation -> {
        AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
        query.getSqlSegment();
        var keys = query.getParamNameValuePairs().values();
        if (keys.contains(target)) return manufactureRate("0.15");
        return keys.contains("板换事业部::S") ? manufactureRate("0.16") : null;
      });
      assertThat(findManufacture(calculate(rates, null, "板换事业部", List.of(master))).getRate())
          .isEqualByComparingTo("0.15");
    }
    var fallback = mock(ManufactureRateMapper.class);
    stubDivisionRate(fallback, "板换事业部", "0");
    assertThat(findManufacture(calculate(fallback, null, "板换事业部", List.of())).getRate()).isZero();
  }

  private static void stubDivisionRate(
      ManufactureRateMapper rateMapper, String division, String value) {
    when(rateMapper.selectOne(any())).thenAnswer(invocation -> {
      AbstractWrapper<ManufactureRate, ?, ?> query = invocation.getArgument(0);
      query.getSqlSegment();
      var parameters = query.getParamNameValuePairs().values();
      assertThat(parameters).contains(Year.now().getValue(), "COMMERCIAL");
      return parameters.contains("DIVISION") && parameters.contains(division)
          ? manufactureRate(value) : null;
    });
  }

  private List<CostRunCostItemDto> calculate(
      ManufactureRateMapper rateMapper, MaterialMasterRaw raw, String oaDivision) {
    return calculate(rateMapper, raw, oaDivision, null);
  }

  private List<CostRunCostItemDto> calculate(ManufactureRateMapper rateMapper, MaterialMasterRaw raw,
      String oaDivision, List<MaterialMasterRaw> byModel) {
    return calculate(rateMapper, raw, oaDivision, byModel, null, "S60BH-126HZ-04");
  }

  private List<CostRunCostItemDto> calculate(ManufactureRateMapper rateMapper, MaterialMasterRaw raw,
      String oaDivision, List<MaterialMasterRaw> byModel, String inputCode, String inputModel) {
    return calculate(rateMapper, raw, oaDivision, byModel, inputCode, inputModel, null);
  }

  private List<CostRunCostItemDto> calculate(ManufactureRateMapper rateMapper, MaterialMasterRaw raw,
      String oaDivision, List<MaterialMasterRaw> byModel, String inputCode, String inputModel, String adoptedCode) {
    OaFormMapper formMapper = mock(OaFormMapper.class);
    OaFormItemMapper formItemMapper = mock(OaFormItemMapper.class);
    MaterialMasterRawMapper rawMapper = mock(MaterialMasterRawMapper.class);
    OaForm form = new OaForm();
    form.setId(1L);
    form.setOaNo("OA-MFR-CATEGORY");
    form.setBusinessUnitType("COMMERCIAL");
    form.setSourceBusinessDivision(oaDivision);
    String materialCode = raw == null ? "FINISHED-PLATE" : raw.getMaterialCode();
    OaFormItem item = new OaFormItem();
    item.setOaFormId(1L);
    if (byModel == null) {
      item.setMaterialNo(materialCode);
    } else {
      item.setSunlModel(inputModel);
      item.setMaterialNo(inputCode);
      materialCode = inputCode == null ? "MODEL:" + inputModel : inputCode;
      if (adoptedCode != null) materialCode = adoptedCode;
      when(rawMapper.selectManufactureModels(any())).thenReturn(byModel);
    }
    item.setBusinessUnitType("COMMERCIAL");
    when(formMapper.selectOne(any())).thenReturn(form);
    when(formItemMapper.selectList(any())).thenReturn(List.of(item));
    String org = byModel == null ? "COMMERCIAL" : "PLATE";
    when(rawMapper.selectByLatestBatchAndCodes(any(), any(), eq(org)))
        .thenReturn(raw == null ? List.of() : List.of(raw));

    var lookup = mock(CostRunCacheLookupService.class);
    var property = new com.sanhua.marketingcost.entity.ProductProperty();
    property.setProductAttr("标准品");
    property.setCoefficient(BigDecimal.ONE);
    when(lookup.findProductProperty(eq(materialCode), any(), eq("COMMERCIAL"))).thenReturn(property);
    CostRunCostItemServiceImpl service =
        new CostRunCostItemServiceImpl(
            mock(CostRunCostItemMapper.class),
            formMapper,
            formItemMapper,
            mock(CmsCostSourceEffectiveMapper.class),
            mock(DepartmentFundRateMapper.class),
            mock(AuxCostItemMapper.class),
            mock(CostRunPartItemMapper.class),
            mock(QualityLossRateMapper.class),
            rateMapper,
            mock(ThreeExpenseRateMapper.class),
            mock(OtherExpenseRateMapper.class),
            mock(MaterialMasterMapper.class),
            rawMapper,
            mock(BomRawHierarchyMapper.class),
            lookup);
    ReflectionTestUtils.setField(service, "vacuumPower", power);
    CostRunContext context =
        CostRunContext.quote(
            form.getOaNo(), 1L, materialCode, null, null, "COMMERCIAL", "2026-08", "TEST");
    context.setPriceOrgCode(byModel == null ? "210" : "220");
    context.setMaterialOrganizationCode(org);
    return service.listByMaterialCodes(
        form.getOaNo(),
        materialCode,
        Set.of(materialCode),
        context,
        List.of(),
        false,
        ignored -> {});
  }

  private static MaterialMasterRaw raw(String model, String productionCategory) {
    return raw(model, productionCategory, "板换事业部");
  }

  private static MaterialMasterRaw raw(
      String model, String productionCategory, String productionDivision) {
    MaterialMasterRaw raw = new MaterialMasterRaw();
    raw.setMaterialCode("FINISHED-PLATE");
    raw.setMaterialModel(model);
    raw.setMaterialName("钎焊板式换热器");
    raw.setProductionDivision(productionDivision);
    raw.setProductionCategory(productionCategory);
    return raw;
  }

  private static ManufactureRate manufactureRate(String value) {
    ManufactureRate rate = new ManufactureRate();
    rate.setId(1L);
    rate.setFeeRate(new BigDecimal(value));
    return rate;
  }

  private static CostRunCostItemDto findManufacture(List<CostRunCostItemDto> items) {
    return items.stream()
        .filter(item -> "MANUFACTURE".equals(item.getCostCode()))
        .findFirst()
        .orElseThrow();
  }
}
