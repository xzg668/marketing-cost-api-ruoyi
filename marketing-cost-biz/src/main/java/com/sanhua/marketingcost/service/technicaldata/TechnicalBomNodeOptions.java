package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialMatcher;
import java.math.BigDecimal;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 选料和查废料始终使用当前草稿中的图号、材料和组织，不能借其他产品的图库节点查询。 */
@Service
@Transactional(readOnly = true)
public class TechnicalBomNodeOptions {
  private final TechnicalBomApplicationService service;
  private final ElectronicDrawingMaterialMatcher matcher;
  private final TechnicalDrawingScrapCandidates scraps;
  private final TechnicalScrapCatalog catalog;
  private final TechnicalDataBomPreviewService preview;
  private final TechnicalBomRecipes recipes;

  public TechnicalBomNodeOptions(TechnicalBomApplicationService service, ElectronicDrawingMaterialMatcher matcher,
      TechnicalDrawingScrapCandidates scraps, TechnicalBomRecipes recipes,
      TechnicalScrapCatalog catalog, TechnicalDataBomPreviewService preview) {
    this.catalog = catalog;
    this.preview = preview;
    this.service = service;
    this.matcher = matcher;
    this.scraps = scraps;
    this.recipes = recipes;
  }

  public TechnicalBomRecipes.Options recipe(Long productId, String hierarchy, Integer expectedVersion, TechnicalDataActor actor) {
    var draft = resolve(productId, hierarchy, expectedVersion, actor);
    return recipes.options(draft.scope(), draft.node());
  }

  public TechnicalRecipeHistory.Target recipeTarget(Long productId, String hierarchy, Integer expectedVersion,
      TechnicalDataActor actor) {
    var draft = resolve(productId, hierarchy, expectedVersion, actor);
    var scope = draft.scope();
    return new TechnicalRecipeHistory.Target(scope.businessUnit(), scope.priceOrgCode(), scope.materialOrgCode(),
        scope.accountingMonth(), recipes.components(scope, draft.node()));
  }

  public List<TechnicalBomReferenceQuery.Candidate> candidates(Long productId, String hierarchy,
      Integer expectedVersion, TechnicalDataActor actor) {
    var draft = resolve(productId, hierarchy, expectedVersion, actor);
    var row = draft.node().input();
    if (row.drawing() == null) throw new IllegalArgumentException("请选择上传明细中的零件");
    var input = new ElectronicDrawingMaterialMatcher.Input(hierarchy, row.lineNo(), row.drawing().code(), row.name());
    var match = matcher.match(draft.scope().materialOrgCode(), List.of(input)).getFirst();
    return TechnicalBomUploadResolver.candidates(match);
  }

  public List<TechnicalDrawingScrapCandidates.Candidate> scrap(Long productId, String hierarchy,
      Integer expectedVersion, TechnicalDataActor actor) {
    var draft = resolve(productId, hierarchy, expectedVersion, actor);
    var node = draft.node();
    if (node.rawMaterial() == null && (node.pending() == null || !"RAW".equals(node.pending().kind())))
      throw new IllegalArgumentException("请选择需要补用料的自制件");
    return scraps.find(draft.scope().businessUnit(), draft.scope().accountingMonth(), node.input().material());
  }

  public List<TechnicalScrapCatalog.Option> recoveryOptions(Long productId, String hierarchy,
      Integer expectedVersion, String keyword, TechnicalDataActor actor) {
    var draft = resolve(productId, hierarchy, expectedVersion, actor);
    if (!"制造件".equals(draft.node().input().attribute()))
      throw new IllegalArgumentException("请选择当前制造件");
    var scope = draft.scope();
    return catalog.search(scope.businessUnit(), scope.accountingMonth(), scope.materialOrgCode(), keyword);
  }

  public record RecoveryRequest(Integer expectedVersion, String hierarchy, String rawMaterialNo,
      String scrapMaterialNo, String scrapText, boolean noScrap, BigDecimal netWeightG) {
    public RecoveryRequest(Integer expectedVersion, String hierarchy, String rawMaterialNo,
        String scrapMaterialNo, String scrapText, boolean noScrap) {
      this(expectedVersion, hierarchy, rawMaterialNo, scrapMaterialNo, scrapText, noScrap, null);
    }
  }

  @Transactional
  public void selectRecovery(Long productId, RecoveryRequest request, TechnicalDataActor actor) {
    var draft = resolve(productId, request.hierarchy(), request.expectedVersion(), actor);
    var scope = draft.scope();
    var previous = draft.node().scrapChoice();
    if (previous == null) {
      // 与价格准备共用过滤后的实际用料，不能把公共映射、U9 副产品或上卷件改成本单选择。
      var check = preview.preview(scope.oaFormItemId(),
          new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPreviewRequest(
              scope.accountingMonth(), scope.businessUnit(), scope.priceOrgCode(), productId,
              request.expectedVersion(), null, null), actor);
      if (check.scrapGaps().stream().noneMatch(gap -> gap.hierarchy().equals(request.hierarchy())
          && gap.materialCode().equals(request.rawMaterialNo()))) {
        throw new IllegalArgumentException("当前用料无需补选回收废料，请刷新 BOM");
      }
    } else if (!previous.rawMaterialNo().equals(request.rawMaterialNo())) {
      throw new IllegalArgumentException("原料已变化，请刷新 BOM");
    }
    var scrap = catalog.resolve(scope.businessUnit(), scope.accountingMonth(), scope.materialOrgCode(),
        request.scrapMaterialNo(), request.scrapText(), request.noScrap());
    service.saveScrap(productId, request, scrap, actor);
  }

  private Located resolve(Long productId, String hierarchy, Integer expectedVersion, TechnicalDataActor actor) {
    var state = service.read(productId, null, actor);
    if (!state.editable()) throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.FORBIDDEN, "当前 BOM 不可编辑");
    if (state.bom() == null || !Objects.equals(expectedVersion, state.rowVersion()))
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "资料已变化，请刷新后重试");
    var node = state.bom().nodes().stream().filter(n -> n.input().hierarchy().equals(hierarchy)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("未找到该零件，请刷新 BOM"));
    return new Located(state.bom().scope(), node);
  }

  private record Located(TechnicalBomContent.Scope scope, TechnicalBomContent.Node node) {}
}
