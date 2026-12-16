package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.sanhua.marketingcost.controller.QuoteItemOemController;
import com.sanhua.marketingcost.controller.QuoteItemOemController.Selection;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.service.CostRunCostItemService;
import com.sanhua.marketingcost.service.costing.OemCompressorRates;
import com.sanhua.marketingcost.service.costing.OemProductDefaults;
import com.sanhua.marketingcost.service.ingest.QuoteIngestService;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestRequest;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestItemRequest;
import com.sanhua.marketingcost.dto.ingest.QuoteIngestHeaderRequest;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
  @Autowired OemProductDefaults defaults;
  @Autowired QuoteIngestService ingest;
  @Autowired com.sanhua.marketingcost.mapper.OaFormMapper forms;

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
      var enable = new Selection(true, false, false, false, null, null, null);
      assertThat(controller.change(quote, model, enable).getData()).isTrue();
      assertThat(selections.forForm(formId)).containsOnlyKeys(model);
      assertThat(controller.change(quote, spec, enable).getData()).isTrue();
      controller.change(quote, model, new Selection(true, true, true, false, null, null, null));
      assertThat(selections.forForm(formId)).containsEntry(model, new QuoteItemOem(true, true))
          .containsEntry(spec, new QuoteItemOem(true, false));
      assertThat(controller.change(quote, model, new Selection(false, true, false, true, null, null, null)).getData()).isFalse();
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
    assertThat(jdbc.queryForObject("SELECT status FROM sys_menu WHERE menu_id=40568", String.class)).isEqualTo("0");
  }

  @Test void changingOneFlagOnAnOlderQuotePreservesTheOtherProductDefaultAndChecksBothRevisions() {
    String quote = "QUOTATION-OLD-431";
    String code = "TEST-OLD-431";
    var result = ingest.ingest(request(quote, code));
    var lines = jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? ORDER BY seq",
        Long.class, result.getOaFormId());
    var id = lines.getFirst();
    var user = new UsernamePasswordAuthenticationToken("test-quoter", null, List.of(
        new SimpleGrantedAuthority("ROLE_BU_STAFF"), new SimpleGrantedAuthority("ingest:quote:list")));
    user.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    var previous = SecurityContextHolder.getContext();
    var context = SecurityContextHolder.createEmptyContext();
    context.setAuthentication(user);
    SecurityContextHolder.setContext(context);
    try {
      controller.change(quote, id, new Selection(true, false, null, false, null, true, 0L));
      var entry = defaults.page("COMMERCIAL", code, 1, 10).getList().getFirst();
      assertThat(entry.choice()).isEqualTo(new QuoteItemOem(true, false, true));
      defaults.update("COMMERCIAL", entry.id(), entry.revision(), entry.choice());
      var excluded = new QuoteItemOem(true, false, false);
      defaults.update("COMMERCIAL", entry.id(), entry.revision(), excluded);
      assertThatThrownBy(() -> controller.change(quote, id,
          new Selection(true, true, true, false, null, true, entry.revision())))
          .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
      assertThat(selections.forItem(id)).isEqualTo(entry.choice());
      // Older clients send only the auxiliary choice. This row still includes overhaul, future quotes do not.
      controller.change(quote, id, new Selection(true, true, true, false, null, null, null));
      assertThat(selections.forItem(id)).isEqualTo(new QuoteItemOem(true, true, true));
      var changed = defaults.page("COMMERCIAL", code, 1, 10).getList().getFirst();
      assertThat(changed.choice()).isEqualTo(new QuoteItemOem(true, true, false));
      assertThatThrownBy(() -> controller.change(quote, id,
          new Selection(true, true, null, true, false, false, changed.revision())))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("刷新");
      assertThat(selections.forItem(id)).isEqualTo(new QuoteItemOem(true, true, true));
      assertThat(selections.forItem(lines.get(1))).isEqualTo(QuoteItemOem.ORDINARY);
      controller.change(quote, lines.get(1), new Selection(true, false, null, false, null, true, changed.revision()));
      assertThat(selections.forItem(lines.get(1))).isEqualTo(changed.choice());
      controller.change(quote, lines.get(1), new Selection(true, true, false, true, null, null, null));
      assertThat(selections.forItem(lines.get(1))).isEqualTo(excluded);
    } finally {
      SecurityContextHolder.setContext(previous);
    }
  }

  @Test void defaultsAreCopiedOnlyAtIntakeAndCannotRewriteAnotherQuoteOrCompressorRate() {
    String code = "OEM-PRODUCT-431";
    var form = new OaForm();
    form.setBusinessUnitType("COMMERCIAL");
    form.setId(91200L);
    var source = item(91201L, code);
    source.setProductName("零件");
    source.setSunlModel("OEM-MODEL");
    jdbc.update("INSERT INTO lp_oem_product_config(business_unit_type,product_code,oem_rate) VALUES('COMMERCIAL',?,0.06)", code);
    var product = OemProductDefaults.Product.from(form, source);
    assertThat(defaults.forItems(form, List.of(source))).isEmpty();
    assertThat(defaults.page("COMMERCIAL", code, 1, 20).getList()).isEmpty();
    var compressor = rates.save("COMMERCIAL", new BigDecimal("0.05"), 0);
    var choice = new QuoteItemOem(true, true, false);
    defaults.remember(product, defaults.lock(product), choice, 0L);
    assertThat(jdbc.queryForObject("SELECT oem_rate FROM lp_oem_product_config WHERE business_unit_type='COMMERCIAL' AND product_code=?",
        BigDecimal.class, code)).isEqualByComparingTo("0.06");
    var applied = defaults.page("COMMERCIAL", "OEM-MODEL", 1, 20).getList().getFirst();
    assertThat(applied.choice()).isEqualTo(choice);
    var first = ingest.ingest(request("QUOTATION-OEM-431-01", code));
    assertThat(first.isAccepted()).isTrue();
    var ids = jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? ORDER BY seq", Long.class, first.getOaFormId());
    assertThat(selections.forForm(first.getOaFormId())).containsOnlyKeys(ids.get(0), ids.get(1))
        .containsEntry(ids.get(0), choice).containsEntry(ids.get(1), choice);
    var changed = new QuoteItemOem(true, false, true);
    defaults.update("COMMERCIAL", applied.id(), applied.revision(), changed);
    assertThatThrownBy(() -> defaults.update("COMMERCIAL", applied.id(), applied.revision(), choice))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    assertThatThrownBy(() -> defaults.remember(product, defaults.lock(product), choice, applied.revision()))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    assertThat(selections.forItem(ids.get(0))).isEqualTo(choice);
    assertThat(ingest.ingest(request("QUOTATION-OEM-431-01", code)).isAccepted()).isTrue();
    assertThat(selections.forItem(ids.get(1))).isEqualTo(choice);
    var second = ingest.ingest(request("QUOTATION-OEM-431-02", code));
    assertThat(selections.forForm(second.getOaFormId())).hasSize(2).allSatisfy((id, value) -> assertThat(value).isEqualTo(changed));
    var otherUnit = item(91203L, code);
    otherUnit.setBusinessUnitType("HOUSEHOLD");
    assertThat(defaults.forItems(form, List.of(otherUnit))).isEmpty();
    assertThat(defaults.page("HOUSEHOLD", code, 1, 20).getTotal()).isZero();
    assertThatThrownBy(() -> defaults.update("HOUSEHOLD", applied.id(), applied.revision() + 1, choice))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    assertThat(defaults.page("COMMERCIAL", "@RATE:", 1, 20).getTotal()).isZero();
    assertThatThrownBy(() -> defaults.update("COMMERCIAL", compressor.id(), compressor.revision(), choice))
        .isInstanceOf(org.springframework.dao.OptimisticLockingFailureException.class);
    defaults.remember(OemProductDefaults.Product.from(form, item(91204L, "@RATE:OEM_COMPRESSOR")), null, choice, 0L);
    assertThat(rates.current("COMMERCIAL")).isEqualTo(compressor);
    defaults.update("COMMERCIAL", applied.id(), applied.revision() + 1, QuoteItemOem.ORDINARY);
    var third = ingest.ingest(request("QUOTATION-OEM-431-03", code));
    assertThat(selections.forForm(third.getOaFormId())).isEmpty();
    assertThat(selections.forItem(ids.get(0))).isEqualTo(choice);
  }

  @Test void oaUpdatesPreserveExistingChoicesButReplaceThemForChangedMaterialAndApplyToAddedLines() {
    String no = "OA-431-REVISED";
    String code = "TEST-OA-431";
    var product = new OemProductDefaults.Product("COMMERCIAL", code, null, null, null);
    var choice = new QuoteItemOem(true, true, false);
    defaults.remember(product, null, choice, 0L);
    var first = request(no, code);
    first.setSourceType("OA");
    var received = ingest.ingestFromOa(first);
    assertThat(received.isAccepted()).isTrue();
    var form = forms.selectById(received.getOaFormId());
    var ids = jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? ORDER BY seq",
        Long.class, form.getId());
    var prior = defaults.lock(product);
    var later = new QuoteItemOem(true, false, true);
    defaults.update(product.unit(), prior.id(), prior.revision(), later);
    var next = request(no, code);
    next.setSourceType("OA");
    next.getItems().get(0).setSpec("仅修改规格");
    next.getItems().get(1).setMaterialNo("NOT-CONFIGURED");
    next.getItems().get(2).setMaterialNo(code);
    var added = request(no, code).getItems().get(0);
    added.setSeq(4);
    added.setExternalLineId("4");
    next.getItems().add(added);
    assertThat(ingest.updateFromOa(next, form, false, Set.of("1", "2", "3", "4")).isAccepted()).isTrue();
    var current = jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? AND deleted=0 ORDER BY seq",
        Long.class, form.getId());
    assertThat(current).hasSize(4).startsWith(ids.get(0), ids.get(1), ids.get(2));
    assertThat(selections.forForm(form.getId())).containsOnlyKeys(ids.get(0), ids.get(2), current.getLast())
        .containsEntry(ids.get(0), choice).containsEntry(ids.get(2), later).containsEntry(current.getLast(), later);
    assertThat(defaults.lock(product).choice()).isEqualTo(later);
  }

  @Test void fullMaterialCodeIsolatedAndNoModelOrPlaceholderDefaults() {
    var form = new OaForm();
    form.setBusinessUnitType("COMMERCIAL");
    form.setId(91300L);
    var code = "A".repeat(81);
    var selected = item(91301L, code);
    var choice = new QuoteItemOem(true, false, false);
    var product = OemProductDefaults.Product.from(form, selected);
    defaults.remember(product, null, choice, 0L);
    for (String placeholder : List.of("", "/", "　／　", "-", "－", "—", "＼", "@RATE:OEM_COMPRESSOR")) {
      var placeholderProduct = OemProductDefaults.Product.from(form, item(91302L, placeholder));
      assertThat(placeholderProduct.reusable()).isFalse();
      defaults.remember(placeholderProduct, null, choice, 0L);
    }
    var pending = item(91305L, code);
    pending.setBusinessUnitType("UNKNOWN");
    assertThat(OemProductDefaults.Product.from(form, pending).reusable()).isFalse();
    var modelOnly = item(91303L, null);
    modelOnly.setSunlModel(code);
    var samePrefix = item(91304L, code.substring(0, 80) + "B");
    defaults.applyToNewItems(form, List.of(selected, modelOnly, samePrefix));
    assertThat(selections.forForm(form.getId())).containsOnlyKeys(91301L).containsEntry(91301L, choice);
    defaults.replaceProduct(form, item(91301L, "DIFFERENT-431"));
    assertThat(selections.forItem(91301L)).isEqualTo(QuoteItemOem.ORDINARY);
    defaults.replaceProduct(form, selected);
    assertThat(selections.forItem(91301L)).isEqualTo(choice);
  }

  private static QuoteIngestRequest request(String no, String code) {
    var request = new QuoteIngestRequest();
    request.setSourceType("EXCEL");
    request.setExternalFormNo(no);
    request.setOaNo(no);
    var header = new QuoteIngestHeaderRequest();
    header.setProcessCode("FI-SC-006");
    header.setApplyDate("2026-12-16");
    header.setCustomer("测试客户");
    header.setApplicantUnit("商用");
    header.setSourceCompany("测试公司");
    header.setSourceBusinessDivision("商用事业部");
    header.setExpenseProductCategory("商用直销产品");
    request.setHeader(header);
    for (int seq = 1; seq <= 3; seq++) {
      var line = new QuoteIngestItemRequest();
      line.setSeq(seq);
      line.setExternalLineId(String.valueOf(seq));
      line.setProductName("测试产品");
      line.setMaterialNo(seq < 3 ? code : code + "-OTHER");
      line.setSunlModel("OEM-MODEL");
      line.setBusinessType("批量品");
      request.getItems().add(line);
    }
    return request;
  }

  private static OaFormItem item(long id, String product) {
    var item = new OaFormItem();
    item.setId(id);
    item.setMaterialNo(product);
    item.setBusinessUnitType("COMMERCIAL");
    return item;
  }
}
