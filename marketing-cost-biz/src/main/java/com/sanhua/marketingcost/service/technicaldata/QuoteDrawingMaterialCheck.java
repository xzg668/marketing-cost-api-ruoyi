package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewResponse.Identity;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import java.util.List;
import java.util.Objects;
import java.util.Set;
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

  public record Result(Long itemId, String month, Long sourceVersionId, Integer taskVersion,
      List<BomCostingRow> materials, List<TechnicalDataPricePreviewService.Demand> demands,
      boolean pricesChecked, List<String> issues) {}

  @Transactional(readOnly = true, isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public Result read(Long itemId, String oaNo, String month, Long sourceVersionId, Integer taskVersion,
      boolean checkPrices, TechnicalDataActor actor) {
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
    var latest = drawings.loadForCurrentBusinessUnit(itemId, month);
    if (!Objects.equals(sourceVersionId, latest.sourceVersionId()) || !Objects.equals(taskVersion, latest.revision())) throw changed();
    return new Result(itemId, month, sourceVersionId, taskVersion, bom.settlementRows(),
        result == null ? List.of() : result.demands(), checkPrices,
        result == null ? List.of() : result.issues());
  }

  private static TechnicalDataTaskException changed() {
    return new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "本单 BOM 来源已更新，请刷新工作台");
  }
}
