package com.sanhua.marketingcost.service.reprice;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static com.sanhua.marketingcost.service.reprice.CostRunFeeSourcesIntegrationTest.insert;

import com.sanhua.marketingcost.dto.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.*;
import com.sanhua.marketingcost.service.costing.*;
import com.sanhua.marketingcost.service.impl.*;
import java.math.BigDecimal;
import java.time.Year;
import java.util.*;
import org.junit.jupiter.api.*;
import org.mybatis.spring.SqlSessionTemplate;

/** Actual original fee algorithm consumes the prepared database facts; no cost/approval writes. */
@Tag("integration")
class CostRunPublicInputPreparationIntegrationTest {
  static SqlSessionTemplate sql;
  static CostRunCostItemServiceImpl costing;
  static CostRunCacheLookupService cache;
  static CostRunPublicInputPreparation preparation;
  static EffectiveTechnicalDataQueryService technical;
  static OaFormMapper forms;
  static OaFormItemMapper items;
  static int year;

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "标准品,0,,标准品,1", "非标品,0.05,,非标品,1.05", "标准品,0.12,20,标准品,1.12",
      "非标品,0.12,9.999999,非标品,1.12", "非标品,0.12,10,标准品,1",
      "非标品,0.12,10.01,标准品,1", "定制品,0.05,100,定制品,1.05", "OEM,0.06,10,OEM,1.06"})
  void finishedToBarePropertyMatchesInSingleAndPreparedBatch(
      String attribute, String uplift, String usage, String effectiveAttribute, String coefficient) {
    var f=fixture();String bare=f.product()+"-BARE";
    var jdbc=CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL, bare_code=? WHERE material_code=? AND organization_code='COMMERCIAL'",bare,f.product());
    insert("lp_product_property",Map.of("property_year",year,"business_unit_type","COMMERCIAL",
        "product_code",bare,"product_attr",attribute));
    jdbc.update("UPDATE lp_product_property SET estimated_annual_usage_wan=? WHERE product_code=?",usage,bare);
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND product_attr=? AND business_unit_type='COMMERCIAL'",year,attribute);
    insert("lp_product_property_rule",Map.of("property_year",year,"product_attr",attribute,
        "business_unit_type","COMMERCIAL","uplift_rate",uplift));
    insert("lp_quality_loss_rate",Map.of("rate_year",year,"bare_product_code",bare,
        "business_unit_type","COMMERCIAL","loss_rate","0.01"));
    var requests=requests(f,2);var single=calculate(requests.getFirst().context());
    var adjusted=single.stream().filter(x->"ADJUSTED_MANUFACTURE_COST".equals(x.getCostCode())).findFirst().orElseThrow();
    assertThat(adjusted.getRate()).isEqualByComparingTo(coefficient);
    assertThat(adjusted.getRemark()).contains("；属性="+effectiveAttribute+"；","属性匹配料号="+bare);
    if (!attribute.equals(effectiveAttribute)) {
      assertThat(adjusted.getRemark()).contains("原属性=非标品", "预计年用量（万只）="+usage);
    }
    preparation.prepare(requests);
    for(var request:requests) {
      var batch=calculate(request.context());
      var row=batch.stream().filter(x->"ADJUSTED_MANUFACTURE_COST".equals(x.getCostCode())).findFirst().orElseThrow();
      assertThat(row.getRate()).isEqualByComparingTo(coefficient);
      assertThat(row.getRemark()).isEqualTo(adjusted.getRemark());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "BARE,5,非标品,1.05", "FINISHED,5,非标品,1.05", "FINISHED,10,标准品,1",
      "FINISHED,12,标准品,1", "MODEL,9.99,非标品,1.05", "MODEL,10,标准品,1",
      "MODEL,10.01,标准品,1", "NO_BARE,5,非标品,1.05"})
  void propertyFallbackUsesFirstHitAndItsOwnUsageInSingleAndPreparedCosts(
      String source, String usage, String category, String rate) {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL WHERE material_code=?", f.product());
    String bare = f.product() + "-B", model = f.product() + "-M";
    if (!"NO_BARE".equals(source)) {
      jdbc.update("UPDATE lp_material_master_raw SET bare_code=? WHERE material_code=?", bare, f.product());
      insert("lp_quality_loss_rate", Map.of("rate_year",year,"bare_product_code",bare,
          "business_unit_type","COMMERCIAL","loss_rate","0.01"));
    }
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND business_unit_type='COMMERCIAL' AND product_attr IN ('标准品','非标品')", year);
    for (String attr : List.of("标准品", "非标品")) {
      insert("lp_product_property_rule", Map.of("property_year",year,"product_attr",attr,
          "business_unit_type","COMMERCIAL","uplift_rate","标准品".equals(attr) ? "0" : "0.05"));
    }
    boolean byModel = "MODEL".equals(source) || "NO_BARE".equals(source);
    String selected = byModel ? f.product()+"-OTHER" : "BARE".equals(source) ? bare : f.product();
    insert("lp_product_property", Map.of("property_year",year,"business_unit_type","COMMERCIAL",
        "product_code",selected,"product_model",model,"product_attr","非标品","estimated_annual_usage_wan",usage));
    if (!byModel) {
      insert("lp_product_property", Map.of("property_year",year,"business_unit_type","COMMERCIAL",
          "product_code","BARE".equals(source) ? f.product() : f.product()+"-OTHER","product_model",model,"product_attr","标准品"));
    }
    var request = requests(f, 1).getFirst();
    var context = request.context();
    var input = context.getQuotationInput();
    var item = input.item();
    item.setSunlModel(" " + model + " ");
    context.setQuotationInput(new CostRunQuotationInput(input.form(), item));
    var single = adjustment(context);
    assertThat(single.getRate()).isEqualByComparingTo(rate);
    assertThat(single.getRemark()).contains("；属性="+category,
        byModel ? "属性匹配型号="+model : "属性匹配料号="+selected);
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    int before = statements();
    var batch = adjustment(context);
    assertThat(statements()).isEqualTo(before);
    assertThat(batch.getRate()).isEqualByComparingTo(single.getRate());
    assertThat(batch.getRemark()).isEqualTo(single.getRemark());
  }

  @Test void currentU9RowIsSharedAcrossYearsWhileRulesAndFallbackRowsUseTheirOwnYear() {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    String unit = "COMMERCIAL";
    String code = f.product();
    int nextYear = year + 1;
    insert("lp_product_property_rule", Map.of("property_year",nextYear,"product_attr","非标品",
        "business_unit_type",unit,"uplift_rate","0.08"));
    insert("lp_product_property", Map.of("property_year",year,"business_unit_type",unit,
        "product_code",code,"product_attr","非标品","estimated_annual_usage_wan","10"));
    var raw = mapper(MaterialMasterRawMapper.class);
    var current = new ProductPropertyResolver(cache, raw, null, year, unit);
    var next = new ProductPropertyResolver(cache, raw, null, nextYear, unit);
    var now = current.resolve(code, code, unit, null, QuoteItemOem.ORDINARY);
    assertThat(now.attribute()).isEqualTo("标准品");
    assertThat(now.remark()).contains("档案值=102", "年用量达到10万只");
    var byCode = next.resolve(code, code, unit, null, QuoteItemOem.ORDINARY);
    var byModel = next.resolve(null, code, unit, null, QuoteItemOem.ORDINARY);
    assertThat(byCode.remark()).contains("档案值=102", "属性匹配料号=" + code, "规则年度=" + nextYear);
    assertThat(byModel.remark()).contains("档案值=102", "属性匹配型号=" + code, "规则年度=" + nextYear);
    assertThat(byCode.coefficient()).isEqualByComparingTo("1.08");
    assertThat(byModel.coefficient()).isEqualByComparingTo("1.08");
    jdbc.update("UPDATE lp_material_master_raw SET product_attr='101' WHERE material_code=?", code);
    assertThat(next.resolve(code, code, unit, null, QuoteItemOem.ORDINARY).attribute()).isEqualTo("标准品");
    assertThat(next.resolve(null, code, unit, null, QuoteItemOem.ORDINARY).attribute()).isEqualTo("标准品");
  }

  @Test void u9UsesExactActiveProductModelOnlyAfterCodeMissAndChecksAllRowsInBothPaths() {
    var f = fixture();
    var request = requests(f, 1).getFirst();
    var context = request.context();
    var input = context.getQuotationInput();
    var item = input.item();
    String model = f.product() + "-U9";
    item.setSunlModel(" " + model + " ");
    context.setQuotationInput(new CostRunQuotationInput(input.form(), item));
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL, material_model=? WHERE material_code=?", model, f.product());
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND business_unit_type='COMMERCIAL' AND product_attr IN ('标准品','非标品')", year);
    for (String attr : List.of("标准品", "非标品")) {
      insert("lp_product_property_rule", Map.of("property_year",year,"product_attr",attr,
          "business_unit_type","COMMERCIAL","uplift_rate","标准品".equals(attr) ? "0" : "0.05"));
    }
    for (int i=0; i<7; i++) {
      insert("lp_material_master_raw", Map.of("material_code", model+i, "organization_code", i==2 ? "PLATE" : "COMMERCIAL",
          "active_flag", i==3 ? 0 : 1, "main_category_code", i==4 ? "20" : "10",
          "material_model", i==5 ? model+"-suffix" : " "+model+" ", "product_attr", i<2 ? "102" : i==6 ? "999" : "101"));
    }
    var serial = adjustment(context);
    assertThat(serial.getRate()).isEqualByComparingTo("1.05");
    assertThat(serial.getRemark()).contains("属性匹配型号=" + model, "属性=非标品", "U9料品档案");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    int before = statements();
    assertThat(adjustment(context).getRemark()).isEqualTo(serial.getRemark());
    assertThat(statements()).isEqualTo(before);
    context.setPreparedInputs(null);
    jdbc.update("UPDATE lp_material_master_raw SET product_attr='101' WHERE material_code=?", model+"6");
    assertThatThrownBy(() -> adjustment(context)).hasMessageContaining("U9").hasMessageContaining("不一致");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    assertThatThrownBy(() -> adjustment(context)).hasMessageContaining("不一致");
    context.setPreparedInputs(null);
    jdbc.update("UPDATE lp_material_master_raw SET product_attr='101' WHERE material_code=?", f.product());
    var direct = adjustment(context);
    assertThat(direct.getRate()).isEqualByComparingTo("1");
    assertThat(direct.getRemark()).contains("属性匹配料号=" + f.product(), "属性=标准品");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    assertThat(adjustment(context).getRemark()).isEqualTo(direct.getRemark());
  }

  @Test void duplicateImportedModelOnlyBlocksWhenU9CannotClassify() {
    var f = fixture();
    String model = f.product() + "-DUP";
    var request = requests(f, 1).getFirst();
    var context = request.context();
    var input = context.getQuotationInput();
    var item = input.item();
    item.setSunlModel(model);
    context.setQuotationInput(new CostRunQuotationInput(input.form(), item));
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET bare_code=? WHERE material_code=?", f.product()+"-B", f.product());
    insert("lp_quality_loss_rate", Map.of("rate_year",year,"bare_product_code",f.product()+"-B",
        "business_unit_type","COMMERCIAL","loss_rate","0.01"));
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND business_unit_type='COMMERCIAL' AND product_attr IN ('标准品','非标品')", year);
    for (String attr : List.of("标准品", "非标品")) {
      insert("lp_product_property_rule", Map.of("property_year",year,"product_attr",attr,
          "business_unit_type","COMMERCIAL","uplift_rate","标准品".equals(attr) ? "0" : "0.05"));
      insert("lp_product_property", Map.of("property_year", year, "business_unit_type", "COMMERCIAL",
          "product_code",model+attr, "product_model",model, "product_attr",attr));
    }
    assertThat(adjustment(context).getRemark()).contains("U9料品档案", "属性=非标品");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    assertThat(adjustment(context).getRemark()).contains("U9料品档案", "属性=非标品");
    context.setPreparedInputs(null);
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL WHERE material_code=?", f.product());
    assertThatThrownBy(() -> adjustment(context)).hasMessageContaining("系数不一致");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    assertThatThrownBy(() -> adjustment(context)).hasMessageContaining("系数不一致");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.CsvSource({
      "102,9.999999,TEN_THOUSAND_PIECES,9.99,,非标品,1.05",
      "102,10,TEN_THOUSAND_PIECES,1,,标准品,1",
      "102,99999,PIECES,6,,非标品,1.05",
      "102,100000,PIECES,1,,标准品,1",
      "102,6,TEN_THOUSAND_PIECES,6,,非标品,1.05",
      "102,100000,UNKNOWN,6,,非标品,1.05",
      "102,1,TEN_THOUSAND_PIECES,10,,标准品,1",
      "101,1,TEN_THOUSAND_PIECES,1,,标准品,1",
      "101,100,TEN_THOUSAND_PIECES,100,非标品,非标品,1.05",
      "102,1,PIECES,1,标准品,标准品,1",
      ",100000,PIECES,1,,标准品,1"})
  void annualUsageAndForcedModelsHaveEqualSingleAndFrozenBatchResults(String raw, String volume, String unit,
      String imported, String forced, String attr, String rate) {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=? WHERE material_code=?", raw, f.product());
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND business_unit_type='COMMERCIAL' AND product_attr='标准品'", year);
    insert("lp_product_property_rule", Map.of("property_year",year, "product_attr","标准品",
        "business_unit_type","COMMERCIAL","uplift_rate","0"));
    insert("lp_product_property", Map.of("property_year",year, "business_unit_type","COMMERCIAL",
        "product_code",f.product(), "product_attr","非标品", "estimated_annual_usage_wan",imported));
    String model = f.product().toLowerCase(java.util.Locale.ROOT);
    String key = com.sanhua.marketingcost.dto.CostRunFeeQuery.PropertyContext.modelKey(model);
    if (forced != null) insert("lp_special_model_property", Map.of("business_unit_type","COMMERCIAL",
        "product_model",model, "model_key",key, "product_attr",forced));
    insert("lp_special_model_property", Map.of("business_unit_type","HOUSEHOLD",
        "product_model",model, "model_key",key, "product_attr","标准品".equals(attr) ? "非标品" : "标准品"));
    var requests = requests(f, 2);
    try {
      for (int i = 0; i < 2; i++) {
        var ctx = requests.get(i).context();
        var input = ctx.getQuotationInput();
        var item = input.item();
        item.setSunlModel(" " + model + " ");
        item.setAnnualVolume(new BigDecimal(i == 0 ? volume : "1"));
        ctx.setQuotationInput(new CostRunQuotationInput(input.form(), item));
        insert("oa_form_item", Map.of("id",item.getId(),"annual_volume",item.getAnnualVolume()));
        insert("lp_oa_form_item_extra_field", Map.of("oa_form_item_id",item.getId(),"field_code","ANNUAL_VOLUME_UNIT","field_value",unit));
      }
      var single = requests.stream().map(r -> adjustment(r.context())).toList();
      assertThat(single.getFirst().getRate()).isEqualByComparingTo(rate);
      assertThat(single.getFirst().getRemark()).contains("；属性=" + attr + "；",
          forced != null ? "财务特殊型号" : raw == null ? "lp_product_property" : "U9料品档案");
      if (forced != null) assertThat(single.getFirst().getRemark()).doesNotContain("年用量");
      if ("102".equals(raw) && forced == null && new BigDecimal(imported).compareTo(BigDecimal.TEN) < 0)
        assertThat(single.getLast().getRate()).isEqualByComparingTo("1.05");
      var frozen = preparation.prepare(requests);
      jdbc.update("UPDATE oa_form_item SET annual_volume=999999 WHERE id IN (1000,1001)");
      jdbc.update("DELETE FROM lp_special_model_property WHERE model_key=?", key);
      int before = statements();
      for (int i = 0; i < requests.size(); i++) {
        var ctx = requests.get(i).context();
        ctx.setPreparedInputs(frozen.get(i));
        var batch = adjustment(ctx);
        assertThat(batch.getRemark()).isEqualTo(single.get(i).getRemark());
        assertThat(batch.getRate()).isEqualByComparingTo(single.get(i).getRate());
      }
      assertThat(statements()).isEqualTo(before);
    } finally {
      jdbc.update("DELETE FROM lp_oa_form_item_extra_field WHERE oa_form_item_id IN (1000,1001)");
      jdbc.update("DELETE FROM oa_form_item WHERE id IN (1000,1001)");
    }
  }

  private static CostRunCostItemDto adjustment(CostRunContext context) {
    return calculate(context).stream().filter(row -> "ADJUSTED_MANUFACTURE_COST".equals(row.getCostCode()))
        .findFirst().orElseThrow();
  }

  @Test void approvedClassificationUsesTheSameRuleInSingleAndPreparedBatch() {
    var fixture = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET product_attr='OEM' WHERE material_code=?", fixture.product());
    jdbc.update("DELETE FROM lp_product_property WHERE product_code=?", fixture.product());
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND product_attr='非标品' AND business_unit_type='COMMERCIAL'",year);
    insert("lp_product_property_rule",Map.of("property_year",year,"product_attr","非标品","business_unit_type","COMMERCIAL","uplift_rate","0.05"));
    var request = requests(fixture, 1).getFirst();
    var context = request.context();
    var source = new EffectiveTechnicalDataInput.ModuleSource("PROFILE",1L,22L,22L,"approved",true);
    var input = new EffectiveTechnicalDataInput(1L,22L,1,year+"-10","TECH","approved",null,false,false,false,null,null,null,
        List.of(),List.of(),List.of(),null,null,"非标品",List.of(source),List.of());
    when(technical.resolve(context.getOaFormItemId(), year + "-10")).thenReturn(input);
    context.setEffectiveTechnicalData(input);
    var single = calculate(context).stream().filter(row -> "ADJUSTED_MANUFACTURE_COST".equals(row.getCostCode())).findFirst().orElseThrow();
    assertThat(single.getRate()).isEqualByComparingTo("1.05");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    var batched = calculate(context).stream().filter(row -> "ADJUSTED_MANUFACTURE_COST".equals(row.getCostCode())).findFirst().orElseThrow();
    assertThat(batched.getRate()).isEqualByComparingTo(single.getRate());
    assertThat(batched.getRemark()).isEqualTo(single.getRemark()).contains("非标品");
  }

  @Test void plateSeriesFromU9ModelUsesSameConfiguredRateInDirectAndPreparedPricing() {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("""
        UPDATE lp_material_master_raw SET production_division='板换事业部',
            production_category='锦欣板换其他',material_model='J65AH-52HY-02'
        WHERE material_code=?
        """, f.product());
    jdbc.update("UPDATE lp_department_fund_rate SET business_division='板换事业部' WHERE business_division=?", f.division());
    insert("lp_manufacture_rate", Map.of("rate_year", year, "match_level", "DIVISION_CATEGORY_PREFIX",
        "match_key", "板换事业部::J", "business_unit_type", "COMMERCIAL", "fee_rate", "0.12"));
    var request = requests(f, 1).getFirst();
    var context = request.context();
    var direct = manufacture(context);
    assertThat(direct.getRate()).isEqualByComparingTo("0.12");
    assertThat(direct.getRemark()).contains("J65AH-52HY-02", "J系列");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    int before = statements();
    var prepared = manufacture(context);
    assertThat(prepared.getRate()).isEqualByComparingTo(direct.getRate());
    assertThat(prepared.getRemark()).isEqualTo(direct.getRemark());
    assertThat(statements()).isEqualTo(before);
  }

  @Test void manufactureUsesTheSameUniqueU9MasterInDirectAndPreparedPricing() {
    var f = fixture();
    String model = "S60BH-" + UUID.randomUUID();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("UPDATE lp_material_master_raw SET material_model=? WHERE material_code=?", model, f.product());
    insert("lp_manufacture_rate", Map.of("rate_year",year,"match_level","MATERIAL_CODE",
        "match_key",f.product(),"business_unit_type","COMMERCIAL","fee_rate","0.16"));
    var normal = requests(f, 1).getFirst().context();
    var input = normal.getQuotationInput();
    var item = input.item();
    item.setMaterialNo(null);
    item.setSunlModel(model);
    String product = com.sanhua.marketingcost.util.QuoteProductIdentityUtils.resolveCostingCode(item);
    var context = CostRunContext.monthlyReprice(year + "-10", "MRP-MANUFACTURE", "COMMERCIAL",
        normal.getOaNo(), item.getId(), product, null, "客户", "manufacture-model");
    context.setQuotationInput(new CostRunQuotationInput(input.form(), item));
    context.setMaterialOrganizationCode("COMMERCIAL");
    context.setPriceOrgCode("210");
    var request = new CostRunPublicInputPreparation.Request(context, Set.of(product));
    insert("lp_material_master_raw", Map.of("material_code", "OTHER-" + model, "material_model",model,
        "organization_code","PLATE","production_division",f.division(),"active_flag",1));
    var actual = manufacture(context);
    assertThat(actual.getRate()).isEqualByComparingTo("0.16");
    assertThat(actual.getRemark()).contains(f.product(), model);
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    insert("lp_material_master_raw", Map.of("material_code", "SECOND-" + model, "material_model",model,
        "organization_code","COMMERCIAL","production_division","其他事业部","active_flag",1));
    int before = statements();
    assertThat(manufacture(context).getRate()).isEqualByComparingTo("0.16");
    assertThat(statements()).isEqualTo(before);
    context.setPreparedInputs(null);
    assertThat(manufacture(context).getRate()).isEqualByComparingTo("0.15");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    assertThat(manufacture(context).getRate()).isEqualByComparingTo("0.15");
    assertThat(item.getMaterialNo()).isNull();
  }

  private static CostRunCostItemDto manufacture(CostRunContext context) {
    return calculate(context).stream().filter(row -> "MANUFACTURE".equals(row.getCostCode())).findFirst().orElseThrow();
  }

  @Test void modelOnlyQuoteUsesEqualEffectiveCoefficientsAndReportsConflictingOrMissingRows() {
    var fixture = fixture();
    String model = "MP-" + UUID.randomUUID();
    String product = com.sanhua.marketingcost.util.QuoteProductIdentityUtils.resolveCostingCode(null, model, null);
    var normal = requests(fixture, 1).getFirst().context();
    var input = normal.getQuotationInput();
    var item = input.item();
    item.setMaterialNo(null);
    item.setSunlModel(model);
    var context = CostRunContext.monthlyReprice(year + "-10", "MRP-MODEL", "COMMERCIAL",
        normal.getOaNo(), item.getId(), product, null, "客户", "property-model");
    context.setQuotationInput(new CostRunQuotationInput(input.form(), item));
    context.setMaterialOrganizationCode("COMMERCIAL");
    context.setPriceOrgCode("210");
    var request = new CostRunPublicInputPreparation.Request(context, Set.of(product));
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND business_unit_type='COMMERCIAL' AND product_attr IN ('标准品','非标品')",year);
    insert("lp_product_property_rule", Map.of("property_year",year,"product_attr","标准品","business_unit_type","COMMERCIAL","uplift_rate","0"));
    insert("lp_product_property_rule", Map.of("property_year",year,"product_attr","非标品","business_unit_type","COMMERCIAL","uplift_rate","0.05"));
    assertThatThrownBy(() -> calculate(context)).hasMessageContaining("请补录产品属性对照表");
    String bare = fixture.product() + "-BARE";
    insert("lp_material_master_raw", Map.of("material_code", bare, "organization_code", "COMMERCIAL",
        "active_flag", 1, "main_category_code", "11", "material_model", model, "product_attr", "102"));
    var u9 = adjustment(context);
    assertThat(u9.getRate()).isEqualByComparingTo("1.05");
    assertThat(u9.getRemark()).contains("U9料品档案", "属性匹配型号=" + model, "属性=非标品");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    int before = statements();
    assertThat(adjustment(context).getRemark()).isEqualTo(u9.getRemark());
    assertThat(statements()).isEqualTo(before);
    context.setPreparedInputs(null);
    jdbc.update("UPDATE lp_material_master_raw SET active_flag=0 WHERE material_code=?", bare);
    for (var values : List.of(Map.of("property_year",year,"business_unit_type","COMMERCIAL","product_code",model+"-1",
                                  "product_attr","标准品","product_model",model),
                              Map.of("property_year",year,"business_unit_type","COMMERCIAL","product_code",model+"-2",
                                  "product_attr","非标品","product_model",model,"estimated_annual_usage_wan","10"),
                              Map.of("property_year",year-1,"business_unit_type","COMMERCIAL","product_code",model+"-3",
                                  "product_attr","非标品","product_model",model),
                              Map.of("property_year",year,"business_unit_type","HOUSEHOLD","product_code",model+"-4",
                                  "product_attr","非标品","product_model",model))) {
      insert("lp_product_property", Map.copyOf(values));
    }
    var resolved = calculate(context).stream().filter(row -> "ADJUSTED_MANUFACTURE_COST".equals(row.getCostCode())).findFirst().orElseThrow();
    assertThat(resolved.getRate()).isEqualByComparingTo("1");
    assertThat(resolved.getRemark()).contains("属性=标准品", "属性匹配型号=" + model, "匹配记录=2");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    var prepared = calculate(context).stream().filter(row -> "ADJUSTED_MANUFACTURE_COST".equals(row.getCostCode())).findFirst().orElseThrow();
    assertThat(prepared.getRate()).isEqualByComparingTo(resolved.getRate());
    assertThat(prepared.getRemark()).isEqualTo(resolved.getRemark());
    context.setPreparedInputs(null);
    jdbc.update("UPDATE lp_product_property SET estimated_annual_usage_wan=9.99 WHERE product_code=?", model+"-2");
    assertThatThrownBy(() -> calculate(context)).hasMessageContaining("系数不一致").hasMessageContaining("请补录产品属性对照表");
    context.setPreparedInputs(preparation.prepare(List.of(request)).getFirst());
    assertThatThrownBy(() -> calculate(context)).hasMessageContaining("系数不一致").hasMessageContaining("请补录产品属性对照表");
  }

  @BeforeAll static void start() throws Exception {
    CostRunFeeSourcesIntegrationTest.start(); sql = CostRunFeeSourcesIntegrationTest.session;
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    jdbc.execute("CREATE TABLE IF NOT EXISTS oa_form_item (id BIGINT PRIMARY KEY, annual_volume DECIMAL(22,6))");
    jdbc.execute("CREATE TABLE IF NOT EXISTS lp_oa_form_item_extra_field (oa_form_item_id BIGINT, field_code VARCHAR(64), field_value VARCHAR(255))");
    var migration = new org.springframework.core.io.ClassPathResource("db/V427__special_model_product_property.sql");
    jdbc.execute(migration.getContentAsString(java.nio.charset.StandardCharsets.UTF_8).split(";")[0]);
    year = Year.now(com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
    cache = new CostRunCacheLookupServiceImpl(mapper(ManufactureRateMapper.class), mapper(ThreeExpenseRateMapper.class),
        mapper(DepartmentFundRateMapper.class), mapper(OtherExpenseRateMapper.class), mapper(ProductPropertyMapper.class),
        mapper(ProductPropertyRuleMapper.class), mapper(ThreeExpenseDimensionMappingMapper.class));
    forms = mock(OaFormMapper.class); items = mock(OaFormItemMapper.class);
    costing = new CostRunCostItemServiceImpl(mock(CostRunCostItemMapper.class), forms, items,
        CostRunManufacturingSourcesIntegrationTest.salary, mapper(DepartmentFundRateMapper.class),
        CostRunManufacturingSourcesIntegrationTest.auxiliary, mock(CostRunPartItemMapper.class),
        mapper(QualityLossRateMapper.class), mapper(ManufactureRateMapper.class), mapper(ThreeExpenseRateMapper.class),
        mapper(OtherExpenseRateMapper.class), mock(MaterialMasterMapper.class), mapper(MaterialMasterRawMapper.class),
        mapper(BomRawHierarchyMapper.class), cache,
        new CostBusinessRuleProviderImpl(mapper(CostBusinessRuleMapper.class), unit -> year + "-10"));
    technical = mock(EffectiveTechnicalDataQueryService.class);
    preparation = new CostRunPublicInputPreparation(costing, CostRunFeeSourcesIntegrationTest.reader,
        CostRunManufacturingSourcesIntegrationTest.reader, technical,
        new NetLossRateQuery(mapper(MaterialMasterRawMapper.class), mapper(QualityLossRateMapper.class),
            mapper(BomRawHierarchyMapper.class)), unit -> year + "-10", mapper(MaterialMasterRawMapper.class), cache);
  }
  @AfterAll static void stop() { CostRunFeeSourcesIntegrationTest.stop(); }
  @BeforeEach void resetProvider() { reset(technical); clearInvocations(forms, items); }

  @Test void singleAndPreparedCostUseTheBareBodyRateFromTheFinishedProductBom() {
    var fixture = fixture();
    String product = fixture.product();
    String bare = product + "-BARE";
    CostRunFeeSourcesIntegrationTest.jdbc.update(
        "UPDATE lp_material_master_raw SET main_category_code='10' WHERE material_code=?", product);
    for (String child : List.of(bare, product + "-PKG")) {
      insert("lp_bom_raw_hierarchy", Map.of("top_product_code", product, "parent_code", product,
          "material_code", child, "level", 1, "price_org_code", "210", "source_type", "U9",
          "bom_purpose", "主制造", "bom_status", "已核准", "effective_from", "2020-01-01",
          "material_category_1", child.equals(bare) ? "111041064" : "151551519"));
    }
    insert("lp_quality_loss_rate", Map.of("rate_year", year, "bare_product_code", bare,
        "business_unit_type", "COMMERCIAL", "loss_rate", "0.012"));
    var requests = requests(fixture, 2);
    var serial = requests.stream().map(request -> calculate(request.context())).toList();
    assertThat(serial).allSatisfy(rows -> assertThat(rows).filteredOn(row -> "LOSS".equals(row.getCostCode()))
        .singleElement().satisfies(loss -> {
          assertThat(loss.getRate()).isEqualByComparingTo("0.012");
          assertThat(loss.getRemark()).contains(bare);
        }));
    var prepared = preparation.prepare(requests);
    for (int i = 0; i < requests.size(); i++) {
      var context = requests.get(i).context();
      context.setPreparedInputs(prepared.get(i));
      assertThat(calculate(context)).usingRecursiveComparison().isEqualTo(serial.get(i));
    }
  }

  @Test void preparedCompressorKeepsItsOwnRateAndSourceWhenDepartmentOemRateIsAbsent() {
    var f = fixture();
    var requests = requests(f, 2);
    var selections = mock(QuoteItemOemStore.class);
    when(selections.forItem(1000L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.forItem(1001L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.compressorRate(any(), argThat(item -> item.getId() == 1000L), eq(f.product())))
        .thenReturn(new OemCompressorRates.Rate(88L, new BigDecimal("0.04"), 3));
    org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", selections);
    try {
      var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
      jdbc.update("DELETE FROM lp_three_expense_rate WHERE applicant_department=?", f.product() + "0-直销");
      jdbc.update("UPDATE lp_three_expense_rate SET oem_expense_rate=0.12 WHERE applicant_department=?",
          f.product() + "1-直销");
      var single = requests.stream().map(r -> calculate(r.context())).toList();
      var prepared = preparation.prepare(requests);
      doReturn(new OemCompressorRates.Rate(88L, BigDecimal.ZERO, 4))
          .when(selections).compressorRate(any(), any(), any());
      for (int i = 0; i < requests.size(); i++) {
        var context = requests.get(i).context();
        context.setPreparedInputs(prepared.get(i));
        var rows = calculate(context);
        assertThat(rows).usingRecursiveComparison().isEqualTo(single.get(i));
        var sales = rows.stream().filter(r -> "SALES_EXP".equals(r.getCostCode())).findFirst().orElseThrow();
        assertThat(sales.getRate()).isEqualByComparingTo(i == 0 ? "0.04" : "0.12");
        assertThat(sales.getSourceTable()).isEqualTo(i == 0 ? "lp_oem_product_config" : "lp_three_expense_rate");
        if (i == 0) {
          assertThat(sales.getSourceId()).isEqualTo(88L);
          assertThat(sales.getRemark()).contains("压缩机", "（OEM）");
          assertThat(prepared.get(i).resolvedFacts().get("fees").toString()).doesNotContain("ThreeExpenseSelection");
        }
      }
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", null);
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"U9_CODE", "U9_MODEL", "IMPORT", "SPECIAL", "APPROVED"})
  void selectedOemIsAlwaysOneWhileTheSameOrdinaryProductKeepsItsNonstandardRate(String source) {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    var requests = requests(f, 2);
    String model = f.product();
    jdbc.update("UPDATE lp_three_expense_rate SET oem_expense_rate=0.12 WHERE applicant_department=?", model + "0-直销");
    if (!"U9_CODE".equals(source)) {
      jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL WHERE material_code=?", model);
    }
    if ("U9_MODEL".equals(source)) {
      insert("lp_material_master_raw", Map.of("material_code", model + "-BODY", "organization_code", "COMMERCIAL",
          "main_category_code", "11", "active_flag", 1, "material_model", model, "product_attr", "102"));
    } else if ("IMPORT".equals(source)) {
      insert("lp_product_property", Map.of("property_year", year, "business_unit_type", "COMMERCIAL",
          "product_code", model, "product_attr", "非标品"));
    } else if ("SPECIAL".equals(source)) {
      insert("lp_special_model_property", Map.of("business_unit_type", "COMMERCIAL",
          "product_model", model, "model_key", CostRunFeeQuery.PropertyContext.modelKey(model), "product_attr", "非标品"));
    }
    var choices = mock(QuoteItemOemStore.class);
    when(choices.forItem(1000L)).thenReturn(new QuoteItemOem(true, false, false));
    when(choices.forItem(1001L)).thenReturn(QuoteItemOem.ORDINARY);
    org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", choices);
    try {
      for (var request : requests) {
        var context = request.context();
        var id = context.getOaFormItemId();
        insert("oa_form_item", Map.of("id", id, "annual_volume", "1"));
        insert("lp_oa_form_item_extra_field", Map.of("oa_form_item_id", id, "field_code", "ANNUAL_VOLUME_UNIT",
            "field_value", "TEN_THOUSAND_PIECES"));
        if ("APPROVED".equals(source)) {
          var profile = new EffectiveTechnicalDataInput.ModuleSource("PROFILE", 1L, 22L, 22L, "approved", true);
          var approved = new EffectiveTechnicalDataInput(1L, 22L, 1, year+"-10", "TECH", "approved", null,
              false, false, false, null, null, null, List.of(), List.of(), List.of(), null, null,
              "非标品", List.of(profile), List.of());
          when(technical.resolve(id, year + "-10")).thenReturn(approved);
          context.setEffectiveTechnicalData(approved);
        }
      }
      var direct = requests.stream().map(r -> adjustment(r.context())).toList();
      assertThat(direct.getFirst().getRate()).isEqualByComparingTo("1");
      assertThat(direct.getFirst().getRemark()).contains("OEM", "属性=标准品").doesNotContain("非标品", "未取得");
      assertThat(direct.getFirst().getSourceTable()).isEqualTo("lp_quote_item_oem");
      assertThat(direct.getFirst().getSourceId()).isEqualTo(1000L);
      assertThat(direct.getLast().getRate()).isEqualByComparingTo("1.05");
      assertThat(direct.getLast().getRemark()).contains("属性=非标品");
      if ("U9_MODEL".equals(source)) assertThat(direct.getLast().getRemark()).contains("属性匹配型号=", "档案值=102", "10000");
      var frozen = preparation.prepare(requests);
      for (int i = 0; i < requests.size(); i++) {
        var ctx = requests.get(i).context();
        ctx.setPreparedInputs(frozen.get(i));
        assertThat(adjustment(ctx)).usingRecursiveComparison().isEqualTo(direct.get(i));
      }
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", null);
      jdbc.update("DELETE FROM lp_oa_form_item_extra_field WHERE oa_form_item_id IN (1000,1001)");
      jdbc.update("DELETE FROM oa_form_item WHERE id IN (1000,1001)");
    }
  }

  @Test void selectedOemUsesStandardWithBareOemAttributeForSingleAndPreparedCosts() {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    String bare = f.product() + "-BARE";
    jdbc.update("UPDATE lp_material_master_raw SET product_attr=NULL, bare_code=? WHERE material_code=?", bare, f.product());
    insert("lp_product_property", Map.of("property_year", year, "business_unit_type", "COMMERCIAL",
        "product_code", bare, "product_attr", "OEM"));
    jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND product_attr='OEM' AND business_unit_type='COMMERCIAL'", year);
    insert("lp_product_property_rule", Map.of("property_year", year, "product_attr", "OEM",
        "business_unit_type", "COMMERCIAL", "uplift_rate", "0.06"));
    insert("lp_quality_loss_rate", Map.of("rate_year", year, "bare_product_code", bare,
        "business_unit_type", "COMMERCIAL", "loss_rate", "0.01"));
    jdbc.update("UPDATE lp_three_expense_rate SET oem_expense_rate=0.12 WHERE applicant_department=?",
        f.product() + "0-直销");
    var selections = mock(QuoteItemOemStore.class);
    when(selections.forItem(1000L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.forItem(1001L)).thenReturn(QuoteItemOem.ORDINARY);
    org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", selections);
    try {
      var requests = requests(f, 2);
      var single = requests.stream().map(r -> adjustment(r.context())).toList();
      assertThat(single.getFirst().getRate()).isEqualByComparingTo("1");
      assertThat(single.getFirst().getRemark()).contains("属性=标准品", "OEM");
      assertThat(single.getLast().getRate()).isEqualByComparingTo("1.06");
      assertThat(single.getLast().getRemark()).contains("属性=OEM");
      var prepared = preparation.prepare(requests);
      for (int i = 0; i < requests.size(); i++) {
        var context = requests.get(i).context();
        context.setPreparedInputs(prepared.get(i));
        assertThat(adjustment(context)).usingRecursiveComparison().isEqualTo(single.get(i));
      }
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", null);
    }
  }

  @Test void oemRepairOptOutIsPerLineInBothSingleAndPreparedCostsAndNeedsNoRepairRates() {
    var fixture = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    var choices = mock(QuoteItemOemStore.class);
    when(choices.forItem(1000L)).thenReturn(new QuoteItemOem(true, false, false));
    when(choices.forItem(1001L)).thenReturn(new QuoteItemOem(true, false));
    when(choices.forItem(1002L)).thenReturn(QuoteItemOem.ORDINARY);
    org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", choices);
    try {
      for (int index = 0; index < 2; index++) {
        jdbc.update("UPDATE lp_three_expense_rate SET oem_expense_rate=0.12 WHERE applicant_department=?",
            fixture.product() + index + "-直销");
      }
      var requests = requests(fixture, 3);
      var single = requests.stream().map(r -> calculate(r.context())).toList();
      var prepared = preparation.prepare(requests);
      for (int i = 0; i < requests.size(); i++) {
        var context = requests.get(i).context();
        context.setPreparedInputs(prepared.get(i));
        var rows = calculate(context);
        assertThat(rows).usingRecursiveComparison().isEqualTo(single.get(i));
        assertThat(amount(rows, "WATER_POWER")).isPositive().isEqualByComparingTo(amount(single.getFirst(), "WATER_POWER"));
        for (String code : List.of("OVERHAUL", "TOOLING_REPAIR")) {
          var item = rows.stream().filter(r -> code.equals(r.getCostCode())).findFirst().orElseThrow();
          if (i == 0) {
            assertThat(item.getAmount()).isZero();
            assertThat(item.getBaseAmount()).isZero();
            assertThat(item.getRate()).isZero();
            assertThat(item.getSourceTable()).isEqualTo("lp_quote_item_oem");
            assertThat(item.getSourceId()).isEqualTo(1000L);
            assertThat(item.getComposition().formula()).contains("不含工装大修费");
            assertThat(item.getComposition().sources()).isEmpty();
          } else {
            assertThat(item.getAmount()).isPositive();
          }
        }
      }
      var included = single.get(1);
      assertThat(amount(included, "MATERIAL").subtract(amount(single.getFirst(), "MATERIAL")))
          .isEqualByComparingTo(amount(included, "OVERHAUL").add(amount(included, "TOOLING_REPAIR")));
      assertThat(amount(included, "LOSS")).isGreaterThan(amount(single.getFirst(), "LOSS"));
      assertThat(amount(included, "SALES_EXP")).isGreaterThan(amount(single.getFirst(), "SALES_EXP"));

      jdbc.update("""
          DELETE FROM lp_department_fund_rate WHERE business_division=? AND expense_subject IN ('大修费用','工装零星费用')
          """, fixture.division());
      var one = requests(fixture, 1);
      var context = one.getFirst().context();
      var noRepairRates = preparation.prepare(one).getFirst();
      assertThat(noRepairRates.resolvedFacts().get("fees").toString()).doesNotContain("大修费用", "工装零星费用");
      context.setPreparedInputs(noRepairRates);
      assertThat(calculate(context)).usingRecursiveComparison().isEqualTo(single.getFirst());
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", null);
    }
  }

  @Test void oemTakesTheSelectedDepartmentsColumnInSingleAndPreparedCalculations() {
    var f = fixture();
    var jdbc = CostRunFeeSourcesIntegrationTest.jdbc;
    var requests = requests(f, 3);
    var selections = mock(QuoteItemOemStore.class);
    when(selections.forItem(1000L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.forItem(1001L)).thenReturn(new QuoteItemOem(true, false));
    when(selections.forItem(1002L)).thenReturn(QuoteItemOem.ORDINARY);
    org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", selections);
    try {
      for (int i = 0; i < 2; i++) {
        jdbc.update("UPDATE lp_three_expense_rate SET oem_expense_rate=? WHERE applicant_department=?",
            i == 0 ? "0.12" : "0", f.product() + i + "-直销");
      }
      var single = requests.stream().map(r -> calculate(r.context())).toList();
      var prepared = preparation.prepare(requests);
      jdbc.update("UPDATE lp_three_expense_rate SET oem_expense_rate=NULL WHERE applicant_department=?",
          f.product() + "0-直销");
      for (int i = 0; i < requests.size(); i++) {
        var context = requests.get(i).context();
        context.setPreparedInputs(prepared.get(i));
        var rows = calculate(context);
        assertThat(rows).usingRecursiveComparison().isEqualTo(single.get(i));
        var sales = rows.stream().filter(r -> "SALES_EXP".equals(r.getCostCode())).findFirst().orElseThrow();
        assertThat(sales.getRate()).isEqualByComparingTo(List.of("0.12", "0", "0.01").get(i));
        if (i < 2) {
          assertThat(sales.getSourceTable()).isEqualTo("lp_three_expense_rate");
          assertThat(sales.getSourceId()).isEqualTo(jdbc.queryForObject(
              "SELECT id FROM lp_three_expense_rate WHERE applicant_department=?", Long.class, f.product() + i + "-直销"));
        }
      }
    } finally {
      org.springframework.test.util.ReflectionTestUtils.setField(costing, "quoteItemOem", null);
    }
  }

  @Test void differentCustomersKeepTheirOwnFeesWhileOriginalAlgorithmReadsNoLivePublicSources() {
    var fixture = fixture(); var requests = requests(fixture, 16);
    int before = statements();
    var original = requests.stream().map(r -> calculate(r.context())).toList();
    int serialSql = statements() - before;
    var databaseBefore = sourceRows();
    before = statements();
    var prepared = preparation.prepare(requests);
    int batchSql = statements() - before;
    before = statements();
    var actual = new ArrayList<List<CostRunCostItemDto>>();
    for (int i = 0; i < requests.size(); i++) {
      var context = requests.get(i).context(); context.setPreparedInputs(prepared.get(i));
      actual.add(calculate(context));
    }
    assertThat(statements() - before).as("prepared original fee calculation must not reread sources").isZero();
    assertThat(actual).usingRecursiveComparison().isEqualTo(original);
    var selectedRules=new java.util.HashSet<Long>();
    for (var input:prepared) {
      var selections=input.resolvedFacts().get("fees").findValues("kind").stream()
          .filter(v->v.asText().equals("ThreeExpenseSelection")).count();
      assertThat(selections).as("每笔报价都须记录实际采用的三项费用行").isOne();
      for (var fact:input.resolvedFacts().get("fees")) {
        if ("ThreeExpenseSelection".equals(fact.path("kind").asText())) {
          assertThat(fact.path("rows").size()).isEqualTo(1);
          selectedRules.add(fact.path("rows").get(0).get("id").asLong());
        }
      }
    }
    assertThat(selectedRules).as("16 笔报价分属两套取费条件").hasSize(2);
    assertThat(prepared.get(0).resolvedFacts()).as("同样业务条件下，报价行号不改变月度调价复用分组")
        .isEqualTo(prepared.get(2).resolvedFacts());
    assertThat(amount(actual.get(0), "TOTAL")).isNotNull().isPositive();
    assertThat(amount(actual.get(0), "MGMT_EXP")).isNotEqualByComparingTo(amount(actual.get(1), "MGMT_EXP"));
    assertThat(batchSql).isPositive().isLessThan(serialSql / 4);
    assertThat(sourceRows()).isEqualTo(databaseBefore);
    for (var r : requests) verify(technical).resolve(r.context().getOaFormItemId(), year + "-10");
    verifyNoInteractions(forms, items);
    System.out.println("REPRICE_PUBLIC_INPUT_SQL serial=" + serialSql + " prepared=" + batchSql + " calculation=0 consumers=16");
  }

  @Test void sourceSnapshotIsStableButANewPreparationSeesPublicCorrections() {
    var fixture = fixture(); var request = requests(fixture, 1).getFirst();
    var original = calculate(request.context());
    var prepared = preparation.prepare(List.of(request)).getFirst();
    CostRunFeeSourcesIntegrationTest.jdbc.update("UPDATE cms_cost_source_effective SET amount_yuan=9 WHERE parent_code=? AND source_type='SALARY_DIRECT'", fixture.product());
    request.context().setPreparedInputs(prepared);
    assertThat(calculate(request.context())).usingRecursiveComparison().isEqualTo(original);
    request.context().setPreparedInputs(null);
    var refreshed = preparation.prepare(List.of(request)).getFirst(); request.context().setPreparedInputs(refreshed);
    assertThat(amount(calculate(request.context()), "DIRECT_LABOR")).isEqualByComparingTo("9");
    var changed = prepared.fees().require(new CostRunFeeQuery.Material(fixture.product(), "COMMERCIAL"), MaterialMasterRaw.class);
    changed.getFirst().setProductionDivision("caller-mutated");
    assertThat(prepared.fees().require(new CostRunFeeQuery.Material(fixture.product(), "COMMERCIAL"), MaterialMasterRaw.class)
        .getFirst().getProductionDivision()).isEqualTo(fixture.division());
  }

  @Test void anotherConsumerOrChangedSelectedOaIsRejectedBeforeAnySourceRead() {
    var fixture = fixture(); var requests = requests(fixture, 2);
    var prepared = preparation.prepare(requests);
    requests.get(1).context().setPreparedInputs(prepared.getFirst());
    int before = statements();
    assertThatThrownBy(() -> calculate(requests.get(1).context())).hasMessageContaining("重新批量解析");
    assertThat(statements()).isEqualTo(before);
    var context = requests.getFirst().context(); context.setPreparedInputs(prepared.getFirst());
    var form = context.getQuotationInput().form(); form.setApplicantDept("another-department");
    context.setQuotationInput(new CostRunQuotationInput(form, context.getQuotationInput().item()));
    assertThatThrownBy(() -> calculate(context)).hasMessageContaining("重新批量解析");
    assertThat(statements()).isEqualTo(before);
  }

  @Test void freshRetrievalTimeIsAllowedButApprovalRevisionOrBatchChangeRequiresRepreparation() {
    var request = requests(fixture(), 1).getFirst(); var context = request.context();
    var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var approved = new EffectiveTechnicalDataInput(1L, 2L, 1, year + "-10", "APPROVED", "revision-one",
        java.time.LocalDateTime.of(year, 10, 1, 0, 0), false, false, false, null, null, null,
        List.of(), List.of(), List.of(), null, null);
    when(technical.resolve(context.getOaFormItemId(), year + "-10")).thenReturn(approved);
    var prepared = preparation.prepare(List.of(request)).getFirst(); context.setPreparedInputs(prepared);
    var original = calculate(context);
    var node = (com.fasterxml.jackson.databind.node.ObjectNode) json.valueToTree(approved);
    node.put("retrievedAt", year + "-10-02T00:00:00");
    context.setEffectiveTechnicalData(json.convertValue(node, EffectiveTechnicalDataInput.class));
    assertThat(calculate(context)).usingRecursiveComparison().isEqualTo(original);
    int before = statements();
    node.put("versionId", 3L); context.setEffectiveTechnicalData(json.convertValue(node, EffectiveTechnicalDataInput.class));
    assertThatThrownBy(() -> calculate(context)).hasMessageContaining("重新批量解析");
    context.setEffectiveTechnicalData(approved); context.setRepriceNo("MRP1130-another");
    assertThatThrownBy(() -> calculate(context)).hasMessageContaining("重新批量解析");
    assertThat(statements()).isEqualTo(before);
  }

  @Test void approvalFailureIsNotReplacedByAnotherCustomersPublicInputs() {
    var fixture = fixture(); var requests = requests(fixture, 2);
    when(technical.resolve(requests.get(1).context().getOaFormItemId(), year + "-10"))
        .thenThrow(new IllegalStateException("本客户补录未审批"));
    int before = statements();
    assertThatThrownBy(() -> preparation.prepare(requests)).hasMessageContaining("本客户补录未审批");
    assertThat(statements()).isEqualTo(before);
    assertThat(requests).allSatisfy(r -> assertThat(r.context().getPreparedInputs()).isNull());
  }

  @Test void selectedBomScopeIsAppliedIndividuallyBeforePublicSourcesAreShared() {
    var requests = requests(fixture(), 2);
    var activeItem = new ThreadLocal<Long>();
    when(technical.resolve(anyLong(), anyString())).thenAnswer(invocation -> {
      assertThat(activeItem.get()).as("approval must read this consumer's selected BOM")
          .isEqualTo(invocation.getArgument(0, Long.class));
      return null;
    });
    var prepared = preparation.prepare(requests, (request, query) -> {
      assertThat(activeItem.get()).isNull();
      activeItem.set(request.context().getOaFormItemId());
      try { return query.get(); } finally { activeItem.remove(); }
    });
    assertThat(prepared).hasSize(2);
    assertThat(activeItem.get()).isNull();
    for (var request : requests) verify(technical).resolve(request.context().getOaFormItemId(), year + "-10");
    doThrow(new IllegalStateException("this customer's approval is incomplete"))
        .when(technical).resolve(requests.getLast().context().getOaFormItemId(), year + "-10");
    assertThatThrownBy(() -> preparation.prepare(requests, (request, query) -> {
      activeItem.set(request.context().getOaFormItemId());
      try { return query.get(); } finally { activeItem.remove(); }
    })).hasMessageContaining("approval is incomplete");
    assertThat(activeItem.get()).isNull();
  }

  @Test void emptyAndOversizedBatchesDoNotReadOrResolveApproval() {
    int before = statements();
    assertThat(preparation.prepare(List.of())).isEmpty();
    var form = new OaForm(); form.setId(1L); form.setOaNo("BOUND"); form.setBusinessUnitType("COMMERCIAL");
    var item = new OaFormItem(); item.setId(2L); item.setOaFormId(1L); item.setMaterialNo("P");
    var context = CostRunContext.quote("BOUND", 2L, "P", null, null, "COMMERCIAL", year + "-10", "K");
    context.setQuotationInput(new CostRunQuotationInput(form, item)); context.setMaterialOrganizationCode("COMMERCIAL");
    var request = new CostRunPublicInputPreparation.Request(context, Set.of("P"));
    assertThatThrownBy(() -> preparation.prepare(Collections.nCopies(65, request))).isInstanceOf(IllegalArgumentException.class);
    assertThat(statements()).isEqualTo(before); verifyNoInteractions(technical);
  }

  private record Fixture(String product, String division) {}
  private static Fixture fixture() {
    String product = "BATCH-" + UUID.randomUUID(), division = "DIV-" + UUID.randomUUID();
    insert("lp_material_master_raw", Map.of("material_code", product, "organization_code", "COMMERCIAL", "active_flag", 1,
        "main_category_code", "11", "production_division", division, "material_model", product, "material_name", "测试成品", "product_attr", "102"));
    CostRunFeeSourcesIntegrationTest.jdbc.update("DELETE FROM lp_product_property_rule WHERE property_year=? AND business_unit_type='COMMERCIAL' AND product_attr='非标品'", year);
    insert("lp_product_property_rule", Map.of("property_year", year, "product_attr", "非标品", "business_unit_type", "COMMERCIAL", "uplift_rate", "0.05"));
    insert("lp_quality_loss_rate", Map.of("rate_year", year, "bare_product_code", product, "business_unit_type", "COMMERCIAL", "loss_rate", "0.01"));
    insert("lp_manufacture_rate", Map.of("rate_year", year, "match_level", "DIVISION", "match_key", division, "business_unit_type", "COMMERCIAL", "fee_rate", "0.15"));
    for (String subject : List.of("大修费用", "工装零星费用", "水电费用")) insert("lp_department_fund_rate", Map.of(
        "rate_year", year, "business_division", division, "expense_subject", subject, "business_unit_type", "COMMERCIAL",
        "quote_ratio", "0.015432", "manhour_rate", "0.4069", "rate_calculation_mode", "FINAL_QUOTE"));
    for (int department = 0; department < 2; department++) insert("lp_three_expense_rate", Map.of("period_year", year,
        "product_category", "商用直销产品", "product_line", "国内产线", "business_unit_type", "COMMERCIAL",
        "applicant_department", product + department + "-直销", "management_expense_rate", department == 0 ? "0.02" : "0.03",
        "sales_expense_rate", "0.01", "finance_expense_rate", "0.01"));
    insert("lp_other_expense_rate", Map.of("material_code", product, "expense_type", "检测费", "expense_amount", "0.123456"));
    for (String type : List.of("SALARY_DIRECT", "SALARY_INDIRECT", "AUX_SUBJECT")) {
      insert("cms_cost_source_effective", Map.of("cost_year", year, "source_type", type, "parent_code", product,
          "period", year + "-09", "subject_code", type.equals("AUX_SUBJECT") ? "0201" : "0301", "subject_name", "测试辅料",
          "source_table", "fixture", "source_row_ids", "[1]", "amount_yuan", type.equals("SALARY_DIRECT") ? "4.123456" : "0.234567",
          "business_unit_type", "COMMERCIAL"));
    }
    return new Fixture(product, division);
  }
  private static List<CostRunPublicInputPreparation.Request> requests(Fixture fixture, int count) {
    var result = new ArrayList<CostRunPublicInputPreparation.Request>();
    for (int i = 0; i < count; i++) {
      var form = new OaForm(); form.setId(100L + i); form.setOaNo("OA-" + fixture.product() + i);
      form.setProcessCode("FI-SC-006"); form.setBusinessUnitType("COMMERCIAL"); form.setSourceBusinessDivision(fixture.division());
      form.setApplicantDept(fixture.product() + i % 2); form.setAccountingPeriodMonth(year + "-10"); form.setCustomer("C" + i);
      var item = new OaFormItem(); item.setId(1000L + i); item.setOaFormId(form.getId()); item.setMaterialNo(fixture.product());
      item.setBusinessUnitType("COMMERCIAL"); item.setSunlModel(fixture.product());
      var context = CostRunContext.monthlyReprice(year + "-10", "MRP1130-batch", "COMMERCIAL", form.getOaNo(), item.getId(),
          fixture.product(), null, form.getCustomer(), "object-" + i);
      context.setMaterialOrganizationCode("COMMERCIAL"); context.setPriceOrgCode("210");
      context.setQuotationInput(new CostRunQuotationInput(form, item));
      result.add(new CostRunPublicInputPreparation.Request(context, Set.of(fixture.product())));
    }
    return result;
  }
  private static List<CostRunCostItemDto> calculate(CostRunContext context) {
    return costing.listByMaterialCodes(context.getOaNo(), context.getProductCode(), Set.of(context.getProductCode()), context, List.of(), false, p -> {});
  }
  private static BigDecimal amount(List<CostRunCostItemDto> rows, String code) {
    return rows.stream().filter(r -> code.equals(r.getCostCode())).findFirst().orElseThrow().getAmount();
  }
  private static int statements() { return CostRunManufacturingSourcesIntegrationTest.statements.get(); }
  private static <T> T mapper(Class<T> type) { return sql.getMapper(type); }
  private static Map<String, List<Map<String, Object>>> sourceRows() {
    var result = new LinkedHashMap<String, List<Map<String, Object>>>();
    for (String table : List.of("cms_cost_source_effective", "lp_material_master_raw", "lp_department_fund_rate", "lp_manufacture_rate",
        "lp_three_expense_rate", "lp_other_expense_rate", "lp_product_property", "lp_product_property_rule", "lp_quality_loss_rate", "lp_cost_business_rule")) {
      result.put(table, CostRunFeeSourcesIntegrationTest.jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id"));
    }
    return result;
  }
}
