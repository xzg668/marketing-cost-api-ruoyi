package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.costing.QuoteScrapMonthConfirmation;
import com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl;
import java.security.Principal;
import java.util.Objects;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{itemId}/price-prepare")
public class QuoteScrapMonthController {
  private final OaFormMapper forms;
  private final MonthlyQuotationControl control;
  private final QuoteScrapMonthConfirmation confirmations;

  public QuoteScrapMonthController(OaFormMapper forms, MonthlyQuotationControl control,
      QuoteScrapMonthConfirmation confirmations) {
    this.forms = forms;
    this.control = control;
    this.confirmations = confirmations;
  }

  @PostMapping("/confirm-scrap-mappings")
  @PreAuthorize("@ss.hasAnyPermi('cms:cost:import','cms:scrap-ref:import') and @ss.hasPermi('ingest:quote:list')")
  public CommonResult<QuoteScrapMonthConfirmation.Result> confirm(@PathVariable String oaNo,
      @PathVariable Long itemId, @RequestParam String periodMonth, Principal actor) {
    var form = forms.selectOne(Wrappers.<OaForm>lambdaQuery().eq(OaForm::getOaNo, oaNo));
    if (form == null || !QuoteVisibilityContext.canAccessForm(form.getId()) || !BusinessUnitContext.isAdmin()
        && !Objects.equals(form.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType())) {
      throw new IllegalArgumentException("报价单不属于当前可见范围");
    }
    String unit = form.getBusinessUnitType();
    return CommonResult.success(control.ordinaryWrite(unit,
        () -> confirmations.confirm(oaNo, itemId, unit, periodMonth, actor.getName())));
  }
}
