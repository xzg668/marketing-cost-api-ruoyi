package com.sanhua.marketingcost.service.pricing.monthly;

import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyCostVersionIntegrationTest.*;
import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.PreparationBinding;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.Ordinary;
import com.sanhua.marketingcost.service.costing.MonthlyQuotationCosting;
import com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.testcontainers.utility.MountableFile;

/** A drawing can match a specification-only inquiry while the costed BOM row has its own code. */
@Tag("integration")
class DrawingHouseholdCostIntegrationTest {
  @BeforeAll static void start() throws Exception {
    HouseholdMonthlyDifferenceIntegrationTest.start();
    // Complete the minimal pricing database with the evidence required by the real drawing-link triggers.
    jdbc.execute("ALTER TABLE lp_bom_costing_row ADD oa_no VARCHAR(128), ADD price_org_code VARCHAR(16), ADD source_category VARCHAR(32)");
    jdbc.execute("""
        CREATE TABLE lp_quote_bom_preparation_record(
          active_flag INT, oa_form_item_id BIGINT, oa_no VARCHAR(128), cost_period_month VARCHAR(7),
          price_org_code VARCHAR(16), electronic_source_version_id BIGINT)
        """);
    jdbc.execute("""
        CREATE TABLE lp_electronic_drawing_source_node(
          supplement_version_id BIGINT, resolved_material_code VARCHAR(64), drawing_code VARCHAR(255))
        """);
    MYSQL.copyFileToContainer(MountableFile.forClasspathResource("db/V413__drawing_monthly_price_link_scope.sql"), "/tmp/drawing-scope.sql");
    var result = MYSQL.execInContainer("sh", "-c",
        "MYSQL_PWD=\"$MYSQL_ROOT_PASSWORD\" mysql -uroot --default-character-set=utf8mb4 mpp_cost_version_test < /tmp/drawing-scope.sql");
    assertThat(result.getExitCode()).withFailMessage(result.getStderr()).isZero();
  }

  @AfterAll static void finish() { stop(); }

  @Test void keepsTheCodedPartAndItsAnonymousInquiryThroughBothPreparationsAndHistory() throws Exception {
    var month = "2075-11";
    var material = code();
    var drawing = "COIL-" + UUID.randomUUID();
    HouseholdMonthlyDifferenceIntegrationTest.finance(month, 1, "90", "22");
    HouseholdModelMatchIntegrationTest.inquiry(null, drawing, month, "18.9343");
    var source = HouseholdModelMatchIntegrationTest.specificationRequest(month, drawing);
    var selected = HouseholdModelMatchIntegrationTest.adopt(source).selections().get(source);
    var request = source.forDrawing(material, drawing, drawing);
    var plan = HouseholdModelMatchIntegrationTest.planFor(request, selected);
    var customer = new CustomerMaterialPrices(d("120000"), d("28000"), null, null, null, null, "联动");
    var pair = MonthlyScenarioTestSupport.create(null).calculateMaterials(plan.selections(), customer, Map.of())
        .get(selected.monthlyPriceId());
    var value = new QuotationPriceSession.Value(request, selected, pair.financialPrice(), pair.customerPrice());
    var path = "root/HH";
    var snapshot = codec.encode(MonthlyPreparationPrice.of(value, path, d("2.5"))
        .withInputs(MonthlyPreparationInputs.captureDirect(plan, path)));
    var version = versionService.createRunning("COIL-" + UUID.randomUUID(), 1L, "TOP", month, month, "FIN", "COMMERCIAL");
    version.setFinancePricePrepareNo("FIN");
    version.setOaPricePrepareNo("OA");
    versionMapper.updateById(version);
    jdbc.update("""
        INSERT INTO lp_bom_costing_row(id,material_code,business_unit_type,shape_attr,material_spec,
          oa_form_item_id,top_product_code,period_month,oa_no,price_org_code,source_category)
        VALUES(101,?,'COMMERCIAL','采购件',?,1,'TOP',?,?,'210','E_DRAWING_NODE')
        """, material, drawing, month, version.getOaNo());
    jdbc.update("INSERT INTO lp_quote_bom_preparation_record VALUES(1,1,?,?,'210',7)", version.getOaNo(), month);
    jdbc.update("INSERT INTO lp_electronic_drawing_source_node VALUES(7,?,?)", material, drawing);
    long finance = prepare(version, request, "FIN", path, d("2.5"), pair.financialPrice());
    long quote = prepare(version, request, "OA", path, d("2.5"), pair.customerPrice());
    for (var id : List.of(finance, quote)) {
      var row = prepareMapper.selectById(id);
      row.setMaterialCode(material);
      row.setBomRowId(101L);
      row.setInputSnapshotJson(snapshot);
      row.setResultRefType(MonthlyPreparationPrice.KIND);
      row.setResultRefId(selected.monthlyPriceId());
      row.setMonthlyPriceId(selected.monthlyPriceId());
      row.setMonthlyPricingType("HOUSEHOLD_INQUIRY");
      prepareMapper.updateById(row);
    }

    var prepared = new MonthlyQuotationCosting(prepareMapper, costing, codec, new ObjectMapper().findAndRegisterModules())
        .materials(version);
    var z = BigDecimal.ZERO;
    var ordinary = new Ordinary(List.of(), z, z, z, z, z, BigDecimal.ONE, z, z, z, z);
    var bindings = Map.of(path, new PreparationBinding(finance, quote));

    // A genuinely changed BOM row still blocks the write, including the part snapshot.
    jdbc.update("UPDATE lp_bom_costing_row SET material_code=? WHERE id=101", code());
    assertThatThrownBy(() -> costing.calculateAndSaveMaterials("COMMERCIAL", version.getId(), prepared.plan(),
        ordinary, null, customer, bindings))
        .isInstanceOf(IllegalStateException.class).hasMessage("部品展示资料与本次BOM料号不一致");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE cost_run_version_id=?",
        Long.class, version.getId())).isZero();
    jdbc.update("UPDATE lp_bom_costing_row SET material_code=? WHERE id=101", material);

    var saved = costing.calculateAndSaveMaterials("COMMERCIAL", version.getId(), prepared.plan(), ordinary,
        null, customer, bindings);
    var part = jdbc.queryForMap("""
        SELECT part_code,part_drawing_no,bom_row_id,monthly_price_id,qty,amount
          FROM lp_cost_run_part_item WHERE cost_run_version_id=?
        """, version.getId());
    assertThat(part).containsEntry("part_code", material).containsEntry("part_drawing_no", drawing)
        .containsEntry("bom_row_id", 101L).containsEntry("monthly_price_id", selected.monthlyPriceId());
    var history = costing.read("COMMERCIAL", version.getId()).snapshot();
    assertThat(history).isEqualTo(saved.snapshot());
    var line = history.calculation().household().getFirst();
    assertThat(line.materialCode()).isEqualTo(material);
    assertThat(line.quantity()).isEqualByComparingTo("2.5").isEqualByComparingTo((BigDecimal) part.get("qty"));
    assertThat(line.amount()).isEqualByComparingTo((BigDecimal) part.get("amount"));
    assertThat(priceStorage.readByIds("COMMERCIAL", Set.of(selected.monthlyPriceId())).getFirst().family())
        .isEqualTo(source.family());
  }
}
