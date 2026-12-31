package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.math.BigDecimal;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class TechnicalDataAuxiliarySourceQueryIntegrationTest extends BomMapperTestBase {
  @Autowired private TechnicalDataAuxiliarySourceQuery query;
  @Autowired private CmsCostSourceEffectiveMapper cms;
  @Autowired private MaterialMasterRawMapper materials;
  @Autowired private com.sanhua.marketingcost.mapper.AuxCostItemMapper costingAux;
  private final QuoteTechTask task = new QuoteTechTask();
  private final QuoteTechProduct product = new QuoteTechProduct();
  private String key;

  @BeforeEach void setup() {
    key = "TW11-" + UUID.randomUUID().toString().substring(0, 8);
    task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210");
    product.setAccountingMonth("2026-09"); product.setMaterialNo(key + "-TARGET");
    for (String suffix : new String[]{"A", "B"}) {
      var material = new MaterialMasterRaw(); material.setMaterialCode(key + "-" + suffix);
      material.setMaterialName("参考成品" + suffix); material.setMaterialModel(key + "-MODEL-" + suffix);
      material.setOrganizationCode("COMMERCIAL"); material.setActiveFlag(1); material.setSourceType("EXCEL");
      material.setImportBatchId(key); materials.insert(material);
    }
  }

  @Test void selectedProductUsesOnlyCurrentYearUnitAndNonfutureAuxSubjectsWithoutScalingAmounts() {
    source("A", "OK1", "清洗辅料", "1.25", 2026, "2026-08", "COMMERCIAL", "AUX_SUBJECT");
    source("A", "OK2", "工具辅料", "0.5", 2026, "2026-09", "COMMERCIAL", "AUX_SUBJECT");
    source("A", "PKG", " 包装辅料 ", "999", 2026, "2026-09", "COMMERCIAL", "AUX_SUBJECT");
    source("A", "FUTURE", "未来辅料", "999", 2026, "2026-10", "COMMERCIAL", "AUX_SUBJECT");
    source("A", "OLD", "往年辅料", "999", 2025, "2025-09", "COMMERCIAL", "AUX_SUBJECT");
    source("A", "FOREIGN", "其他事业部", "999", 2026, "2026-09", "PLATE", "AUX_SUBJECT");
    source("A", "SALARY", "直接人工", "999", 2026, "2026-09", "COMMERCIAL", "SALARY_DIRECT");
    source("B", "OTHER", "另一成品", "999", 2026, "2026-09", "COMMERCIAL", "AUX_SUBJECT");
    var candidates = query.search(task, product, key + "-MODEL-A", false);
    assertThat(candidates).hasSize(1);
    var source = candidates.getFirst(); assertThat(source.materialNo()).isEqualTo(key + "-A");
    assertThat(source.items()).hasSize(2).extracting(row -> row.subjectCode()).containsExactly("OK1", "OK2");
    assertThat(source.items().get(0).sourceAmount()).isEqualByComparingTo("1.25");
    assertThat(source.items().get(1).sourceAmount()).isEqualByComparingTo("0.5");
    assertThat(query.require(task, product, source.materialNo(), source.fingerprint())).isEqualTo(source);
    assertThat(costingAux.selectEffectiveAuxCostItems(2026, java.util.List.of(key + "-A"), "COMMERCIAL", "2026-09"))
        .extracting(row -> row.getAuxSubjectCode()).containsExactly("OK1", "OK2");
    assertThat(costingAux.selectEffectiveAuxCostItems(2026, java.util.List.of(key + "-A"), "COMMERCIAL", "2026-08"))
        .extracting(row -> row.getAuxSubjectCode()).containsExactly("OK1");
    assertThat(query.search(task, product, key + "-B", false).getFirst().items()).hasSize(1);
  }

  @Test void sourceChangeEmptyScopeAndMissingSubjectCannotBecomeValidReference() {
    var sourceRow = source("A", "CLEAN", "清洗辅料", "0", 2026, "2026-08", "COMMERCIAL", "AUX_SUBJECT");
    var selected = query.search(task, product, key + "-A", false).getFirst();
    assertThat(query.require(task, product, selected.materialNo(), selected.fingerprint()).items().getFirst().sourceAmount()).isZero();
    cms.update(null, Wrappers.<CmsCostSourceEffective>lambdaUpdate().eq(CmsCostSourceEffective::getId, sourceRow.getId())
        .set(CmsCostSourceEffective::getAmountYuan, new BigDecimal("12")));
    assertThatThrownBy(() -> query.require(task, product, selected.materialNo(), selected.fingerprint())).hasMessageContaining("已变化");
    product.setAccountingMonth("2026-07");
    assertThatThrownBy(() -> query.require(task, product, selected.materialNo(), selected.fingerprint())).hasMessageContaining("没有可用");
    product.setAccountingMonth("2026-09");
    cms.update(null, Wrappers.<CmsCostSourceEffective>lambdaUpdate().eq(CmsCostSourceEffective::getId, sourceRow.getId())
        .set(CmsCostSourceEffective::getSubjectName, ""));
    var incomplete = query.search(task, product, key + "-A", false).getFirst();
    assertThatThrownBy(() -> query.require(task, product, incomplete.materialNo(), incomplete.fingerprint())).hasMessageContaining("科目编码或名称");
    task.setBusinessUnitType("PLATE"); task.setApplicableOrgCode("220");
    assertThat(query.search(task, product, key + "-A", false)).isEmpty();
    assertThatThrownBy(() -> query.require(task, product, selected.materialNo(), selected.fingerprint())).hasMessageContaining("没有可用");
  }

  @Autowired private org.springframework.jdbc.core.JdbcTemplate jdbc;

  @Test void aPageOfProductsReadsSubjectsAndMastersInBatchesAndKeepsEachProductsEvidence() {
    for (String suffix : new String[]{"B", "A", "C", "D", "E", "F"}) {
      source(suffix, "02", "工具辅料", "0.5", 2026, "2026-09", "COMMERCIAL", "AUX_SUBJECT");
      source(suffix, "01", "辅料" + suffix, "1.25", 2026, "2026-08", "COMMERCIAL", "AUX_SUBJECT");
    }
    long before = selects();
    var results = query.search(task, product, key, false);
    assertThat(selects() - before).as("候选、科目和料品各批读一次").isLessThanOrEqualTo(3);
    assertThat(results).hasSize(6);
    for (int i = 0; i < results.size(); i++) {
      var result = results.get(i);
      String suffix = String.valueOf((char) ('A' + i));
      assertThat(result.materialNo()).isEqualTo(key + "-" + suffix);
      assertThat(result.name()).isEqualTo(i < 2 ? "参考成品" + suffix : null);
      assertThat(result.items()).extracting(item -> item.subjectName()).containsExactly("辅料" + suffix, "工具辅料");
      assertThat(query.require(task, product, result.materialNo(), result.fingerprint())).isEqualTo(result);
    }
  }

  @Test void referenceUsesOwnSurfaceBranchesAndKeepsGrossManualAndPriorPeriod() {
    var base = new MaterialMasterRaw();
    base.setMaterialCode(key + "-0304"); base.setMaterialName("烧结基座");
    base.setOrganizationCode("COMMERCIAL"); base.setActiveFlag(1); base.setSourceType("EXCEL");
    base.setImportBatchId(key); materials.insert(base);
    var gross = new BigDecimal("1.426482");
    String productNo = key + "-A";
    var effective = source("A", "0202", "表面处理类", "1.426482", 2026, "2026-04", "COMMERCIAL", "AUX_SUBJECT");
    effective.setSourceTable("cms_product_subject_cost_raw");
    source("A", "0205", "气体类", "0.025101", 2026, "2026-04", "COMMERCIAL", "AUX_SUBJECT");
    source("B", "0202", "表面处理类", "5", 2026, "2026-04", "COMMERCIAL", "AUX_SUBJECT");
    // CMS 分行转元，1.338326 + 0.088156 和按合计转元相差 0.000001 元。
    jdbc.update("""
        INSERT INTO cms_product_subject_cost_raw(import_batch_id,row_no,period,parent_code,second_subject_code,
          material_price,material_price_yuan,path,source_row_id,business_unit_type)
        VALUES(1,1,'2026-04',?,'0202',133.832556,1.338326,?,UUID(),'COMMERCIAL'),
              (1,2,'2026-04',?,'0202',8.815573,0.088156,?,UUID(),'COMMERCIAL')
        """, productNo, productNo+"(×1)→"+key+"-0304(×2)→镀金(×1)→020201(自身)(133.832556)",
             productNo, productNo+"(×1)→普通零件(×1)→020201(自身)(8.815573)");
    effective.setSourceRowIds("[101,102]"); cms.updateById(effective);
    var results = query.search(task, product, key + "-MODEL", false);
    assertThat(results).hasSize(2);
    var candidate = results.stream().filter(row -> productNo.equals(row.materialNo())).findFirst().orElseThrow();
    assertThat(results.stream().filter(row -> !productNo.equals(row.materialNo())).findFirst().orElseThrow()
        .items().getFirst().surface().issue()).contains("明细不全");
    var selected = query.require(task, product, productNo, candidate.fingerprint());
    var item = selected.items().getFirst();
    assertThat(selected.items().getLast().surface()).isNull();
    assertThat(item.sourceAmount()).isEqualByComparingTo(gross);
    assertThat(item.surface().excludedAmount()).isEqualByComparingTo("1.338326");
    assertThat(item.adopted(gross)).isEqualByComparingTo("0.088156");
    assertThat(item.adopted(item.adopted(gross))).isEqualByComparingTo("0.088156");
    assertThat(item.adopted(BigDecimal.ZERO)).isEqualByComparingTo("0");
    assertThat(item.adopted(new BigDecimal("0.09"))).isEqualByComparingTo("0.09");
    var legacy = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataAuxiliaryContent.CmsEvidence(
        productNo, "原参考", "型号", "历史指纹", item.withSurface(null));
    var reviewed = query.reviewed("COMMERCIAL", legacy, gross);
    assertThat(reviewed.item().adopted(gross)).isEqualByComparingTo("0.088156");
    jdbc.update("DELETE FROM cms_product_subject_cost_raw WHERE parent_code=?", productNo);
    assertThat(query.reviewed("COMMERCIAL", reviewed, gross)).isSameAs(reviewed);
    assertThat(query.reviewed("COMMERCIAL", legacy, BigDecimal.ZERO)).isSameAs(legacy);
    assertThatThrownBy(() -> query.reviewed("COMMERCIAL", legacy, gross).item().adopted(gross))
        .hasMessageContaining("明细不全");
  }

  private long selects() {
    return Long.parseLong(jdbc.queryForMap("SHOW SESSION STATUS LIKE 'Com_select'").get("Value").toString());
  }

  private CmsCostSourceEffective source(String suffix, String subject, String name, String amount,
      int year, String period, String businessUnit, String type) {
    var row = new CmsCostSourceEffective(); row.setCostYear(year); row.setSourceType(type); row.setParentCode(key + "-" + suffix);
    row.setPeriod(period); row.setSubjectCode(subject); row.setSubjectName(name); row.setAmountYuan(new BigDecimal(amount));
    row.setSourceTable("cms_aux_material_cost"); row.setSourceRowIds("[1]"); row.setDefaultFlag(0);
    row.setConfirmedBy("TW11"); row.setBusinessUnitType(businessUnit); cms.insert(row); return row;
  }
}
