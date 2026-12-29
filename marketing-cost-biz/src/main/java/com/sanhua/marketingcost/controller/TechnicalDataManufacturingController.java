package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomException;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingApplicationService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalScrapCatalog;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import com.sanhua.marketingcost.service.technicaldata.TechnicalMakePartDetails;
import java.util.function.Supplier;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/technical-data")
public class TechnicalDataManufacturingController {
  private final TechnicalDataManufacturingApplicationService service;
  private final TechnicalMakePartDetails details;
  private final TechnicalDataActorProvider actors;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck prices;

  public TechnicalDataManufacturingController(TechnicalDataManufacturingApplicationService service, TechnicalDataActorProvider actors,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck prices, TechnicalMakePartDetails details) {
    this.details = details;
    this.service = service; this.actors = actors; this.prices = prices;
  }

  @GetMapping("/products/{productId}/manufacturing")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalDataManufacturingResponse> read(@PathVariable Long productId, @RequestParam(required = false) Long versionId) {
    return execute(() -> service.read(productId, versionId, actors.current()));
  }

  @GetMapping("/quote-items/{itemId}/manufacturing")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalDataManufacturingResponse> readQuote(@PathVariable Long itemId, @RequestParam String accountingMonth) {
    return execute(() -> service.readQuote(itemId, accountingMonth, actors.current()));
  }

  @GetMapping("/products/{productId}/manufacturing/make-parts")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate')")
  public CommonResult<TechnicalMakePartDetails.Sheet> makeParts(@PathVariable Long productId) {
    return execute(() -> details.read(productId, actors.current()));
  }

  @PutMapping("/products/{productId}/manufacturing/make-parts")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate')")
  public CommonResult<TechnicalDataManufacturingResponse> saveUsage(@PathVariable Long productId,
      @RequestBody TechnicalMakePartDetails.Change change) {
    return execute(() -> {
      var actor = actors.current();
      details.save(productId, change, actor);
      prices.afterSaved(productId, actor);
      return service.read(productId, null, actor);
    });
  }

  @PutMapping("/products/{productId}/manufacturing/scrap-gap")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate')")
  public CommonResult<?> reportScrapGap(@PathVariable Long productId,
      @RequestBody TechnicalDataManufacturingApplicationService.ScrapGapRequest request) {
    return execute(() -> service.reportScrapGap(productId, request, actors.current()));
  }

  @GetMapping("/quote-items/{itemId}/manufacturing/scrap-mapping-gaps")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<?> quoteScrapGaps(@PathVariable Long itemId, @RequestParam String accountingMonth) {
    return execute(() -> service.quoteScrapGaps(itemId, accountingMonth, actors.current()));
  }

  @GetMapping("/products/{productId}/manufacturing/raw-material")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalDataManufacturingApplicationService.MaterialOption> material(@PathVariable Long productId, @RequestParam String materialNo) {
    return execute(() -> service.material(productId, materialNo, actors.current()));
  }

  @GetMapping("/products/{productId}/manufacturing/recovery-options")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<java.util.List<TechnicalScrapCatalog.Option>> recoveryOptions(
      @PathVariable Long productId, @RequestParam String keyword) {
    return execute(() -> service.recoveryOptions(productId, keyword, actors.current()));
  }

  @GetMapping("/products/{productId}/manufacturing/material-options")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<java.util.List<TechnicalDataManufacturingApplicationService.DrawingMaterialOption>> rawOptions(
      @PathVariable Long productId, @RequestParam String keyword, @RequestParam(defaultValue = "false") boolean includeManual) {
    return execute(() -> service.options(productId, keyword, true, includeManual, actors.current()));
  }

  @GetMapping("/products/{productId}/manufacturing/drawing-material-options")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<java.util.List<TechnicalDataManufacturingApplicationService.DrawingMaterialOption>> drawingOptions(
      @PathVariable Long productId, @RequestParam String keyword) {
    return execute(() -> service.options(productId, keyword, false, actors.current()));
  }

  @GetMapping("/products/{productId}/manufacturing/drawing-material-suggestions")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate')")
  public CommonResult<java.util.List<TechnicalDataManufacturingApplicationService.DrawingPartOption>> partSuggestions(
      @PathVariable Long productId, @RequestParam String keyword) {
    return execute(() -> service.partSuggestions(productId, keyword, actors.current()));
  }

  @PutMapping("/products/{productId}/manufacturing/drawing-supply")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate')")
  public CommonResult<TechnicalDataManufacturingResponse> supply(@PathVariable Long productId,
      @RequestBody TechnicalDataManufacturingApplicationService.SupplyRequest request) {
    return execute(() -> {
      var actor = actors.current();
      var saved = service.saveSupply(productId, request, actor);
      prices.afterSaved(productId, actor);
      return saved;
    });
  }

  @PutMapping("/products/{productId}/manufacturing")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalDataManufacturingResponse> save(@PathVariable Long productId, @RequestBody TechnicalDataManufacturingSaveRequest request) {
    return execute(() -> {
      var actor = actors.current();
      service.save(productId, request, actor);
      prices.afterSaved(productId, actor);
      return service.read(productId, null, actor);
    });
  }

  private <T> CommonResult<T> execute(Supplier<T> action) {
    try { return CommonResult.success(action.get()); }
    catch (TechnicalDataTaskException exception) {
      int code = switch (exception.code()) {
        case FORBIDDEN -> 403;
        case TASK_NOT_FOUND, PRODUCT_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      };
      return CommonResult.error(code, exception.getMessage());
    } catch (IllegalArgumentException | ElectronicDrawingHybridBomException exception) {
      return CommonResult.error(400, exception.getMessage());
    }
  }
}
