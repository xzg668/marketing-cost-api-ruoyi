package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.CmsCostSourceEffectiveMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.math.BigDecimal;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.annotation.Transactional;

@Tag("integration")
@Transactional
class TechnicalDataSalaryReferenceQueryIntegrationTest extends BomMapperTestBase {
  @Autowired TechnicalDataSalarySourceQuery query;
  @Autowired ApprovedReferenceWages approvedWages;
  @Autowired CmsCostSourceEffectiveMapper cms;
  @Autowired MaterialMasterRawMapper materials;
  private final String key = "TW13-" + UUID.randomUUID().toString().substring(0, 8);
  private final QuoteTechTask task = new QuoteTechTask();
  private final QuoteTechProduct target = new QuoteTechProduct();

  @BeforeEach void setup() {
    task.setApplicableOrgCode("210"); task.setBusinessUnitType("COMMERCIAL");
    target.setMaterialNo(key + "-TARGET"); target.setAccountingMonth("2026-09");
    var material = new MaterialMasterRaw(); material.setMaterialCode(key + "-REF");
    material.setMaterialName("工资参考成品"); material.setMaterialModel(key + "-MODEL");
    material.setOrganizationCode("COMMERCIAL"); material.setActiveFlag(1);
    material.setSourceType("EXCEL"); material.setImportBatchId(key); materials.insert(material);
  }

  @Test void referenceAndCostingUseSelectedAnnualSourcesWithIndependentPeriodsAndUnscaledYuan() {
    source("DIRECT", "4.050877", 2026, "2026-11", "COMMERCIAL");
    source("INDIRECT", "0.099600", 2026, "2026-01", "COMMERCIAL");
    source("DIRECT", "999", 2025, "2025-01", "COMMERCIAL");
    source("DIRECT", "888", 2026, "2026-01", "HOUSEHOLD");
    var selected = query.searchReferences(task, target, key + "-MODEL", "REFERENCE", false).getFirst();
    assertThat(selected.materialNo()).isEqualTo(key + "-REF");
    assertThat(selected.issues()).isEmpty();
    assertThat(selected.direct().sourcePeriod()).isEqualTo("2026-11");
    assertThat(selected.indirect().sourcePeriod()).isEqualTo("2026-01");
    assertThat(selected.direct().amountYuan().add(selected.indirect().amountYuan())).isEqualByComparingTo("4.150477");
    assertThat(query.requireReference(task, target, selected.materialNo(), selected.fingerprint(), "REFERENCE")).isEqualTo(selected);
    assertThat(cms.selectSalarySources(2026, "COMMERCIAL", List.of(key + "-REF")))
        .extracting(CmsCostSourceEffective::getId).containsExactly(selected.direct().sourceId(), selected.indirect().sourceId());
    assertThat(query.read(target.getMaterialNo(), 2026, "COMMERCIAL")).isEmpty();
  }

  @Test void singleSalaryCannotStandInForBothButUploadCanReferenceOnlyIndirectAndZeroIsValid() {
    source("INDIRECT", "0", 2026, "2026-02", "COMMERCIAL");
    var incomplete = query.searchReferences(task, target, key, "REFERENCE", false).getFirst();
    assertThat(incomplete.issues()).contains("参考成品缺少直接人工工资");
    assertThatThrownBy(() -> query.requireReference(task, target, incomplete.materialNo(), incomplete.fingerprint(), "REFERENCE"))
        .hasMessageContaining("缺少直接人工工资");
    var indirect = query.searchReferences(task, target, key, "UPLOAD", false).getFirst();
    assertThat(indirect.issues()).isEmpty();
    assertThat(indirect.direct()).isNull();
    assertThat(indirect.indirect().amountYuan()).isZero();
    assertThat(query.requireReference(task, target, indirect.materialNo(), indirect.fingerprint(), "UPLOAD")).isEqualTo(indirect);
  }

  @Test void changedAmountsInvalidPeriodsAndForeignYearCannotReuseTheSelectedReference() {
    var direct = source("DIRECT", "4", 2026, "2026-01", "COMMERCIAL");
    source("INDIRECT", "0.1", 2026, "2026-02", "COMMERCIAL");
    var chosen = query.searchReferences(task, target, key, "REFERENCE", false).getFirst();
    direct.setAmountYuan(new BigDecimal("5")); cms.updateById(direct);
    assertThatThrownBy(() -> query.requireReference(task, target, chosen.materialNo(), chosen.fingerprint(), "REFERENCE"))
        .isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("已变化");
    direct.setPeriod("2025-12"); cms.updateById(direct);
    var december = query.searchReferences(task, target, key, "REFERENCE", false).getFirst();
    assertThat(december.issues()).isEmpty();
    assertThat(december.direct().sourcePeriod()).isEqualTo("2025-12");
    assertThat(query.requireReference(task, target, december.materialNo(), december.fingerprint(), "REFERENCE"))
        .isEqualTo(december);
    direct.setPeriod("2025-11"); cms.updateById(direct);
    assertThat(query.searchReferences(task, target, key, "REFERENCE", false).getFirst().issues())
        .contains("直接人工工资来源期间超出本核算年度的 CMS 取数范围");
    target.setAccountingMonth("2027-01");
    assertThat(query.searchReferences(task, target, key, "REFERENCE", false)).isEmpty();
    assertThatThrownBy(() -> query.requireReference(task, target, chosen.materialNo(), chosen.fingerprint(), "REFERENCE"))
        .hasMessageContaining("缺少");
  }

  @Test void laterQuotesUseTheApprovedDirectAdjustmentUntilFinanceChoosesAnotherMonth() {
    var direct = source("DIRECT", "7.199122", 2026, "2025-12", "COMMERCIAL");
    source("INDIRECT", "0.1789", 2026, "2025-12", "COMMERCIAL");
    var selected = query.searchReferences(task, target, key, "REFERENCE", false).getFirst();
    var approved = new TechnicalDataSalaryContent.ApprovedDirect(113L, "2025-12", direct.getAmountYuan(),
        new TechnicalDataSalaryContent.DirectAdjustment("FACTOR", new BigDecimal("1.1")));
    var approvals = org.mockito.Mockito.mock(ApprovedReferenceWages.class);
    org.mockito.Mockito.when(approvals.find(List.of(selected.materialNo()), 2026, "COMMERCIAL"))
        .thenReturn(java.util.Map.of(selected.materialNo(), approved));
    var codec = new TechnicalDataVersionContentCodec(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
    var resolver = new TechnicalReferenceWages(codec, null, cms,
        org.mockito.Mockito.mock(com.sanhua.marketingcost.service.costing.CmsCompositionReader.class), approvals);
    var first = technicalWage(10L, "DIRECT", selected, codec);
    var next = technicalWage(20L, "DIRECT", selected, codec);
    for (var line : List.of(first, next)) {
      assertThat(resolver.resolve(line, 2026, "COMMERCIAL").amount()).isEqualByComparingTo("7.919034");
      assertThat(codec.salaryEvidence(line).sourceAmount()).isEqualByComparingTo("7.199122");
    }
    var indirect = technicalWage(11L, "INDIRECT", selected, codec);
    assertThat(resolver.resolve(indirect, 2026, "COMMERCIAL").amount()).isEqualByComparingTo("0.1789");
    assertThat(resolver.resolve(next, 2027, "COMMERCIAL").amount()).isEqualByComparingTo("7.199122");
    assertThat(resolver.resolve(next, 2026, "HOUSEHOLD").amount()).isEqualByComparingTo("7.199122");
    direct.setDefaultFlag(0);
    direct.setPeriod("2026-02");
    direct.setAmountYuan(new BigDecimal("8.1"));
    cms.updateById(direct);
    assertThat(resolver.resolve(next, 2026, "COMMERCIAL").amount()).isEqualByComparingTo("8.1");
  }

  @Test void twoQuotesUsingTheSameReferenceFollowBothFinanceSelections() {
    var direct = source("DIRECT", "4.65", 2026, "2025-12", "COMMERCIAL");
    var indirect = source("INDIRECT", "0.03", 2026, "2025-12", "COMMERCIAL");
    var saved = query.searchReferences(task, target, key, "REFERENCE", false).getFirst();
    var codec = new TechnicalDataVersionContentCodec(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules());
    var resolver = new TechnicalReferenceWages(codec, null, cms,
        org.mockito.Mockito.mock(com.sanhua.marketingcost.service.costing.CmsCompositionReader.class),approvedWages);
    var directLine = technicalWage(10L, "DIRECT", saved, codec);
    var indirectLine = technicalWage(11L, "INDIRECT", saved, codec);
    var secondQuote = technicalWage(20L, "DIRECT", saved, codec);
    direct.setDefaultFlag(0); direct.setPeriod("2026-01"); direct.setAmountYuan(new BigDecimal("4.61"));
    cms.updateById(direct);
    assertThat(resolver.resolve(indirectLine,2026,"COMMERCIAL").financePeriod()).isNull();
    indirect.setDefaultFlag(0); indirect.setPeriod("2026-03"); indirect.setAmountYuan(new BigDecimal("0.12"));
    cms.updateById(indirect);
    for (var line : List.of(directLine, secondQuote)) {
      var adopted = resolver.resolve(line,2026,"COMMERCIAL");
      assertThat(adopted.amount()).isEqualByComparingTo("4.61");
      assertThat(adopted.financePeriod().period()).isEqualTo("2026-01");
      assertThat(codec.salaryEvidence(line).sourceAmount()).isEqualByComparingTo("4.65");
    }
    var adopted = resolver.resolve(indirectLine,2026,"COMMERCIAL");
    assertThat(adopted.amount()).isEqualByComparingTo("0.12");
    assertThat(adopted.financePeriod().period()).isEqualTo("2026-03");
    assertThat(resolver.resolve(indirectLine,2026,"HOUSEHOLD").financePeriod()).isNull();
    assertThat(resolver.resolve(indirectLine,2027,"COMMERCIAL").financePeriod()).isNull();
  }

  private com.sanhua.marketingcost.entity.QuoteTechSalaryItem technicalWage(long id, String type,
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryCmsSource source, TechnicalDataVersionContentCodec codec) {
    var item = new com.sanhua.marketingcost.entity.QuoteTechSalaryItem();
    var evidence = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSalaryContent.ItemEvidence(type,source,null);
    item.setId(id); item.setLaborType(type); item.setAmount(evidence.sourceAmount());
    item.setSourceReferenceId("CMS_SALARY:" + evidence.cmsItem().sourceId());
    item.setSourceSnapshotJson(codec.salaryEvidenceJson(evidence));
    return item;
  }

  private CmsCostSourceEffective source(String type, String amount, int year, String period, String unit) {
    var row = new CmsCostSourceEffective(); row.setCostYear(year); row.setBusinessUnitType(unit);
    row.setSourceType("SALARY_" + type); row.setParentCode(key + "-REF"); row.setPeriod(period);
    row.setSubjectCode("DIRECT".equals(type) ? "0301" : "0302");
    row.setSubjectName("DIRECT".equals(type) ? "直接人工工资" : "辅助人员工资");
    row.setSourceTable("DIRECT".equals(type) ? "cms_workshop_labor_raw" : "cms_product_subject_cost_raw");
    row.setSourceRowIds("11,12"); row.setAmountYuan(new BigDecimal(amount)); cms.insert(row); return row;
  }
}
