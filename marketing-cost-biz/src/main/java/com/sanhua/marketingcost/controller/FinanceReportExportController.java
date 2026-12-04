package com.sanhua.marketingcost.controller;

import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportExport;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.Category;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/monthly-reprice/1130/comparison/finance")
public class FinanceReportExportController {
  private final FinanceReportExport exports;
  public FinanceReportExportController(FinanceReportExport exports) {this.exports=exports;}

  @GetMapping("/export")
  @PreAuthorize(MonthlyRepriceQueryController.QUERY_PERMISSION)
  public void export(@RequestParam String baselineMonth,@RequestParam String comparisonMonth,
      @RequestParam(defaultValue="FINISHED") Category category,@RequestParam(defaultValue="false") boolean all,
      @RequestParam(required=false) String metrics,@RequestParam(required=false) String oaNo,
      @RequestParam(required=false) Long itemId,@RequestParam(required=false) String productCode,
      HttpServletResponse response) throws IOException {
    var selection=new MonthlyCostComparisonService.Request(baselineMonth,comparisonMonth,
        MonthlyCostComparisonController.metrics(metrics),oaNo,itemId,productCode,1,100);
    try(var file=exports.export(selection,category,all)) {
      MonthlyCostComparisonController.send(file,response);
    }
  }
}
