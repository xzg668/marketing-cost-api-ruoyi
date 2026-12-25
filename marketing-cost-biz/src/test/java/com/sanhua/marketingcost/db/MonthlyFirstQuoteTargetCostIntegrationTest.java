package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.MonthlyRepriceBatch;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.service.costing.QuoteMonthCloseService;
import com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService;
import com.sanhua.marketingcost.service.reprice.report.FinancialReportSources;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;

/** Three actual ordinary quotes, closes, worker calculations and publications for one product. */
@Tag("integration")
@TestPropertySource(properties={"quote.month-close.mode=ENABLED","srm.fixed-price.enabled=false",
    "oa.person-directory.enabled=false","oa.person-directory.run-at-startup=false",
    "cms.sync.publish.enabled=false","quote.drawing-verification.enabled=false"})
class MonthlyFirstQuoteTargetCostIntegrationTest extends MonthlyRepriceCostingFixture {
  @Autowired QuoteMonthCloseService closes;
  @Autowired FinancialReportSources report;
  @Autowired MonthlyCostComparisonMapper existingComparison;

  @Test void twoIdenticalFirstsReuseOneTargetCalculationAndAThirdRateKeepsItsOwnCost() {
    unit="COMMERCIAL"; priceOrg="210"; materialOrg="COMMERCIAL";
    var september=YearMonth.of(2026,9);
    repriceProperties.setGoLiveMonths(Map.of(unit,september.toString()));
    String product="FIRST-"+UUID.randomUUID().toString().substring(0,8);
    String material=product+"-PART";
    var operator=new UsernamePasswordAuthenticationToken("finance-test",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    operator.setDetails(Map.of("businessUnitType",unit,"userId",1L));
    SecurityContextHolder.getContext().setAuthentication(operator);
    try {
      jdbc.update("INSERT IGNORE INTO lp_product_property_rule(business_unit_type,property_year,product_attr,uplift_rate) VALUES(?,?,'标准品',0)",unit,september.getYear());
      var versions=new ArrayList<Long>();
      long template=0;
      for (int index=0;index<3;index++) {
        var month=september.plusMonths(index);
        String oa=product+"-OA-"+index;
        if(index==0) {
          jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,customer,copper_price) VALUES(?,?,'同一客户',80000)",oa,unit);
        } else {
          finish(month);
          // Keep the OA month identical for the CMS uplift rule. Each first quotation still uses its own open month.
          jdbc.update("""
              INSERT INTO oa_form(oa_no,business_unit_type,customer,copper_price,process_code,source_business_division,
                applicant_dept,expense_product_category,accounting_period_month)
              SELECT ?,business_unit_type,customer,copper_price,process_code,source_business_division,
                applicant_dept,expense_product_category,accounting_period_month FROM oa_form WHERE id=?
              """,oa,template);
        }
        long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,oa);
        jdbc.update("INSERT INTO oa_form_item(oa_form_id,business_unit_type,material_no,product_name) VALUES(?,?,?,?)",form,unit,product,product);
        long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
        var time=month.atDay(15).atTime(12,0);
        if(index==0) {
          template=form;
          ordinarySources(product,material,form,time);
          new OrdinaryCostingTestSources(jdbc, rawHierarchy).existingAuxiliaryAndSolder(product, month);
          jdbc.update("UPDATE lp_bom_raw_hierarchy SET child_type='NORMAL' WHERE top_product_code=? AND material_code=?", product, product+"-SOLDER");
          comparisonFixedPrice(material,"2",time);
          jdbc.update("UPDATE lp_three_expense_rate SET sales_expense_rate=0.07 WHERE company=?",product);
          jdbc.update("""
              INSERT INTO lp_three_expense_rate(company,business_unit,department,management_expense_rate,finance_expense_rate,
                 sales_expense_rate,period_year,business_unit_type,product_category,product_line,applicant_department,applicant_office)
              SELECT company,business_unit,department,management_expense_rate,finance_expense_rate,
                 0.25,period_year,business_unit_type,product_category,product_line,applicant_department,?
              FROM lp_three_expense_rate WHERE company=?
              """,product+"-处室",product);
        } else if(index==2) {
          jdbc.update("UPDATE oa_form SET applicant_office=? WHERE id=?",product+"-处室",form);
        }
        buildOriginalFixture(form,item,product,month.toString(),time,material,Map.of(product+"-SOLDER","kg"));
        var saved=pipeline.execute(new ProductCostingRequest(oa,item,null,"finance-test",true));
        assertThat(saved.getPipelineStatus()).as(saved.getMessage()).isEqualTo("SUCCESS");
        long version=saved.getCostVersionId();
        // Give the isolated historical quotation its business date before accepting that month's close.
        jdbc.update("UPDATE lp_quote_cost_run_version SET trial_finished_at=? WHERE id=?",time,version);
        versions.add(version);
        closes.confirm(month.toString(),"finance-test");
      }
      var december=september.plusMonths(3);
      var batch=finish(december);
      assertThat(batch.getTotalCount()).isEqualTo(3);
      var targets=new ArrayList<Long>();
      for (int index=0;index<3;index++) {
        var month=september.plusMonths(index);
        var scope=new Scope(unit,month.toString(),december.toString(),null,null,product,false,0,20);
        var rows=report.page(scope);
        assertThat(rows).hasSize(1);
        var row=rows.getFirst();
        assertThat(row.oaNo()).isEqualTo(product+"-OA-"+index);
        assertThat(row.firstQuotedAt()).isEqualTo(month.atDay(15).atTime(12,0));
        assertThat(row.baselineVersionId()).isEqualTo(versions.get(index));
        assertThat(row.comparisonState()).isEqualTo("PUBLISHED");
        assertThat(row.comparisonVersionId()).isNotNull();
        targets.add(row.comparisonVersionId());
        BigDecimal sales=jdbc.queryForObject("SELECT rate FROM lp_cost_run_cost_item WHERE cost_run_version_id=? AND cost_code='SALES_EXP'",BigDecimal.class,row.comparisonVersionId());
        assertThat(sales).isEqualByComparingTo(index==2 ? "0.25" : "0.07");
      }
      assertThat(targets).doesNotHaveDuplicates();
      assertThat(group(targets.get(0))).isEqualTo(group(targets.get(1))).isNotEqualTo(group(targets.get(2)));
      assertThat(jdbc.queryForObject("SELECT SUM(attempt_count) FROM lp_monthly_reprice_compute_group WHERE batch_id=?",Integer.class,batch.getId())).isEqualTo(2);
      for (boolean review:List.of(false,true)) {
        var prior=new Scope(unit,september.toString(),december.toString(),null,null,product,review,0,20);
        assertThat(existingComparison.pageSelections(prior)).filteredOn(r->r.pricingMonth().equals(december.toString()))
            .extracting(r->r.oaNo()).containsExactly(product+"-OA-2");
      }
    } finally { SecurityContextHolder.clearContext(); }
  }

  private MonthlyRepriceBatch finish(YearMonth month) {
    var batch=contracts.enqueue(unit,month);
    var leases=repriceMapper.tasks(batch.getRepriceNo()).stream()
        .map(task->MonthlyRepriceCostingService.Lease.from(claimTask(batch.getRepriceNo(),task.getId()))).toList();
    repricing.executeBatch(leases);
    var report=checks.verify(repriceMapper.readBatch(batch.getRepriceNo()));
    assertThat(report.passed()).as(report.problems().toString()).isTrue();
    var checked=contracts.recordCheck(report);
    workflow.confirm(checked.getRepriceNo(),checked.getResultRevision());
    return checked;
  }

  private Long group(long version) {
    return jdbc.queryForObject("SELECT compute_group_id FROM lp_monthly_reprice_result WHERE cost_run_version_id=?",Long.class,version);
  }
}
