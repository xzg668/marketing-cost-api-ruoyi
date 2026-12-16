package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QualityLossRate;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QualityLossRateMapper;
import com.sanhua.marketingcost.service.CostRunCostItemService;
import com.sanhua.marketingcost.service.NetLossRateQuery;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class ModelOnlyQuoteNetLossIntegrationTest extends OriginalPricingIntegrationTestBase {
  @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;
  @Autowired MaterialMasterRawMapper materials;
  @Autowired QualityLossRateMapper rates;
  @Autowired NetLossRateQuery sources;
  @Autowired OaFormMapper forms;
  @Autowired OaFormItemMapper formItems;
  @Autowired CostRunCostItemService costing;

  @Test void ordinaryQuoteUsesTheSamePublicRateAsSupplementCheckForItsModelOnlyLine() {
    String key = "MODEL-LOSS-" + UUID.randomUUID().toString().substring(0, 8);
    var form = new OaForm();
    form.setOaNo(key);
    form.setBusinessUnitType("COMMERCIAL");
    form.setAccountingPeriodMonth("2026-12");
    forms.insert(form);

    master(key, "MATCH", "QUOTED", "0.004304154522");
    master(key, "SECOND", "ZERO", "0");
    master(key, "AMB-A", "SAME", "0.01");
    master(key, "AMB-B", "SAME", "0.02");
    int sequence = 0;
    for (String suffix : List.of("QUOTED", "ZERO", "SAME", "UNKNOWN")) {
      var item = new OaFormItem();
      item.setOaFormId(form.getId());
      item.setSeq(++sequence);
      item.setSunlModel(key + "-" + suffix);
      item.setBusinessUnitType("COMMERCIAL");
      formItems.insert(item);
      // 仅型号的报价仍须有独立的产品属性，避免在读取净损失率前被属性检查拦截。
      jdbc.update("""
          INSERT INTO lp_product_property(property_year,business_unit_type,business_division,product_code,
            product_name,product_model,product_spec,product_attr,source_type,source_batch_no)
          VALUES(?,'COMMERCIAL','测试',?,'测试品',?,'测试','标准品','BUSINESS_EXCEL',?)
          """, java.time.Year.now().getValue(), key + "-ATTR-" + sequence, item.getSunlModel(), key);
      jdbc.update("""
          INSERT INTO lp_product_property_rule(property_year,business_unit_type,product_attr,uplift_rate)
          VALUES(?,'COMMERCIAL','标准品',0) ON DUPLICATE KEY UPDATE uplift_rate=0
          """, java.time.Year.now().getValue());
      String code = QuoteProductIdentityUtils.resolveCostingCode(item);
      var publicRate = sources.lookup(null, item.getSunlModel(), "COMMERCIAL", 2026, "COMMERCIAL");
      var context = CostRunContext.quote(
          key, item.getId(), code, null, null, "COMMERCIAL", "2026-12", "QUOTE:" + item.getId());
      context.setMaterialOrganizationCode("COMMERCIAL");
      context.setPriceOrgCode("210");
      var fees = costing.listByMaterialCodes(key, code, Set.of(code), context, List.of(), false, ignored -> {});
      var loss = fees.stream().filter(fee -> "LOSS".equals(fee.getCostCode())).findFirst().orElseThrow();
      if ("QUOTED".equals(suffix) || "ZERO".equals(suffix)) {
        assertThat(publicRate.rate()).isEqualByComparingTo("ZERO".equals(suffix) ? "0" : "0.004304154522");
        assertThat(loss.getRate()).as("ordinary quote for %s", suffix).isEqualByComparingTo(publicRate.rate());
      } else {
        assertThat(publicRate.status()).isEqualTo("MISSING");
        assertThat(loss.getRate()).isNull();
        assertThat(loss.getRemark()).contains("未取到净损失率");
      }
    }
  }

  @Test void exactModelOnlyAfterCodeMissAndRatesMustAgreeWithinScope() {
    String key = "FALLBACK-" + UUID.randomUUID().toString().substring(0, 8);
    master(key, "ITEM", "Y08A", "0.01");
    String code = key + "-ITEM";
    String model = key + "-Y08A";
    for (int i = 0; i < 4; i++) {
      var cfg = new QualityLossRate();
      cfg.setBusinessUnitType(i == 3 ? "HOUSEHOLD" : "COMMERCIAL");
      cfg.setRateYear(i == 2 ? 2025 : 2026);
      cfg.setBareProductCode(key + "-ALT-" + i);
      cfg.setProductModel(model);
      cfg.setLossRate(new BigDecimal(i < 2 ? "0" : "0.02"));
      rates.insert(cfg);
    }
    assertThat(sources.lookup(code, model, "COMMERCIAL", 2026, "COMMERCIAL").rate()).isEqualByComparingTo("0.01");
    rates.delete(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(QualityLossRate.class)
        .eq(QualityLossRate::getBareProductCode, code));
    var match = sources.lookup(code, model, "COMMERCIAL", 2026, "COMMERCIAL");
    assertThat(match.reasonCode()).isEqualTo(NetLossRateQuery.MODEL_SOURCE_AVAILABLE);
    assertThat(match.rate()).isEqualByComparingTo("0");
    assertThat(match.materialNo()).isEqualTo(code);
    assertThat(sources.lookup(code, "Y08A", "COMMERCIAL", 2026, "COMMERCIAL").status()).isEqualTo("MISSING");
    rates.update(null, com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaUpdate(QualityLossRate.class)
        .set(QualityLossRate::getLossRate, new BigDecimal("0.03"))
        .eq(QualityLossRate::getBareProductCode, key + "-ALT-1"));
    assertThat(sources.lookup(code, model, "COMMERCIAL", 2026, "COMMERCIAL").reasonCode())
        .isEqualTo("NET_LOSS_MODEL_CONFLICT");
  }

  private void master(String key, String code, String model, String rate) {
    var row = new MaterialMasterRaw();
    row.setMaterialCode(key + "-" + code);
    row.setMaterialName("热力膨胀阀");
    row.setMaterialModel(key + "-" + model);
    row.setMainCategoryCode("111001008");
    row.setUnit("只");
    row.setOrganizationCode("COMMERCIAL");
    row.setActiveFlag(1);
    row.setImportBatchId(key);
    row.setSourceType("EXCEL");
    materials.insert(row);

    var config = new QualityLossRate();
    config.setBareProductCode(row.getMaterialCode());
    config.setRateYear(2026);
    config.setBusinessUnitType("COMMERCIAL");
    config.setLossRate(new BigDecimal(rate));
    rates.insert(config);
  }
}
