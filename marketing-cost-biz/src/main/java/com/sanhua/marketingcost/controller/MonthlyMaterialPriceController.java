package com.sanhua.marketingcost.controller;

import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceQuery.*;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceQueryService;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuoteUsage;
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
  private final MonthlyQuoteUsage usage;
  private final QuotePricingPeriod periods;

  public MonthlyMaterialPriceController(MonthlyPriceQueryService service,
      VoidedSourceMonthlyPrices voidedPrices, MonthlyQuoteUsage usage, QuotePricingPeriod periods) {
    this.service = service;
    this.voidedPrices = voidedPrices;
    this.usage = usage;
    this.periods = periods;
  }

  public record Prices(java.util.List<Entry> rows, long total, int page, int size, String activeMonth) {}

  @GetMapping
  @PreAuthorize("@ss.hasPermi('price:monthly-material:list')")
  public CommonResult<Prices> list(
      @RequestParam(required = false) String month,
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
    String businessUnit = unit();
    String activeMonth = periods.currentMonth(businessUnit);
    var results = service.list(businessUnit, new Filter(month == null ? activeMonth : month,
        materialCode, organization, pricingType, specification, unit, currency, taxBasis, supplier,
        page, size, model));
    return CommonResult.success(new Prices(results.rows(), results.total(), results.page(), results.size(), activeMonth));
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

  @GetMapping("/{id}/quotations")
  @PreAuthorize(
      "@ss.hasPermi('price:monthly-material:references') and @ss.hasPermi('ingest:quote:list')")
  public CommonResult<java.util.List<MonthlyQuoteUsage.Product>> quotations(@PathVariable long id) {
    return CommonResult.success(usage.quotations(unit(), id));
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
