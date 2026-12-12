package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.YearMonth;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Browser, HTTP and persistence checks share a disposable commercial quote. */
@Tag("integration")
@EnabledIfSystemProperty(named = "direct.package.browser.state", matches = ".+")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
    "server.address=127.0.0.1", "app.cors.allowed-origins=http://127.0.0.1:15381",
    "integration.oa-person-directory.enabled=false", "integration.oa-person-directory.run-at-startup=false",
    "cms.sync-publish.enabled=false", "srm.fixed-price.enabled=false", "quote.drawing-verification.enabled=false"})
class DirectPackageCostingBrowserSession extends OriginalPricingIntegrationTestBase {
  @DynamicPropertySource
  static void pricingMonth(DynamicPropertyRegistry registry) {
    registry.add("monthly.reprice.go-live-months.COMMERCIAL", CostPricingPeriodUtils::currentPricingMonth);
  }

  @Autowired JdbcTemplate jdbc;
  @Autowired BomRawHierarchyMapper hierarchy;
  @LocalServerPort int port;

  @Test void browserSession() throws Exception {
    String code = "DIRECT-PACK-" + UUID.randomUUID().toString().substring(0, 8);
    String part = code + "-PART";
    String month = CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(1).atTime(12, 0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", code);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, code);
    jdbc.update("""
        INSERT INTO oa_form_item(oa_form_id,material_no,product_name,business_unit_type,shipping_fee)
        VALUES(?,?,?,'COMMERCIAL',0)
        """, form, code, code);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    var sources = new OrdinaryCostingTestSources(jdbc, hierarchy);
    sources.ordinarySources(code, part, form, date);
    sources.comparisonFixedPrice(part, "2", date);
    jdbc.update("DELETE FROM lp_bom_raw_hierarchy WHERE top_product_code=? AND material_code IN (?,?)",
        code, code + "-ZERO-PACK", code + "-ZERO-CHILD");
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET child_type='STANDARD' WHERE top_product_code=? AND level>0", code);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181811432',unit='千克' WHERE material_code=?", part);
    jdbc.update("UPDATE lp_price_fixed_item SET unit='千克' WHERE material_code=?", part);
    jdbc.update("""
        INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,parent_material_no,
          child_material_no,child_material_name,stock_unit,issue_unit,bom_purpose,bom_version,child_seq,qty_per_parent,
          parent_base_qty,effective_from,effective_to,child_type)
        SELECT source_import_batch_id,'U9',NOW(),price_org_code,parent_code,material_code,material_name,
          '千克','千克',bom_purpose,bom_version,sort_seq,qty_per_parent,1,effective_from,effective_to,'NORMAL'
        FROM lp_bom_raw_hierarchy WHERE top_product_code=? AND level>0
        """, code);
    jdbc.update("""
        INSERT INTO lp_product_property(business_unit_type,property_year,product_code,product_attr,business_division)
        VALUES('COMMERCIAL',?,?,'标准品','测试')
        """, date.getYear(), code);
    jdbc.update("""
        INSERT INTO cms_product_subject_cost_raw(import_batch_id,row_no,period,parent_code,source_row_id,
          second_subject_code,material_price,material_price_yuan,business_unit_type)
        VALUES(1,2,?,?,?,'0201',0,0,'COMMERCIAL')
        """, month, code, code + "-AUX");
    long aux = jdbc.queryForObject("SELECT id FROM cms_product_subject_cost_raw WHERE source_row_id=?",
        Long.class, code + "-AUX");
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,subject_name,
          source_table,source_row_ids,amount_yuan,business_unit_type)
        VALUES(?,'AUX_SUBJECT',?,?,'0201','工艺辅料','cms_product_subject_cost_raw',?,0,'COMMERCIAL')
        """, date.getYear(), code, month, Long.toString(aux));
    String username = "admin";
    String password = UUID.randomUUID().toString();
    jdbc.update("""
        UPDATE sys_user SET password=?,business_unit_type='COMMERCIAL'
        WHERE user_id=1 AND user_name='admin'
        """, new BCryptPasswordEncoder().encode(password));
    var json = new ObjectMapper();
    Path state = Path.of(System.getProperty("direct.package.browser.state"));
    Files.createFile(state, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
    Files.writeString(state, json.writeValueAsString(Map.of("apiPort", port, "username", username,
        "password", password, "oaNo", code, "part", part, "formId", form, "itemId", item, "month", month)));
    var release = Path.of(state + ".release");
    long deadline = System.nanoTime() + Duration.ofMinutes(20).toNanos();
    while (!Files.exists(release) && System.nanoTime() < deadline) Thread.sleep(200);
    assertThat(Files.exists(release)).isTrue();
    var result = json.readTree(Files.readString(release));
    assertThat(result.path("passed").asBoolean()).isTrue();
    long costVersion = result.path("costVersionId").asLong();
    long effective = jdbc.queryForObject("SELECT effective_version_id FROM lp_quote_tech_product WHERE oa_form_item_id=?",
        Long.class, item);
    assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(packaging_json,'$.directAmount')) "
        + "FROM lp_quote_tech_data_version WHERE id=? AND version_status='SUBMITTED'", BigDecimal.class, effective))
        .isEqualByComparingTo("2.375");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_package_item WHERE version_id=?",
        Integer.class, effective)).isZero();
    assertThat(jdbc.queryForObject("""
        SELECT amount FROM lp_cost_run_cost_item
        WHERE cost_run_version_id=? AND cost_code='OTHER_EXP_PACKAGE' AND source_id=?
        """, BigDecimal.class, costVersion, effective)).isEqualByComparingTo("2.375");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?",
        Integer.class, item)).isOne();
    Files.writeString(Path.of(state + ".verified"), json.writeValueAsString(Map.of("passed", true,
        "itemId", item, "month", month, "technicalVersionId", effective, "costVersionId", costVersion,
        "packageFee", "2.375", "packagePartRows", 0)));
  }
}
