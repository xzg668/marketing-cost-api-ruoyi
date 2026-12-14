package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.service.pricing.QuoteProcessingFeeChoice;
import jakarta.validation.Valid;
import java.security.Principal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 报价员只可采用当前工序的有效固定询价，不开放财务配置维护权限。 */
@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{itemId}/processing-fees")
public class QuoteProcessingFeeController {
  private final QuoteProcessingFeeChoice choices;

  public QuoteProcessingFeeController(QuoteProcessingFeeChoice choices) {
    this.choices = choices;
  }

  @PutMapping("/fixed-inquiry")
  @PreAuthorize("@ss.hasPermi('ingest:quote:cost-run:execute') and @ss.hasPermi('ingest:quote:list')")
  @OperationLog(module = "委外加工费采用固定询价", operationType = OperationType.UPDATE)
  public CommonResult<Boolean> select(@PathVariable String oaNo, @PathVariable long itemId,
      @Valid @RequestBody QuoteProcessingFeeChoice.Selection selection, Principal actor) {
    choices.select(oaNo, itemId, selection, actor.getName());
    return CommonResult.success(true);
  }
}
