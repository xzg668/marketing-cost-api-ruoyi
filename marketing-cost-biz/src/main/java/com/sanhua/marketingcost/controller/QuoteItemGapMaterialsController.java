package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareGenerateRequest;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.PricePrepareGap;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.QuotePricePrepareWorkbenchService;
import com.sanhua.marketingcost.service.costing.CostingPriceSourceReview;
import com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import com.sanhua.marketingcost.service.pricing.monthly.ManufacturingPriceLinkage;
import java.util.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{itemId}/price-prepare")
public class QuoteItemGapMaterialsController {
  private final OaFormMapper forms;
  private final QuotePricePrepareWorkbenchService prices;
  private final MaterialMasterRawMapper materials;
  private final CostingPriceSourceReview sources;

  public QuoteItemGapMaterialsController(OaFormMapper forms, QuotePricePrepareWorkbenchService prices,
      MaterialMasterRawMapper materials, CostingPriceSourceReview sources) {
    this.forms = forms;
    this.prices = prices;
    this.materials = materials;
    this.sources = sources;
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
    if (!gaps.isEmpty()) enrich(result, form.getBusinessUnitType());
    return CommonResult.success(result);
  }

  private void enrich(QuotePricePrepareWorkbenchResponse result, String unit) {
    var gaps = result.getGaps().getRecords();
    // 一次预检的明细含实际取价组织，包括指向毛坯和包装子件的父行。
    Map<String, Set<String>> parentOrgs = new HashMap<>();
    for (var item : result.getItems().getRecords()) {
      if (item.getPriceOrgCode() != null && !item.getPriceOrgCode().isBlank())
        parentOrgs.computeIfAbsent(item.getMaterialCode(), ignored -> new HashSet<>())
            .add(MaterialOrganization.fromPriceOrgCode(item.getPriceOrgCode()).getCode());
    }
    Map<String, Set<String>> codesByOrg = new HashMap<>();
    Map<PricePrepareGap, String> organizations = new IdentityHashMap<>();
    Set<String> priceCodes = new LinkedHashSet<>();
    for (var gap : gaps) {
      String code = code(gap);
      var orgs = parentOrgs.getOrDefault(gap.getMaterialCode(), Set.of());
      if (!code.isBlank() && orgs.size() == 1) {
        String org = orgs.iterator().next();
        organizations.put(gap, org);
        codesByOrg.computeIfAbsent(org, ignored -> new LinkedHashSet<>()).add(code);
      }
      if (inquiryCandidate(gap)) priceCodes.add(code);
    }
    Map<String, Map<String, MaterialMasterRaw>> archives = new HashMap<>();
    codesByOrg.forEach((org, codes) -> {
      Map<String, MaterialMasterRaw> byCode = new HashMap<>();
      for (var row : materials.selectByLatestBatchAndCodes(codes, null, org))
        byCode.put(key(row.getMaterialCode()), row);
      archives.put(org, byCode);
    });
    var reviews = sources.read(unit, result.getPeriodMonth(), priceCodes);
    for (var gap : gaps) {
      String code = code(gap), org = organizations.get(gap);
      var archive = archives.getOrDefault(org, Collections.emptyMap()).get(key(code));
      String category = "其他缺项", reason = Objects.toString(gap.getMessage(), gap.getDisplayGapType());
      if (OutsourceScrapIssue.appliesTo(gap)) {
        if ("MISSING_SCRAP_MAPPING".equals(gap.getGapType())) category = "缺废料映射";
      } else if (ManufacturingPriceLinkage.REQUIRED.equals(gap.getReasonCode())) {
        category = "未采用联动价";
      } else if ("SUPPLIER_RATIO_REVIEW_REQUIRED".equals(gap.getDisplayReasonCode()) || "SUPPLIER_RATIO_REVIEW_REQUIRED".equals(gap.getReasonCode())) {
        category = "缺供货比率";
        reason = gap.getDisplayMessage();
      } else if ("lp_material_scrap_ref".equals(gap.getSourceTable()) || "MISSING_SCRAP_MAPPING".equals(gap.getGapType())) {
        category = "缺废料映射";
        reason = "补原材料对应的回收废料料号";
      } else if (PricePrepareGapPresentation.INQUIRY_RANGE_MISSING.equals(gap.getDisplayReasonCode())) {
        category = "缺价格";
        reason = gap.getDisplayMessage();
      } else if (inquiryCandidate(gap)) {
        var review = Objects.requireNonNull(reviews.get(key(code)), "价格来源核对未完成");
        if (review.absent()) {
          category = "缺价格";
          reason = "补价格或联动公式";
        } else {
          reason = "已有价格记录，本次未取到可用价格。" + Objects.toString(gap.getDisplayMessage(), "");
        }
      }
      if (archive != null && (gap.getMaterialName() == null || gap.getMaterialName().isBlank()))
        gap.setMaterialName(archive.getMaterialName());
      gap.setFinanceMaterial(new PricePrepareGap.FinanceMaterial(org, archive == null ? null : archive.getMaterialModel(),
          archive == null ? null : archive.getMaterialSpec(), archive == null ? null : archive.getGlobalSeg4Material(), archive == null ? null : archive.getUnit(), category, reason));
    }
  }

  private static boolean inquiryCandidate(PricePrepareGap gap) {
    return "MISSING_PRICE".equals(gap.getGapType()) && !code(gap).isBlank()
        && !PricePrepareGapPresentation.INQUIRY_RANGE_MISSING.equals(gap.getDisplayReasonCode())
        && !"SUPPLIER_RATIO_REVIEW_REQUIRED".equals(gap.getDisplayReasonCode())
        && Set.of("", "MISSING", "MISSING_PRICE", "MISSING_RAW_PRICE").contains(Objects.toString(gap.getReasonCode(), ""))
        && !Set.of("PackageComponentPriceService", "PackageComponentPricePrepareStrategy", "MakePartPricePrepareStrategy")
            .contains(Objects.toString(gap.getSourceTable(), ""));
  }

  private static String code(PricePrepareGap gap) {
    return gap.getGapMaterialCode() == null || gap.getGapMaterialCode().isBlank()
        ? Objects.toString(gap.getMaterialCode(), "").trim() : gap.getGapMaterialCode().trim();
  }

  private static String key(String code) { return code.trim().toUpperCase(Locale.ROOT); }
}
