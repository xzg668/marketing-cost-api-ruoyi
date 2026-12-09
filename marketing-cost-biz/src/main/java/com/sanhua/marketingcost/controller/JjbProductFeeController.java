package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.service.technicaldata.JjbProductFeeEntry;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{itemId}/product-fees")
public class JjbProductFeeController {
  private final JjbProductFeeEntry fees;
  private final TechnicalDataActorProvider actors;

  public JjbProductFeeController(JjbProductFeeEntry fees, TechnicalDataActorProvider actors) {
    this.fees = fees;
    this.actors = actors;
  }

  @GetMapping
  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:list','ingest:quote:cost-run:execute','technical:data:task:list','technical:data:task:edit')")
  public CommonResult<JjbProductFeeEntry.Entry> read(@PathVariable String oaNo, @PathVariable long itemId,
      @RequestParam String pricingMonth, @RequestParam long versionId) {
    return CommonResult.success(fees.read(oaNo, itemId, pricingMonth, versionId, actors.current()));
  }

  @PostMapping("/request")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:admin:operate','ingest:quote:cost-run:execute')")
  @OperationLog(module = "见机表新品费用补录", operationType = OperationType.UPDATE)
  public CommonResult<JjbProductFeeEntry.Entry> request(@PathVariable String oaNo, @PathVariable long itemId,
      @RequestParam String pricingMonth, @RequestParam long versionId) {
    return execute(() -> fees.request(oaNo, itemId, pricingMonth, versionId, actors.current()));
  }

  @PostMapping("/submit")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:admin:operate','ingest:quote:cost-run:execute')")
  @OperationLog(module = "见机表新品费用生效", operationType = OperationType.UPDATE)
  public CommonResult<TechnicalDataAdminDirectSave.Result> submit(@PathVariable String oaNo, @PathVariable long itemId,
      @RequestParam String pricingMonth, @RequestParam long versionId,
      @RequestBody TechnicalDataAdminDirectSave.Request request) {
    return execute(() -> fees.submit(oaNo, itemId, pricingMonth, versionId, request, actors.current()));
  }

  private static <T> CommonResult<T> execute(java.util.function.Supplier<T> action) {
    try {
      return CommonResult.success(action.get());
    } catch (TechnicalDataTaskException failure) {
      int code = switch (failure.code()) {
        case FORBIDDEN -> 403;
        case TASK_NOT_FOUND, PRODUCT_NOT_FOUND -> 404;
        case INVALID_REQUEST -> 400;
        default -> 409;
      };
      return CommonResult.error(code, failure.getMessage());
    }
  }
}
