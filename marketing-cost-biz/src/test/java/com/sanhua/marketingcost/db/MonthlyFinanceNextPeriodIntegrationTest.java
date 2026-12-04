package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.MonthlyRepriceBatch;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.service.costing.QuoteMonthCloseService;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService;
import com.sanhua.marketingcost.service.reprice.MonthlyRepriceCostingService;
import com.sanhua.marketingcost.service.reprice.report.*;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.Category;
import java.nio.file.*;
import java.time.YearMonth;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.TestPropertySource;

@Tag("integration")
@TestPropertySource(properties={"quote.month-close.mode=ENABLED","srm.fixed-price.enabled=false",
    "oa.person-directory.enabled=false","oa.person-directory.run-at-startup=false",
    "cms.sync.publish.enabled=false","quote.drawing-verification.enabled=false"})
class MonthlyFinanceNextPeriodIntegrationTest extends MonthlyRepriceCostingFixture {
  @Autowired QuoteMonthCloseService closes;
  @Autowired FinanceMonthRevisions revisions;
  @Autowired FinanceMonthStore store;
  @Autowired FinanceReportReader reader;
  @Autowired FinanceReportExport exports;
  private final String product="YEAR-"+UUID.randomUUID().toString().substring(0,8);
  private final String material=product+"-P";
  private long firstForm;

  @Test void closesDecemberAndRepricesJanuaryRepairsMissingRatesAndKeepsNovemberHistory() throws Exception {
    unit="COMMERCIAL";priceOrg="210";materialOrg="COMMERCIAL";
    var nov=YearMonth.of(2026,11);var dec=nov.plusMonths(1);var jan=dec.plusMonths(1);
    repriceProperties.setGoLiveMonths(Map.of(unit,nov.toString()));
    var actor=new UsernamePasswordAuthenticationToken("test-finance",null,List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    actor.setDetails(Map.of("businessUnitType",unit,"userId",1L));
    SecurityContextHolder.getContext().setAuthentication(actor);
    try {
      jdbc.update("INSERT IGNORE INTO lp_product_property_rule(business_unit_type,property_year,product_attr,uplift_rate) VALUES(?,2026,'标准品',0)",unit);
      original(nov);
      closes.confirm(nov.toString(),"finance");
      var december=contracts.enqueue(unit,dec);
      runPending(december);
      confirm(december);
      original(dec);
      closes.confirm(dec.toString(),"finance");
      prepare();
      var historic=page(nov,dec);
      assertThat(historic.firstOa()).endsWith("2026-11");
      assertThat(historic.comparison()).isNotNull();
      var january=contracts.enqueue(unit,jan);
      for(var task:repriceMapper.tasks(january.getRepriceNo())) {
        var claimed=claimTask(january.getRepriceNo(),task.getId());
        var missing=catchThrowable(()->repricing.execute(MonthlyRepriceCostingService.Lease.from(claimed)));
        assertThat(missing).isInstanceOf(Exception.class);
        dispatch.fail(claimed,claimed.getWorkerId(),(Exception)missing);
      }
      assertThat(repriceMapper.readBatch(january.getRepriceNo()).getFailedCount()).as("January lacks its annual fee sources").isPositive();
      jdbc.update("INSERT IGNORE INTO lp_product_property_rule(business_unit_type,property_year,product_attr,uplift_rate) VALUES(?,2027,'标准品',0)",unit);
      ordinaryExpenseSources(product,firstForm,jan.atDay(15).atTime(12,0));
      jdbc.update("UPDATE oa_form SET accounting_period_month=? WHERE id=?",nov.toString(),firstForm);
      retryFailed(january.getRepriceNo());
      runPending(january);
      confirm(january);
      prepare();
      var updated=page(dec,jan);
      assertThat(updated.firstOa()).isEqualTo(product+"-2026-12");
      assertThat(updated.firstQuotedAt()).isEqualTo(dec.atDay(15).atTime(12,0));
      assertThat(updated.comparison().amounts().get("MANUFACTURE_COST")).isPositive();
      var attempts=jdbc.queryForObject("SELECT SUM(attempt_count) FROM lp_monthly_reprice_compute_group WHERE batch_id=?",Long.class,january.getId());
      // The missing annual inputs failed during preparation, before a cost group was executed.
      assertThat(attempts).isEqualTo(1L);
      assertThat(repriceMapper.tasks(january.getRepriceNo())).allSatisfy(t->{
        assertThat(t.getExecutionNo()).isGreaterThan(1);
        assertThat(t.getStatus()).isEqualTo("SUCCESS");
      });
      var request=new MonthlyCostComparisonService.Request(dec.toString(),jan.toString(),null,null,null,null,1,20);
      try(var file=exports.export(request,Category.FINISHED,true);var in=Files.newInputStream(file.path());var book=new XSSFWorkbook(in)) {
        assertThat(book.getNumberOfSheets()).isEqualTo(3);
        var row=book.getSheetAt(0).getRow(2);
        assertThat(row.getCell(0).getStringCellValue()).isEqualTo(product);
        assertThat(row.getCell(6).getStringCellValue()).isEqualTo(updated.firstOa());
        assertThat(row.getCell(25).getNumericCellValue()).isEqualTo(updated.comparison().amounts().get("MANUFACTURE_COST").doubleValue());
      }
      prepare();
      assertThat(page(nov,dec)).isEqualTo(historic);
      assertThat(page(dec,jan)).isEqualTo(updated);
    } finally {SecurityContextHolder.clearContext();}
  }

  private void original(YearMonth month) {
    var time=month.atDay(15).atTime(12,0);
    var oa=product+"-"+month;
    if(firstForm==0) {
      jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,customer,copper_price) VALUES(?,?,'本地财务验收',80000)",oa,unit);
    } else {
      jdbc.update("""
          INSERT INTO oa_form(oa_no,business_unit_type,customer,copper_price,process_code,source_business_division,
              applicant_dept,expense_product_category,accounting_period_month)
          SELECT ?,business_unit_type,customer,copper_price,process_code,source_business_division,applicant_dept,
              expense_product_category,? FROM oa_form WHERE id=?
          """,oa,month.toString(),firstForm);
    }
    long form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,oa);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,business_unit_type,material_no,product_name) VALUES(?,?,?,?)",form,unit,product,product);
    long item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    if(firstForm==0) {
      firstForm=form;
      ordinarySources(product,material,form,time);
      comparisonFixedPrice(material,"2",time);
    }
    buildOriginalFixture(form,item,product,month.toString(),time,material,Map.of());
    var saved=pipeline.execute(new ProductCostingRequest(oa,item,null,"test-finance",true));
    assertThat(saved.getPipelineStatus()).as(saved.getMessage()).isEqualTo("SUCCESS");
    jdbc.update("UPDATE lp_quote_cost_run_version SET trial_finished_at=? WHERE id=?",time,saved.getCostVersionId());
  }
  private void runPending(MonthlyRepriceBatch batch) {
    var leases=repriceMapper.tasks(batch.getRepriceNo()).stream().filter(t->"PENDING".equals(t.getStatus()))
        .map(t->MonthlyRepriceCostingService.Lease.from(claimTask(batch.getRepriceNo(),t.getId()))).toList();
    assertThat(leases).isNotEmpty();
    repricing.executeBatch(leases);
  }
  private void confirm(MonthlyRepriceBatch b) {
    var report=checks.verify(repriceMapper.readBatch(b.getRepriceNo()));
    assertThat(report.passed()).as(report.problems().toString()).isTrue();
    var checked=contracts.recordCheck(report);
    workflow.confirm(checked.getRepriceNo(),checked.getResultRevision());
  }
  private void prepare() {revisions.months().forEach(store::refresh);}
  private FinanceReportRows.Row page(YearMonth a,YearMonth b) {
    var page=reader.page(new Scope(unit,a.toString(),b.toString(),null,null,product,true,0,20),Category.FINISHED);
    assertThat(page.ready()).isTrue();assertThat(page.rows()).hasSize(1);return page.rows().getFirst();
  }
}
