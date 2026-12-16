package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.db.OriginalPricingIntegrationTestBase;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import com.sanhua.marketingcost.service.quotebom.*;
import java.time.LocalDateTime;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class OemCompressorPricingIntegrationTest extends OriginalPricingIntegrationTestBase {
  @Autowired JdbcTemplate jdbc;
  @Autowired QuoteItemOemStore choices;
  @Autowired QuoteBomMonthlySnapshotMapper snapshots;
  @Autowired MonthlyBomSnapshotDetailService details;
  @Autowired OaMessageCodec codec;
  private OemCompressorPricing service;
  private final QuoteItemOem enabled = new QuoteItemOem(true, true);

  @BeforeEach void prepare() {
    service = new OemCompressorPricing(choices, jdbc, codec, snapshots, details);
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,material_model,organization_code,
            import_batch_id,active_flag,main_category_code,shape_attr,unit)
        VALUES ('TEST-C01','变频压缩机（整机）','OEM-M01','COMMERCIAL','OEM-T',1,'11','采购件','只')
        """);
    choices.save(93000L, 93001L, enabled);
  }

  private QuoteBomReadContext context(String code, String name) {
    var at = LocalDateTime.of(2026, 12, 15, 9, 0);
    return new QuoteBomReadContext(93000L, 93001L, "OEM-T", "2026-12", "COMMERCIAL",
        code, name, null, "OEM-M01", "210", "COMMERCIAL", at.toLocalDate(), at);
  }

  @Test void modelOnlyCompressorDoesNotDependOnFailedDrawingOrBom() {
    var at = LocalDateTime.of(2026, 12, 15, 15, 48);
    var line = new QuoteBomReadContext(93000L, 93001L, "OEM-T", "2026-12", "COMMERCIAL",
        "MODEL:DRIVER SET", "压缩机", null, "Driver set", "210", "COMMERCIAL", at.toLocalDate(), at);
    jdbc.update("INSERT INTO oa_form(id,oa_no,process_code,business_unit_type,deleted) VALUES(93000,'OEM-T','FI-SR-005','COMMERCIAL',0)");
    jdbc.update("INSERT INTO oa_form_item(id,oa_form_id,seq,product_name,sunl_model,business_unit_type,deleted) "
        + "VALUES(93001,93000,1,'压缩机','Driver set','COMMERCIAL',0)");
    jdbc.update("""
        INSERT INTO lp_drawing_verification_task
            (source_system, request_id, oa_no, oa_form_item_id, business_unit_type, material_org_code,
             price_org_code, accounting_month, drawing_no, input_snapshot_json, task_state, error_code, error_message, created_at, updated_at)
        VALUES ('OEM-T','OEM-T-FAILED','OEM-T',93001,'COMMERCIAL','COMMERCIAL','210','2026-12',
            'Driver set-MX','{}','FAILED','HTTP_ERROR','电子图库核验失败，HTTP 400',NOW(),NOW())
        """);
    var result = service.snapshot(line, "", "", true);
    assertThat(result).as("OEM 压缩机按型号直接取价，原图库 HTTP 400 不阻断").isNotNull();
    assertThat(result.getBomSource()).isEqualTo(QuoteItemOem.COMPRESSOR);
    assertThat(details.load(result.getId())).singleElement().satisfies(row -> {
      assertThat(row.getMaterialName()).isEqualTo("压缩机");
      assertThat(row.getMaterialSpec()).isEqualTo("Driver set");
      assertThat(row.getQtyPerTop()).isEqualByComparingTo("1");
    });
    assertThat(jdbc.queryForObject("SELECT task_state FROM lp_drawing_verification_task WHERE oa_form_item_id=93001",
        String.class)).isEqualTo("FAILED");
  }

  @Test void missingNameUsesExactModelAndOnlyOneIsolatedPurchasedUnit() {
    var line = context("MODEL:OEM-M01", "/");
    assertThat(service.snapshot(line, "", "", false)).isNull();
    var result = service.snapshot(line, "", "", true);
    assertThat(result.getBomSource()).isEqualTo(QuoteItemOem.COMPRESSOR);
    assertThat(result.getActiveFlag()).isZero();
    assertThat(details.load(result.getId())).singleElement().satisfies(row -> {
      assertThat(row.getMaterialCode()).isEqualTo("TEST-C01");
      assertThat(row.getMaterialName()).isEqualTo("变频压缩机（整机）");
      assertThat(row.getMaterialSpec()).isEqualTo("OEM-M01");
      assertThat(row.getShapeAttr()).isEqualTo("采购件");
      assertThat(row.getQtyPerTop()).isEqualByComparingTo("1");
    });
    assertThat(service.snapshot(line, "", "", false).getId()).isEqualTo(result.getId());
    choices.save(93000L, 93001L, QuoteItemOem.ORDINARY);
    assertThat(service.snapshot(line, "", "", true)).isNull();
    assertThat(details.load(result.getId())).hasSize(1);
  }

  @Test void oaNameAndSelectionControlTheDirectPurchase() {
    assertThat(service.resolve(context("TEST-C01", "电机"), enabled)).isNull();
    var line = context("TEST-C01", null);
    assertThat(service.resolve(line, QuoteItemOem.ORDINARY)).isNull();
    assertThat(service.resolve(line, enabled).material().name()).contains("压缩机");
    assertThat(service.snapshot(line, "", "", true).getBomVersion()).isEqualTo("OEM_DIRECT_V1");
  }

  @Test void ambiguousMasterNeverSelectsAnArbitraryCode() {
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,material_model,organization_code,
            import_batch_id,active_flag,main_category_code,shape_attr,unit)
        VALUES ('TEST-C02','变频压缩机','OEM-M01','COMMERCIAL','OEM-T',1,'11','采购件','只')
        """);
    assertThat(service.resolve(context("MODEL:OEM-M01", null), enabled)).isNull();
    var unit = service.resolve(context("MODEL:OEM-M01", "变频压缩机"), enabled).material();
    assertThat(unit.code()).isEmpty();
    assertThat(unit.model()).isEqualTo("OEM-M01");
  }
}
