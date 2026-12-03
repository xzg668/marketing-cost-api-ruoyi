package com.sanhua.marketingcost.db;
import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.*;
import com.sanhua.marketingcost.service.pricing.MaterialPriceSourceTestData;
import com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl.QuotationBlocked;
import com.sanhua.marketingcost.controller.QuoteEffectiveBomController;
import com.sanhua.marketingcost.controller.QuoteEffectiveBomErrorMapper;
import com.sanhua.marketingcost.config.GlobalExceptionHandler;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.test.context.TestPropertySource;

/** Fresh upstream fixtures; every successful cost is calculated by the production ordinary engine. */
@Tag("integration")
@TestPropertySource(properties={"srm.fixed-price.enabled=false","oa.person-directory.enabled=false","oa.person-directory.run-at-startup=false","monthly.reprice.enabled=false","cms.sync.publish.enabled=false","quote.drawing-verification.enabled=false","quote.month-close.mode=ENABLED"})
class MonthlyRepriceMainChainIntegrationTest extends MonthlyRepriceCostingFixture {
 @Autowired QuoteEffectiveBomApplicationService effectiveBom;
 @Autowired com.sanhua.marketingcost.service.costing.QuoteMonthCloseService monthClose;
 @Autowired com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper comparison;

 @Test void confirmedRepricingSwitchesBomPricesAndCostMonthTogether() throws Exception {
   unit="COMMERCIAL";priceOrg="210";materialOrg="COMMERCIAL";
   String target=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
   String old=YearMonth.parse(target).minusMonths(1).toString();
   var date=YearMonth.parse(old).atDay(15).atTime(12,0);
   repriceProperties.setGoLiveMonths(Map.of(unit,old));
   var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("period-acceptance",null,
       List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_ADMIN")));
   auth.setDetails(Map.of("businessUnitType",unit,"userId",1L));
   org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
   try {
     String product="PERIOD-"+UUID.randomUUID().toString().substring(0,8), material=product+"-PART";
     jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price,customer) VALUES(?,?,80000,?)",product,unit,"CUSTOMER-"+product);
     long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,product);
     jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,business_unit_type) VALUES(?,?,?,?)",form,product,product,unit);
     long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
     jdbc.update("INSERT IGNORE INTO lp_product_property_rule(business_unit_type,property_year,product_attr,uplift_rate) VALUES(?,?,'标准品',0)",unit,date.getYear());
     ordinarySources(product,material,form,date);comparisonFixedPrice(material,"2",date);
     // A finished non-bare product uses its own U9 packaging relation in both months.
     jdbc.update("UPDATE lp_material_master_raw SET main_category_code='12',bare_code=? WHERE material_code=?",product+"-BARE",product);
     jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,organization_code,import_batch_id,active_flag,main_category_code,shape_attr,unit) VALUES(?,?,?, ?,1,'11','制造件','件')",product+"-BARE",product+"-BARE",materialOrg,product);
     jdbc.update("UPDATE lp_quality_loss_rate SET bare_product_code=? WHERE bare_product_code=?",product+"-BARE",product);
     buildOriginalFixture(form,item,product,old,date,material,Map.of());
     assertThat(pricingPeriods.currentMonth(unit)).isEqualTo(old);
     var before=pipeline.execute(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(product,item,null,"period-acceptance",true));
     assertThat(before.getPipelineStatus()).as(before.getMessage()).isEqualTo("SUCCESS");
     var beforeRow=jdbc.queryForMap("SELECT pricing_month,total_cost FROM lp_quote_cost_run_version WHERE id=?",before.getCostVersionId());
     assertThat(beforeRow.get("pricing_month")).isEqualTo(old);
     assertThat(jdbc.queryForObject("SELECT unit_price FROM lp_material_monthly_price WHERE material_code=? AND pricing_month=?",BigDecimal.class,material,old)).isEqualByComparingTo("2");
     jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=4,qty_per_top=4 WHERE top_product_code=? AND material_code=?",product,material);
     jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=3 WHERE material_code=?",material);
     var unchanged=pipeline.execute(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(product,item,null,"period-acceptance",true));
     assertThat(unchanged.getPipelineStatus()).as(unchanged.getMessage()).isEqualTo("SUCCESS");
     assertThat(jdbc.queryForMap("SELECT pricing_month,total_cost FROM lp_quote_cost_run_version WHERE id=?",unchanged.getCostVersionId())).isEqualTo(beforeRow);
     assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=? AND pricing_month=?",Integer.class,material,target)).isZero();
     assertThat(jdbc.queryForObject("SELECT qty FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,unchanged.getCostVersionId(),material)).isEqualByComparingTo("2.5");
     jdbc.update("UPDATE lp_quality_loss_rate SET loss_rate=0.02 WHERE bare_product_code=?",product+"-BARE");
     var corrected=pipeline.execute(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(product,item,null,"period-acceptance",true));
     assertThat(corrected.getPipelineStatus()).as(corrected.getMessage()).isEqualTo("SUCCESS");
     assertThat(jdbc.queryForObject("SELECT pricing_month FROM lp_quote_cost_run_version WHERE id=?",String.class,corrected.getCostVersionId())).isEqualTo(old);
     assertThat(jdbc.queryForObject("SELECT total_cost FROM lp_quote_cost_run_version WHERE id=?",BigDecimal.class,corrected.getCostVersionId())).isNotEqualByComparingTo((BigDecimal)beforeRow.get("total_cost"));
     assertThat(jdbc.queryForObject("SELECT qty FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,corrected.getCostVersionId(),material)).isEqualByComparingTo("2.5");
     MaterialPriceSourceTestData.schema(jdbc);
     new ResourceDatabasePopulator(new ClassPathResource("db/V380__quotation_material_shape_selection.sql"))
         .execute(jdbc.getDataSource());
     var closed = monthClose.confirm(old, "period-acceptance");
     long lockedVersion = jdbc.queryForObject(
         "SELECT cost_version_id FROM lp_quote_month_close_item WHERE close_id=? AND oa_form_item_id=?",
         Long.class, closed.id(), item);
     assertThat(lockedVersion).isEqualTo(corrected.getCostVersionId());
     var batch=contracts.enqueue(unit,YearMonth.parse(target));
     var tasks=repriceMapper.tasks(batch.getRepriceNo());assertThat(tasks).hasSize(1);
     var task=claimTask(batch.getRepriceNo(),tasks.getFirst().getId());
     assertThatThrownBy(() -> effectiveBom.getEffectiveBom(product,item)).isInstanceOf(QuotationBlocked.class);
     var http=MockMvcBuilders.standaloneSetup(new QuoteEffectiveBomController(effectiveBom,new QuoteEffectiveBomErrorMapper()))
         .setControllerAdvice(new GlobalExceptionHandler()).build();
     http.perform(get("/api/v1/quote-requests/{no}/items/{item}/effective-bom",product,item))
         .andExpect(status().isOk()).andExpect(jsonPath("$.code").value(0))
         .andExpect(jsonPath("$.data.costPeriodMonth").value(old))
         .andExpect(jsonPath("$.data.nodes[0].materialCode").value(product));
     assertThatThrownBy(() -> effectiveBom.prepareCostingCandidate(product,item)).isInstanceOf(QuotationBlocked.class);
     var saved=repricing.execute(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService.Lease.from(task));
     assertThat(saved.version().getPricingMonth()).isEqualTo(target);
     var pricingBom=saved.snapshot().pricingBom();
     assertThat(pricingBom).isNotNull();
     assertThat(pricingBom.costPeriodMonth()).isEqualTo(target);
     assertThat(pricingBom.oaNo()).isEqualTo(product);
     assertThat(pricingBom.oaFormItemId()).isEqualTo(item);
     assertThat(pricingBom.buildBatchId()).isNotBlank();
     var builtNode=effectiveNodes.selectOne(com.baomidou.mybatisplus.core.toolkit.Wrappers
         .lambdaQuery(QuoteEffectiveBomNode.class)
         .eq(QuoteEffectiveBomNode::getBuildBatchId,pricingBom.buildBatchId())
         .eq(QuoteEffectiveBomNode::getMaterialCode,material));
     assertThat(builtNode.getCostPeriodMonth()).isEqualTo(target);
     assertThat(builtNode.getOriginMonthlySnapshotId()).isEqualTo(pricingBom.monthlySnapshotId());
     assertThat(builtNode.getEffectiveVariantHash()).isEqualTo(pricingBom.effectiveVariantHash());
     assertThat(pricingBom.nodes()).filteredOn(node -> material.equals(node.materialCode())).singleElement()
         .satisfies(node -> assertThat(node.qtyPerTop()).isEqualByComparingTo("4"));
     assertThat(jdbc.queryForObject("SELECT qty FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,saved.version().getId(),material)).isEqualByComparingTo("4");
     assertThat(saved.version().getTotalCost()).isNotEqualByComparingTo((BigDecimal)beforeRow.get("total_cost"));
     assertThat(jdbc.queryForObject("SELECT unit_price FROM lp_material_monthly_price WHERE material_code=? AND pricing_month=?",BigDecimal.class,material,target)).isEqualByComparingTo("3");
     batch=repriceMapper.readBatch(batch.getRepriceNo());
     var report=checks.verify(batch);assertThat(report.passed()).as(report.problems().toString()).isTrue();
     batch=contracts.recordCheck(report);
     assertThat(batch.getStatus()).isEqualTo("WAIT_CONFIRM");
     assertThat(pricingPeriods.currentMonth(unit)).isEqualTo(old);
     assertThat(contracts.blocksQuotation(unit)).isTrue();
     String no=batch.getRepriceNo(); long revision=batch.getResultRevision();
     long costId=saved.version().getId();
     BigDecimal amount=jdbc.queryForObject("SELECT final_quote_amount FROM lp_quote_cost_run_version WHERE id=?",BigDecimal.class,costId);
     jdbc.update("UPDATE lp_quote_cost_run_version SET final_quote_amount=final_quote_amount+1 WHERE id=?",costId);
     assertThatThrownBy(()->workflow.checkAndConfirm(no,revision)).hasMessageContaining("确认检查失败");
     var failed=repriceMapper.readBatch(no);
     assertThat(failed.getCheckStatus()).isEqualTo("FAILED");
     assertThat(failed.getCheckedRevision()).isEqualTo(revision);
     assertThat(failed.getCheckResultJson()).contains("problems","Stored total2");
     assertThat(failed.getConfirmedAt()).isNull();
     assertThat(contracts.blocksQuotation(unit)).isTrue();
     jdbc.update("UPDATE lp_quote_cost_run_version SET final_quote_amount=? WHERE id=?",amount,costId);
     var confirmed=workflow.checkAndConfirm(no,revision).batch();
     assertThat(confirmed.getStatus()).isEqualTo("CONFIRMED");
     assertThat(confirmed.getCheckedRevision()).isEqualTo(revision);
     assertThat(confirmed.getPublishedRevision()).isEqualTo(revision);
     assertThat(confirmed.getCheckResultJson()).contains("checkedVersionsSha256","checkedSuccess");
     assertThat(workflow.confirm(no,revision).batch().getConfirmedAt()).isEqualTo(confirmed.getConfirmedAt());
     assertThat(pricingPeriods.currentMonth(unit)).isEqualTo(target);
     assertThat(contracts.blocksQuotation(unit)).isFalse();
     var compared = comparison.pageSelections(new com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope(
         unit, old, target, product, item, product, false, 0, 20));
     assertThat(compared).extracting(com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonScope.Selected::versionId)
         .containsExactly(lockedVersion, saved.version().getId());
     var after=pipeline.execute(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(product,item,null,"period-acceptance",true));
     assertThat(after.getPipelineStatus()).as(after.getMessage()).isEqualTo("SUCCESS");
     assertThat(jdbc.queryForObject("SELECT pricing_month FROM lp_quote_cost_run_version WHERE id=?",String.class,after.getCostVersionId())).isEqualTo(target);
     assertThat(jdbc.queryForObject("SELECT total_cost FROM lp_quote_cost_run_version WHERE id=?",BigDecimal.class,after.getCostVersionId())).isEqualByComparingTo(saved.version().getTotalCost());
     assertThat(jdbc.queryForMap("SELECT pricing_month,total_cost FROM lp_quote_cost_run_version WHERE id=?",before.getCostVersionId())).isEqualTo(beforeRow);
     assertThat(jdbc.queryForObject("SELECT unit_price FROM lp_material_monthly_price WHERE material_code=? AND pricing_month=?",BigDecimal.class,material,old)).isEqualByComparingTo("2");
   } finally {org.springframework.security.core.context.SecurityContextHolder.clearContext();}
 }
 @Test void twoUnitsCrossYearSavedSourcesAndRealMissingRatioRepair() throws Exception {
   String current=com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingMonth();
   String baseline="2025-12";var oldDate=YearMonth.parse(baseline).atDay(25).atTime(12,0);
   repriceProperties.setGoLiveMonths(Map.of("COMMERCIAL",baseline,"HOUSEHOLD",baseline));
   var targetDate=YearMonth.parse(current).atDay(25).atTime(12,0);
   var samples=new ArrayList<Map<String,Object>>();
   for(String scope:List.of("COMMERCIAL","HOUSEHOLD"))for(int year:List.of(2025,2026))
     jdbc.update("INSERT IGNORE INTO lp_product_property_rule(business_unit_type,property_year,product_attr,uplift_rate) VALUES(?,?,'标准品',0)",scope,year);
   for(String scope:List.of("COMMERCIAL","HOUSEHOLD")) {
     unit=scope;priceOrg=scope.equals("COMMERCIAL")?"210":"220";materialOrg=scope.equals("COMMERCIAL")?"COMMERCIAL":"PLATE";
     String actor="mrp11_source_"+UUID.randomUUID().toString().substring(0,8);
     jdbc.update("INSERT INTO sys_user(user_name,nick_name,password,business_unit_type,status,del_flag,create_by,create_time,update_by,update_time) VALUES(?,?,?,?,'0','0','MRP11',NOW(),'MRP11',NOW())",actor,"MRP11 source",new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode(UUID.randomUUID().toString()),scope);
     long actorId=jdbc.queryForObject("SELECT user_id FROM sys_user WHERE user_name=?",Long.class,actor);
     jdbc.update("INSERT INTO sys_user_role(user_id,role_id) VALUES(?,11)",actorId);
     var auth=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(actor,null,List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_BU_STAFF")));
     auth.setDetails(Map.of("businessUnitType",scope,"userId",actorId));org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(auth);
     String family="MRP11-"+scope.charAt(0)+"-"+UUID.randomUUID().toString().substring(0,6);
     String b="000"+family+"-B",c="000"+family+"-C",d="000"+family+"-D",e="000"+family+"-E";
     for(String code:List.of(b,c,e))comparisonFixedPrice(code,code.equals(b)?"11.3":"5",oldDate);
     comparisonFixedPrice(d,"2",targetDate);
     jdbc.update("INSERT INTO lp_price_fixed_item(org_code,material_code,material_name,unit,fixed_price,tax_included,supplier_code,effective_from,effective_to,business_unit_type,source_kind,source_type,source_system,created_at,updated_at) VALUES(?,?,?,'件',3,0,'MRP11-S2',?,'2099-01-01',?,'PUBLIC','PURCHASE_FIXED','SRM',NOW(),NOW())",priceOrg,d,d,targetDate.toLocalDate().withDayOfMonth(1),unit);
     var objects=new ArrayList<Map<String,Object>>();
     for(int index=0;index<3;index++) {
       boolean ordinary=index==2;String key=family+"-P"+index;
       String name=(scope.equals("HOUSEHOLD")?"板换隔离父件":"隔离父件")+index;
       jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,?,80000)",key,unit);
       long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
       jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,spec,sunl_model,business_unit_type) VALUES(?,?,?,NULL,NULL,?)",form,key,name,unit);
       long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
       var date=ordinary?targetDate:oldDate;String month=ordinary?current:baseline;
       ordinarySources(key,b,form,date);
       jdbc.update("UPDATE lp_bom_raw_hierarchy SET material_name=? WHERE top_product_code=? AND level=0",name,key);
       jdbc.update("UPDATE lp_material_master_raw SET material_name=? WHERE material_code=? AND organization_code=?",name,key,materialOrg);
       comparisonAdditionalPart(key,b,ordinary?d:c,"2",date);comparisonAdditionalPart(key,b,e,"1",date);
       buildOriginalFixture(form,item,key,month,date,b,Map.of());
       Long version=null;
       if(!ordinary) {
         try(var calendar=org.mockito.Mockito.mockStatic(com.sanhua.marketingcost.util.CostPricingPeriodUtils.class,org.mockito.Mockito.withSettings().mockMaker(org.mockito.MockMakers.INLINE).defaultAnswer(org.mockito.Mockito.CALLS_REAL_METHODS))) {
         calendar.when(com.sanhua.marketingcost.util.CostPricingPeriodUtils::currentPricingDate).thenReturn(date.toLocalDate());
         var cost=pipeline.execute(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(key,item,month,actor,true));
         assertThat(cost.getPipelineStatus()).as(cost.getMessage()).isEqualTo("SUCCESS");
         version=cost.getCostVersionId();assertThat(version).isNotNull();
         assertThat(jdbc.queryForObject("SELECT part_item_count FROM lp_quote_cost_run_version WHERE id=?",Integer.class,version)).isEqualTo(3);
         assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_cost_run_version WHERE id=?",String.class,version)).isEqualTo("SUCCESS");
         }
         ordinaryExpenseSources(key,form,targetDate);
         jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=3.75,qty_per_top=3.75 WHERE top_product_code=? AND material_code=?",key,b);
         jdbc.update("UPDATE lp_bom_raw_hierarchy SET effective_to=? WHERE top_product_code=? AND material_code=?",targetDate.toLocalDate().withDayOfMonth(1).minusDays(1),key,c);
         comparisonAdditionalPart(key,b,d,"2",targetDate);
         jdbc.update("UPDATE lp_bom_raw_hierarchy SET effective_from=? WHERE top_product_code=? AND material_code=?",targetDate.toLocalDate().withDayOfMonth(1),key,d);
       }
       var object=new LinkedHashMap<String,Object>();object.put("oaNo",key);object.put("itemId",item);object.put("formId",form);object.put("sourceVersionId",version);object.put("ordinary",ordinary);objects.add(object);
     }
     samples.add(Map.of("unit",unit,"priceOrg",priceOrg,"baseline",baseline,"month",current,"partB",b,"partC",c,"partD",d,"partE",e,"objects",objects,"stableHeader",true));
   }
   org.springframework.security.core.context.SecurityContextHolder.clearContext();
   MonthlyRepriceMainChainBrowserSession.await(jdbc,samples);
 }
}
