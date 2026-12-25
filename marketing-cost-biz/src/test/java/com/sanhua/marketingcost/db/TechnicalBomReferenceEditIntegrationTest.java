package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSaveRequest;
import com.sanhua.marketingcost.service.technicaldata.*;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomReferenceQuery.Candidate;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("integration")
class TechnicalBomReferenceEditIntegrationTest extends TechnicalCompleteBomFixture {
  private TechnicalBomSaveRequest reference(String edits) throws Exception {
    var request = new ObjectMapper().readValue("{\"edits\":" + edits + "}", TechnicalBomSaveRequest.class);
    var source = boms.reference(product, sample, ADMIN);
    request.setEntryMode("REFERENCE");
    request.setExpectedVersion(version());
    request.setReferenceCode(sample);
    request.setReferenceFingerprint(source.reference().fingerprint());
    var amounts = new LinkedHashMap<String,BigDecimal>();
    source.rows().forEach(row -> amounts.put(row.hierarchy(), row.quantity()));
    request.setQuantities(amounts);
    return request;
  }

  @Test void newManufacturingBranchWithCatalogAndManualPartsCanBeReopenedAndDeleted() throws Exception {
    var request = reference("""
        {"3":{"action":"ADD","manual":{"name":"气箱盖","model":"A-31","attribute":"制造件","unit":"件"}},
         "3.1":{"action":"ADD","materialCode":"%s"},
         "3.10":{"action":"ADD","manual":{"name":"粉末","model":"P-10","attribute":"采购件","unit":"千克"}}}
        """.formatted(material));
    request.getQuantities().putAll(Map.of("3", new BigDecimal("2"), "3.1", new BigDecimal("3"), "3.10", new BigDecimal("0.005")));
    var saved = boms.save(product, request, ADMIN);
    var read = boms.read(product, null, ADMIN).bom();
    assertThat(read.nodes()).extracting(n -> n.input().hierarchy()).containsExactly("1","2","2.1","3","3.1","3.10");
    assertThat(read.nodes().get(4).quantityPerTop()).isEqualByComparingTo("6");
    assertThat(read.nodes().getLast().quantityPerTop()).isEqualByComparingTo("0.010");
    assertThat(read.ready()).isTrue();
    var remove = reference("""
        {"2":{"action":"REMOVE"}}
        """);
    remove.getQuantities().keySet().removeAll(java.util.Set.of("2","2.1"));
    var after = boms.save(product, remove, ADMIN);
    assertThat(after.versionId()).isEqualTo(saved.versionId());
    assertThat(after.bom().nodes()).singleElement().satisfies(n -> {
      assertThat(n.input().materialCode()).isEqualTo(material);
      assertThat(n.quantityPerTop()).isEqualByComparingTo("2.5");
    });
    assertThat(boms.reference(product, sample, ADMIN).rows()).hasSize(3);
  }

  @Test void incompleteOrRecursiveChangesCannotOverwriteAValidDraft() throws Exception {
    var good = reference("""
        {"1":{"action":"REPLACE","manual":{"name":"线材","model":"W-20","attribute":"采购件","unit":"米"}}}
        """);
    boms.save(product, good, ADMIN);
    var stale = reference("{}");
    stale.setEdits(null);
    assertThatThrownBy(() -> boms.save(product, stale, ADMIN)).hasMessageContaining("刷新");
    var cycle = reference("""
        {"1.1":{"action":"ADD","materialCode":"%s"}}
        """.formatted(material));
    cycle.getQuantities().put("1.1", BigDecimal.ONE);
    assertThatThrownBy(() -> boms.save(product, cycle, ADMIN)).hasMessageContaining("上级");
    var incomplete = reference("""
        {"1":{"action":"REPLACE","manual":{"name":"线材","model":"W-20","attribute":"采购件","unit":" "}}}
        """);
    assertThatThrownBy(() -> boms.save(product, incomplete, ADMIN)).hasMessageContaining("用量单位");
    good.setExpectedVersion(version());
    good.getQuantities().put("1", BigDecimal.ZERO);
    assertThatThrownBy(() -> boms.save(product, good, ADMIN)).hasMessageContaining("大于 0");
    assertThat(boms.read(product, null, ADMIN).bom().nodes().getFirst().input().materialCode()).isEqualTo("W-20");
  }

  @Test void addingAnotherChildKeepsAnAlreadyConfirmedRawMaterial() throws Exception {
    var request = reference("""
        {"1":{"action":"REPLACE","manual":{"name":"新母件","model":"M-102","attribute":"制造件","unit":"只"}}}
        """);
    String raw = code + "-COPPER";
    jdbc.update("""
        INSERT INTO lp_material_scrap_effective_ref
          (effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type)
        VALUES(?,'FINANCE',?,?,'KG',1,'COMMERCIAL')
        """, month, raw, code + "-SCRAP");
    var use = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest.Item();
    use.setRawMaterialNo(raw);
    use.setRawUnit("kg");
    use.setGrossWeightKg(new BigDecimal("0.015"));
    use.setNetWeightG(new BigDecimal("10"));
    use.setProcessType("原材料加工");
    request.setMaterials(Map.of("1", use));
    var before = boms.save(product, request, ADMIN);
    assertThat(before.bom().nodes().get(1).input().materialCode()).isEqualTo(raw);
    var add = reference("""
        {"1":{"action":"REPLACE","manual":{"name":"新母件","model":"M-102","attribute":"制造件","unit":"只"}},
         "1.2":{"action":"ADD","materialCode":"%s"}}
        """.formatted(material));
    add.getQuantities().put("1.2", new BigDecimal("3"));
    var after = boms.save(product, add, ADMIN);
    assertThat(after.bom().nodes()).extracting(node -> node.input().hierarchy()).containsExactly("1","1.1","1.2","2","2.1");
    assertThat(after.bom().nodes().get(1).input().materialCode()).isEqualTo(raw);
    assertThat(after.bom().nodes().get(2).quantityPerTop()).isEqualByComparingTo("7.5");
    assertThat(boms.validateCurrent(repository.findProduct(product).orElseThrow(),
        repository.findVersion(after.versionId()).orElseThrow())).isEmpty();
  }

  @Test void nameModelAndNumberFindOnlyActivePartsInThisOrganization() {
    jdbc.update("""
        INSERT INTO lp_material_master_raw
          (material_code,material_name,material_model,unit,organization_code,import_batch_id,active_flag,main_category_code,shape_attr)
        VALUES (?,'样机吸附剂','M-A_02','千克','COMMERCIAL',?,1,'15','采购件'),
               (?,'样机吸附剂','M-AB02','件','PLATE',?,1,'15','采购件'),
               (?,'样机吸附剂','M-AC02','件','COMMERCIAL',?,0,'15','采购件')
        """, code + "-001", code, code + "-002", code, code + "-003", code);
    for (String term : java.util.List.of("机吸附", "m-a_0", code + "-00")) {
      assertThat(boms.searchReplacement(product, term, ADMIN)).as(term)
          .extracting(Candidate::code).containsExactly(code + "-001");
      assertThat(boms.search(product, term, ADMIN)).as(term)
          .extracting(Candidate::code).containsExactly(code + "-001");
    }
    assertThat(boms.searchReplacement(product, "剂", ADMIN)).extracting(Candidate::code).contains(code + "-001");
  }
}
