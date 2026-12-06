package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.costing.FinanceDirectWageService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/quote-items/{itemId}/finance-direct-wage")
@PreAuthorize("@ss.hasPermi('ingest:quote:list') and @ss.hasAnyRole('admin','finance_reviewer','bu_staff')")
public class FinanceDirectWageController {
  private final FinanceDirectWageService service;
  public FinanceDirectWageController(FinanceDirectWageService service) { this.service = service; }

  @GetMapping
  public CommonResult<FinanceDirectWageService.State> read(@PathVariable long itemId,
      @RequestParam String productCode, @RequestParam int year) {
    return CommonResult.success(service.read(itemId, productCode, year));
  }

  @PostMapping
  public CommonResult<FinanceDirectWageService.State> save(@PathVariable long itemId,
      @RequestParam String productCode, @RequestParam int year, @RequestBody FinanceDirectWageService.Input input,
      Authentication auth) {
    return CommonResult.success(service.save(itemId, productCode, year, input, auth.getName()));
  }
}
