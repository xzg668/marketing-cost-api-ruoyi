package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPreviewService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/technical-data/quote-items/{itemId}/preview")
public class TechnicalDataPreviewController {
  private final TechnicalDataPreviewService service;
  private final TechnicalDataActorProvider actors;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataPricePreviewService prices;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPreviewService bom;
  private final QuoteModelBomProducts modelProducts;
  public TechnicalDataPreviewController(TechnicalDataPreviewService service,TechnicalDataActorProvider actors,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPreviewService bom,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataPricePreviewService prices,
      QuoteModelBomProducts modelProducts) {
    this.service=service;this.actors=actors;this.bom=bom;this.prices=prices;
    this.modelProducts = modelProducts;
  }
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.technicaldata.QuoteDrawingMaterialCheck quoteDrawings;

  @GetMapping("/drawing-materials")
  @PreAuthorize("@ss.hasPermi('ingest:quote:list')")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.QuoteDrawingMaterialCheck.Result> drawingMaterials(
      @PathVariable Long itemId, @RequestParam String oaNo, @RequestParam String accountingMonth,
      @RequestParam Long sourceVersionId, @RequestParam Integer taskVersion, @RequestParam(defaultValue="false") boolean prices) {
    try { return CommonResult.success(modelProducts.duringPreview(() ->
        quoteDrawings.read(itemId, oaNo, accountingMonth, sourceVersionId, taskVersion, prices, actors.current()))); }
    catch (TechnicalDataTaskException error) {
      return CommonResult.error(switch(error.code()) {
        case FORBIDDEN -> 403;
        case PRODUCT_NOT_FOUND,TASK_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      }, error.getMessage());
    } catch (IllegalArgumentException error) { return CommonResult.error(400, error.getMessage()); }
  }

  @PostMapping("/prices")
  @PreAuthorize("@ss.hasRole('admin') or @ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataPricePreviewService.Result> prices(
      @PathVariable Long itemId,@RequestBody TechnicalDataPreviewRequest request) {
    try { return CommonResult.success(modelProducts.duringPreview(() -> prices.preview(itemId,request,actors.current()))); }
    catch (TechnicalDataTaskException error) {
      return CommonResult.error(switch(error.code()) {
        case FORBIDDEN -> 403;
        case PRODUCT_NOT_FOUND,TASK_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      },error.getMessage());
    } catch (IllegalArgumentException error) { return CommonResult.error(400,error.getMessage()); }
  }
  @PostMapping("/bom")
  @PreAuthorize("@ss.hasRole('admin') or @ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPreviewService.Result> bom(
      @PathVariable Long itemId,@RequestBody TechnicalDataPreviewRequest request) {
    try { return CommonResult.success(modelProducts.duringPreview(() -> bom.preview(itemId,request,actors.current()))); }
    catch (TechnicalDataTaskException error) {
      return CommonResult.error(switch(error.code()) {
        case FORBIDDEN -> 403;
        case PRODUCT_NOT_FOUND,TASK_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      },error.getMessage());
    } catch (IllegalArgumentException error) { return CommonResult.error(400,error.getMessage()); }
  }
  @PostMapping
  @PreAuthorize("@ss.hasRole('admin') or @ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalDataPreviewResponse> preview(@PathVariable Long itemId,@RequestBody TechnicalDataPreviewRequest request) {
    try { return CommonResult.success(modelProducts.duringPreview(() -> service.preview(itemId,request,actors.current()))); }
    catch (TechnicalDataTaskException error) {
      return CommonResult.error(switch(error.code()) {
        case FORBIDDEN -> 403;
        case PRODUCT_NOT_FOUND,TASK_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      },error.getMessage());
    } catch (IllegalArgumentException error) { return CommonResult.error(400,error.getMessage()); }
  }
}
