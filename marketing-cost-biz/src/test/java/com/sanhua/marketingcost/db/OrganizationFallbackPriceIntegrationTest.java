package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.impl.OriginalLinkedRuleSnapshot;
import com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

@Tag("integration")
@SpringBootTest(properties={"srm.fixed-price.enabled=false","oa.person-directory.enabled=false",
    "oa.person-directory.run-at-startup=false","monthly-reprice.enabled=false",
    "cms.sync.publish.enabled=false","quote.drawing-verification.enabled=false"})
class OrganizationFallbackPriceIntegrationTest extends OriginalPricingIntegrationTestBase {
  @Autowired JdbcTemplate jdbc;
  @Autowired MakePartMaterialPriceResolveService manufacturingPrices;
  @Autowired MonthlyMaterialPrices monthly;
  @Autowired MonthlyPriceDocumentCodec codec;
  @Autowired PriceLinkedItemMapper linkedRules;
  @Autowired OriginalLinkedRuleSnapshot linkedSnapshots;
  @Autowired FinanceEffectivePriceService effectivePrices;
  @Autowired PlatformTransactionManager transactions;

  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyRepricePreparationService reprice;

  @ParameterizedTest @CsvSource({"210,220", "220,210"})
  void ordinaryZeroPriceStillUsesTheOtherOrganizationAndApprovalCutoff(String origin, String consumer) throws Exception {
    String code = "ZERO-" + UUID.randomUUID().toString().substring(0, 12);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type) VALUES(?,'COMMERCIAL')", code);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, code);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,'TOP','COMMERCIAL')", form);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("""
        INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,
        supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,
        remark,created_at,updated_at) VALUES(?,?,'补充配件','件',0,0,'S1','2026-10-01','2026-11-01',
        'COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM','GDJGCG05202609010001',NOW(),NOW())
        """, origin, code);
    for (String period : List.of("2026-09", "2026-10", "2026-11")) {
      var month = YearMonth.parse(period);
      var context = new MonthlyMaterialPrices.Context("COMMERCIAL", code, item, "TOP", month,
          month.atDay(15).atStartOfDay(), "test", consumer);
      var family = new MonthlyPriceFamilyKey(month, "COMMERCIAL", code, null, "件", "CNY", TaxBasis.EXCLUDED, null);
      var request = new MonthlyPriceRequest(family, consumer, NonCuConditions.empty(), BigDecimal.ONE);
      var result = reprice.preview(context, List.of(request));
      var line = result.lines().getFirst();
      if (period.equals("2026-09")) {
        assertThat(result.ready()).isFalse();
        assertThat(line.reason()).isEqualTo("MISSING");
      } else {
        assertThat(result.ready()).as(line.message()).isTrue();
        assertThat(line.price().fact().price()).isZero();
        assertThat(line.request().priceOrgCode()).isEqualTo(consumer);
        var selected = new ObjectMapper().readTree(line.price().fact().evidence().json()).at("/source/selected");
        assertThat(selected.path("orgCode").asText()).isEqualTo(origin);
        assertThat(selected.path("remark").asText()).isEqualTo("GDJGCG05202609010001");
      }
    }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",
        Long.class, code)).isZero();
  }

  @org.junit.jupiter.api.Test
  void monthlyUpgradesFollowTheActualQuantityWithoutChangingAnyPriorEvidence() throws Exception {
    String code = "BAND-" + UUID.randomUUID().toString().substring(0, 12);
    var month = YearMonth.parse(com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth());
    var context = new MonthlyMaterialPrices.Context("COMMERCIAL", code, 1L, "TOP", month,
        month.atDay(15).atStartOfDay(), "test", "220");
    var family = new MonthlyPriceFamilyKey(month, "COMMERCIAL", code, null, "件", "CNY", TaxBasis.EXCLUDED, null);
    var small = new MonthlyPriceRequest(family, "220", NonCuConditions.empty(), new BigDecimal("20"));
    var large = new MonthlyPriceRequest(family, "220", NonCuConditions.empty(), new BigDecimal("80"));
    jdbc.update("""
        INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,
        supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,
        created_at,updated_at) VALUES('220',?,'零件','件',7,0,'S1',?,'2099-01-01',
        'COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())
        """, code, month.atDay(1));
    var fixed = adoptAndRepeat(context, small, "PURCHASE_FIXED", "220", "7");
    String range = """
        INSERT INTO lp_price_range_item(org_code,supplier_code,supplier_name,material_code,material_name,unit,
            range_low,lower_inclusive,range_high,upper_inclusive,range_basis,price_excl_tax,effective_from,
            effective_to,business_unit_type,created_at,updated_at,source_sheet_name,source_cell_ref,import_batch_no)
        VALUES(?,'S1','S1',?,'零件','件',10,1,30,1,'QTY',?,?,'2099-01-01','COMMERCIAL',NOW(),NOW(),'数量','H8',?)
        """;
    jdbc.update(range, "210", code, 9, month.atDay(1), code);
    var other = adoptAndRepeat(context, small, "RANGE_QTY", "210", "9");
    jdbc.update(range, "220", code, 6, month.atDay(1), code);
    var local = adoptAndRepeat(context, small, "RANGE_QTY", "220", "6");
    var both = monthly.resolveCandidates(context, Set.of(small, large));
    assertThat(both.problems()).isEmpty();
    assertThat(both.values().get(small).selection()).isEqualTo(local);
    assertThat(both.values().get(large).selection()).isEqualTo(fixed);

    MonthlyQuotationSourceFixture.copperLinked(jdbc, linkedRules, linkedSnapshots, effectivePrices,
        transactions, code, month.toString(), "件");
    var linked = adoptAndRepeat(context, small, "LINKED", "210", "10");
    assertThat(monthly.resolveCandidates(context, Set.of(large)).values().get(large).selection()).isEqualTo(linked);
    var saved = monthly.readByIds("COMMERCIAL", List.of(fixed.monthlyPriceId(), other.monthlyPriceId(),
        local.monthlyPriceId(), linked.monthlyPriceId()));
    assertThat(saved.values()).containsExactlyInAnyOrder(fixed, other, local, linked);
  }

  private MonthlyAdoptionPlan.Selection adoptAndRepeat(MonthlyMaterialPrices.Context context, MonthlyPriceRequest request,
      String kind, String org, String price) throws Exception {
    var preview = reprice.preview(context, List.of(request));
    assertThat(preview.ready()).as(preview.lines().getFirst().message()).isTrue();
    var candidate = preview.lines().getFirst().price();
    assertThat(candidate.fact().price()).isEqualByComparingTo(price);
    var evidence = new ObjectMapper().readTree(candidate.fact().evidence().json());
    assertThat(evidence.path("sourceKind").asText()).isEqualTo(kind);
    assertThat(evidence.at("/source/selected/orgCode").asText()).isEqualTo(org);
    var use = new MonthlyAdoptionPlan.Use("root/item", request, request.priceBasisQuantity());
    var plan = new MonthlyAdoptionPlan(Map.of(request, candidate), List.of(use), Set.of());
    var result = monthly.adopt(context, plan).plan().selections().get(request);
    assertThat(result.monthlyPriceId()).isPositive();
    assertThat(monthly.resolveCandidates(context, Set.of(request)).values().get(request).selection()).isEqualTo(result);
    return result;
  }

  @ParameterizedTest @CsvSource({"false,false,0","true,false,0","true,true,0","true,true,1"})
  void plateManufacturingUsesCommercialFormulaBeforeLocalFixedPriceAndKeepsItsOwnOrganization(
      boolean localPrice, boolean adoptedFixed, int taxIncluded) throws Exception {
    String oa="ORG-"+UUID.randomUUID().toString().substring(0,12),raw=oa+"-301070077";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date=YearMonth.parse(month).atDay(15).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price,price_link_mode) VALUES(?,'COMMERCIAL',80000,'联动')",oa);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,oa);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')",form,oa);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag) VALUES(?,'紫铜带','KG','PLATE',?,1)",raw,oa);
    if(localPrice)jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('220',?,'本组织固定价','KG',7,?,'LOCAL',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",raw,taxIncluded,YearMonth.parse(month).atDay(1));
    Long fixedId=null;
    if(adoptedFixed) {
      var original=PricePrepareScenarioContext.oaLocked(item,"220");
      var fixed=manufacturingPrices.calculateMaterialUnitPrice(raw,month,date.toLocalDate(),date,oa,"COMMERCIAL",original,MakePartMaterialPriceResolveService.Purpose.MATERIAL);
      assertThat(fixed.getUnitPrice()).as(fixed.getRemark()).isEqualByComparingTo("7");
      var price=codec.decode(fixed.getEvidence().inputSnapshotJson(),MonthlyPreparationPrice.class);
      var first=original.monthlyPrices().get();
      first.consume("root/raw",price.value(),BigDecimal.ONE);
      fixedId=monthly.adopt(first.context(),first.plan()).plan().selections().get(price.request()).monthlyPriceId();
      assertThat(fixedId).isPositive();
    }
    MonthlyQuotationSourceFixture.copperLinked(jdbc,linkedRules,linkedSnapshots,effectivePrices,transactions,raw,month,"KG");
    var before=jdbc.queryForList("SELECT * FROM lp_price_linked_item WHERE material_code=?",raw);
    var scenario=PricePrepareScenarioContext.oaLocked(item,"220");
    var result=manufacturingPrices.calculateMaterialUnitPrice(raw,month,date.toLocalDate(),date,oa,"COMMERCIAL",scenario,MakePartMaterialPriceResolveService.Purpose.MATERIAL);
    assertThat(result.getUnitPrice()).as(result.getRemark()).isEqualByComparingTo("8");
    var captured=codec.decode(result.getEvidence().inputSnapshotJson(),MonthlyPreparationPrice.class);
    assertThat(captured.request().priceOrgCode()).isEqualTo("220");
    assertThat(captured.financialPrice()).isEqualByComparingTo("10");
    var source=new ObjectMapper().readTree(captured.selection().fact().evidence().json()).path("source").path("selected");
    assertThat(source.path("orgCode").asText()).isEqualTo("210");
    var session=scenario.monthlyPrices().get();
    session.consume("root/raw",captured.value(),new BigDecimal("3"));
    var adopted=monthly.adopt(session.context(),session.plan()).plan();
    var id=adopted.selections().get(captured.request()).monthlyPriceId();
    assertThat(id).isPositive();
    // Once adopted, later original/local prices do not replace this month's locked unit price.
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('220',?,'后到价格','KG',999,0,'LATER',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",raw,YearMonth.parse(month).atDay(1));
    var repeated=manufacturingPrices.calculateMaterialUnitPrice(raw,month,date.toLocalDate(),date,oa,"COMMERCIAL",PricePrepareScenarioContext.oaLocked(item,"220"),MakePartMaterialPriceResolveService.Purpose.MATERIAL);
    var saved=codec.decode(repeated.getEvidence().inputSnapshotJson(),MonthlyPreparationPrice.class);
    assertThat(saved.selection().monthlyPriceId()).isEqualTo(id);
    assertThat(saved.selection().fact()).isEqualTo(captured.selection().fact());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,raw)).isEqualTo(adoptedFixed?2:1);
    if(adoptedFixed) {
      assertThat(id).isNotEqualTo(fixedId);
      assertThat(monthly.readByIds("COMMERCIAL",Set.of(fixedId)).get(fixedId).fact().price()).isEqualByComparingTo("7");
    }
    assertThat(jdbc.queryForList("SELECT * FROM lp_price_linked_item WHERE material_code=?",raw)).isEqualTo(before);
  }
}
