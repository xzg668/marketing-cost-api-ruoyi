package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomReferenceEdit;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSaveRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.service.FormalBomReadService;
import com.sanhua.marketingcost.service.technicaldata.*;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomReferenceQuery.Candidate;
import java.math.BigDecimal;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

@Tag("integration")
class TechnicalBomReferenceEditIntegrationTest extends TechnicalCompleteBomFixture {
  @Autowired TechnicalBomContextQuery contexts;
  @Autowired TechnicalBomReferenceQuery references;
  @Autowired FormalBomReadService formal;
  @Autowired OaMessageCodec json;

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

  private TechnicalBomSaveRequest resume(TechnicalBomApplicationService.Response saved) {
    var request = new TechnicalBomSaveRequest();
    request.setEntryMode("REFERENCE");
    request.setExpectedVersion(saved.rowVersion());
    var bom = saved.bom();
    request.setReferenceCode(bom.reference().productCode());
    request.setReferenceFingerprint(bom.reference().fingerprint());
    request.setReplacements(bom.replacements());
    request.setEdits(bom.edits());
    var quantities = new LinkedHashMap<String,BigDecimal>();
    bom.nodes().forEach(node -> quantities.put(node.input().hierarchy(), node.input().quantity()));
    request.setQuantities(quantities);
    return request;
  }

  @Test void savedBranchRetainsItsOwnChildAndUsageUntilTheTechnicianChoosesAgain() throws Exception {
    String branch = code + "-BR", oldChild = code + "-A", newChild = code + "-B";
    var sources = new OrdinaryCostingTestSources(jdbc,hierarchy);
    sources.ordinarySources(branch, oldChild, form, java.time.YearMonth.parse(month).atDay(1).atTime(12,0));
    jdbc.update("DELETE FROM lp_bom_raw_hierarchy WHERE top_product_code=? AND material_code LIKE '%-ZERO-%'",branch);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET child_type='STANDARD' WHERE top_product_code=?",branch);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=0.76,qty_per_top=0.76 WHERE top_product_code=? AND material_code=?",branch,oldChild);
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,
            active_flag,main_category_code,shape_attr,production_division,product_attr)
        VALUES(?,?,'件','COMMERCIAL',?,1,'15','采购件',?,'标准品')
        """, newChild,newChild,branch,branch);
    var first = reference("{}");
    first.setReplacements(Map.of("1",branch));
    first.getQuantities().put("2",BigDecimal.ONE);
    var check = boms.checkReference(product,first,ADMIN);
    check.rows().forEach(row -> first.getQuantities().put(row.hierarchy(),row.quantity()));
    assertThat(first.getQuantities().get("1.1")).isEqualByComparingTo("0.76");
    var saved = boms.save(product,first,ADMIN);

    assertThat(jdbc.update("""
        UPDATE lp_bom_raw_hierarchy SET material_code=?,material_name=?,path=?,qty_per_parent=0.25,qty_per_top=0.25
        WHERE top_product_code=? AND material_code=?
        """,newChild,newChild,"/"+branch+"/"+newChild+"/",branch,oldChild)).isOne();
    var live = boms.reference(product,branch,ADMIN).rows().getFirst();
    assertThat(live.materialCode()).isEqualTo(newChild);
    assertThat(live.quantity()).isEqualByComparingTo("0.25");
    var next = resume(boms.read(product,null,ADMIN));
    next.getQuantities().put("2.1",new BigDecimal("1.1"));
    var inspected = boms.checkReference(product,next,ADMIN);
    assertThat(inspected.rows().get(1).materialCode()).isEqualTo(oldChild);
    assertThat(boms.read(product,null,ADMIN)).isEqualTo(saved);
    var after = boms.save(product,next,ADMIN);
    var child = after.bom().nodes().get(1);
    assertThat(child.input().materialCode()).isEqualTo(oldChild);
    assertThat(child.quantityPerParent()).isEqualByComparingTo("0.76");
    assertThat(child.quantityPerTop()).isEqualByComparingTo("1.90");
    assertThat(after.bom().nodes().getLast().quantityPerParent()).isEqualByComparingTo("1.1");
    assertThat(boms.validateCurrent(repository.findProduct(product).orElseThrow(),
        repository.findVersion(after.versionId()).orElseThrow())).isEmpty();

    // 主动点同一个参考成品，清除旧换件，再换入同一个制造件，才采用今天的下级和用量。
    var reset = boms.save(product,reference("{}"),ADMIN);
    assertThat(reset.bom().replacements()).isEmpty();
    assertThat(reset.bom().nodes().getFirst().input().materialCode()).isEqualTo(material);
    var latest = resume(reset);
    latest.setReplacements(Map.of("1",branch));
    boms.checkReference(product,latest,ADMIN).rows().forEach(row -> latest.getQuantities().put(row.hierarchy(),row.quantity()));
    var fresh = boms.save(product,latest,ADMIN).bom().nodes().get(1);
    assertThat(fresh.input().materialCode()).isEqualTo(newChild);
    assertThat(fresh.quantityPerParent()).isEqualByComparingTo("0.25");
  }

  /** 用旧版格式独立生成昨天的草稿，不依赖测试运行日期或服务端的兼容代码。 */
  private TechnicalBomSaveRequest previousDayDraft() throws Exception {
    var request = reference("""
        {"1":{"action":"REPLACE","manual":{"name":"线材","model":"W-20","attribute":"采购件","unit":"米"}}}
        """);
    request.getQuantities().put("1", new BigDecimal("3.5"));
    var saved = boms.save(product, request, ADMIN);
    var context = contexts.read(repository.findTask(task).orElseThrow(),
        repository.findProduct(product).orElseThrow()).context();
    var source = references.read(context, sample);
    var lines = formal.readReference(sample, month, "主制造", context.bomEffectiveDate(), context.organization()).lines();
    var date = context.bomEffectiveDate().minusDays(1);
    String legacy = json.dataFingerprint(List.of(context.organization(), date, lines, source.rows(), source.sourceLines()));
    jdbc.update("""
        UPDATE lp_quote_tech_data_version
        SET technical_bom_json = JSON_SET(technical_bom_json,
            '$.reference.effectiveDate', ?, '$.reference.fingerprint', ?)
        WHERE id = ? AND product_id = ? AND version_status = 'DRAFT'
        """, date.toString(), legacy, saved.versionId(), product);
    request.setExpectedVersion(saved.rowVersion());
    request.setReferenceFingerprint(legacy);
    return request;
  }

  @Test void previewUsesCurrentPackagingBranchWhenOriginalAssigneeHasNoSeparatePackagingForm() throws Exception {
    createFixture(true);
    jdbc.update("UPDATE lp_quote_tech_data_version SET packaging_json=NULL WHERE product_id=?", product);
    jdbc.update("DELETE FROM lp_quote_tech_package_item WHERE version_id IN (SELECT id FROM lp_quote_tech_data_version WHERE product_id=?)", product);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET required_flag=1, assignee_user_id=1, assignee_name='管理员',
            module_status='PENDING', current_version_id=NULL, reference_source_type=NULL
        WHERE product_id=? AND module_type='PACKAGE'
        """, product);
    var saved = boms.save(product, reference("""
        {"1":{"action":"REPLACE","manual":{"name":"待补用料的制造件","model":"M-102","attribute":"制造件","unit":"只"}}}
        """), ADMIN);
    assertThat(saved.bom().ready()).isFalse();
    var packaging = taskRepository.findModules(product).stream()
        .filter(m -> "PACKAGE".equals(m.getModuleType())).findFirst().orElseThrow();
    assertThat(TechnicalBomModuleCoverage.covered(packaging)).isTrue();

    assertThat(previewPackaging(reference("{}"))).isEqualTo(TechnicalDataAvailability.AVAILABLE);
    var remove = reference("""
        {"2":{"action":"REMOVE"}}
        """);
    remove.getQuantities().keySet().removeAll(java.util.Set.of("2", "2.1"));
    assertThat(previewPackaging(remove)).isEqualTo(TechnicalDataAvailability.MISSING);
    assertThat(boms.read(product, null, ADMIN)).isEqualTo(saved);
  }

  private TechnicalDataAvailability previewPackaging(TechnicalBomSaveRequest request) {
    var inputs = new TechnicalDataPreviewRequest.Inputs(null, null, null, null, null, null, null, null, null, request);
    var preview = temporaryBoms.preview(item,
        new TechnicalDataPreviewRequest(month, "COMMERCIAL", "210", product, version(), null, inputs), ADMIN);
    assertThat(preview.calculation()).as("当前树应可预览 %s", preview.issues()).isNotNull();
    return preview.calculation().materialSources().stream()
        .filter(f -> f.moduleType() == TechnicalDataModuleType.PACKAGE)
        .findFirst().orElseThrow().availability();
  }

  @Test void oldDraftAllowsAddingAChildWithoutLosingTheExistingReplacement() throws Exception {
    var request = previousDayDraft();
    var before = boms.read(product, null, ADMIN);
    var changes = new LinkedHashMap<>(request.getEdits());
    changes.put("2.2", new TechnicalBomReferenceEdit("ADD", material, null));
    request.setEdits(changes);
    request.getQuantities().put("2.2", BigDecimal.ONE);
    var checked = boms.checkReference(product, request, ADMIN);
    assertThat(checked.issues()).isEmpty();
    assertThat(boms.read(product, null, ADMIN).bom()).isEqualTo(before.bom());
    var saved = boms.save(product, request, ADMIN);
    assertThat(saved.versionId()).isEqualTo(before.versionId());
    assertThat(saved.bom().reference()).isEqualTo(checked.reference());
    assertThat(saved.bom().reference().fingerprint()).isEqualTo(request.getReferenceFingerprint());
    assertThat(saved.bom().nodes()).extracting(n -> n.input().hierarchy()).containsExactly("1", "2", "2.1", "2.2");
    assertThat(saved.bom().nodes().getFirst().input().materialCode()).isEqualTo("W-20");
    assertThat(saved.bom().nodes().getFirst().quantityPerParent()).isEqualByComparingTo("3.5");
    assertThatThrownBy(() -> boms.save(product, request, ADMIN)).hasMessageContaining("其他会话");
  }

  @Test void explicitSelectionStillChecksForAChangeBeforeSavingOverADraft() throws Exception {
    var saved = boms.save(product, reference("{}"), ADMIN);
    var selection = reference("{}");
    assertThat(jdbc.update("""
        UPDATE lp_bom_raw_hierarchy SET qty_per_parent = qty_per_parent + 1
        WHERE top_product_code = ? AND material_code = ? AND level = 1
        """, sample, material)).isOne();
    assertThatThrownBy(() -> boms.checkReference(product, selection, ADMIN)).hasMessageContaining("参考BOM已变化");
    assertThatThrownBy(() -> boms.save(product, selection, ADMIN)).hasMessageContaining("参考BOM已变化");
    assertThat(boms.read(product, null, ADMIN)).isEqualTo(saved);
    var retained = boms.save(product, resume(saved), ADMIN);
    assertThat(retained.bom().nodes()).isEqualTo(saved.bom().nodes());
  }

  @Test void changedOriginalQuantityDoesNotReplaceTheOldDraftOrItsManualEdits() throws Exception {
    var request = previousDayDraft();
    var before = boms.read(product, null, ADMIN);
    assertThat(jdbc.update("""
        UPDATE lp_bom_raw_hierarchy SET qty_per_parent = qty_per_parent + 1
        WHERE top_product_code = ? AND material_code = ? AND level = 1
        """, sample, material)).isOne();
    var checked = boms.checkReference(product,request,ADMIN);
    assertThat(checked.rows().getFirst().materialCode()).isEqualTo("W-20");
    assertThat(boms.read(product, null, ADMIN)).isEqualTo(before);
    var retained = boms.save(product,request,ADMIN);
    assertThat(retained.bom().nodes()).isEqualTo(before.bom().nodes());
    var latest = boms.save(product,reference("{}"),ADMIN);
    assertThat(latest.bom().nodes().getFirst().quantityPerParent()).isEqualByComparingTo("3.5");
    assertThat(latest.bom().nodes().getFirst().input().materialCode()).isEqualTo(material);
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
