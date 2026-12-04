package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportReader;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.Category;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/monthly-reprice/1130/comparison/finance")
public class FinanceReportController {
  private final MonthlyCostComparisonService scopes;
  private final FinanceReportReader reader;
  public FinanceReportController(MonthlyCostComparisonService scopes,FinanceReportReader reader) {
    this.scopes=scopes;this.reader=reader;
  }

  @GetMapping
  @PreAuthorize(MonthlyRepriceQueryController.QUERY_PERMISSION)
  public CommonResult<FinanceReportReader.Page> page(@RequestParam String baselineMonth,@RequestParam String comparisonMonth,
      @RequestParam(defaultValue="FINISHED") Category category,@RequestParam(required=false) String oaNo,
      @RequestParam(required=false) Long itemId,@RequestParam(required=false) String productCode,
      @RequestParam(defaultValue="1") int page,@RequestParam(defaultValue="20") int pageSize) {
    try {
      var scope=scopes.financeScope(new MonthlyCostComparisonService.Request(baselineMonth,comparisonMonth,null,oaNo,itemId,productCode,page,pageSize));
      return CommonResult.success(reader.page(scope,category));
    } catch(IllegalArgumentException invalid) {return CommonResult.error(400,invalid.getMessage());}
  }
}
