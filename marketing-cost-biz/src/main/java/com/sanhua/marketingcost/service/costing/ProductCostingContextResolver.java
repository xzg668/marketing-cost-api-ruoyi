package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.service.CostInputRevisionService;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.util.Objects;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/** 只负责请求归属校验和输入修订读取，不生成BOM、价格或成本。 */
@Component
public class ProductCostingContextResolver {
  @org.springframework.beans.factory.annotation.Autowired
  private QuoteModelBomProducts modelProducts;

  private final QuotePricingPeriod pricingPeriods;

  private final OaFormMapper formMapper;
  private final OaFormItemMapper itemMapper;
  private final CostInputRevisionService revisionService;

  public ProductCostingContextResolver(
      OaFormMapper formMapper, OaFormItemMapper itemMapper, CostInputRevisionService revisionService,
      QuotePricingPeriod pricingPeriods) {
    this.pricingPeriods = pricingPeriods;
    this.formMapper = formMapper;
    this.itemMapper = itemMapper;
    this.revisionService = revisionService;
  }

  public ProductCostingContext resolve(ProductCostingRequest request) {
    if (request == null) throw new IllegalArgumentException("产品核算请求不能为空");
    if (!StringUtils.hasText(request.oaNo())) throw new IllegalArgumentException("OA单号不能为空");
    if (request.oaFormItemId() == null || request.oaFormItemId() <= 0) {
      throw new IllegalArgumentException("报价产品行 ID 必须大于0");
    }
    OaForm form = formMapper.selectOne(Wrappers.lambdaQuery(OaForm.class)
        .eq(OaForm::getOaNo, request.oaNo().trim()).last("LIMIT 1"));
    OaFormItem item = itemMapper.selectById(request.oaFormItemId());
    if (form == null || item == null || !Objects.equals(form.getId(), item.getOaFormId())) {
      throw new QuoteIngestException("报价产品行不存在或不属于当前报价单");
    }
    String period = pricingPeriods.requireActiveMonth(request.periodMonth(), form.getBusinessUnitType());
    requireOaCostingInputs(form, formMapper);
    if (QuoteModelBomProducts.modelOnly(item) && modelProducts != null) item = modelProducts.resolve(form, item, period);
    String productCode = QuoteProductIdentityUtils.resolveCostingCode(item);
    if (!StringUtils.hasText(productCode)) {
      throw new QuoteIngestException("产品料号、三花型号和客户图号至少填写一个");
    }
    return new ProductCostingContext(form, item, productCode, period,
        StringUtils.hasText(request.initiatedBy()) ? request.initiatedBy().trim() : "system", null);
  }

  public static void requireOaCostingInputs(OaForm form, OaFormMapper forms) {
    if (!"WEAVER_OA".equals(form.getSourceType())) return;
    // I01 允许保存未填全的原单。核算只拦截当前流程确实需要的缺项。
    String process = form.getProcessCode();
    if (form.getApplyDate() == null) throw new QuoteIngestException("OA需求缺少申请日期，请更正原单后重新推送");
    if (!OaCostingDivision.domesticWhenMissing(process)
        && !StringUtils.hasText(OaCostingDivision.resolve(form, forms))) {
      throw new QuoteIngestException("OA需求缺少产品事业部，请更正原单后重新推送");
    }
    if (!StringUtils.hasText(form.getApplicantDept()) && !StringUtils.hasText(form.getApplicantOffice())) {
      throw new QuoteIngestException("OA需求缺少申请部门或申请处室，不能确定费率");
    }
    String salesMode = form.getOverseasSalesMode();
    // 商用历史单据的空值沿用费率计算的直销口径。SC020 表单本身没有这一独立字段。
    boolean commercialDefault = ("FI-SC-005".equals(process) || "FI-SC-006".equals(process))
        && !StringUtils.hasText(salesMode);
    if (!"FI-SC-020".equals(process) && !commercialDefault
        && !"是".equals(salesMode) && !"否".equals(salesMode)) {
      throw new QuoteIngestException("OA需求缺少有效的海外销售标识，请在OA原单的“是否通过海外三花销售”填写是或否后重新推送");
    }
  }

  public ProductCostingContext resolveRevision(ProductCostingContext context) {
    return context.withRevision(revisionService.currentRevision(
        context.form(), context.item(), context.periodMonth()));
  }

  /** 整单确认时共享一次公共资料校验；每个产品的价格、BOM 和补录输入仍独立核验。 */
  public java.util.Map<Long, String> resolveRevisions(java.util.List<ProductCostingContext> contexts) {
    if (contexts.isEmpty()) return java.util.Map.of();
    var first = contexts.getFirst();
    for (var context : contexts) {
      if (!java.util.Objects.equals(first.form().getId(), context.form().getId())
          || !java.util.Objects.equals(first.periodMonth(), context.periodMonth())) {
        throw new IllegalArgumentException("批量输入校验必须属于同一报价单和核算月");
      }
    }
    return revisionService.currentRevisions(first.form(),
        contexts.stream().map(ProductCostingContext::item).toList(), first.periodMonth());
  }
}
