package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Identity;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import java.util.List;
import com.sanhua.marketingcost.dto.quotecosting.QuotePricePrepareWorkbenchResponse;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReview;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewMaterials;
import com.sanhua.marketingcost.service.quotebom.QuoteModelBomProducts;
import java.util.Objects;
import java.util.Set;
import com.sanhua.marketingcost.dto.quotecosting.QuotePriceTypeRecognitionResponse;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** Workbench and supplement use the same read-only settlement and price inspection. */
@Service
@RequiredArgsConstructor
public class QuoteDrawingMaterialCheck {
  private final TechnicalBomContextQuery targets;
  private final QuoteTechnicalDataRepository products;
  private final ElectronicDrawingWorkflowContextPort drawings;
  private final TechnicalDataBomPreviewService boms;
  private final TechnicalDataPricePreviewService prices;
  private final TechnicalDataInputPreviewService inputs;

  private final SupplierPriceReviewMaterials materials;
  private final TechnicalDataActorProvider actors;
  private final QuoteModelBomProducts modelProducts;
  private final DrawingPriceWorkbench workbench;

  public record Reference(Long sourceVersionId, Integer taskVersion) {}

  /** 供货确认和导出重读当前图库，沿用报价权限和候选校验，不生成正式物料或采用月价。 */
  public QuotePricePrepareWorkbenchResponse supplierCandidates(String oaNo, Long itemId, String month, Reference ref) {
    if (ref.sourceVersionId() == null || ref.taskVersion() == null)
      throw new IllegalArgumentException("请刷新本单图库明细");
    try {
      var current = modelProducts.duringPreview(() ->
          inspect(itemId, oaNo, month, ref.sourceVersionId(), ref.taskVersion(), true, actors.current(), false));
      var response = new QuotePricePrepareWorkbenchResponse();
      response.setOaNo(oaNo);
      response.setOaFormItemId(itemId);
      response.setPeriodMonth(month);
      response.setSupplierPriceReviews(current.supplierPriceReviews());
      response.setSupplierPriceReviewMaterials(current.supplierPriceReviewMaterials());
      return response;
    } catch (TechnicalDataTaskException changed) {
      throw new IllegalArgumentException(changed.getMessage(), changed);
    }
  }

  public record Result(Long itemId, String month, Long sourceVersionId, Integer taskVersion,
      List<BomCostingRow> materials, List<TechnicalDataPricePreviewService.Demand> demands,
      boolean pricesChecked, List<String> issues, List<SupplierPriceReview> supplierPriceReviews,
      List<SupplierPriceReviewMaterials.Material> supplierPriceReviewMaterials,
      QuotePriceTypeRecognitionResponse priceType, QuotePricePrepareWorkbenchResponse priceCheck) {}

  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public Result read(Long itemId, String oaNo, String month, Long sourceVersionId, Integer taskVersion,
      boolean checkPrices, TechnicalDataActor actor) {
    return inspect(itemId, oaNo, month, sourceVersionId, taskVersion, checkPrices, actor, true);
  }

  private Result inspect(Long itemId, String oaNo, String month, Long sourceVersionId, Integer taskVersion,
      boolean checkPrices, TechnicalDataActor actor, boolean showWorkbench) {
    if (actor == null || actor.userId() == null || !actor.has("ingest:quote:list") && !actor.admin())
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "无权查看报价物料");
    var target = targets.quoteTarget(itemId, month, actor);
    var context = target.context();
    if (!Objects.equals(context.oaNo(), oaNo))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.PRODUCT_NOT_FOUND, "产品不属于本报价单");
    var drawing = drawings.loadForCurrentBusinessUnit(itemId, month);
    if (sourceVersionId == null || !Objects.equals(sourceVersionId, drawing.sourceVersionId())
        || !Objects.equals(taskVersion, drawing.revision())) throw changed();
    var product = products.findActiveProduct(itemId, month).orElse(null);
    var identity = new Identity(itemId, context.oaFormId(), month, context.businessUnitType(), context.priceOrgCode(),
        context.materialOrganizationCode(), context.productCode(), product == null ? null : product.getId(),
        product == null ? null : product.getRowVersion(), actor.userId());
    var scope = new TechnicalDataPreviewContext.Context(target, identity, Set.of(), List.of());
    var request = new TechnicalDataPreviewRequest(month, null, null, identity.productId(), identity.productVersion(), null, null);
    var bom = boms.preview(scope, request, actor, inputs.inspect(scope, request, actor));
    if (!"GALLERY".equals(bom.source())) {
      if ("ERROR".equals(bom.state().name()) && !bom.issues().isEmpty()) throw new IllegalArgumentException(bom.issues().getFirst().message());
      throw changed();
    }
    var result = checkPrices ? prices.previewForQuotation(scope, request, actor, bom) : null;
    var prepared = result == null ? null : result.calculation();
    var reviews = prepared == null ? List.<SupplierPriceReview>of() : prepared.getSupplierPriceReviews();
    var details = reviews.isEmpty() ? List.<SupplierPriceReviewMaterials.Material>of() : materials.describe(reviews);
    var view = showWorkbench && prepared != null ? workbench.preview(result, details, actor) : null;
    var latest = drawings.loadForCurrentBusinessUnit(itemId, month);
    if (!Objects.equals(sourceVersionId, latest.sourceVersionId()) || !Objects.equals(taskVersion, latest.revision())) throw changed();
    return new Result(itemId, month, sourceVersionId, taskVersion, bom.settlementRows(),
        result == null ? List.of() : result.demands(), checkPrices,
        result == null ? List.of() : result.issues(), reviews, details,
        view == null ? null : view.priceType(), view == null ? null : view.priceCheck());
  }

  private static TechnicalDataTaskException changed() {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "本单 BOM 来源已更新，请刷新工作台");
  }
}
