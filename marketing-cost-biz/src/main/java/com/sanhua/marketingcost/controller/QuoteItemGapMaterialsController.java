package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.costing.QuoteGapMaterialDetails;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{itemId}/price-prepare")
public class QuoteItemGapMaterialsController {
  private final OaFormMapper forms;
  private final QuotePricePrepareWorkbenchService prices;
  private final QuoteGapMaterialDetails details;

  public QuoteItemGapMaterialsController(OaFormMapper forms, QuotePricePrepareWorkbenchService prices,
      QuoteGapMaterialDetails details) {
    this.forms = forms;
    this.prices = prices;
    this.details = details;
  }

  // 让只读事务先退出，再按报价工作台约定返回“请先生成报价物料”等明确的前置条件。
  @ExceptionHandler(QuoteIngestException.class)
  public CommonResult<Void> missingInput(QuoteIngestException error) {
    return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(), error.getMessage());
  }

  @GetMapping("/gap-materials")
  @PreAuthorize("@ss.hasPermi('ingest:quote:cost-run:execute') or (@ss.hasPermi('ingest:quote:list') and @ss.hasRole('finance_reviewer'))")
  @Transactional(readOnly = true)
  public CommonResult<QuotePricePrepareWorkbenchResponse> read(@PathVariable String oaNo,
      @PathVariable Long itemId, @RequestParam String periodMonth,
      @RequestParam(defaultValue = "false") boolean refreshCandidates,
      @RequestParam(defaultValue = "false") boolean includeFinanceComparison) {
    var form = forms.selectOne(Wrappers.<OaForm>lambdaQuery().eq(OaForm::getOaNo, oaNo));
    if (form == null || !QuoteVisibilityContext.canAccessForm(form.getId()) || !BusinessUnitContext.isAdmin()
        && !Objects.equals(form.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType()))
      throw new IllegalArgumentException("报价单不存在或不属于当前可见范围");
    var request = new QuotePricePrepareGenerateRequest();
    request.setPeriodMonth(periodMonth);
    request.setIncludeFinanceComparison(includeFinanceComparison);
    request.setRefreshCandidates(refreshCandidates);
    var result = prices.checkPriceSources(oaNo, itemId, request);
    var gaps = result.getGaps().getRecords();
    if (!gaps.isEmpty()) details.enrich(result, form.getBusinessUnitType());
    return CommonResult.success(result);
  }
}
