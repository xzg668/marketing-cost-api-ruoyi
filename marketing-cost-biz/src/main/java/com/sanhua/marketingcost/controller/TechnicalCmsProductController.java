package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.reprice.QuotationWrite;
import com.sanhua.marketingcost.service.technicaldata.TechnicalCmsProductSelection;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import java.util.function.Supplier;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v2/technical-data/quote-items/{itemId}/cms-product")
public class TechnicalCmsProductController {
  private final TechnicalCmsProductSelection selection;
  private final TechnicalDataActorProvider actors;
  private final TechnicalDataBomPriceCheck prices;

  public TechnicalCmsProductController(TechnicalCmsProductSelection selection, TechnicalDataActorProvider actors,
      TechnicalDataBomPriceCheck prices) {
    this.selection=selection;
    this.actors=actors;
    this.prices=prices;
  }

  @GetMapping
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalCmsProductSelection.Response> read(@PathVariable Long itemId,
      @RequestParam String accountingMonth) {
    return execute(() -> selection.read(itemId,accountingMonth,actors.current()));
  }

  @QuotationWrite
  @PutMapping
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<TechnicalCmsProductSelection.Response> select(@PathVariable Long itemId,
      @RequestBody TechnicalCmsProductSelection.Request request) {
    return execute(() -> {
      var actor=actors.current();
      var result=selection.select(itemId,request,actor);
      if (result.productId()!=null) prices.afterAuxiliarySaved(result.productId(),actor);
      return result;
    });
  }

  private CommonResult<TechnicalCmsProductSelection.Response> execute(Supplier<TechnicalCmsProductSelection.Response> action) {
    try {
      return CommonResult.success(action.get());
    } catch (TechnicalDataTaskException error) {
      return CommonResult.error(switch(error.code()) {
        case FORBIDDEN -> 403;
        case PRODUCT_NOT_FOUND,TASK_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      },error.getMessage());
    } catch (IllegalArgumentException | QuoteIngestException error) {
      return CommonResult.error(400,error.getMessage());
    }
  }
}
