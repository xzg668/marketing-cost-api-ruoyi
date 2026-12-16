package com.sanhua.marketingcost.controller;

import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceQuery.*;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceQueryService;
import com.sanhua.marketingcost.service.pricing.monthly.VoidedSourceMonthlyPrices;
import java.security.Principal;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/monthly-material-prices")
public class MonthlyMaterialPriceController {
  private static final Logger LOG = LoggerFactory.getLogger(MonthlyMaterialPriceController.class);
  private final MonthlyPriceQueryService service;
  private final VoidedSourceMonthlyPrices voidedPrices;

  public MonthlyMaterialPriceController(MonthlyPriceQueryService service,
      VoidedSourceMonthlyPrices voidedPrices) {
    this.service = service;
    this.voidedPrices = voidedPrices;
  }

  @GetMapping
  @PreAuthorize("@ss.hasPermi('price:monthly-material:list')")
  public CommonResult<Page<Entry>> list(
      @RequestParam String month,
      @RequestParam(required = false) String materialCode,
      @RequestParam(required = false) String organization,
      @RequestParam(required = false) String pricingType,
      @RequestParam(required = false) String specification,
      @RequestParam(required = false) String model,
      @RequestParam(required = false) String unit,
      @RequestParam(required = false) String currency,
      @RequestParam(required = false) String taxBasis,
      @RequestParam(required = false) String supplier,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size) {
    return CommonResult.success(
        service.list(
            unit(),
            new Filter(
                month,
                materialCode,
                organization,
                pricingType,
                specification,
                unit,
                currency,
                taxBasis,
                supplier,
                page,
                size, model)));
  }

  @GetMapping("/{id}")
  @PreAuthorize("@ss.hasPermi('price:monthly-material:query')")
  public CommonResult<Detail> detail(@PathVariable long id) {
    return CommonResult.success(service.detail(unit(), id));
  }

  @PostMapping("/{id}/void")
  @PreAuthorize("@ss.hasPermi('price:monthly-material:list') and @ss.hasPermi('price:monthly-material:void')")
  public CommonResult<Integer> voidPrice(@PathVariable long id, Principal principal) {
    String businessUnit = unit();
    int count = voidedPrices.voidAdoptedPrice(businessUnit, id);
    if (count > 0) {
      LOG.info("Adopted monthly price disabled: actor={}, businessUnit={}, priceId={}, affected={}",
          principal.getName(), businessUnit, id, count);
    }
    return CommonResult.success(count);
  }

  @GetMapping("/{id}/references")
  @PreAuthorize(
      "@ss.hasPermi('price:monthly-material:references') and @ss.hasPermi('ingest:quote:list')")
  public CommonResult<Page<Reference>> references(
      @PathVariable long id,
      @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size) {
    return CommonResult.success(service.references(unit(), id, page, size));
  }

  private static String unit() {
    return BusinessUnitContext.getCurrentBusinessUnitType();
  }
}
