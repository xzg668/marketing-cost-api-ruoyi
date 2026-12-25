package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.priceprepare.PricePrepareGapPageResponse;
import com.sanhua.marketingcost.dto.priceprepare.PricePrepareItemPageResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionResponse;
import com.sanhua.marketingcost.service.PricePrepareQueryService;
import com.sanhua.marketingcost.service.QuotePriceTypeRecognitionService;
import com.sanhua.marketingcost.service.costing.PricePrepareGapPresentation;
import com.sanhua.marketingcost.service.costing.QuoteGapMaterialDetails;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewMaterials;
import com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession;
import com.sanhua.marketingcost.entity.PricePrepareItem;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/** 仅投影本轮检查结果，不生成价格批次、采用月价或变更正式 BOM。 */
@Service
@RequiredArgsConstructor
public class DrawingPriceWorkbench {
  private final QuotePriceTypeRecognitionService recognition;
  private final PricePrepareQueryService queries;
  private final QuoteGapMaterialDetails details;

  record View(QuotePriceTypeRecognitionResponse priceType, QuotePricePrepareWorkbenchResponse priceCheck) {}

  View preview(TechnicalDataPricePreviewService.Result result, List<SupplierPriceReviewMaterials.Material> materials,
      TechnicalDataActor actor) {
    var input = result.bom().calculation();
    var context = input.context();
    var pending = result.demands().stream().filter(d -> "PACKAGE_PRICE_ENTERED".equals(d.reason()))
        .map(TechnicalDataPricePreviewService.Demand::input).collect(Collectors.toSet());
    var tree = recognition.recognizeDrawing(input, pending);
    var check = new QuotePricePrepareWorkbenchResponse();
    check.setOaNo(context.oaNo());
    check.setOaFormItemId(context.oaFormItemId());
    check.setTopProductCode(context.productCode());
    check.setPeriodMonth(context.accountingMonth());
    var calculation = result.calculation();
    check.setSupplierPriceReviews(calculation.getSupplierPriceReviews());
    check.setSupplierPriceReviewMaterials(materials);
    var covered = pendingOnly(result.demands(), pending);
    var items = calculation.getItems().stream().map(row -> displayItem(row, covered)).toList();
    var gaps = calculation.getGaps().stream().filter(gap -> !("NORMAL".equals(gap.getItemType())
        && covered.contains(gap.getMaterialCode()) && "MISSING_PRICE".equals(gap.getGapType()))).toList();
    queries.enrichGaps(gaps);
    check.setItems(new PricePrepareItemPageResponse(items.size(), items));
    check.setGaps(new PricePrepareGapPageResponse(gaps.size(), gaps));
    PricePrepareGapPresentation.enrich(check);
    if (!gaps.isEmpty() && (actor.has("ingest:quote:cost-run:execute") || actor.has("ROLE_finance_reviewer")))
      details.enrich(check, context.businessUnitType());
    return new View(tree, check);
  }

  // 预览只返回核对明细需要的列，原始计价快照不随页面传输。
  static PricePrepareItem displayItem(PricePrepareItem source, Set<String> covered) {
    var item = new PricePrepareItem();
    item.setMaterialCode(source.getMaterialCode());
    item.setMaterialName(source.getMaterialName());
    item.setQuantity(source.getQuantity());
    item.setPriceOrgCode(source.getPriceOrgCode());
    item.setItemType(source.getItemType());
    if ("NORMAL".equals(source.getItemType()) && covered.contains(source.getMaterialCode())) {
      item.setStatus("WAIT_APPROVAL");
      item.setMessage("包装已填写单价，审批通过后生效");
    } else {
      item.setStatus(source.getStatus());
      item.setMessage(source.getMessage());
      item.setPriceSource(source.getPriceSource());
      item.setUnitPrice(source.getUnitPrice());
      item.setAmount(source.getAmount());
    }
    return item;
  }

  // 同一料号若还有其他用途或规格缺价，不可因包装已经填写而消掉该缺项。
  private static Set<String> pendingOnly(List<TechnicalDataPricePreviewService.Demand> demands,
      Set<QuotationPriceSession.Input> pending) {
    var codes = pending.stream().map(QuotationPriceSession.Input::materialCode).collect(Collectors.toSet());
    for (var demand : demands) {
      if (!pending.contains(demand.input())) codes.remove(demand.input().materialCode());
    }
    return codes;
  }
}
