package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sanhua.marketingcost.controller.QuoteItemOemController;
import com.sanhua.marketingcost.controller.QuoteItemOemController.Selection;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.service.CostRunCostItemService;
import com.sanhua.marketingcost.service.costing.OemCompressorRates;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class QuoteItemOemIntegrationTest extends OriginalPricingIntegrationTestBase {
  @Autowired JdbcTemplate jdbc;
  @Autowired org.apache.ibatis.session.SqlSession session;
  @Autowired QuoteItemOemStore selections;
  @Autowired QuoteItemOemController controller;
  @Autowired CostRunCostItemService costing;
  @Autowired OemCompressorRates rates;

  @Test void dedicatedRateIsIsolatedVersionedAndCannotOverwritePreviousProductRows() {
    var original = jdbc.queryForList("SELECT * FROM lp_oem_product_config ORDER BY id");
    var defaultRate = rates.current("COMMERCIAL");
    assertThat(defaultRate.rate()).isEqualByComparingTo("0.04");
    assertThat(defaultRate.id()).isNull();
    assertThat(jdbc.queryForList("SELECT * FROM lp_oem_product_config ORDER BY id")).isEqualTo(original);
    var saved = rates.save("COMMERCIAL", new BigDecimal("0.052345"), defaultRate.revision());
    assertThat(saved.id()).isNotNull();
    assertThat(rates.current("COMMERCIAL").rate()).isEqualByComparingTo("0.052345");
    assertThat(rates.current("PLATE").rate()).isEqualByComparingTo("0.04");
    assertThatThrownBy(() -> rates.save("COMMERCIAL", BigDecimal.ONE, defaultRate.revision()))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    var zero = rates.save("COMMERCIAL", BigDecimal.ZERO, saved.revision());
    assertThat(zero.id()).isEqualTo(saved.id());
    assertThat(zero.rate()).isEqualByComparingTo("0");
    assertThatThrownBy(() -> rates.save("COMMERCIAL", BigDecimal.ONE, saved.revision()))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    for (String invalid : List.of("-0.001", "1.000001", "0.0000001")) {
      assertThatThrownBy(() -> rates.save("COMMERCIAL", new BigDecimal(invalid), zero.revision()))
          .isInstanceOf(IllegalArgumentException.class);
    }
    assertThatThrownBy(() -> rates.save("COMMERCIAL", null, zero.revision())).isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> rates.current(" ")).isInstanceOf(IllegalArgumentException.class);
    assertThat(rates.current("COMMERCIAL")).isEqualTo(zero);
    assertThat(jdbc.queryForList("SELECT * FROM lp_oem_product_config WHERE id<>? ORDER BY id", zero.id()))
        .isEqualTo(original);
  }


  @Test void oemSelectionUsesQuoteLineEvenWhenOnlyModelOrSpecificationIsAvailable() {
    String quote = "TEST-OEM-NO-MATERIAL";
    jdbc.update("""
        INSERT INTO oa_form(oa_no, process_code, business_unit_type) VALUES (?, 'FI-SR-005', 'COMMERCIAL')
        """, quote);
    Long formId = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, quote);
    jdbc.update("""
        INSERT INTO oa_form_item(oa_form_id, seq, business_unit_type, material_no, sunl_model, spec)
        VALUES (?, 1, 'COMMERCIAL', NULL, 'TEST-MODEL', NULL),
               (?, 2, 'COMMERCIAL', NULL, NULL, 'TEST-MODEL')
        """, formId, formId);
    var lines = jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? ORDER BY seq",
        Long.class, formId);
    Long model = lines.getFirst();
    Long spec = lines.getLast();
    var user = new UsernamePasswordAuthenticationToken("test-quoter", null, List.of(
        new SimpleGrantedAuthority("ROLE_BU_STAFF"), new SimpleGrantedAuthority("ingest:quote:list")));
    user.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(user);
    SecurityContextHolder.setContext(context);
    try {
      var enable = new Selection(true, false, false, false);
      assertThat(controller.change(quote, model, enable).getData()).isTrue();
      assertThat(selections.forForm(formId)).containsOnlyKeys(model);
      assertThat(controller.change(quote, spec, enable).getData()).isTrue();
      controller.change(quote, model, new Selection(true, true, true, false));
      assertThat(selections.forForm(formId)).containsEntry(model, new QuoteItemOem(true, true))
          .containsEntry(spec, new QuoteItemOem(true, false));
      assertThat(controller.change(quote, model, new Selection(false, true, false, true)).getData()).isFalse();
      assertThat(selections.forForm(formId)).containsOnlyKeys(spec);
      assertThat(jdbc.queryForObject("SELECT COUNT(material_no) FROM oa_form_item WHERE oa_form_id=?",
          Integer.class, formId)).isZero();
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  @Test void oemCompressorCanStartWithoutThreeExpenseRowButOtherProductsStillRequireOne() {
    var form = new OaForm();
    form.setBusinessUnitType("COMMERCIAL");
    form.setProcessCode("FI-SR-005");
    form.setApplicantDept("专用费率测试部");
    form.setSourceBusinessDivision("商用事业部");
    form.setOverseasSalesMode("否");
    var selected = item(91003L, null);
    selected.setProductName("/");
    selected.setSunlModel("TEST-OEM-0011");
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,material_model,organization_code,
            import_batch_id,active_flag,main_category_code,shape_attr,unit)
        VALUES ('OEM-FEE-01','涡旋压缩机（整机）','TEST-OEM-0011','COMMERCIAL','OEM-FEE',1,'11','采购件','只')
        """);
    selections.save(91000L, selected.getId(), new QuoteItemOem(true, false));
    String code = "MODEL:TEST-OEM-0011";
    costing.requireQuoteOemRate(form, selected, code, "2026-12");
    selected.setProductName("普通配件");
    assertThatThrownBy(() -> costing.requireQuoteOemRate(form, selected, code, "2026-12"))
        .isInstanceOf(QuoteItemOem.MissingRate.class).hasMessageContaining("三项费用率表未匹配");
    selected.setProductName("变频压缩机");
    form.setOverseasSalesMode("是");
    costing.requireQuoteOemRate(form, selected, code, "2026-12");
  }

  @Test void oldRateDoesNotBypassMissingOrEmptyOemColumnOrAffectAnotherItem() {
    String product = "1003900002521";
    jdbc.update("""
        INSERT INTO lp_oem_product_config(business_unit_type, product_code, product_model, oem_rate)
        VALUES ('COMMERCIAL', ?, 'Y08A', 0.06)
        """, product);
    var form = new OaForm();
    form.setBusinessUnitType("COMMERCIAL");
    form.setProcessCode("FI-SR-005");
    form.setSourceBusinessDivision("商用事业部");
    form.setApplicantDept("测试业务部");
    form.setApplicantOffice("OEM测试事务所");
    form.setOverseasSalesMode("是");
    var selected = item(91001L, product);
    var ordinary = item(91002L, product);
    selections.save(91000L, selected.getId(), new QuoteItemOem(true, false));
    costing.requireQuoteOemRate(form, ordinary, product, "2026-12");
    assertThatThrownBy(() -> costing.requireQuoteOemRate(form, selected, product, "2026-12"))
        .isInstanceOf(QuoteItemOem.MissingRate.class).hasMessageContaining("三项费用率表未匹配");

    jdbc.update("""
        INSERT INTO lp_three_expense_rate(business_unit_type, period_year, product_category, product_line,
          applicant_department, applicant_office, management_expense_rate, finance_expense_rate,
          sales_expense_rate, oem_expense_rate)
        VALUES ('COMMERCIAL', 2026, '家代商代销产品', '国内产线', '测试业务部-直销', 'OEM测试事务所', 0, 0, 0.07, 0.15),
               ('COMMERCIAL', 2026, '家代商代销产品', '国内产线', '测试业务部-代销', 'OEM测试事务所', 0, 0, 0.07, NULL)
        """);
    // 事务内通过 JDBC 模拟财务补录，下一次报价请求使用新的 MyBatis 会话。
    session.clearCache();
    assertThatThrownBy(() -> costing.requireQuoteOemRate(form, selected, product, "2026-12"))
        .isInstanceOf(QuoteItemOem.MissingRate.class).hasMessageContaining("三项费用率表补齐");
    jdbc.update("""
        UPDATE lp_three_expense_rate SET oem_expense_rate=0
        WHERE applicant_office='OEM测试事务所' AND applicant_department='测试业务部-代销'
        """);
    session.clearCache();
    costing.requireQuoteOemRate(form, selected, product, "2026-12");
    assertThatThrownBy(() -> costing.requireQuoteOemRate(form, selected, product, "2027-01"))
        .isInstanceOf(QuoteItemOem.MissingRate.class);
    selections.save(91000L, selected.getId(), new QuoteItemOem(true, true));
    assertThat(selections.forForm(91000L)).containsOnlyKeys(selected.getId())
        .containsEntry(selected.getId(), new QuoteItemOem(true, true));
    selections.save(91000L, selected.getId(), QuoteItemOem.ORDINARY);
    assertThat(selections.forItem(selected.getId())).isEqualTo(QuoteItemOem.ORDINARY);
    assertThat(jdbc.queryForObject("SELECT oem_rate FROM lp_oem_product_config WHERE product_code=? AND business_unit_type='COMMERCIAL'",
        BigDecimal.class, product)).isEqualByComparingTo("0.06");
    assertThat(jdbc.queryForObject("SELECT status FROM sys_menu WHERE menu_id=40568", String.class)).isEqualTo("1");
  }

  private static OaFormItem item(long id, String product) {
    var item = new OaFormItem();
    item.setId(id);
    item.setMaterialNo(product);
    item.setBusinessUnitType("COMMERCIAL");
    return item;
  }
}
