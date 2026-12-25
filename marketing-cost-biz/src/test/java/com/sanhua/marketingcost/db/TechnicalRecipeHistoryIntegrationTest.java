package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Component;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Option;
import com.sanhua.marketingcost.service.technicaldata.TechnicalRecipeHistory;
import com.sanhua.marketingcost.service.technicaldata.TechnicalRecipeHistory.Choice;
import com.sanhua.marketingcost.service.technicaldata.TechnicalRecipeHistory.Target;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class TechnicalRecipeHistoryIntegrationTest extends BomMapperTestBase {
  @Autowired JdbcTemplate jdbc;
  @Autowired TechnicalRecipeHistory history;

  private static final String A = "TEST-RESIN-A", B = "TEST-RESIN-B";
  private static final Target TARGET = new Target("COMMERCIAL", "210", "COMMERCIAL", "2026-12",
      List.of(component(A), component(B)));

  private static Component component(String id) {
    return new Component(id, id, "聚氨酯树脂", "千克", null,
        List.of(new Option(id, "聚氨酯树脂", "千克")), id);
  }

  @Test void listsBothNumberedAndModelOnlyQuoteProductsWithTheirOwnPerRecipeAmounts() {
    var numbered = quote("ONE", "FG-01", "FORM-01", "2026-11");
    row(numbered, B, "01", "0.00395369");
    row(numbered, A, "01", "0.00191631");
    var modelOnly = quote("TWO", null, "FORM-02", "2026-12");
    row(modelOnly, A, "02", "0.00000001");
    row(modelOnly, B, "02", "0.002");

    assertThat(history.find(TARGET, A, B)).containsExactly(
        new Choice(null, "FORM-02", "2026-12", Map.of(A, "0.00000001", B, "0.002")),
        new Choice("FG-01", "FORM-01", "2026-11", Map.of(A, "0.00191631", B, "0.00395369")));
  }

  @Test void oneFinishedProductCanSupplyBothGroupsButNotAcrossQuotesOrDifferentParentPositions() {
    String c = "TEST-EP-B", d = "TEST-EP-A";
    var target = new Target("COMMERCIAL", "210", "COMMERCIAL", "2026-12",
        List.of(component(A), component(B), component(c), component(d)));
    var all = quote("BOTH", null, "YCQC06H802", "2026-12");
    row(all, A, "PU", "0.00191631");
    row(all, B, "PU", "0.00395369");
    row(all, d, "EP", "0.000872");
    row(all, c, "EP", "0.00022037");
    var partial = quote("OTHER", "FG", "YCQC03L05", "2026-11");
    row(partial, A, "PU", "0.01");
    row(partial, B, "PU", "0.02");
    row(partial, c, "L", "0.03");
    row(partial, d, "R", "0.04");
    var different = quote("OTHER-QUOTE", "FG", "YCQC03L05", "2026-11");
    row(different, c, "EP", "0.03");
    row(different, d, "EP", "0.04");

    assertThat(history.find(target, List.of(A, B, c, d))).containsExactly(
        new Choice(null, "YCQC06H802", "2026-12",
            Map.of(A, "0.00191631", B, "0.00395369", c, "0.00022037", d, "0.000872")));
    assertThatIllegalArgumentException().isThrownBy(() -> history.find(target, List.of(A, B, d, c)));
    assertThatIllegalArgumentException().isThrownBy(() -> history.find(target, List.of(A, B, c, A)));
  }

  @Test void neverCombinesDifferentBranchesOrProductsOrUsesUnqualifiedRows() {
    var split = quote("SPLIT", "FG-SPLIT", null, "2026-11");
    row(split, A, "L", "0.001");
    row(split, B, "R", "0.002");
    row(quote("A", "FG-A", null, "2026-12"), A, "P", "0.01");
    row(quote("B", "FG-B", null, "2026-12"), B, "P", "0.02");
    for (String reason : List.of("FUTURE", "UNIT", "ZERO", "PRECISION", "VOID", "ORG", "DRAFT", "OLD")) {
      var rejected = quote(reason, "FG-" + reason, null, reason.equals("FUTURE") ? "2027-01" : "2026-12");
      row(rejected, A, "P", reason.equals("ZERO") ? "0" : reason.equals("PRECISION") ? "0.000000001" : "0.01");
      row(rejected, B, "P", "0.02");
      switch (reason) {
        case "UNIT" -> jdbc.update("UPDATE lp_quote_effective_bom_node SET material_unit='克' WHERE build_batch_id=?", rejected.order());
        case "VOID" -> jdbc.update("UPDATE oa_form SET deleted=1 WHERE oa_no=?", rejected.order());
        case "ORG" -> jdbc.update("UPDATE lp_quote_bom_monthly_snapshot SET material_organization_code='HOUSEHOLD' WHERE id=?", rejected.snapshot());
        case "DRAFT" -> jdbc.update("UPDATE lp_quote_bom_monthly_snapshot SET sync_status='DRAFT' WHERE id=?", rejected.snapshot());
        case "OLD" -> jdbc.update("UPDATE lp_quote_costing_workspace SET current_bom_build_batch_id=NULL WHERE oa_no=?", rejected.order());
      }
    }
    assertThat(history.find(TARGET, A, B)).isEmpty();
  }

  @Test void repeatedUseKeepsTheLatestIdenticalPairAndAllDifferentAmounts() {
    for (var m : List.of("2026-10", "2026-11", "2026-12")) {
      var p = quote("DUP-" + m, "FG", "M", m);
      row(p, B, "P", "0.004");
      row(p, A, "P", m.equals("2026-10") ? "0.003" : "0.002");
    }
    assertThat(history.find(TARGET, A, B)).containsExactly(
        new Choice("FG", "M", "2026-12", Map.of(A, "0.002", B, "0.004")),
        new Choice("FG", "M", "2026-10", Map.of(A, "0.003", B, "0.004")));
    assertThatIllegalArgumentException().isThrownBy(() -> history.find(TARGET, B, A));
    assertThatIllegalArgumentException().isThrownBy(() -> history.find(TARGET, A, "OTHER"));
    assertThatIllegalArgumentException().isThrownBy(() -> history.find(TARGET, A, A));
  }

  private record Product(long snapshot, String order, String code, String period) {}

  private Product quote(String id, String material, String model, String period) {
    String order = "RESIN-TEST-" + id;
    String code = material == null ? "MODEL:" + model : material;
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", order);
    jdbc.update("""
        INSERT INTO oa_form_item(oa_form_id,material_no,sunl_model,product_name,business_unit_type)
        SELECT id,?,?,'测试成品','COMMERCIAL' FROM oa_form WHERE oa_no=?
        """, material, model, order);
    long item = jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
    jdbc.update("""
        INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,
          business_unit_type,current_bom_build_batch_id) VALUES(?,?,?,?,'COMMERCIAL',?)
        """, order, item, code, period, order);
    jdbc.update("""
        INSERT INTO lp_quote_bom_monthly_snapshot(product_code,cost_period_month,price_org_code,
          business_unit_type,material_organization_code,sync_type,sync_status,active_flag,source_oa_form_item_id)
        VALUES(?,?,'210','COMMERCIAL','COMMERCIAL','AUTO','SUCCESS',1,?)
        """, code, period, item);
    return new Product(jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class), order, code, period);
  }

  private void row(Product p, String material, String branch, String qty) {
    jdbc.update("""
        INSERT INTO lp_quote_effective_bom_node(build_batch_id,origin_monthly_snapshot_id,effective_variant_hash,
          top_product_code,cost_period_month,price_org_code,node_key,parent_node_key,node_level,node_path,
          material_code,qty_per_parent,qty_per_top,effective_material_shape,shape_resolution_source,source_bom_type)
        VALUES(?,?,'test',?,?,'210',?,?,2,?,?,?,0.9,'PURCHASE','DEFAULT','U9')
        """, p.order(), p.snapshot(), p.code(), p.period(), branch + material, branch,
        "/" + p.code() + "/P@" + branch + "/" + material + "/", material, qty);
  }
}
