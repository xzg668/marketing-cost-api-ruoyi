package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.priceprepare.PricePreparePlanItem;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.service.NormalMaterialPricePrepareStrategy;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

@Tag("integration")
@org.junit.jupiter.api.TestMethodOrder(org.junit.jupiter.api.MethodOrderer.OrderAnnotation.class)
@org.springframework.boot.test.context.SpringBootTest(webEnvironment=org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT)
@TestPropertySource(properties = {"srm.fixed-price.enabled=false", "oa.person-directory.enabled=false",
    "oa.person-directory.run-at-startup=false", "monthly-reprice.enabled=false", "cms.sync.publish.enabled=false",
    "quote.drawing-verification.enabled=false"})
class MonthlyQuotationPreparationIntegrationTest extends OriginalPricingIntegrationTestBase {
  static final java.nio.file.Path HOUSEHOLD_FILES = temporaryHouseholdFiles();
  private static java.nio.file.Path temporaryHouseholdFiles() {
    try { return java.nio.file.Files.createTempDirectory("mpp12-household-"); }
    catch (java.io.IOException failure) { throw new ExceptionInInitializerError(failure); }
  }
  @org.springframework.test.context.DynamicPropertySource
  static void householdFiles(org.springframework.test.context.DynamicPropertyRegistry registry) {
    registry.add("price.household.workbooks-root", HOUSEHOLD_FILES::toString);
    registry.add("app.cors.allowed-origins",()->"http://127.0.0.1:"+OdsBrowserAcceptance.FRONTEND_PORT);
  }
  @Autowired JdbcTemplate jdbc;
  @Autowired MonthlyMaterialPrices monthly;
  @Autowired NormalMaterialPricePrepareStrategy normal;
  @Autowired com.sanhua.marketingcost.service.PricePrepareService preparations;
  @Autowired com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService workbench;
  @Autowired com.sanhua.marketingcost.mapper.BomCostingRowMapper bomRows;
  @Autowired com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService manufacturingPrices;
  @Autowired com.sanhua.marketingcost.service.MakePartPricePrepareStrategy manufacturing;
  @Autowired com.sanhua.marketingcost.mapper.BomU9SourceMapper u9Rows;
  @Autowired com.sanhua.marketingcost.mapper.MaterialScrapRefMapper scrapMappings;
  @Autowired com.sanhua.marketingcost.mapper.BomRawHierarchyMapper rawHierarchy;
  @Autowired com.sanhua.marketingcost.service.PackageComponentPricePrepareStrategy packaging;
  @Autowired com.sanhua.marketingcost.mapper.PackageComponentSnapshotMapper packageSnapshots;
  @Autowired com.sanhua.marketingcost.mapper.PackageComponentSnapshotDetailMapper packageDetails;
  @Autowired com.sanhua.marketingcost.service.FinancePricePrepareService financePreparations;
  @Autowired com.sanhua.marketingcost.mapper.PriceLinkedItemMapper linkedRules;
  @Autowired com.sanhua.marketingcost.service.impl.OriginalLinkedRuleSnapshot linkedSnapshots;
  @Autowired com.sanhua.marketingcost.service.pricing.FinanceEffectivePriceService effectivePrices;
  @Autowired org.springframework.transaction.PlatformTransactionManager transactions;
  @Autowired com.sanhua.marketingcost.service.costing.MonthlyCostVersionService monthlyCosts;
  @Autowired com.sanhua.marketingcost.service.QuoteCostRunVersionService costVersions;
  @Autowired com.sanhua.marketingcost.mapper.QuoteCostRunVersionMapper versionRows;
  @Autowired com.sanhua.marketingcost.mapper.PricePrepareItemMapper preparedRows;
  @Autowired com.sanhua.marketingcost.service.QuoteCuAdjustmentCalcService quotationCosting;
  @Autowired com.sanhua.marketingcost.mapper.OaFormMapper oaForms;
  @Autowired com.sanhua.marketingcost.mapper.OaFormItemMapper oaItems;
  @Autowired com.sanhua.marketingcost.service.QuoteCuMaterialDiffService materialDifferences;
  @Autowired com.sanhua.marketingcost.service.QuoteProductBomCostingBuildService costingBoms;
  @Autowired com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper preparationRecords;
  @Autowired com.sanhua.marketingcost.mapper.QuoteEffectiveBomNodeMapper effectiveNodes;
  @Autowired com.sanhua.marketingcost.mapper.BomSettlementRuleMapper settlementRules;
  @Autowired com.sanhua.marketingcost.service.pricing.household.HouseholdInquiryService householdInquiries;
  @Autowired com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway monthlyU9;
  @Autowired com.sanhua.marketingcost.service.MaterialPricePriorityService priorities;
  @Autowired com.sanhua.marketingcost.security.JwtUtils jwt;
  @Autowired HouseholdMonthlyPriceSource householdSource;
  @Autowired com.sanhua.marketingcost.service.pricing.invoice.InvoicePriceService invoiceImports;
  @Autowired com.sanhua.marketingcost.service.pricing.inquiry.InquiryPriceService inquiryImports;
  @Autowired com.sanhua.marketingcost.service.financefactor.FinanceFactorPublicationService inquiryFinance;
  @Autowired com.sanhua.marketingcost.service.CostInputRevisionService invoiceInputRevisions;
  @org.springframework.boot.test.web.server.LocalServerPort int httpPort;

  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyRepriceContractService repriceContracts;
  @Autowired com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper repriceTasks;
  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService repriceCosting;
  @Autowired com.sanhua.marketingcost.config.MonthlyRepriceProperties repriceProperties;
  @Autowired com.sanhua.marketingcost.service.QuoteCostRunWorkbenchService ordinaryWorkbench;
  @Autowired com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService repriceSnapshotDetails;
  @Autowired com.sanhua.marketingcost.service.ingest.QuoteBomStatusService repriceBomStatus;
  @Autowired com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver repriceBomContext;

  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyRepriceWorkflowService repriceWorkflow;
  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonInputs comparisonInputs;
  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService comparisonService;
  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyRepriceDispatchService repriceDispatch;
  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl quotationControl;
  @Autowired com.sanhua.marketingcost.service.reprice.MonthlyRepriceCheckService repriceChecks;

  @Autowired com.sanhua.marketingcost.service.impl.CostRunPublicInputPreparation preparedCostInputs;

  private void compareRepriceCalculation(com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcResult ordinary,
      long formId,long itemId,String month,String prepareNo) {
    var form=oaForms.selectById(formId);var item=oaItems.selectById(itemId);
    var context=repriceBomContext.resolveWithExistingCostPeriod(form,item,month);
    var bom=repriceBomStatus.prepareMonthlyReprice(form,item,context);
    var input=new com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation("MRP1130-"+UUID.randomUUID(),
        new com.sanhua.marketingcost.service.reprice.MonthlyRepriceContract.ObjectIdentity("COMMERCIAL",form.getOaNo(),itemId).key(),
        new com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomService.Input(form,item,context),bom,
        YearMonth.parse(month).atDay(25).atTime(12,0));
    var prepared = preparedCostInputs.prepare(List.of(new com.sanhua.marketingcost.service.impl.CostRunPublicInputPreparation.Request(
        input.costContext(),Set.of(context.productCode())))).getFirst();
    input = input.withPreparedInputs(prepared);
    // This comparison exercises real preparation/arithmetic/publication, not queue acceptance or
    // director confirmation. Its narrowly owned queue fixture is removed after the comparison;
    // both independently saved cost versions remain available to subsequent assertions.
    jdbc.update("INSERT INTO lp_monthly_reprice_batch(reprice_no,pricing_month,price_as_of_time,business_unit_type,status,contract_version,go_live_month,result_revision,check_status,total_count,scope_version,source_count,unresolved_source_count) VALUES(?,?,?,'COMMERCIAL','RUNNING',1,?,0,'PENDING',1,1,1,0)",
        input.repriceNo(),month,input.priceAsOfTime(),month);
    long batchId = jdbc.queryForObject("SELECT id FROM lp_monthly_reprice_batch WHERE reprice_no=?",Long.class,input.repriceNo());
    jdbc.update("INSERT INTO lp_monthly_reprice_result(reprice_no,reuse_batch_id,pricing_month,business_unit_type,oa_no,oa_form_item_id,product_code,calc_object_key,source_cost_version_id,contract_version,calc_status,customer_identity_source,customer_identity_value,merged_source_count) VALUES(?,?,?,'COMMERCIAL',?,?,?,?,?,1,'PENDING','OA_HEADER_CUSTOMER',?,1)",
        input.repriceNo(),batchId,month,form.getOaNo(),itemId,context.productCode(),input.objectKey(),ordinary.version().getId(),"fixture-"+formId);
    try {
    var repriced=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        form,item,month,prepareNo,input.objectKey(),null,true,input));
    assertThat(repriced.version().getRepriceNo()).isEqualTo(input.repriceNo());
    var comparisonInput=comparisonInputs.load("COMMERCIAL",List.of(repriced.version())).getFirst();
    assertThat(comparisonInput.saved().parts()).hasSameSizeAs(repriced.costResult().getPartItems());
    assertThat(comparisonInput.saved().snapshot().calculation().totalCost()).isEqualByComparingTo(ordinary.totalCost());
    assertThat(repriced.totalCost()).isEqualByComparingTo(ordinary.totalCost());
    assertThat(repriced.finalQuoteAmount()).isEqualByComparingTo(ordinary.finalQuoteAmount());
    assertThat(repriced.cuMaterialAdjustment()).isEqualByComparingTo(ordinary.cuMaterialAdjustment());
    assertThat(repriced.costResult().getCostItems()).extracting(v->List.of(v.getCostCode(),String.valueOf(v.getAmount())))
        .containsExactlyElementsOf(ordinary.costResult().getCostItems().stream().map(v->List.of(v.getCostCode(),String.valueOf(v.getAmount()))).toList());
    assertThat(repriced.costResult().getPartItems()).extracting(v->List.of(v.getPartCode(),String.valueOf(v.getPartQty()),String.valueOf(v.getAmount())))
        .containsExactlyElementsOf(ordinary.costResult().getPartItems().stream().map(v->List.of(v.getPartCode(),String.valueOf(v.getPartQty()),String.valueOf(v.getAmount()))).toList());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_monthly_reprice_compute_group WHERE batch_id=? AND status='SUCCESS' AND attempt_count=1",Integer.class,batchId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_monthly_reprice_result WHERE reuse_batch_id=? AND compute_group_id IS NOT NULL",Integer.class,batchId)).isEqualTo(1);
    } finally {
      jdbc.update("DELETE FROM lp_monthly_reprice_result WHERE reuse_batch_id=?",batchId);
      jdbc.update("DELETE FROM lp_monthly_reprice_compute_group WHERE batch_id=?",batchId);
      jdbc.update("DELETE FROM lp_monthly_reprice_batch WHERE id=?",batchId);
    }
  }


  @org.junit.jupiter.api.Order(0)
  @Test void sameCustomerRowsUseLatestSourceAndPreserveBothOrdinaryResults() {
    String key="MRP06-"+UUID.randomUUID().toString().substring(0,8), material=key+"-PART";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date=YearMonth.parse(month).atDay(25).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price,customer) VALUES(?,'COMMERCIAL',80000,'MRP-CUSTOMER')",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')",form,key);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
        +"VALUES('210',?,?,'件',11.3,0,'MRP06-S',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",material,material,date.toLocalDate().withDayOfMonth(1));
    ordinarySources(key,material,form,date);buildOriginalFixture(form,item,key,month,date,material,Map.of());
    var request=new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key);request.setOaFormItemId(item);request.setTopProductCode(key);request.setPeriodMonth(month);
    request.setPriceAsOfTime(date);request.setBusinessUnitType("COMMERCIAL");
    var prepared=generateThroughWorkbench(request);
    var original=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form),oaItems.selectById(item),month,prepared.getPrepareNo(),key,null,true));
    jdbc.update("UPDATE lp_quote_cost_run_version SET status='SUCCESS',trial_finished_at=NOW(6) WHERE id=?",original.version().getId());
    // A second consumer shares the exact monthly fact, while keeping its own preparation and result.
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')",form,key);
    long second=jdbc.queryForObject("SELECT MAX(id) FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    var record=new com.sanhua.marketingcost.entity.QuoteBomPreparationRecord();
    record.setOaFormId(form);record.setOaFormItemId(second);record.setOaNo(key);record.setQuoteProductCode(key);
    record.setPriceOrgCode("210");record.setMaterialOrganizationCode("COMMERCIAL");record.setProductType("NON_BARE");
    record.setCostPeriodMonth(month);record.setPreparationStatus("READY");record.setActiveFlag(1);preparationRecords.insert(record);
    costingBoms.buildFromEffectiveBom(second,key+"-EFFECTIVE");
    request.setOaFormItemId(second);var secondPrepared=generateThroughWorkbench(request);
    var secondOriginal=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form),oaItems.selectById(second),month,secondPrepared.getPrepareNo(),key+"-SECOND",null,true));
    jdbc.update("UPDATE lp_quote_cost_run_version SET status='SUCCESS',trial_finished_at=NOW(6) WHERE id=?",secondOriginal.version().getId());
    var versionsBefore=jdbc.queryForList("SELECT * FROM lp_quote_cost_run_version WHERE id IN (?,?) ORDER BY id",original.version().getId(),secondOriginal.version().getId());
    var itemsBefore=jdbc.queryForList("SELECT * FROM oa_form_item WHERE id IN (?,?) ORDER BY id",item,second);
    var workspacesBefore=jdbc.queryForList("SELECT * FROM lp_quote_costing_workspace WHERE oa_form_item_id IN (?,?) ORDER BY id",item,second);
    var rowsBefore=jdbc.queryForList("SELECT * FROM lp_bom_costing_row WHERE oa_form_item_id IN (?,?) AND calculation_scope='' ORDER BY id",item,second);
    var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("MRP06-DIRECTOR","",
        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_BU_DIRECTOR")));
    auth.setDetails(Map.of("businessUnitType","COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    repriceProperties.setGoLiveMonths(Map.of("COMMERCIAL",month));repriceProperties.setEnabled(true);
    var batch=repriceWorkflow.start().batch();
    assertThat(repriceWorkflow.start().batch().getRepriceNo()).isEqualTo(batch.getRepriceNo());
    assertThat(batch.getSourceCount()).isEqualTo(2);assertThat(batch.getTotalCount()).isEqualTo(1);
    assertThat(batch.getUnresolvedSourceCount()).isZero();
    assertThat(quotationControl.blocked("COMMERCIAL")).isTrue();
    assertThat(quotationControl.blocked("HOUSEHOLD")).isFalse();
    var tasks=repriceTasks.tasks(batch.getRepriceNo());assertThat(tasks).hasSize(1);
    var task=tasks.getFirst();assertThat(task.getOaFormItemId()).isEqualTo(second);
    var leased=claimSavedRepriceTask(batch.getRepriceNo(),task.getId());
    var repriced=repriceCosting.execute(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService.Lease.from(leased));
    assertThat(repriced.version().getOaFormItemId()).isEqualTo(second);
    assertThat(repriced.version().getTotalCost()).isEqualByComparingTo(secondOriginal.totalCost());
    assertThat(repriced.version().getFinalQuoteAmount()).isEqualByComparingTo(secondOriginal.finalQuoteAmount());
    assertThat(repriced.version().getCuMaterialAdjustment()).isEqualByComparingTo(secondOriginal.cuMaterialAdjustment());
    var expected=monthlyCosts.read("COMMERCIAL",secondOriginal.version().getId());
    assertThat(repriced.parts()).extracting(p->List.of(p.getPartCode(),p.getQty().stripTrailingZeros(),p.getUnitPrice().stripTrailingZeros(),p.getAmount().stripTrailingZeros()))
        .containsExactlyElementsOf(expected.parts().stream().map(p->List.of(p.getPartCode(),p.getQty().stripTrailingZeros(),p.getUnitPrice().stripTrailingZeros(),p.getAmount().stripTrailingZeros())).toList());
    assertThat(repriced.costs()).extracting(c->Arrays.asList(c.getCostCode(),c.getBaseAmount(),c.getRate(),c.getAmount()))
        .containsExactlyElementsOf(expected.costs().stream().map(c->Arrays.asList(c.getCostCode(),c.getBaseAmount(),c.getRate(),c.getAmount())).toList());
    assertThat(repriceCosting.execute(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService.Lease.from(leased)).version().getId()).isEqualTo(repriced.version().getId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE reprice_no=?",Integer.class,batch.getRepriceNo())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_monthly_reprice_source WHERE batch_id=? AND object_id IS NOT NULL",Integer.class,batch.getId())).isEqualTo(2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_monthly_reprice_compute_group WHERE batch_id=? AND status='SUCCESS' AND attempt_count=1",Integer.class,batch.getId())).isEqualTo(1);
    assertThat(ordinaryWorkbench.getCostRun(key,item,month).getCurrentDisplayVersion().getId()).isEqualTo(original.version().getId());
    assertThat(ordinaryWorkbench.getCostRun(key,second,month).getCurrentDisplayVersion().getId()).isEqualTo(secondOriginal.version().getId());
    assertThat(jdbc.queryForList("SELECT * FROM oa_form_item WHERE id IN (?,?) ORDER BY id",item,second)).usingRecursiveComparison().isEqualTo(itemsBefore);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_costing_workspace WHERE oa_form_item_id IN (?,?) ORDER BY id",item,second)).usingRecursiveComparison().isEqualTo(workspacesBefore);
    assertThat(jdbc.queryForList("SELECT * FROM lp_bom_costing_row WHERE oa_form_item_id IN (?,?) AND calculation_scope='' ORDER BY id",item,second)).usingRecursiveComparison().isEqualTo(rowsBefore);
    assertThat(jdbc.queryForList("SELECT * FROM lp_quote_cost_run_version WHERE id IN (?,?) ORDER BY id",original.version().getId(),secondOriginal.version().getId())).usingRecursiveComparison().isEqualTo(versionsBefore);
    repriceDispatch.checkCompleted();var checked=repriceTasks.readBatch(batch.getRepriceNo());
    assertThat(checked.getStatus()).as(checked.getCheckResultJson()).isEqualTo("WAIT_CONFIRM");
    var confirmation=repriceWorkflow.confirm(batch.getRepriceNo(),checked.getCheckedRevision());
    assertThat(confirmation.batch().getStatus()).isEqualTo("CONFIRMED");
    assertThat(confirmation.quotationBlocked()).isFalse();
    assertThat(repriceWorkflow.confirm(batch.getRepriceNo(),checked.getCheckedRevision()).batch().getStatus()).isEqualTo("CONFIRMED");
  }

  private com.sanhua.marketingcost.entity.CostRunTask claimSavedRepriceTask(String no,long id) {
    var task=repriceDispatch.claim("preparation-test-"+UUID.randomUUID());
    assertThat(task).isNotNull();
    assertThat(task.getSourceNo()).isEqualTo(no); assertThat(task.getId()).isEqualTo(id);
    return task;
  }

  @org.junit.jupiter.api.Order(Integer.MAX_VALUE)
  @Test void comparisonReadsRealSavedComponentPricesAndSeparateProductCostsAcrossMonths() {
    String key="MRP08-"+UUID.randomUUID().toString().substring(0,8),b="000"+key+"-B",c="000"+key+"-C",d="000"+key+"-D";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date=YearMonth.parse(month).atDay(25).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price,customer) VALUES(?,'COMMERCIAL',80000,'MRP-CUSTOMER')",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,spec,sunl_model,business_unit_type) VALUES(?,?,?,'DN25','MRP08-M','COMMERCIAL')",form,key,"父件A-"+key);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    ordinarySources(key,b,form,date);comparisonFixedPrice(b,"11.3",date);comparisonFixedPrice(c,"5",date);
    comparisonAdditionalPart(key,b,c,"2",date);buildOriginalFixture(form,item,key,month,date,b,Map.of());
    var request=new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key);request.setOaFormItemId(item);request.setTopProductCode(key);request.setPeriodMonth(month);
    request.setPriceAsOfTime(date);request.setBusinessUnitType("COMMERCIAL");
    var prepared=generateThroughWorkbench(request);
    var source=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form),oaItems.selectById(item),month,prepared.getPrepareNo(),key,null,true)).version();
    jdbc.update("UPDATE lp_quote_cost_run_version SET status='SUCCESS',trial_finished_at=NOW(6) WHERE id=?",source.getId());source.setStatus("SUCCESS");
    var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("MRP08-director",null,
        List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_BU_DIRECTOR")));
    auth.setDetails(Map.of("businessUnitType","COMMERCIAL"));org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    repriceProperties.setGoLiveMonths(Map.of("COMMERCIAL",month));
    var first=com.sanhua.marketingcost.service.reprice.MonthlyRepriceTestTargets.enqueue(repriceContracts,"COMMERCIAL",YearMonth.parse(month),YearMonth.parse(month),List.of(source));
    var firstTask=repriceTasks.tasks(first.getRepriceNo()).getFirst();
    var before=repriceCosting.execute(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService.Lease.from(claimSavedRepriceTask(first.getRepriceNo(),firstTask.getId())));
    repriceDispatch.checkCompleted();repriceWorkflow.confirm(first.getRepriceNo(),repriceTasks.readBatch(first.getRepriceNo()).getCheckedRevision());
    String next=YearMonth.parse(month).plusMonths(3).toString();
    ordinaryExpenseSources(key,form,YearMonth.parse(next).atDay(25).atTime(12,0));
    jdbc.update("UPDATE oa_form SET accounting_period_month=? WHERE id=?",month,form);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=3.75,qty_per_top=3.75 WHERE top_product_code=? AND material_code=?",key,b);
    comparisonAdditionalPart(key,b,d,"1",date);comparisonFixedPrice(d,"2",date);
    var second=com.sanhua.marketingcost.service.reprice.MonthlyRepriceTestTargets.enqueue(repriceContracts,"COMMERCIAL",YearMonth.parse(next),YearMonth.parse(month),List.of(source));
    var secondTask=repriceTasks.tasks(second.getRepriceNo()).getFirst();
    var after=repriceCosting.execute(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService.Lease.from(claimSavedRepriceTask(second.getRepriceNo(),secondTask.getId())));
    repriceDispatch.checkCompleted();repriceWorkflow.confirm(second.getRepriceNo(),repriceTasks.readBatch(second.getRepriceNo()).getCheckedRevision());
    var selected=new com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService.Request(month,next,
        List.of(com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric.MATERIAL,
          com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric.DIRECT_LABOR,
          com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric.MANUFACTURE_COST),key,item,null,1,20);
    var result=comparisonService.compare(selected);
    // Current costing captures the customer on the original result too; the same object
    // appears once across the two months, with all three component comparisons retained.
    assertThat(result.comparison().products()).hasSize(1);
    var product=result.comparison().products().getFirst();
    assertThat(product.identity().matched()).isTrue();
    assertThat(result.comparison().rows()).hasSize(3);
    var rows=result.comparison().rows().stream().filter(r->r.objectKey().equals(product.objectKey())).toList();assertThat(rows).hasSize(3);
    var br=rows.stream().filter(r->b.equals(r.key().materialCode())).findFirst().orElseThrow();
    var cr=rows.stream().filter(r->c.equals(r.key().materialCode())).findFirst().orElseThrow();
    var dr=rows.stream().filter(r->d.equals(r.key().materialCode())).findFirst().orElseThrow();
    var material=com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric.MATERIAL;
    assertThat(br.baseline().amounts().get(material)).isEqualByComparingTo("28.25");
    assertThat(br.comparison().amounts().get(material)).isEqualByComparingTo("42.375");
    assertThat(br.differences().get(material).amount()).isEqualTo("14.125000");
    assertThat(cr.differences().get(material).amount()).isEqualTo("0.000000");
    assertThat(cr.change()).isEqualTo(com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Change.UNCHANGED);
    assertThat(dr.differences().get(material).amount()).isEqualTo("-");
    assertThat(product.baseline().amounts().get(com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric.DIRECT_LABOR)).isEqualByComparingTo("1");
    assertThat(rows).allSatisfy(row->assertThat(row.comparison().amounts()).containsOnlyKeys(material));
    var monthlyBefore=jdbc.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id");
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=9000 WHERE material_code=?",b);
    jdbc.update("UPDATE cms_cost_source_effective SET amount_yuan=999 WHERE parent_code=?",key);
    jdbc.update("UPDATE lp_material_master_raw SET product_attr='OEM',material_name='当前资料已改变' WHERE material_code=?",key);
    assertThat(comparisonService.compare(selected)).isEqualTo(result);
    assertThat(jdbc.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id")).isEqualTo(monthlyBefore);
    try {
      long savedResult=jdbc.queryForObject("SELECT id FROM lp_monthly_reprice_result WHERE reprice_no=? AND cost_run_version_id=?",Long.class,second.getRepriceNo(),after.version().getId());
      for(String detail:List.of("part-items","cost-items")) {
        var response=java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(
            "http://127.0.0.1:"+httpPort+"/api/v1/monthly-reprice/batches/"+second.getRepriceNo()+"/results/"+savedResult+"/"+detail))
            .header("Authorization","Bearer "+jwt.generateToken("admin","COMMERCIAL")).GET().build(),java.net.http.HttpResponse.BodyHandlers.ofString());
        var body=new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
        assertThat(response.statusCode()).isEqualTo(200);assertThat(body.path("code").asInt()).isZero();
        assertThat(body.path("data").size()).isEqualTo(detail.equals("part-items")?after.parts().size():after.costs().size());
        if(detail.equals("part-items")) assertThat(body.path("data").toString()).contains(b,c,d,"42.375");
        else assertThat(body.path("data").toString()).contains("costItemName","DIRECT_LABOR");
      }
      String exportUrl="http://127.0.0.1:"+httpPort+"/api/v1/monthly-reprice/1130/comparison/export?baselineMonth="+month+"&comparisonMonth="+next+"&oaNo="+key+"&itemId="+item+"&metrics=MATERIAL,DIRECT_LABOR,MANUFACTURE_COST";
      var download=java.net.http.HttpClient.newHttpClient().send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(exportUrl))
          .header("Authorization","Bearer "+jwt.generateToken("admin","COMMERCIAL")).GET().build(),java.net.http.HttpResponse.BodyHandlers.ofByteArray());
      assertThat(download.statusCode()).isEqualTo(200);assertThat(download.headers().firstValue("Content-Type").orElse("")).contains("spreadsheetml");
      try(var workbook=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(download.body()))) {
        var sheet=workbook.getSheetAt(0);assertThat(sheet.getRow(1).getLastCellNum()).isEqualTo((short)38);
        assertThat(sheet.getLastRowNum()).isEqualTo(5); // Two header rows, one product and three parts.
        var knownRows=java.util.stream.IntStream.rangeClosed(2,sheet.getLastRowNum()).mapToObj(sheet::getRow)
            .filter(row->row.getCell(2).getStringCellValue().equals(key)).toList();
        assertThat(knownRows).hasSize(4);
        var materialB=knownRows.stream().filter(row->row.getCell(0).getCellType()==org.apache.poi.ss.usermodel.CellType.STRING
            && row.getCell(0).getStringCellValue().equals(b)).findFirst().orElseThrow();
        assertThat(materialB.getCell(32).getNumericCellValue()).isEqualTo(14.125);
        assertThat(knownRows.getFirst().getCell(12).getNumericCellValue()).isEqualTo(1);
        assertThat(materialB.getCell(12).getCellType()).isEqualTo(org.apache.poi.ss.usermodel.CellType.BLANK);

      }
      assertThat(jdbc.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id")).isEqualTo(monthlyBefore);
    } catch(Exception failure){throw new AssertionError("Actual comparison workbook HTTP download failed",failure);}
    MonthlyCostComparisonBrowserSession.await(jdbc,httpPort,key,item,month,next,b,c,d,before.version().getId(),after.version().getId());
  }
  private void comparisonFixedPrice(String material,String price,LocalDateTime date) {
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('210',?,?,'件',?,0,'MRP08-S',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",material,material,new BigDecimal(price),date.toLocalDate().withDayOfMonth(1));
  }
  private void comparisonAdditionalPart(String product,String original,String material,String quantity,LocalDateTime date) {
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,shape_attr) VALUES(?,?,'件','COMMERCIAL',?,1,'15','采购件')",material,material,product);
    var raw=rawHierarchy.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers.<com.sanhua.marketingcost.entity.BomRawHierarchy>lambdaQuery().eq(com.sanhua.marketingcost.entity.BomRawHierarchy::getBuildBatchId,product).eq(com.sanhua.marketingcost.entity.BomRawHierarchy::getMaterialCode,original));
    var copy=new com.sanhua.marketingcost.entity.BomRawHierarchy();org.springframework.beans.BeanUtils.copyProperties(raw,copy);
    copy.setId(null);copy.setSourceLineKey("MRP08-"+material);copy.setMaterialCode(material);copy.setMaterialName(material);copy.setPath("/"+product+"/"+material+"/");
    copy.setQtyPerParent(new BigDecimal(quantity));copy.setQtyPerTop(new BigDecimal(quantity));copy.setSortSeq(10);insertStandardFixture(copy);
  }

  @BeforeEach void tenant() {
    new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
        new org.springframework.core.io.ClassPathResource("monthly-reprice/audit-schema.sql")).execute(jdbc.getDataSource());
    var authentication = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("MPP12", "", List.of());
    authentication.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
    org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
  }
  @AfterEach void clearTenant() {
    // This class owns disposable MRP06 fixtures. Leave the real control active in the test,
    // then remove its temporary queue during teardown so later ordinary cases are independent.
    var owned=jdbc.queryForList("SELECT DISTINCT b.reprice_no FROM lp_monthly_reprice_batch b JOIN lp_monthly_reprice_source s ON s.batch_id=b.id WHERE s.oa_no LIKE 'MRP06-%' OR s.oa_no LIKE 'MRP08-%'",String.class);
    for(String no:owned) removeQueueFixture(no);
    org.springframework.security.core.context.SecurityContextHolder.clearContext();
  }

  private void removeQueueFixture(String no) {
    jdbc.update("DELETE FROM lp_cost_run_task WHERE source_no=? AND scene='MONTHLY_REPRICE'",no);
    jdbc.update("DELETE s FROM lp_monthly_reprice_source s JOIN lp_monthly_reprice_batch b ON b.id=s.batch_id WHERE b.reprice_no=?",no);
    jdbc.update("DELETE FROM lp_monthly_reprice_result WHERE reprice_no=?",no);
    jdbc.update("DELETE g FROM lp_monthly_reprice_compute_group g JOIN lp_monthly_reprice_batch b ON b.id=g.batch_id WHERE b.reprice_no=?",no);
    jdbc.update("DELETE FROM lp_monthly_reprice_batch WHERE reprice_no=?",no);
    jdbc.update("DELETE FROM lp_cost_run_batch WHERE batch_no=?",no);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void financeDesignationIsExclusiveInTheRealSourceChainAndResetRestoresFallback(boolean hasHousehold) throws Exception {
    String code="ODS-FIN-"+UUID.randomUUID().toString().substring(0,10);
    var c=new MonthlyMaterialPrices.Context("COMMERCIAL",code,1L,code,YearMonth.of(2026,10),LocalDateTime.of(2026,10,25,0,0),"test","210");
    var r=new MonthlyPriceRequest(new MonthlyPriceFamilyKey(c.month(),"COMMERCIAL",code,null,"件","CNY",TaxBasis.EXCLUDED,null),"210",NonCuConditions.empty(),BigDecimal.ONE);
    jdbc.update("INSERT INTO ods_sy_v_mm_material_order_price_cg05_df(company_name,material_code,supply_code,unit,price,eff_date,dt,source) VALUES('浙江三花商用制冷有限公司',?,'ODS-S','件',11.3,'2026-10-01','2026-10-24','ODS fixture')",code);
    var scope=new com.sanhua.marketingcost.service.MaterialPricePriorityService.Scope("COMMERCIAL","2026-10","210",code);
    var initial=priorities.initialize(scope,code);
    priorities.change(scope,List.of(com.sanhua.marketingcost.enums.MaterialPriceSourceType.FIXED,
        com.sanhua.marketingcost.enums.MaterialPriceSourceType.LINKED,com.sanhua.marketingcost.enums.MaterialPriceSourceType.SETTLE_LINKED,
        com.sanhua.marketingcost.enums.MaterialPriceSourceType.RANGE,com.sanhua.marketingcost.enums.MaterialPriceSourceType.SETTLE_FIXED),initial.revision(),1L);
    if(hasHousehold)publishHousehold(code,"2026-10");
    var probe=new MonthlyQuotationPrices(monthly,householdSource).probeHousehold(c,List.of(new MonthlyQuotationPrices.Item(code,"210","件",null,TaxBasis.EXCLUDED,null,NonCuConditions.empty(),BigDecimal.ONE,MonthlyQuotationPrices.Purpose.MATERIAL)));
    assertThat(probe.values()).isEmpty();
    var blocked=monthly.resolveCandidates(c,Set.of(r));
    assertThat(blocked.values()).isEmpty();assertThat(blocked.problems().get(r).message()).contains("财务指定");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,code)).isZero();
    priorities.change(scope,null,priorities.read(scope).revision(),1L);
    assertThat(monthly.resolveCandidates(c,Set.of(r)).values().get(r).selection().fact().price()).isEqualByComparingTo(hasHousehold?"20.9853":"11.3");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"ORDER","TIER","FIXED_FUTURE","FIXED_EXPIRED","INVOICE"})
  void odsFallbackRunsThroughPreviewPreparationCostingAndSavedHistory(String sourceKind) {
    String key="ODS-FLOW-"+UUID.randomUUID().toString().substring(0,10), material=key+"-PART";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date=YearMonth.parse(month).atDay(25).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type,annual_volume) VALUES(?,?,'COMMERCIAL',?)",form,key,sourceKind.equals("TIER")?new BigDecimal("24"):null);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    if(sourceKind.equals("TIER")) {
      jdbc.update("INSERT INTO lp_oa_form_item_extra_field(oa_form_id,oa_form_item_id,business_unit_type,field_code,field_name,field_value,value_type) VALUES(?,?,'COMMERCIAL','ANNUAL_VOLUME_UNIT','预计年用量单位','TEN_THOUSAND_PIECES','TEXT')",form,item);
      for(var band:List.of(new String[]{"1","20000","19.9"},new String[]{"20000",null,"11.3"}))
        jdbc.update("INSERT INTO ods_sy_v_mm_material_jt_price_cg05_df(company_name,material_code,supply_code,supply_name,unit,price,eff_date,exp_date,jieti_down,jieti_up,dt,source) VALUES('浙江三花商用制冷有限公司',?,'ODS-S','ODS supplier','件',?,?,?, ?,?,'2026-10-24','ODS fixture')",
            material,new BigDecimal(band[2]),date.toLocalDate().plusMonths(1),date.toLocalDate().plusYears(1),new BigDecimal(band[0]),band[1]==null?null:new BigDecimal(band[1]));
      // A competing order price must not bypass the latest (future) tier set.
      jdbc.update("INSERT INTO ods_sy_v_mm_material_order_price_cg05_df(company_name,material_code,supply_code,unit,price,eff_date,dt,source) VALUES('浙江三花商用制冷有限公司',?,'ODS-S','件',99,?,'2026-10-24','ODS fixture')",material,date.toLocalDate().plusMonths(1));
    } else if(sourceKind.equals("INVOICE")) {
      publishInvoice(material,"D1","11.3");
    } else if(sourceKind.startsWith("FIXED")) {
      var from=sourceKind.equals("FIXED_FUTURE")?date.toLocalDate().plusMonths(1):date.toLocalDate().minusYears(1);
      jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES('210',?,?,'件',11.3,0,'ODS-S',?,?,'COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",material,material,from,from.plusMonths(6));
    } else {
      jdbc.update("INSERT INTO ods_sy_v_mm_material_order_price_cg05_df(company_name,material_code,supply_code,supply_name,unit,price,eff_date,dt,source) VALUES('浙江三花商用制冷有限公司',?,'ODS-S','ODS supplier','件',11.3,?,'2026-10-24','ODS fixture')",material,date.toLocalDate().plusMonths(1));
    }
    ordinarySources(key,material,form,date);buildOriginalFixture(form,item,key,month,date,material,Map.of());
    var request=new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key);request.setOaFormItemId(item);request.setTopProductCode(key);request.setPeriodMonth(month);request.setPriceAsOfTime(date);request.setBusinessUnitType("COMMERCIAL");
    assertThat(preparations.calculate(request).getSummary().getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isZero();
    var saved=generateThroughWorkbench(request);
    var adopted=jdbc.queryForMap("SELECT id,source_type,supplier_code,unit_price FROM lp_material_monthly_price WHERE material_code=?",material);
    assertThat(adopted.get("source_type")).isEqualTo(sourceKind.startsWith("FIXED")?"PURCHASE_FIXED":sourceKind.equals("INVOICE")?"INVOICE":"ODS_"+sourceKind);
    assertThat(adopted.get("supplier_code")).isEqualTo("ODS-S");
    assertThat((BigDecimal)adopted.get("unit_price")).isEqualByComparingTo("11.3");
    var calculated=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form),oaItems.selectById(item),month,saved.getPrepareNo(),key,null,true));
    assertThat(calculated.totalCost()).isEqualByComparingTo("46.642360");
    assertThat(calculated.finalQuoteAmount()).isEqualByComparingTo("46.642360");
    if(sourceKind.equals("INVOICE") && System.getProperty("invoice.browser.state")!=null) {
      InvoiceBrowserAcceptance.await(jdbc,httpPort,jwt,key,form,item,material,month,calculated.version().getId());
      return;
    }
    if(sourceKind.equals("TIER") && System.getProperty("ods.browser.script")!=null) {
      priorities.initialize(new com.sanhua.marketingcost.service.MaterialPricePriorityService.Scope("COMMERCIAL",month,"210",material),material);
      OdsBrowserAcceptance.verify(jdbc,httpPort,jwt.generateToken("admin","COMMERCIAL"),key,item,material,month,
          ((Number)adopted.get("id")).longValue(),calculated.version().getId());
    }
    jdbc.update("DELETE FROM ods_sy_v_mm_material_order_price_cg05_df WHERE material_code=?",material);
    jdbc.update("DELETE FROM ods_sy_v_mm_material_jt_price_cg05_df WHERE material_code=?",material);
    var repeated=generateThroughWorkbench(request);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isEqualTo(1);
    var trial=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form),oaItems.selectById(item),month,repeated.getPrepareNo(),key,null,false));
    assertThat(trial.finalQuoteAmount()).isEqualByComparingTo(calculated.finalQuoteAmount());
    assertThat(monthlyCosts.read("COMMERCIAL",calculated.version().getId()).version().getFinalQuoteAmount()).isEqualByComparingTo("46.642360");
    if(sourceKind.equals("INVOICE")) {
      var revisionBefore=invoiceInputRevisions.currentRevision(oaForms.selectById(form),oaItems.selectById(item),month);
      publishInvoice(material,"D2","15.3");
      assertThat(invoiceInputRevisions.currentRevision(oaForms.selectById(form),oaItems.selectById(item),month)).isNotEqualTo(revisionBefore);
      var refreshed=generateThroughWorkbench(request);
      var updated=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
          oaForms.selectById(form),oaItems.selectById(item),month,refreshed.getPrepareNo(),key,null,true));
      assertThat(updated.totalCost()).isGreaterThan(calculated.totalCost());
      assertThat(jdbc.queryForList("SELECT unit_price FROM lp_material_monthly_price WHERE material_code=? ORDER BY id",BigDecimal.class,material))
          .usingComparatorForType(BigDecimal::compareTo,BigDecimal.class).containsExactly(new BigDecimal("11.3"),new BigDecimal("15.3"));
      assertThat(monthlyCosts.read("COMMERCIAL",calculated.version().getId()).version().getFinalQuoteAmount()).isEqualByComparingTo("46.642360");
    }
    if(sourceKind.equals("TIER")) {
      jdbc.update("UPDATE oa_form_item SET annual_volume=1 WHERE id=?",item);
      assertThat(preparations.calculate(request).getSummary().getStatus()).isNotEqualTo("SUCCESS");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isEqualTo(1);
    }
  }

  private void publishInvoice(String material,String document,String amount) {
    try {
      var row=com.sanhua.marketingcost.service.pricing.invoice.InvoiceWorkbookParserTest.row(material,document,"ODS-S",amount);row[6]="件";
      var bytes=com.sanhua.marketingcost.service.pricing.invoice.InvoiceWorkbookParserTest.workbook("任意发票Sheet",new String[][]{row});
      invoiceImports.publish("COMMERCIAL","210","fixture",UUID.randomUUID().toString(),"发票.xlsx",bytes);
    } catch(Exception failure) {throw new AssertionError(failure);}
  }

  @Test void folderRunsThroughRealCosting() throws Exception {
    org.junit.jupiter.api.Assumptions.assumeTrue(System.getProperty("folder.browser.state") != null);
    String key="FOLDER-FLOW-"+UUID.randomUUID().toString().substring(0,8),material=key+"-PART";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date=YearMonth.parse(month).atDay(25).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')",form,key);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    ordinarySources(key,material,form,date);
    buildOriginalFixture(form,item,key,month,date,material,Map.of());
    byte[] finance;
    try(var input=getClass().getResourceAsStream("/finance-factor/commercial-original.xlsx")){finance=input.readAllBytes();}
    var context=new com.sanhua.marketingcost.dto.FinanceFactorImportContext("COMMERCIAL","210",month,null,"CU_90000");
    var preview=inquiryFinance.preview(finance,"商用基价.xlsx",context);
    inquiryFinance.publish(finance,"商用基价.xlsx",context,preview.previewFingerprint(),"folder-fixture");
    repriceProperties.setGoLiveMonths(Map.of("COMMERCIAL",month));
    MonthlyPriceFolderBrowserAcceptance.await(jdbc,httpPort,jwt,key,form,item,material,month);
  }

  @Test
  @org.junit.jupiter.api.condition.EnabledIfSystemProperty(named="finance.correction.browser.state",matches=".+")
  void financeCorrectionBrowserUsesFreshQuotationAndPreservesBothCostVersions() {
    String key="FIN-CORR-"+UUID.randomUUID().toString().substring(0,8),material=key+"-PART";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    repriceProperties.setGoLiveMonths(Map.of("COMMERCIAL",month));
    var date=YearMonth.parse(month).atDay(25).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')",form,key);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    MonthlyQuotationSourceFixture.copperLinked(jdbc,linkedRules,linkedSnapshots,effectivePrices,transactions,material,month,"件");
    jdbc.update("UPDATE lp_factor_row_ref r JOIN lp_finance_effective_price e ON e.finance_batch_id=r.factor_upload_batch_id SET r.factor_name='电解铜',r.short_name='1#Cu',r.price_source='AVG' WHERE e.material_code=? AND r.factor_name IS NULL",material);
    ordinarySources(key,material,form,date);
    buildOriginalFixture(form,item,key,month,date,material,Map.of());
    FinanceCorrectionBrowserAcceptance.await(jdbc,httpPort,jwt,key,form,item,material,month);
  }

  @Test void inquiryRunsThroughRealCostingAndMonthlyRepriceRefreshesOldRules() throws Exception {
    String key="INQ-FLOW-"+UUID.randomUUID().toString().substring(0,8),material=key+"-PART";
    String month=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date=YearMonth.parse(month).atDay(25).atTime(12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')",form,key);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    ordinarySources(key,material,form,date);
    new OrdinaryCostingTestSources(jdbc,rawHierarchy).existingAuxiliaryAndSolder(key,YearMonth.parse(month));
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET child_type='NORMAL' WHERE top_product_code=? AND material_code=?",key,key+"-SOLDER");
    jdbc.update("UPDATE lp_material_master_raw SET material_model='YCQC02-043002',material_spec='YCQC02-043002' WHERE material_code=?",material);
    buildOriginalFixture(form,item,key,month,date,material,Map.of(key+"-SOLDER","kg"));
    byte[] finance;
    try(var input=getClass().getResourceAsStream("/finance-factor/commercial-original.xlsx")){finance=input.readAllBytes();}
    var financeContext=new com.sanhua.marketingcost.dto.FinanceFactorImportContext("COMMERCIAL","210",month,null,"CU_90000");
    var preview=inquiryFinance.preview(finance,"商用基价.xlsx",financeContext);
    inquiryFinance.publish(finance,"商用基价.xlsx",financeContext,preview.previewFingerprint(),"inquiry-fixture");
    if(System.getProperty("inquiry.browser.state")!=null) {
      InquiryBrowserAcceptance.await(jdbc,httpPort,jwt,key,form,item,material,month);
      return;
    }
    byte[] original = com.sanhua.marketingcost.InquiryWorkbookFixtures.supplier();
    original = inquiryWithMaterialCode(original, "YCQC02-043002", material);
    var revision=invoiceInputRevisions.currentRevision(oaForms.selectById(form),oaItems.selectById(item),month);
    inquiryImports.publish("COMMERCIAL",month,"fixture",UUID.randomUUID().toString(),"询价.xls",original);
    assertThat(invoiceInputRevisions.currentRevision(oaForms.selectById(form),oaItems.selectById(item),month)).isNotEqualTo(revision);
    var request=new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key);request.setOaFormItemId(item);request.setTopProductCode(key);request.setPeriodMonth(month);
    request.setPriceAsOfTime(date);request.setBusinessUnitType("COMMERCIAL");
    assertThat(preparations.calculate(request).getSummary().getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isZero();
    var saved=generateThroughWorkbench(request);
    var calculated=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form),oaItems.selectById(item),month,saved.getPrepareNo(),key,null,true));
    var adopted=jdbc.queryForMap("SELECT id,source_type,unit_price FROM lp_material_monthly_price WHERE material_code=?",material);
    assertThat(adopted.get("source_type")).isEqualTo("INQUIRY");assertThat((BigDecimal)adopted.get("unit_price")).isEqualByComparingTo("0.0442");
    var stableRevision=invoiceInputRevisions.currentRevision(oaForms.selectById(form),oaItems.selectById(item),month);
    inquiryImports.publish("COMMERCIAL",month,"fixture",UUID.randomUUID().toString(),"新询价.xlsx",inquiryWithMaterialCode(InquiryBrowserAcceptance.fixedWorkbook("YCQC02-043002","1"), "YCQC02-043002", material));
    assertThat(invoiceInputRevisions.currentRevision(oaForms.selectById(form),oaItems.selectById(item),month)).isNotEqualTo(stableRevision);
    var refreshed = generateThroughWorkbench(request);
    var updated = quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form), oaItems.selectById(item), month, refreshed.getPrepareNo(), key, null, true));
    assertThat(updated.totalCost()).isGreaterThan(calculated.totalCost());
    assertThat(jdbc.queryForList("SELECT unit_price FROM lp_material_monthly_price WHERE material_code=? AND disabled=0", BigDecimal.class, material))
        .singleElement().satisfies(price -> assertThat(price).isEqualByComparingTo("1"));
    assertThat(jdbc.queryForObject("SELECT unit_price FROM lp_material_monthly_price WHERE id=? AND disabled=1",
        BigDecimal.class, adopted.get("id"))).isEqualByComparingTo("0.0442");
    assertThat(monthlyCosts.read("COMMERCIAL",calculated.version().getId()).version().getTotalCost()).isEqualByComparingTo(calculated.totalCost());
    // 唯一的上月联动料号可沿用。同料号本月已有新固定价，旧固定价不再刷新。
    var previous = inquiryWithMaterialCode(original, "SBV-B10-001300(Q259A)", key+"-OLD");
    var old=inquiryImports.publish("COMMERCIAL",YearMonth.parse(month).minusMonths(1).toString(),"fixture",UUID.randomUUID().toString(),"旧月询价.xls",previous);
    long linked=jdbc.queryForObject("SELECT MIN(id) FROM lp_inquiry_rule WHERE batch_id=?",Long.class,old.batchId());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_inquiry_effective_price WHERE rule_id=? AND price_month=?",Integer.class,linked,month)).isZero();
    jdbc.update("UPDATE lp_quote_cost_run_version SET status='SUCCESS',trial_finished_at=NOW(6) WHERE id=?",calculated.version().getId());
    var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("INQ-DIRECTOR","",List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_BU_DIRECTOR")));
    auth.setDetails(Map.of("businessUnitType","COMMERCIAL"));org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
    repriceProperties.setGoLiveMonths(Map.of("COMMERCIAL",month));
    var batch=repriceContracts.enqueue("COMMERCIAL",YearMonth.parse(month));
    try {
      assertThat(jdbc.queryForObject("SELECT status FROM lp_inquiry_effective_price WHERE rule_id=? AND price_month=?",String.class,linked,month)).isEqualTo("READY");
      assertThat(jdbc.queryForObject("SELECT trigger_kind FROM lp_inquiry_effective_price WHERE rule_id=? AND price_month=?",String.class,linked,month)).isEqualTo("MONTHLY_REPRICE");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_inquiry_effective_price e JOIN lp_inquiry_rule r ON r.id=e.rule_id WHERE r.batch_id=? AND e.price_month=?",Integer.class,old.batchId(),month)).isOne();
    } finally {
      removeQueueFixture(batch.getRepriceNo());
    }
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"MISSING","ZERO","UNKNOWN_UNIT"})
  void ordinaryPreparationPreservesAnnualUsageProblemAcrossTaxVariants(String invalidUsage) {
    String key="ODS-ANNUAL-"+UUID.randomUUID().toString().substring(0,10), material=key+"-PART";
    var date=LocalDateTime.of(2026,10,25,12,0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)",key);
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type,annual_volume) VALUES(?,?,'COMMERCIAL',?)",
        form,key,invalidUsage.equals("MISSING")?null:invalidUsage.equals("ZERO")?BigDecimal.ZERO:BigDecimal.valueOf(100));
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    if(invalidUsage.equals("UNKNOWN_UNIT"))
      jdbc.update("INSERT INTO lp_oa_form_item_extra_field(oa_form_id,oa_form_item_id,business_unit_type,field_code,field_name,field_value,value_type) VALUES(?,?,'COMMERCIAL','ANNUAL_VOLUME_UNIT','预计年用量单位','UNKNOWN','TEXT')",form,item);
    jdbc.update("INSERT INTO ods_sy_v_mm_material_jt_price_cg05_df(company_name,material_code,supply_code,unit,price,eff_date,exp_date,jieti_down,jieti_up,dt,source) VALUES('浙江三花商用制冷有限公司',?,'ODS-S','件',11.3,'2026-10-01','2026-10-31',0,NULL,'2026-10-24','ODS fixture')",material);
    var row=new BomCostingRow();row.setOaNo(key);row.setOaFormItemId(item);row.setTopProductCode(key);
    row.setMaterialCode(material);row.setUnit("件");row.setPath("root/part");row.setQtyPerTop(new BigDecimal("2.5"));
    row.setPriceOrgCode("210");row.setMaterialOrganizationCode("COMMERCIAL");row.setBusinessUnitType("COMMERCIAL");row.setPeriodMonth("2026-10");
    var plan=new PricePreparePlanItem();plan.setBomRow(row);plan.setMaterialCode(material);plan.setTopProductCode(key);plan.setItemType("NORMAL");plan.setStatus("READY");
    var result=normal.calculate(key,"COMMERCIAL","2026-10",date,PricePrepareScenarioContext.oaLocked(item,"210"),plan);
    assertThat(result.getReasonCode()).isEqualTo("INVALID_INPUT");
    assertThat(result.getMessage()).contains("阶梯","年用量");
    assertThat(result.getUnitPrice()).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isZero();
  }

  @Test void ordinaryQuotationPreparationReusesAdoptedRawPriceAfterDailySourceReplacement() {
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String material = key + "-PART";
    String month = "2026-10";
    var date = LocalDateTime.of(2026, 10, 24, 12, 0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,supplier_name,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,source_batch_no,created_at,updated_at) "
        + "VALUES('210',?,'MPP12 普通料','件',11.3,0,'MPP12-S','MPP12 supplier','2026-10-01','2027-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM','MPP12-fixture',NOW(),NOW())", material);
    var context = new MonthlyMaterialPrices.Context("COMMERCIAL", key, item, key, YearMonth.parse(month), date, "MPP12", "210");
    var request = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(context.month(), "COMMERCIAL", material,
        null, "件", "CNY", TaxBasis.EXCLUDED, null), "210", NonCuConditions.empty(), new BigDecimal("2.5"));
    var selection = monthly.resolveCandidates(context, Set.of(request)).values().get(request).selection();
    var adopted = monthly.adopt(context, new MonthlyAdoptionPlan(Map.of(request, selection),
        List.of(new MonthlyAdoptionPlan.Use("root/part", request, new BigDecimal("2.5"))), Set.of())).plan();
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=19,tax_included=1 WHERE material_code=?", material);
    jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) "
        + "VALUES('COMMERCIAL',?,?,'later scrap registration','FIXED',7,'{}','IMPORT',?,?,'MPP12',NOW(),'MPP12',NOW())",
        month, material, month, "e".repeat(64));
    var row = new BomCostingRow(); row.setOaNo(key); row.setOaFormItemId(item); row.setTopProductCode(key);
    row.setMaterialCode(material); row.setMaterialName("MPP12 普通料"); row.setUnit("件"); row.setPath("root/part");
    row.setQtyPerTop(new BigDecimal("2.5")); row.setPriceOrgCode("210"); row.setMaterialOrganizationCode("COMMERCIAL");
    row.setBusinessUnitType("COMMERCIAL"); row.setPeriodMonth(month);
    var plan = new PricePreparePlanItem(); plan.setBomRow(row); plan.setMaterialCode(material);
    plan.setMaterialName(row.getMaterialName()); plan.setTopProductCode(key); plan.setItemType("NORMAL"); plan.setStatus("READY");
    var scenario = PricePrepareScenarioContext.oaLocked(item, "210");
    var result = normal.calculate(key, "COMMERCIAL", month, date, scenario, plan);
    assertThat(result.getStatus()).isEqualTo("READY");
    assertThat(result.getUnitPrice()).isEqualByComparingTo("11.3");
    assertThat(result.getAmount()).isEqualByComparingTo("28.25");
    assertThat(result.getInputSnapshotJson()).contains("monthlyPriceId", adopted.selections().get(request).monthlyPriceId().toString());
    assertThat(scenario.monthlyPrices().get().plan().uses()).hasSize(1);
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void previewDoesNotAdoptButFormalPreparationSavesAndReferencesTheExactMonthlyFact(boolean copperLinked) {
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String material = key + "-PART";
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(15).atStartOfDay();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,supplier_name,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,source_batch_no,created_at,updated_at) "
        + "VALUES('210',?,'MPP12 普通料','件',11.3,0,'MPP12-S','MPP12 supplier',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM','MPP12-fixture',NOW(),NOW())", material, date.toLocalDate().withDayOfMonth(1));
    if (copperLinked) {
      jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", material);
      MonthlyQuotationSourceFixture.copperLinked(jdbc, linkedRules, linkedSnapshots, effectivePrices,
          transactions, material, month, "件");
    }
    String p1 = copperLinked ? "8" : "11.3", p0 = copperLinked ? "10" : "11.3";
    String customerAmount = copperLinked ? "20" : "28.25", financeAmount = copperLinked ? "25" : "28.25";
    String total1 = copperLinked ? "41.791555" : "46.642360", total2 = copperLinked ? "36.791555" : "46.642360";
    ordinarySources(key, material, form, date);
    var row = buildOriginalFixture(form, item, key, month, date, material, Map.of());
    var request = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key); request.setOaFormItemId(item); request.setTopProductCode(key);
    request.setPeriodMonth(month); request.setPriceAsOfTime(date); request.setBusinessUnitType("COMMERCIAL");
    var preview = preparations.calculate(request);
    assertThat(preview.getSummary().getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, material)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_prepare_item WHERE oa_no=?", Integer.class, key)).isZero();
    var saved = generateThroughWorkbench(request);
    assertThat(saved.getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, material)).isEqualTo(1);
    var monthlyId = jdbc.queryForObject("SELECT id FROM lp_material_monthly_price WHERE material_code=?", Long.class, material);
    var stored = jdbc.queryForMap("SELECT monthly_price_id,monthly_pricing_type,unit_price,amount,input_snapshot_json FROM lp_price_prepare_item WHERE prepare_no=?", saved.getPrepareNo());
    assertThat(((Number) stored.get("monthly_price_id")).longValue()).isEqualTo(monthlyId);
    assertThat(stored.get("monthly_pricing_type")).isEqualTo("NORMAL");
    assertThat((BigDecimal) stored.get("unit_price")).isEqualByComparingTo(p1);
    assertThat((BigDecimal) stored.get("amount")).isEqualByComparingTo(customerAmount);
    assertThat(stored.get("input_snapshot_json").toString()).contains(monthlyId.toString());
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", material);
    if (copperLinked) jdbc.update("DELETE FROM lp_price_linked_item WHERE material_code=?", material);
    var finance = financePreparations.generateFromOa(saved.getPrepareNo());
    assertThat(finance.prepareResult().getStatus()).isEqualTo("SUCCESS");
    assertThat(finance.financeCuPricePerKg()).as("月价财务场景不伪造统一 Cu 基准").isNull();
    var financial = jdbc.queryForMap("SELECT monthly_price_id,unit_price,amount,CAST(current_flag AS SIGNED) current_flag FROM lp_price_prepare_item WHERE prepare_no=?", finance.financePrepareNo());
    assertThat(((Number) financial.get("monthly_price_id")).longValue()).isEqualTo(monthlyId);
    assertThat((BigDecimal) financial.get("unit_price")).isEqualByComparingTo(p0);
    assertThat((BigDecimal) financial.get("amount")).isEqualByComparingTo(financeAmount);
    assertThat(((Number) financial.get("current_flag")).intValue()).isZero();
    assertThat(financePreparations.loadPreparedFromOa(saved.getPrepareNo()).financePrepareNo()).isEqualTo(finance.financePrepareNo());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, material)).isEqualTo(1);
    var version = costVersions.createRunning(key, item, key, month, month, finance.financePrepareNo(), "COMMERCIAL");
    version.setOaPricePrepareNo(saved.getPrepareNo()); version.setFinancePricePrepareNo(finance.financePrepareNo());
    versionRows.updateById(version);
    var codec = new MonthlyPriceDocumentCodec(new com.fasterxml.jackson.databind.ObjectMapper());
    var inputs = codec.decode(stored.get("input_snapshot_json").toString(), MonthlyPreparationPrice.class).monthlyInputs();
    var line = new com.sanhua.marketingcost.service.costing.MonthlyProductCost.MaterialLine(
        inputs.rootPath(), material, new BigDecimal("2.5"), List.of(monthlyId), new BigDecimal(financeAmount), new BigDecimal(customerAmount), null);
    var ordinary = new com.sanhua.marketingcost.service.costing.MonthlyProductCost.Ordinary(
        List.of(line), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
        BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    long oaId = jdbc.queryForObject("SELECT id FROM lp_price_prepare_item WHERE prepare_no=?", Long.class, saved.getPrepareNo());
    long financeId = jdbc.queryForObject("SELECT id FROM lp_price_prepare_item WHERE prepare_no=?", Long.class, finance.financePrepareNo());
    var calculated = monthlyCosts.calculateAndSave("COMMERCIAL", version.getId(), inputs.plan(), ordinary,
        null, new BigDecimal("80000"), Map.of(inputs.rootPath(), new com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.PreparationBinding(financeId, oaId)));
    assertThat(calculated.version().getStatus()).as("保存成本底稿后交给工作台完成发布").isEqualTo("RUNNING");
    assertThat(calculated.version().getFinalQuoteAmount()).isEqualByComparingTo(customerAmount);
    assertThat(calculated.snapshot().calculation().fees()).hasSize(4).allSatisfy(fee -> assertThat(fee.amount()).isNull());
    assertThat(calculated.parts()).hasSize(1);
    assertThat(jdbc.queryForObject("SELECT monthly_price_id FROM lp_cost_run_part_item WHERE cost_run_version_id=?", Long.class, version.getId())).isEqualTo(monthlyId);
    var formal = quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form), oaItems.selectById(item), month, saved.getPrepareNo(), key, null, true));
    compareRepriceCalculation(formal,form,item,month,saved.getPrepareNo());
    assertThat(formal.version().getAlgorithmVersion()).isEqualTo(com.sanhua.marketingcost.service.costing.MonthlyProductCost.ALGORITHM_VERSION);
    assertThat(formal.totalCost()).isEqualByComparingTo(total1);
    assertThat(formal.finalQuoteAmount()).isEqualByComparingTo(total2);
    assertThat(monthlyCosts.read("COMMERCIAL", formal.version().getId()).snapshot()).isNotNull();
    assertThat(materialDifferences.calculate(formal.version().getId()).adjustmentAmount()).isEqualByComparingTo(copperLinked ? "-5" : "0");
    if (!copperLinked) jdbc.update("UPDATE oa_form SET copper_price=NULL WHERE id=?", form);
    var trialRequest = new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form), oaItems.selectById(item), month, saved.getPrepareNo(), key, null, false);
    var trial = quotationCosting.calculate(trialRequest);
    assertThat(trial.version().getStatus()).isEqualTo("TRIAL");
    assertThat(trial.version().getId()).isNotEqualTo(formal.version().getId());
    assertThat(trial.finalQuoteAmount()).isEqualByComparingTo(total2);
    assertThat(monthlyCosts.read("COMMERCIAL", formal.version().getId()).version().getFinalQuoteAmount()).isEqualByComparingTo(total2);
    int versionCount = jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_no=?", Integer.class, key);
    int partCount = jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE oa_no=?", Integer.class, key);
    jdbc.execute("CREATE TRIGGER mpp12_cost_abort BEFORE INSERT ON lp_cost_run_cost_item FOR EACH ROW BEGIN IF NEW.oa_no='" + key
        + "' THEN SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MPP12-controlled-write-failure'; END IF; END");
    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> quotationCosting.calculate(trialRequest))
          .hasStackTraceContaining("MPP12-controlled-write-failure");
    } finally { jdbc.execute("DROP TRIGGER mpp12_cost_abort"); }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_no=?", Integer.class, key)).isEqualTo(versionCount);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE oa_no=?", Integer.class, key)).isEqualTo(partCount);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, material)).isEqualTo(1);
  }

  @Test void manufacturingAndTechnicalPriceReadsReuseTheMonthlyBaseWithoutAdoptingUnusedMaterials() {
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String material = key + "-RAW";
    var date = LocalDateTime.of(2026, 10, 24, 12, 0);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag) VALUES(?,'MPP12 原料','KG','COMMERCIAL','MPP12-fixture',1)", material);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
        + "VALUES('210',?,'MPP12 原料','KG',100,0,'MPP12-S','2026-10-01','2027-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", material);
    var scenario = PricePrepareScenarioContext.oaLocked(item, "210");
    var first = manufacturingPrices.calculateMaterialUnitPrice(material,"2026-10",date.toLocalDate(),date,key,"COMMERCIAL",scenario,
        com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.MATERIAL);
    assertThat(first.getUnitPrice()).isEqualByComparingTo("100");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, material)).isZero();
    assertThat(scenario.monthlyPrices().get()).isNotNull();
    assertThat(scenario.monthlyPrices().get().plan().uses()).isEmpty();
    var context = scenario.monthlyPrices().get().context();
    var request = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(context.month(), "COMMERCIAL", material,
        null, "KG", "CNY", TaxBasis.EXCLUDED, null), "210", NonCuConditions.empty(), BigDecimal.ONE);
    var selection = monthly.resolveCandidates(context, Set.of(request)).values().get(request).selection();
    monthly.adopt(context, new MonthlyAdoptionPlan(Map.of(request, selection),
        List.of(new MonthlyAdoptionPlan.Use("root/make/raw", request, new BigDecimal("0.4"))), Set.of()));
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=180 WHERE material_code=?", material);
    var later = manufacturingPrices.calculateMaterialUnitPrice(material,"2026-10",date.toLocalDate(),date,key,"COMMERCIAL",
        PricePrepareScenarioContext.oaLocked(item,"210"),com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.MATERIAL);
    assertThat(later.getUnitPrice()).isEqualByComparingTo("100");
    assertThat(later.getEvidence().inputSnapshotJson()).contains("MONTHLY_PRICE");
    var absentScrap = manufacturingPrices.calculateMaterialUnitPrice(material,"2026-11",date.plusMonths(1).toLocalDate(),date.plusMonths(1),key,"COMMERCIAL",
        PricePrepareScenarioContext.oaLocked(item,"210"),com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService.Purpose.SCRAP);
    assertThat(absentScrap.getUnitPrice()).isNull();
    assertThat(absentScrap.getStatus()).isEqualTo("MISSING_PRICE");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void manufacturingKeepsItsWeightAlgorithmAndAdoptsOnlyTheConsumedBaseAndScrapPrices(boolean copperLinked) throws Exception {
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String raw = key + "-RAW", parentCode = key + "-MAKE", scrapCode = key + "-SCRAP";
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(15).atStartOfDay();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("UPDATE oa_form_item SET product_name='商用蒸发器' WHERE id=?", item);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,global_seg_3_theoretical_net_weight) VALUES(?,'MPP12 母件','件','COMMERCIAL','MPP12-fixture',1,'300')", parentCode);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag) VALUES(?,'MPP12 原料','KG','COMMERCIAL','MPP12-fixture',1)", raw);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
        + "VALUES('210',?,'MPP12 原料','KG',100,0,'MPP12-S',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", raw, date.toLocalDate().withDayOfMonth(1));
    if (copperLinked) {
      jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", raw);
      MonthlyQuotationSourceFixture.copperLinked(jdbc, linkedRules, linkedSnapshots, effectivePrices,
          transactions, raw, month, "KG");
    }
    jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) "
        + "VALUES('COMMERCIAL',?,?,'MPP12 废料','FIXED',10,'{}','IMPORT',?,?,'MPP12',NOW(),'MPP12',NOW())", month, scrapCode, month, "f".repeat(64));
    var child = new com.sanhua.marketingcost.entity.BomU9Source();
    child.setImportBatchId(key); child.setSourceType("U9"); child.setPriceOrgCode("210");
    child.setImportedAt(date); child.setImportedBy("MPP12");
    child.setParentMaterialNo(parentCode); child.setChildMaterialNo(raw); child.setStockUnit("KG");
    child.setBomPurpose("主制造"); child.setBomVersion("MPP12"); child.setChildSeq(1);
    child.setQtyPerParent(new BigDecimal("0.4")); child.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); child.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1));
    u9Rows.insert(child);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code) VALUES(?,'商用蒸发器','件','COMMERCIAL','MPP12-fixture',1,'10')", key);
    manufacturingRawTree(key, parentCode, raw, date, new BigDecimal("2.5"));
    zeroPackaging(key, date);
    ordinaryExpenseSources(key, form, date);
    var mapping = new com.sanhua.marketingcost.entity.MaterialScrapRef();
    mapping.setMaterialCode(raw); mapping.setScrapCode(scrapCode); mapping.setScrapUnit("KG");
    mapping.setBusinessUnitType("COMMERCIAL"); mapping.setRatio(BigDecimal.ONE); scrapMappings.insert(mapping);
    // Use the existing special-purchase rollup rule to produce a manufacturing parent and
    // its actual base sub-reference; the test never inserts settlement rows itself.
    var rollup = new com.sanhua.marketingcost.entity.BomSettlementRule();
    rollup.setRuleCode(key); rollup.setRuleName(key); rollup.setRuleCategory("SPECIAL_PURCHASE_ROLLUP");
    rollup.setSettlementAction("ROLLUP_TO_PARENT"); rollup.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    rollup.setSubRefType("SPECIAL_ROLLUP_CHILD"); rollup.setMarkSubtreeCostRequired(1);
    rollup.setMatchConditionJson("{\"nodeConditions\":[{\"field\":\"material_code\",\"op\":\"EQ\",\"value\":\"" + raw + "\"}]}");
    rollup.setPriority(1); rollup.setEnabled(1); rollup.setDeleted(0); rollup.setBusinessUnitType("COMMERCIAL");
    settlementRules.insert(rollup);
    var parent = buildOriginalFixture(form, item, key, month, date, parentCode, Map.of(raw, "KG"));
    var plan = new PricePreparePlanItem(); plan.setBomRow(parent); plan.setMaterialCode(parentCode);
    plan.setTopProductCode(key); plan.setItemType("MAKE"); plan.setStatus("READY");
    var scenario = PricePrepareScenarioContext.oaLocked(item, "210");
    var preview = manufacturing.calculate(key,"COMMERCIAL",month,date,scenario,plan);
    assertThat(preview.getStatus()).as(preview.getMessage()).isEqualTo("READY");
    assertThat(preview.getUnitPrice()).isEqualByComparingTo(copperLinked ? "2.2" : "39");
    assertThat(preview.getAmount()).isEqualByComparingTo(copperLinked ? "5.5" : "97.5");
    var uses = scenario.monthlyPrices().get().plan().uses();
    assertThat(uses).hasSize(2);
    assertThat(uses.stream().filter(use -> use.request().family().materialCode().equals(raw)).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("1");
    assertThat(uses.stream().filter(use -> use.request().family().materialCode().equals(scrapCode)).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("0.25");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?,?)",Integer.class,parentCode,raw,scrapCode)).isZero();
    var request = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key); request.setOaFormItemId(item); request.setTopProductCode(key); request.setPeriodMonth(month);
    request.setPriceAsOfTime(date); request.setBusinessUnitType("COMMERCIAL");
    var prepared = generateThroughWorkbench(request);
    assertThat(prepared.getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForList("SELECT material_code FROM lp_material_monthly_price WHERE material_code IN (?,?,?)",String.class,parentCode,raw,scrapCode)).containsExactlyInAnyOrder(raw,scrapCode);
    var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var stored = json.readTree(jdbc.queryForObject("SELECT input_snapshot_json FROM lp_price_prepare_item WHERE prepare_no=?", String.class, prepared.getPrepareNo()));
    assertThat(stored.path("monthlyInputs").isTextual()).as("制造准备必须保存实际采用请求、基础用量和依赖闭包").isTrue();
    var inputs = json.readTree(json.readTree(stored.path("monthlyInputs").asText()).path("document").asText());
    assertThat(inputs.path("prices")).hasSize(2);
    assertThat(inputs.path("uses")).hasSize(2);
    assertThat(inputs.path("rootPath").asText()).isEqualTo(MonthlyBomPricingScope.pathKey(parent.getPath()));
    var quantities = new HashMap<String, BigDecimal>();
    inputs.path("uses").forEach(use -> quantities.put(use.path("request").path("family").path("materialCode").asText(), use.path("cumulativeQuantity").decimalValue()));
    assertThat(quantities.get(raw)).isEqualByComparingTo("1");
    assertThat(quantities.get(scrapCode)).isEqualByComparingTo("0.25");
    inputs.path("prices").forEach(price -> assertThat(price.path("selection").path("monthlyPriceId").asLong()).isPositive());
    var finance = financePreparations.loadPreparedFromOa(prepared.getPrepareNo());
    var financial = jdbc.queryForMap("SELECT unit_price,amount,input_snapshot_json FROM lp_price_prepare_item WHERE prepare_no=?", finance.financePrepareNo());
    assertThat((BigDecimal) financial.get("unit_price")).isEqualByComparingTo(copperLinked ? "3" : "39");
    assertThat((BigDecimal) financial.get("amount")).isEqualByComparingTo(copperLinked ? "7.5" : "97.5");
    assertThat(financePreparations.loadPreparedFromOa(prepared.getPrepareNo()).financePrepareNo()).isEqualTo(finance.financePrepareNo());
    saveAggregateCost(key, item, month, parentCode, prepared.getPrepareNo(), finance.financePrepareNo(),
        copperLinked ? "7.5" : "97.5", copperLinked ? "5.5" : "97.5");
    var damaged = json.readTree(financial.get("input_snapshot_json").toString());
    ((com.fasterxml.jackson.databind.node.ObjectNode) damaged.path("rows").get(0)).put("rawUnitPrice", new BigDecimal("999"));
    jdbc.update("UPDATE lp_price_prepare_item SET input_snapshot_json=? WHERE prepare_no=?", damaged.toString(), finance.financePrepareNo());
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> financePreparations.loadPreparedFromOa(prepared.getPrepareNo()))
        .as("保存的自制件用价损坏必须拒绝，不能以当前计算结果表掩盖")
        .isInstanceOf(IllegalStateException.class);
    jdbc.update("UPDATE lp_price_prepare_item SET input_snapshot_json=? WHERE prepare_no=?", financial.get("input_snapshot_json").toString(), finance.financePrepareNo());
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=180 WHERE material_code=?", raw);
    // A new quote's original tree doubles both the parent and the consumed base quantities.
    // Updating only a persisted parent would leave the rollup numerator frozen at 1 KG and
    // incorrectly describe 0.2 KG per parent; that is not the intended quantity-change case.
    String repeatKey = key + "-Q2";
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", repeatKey);
    long repeatForm = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, repeatKey);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,business_unit_type) VALUES(?,?,'商用蒸发器','COMMERCIAL')", repeatForm, repeatKey);
    long repeatItem = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, repeatForm);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code) VALUES(?,'商用蒸发器','件','COMMERCIAL','MPP12-fixture',1,'10')", repeatKey);
    manufacturingRawTree(repeatKey, parentCode, raw, date, new BigDecimal("5"));
    zeroPackaging(repeatKey, date);
    ordinaryExpenseSources(repeatKey, repeatForm, date);
    var repeatParent = buildOriginalFixture(repeatForm, repeatItem, repeatKey, month, date, parentCode, Map.of(raw, "KG"));
    assertThat(repeatParent.getQtyPerTop()).isEqualByComparingTo("5");
    var repeatPlan = new PricePreparePlanItem(); repeatPlan.setBomRow(repeatParent);
    repeatPlan.setMaterialCode(parentCode); repeatPlan.setTopProductCode(repeatKey);
    repeatPlan.setItemType("MAKE"); repeatPlan.setStatus("READY");
    var repeatScenario = PricePrepareScenarioContext.oaLocked(repeatItem, "210");
    var repeated = manufacturing.calculate(repeatKey,"COMMERCIAL",month,date,repeatScenario,repeatPlan);
    assertThat(repeated.getUnitPrice()).isEqualByComparingTo(copperLinked ? "2.2" : "39");
    assertThat(repeated.getAmount()).isEqualByComparingTo(copperLinked ? "11" : "195");
    var repeatUses = repeatScenario.monthlyPrices().get().plan().uses();
    assertThat(repeatUses.stream().filter(use -> raw.equals(use.request().family().materialCode())).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("2");
    assertThat(repeatUses.stream().filter(use -> scrapCode.equals(use.request().family().materialCode())).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("0.5");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?,?)", Integer.class, parentCode, raw, scrapCode)).isEqualTo(2);
    var firstMonthlyRows = jdbc.queryForList("SELECT * FROM lp_material_monthly_price WHERE material_code IN (?,?) ORDER BY id", raw, scrapCode);
    var repeatRequest = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    repeatRequest.setOaNo(repeatKey); repeatRequest.setOaFormItemId(repeatItem);
    repeatRequest.setTopProductCode(repeatKey); repeatRequest.setPeriodMonth(month);
    repeatRequest.setPriceAsOfTime(date); repeatRequest.setBusinessUnitType("COMMERCIAL");
    var repeatPrepared = generateThroughWorkbench(repeatRequest);
    assertThat(repeatPrepared.getStatus()).isEqualTo("SUCCESS");
    var repeatFinance = financePreparations.loadPreparedFromOa(repeatPrepared.getPrepareNo());
    saveAggregateCost(repeatKey, repeatItem, month, parentCode, repeatPrepared.getPrepareNo(), repeatFinance.financePrepareNo(),
        copperLinked ? "15" : "195", copperLinked ? "11" : "195");
    assertThat(jdbc.queryForList("SELECT * FROM lp_material_monthly_price WHERE material_code IN (?,?) ORDER BY id", raw, scrapCode))
        .as("不同成品的BOM用量翻倍仍沿用原月价记录，原始价格变化不改写锁定单价")
        .isEqualTo(firstMonthlyRows);
  }
  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void packagingUsesMonthlyChildrenAndDividesByPackageBaseOnce(boolean copperLinked) {
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String parentCode = key + "-PACK", first = key + "-A", second = key + "-B";
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(15).atStartOfDay();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    for (String code : List.of(first, second)) {
      jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag) VALUES(?,'MPP12 包装材料','张','COMMERCIAL','MPP12-fixture',1)", code);
      jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
          + "VALUES('210',?,'MPP12 包装材料','张',?,0,'MPP12-S',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", code, code.equals(first) ? 7 : 2, date.toLocalDate().withDayOfMonth(1));
    }
    if (copperLinked) {
      jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", first);
      MonthlyQuotationSourceFixture.copperLinked(jdbc, linkedRules, linkedSnapshots, effectivePrices,
          transactions, first, month, "张");
    }
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_name,main_category_code,shape_attr) VALUES(?,'MPP12 包装母件','套','COMMERCIAL','MPP12-fixture',1,'包装组件','15155','虚拟')", parentCode);
    var snapshot = new com.sanhua.marketingcost.entity.PackageComponentSnapshot();
    snapshot.setPackageMaterialCode(parentCode); snapshot.setPackageMaterialName("MPP12 包装母件");
    snapshot.setPeriodMonth(month); snapshot.setPriceOrgCode("210"); snapshot.setBusinessUnitType("COMMERCIAL");
    snapshot.setSourceTopProductCode(key); snapshot.setSourceBomPurpose("主制造"); snapshot.setSourceBomSourceType("U9");
    snapshot.setStatus("NORMAL"); snapshot.setPackageParentBaseQty(new BigDecimal("5"));
    packageSnapshots.insert(snapshot);
    for (int index = 0; index < 3; index++) {
      var detail = new com.sanhua.marketingcost.entity.PackageComponentSnapshotDetail();
      detail.setSnapshotId(snapshot.getId()); detail.setPackageMaterialCode(parentCode); detail.setPeriodMonth(month);
      detail.setLineNo(index + 1); detail.setChildMaterialCode(index == 0 ? first : index == 1 ? second : key + "-UNUSED");
      detail.setChildMaterialName("MPP12 包装子件"); detail.setChildShapeAttr("采购件");
      detail.setQtyPerParent(new BigDecimal(index == 0 ? "12" : index == 1 ? "3" : "0"));
      detail.setChildParentBaseQty(new BigDecimal(index == 0 ? "3" : "2"));
      detail.setBusinessUnitType("COMMERCIAL"); packageDetails.insert(detail);
    }
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,shape_attr) VALUES(?,?,'件','COMMERCIAL',?,1,'10','制造件')", key, key, key);
    for (int index = 0; index < 4; index++) {
      String code = index == 0 ? key : index == 1 ? parentCode : index == 2 ? first : second;
      String path = "/" + key + "/" + (index == 0 ? "" : parentCode + "/")
          + (index < 2 ? "" : code + "/");
      var source = new com.sanhua.marketingcost.entity.BomRawHierarchy();
      source.setTopProductCode(key); source.setParentCode(index < 2 ? key : parentCode);
      source.setMaterialCode(code); source.setMaterialName(code); source.setPath(path);
      source.setLevel(index == 0 ? 0 : index == 1 ? 1 : 2); source.setSortSeq(index);
      source.setQtyPerParent(new BigDecimal(index == 0 ? "1" : index == 1 ? "2.5" : index == 2 ? "12" : "3"));
      source.setQtyPerTop(new BigDecimal(index == 0 ? "1" : index == 1 ? "2.5" : index == 2 ? "2" : "0.75"));
      source.setShapeAttr(index == 0 ? "制造件" : index == 1 ? "虚拟" : "采购件");
      if (index == 1) { source.setMaterialCategory1("15155"); source.setMaterialCategory2("包装组件"); }
      source.setBomPurpose("主制造"); source.setBomVersion("MPP12"); source.setBomStatus("已核准");
      source.setIsLeaf(index > 1 ? 1 : 0); source.setU9IsCostFlag(1); source.setSourceType("U9");
      source.setSourceImportBatchId(key); source.setBuildBatchId(key); source.setBuiltAt(date);
      source.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); source.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1)); source.setBusinessUnitType("COMMERCIAL");
      source.setPriceOrgCode("210"); insertStandardFixture(source);
    }
    ordinaryExpenseSources(key, form, date);
    var parent = buildOriginalFixture(form, item, key, month, date, parentCode,
        Map.of(parentCode, "套", first, "张", second, "张"));
    var plan = new PricePreparePlanItem(); plan.setBomRow(parent); plan.setMaterialCode(parentCode);
    plan.setTopProductCode(key); plan.setItemType("PACK"); plan.setStatus("READY");
    var scenario = PricePrepareScenarioContext.oaLocked(item, "210");
    var preview = packaging.calculate(key,key,month,date,"主制造","U9",plan,scenario);
    assertThat(preview.getStatus()).as(preview.getMessage()).isEqualTo("READY");
    assertThat(preview.getUnitPrice()).isEqualByComparingTo(copperLinked ? "20.4" : "18");
    assertThat(preview.getAmount()).isEqualByComparingTo(copperLinked ? "51" : "45");
    assertThat(scenario.monthlyPrices().get()).as("包装基础单价必须来自同次月价会话").isNotNull();
    var uses = scenario.monthlyPrices().get().plan().uses();
    assertThat(uses).hasSize(2);
    assertThat(uses.stream().filter(use -> use.request().family().materialCode().equals(first)).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("6");
    assertThat(uses.stream().filter(use -> use.request().family().materialCode().equals(second)).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("1.5");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?,?)", Integer.class, parentCode, first, second)).isZero();
    var request = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key); request.setOaFormItemId(item); request.setTopProductCode(key); request.setPeriodMonth(month);
    request.setPriceAsOfTime(date); request.setBusinessUnitType("COMMERCIAL");
    var saved = generateThroughWorkbench(request);
    assertThat(saved.getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForList("SELECT material_code FROM lp_material_monthly_price WHERE material_code IN (?,?,?)", String.class, parentCode, first, second)).containsExactlyInAnyOrder(first,second);
    var finance = financePreparations.loadPreparedFromOa(saved.getPrepareNo());
    assertThat(finance.prepareResult().getStatus()).isEqualTo("SUCCESS");
    var financeRow = jdbc.queryForMap("SELECT unit_price,amount FROM lp_price_prepare_item WHERE prepare_no=?", finance.financePrepareNo());
    assertThat((BigDecimal) financeRow.get("unit_price")).isEqualByComparingTo(copperLinked ? "25.2" : "18");
    assertThat((BigDecimal) financeRow.get("amount")).isEqualByComparingTo(copperLinked ? "63" : "45");
    assertThat(financePreparations.loadPreparedFromOa(saved.getPrepareNo()).financePrepareNo()).isEqualTo(finance.financePrepareNo());
    saveAggregateCost(key, item, month, parentCode, saved.getPrepareNo(), finance.financePrepareNo(),
        copperLinked ? "63" : "45", copperLinked ? "51" : "45");
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=70 WHERE material_code=?", first);
    parent.setQtyPerTop(new BigDecimal("5")); bomRows.updateById(parent);
    var repeated = packaging.calculate(key,key,month,date,"主制造","U9",plan,PricePrepareScenarioContext.oaLocked(item,"210"));
    assertThat(repeated.getUnitPrice()).isEqualByComparingTo(copperLinked ? "20.4" : "18");
    assertThat(repeated.getAmount()).isEqualByComparingTo(copperLinked ? "102" : "90");
    jdbc.update("UPDATE lp_package_component_snapshot SET package_parent_base_qty=10 WHERE id=?", snapshot.getId());
    jdbc.update("UPDATE lp_package_component_snapshot_detail SET qty_per_parent=18 WHERE snapshot_id=? AND child_material_code=?", snapshot.getId(), first);
    var changed = packaging.calculate(key,key,month,date,"主制造","U9",plan,PricePrepareScenarioContext.oaLocked(item,"210"));
    assertThat(changed.getUnitPrice()).isEqualByComparingTo(copperLinked ? "15" : "13.2");
    assertThat(changed.getAmount()).isEqualByComparingTo(copperLinked ? "75" : "66");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void aHouseholdStructuralParentIsSelectedBeforeOrdinaryPackagingAndItsChildrenAreNotPriced(boolean sourceChangedAfterTree) throws Exception {
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String parentCode = key + "-HH", childCode = key + "-BASE";
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(15).atStartOfDay();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,business_unit_type) VALUES(?, ?,?,'COMMERCIAL')", form, key, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    ordinarySources(key, parentCode, form, date);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='15155',main_category_name='包装组件',shape_attr='虚拟' WHERE material_code=?", parentCode);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET shape_attr='虚拟',is_leaf=0,material_category_1='15155',material_category_2='包装组件' WHERE top_product_code=? AND material_code=?", key, parentCode);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,shape_attr) VALUES(?,?,'件','COMMERCIAL',?,1,'采购件')", childCode, childCode, key);
    var child = new com.sanhua.marketingcost.entity.BomRawHierarchy();
    child.setTopProductCode(key); child.setParentCode(parentCode); child.setMaterialCode(childCode); child.setMaterialName(childCode);
    child.setPath("/" + key + "/" + parentCode + "/" + childCode + "/"); child.setLevel(2); child.setSortSeq(1);
    child.setQtyPerParent(new BigDecimal("2")); child.setQtyPerTop(new BigDecimal("5")); child.setShapeAttr("采购件");
    child.setBomPurpose("主制造"); child.setBomVersion("MPP12"); child.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); child.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1));
    child.setBomStatus("已核准"); child.setIsLeaf(1); child.setU9IsCostFlag(1); child.setSourceType("U9");
    child.setSourceImportBatchId(key); child.setBuildBatchId(key); child.setBuiltAt(date); child.setPriceOrgCode("210");
    child.setBusinessUnitType("COMMERCIAL"); insertStandardFixture(child);
    var original = monthlyU9.read(new com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext(
        form, item, key, month, "COMMERCIAL", key, key, null, null, "210", "COMMERCIAL", date.toLocalDate(), date));
    assertThat(original.status()).as(original.message()).isEqualTo(com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult.Status.AVAILABLE);
    var rawRows = rawHierarchy.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers
        .lambdaQuery(com.sanhua.marketingcost.entity.BomRawHierarchy.class)
        .eq(com.sanhua.marketingcost.entity.BomRawHierarchy::getBuildBatchId, key));
    var keys = new HashMap<String, String>(); rawRows.forEach(raw -> keys.put(raw.getPath(), "NODE-" + raw.getId()));
    String build = key + "-EFFECTIVE";
    for (var raw : rawRows) {
      var node = new com.sanhua.marketingcost.entity.QuoteEffectiveBomNode();
      node.setOriginMonthlySnapshotId(original.monthlySnapshotId()); node.setEffectiveVariantHash(original.structureFingerprint());
      node.setBuildBatchId(build); node.setTopProductCode(key); node.setCostPeriodMonth(month); node.setPriceOrgCode("210");
      node.setNodeKey(keys.get(raw.getPath()));
      int slash = raw.getPath().lastIndexOf('/', raw.getPath().length() - 2);
      node.setParentNodeKey(raw.getLevel() == 0 ? null : keys.get(raw.getPath().substring(0, slash + 1)));
      node.setNodeLevel(raw.getLevel()); node.setSortSeq(raw.getSortSeq()); node.setNodePath(raw.getPath());
      node.setMaterialCode(raw.getMaterialCode()); node.setMaterialName(raw.getMaterialName()); node.setMaterialUnit("件");
      node.setQtyPerParent(raw.getQtyPerParent()); node.setQtyPerTop(raw.getQtyPerTop());
      node.setEffectiveMaterialShape(com.sanhua.marketingcost.enums.QuoteMaterialShape.fromU9(raw.getShapeAttr()).name());
      node.setSourceMaterialShape(node.getEffectiveMaterialShape()); node.setShapeResolutionSource("U9");
      node.setSourceBomType("U9"); node.setSourceBomBatchId(key); node.setSourceHierarchyId(raw.getId()); node.setSourceNodePath(raw.getPath());
      effectiveNodes.insert(node);
    }
    var record = new com.sanhua.marketingcost.entity.QuoteBomPreparationRecord();
    record.setOaFormId(form); record.setOaFormItemId(item); record.setOaNo(key); record.setQuoteProductCode(key);
    record.setPriceOrgCode("210"); record.setMaterialOrganizationCode("COMMERCIAL"); record.setProductType("NON_BARE");
    record.setCostPeriodMonth(month); record.setPreparationStatus("READY"); record.setActiveFlag(1); preparationRecords.insert(record);
    if (!sourceChangedAfterTree) publishHousehold(parentCode, month);
    costingBoms.buildFromEffectiveBom(item, build);
    if (sourceChangedAfterTree) publishHousehold(parentCode, month);
    var priced = bomRows.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(BomCostingRow.class)
        .eq(BomCostingRow::getOaFormItemId, item));
    var household = priced.stream().filter(row -> parentCode.equals(row.getMaterialCode())).findFirst().orElseThrow();
    assertThat(household.getSettlementRowType()).isEqualTo(sourceChangedAfterTree ? "PACKAGE_PARENT" : "HOUSEHOLD_INQUIRY");
    if (!sourceChangedAfterTree) assertThat(household.getSubtreeCostRequired()).isZero();
    assertThat(household.getQtyPerTop()).isEqualByComparingTo("2.5");
    assertThat(priced).noneSatisfy(row -> assertThat(row.getMaterialCode()).isEqualTo(childCode));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?)", Integer.class, parentCode, childCode)).isZero();
    var request = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key); request.setOaFormItemId(item); request.setTopProductCode(key); request.setPeriodMonth(month);
    request.setPriceAsOfTime(date); request.setBusinessUnitType("COMMERCIAL");
    var preview = preparations.calculate(request);
    assertThat(preview.getSummary().getStatus()).as(preview.getSummary().getMessage()).isEqualTo("SUCCESS");
    assertThat(preview.getItems()).hasSize(1);
    assertThat(preview.getItems().getFirst().getUnitPrice()).isEqualByComparingTo("20.9853");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?)", Integer.class, parentCode, childCode)).isZero();
    assertThat(bomRows.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(BomCostingRow.class)
        .eq(BomCostingRow::getOaFormItemId, item)).stream().filter(row -> parentCode.equals(row.getMaterialCode()))
        .findFirst().orElseThrow().getSettlementRowType()).isEqualTo(household.getSettlementRowType());
    var saved = generateThroughWorkbench(request);
    assertThat(saved.getStatus()).as(saved.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForList("SELECT material_code FROM lp_material_monthly_price WHERE material_code IN (?,?)", String.class, parentCode, childCode)).containsExactly(parentCode);
    assertThat(jdbc.queryForObject("SELECT monthly_pricing_type FROM lp_price_prepare_item WHERE prepare_no=?", String.class, saved.getPrepareNo())).isEqualTo("HOUSEHOLD_INQUIRY");
    var encoded = jdbc.queryForObject("SELECT input_snapshot_json FROM lp_price_prepare_item WHERE prepare_no=?", String.class, saved.getPrepareNo());
    var adopted = new MonthlyPriceDocumentCodec(new com.fasterxml.jackson.databind.ObjectMapper()).decode(encoded, MonthlyPreparationPrice.class);
    assertThat(adopted.monthlyInputs().suppressedPaths()).as("正式家用准备必须保存原树中被覆盖的路径")
        .anySatisfy(path -> assertThat(MonthlyBomPricingScope.pathKey(path)).isEqualTo(key + "/" + parentCode + "/" + childCode));
    financePreparations.loadPreparedFromOa(saved.getPrepareNo());
    var cost = quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(form), oaItems.selectById(item), month, saved.getPrepareNo(), key, null, true));
    compareRepriceCalculation(cost,form,item,month,saved.getPrepareNo());
    assertThat(cost.financeMaterialCost()).as("家用整体不得重复计入普通 M0").isZero();
    assertThat(cost.totalCost()).isEqualByComparingTo("66.611562");
    assertThat(cost.finalQuoteAmount()).isEqualByComparingTo("66.611562");
    var stored = monthlyCosts.read("COMMERCIAL", cost.version().getId());
    assertThat(stored.snapshot().calculation().householdSubtotal()).isEqualByComparingTo("62.133895");
    assertThat(stored.parts()).hasSize(1);
    assertThat(stored.parts().getFirst().getPartCode()).isEqualTo(parentCode);
  }

  @Test
  void workbenchFinanceFailureRollsBackBothPreparationsAndRetryReusesAdoptedFact() {
    String key = "MPP12-TX-" + UUID.randomUUID().toString().substring(0, 10);
    String material = key + "-PART";
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(15).atStartOfDay();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    ordinarySources(key, material, form, date);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
        + "VALUES('210',?,?,'件',11.3,0,'MPP12-S',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", material, material, date.toLocalDate().withDayOfMonth(1));
    buildOriginalFixture(form, item, key, month, date, material, Map.of());
    var request = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key); request.setOaFormItemId(item); request.setTopProductCode(key);
    request.setPeriodMonth(month); request.setPriceAsOfTime(date); request.setBusinessUnitType("COMMERCIAL");
    // This extra disposable-test trigger only rejects this fixture's finance write. Existing
    // production monthly-reference triggers and their locks remain active throughout the test.
    String trigger = "mpp12_finance_reject_" + key.replace("-", "");
    jdbc.execute("CREATE TRIGGER " + trigger + " BEFORE INSERT ON lp_price_prepare_batch FOR EACH ROW BEGIN "
        + "IF NEW.oa_no='" + key + "' AND NEW.scenario_type='FINANCE_QUOTE_BASE' THEN "
        + "SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='MPP12_FINANCE_PROJECTION_REJECT'; END IF; END");
    try {
      org.assertj.core.api.Assertions.assertThatThrownBy(() -> generateThroughWorkbench(request))
          .hasStackTraceContaining("MPP12_FINANCE_PROJECTION_REJECT");
    } finally { jdbc.execute("DROP TRIGGER " + trigger); }
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_prepare_batch WHERE oa_no=?", Integer.class, key)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_prepare_item WHERE oa_no=?", Integer.class, key)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_costing_workspace WHERE oa_form_item_id=? AND current_prepare_no IS NOT NULL", Integer.class, item)).isZero();
    long adopted = jdbc.queryForObject("SELECT id FROM lp_material_monthly_price WHERE material_code=?", Long.class, material);
    var saved = generateThroughWorkbench(request);
    assertThat(saved.getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_prepare_batch WHERE oa_no=?", Integer.class, key)).isEqualTo(2);
    assertThat(jdbc.queryForList("SELECT monthly_price_id FROM lp_price_prepare_item WHERE oa_no=? ORDER BY id", Long.class, key)).containsExactly(adopted, adopted);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?", Integer.class, material)).isEqualTo(1);
  }

  private com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateResult generateThroughWorkbench(
      com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest request) {
    var command = new com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest();
    command.setPeriodMonth(request.getPeriodMonth()); command.setPriceAsOfTime(request.getPriceAsOfTime());
    command.setIncludeFinanceComparison(true);
    var result = workbench.generate(request.getOaNo(), request.getOaFormItemId(), command);
    assertThat(result.getGeneratedResult().getStatus()).as(result.getGeneratedResult().getMessage()).isEqualTo("SUCCESS");
    assertThat(result.getFinanceGeneratedResult().getStatus()).as(result.getFinanceGeneratedResult().getMessage()).isEqualTo("SUCCESS");
    assertThat(result.getSourceRevision()).isNotBlank();
    return result.getGeneratedResult();
  }

  private void publishHousehold(String parentCode, String month) throws Exception {
    try (var stream = getClass().getResourceAsStream("/household-inquiry/real-20261023.xls");
         var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(stream);
         var bytes = new java.io.ByteArrayOutputStream()) {
      var sheet = book.getSheet("10月线圈询价");
      for (int index = sheet.getLastRowNum(); index > 2; index--)
        if (sheet.getRow(index) != null) sheet.removeRow(sheet.getRow(index));
      sheet.getRow(2).getCell(0).setCellValue(parentCode); sheet.getRow(2).getCell(4).setCellValue("20.9853");
      // These cases isolate household structural boundaries; Cu/Zn differences have their own full-chain cases.
      sheet.getRow(2).getCell(5).setCellValue(0);sheet.getRow(2).getCell(6).setCellValue(0);
      book.write(bytes);
      var preview = householdInquiries.preview("COMMERCIAL", "MPP12", bytes.toByteArray(), "mpp12-controlled-household.xls", month);
      householdInquiries.publish("COMMERCIAL", "MPP12", new com.sanhua.marketingcost.service.pricing.household.HouseholdInquiryModels.PublishRequest(
          preview.previewId(), preview.publishRequestId(), preview.previewFingerprint()));
    }
  }

  private void manufacturingRawTree(String top, String parent, String raw, LocalDateTime date,
      BigDecimal parentQuantity) {
    for (int level = 0; level < 3; level++) {
      String code = level == 0 ? top : level == 1 ? parent : raw;
      var source = new com.sanhua.marketingcost.entity.BomRawHierarchy();
      source.setTopProductCode(top); source.setParentCode(level < 2 ? top : parent); source.setMaterialCode(code);
      source.setPath("/" + top + "/" + (level == 0 ? "" : parent + "/") + (level < 2 ? "" : raw + "/"));
      source.setLevel(level); source.setSortSeq(1);
      source.setQtyPerParent(level == 0 ? BigDecimal.ONE : level == 1 ? parentQuantity : new BigDecimal("0.4"));
      source.setQtyPerTop(level == 0 ? BigDecimal.ONE : level == 1 ? parentQuantity : parentQuantity.multiply(new BigDecimal("0.4")));
      source.setMaterialName(code); source.setShapeAttr(level == 2 ? "采购件" : "制造件");
      source.setBomPurpose("主制造"); source.setBomVersion("MPP12"); source.setBomStatus("已核准");
      source.setIsLeaf(level == 2 ? 1 : 0); source.setU9IsCostFlag(1); source.setSourceType("U9");
      source.setSourceImportBatchId(top); source.setBuildBatchId(top); source.setBuiltAt(date);
      source.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); source.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1)); source.setBusinessUnitType("COMMERCIAL");
      source.setPriceOrgCode("210"); insertStandardFixture(source);
    }
  }

  private BomCostingRow buildOriginalFixture(long form, long item, String key, String month,
      LocalDateTime date, String pricedMaterial, Map<String, String> units) {
    var original = monthlyU9.read(new com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext(
        form, item, key, month, "COMMERCIAL", key, key, null, null, "210", "COMMERCIAL", date.toLocalDate(), date));
    assertThat(original.status()).as(original.message())
        .isEqualTo(com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult.Status.AVAILABLE);
    var sources = rawHierarchy.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers
        .lambdaQuery(com.sanhua.marketingcost.entity.BomRawHierarchy.class)
        .eq(com.sanhua.marketingcost.entity.BomRawHierarchy::getBuildBatchId, key));
    var keys = new HashMap<String, String>(); sources.forEach(raw -> keys.put(raw.getPath(), "NODE-" + raw.getId()));
    String build = key + "-EFFECTIVE";
    for (var raw : sources) {
      var node = new com.sanhua.marketingcost.entity.QuoteEffectiveBomNode();
      node.setOriginMonthlySnapshotId(original.monthlySnapshotId()); node.setEffectiveVariantHash(original.structureFingerprint());
      node.setBuildBatchId(build); node.setTopProductCode(key); node.setCostPeriodMonth(month); node.setPriceOrgCode("210");
      node.setNodeKey(keys.get(raw.getPath()));
      int slash = raw.getPath().lastIndexOf('/', raw.getPath().length() - 2);
      node.setParentNodeKey(raw.getLevel() == 0 ? null : keys.get(raw.getPath().substring(0, slash + 1)));
      node.setNodeLevel(raw.getLevel()); node.setSortSeq(raw.getSortSeq()); node.setNodePath(raw.getPath());
      node.setMaterialCode(raw.getMaterialCode()); node.setMaterialName(raw.getMaterialName());
      node.setMaterialUnit(units.getOrDefault(raw.getMaterialCode(), "件"));
      node.setQtyPerParent(raw.getQtyPerParent()); node.setQtyPerTop(raw.getQtyPerTop());
      node.setEffectiveMaterialShape(com.sanhua.marketingcost.enums.QuoteMaterialShape.fromU9(raw.getShapeAttr()).name());
      node.setSourceMaterialShape(node.getEffectiveMaterialShape()); node.setShapeResolutionSource("U9");
      node.setSourceBomType("U9"); node.setSourceBomBatchId(key); node.setSourceHierarchyId(raw.getId());
      node.setSourceNodePath(raw.getPath()); effectiveNodes.insert(node);
    }
    var record = new com.sanhua.marketingcost.entity.QuoteBomPreparationRecord();
    record.setOaFormId(form); record.setOaFormItemId(item); record.setOaNo(key); record.setQuoteProductCode(key);
    record.setPriceOrgCode("210"); record.setMaterialOrganizationCode("COMMERCIAL"); record.setProductType("NON_BARE");
    record.setCostPeriodMonth(month); record.setPreparationStatus("READY"); record.setActiveFlag(1);
    preparationRecords.insert(record);
    costingBoms.buildFromEffectiveBom(item, build);
    return bomRows.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(BomCostingRow.class)
        .eq(BomCostingRow::getOaFormItemId, item).eq(BomCostingRow::getMaterialCode, pricedMaterial));
  }

  private void ordinarySources(String product, String material, long formId, LocalDateTime date) {
    String division = "MPP12-" + product;
    jdbc.update("UPDATE oa_form SET process_code='FI-SC-005',accounting_period_month=?,source_business_division=?,applicant_dept=?,expense_product_category='商用直销产品' WHERE id=?",
        YearMonth.from(date).toString(), division, division, formId);
    for (String code : List.of(product, material))
      jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,shape_attr,production_division,product_attr) VALUES(?,?,'件','COMMERCIAL',?,1,?, ?,?,'标准品')",
          code, code, product, code.equals(product) ? "11" : "15", code.equals(product) ? "制造件" : "采购件", division);
    for (int level = 0; level < 2; level++) {
      var raw = new com.sanhua.marketingcost.entity.BomRawHierarchy();
      String code = level == 0 ? product : material;
      raw.setTopProductCode(product); raw.setParentCode(product); raw.setMaterialCode(code); raw.setMaterialName(code);
      raw.setPath("/" + product + "/" + (level == 0 ? "" : material + "/")); raw.setLevel(level); raw.setSortSeq(level);
      raw.setQtyPerParent(new BigDecimal(level == 0 ? "1" : "2.5")); raw.setQtyPerTop(raw.getQtyPerParent());
      raw.setShapeAttr(level == 0 ? "制造件" : "采购件"); raw.setBomPurpose("主制造"); raw.setBomVersion("MPP12");
      raw.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); raw.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1)); raw.setBomStatus("已核准");
      raw.setIsLeaf(level); raw.setU9IsCostFlag(1); raw.setSourceType("U9"); raw.setSourceImportBatchId(product);
      raw.setBuildBatchId(product); raw.setBuiltAt(date); raw.setPriceOrgCode("210"); raw.setBusinessUnitType("COMMERCIAL"); insertStandardFixture(raw);
    }
    zeroPackaging(product, date);
    ordinaryExpenseSources(product, formId, date);
  }

  private void zeroPackaging(String product, LocalDateTime date) {
    // The public BOM explicitly supplies a packaging relation with zero consumption.
    // It confirms the structure without adopting unused packaging material prices.
    String packageCode = product + "-ZERO-PACK", packageChild = product + "-ZERO-CHILD";
    for (int index = 0; index < 2; index++) {
      String code = index == 0 ? packageCode : packageChild;
      jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,main_category_name,shape_attr) VALUES(?,?,'件','COMMERCIAL',?,1,?,?,?)",
          code, code, product, index == 0 ? "15155" : "15", index == 0 ? "包装组件" : "普通物料", index == 0 ? "虚拟" : "采购件");
      var raw = new com.sanhua.marketingcost.entity.BomRawHierarchy();
      raw.setTopProductCode(product); raw.setParentCode(index == 0 ? product : packageCode);
      raw.setMaterialCode(code); raw.setMaterialName(code);
      raw.setPath("/" + product + "/" + packageCode + "/" + (index == 0 ? "" : packageChild + "/"));
      raw.setLevel(index + 1); raw.setSortSeq(index + 2); raw.setQtyPerParent(index == 0 ? BigDecimal.ZERO : BigDecimal.ONE);
      raw.setQtyPerTop(BigDecimal.ZERO); raw.setShapeAttr(index == 0 ? "虚拟" : "采购件");
      raw.setBomPurpose("主制造"); raw.setBomVersion("MPP12"); raw.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); raw.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1));
      raw.setBomStatus("已核准"); raw.setIsLeaf(index); raw.setU9IsCostFlag(1); raw.setSourceType("U9");
      raw.setSourceImportBatchId(product); raw.setBuildBatchId(product); raw.setBuiltAt(date);
      raw.setPriceOrgCode("210"); raw.setBusinessUnitType("COMMERCIAL"); insertStandardFixture(raw);
    }
  }

  private void ordinaryExpenseSources(String product, long formId, LocalDateTime date) {
    String division = "MPP12-" + product;
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='11',production_division=?,product_attr='标准品' WHERE material_code=?", division, product);
    jdbc.update("UPDATE oa_form SET process_code='FI-SC-005',accounting_period_month=?,source_business_division=?,applicant_dept=?,expense_product_category='商用直销产品' WHERE id=?", YearMonth.from(date).toString(), division, division, formId);
    int year = date.getYear();
    for (String type : List.of("SALARY_DIRECT", "SALARY_INDIRECT"))
      jdbc.update("INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,source_table,source_row_ids,amount_yuan,business_unit_type) VALUES(?,?,?,?,?,'MPP12-controlled','[]',?,'COMMERCIAL')",
          year, type, product, YearMonth.from(date).toString(), type, type.equals("SALARY_DIRECT") ? 1 : 2);
    jdbc.update("INSERT INTO lp_quality_loss_rate(bare_product_code,rate_year,business_unit_type,loss_rate) VALUES(?,?,'COMMERCIAL',0.01)", product, year);
    jdbc.update("INSERT INTO lp_manufacture_rate(company,business_unit,product_category,product_subcategory,fee_rate,period,rate_year,business_unit_type,product_code,match_level,match_key) VALUES(?,'COMMERCIAL',?,?,0.1,?,?,'COMMERCIAL',?,'MATERIAL_CODE',?)",
        product, product, product, YearMonth.from(date).toString(), year, product, product);
    jdbc.update("INSERT INTO lp_three_expense_rate(company,business_unit,department,management_expense_rate,finance_expense_rate,sales_expense_rate,three_expense_rate_2025,three_expense_rate_2026,period,period_year,business_unit_type,product_category,product_line,applicant_department) VALUES(?,'COMMERCIAL',?,0.1,0.03,0.2,0.33,0.33,?,?,'COMMERCIAL','商用直销产品','国内产线',?)",
        product, division, YearMonth.from(date).toString(), year, division);
    // Monthly price tests isolate price adoption; required fee subjects are explicit
    // zero-rate configurations in this disposable fixture, not missing public data.
    for (String subject : List.of("水电费用", "大修费用", "工装零星费用"))
      jdbc.update("INSERT INTO lp_department_fund_rate(business_unit,business_division,expense_subject,rate_year,business_unit_type,manhour_rate,quote_ratio,rate_calculation_mode) VALUES(?,?,?,?,'COMMERCIAL',1,0,'FINAL_QUOTE')",
          division, division, subject, year);
  }

  @Test
  void meterPurchasedInputInsideManufacturingSavesBothProductsWithoutInventedWeights() throws Exception {
    boolean copperLinked = false;
    String key = "MPP12-" + UUID.randomUUID().toString().substring(0, 12);
    String raw = key + "-RAW", parentCode = key + "-MAKE", scrapCode = key + "-SCRAP";
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(15).atStartOfDay();
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", key);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,business_unit_type) VALUES(?,?,'COMMERCIAL')", form, key);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("UPDATE oa_form_item SET product_name='商用蒸发器' WHERE id=?", item);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,global_seg_3_theoretical_net_weight) VALUES(?,'MPP12 母件','件','COMMERCIAL','MPP12-fixture',1,'')", parentCode);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag) VALUES(?,'MPP12 原料','米','COMMERCIAL','MPP12-fixture',1)", raw);
    jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) "
        + "VALUES('210',?,'MPP12 原料','米',0.785,0,'MPP12-S',?,'2099-01-01','COMMERCIAL','PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())", raw, date.toLocalDate().withDayOfMonth(1));
    if (copperLinked) {
      jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?", raw);
      MonthlyQuotationSourceFixture.copperLinked(jdbc, linkedRules, linkedSnapshots, effectivePrices,
          transactions, raw, month, "KG");
    }
    jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) "
        + "VALUES('COMMERCIAL',?,?,'MPP12 废料','FIXED',10,'{}','IMPORT',?,?,'MPP12',NOW(),'MPP12',NOW())", month, scrapCode, month, "f".repeat(64));
    var child = new com.sanhua.marketingcost.entity.BomU9Source();
    child.setImportBatchId(key); child.setSourceType("U9"); child.setPriceOrgCode("210");
    child.setImportedAt(date); child.setImportedBy("MPP12");
    child.setParentMaterialNo(parentCode); child.setChildMaterialNo(raw); child.setStockUnit("米");
    child.setBomPurpose("主制造"); child.setBomVersion("MPP12"); child.setChildSeq(1);
    child.setQtyPerParent(new BigDecimal("0.0108")); child.setEffectiveFrom(date.toLocalDate().withDayOfMonth(1)); child.setEffectiveTo(java.time.LocalDate.of(2099, 1, 1));
    u9Rows.insert(child);
    jdbc.update("INSERT INTO lp_u9_bom_byproduct_master(price_org_code,parent_material_no,bom_purpose,version_no,output_type,byproduct_material_no,output_qty,unit,status,effective_from,effective_to) VALUES('210',?,'主制造','MPP12','副产品',?,0.0317,'g','已核准',?,'2099-01-01')",parentCode,scrapCode,date.toLocalDate().withDayOfMonth(1));
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code) VALUES(?,'商用蒸发器','件','COMMERCIAL','MPP12-fixture',1,'10')", key);
    manufacturingRawTree(key, parentCode, raw, date, new BigDecimal("2"));
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=0.0108,qty_per_top=0.0216 WHERE build_batch_id=? AND material_code=?",key,raw);
    zeroPackaging(key, date);
    ordinaryExpenseSources(key, form, date);
    var mapping = new com.sanhua.marketingcost.entity.MaterialScrapRef();
    mapping.setMaterialCode(raw); mapping.setScrapCode(scrapCode); mapping.setScrapUnit("KG");
    mapping.setBusinessUnitType("COMMERCIAL"); mapping.setRatio(BigDecimal.ONE); scrapMappings.insert(mapping);
    // Use the existing special-purchase rollup rule to produce a manufacturing parent and
    // its actual base sub-reference; the test never inserts settlement rows itself.
    var rollup = new com.sanhua.marketingcost.entity.BomSettlementRule();
    rollup.setRuleCode(key); rollup.setRuleName(key); rollup.setRuleCategory("SPECIAL_PURCHASE_ROLLUP");
    rollup.setSettlementAction("ROLLUP_TO_PARENT"); rollup.setSettlementRowType("SPECIAL_ROLLUP_PARENT");
    rollup.setSubRefType("SPECIAL_ROLLUP_CHILD"); rollup.setMarkSubtreeCostRequired(1);
    rollup.setMatchConditionJson("{\"nodeConditions\":[{\"field\":\"material_code\",\"op\":\"EQ\",\"value\":\"" + raw + "\"}]}");
    rollup.setPriority(1); rollup.setEnabled(1); rollup.setDeleted(0); rollup.setBusinessUnitType("COMMERCIAL");
    settlementRules.insert(rollup);
    var parent = buildOriginalFixture(form, item, key, month, date, parentCode, Map.of(raw, "米"));
    var plan = new PricePreparePlanItem(); plan.setBomRow(parent); plan.setMaterialCode(parentCode);
    plan.setTopProductCode(key); plan.setItemType("MAKE"); plan.setStatus("READY");
    var scenario = PricePrepareScenarioContext.oaLocked(item, "210");
    var preview = manufacturing.calculate(key,"COMMERCIAL",month,date,scenario,plan);
    assertThat(preview.getStatus()).as(preview.getMessage()).isEqualTo("READY");
    assertThat(preview.getUnitPrice()).isEqualByComparingTo(copperLinked ? "2.2" : "0.008161");
    assertThat(preview.getAmount()).isEqualByComparingTo(copperLinked ? "5.5" : "0.016322");
    var uses = scenario.monthlyPrices().get().plan().uses();
    assertThat(uses).hasSize(2);
    assertThat(uses.stream().filter(use -> use.request().family().materialCode().equals(raw)).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("0.0216");
    assertThat(uses.stream().filter(use -> use.request().family().materialCode().equals(scrapCode)).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("0.0000634");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?,?)",Integer.class,parentCode,raw,scrapCode)).isZero();
    var request = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    request.setOaNo(key); request.setOaFormItemId(item); request.setTopProductCode(key); request.setPeriodMonth(month);
    request.setPriceAsOfTime(date); request.setBusinessUnitType("COMMERCIAL");
    var prepared = generateThroughWorkbench(request);
    assertThat(prepared.getStatus()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForList("SELECT material_code FROM lp_material_monthly_price WHERE material_code IN (?,?,?)",String.class,parentCode,raw,scrapCode)).containsExactlyInAnyOrder(raw,scrapCode);
    var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
    var stored = json.readTree(jdbc.queryForObject("SELECT input_snapshot_json FROM lp_price_prepare_item WHERE prepare_no=?", String.class, prepared.getPrepareNo()));
    assertThat(stored.path("monthlyInputs").isTextual()).as("制造准备必须保存实际采用请求、基础用量和依赖闭包").isTrue();
    assertThat(stored.path("rows").get(0).path("grossWeightG").isNull()).isTrue();
    assertThat(stored.path("rows").get(0).path("netWeightG").isNull()).isTrue();
    assertThat(stored.path("rows").get(0).path("stockUnit").asText()).isEqualTo("米");
    assertThat(stored.path("rows").get(0).path("recoveredScrapWeightG").decimalValue()).isEqualByComparingTo("0.0317");
    var inputs = json.readTree(json.readTree(stored.path("monthlyInputs").asText()).path("document").asText());
    assertThat(inputs.path("prices")).hasSize(2);
    assertThat(inputs.path("uses")).hasSize(2);
    assertThat(inputs.path("rootPath").asText()).isEqualTo(MonthlyBomPricingScope.pathKey(parent.getPath()));
    var quantities = new HashMap<String, BigDecimal>();
    inputs.path("uses").forEach(use -> quantities.put(use.path("request").path("family").path("materialCode").asText(), use.path("cumulativeQuantity").decimalValue()));
    assertThat(quantities.get(raw)).isEqualByComparingTo("0.0216");
    assertThat(quantities.get(scrapCode)).isEqualByComparingTo("0.0000634");
    inputs.path("prices").forEach(price -> assertThat(price.path("selection").path("monthlyPriceId").asLong()).isPositive());
    var finance = financePreparations.loadPreparedFromOa(prepared.getPrepareNo());
    var financial = jdbc.queryForMap("SELECT unit_price,amount,input_snapshot_json FROM lp_price_prepare_item WHERE prepare_no=?", finance.financePrepareNo());
    assertThat((BigDecimal) financial.get("unit_price")).isEqualByComparingTo(copperLinked ? "3" : "0.008161");
    assertThat((BigDecimal) financial.get("amount")).isEqualByComparingTo(copperLinked ? "7.5" : "0.016322");
    assertThat(financePreparations.loadPreparedFromOa(prepared.getPrepareNo()).financePrepareNo()).isEqualTo(finance.financePrepareNo());
    saveAggregateCost(key, item, month, parentCode, prepared.getPrepareNo(), finance.financePrepareNo(),
        copperLinked ? "7.5" : "0.016322", copperLinked ? "5.5" : "0.016322");
    var damaged = json.readTree(financial.get("input_snapshot_json").toString());
    ((com.fasterxml.jackson.databind.node.ObjectNode) damaged.path("rows").get(0)).put("rawUnitPrice", new BigDecimal("999"));
    jdbc.update("UPDATE lp_price_prepare_item SET input_snapshot_json=? WHERE prepare_no=?", damaged.toString(), finance.financePrepareNo());
    org.assertj.core.api.Assertions.assertThatThrownBy(() -> financePreparations.loadPreparedFromOa(prepared.getPrepareNo()))
        .as("保存的自制件用价损坏必须拒绝，不能以当前计算结果表掩盖")
        .isInstanceOf(IllegalStateException.class);
    jdbc.update("UPDATE lp_price_prepare_item SET input_snapshot_json=? WHERE prepare_no=?", financial.get("input_snapshot_json").toString(), finance.financePrepareNo());
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=180 WHERE material_code=?", raw);
    // A new quote's original tree doubles both the parent and the consumed base quantities.
    // Updating only a persisted parent would leave the rollup numerator frozen at 1 KG and
    // incorrectly describe 0.2 KG per parent; that is not the intended quantity-change case.
    String repeatKey = key + "-Q2";
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)", repeatKey);
    long repeatForm = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, repeatKey);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,business_unit_type) VALUES(?,?,'商用蒸发器','COMMERCIAL')", repeatForm, repeatKey);
    long repeatItem = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, repeatForm);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code) VALUES(?,'商用蒸发器','件','COMMERCIAL','MPP12-fixture',1,'10')", repeatKey);
    manufacturingRawTree(repeatKey, parentCode, raw, date, new BigDecimal("4"));
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=0.0108,qty_per_top=0.0432 WHERE build_batch_id=? AND material_code=?",repeatKey,raw);
    zeroPackaging(repeatKey, date);
    ordinaryExpenseSources(repeatKey, repeatForm, date);
    var repeatParent = buildOriginalFixture(repeatForm, repeatItem, repeatKey, month, date, parentCode, Map.of(raw, "米"));
    assertThat(repeatParent.getQtyPerTop()).isEqualByComparingTo("4");
    var repeatPlan = new PricePreparePlanItem(); repeatPlan.setBomRow(repeatParent);
    repeatPlan.setMaterialCode(parentCode); repeatPlan.setTopProductCode(repeatKey);
    repeatPlan.setItemType("MAKE"); repeatPlan.setStatus("READY");
    var repeatScenario = PricePrepareScenarioContext.oaLocked(repeatItem, "210");
    var repeated = manufacturing.calculate(repeatKey,"COMMERCIAL",month,date,repeatScenario,repeatPlan);
    assertThat(repeated.getUnitPrice()).isEqualByComparingTo(copperLinked ? "2.2" : "0.008161");
    assertThat(repeated.getAmount()).isEqualByComparingTo(copperLinked ? "11" : "0.032644");
    var repeatUses = repeatScenario.monthlyPrices().get().plan().uses();
    assertThat(repeatUses.stream().filter(use -> raw.equals(use.request().family().materialCode())).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("0.0432");
    assertThat(repeatUses.stream().filter(use -> scrapCode.equals(use.request().family().materialCode())).findFirst().orElseThrow().cumulativeQuantity()).isEqualByComparingTo("0.0001268");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code IN (?,?,?)", Integer.class, parentCode, raw, scrapCode)).isEqualTo(2);
    var firstMonthlyRows = jdbc.queryForList("SELECT * FROM lp_material_monthly_price WHERE material_code IN (?,?) ORDER BY id", raw, scrapCode);
    var repeatRequest = new com.sanhua.marketingcost.dto.priceprepare.PricePrepareGenerateRequest();
    repeatRequest.setOaNo(repeatKey); repeatRequest.setOaFormItemId(repeatItem);
    repeatRequest.setTopProductCode(repeatKey); repeatRequest.setPeriodMonth(month);
    repeatRequest.setPriceAsOfTime(date); repeatRequest.setBusinessUnitType("COMMERCIAL");
    var repeatPrepared = generateThroughWorkbench(repeatRequest);
    assertThat(repeatPrepared.getStatus()).isEqualTo("SUCCESS");
    var repeatFinance = financePreparations.loadPreparedFromOa(repeatPrepared.getPrepareNo());
    saveAggregateCost(repeatKey, repeatItem, month, parentCode, repeatPrepared.getPrepareNo(), repeatFinance.financePrepareNo(),
        copperLinked ? "15" : "0.032644", copperLinked ? "11" : "0.032644");
    assertThat(jdbc.queryForList("SELECT * FROM lp_material_monthly_price WHERE material_code IN (?,?) ORDER BY id", raw, scrapCode))
        .as("不同成品的BOM用量翻倍仍沿用原月价记录，原始价格变化不改写锁定单价")
        .isEqualTo(firstMonthlyRows);
    for (var identity : List.of(Map.entry(key,item),Map.entry(repeatKey,repeatItem))) {
      var successRequest = new com.sanhua.marketingcost.dto.quotecosting.QuoteCostRunTrialRequest();
      successRequest.setPeriodMonth(month);
      var freshPrepared = generateThroughWorkbench(identity.getKey().equals(key) ? request : repeatRequest);
      successRequest.setPricePrepareNo(freshPrepared.getPrepareNo());
      ordinaryWorkbench.runToSuccess(identity.getKey(),identity.getValue(),successRequest,"non-weight-input-test");
      long version = jdbc.queryForObject("SELECT id FROM lp_quote_cost_run_version WHERE oa_no=? AND status='SUCCESS' AND reprice_no IS NULL ORDER BY id DESC LIMIT 1",Long.class,identity.getKey());
      var requestExport = java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1:"+httpPort+"/api/v1/quote-requests/"+identity.getKey()+"/items/"+identity.getValue()+"/cost-run/versions/"+version+"/export"))
          .header("Authorization","Bearer "+jwt.generateToken("admin","COMMERCIAL")).GET().build();
      var response = java.net.http.HttpClient.newHttpClient().send(requestExport,java.net.http.HttpResponse.BodyHandlers.ofByteArray());
      assertThat(response.statusCode()).isEqualTo(200);
      try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(response.body()))) {
        assertThat(book.getNumberOfSheets()).isPositive();
        boolean priceFound=false;
        for(var sheet:book) for(var row:sheet) for(var cell:row)
          if(cell.getCellType()==org.apache.poi.ss.usermodel.CellType.NUMERIC && Math.abs(cell.getNumericCellValue()-.008161)<.000000001)priceFound=true;
        assertThat(priceFound).as("真实Excel保留按米原料的制造件单价").isTrue();
      }
      var exportDir = java.nio.file.Path.of(System.getProperty("nonweight.exports",System.getProperty("java.io.tmpdir")));
      java.nio.file.Files.createDirectories(exportDir);
      java.nio.file.Files.write(exportDir.resolve(identity.getKey()+".xlsx"),response.body());
    }
  }

  private void saveAggregateCost(String oa, long itemId, String month, String material,
      String customerNo, String financeNo, String expectedFinance, String expectedCustomer) {
    var customer = preparedRows.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers
        .lambdaQuery(com.sanhua.marketingcost.entity.PricePrepareItem.class)
        .eq(com.sanhua.marketingcost.entity.PricePrepareItem::getPrepareNo, customerNo));
    var finance = preparedRows.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers
        .lambdaQuery(com.sanhua.marketingcost.entity.PricePrepareItem.class)
        .eq(com.sanhua.marketingcost.entity.PricePrepareItem::getPrepareNo, financeNo));
    var codec = new MonthlyPriceDocumentCodec(new com.fasterxml.jackson.databind.ObjectMapper());
    var inputs = new MonthlyPreparationEvidence(codec).read(customer);
    var version = costVersions.createRunning(oa, itemId, oa, month, month, financeNo, "COMMERCIAL");
    version.setOaPricePrepareNo(customerNo); version.setFinancePricePrepareNo(financeNo); versionRows.updateById(version);
    var line = new com.sanhua.marketingcost.service.costing.MonthlyProductCost.MaterialLine(
        inputs.rootPath(), material, customer.getQuantity(), inputs.prices().stream()
            .map(price -> price.selection().monthlyPriceId()).distinct().toList(),
        finance.getAmount(), customer.getAmount(), null);
    var ordinary = new com.sanhua.marketingcost.service.costing.MonthlyProductCost.Ordinary(
        List.of(line), BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO,
        BigDecimal.ZERO, BigDecimal.ONE, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
    var result = monthlyCosts.calculateAndSave("COMMERCIAL", version.getId(), inputs.plan(), ordinary,
        null, new BigDecimal("80000"), Map.of(inputs.rootPath(),
            new com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.PreparationBinding(finance.getId(), customer.getId())));
    assertThat(result.version().getStatus()).isEqualTo("RUNNING");
    assertThat(result.version().getTotalCost()).isEqualByComparingTo(expectedFinance);
    assertThat(result.version().getFinalQuoteAmount()).isEqualByComparingTo(expectedCustomer);
    assertThat(result.parts()).as("聚合母件计入一次，基础料件只保存月价依据").hasSize(1);
    assertThat(result.parts().getFirst().getPartCode()).isEqualTo(material);
    assertThat(result.snapshot().calculation().adoptedPrices()).hasSize(2);
    var full=quotationCosting.calculate(new com.sanhua.marketingcost.dto.financequote.QuoteCuAdjustmentCalcRequest(
        oaForms.selectById(oaItems.selectById(itemId).getOaFormId()),oaItems.selectById(itemId),month,customerNo,oa,null,true));
    compareRepriceCalculation(full,oaItems.selectById(itemId).getOaFormId(),itemId,month,customerNo);
  }
  /** These owned fixtures have no alternatives; freeze the explicit U9 normal-line fact. */
  private void insertStandardFixture(com.sanhua.marketingcost.entity.BomRawHierarchy row) {
    row.setChildType("NORMAL");
    rawHierarchy.insert(row);
  }
  @org.springframework.beans.factory.annotation.Autowired
  com.sanhua.marketingcost.config.MonthlyRepriceProperties matchingFixturePeriods;

  @org.junit.jupiter.api.BeforeEach
  void configureOwnedFixturePeriod() {
    String month = com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
    matchingFixturePeriods.setGoLiveMonths(java.util.Map.of("COMMERCIAL", month, "HOUSEHOLD", month));
  }
  private static byte[] inquiryWithMaterialCode(byte[] original, String specification, String code) throws Exception {
    try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(original));
         var bytes = new java.io.ByteArrayOutputStream()) {
      var format = new org.apache.poi.ss.usermodel.DataFormatter();
      for (var sheet : book) {
        int codeColumn = -1, specificationColumn = -1;
        for (var row : sheet) {
          for (var cell : row) {
            if ("料号".equals(format.formatCellValue(cell).trim())) codeColumn = cell.getColumnIndex();
            if ("规格型号".equals(format.formatCellValue(cell).trim())) specificationColumn = cell.getColumnIndex();
          }
          if (codeColumn >= 0 && specificationColumn >= 0
              && specification.equals(format.formatCellValue(row.getCell(specificationColumn)).trim()))
            row.getCell(codeColumn, org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK).setCellValue(code);
        }
      }
      book.write(bytes); return bytes.toByteArray();
    }
  }
}
