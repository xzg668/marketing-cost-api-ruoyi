package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.costing.QuoteMaterialChoices;
import com.sanhua.marketingcost.service.ingest.QuoteRequestQueryService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class QuoteMaterialChoiceController {
  private final QuoteRequestQueryService requests;
  private final QuoteMaterialChoices choices;

  public QuoteMaterialChoiceController(QuoteRequestQueryService requests, QuoteMaterialChoices choices) {
    this.requests = requests;
    this.choices = choices;
  }

  @GetMapping("/api/v1/quote-requests/{oaNo}/material-choices")
  @PreAuthorize("@ss.hasPermi('ingest:quote:list')")
  public CommonResult<QuoteMaterialChoices.Summary> pending(@PathVariable String oaNo,
      @RequestParam(required = false) Long itemId) {
    return CommonResult.success(choices.summary(requests.getRequestDetail(oaNo), itemId));
  }
}
