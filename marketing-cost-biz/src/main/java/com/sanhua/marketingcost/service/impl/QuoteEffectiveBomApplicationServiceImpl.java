package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource;
import com.sanhua.marketingcost.service.technicaldata.OemCompressorPricing;
import com.sanhua.marketingcost.service.costing.ProductCostingContextResolver;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomGateway;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingActorProvider;
import com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.QuoteDataOrganization;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomAlternativeResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteMaterialShapeScope;
import com.sanhua.marketingcost.service.bomalternative.BomChildType;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomExclusionSummaryResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomIssueResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomNodeResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomResponse;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteBomAlternativeSelection;
import com.sanhua.marketingcost.entity.QuoteBomMonthlySnapshot;
import com.sanhua.marketingcost.entity.QuoteBomPreparationRecord;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper;
import com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.QuoteEffectiveBomApplicationService;
import com.sanhua.marketingcost.service.QuoteProductBomPreparationService;
import com.sanhua.marketingcost.service.bomalternative.BomAlternativeBranchPruner;
import com.sanhua.marketingcost.service.bomalternative.BomAlternativeGroup;
import com.sanhua.marketingcost.service.bomalternative.BomAlternativeGroupIssue;
import com.sanhua.marketingcost.service.bomalternative.BomAlternativeGroupResolution;
import com.sanhua.marketingcost.service.bomalternative.BomAlternativeGroupResolver;
import com.sanhua.marketingcost.service.bomalternative.BomAlternativePruneRequest;
import com.sanhua.marketingcost.service.bomalternative.QuoteBomAlternativeSelectionException;
import com.sanhua.marketingcost.service.bomalternative.QuoteBomAlternativeSelectionRepository;
import com.sanhua.marketingcost.service.bomalternative.QuoteBomAlternativeSelectionScope;
import com.sanhua.marketingcost.service.bomalternative.QuoteBomAlternativeSelectionService;
import com.sanhua.marketingcost.service.concurrent.RetryOnConcurrency;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomBlockIssue;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomBuildRequest;
import com.sanhua.marketingcost.service.effectivebom.U9BomQuantityBasis;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomBuildResult;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomExclusion;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomNodeDraft;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomShapeDecision;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomVariantHasher;
import com.sanhua.marketingcost.service.effectivebom.EffectiveBomVariantInput;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomBuilder;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomCostingCandidate;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomQueryException;
import com.sanhua.marketingcost.service.electronicdrawing.DrawingHierarchy;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingPreparationSource;
import com.sanhua.marketingcost.service.ingest.QuoteBomContext;
import com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver;
import com.sanhua.marketingcost.service.ingest.QuoteBomStatusService;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeRequest;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeResolution;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeResolver;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeSource;
import com.sanhua.marketingcost.service.materialshape.SupplierRatioResolution;
import com.sanhua.marketingcost.service.materialshape.SupplierRatioShapeResolver;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.quotebom.U9MonthlySnapshotIdentity;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

/** QEB-11：只处理一个 OA 产品行，生成本次计价 BOM 预览或读取本月已确定结果。 */
@Service
public class QuoteEffectiveBomApplicationServiceImpl
    implements QuoteEffectiveBomApplicationService {
  @org.springframework.beans.factory.annotation.Autowired
  private OemCompressorPricing compressors;
  @org.springframework.beans.factory.annotation.Autowired
  private CurrentU9BomGateway currentU9;
  private final QuotePricingPeriod pricingPeriods;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs quoteShapeInputs;
  @org.springframework.beans.factory.annotation.Autowired
  private BusinessChangeLogMapper businessChanges;
  @org.springframework.beans.factory.annotation.Autowired
  private ElectronicDrawingActorProvider drawingActors;

  private static final String DRAWING_PURCHASE_REMOVAL = "DRAWING_PURCHASE_REMOVAL";

  private static final int ACTIVE = 1;
  private static final int MAX_DEPTH = 128;
  private static final String DEFAULT_BOM_PURPOSE = "主制造";

  private final QuoteProductBomPreparationService preparations;
  private final QuoteBomPreparationRecordMapper preparationMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final OaFormMapper oaFormMapper;
  private final QuoteBomMonthlySnapshotMapper monthlySnapshotMapper;
  private final BomRawHierarchyMapper rawHierarchyMapper;
  private final MonthlyBomSnapshotDetailService monthlyDetails;
  private final PlateCommercialMakeBomExpansionService crossOrganizationExpansionService;
  private final BomAlternativeGroupResolver alternativeGroupResolver;
  private final BomAlternativeBranchPruner alternativeBranchPruner;
  private final QuoteBomAlternativeSelectionRepository selectionRepository;
  private final QuoteBomAlternativeSelectionService selectionService;
  private final MaterialQuoteShapeResolver materialShapeResolver;
  private final SupplierRatioShapeResolver supplierRatioShapeResolver;
  private final QuoteEffectiveBomBuilder effectiveBomBuilder;
  private final U9BomQuantityBasis quantityBasis;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights netWeights;
  private final EffectiveBomVariantHasher effectiveBomVariantHasher;
  private final QuoteBomContextResolver contextResolver;
  private final QuoteBomStatusService quoteBomStatusService;
  private final ElectronicDrawingPreparationSource drawingPreparation;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource completeBom;
  private final com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope repriceBom;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalBomContributions technicalContributions;

  public QuoteEffectiveBomApplicationServiceImpl(
      QuoteProductBomPreparationService preparations,
      QuoteBomPreparationRecordMapper preparationMapper,
      OaFormItemMapper oaFormItemMapper,
      OaFormMapper oaFormMapper,
      QuoteBomMonthlySnapshotMapper monthlySnapshotMapper,
      BomRawHierarchyMapper rawHierarchyMapper,
      MonthlyBomSnapshotDetailService monthlyDetails,
      PlateCommercialMakeBomExpansionService crossOrganizationExpansionService,
      BomAlternativeGroupResolver alternativeGroupResolver,
      BomAlternativeBranchPruner alternativeBranchPruner,
      QuoteBomAlternativeSelectionRepository selectionRepository,
      QuoteBomAlternativeSelectionService selectionService,
      MaterialQuoteShapeResolver materialShapeResolver,
      SupplierRatioShapeResolver supplierRatioShapeResolver,
      QuoteEffectiveBomBuilder effectiveBomBuilder,
      EffectiveBomVariantHasher effectiveBomVariantHasher,
      QuoteBomContextResolver contextResolver,
      QuoteBomStatusService quoteBomStatusService,
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomContributions technicalContributions,
      ElectronicDrawingPreparationSource drawingPreparation,
      com.sanhua.marketingcost.service.reprice.MonthlyRepriceBomReadScope repriceBom,
      QuotePricingPeriod pricingPeriods,
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource completeBom,
      U9BomQuantityBasis quantityBasis, com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights netWeights) {
    this.netWeights = netWeights;
    this.quantityBasis = quantityBasis;
    this.completeBom = completeBom;
    this.pricingPeriods = pricingPeriods;
    this.preparations = preparations;
    this.preparationMapper = preparationMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.oaFormMapper = oaFormMapper;
    this.monthlySnapshotMapper = monthlySnapshotMapper;
    this.rawHierarchyMapper = rawHierarchyMapper;
    this.monthlyDetails = monthlyDetails;
    this.crossOrganizationExpansionService = crossOrganizationExpansionService;
    this.alternativeGroupResolver = alternativeGroupResolver;
    this.alternativeBranchPruner = alternativeBranchPruner;
    this.selectionRepository = selectionRepository;
    this.selectionService = selectionService;
    this.materialShapeResolver = materialShapeResolver;
    this.supplierRatioShapeResolver = supplierRatioShapeResolver;
    this.effectiveBomBuilder = effectiveBomBuilder;
    this.effectiveBomVariantHasher = effectiveBomVariantHasher;
    this.contextResolver = contextResolver;
    this.quoteBomStatusService = quoteBomStatusService;
    this.technicalContributions = technicalContributions;
    this.drawingPreparation = drawingPreparation;
    this.repriceBom = repriceBom;
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public QuoteEffectiveBomResponse getEffectiveBom(String oaNo, Long oaFormItemId) {
    QueryContext context = requireContext(oaNo, oaFormItemId);
    return readDraft(context);
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public QuoteEffectiveBomResponse removeDrawingPurchase(String oaNo, Long itemId,
      String sourcePath, String expectedVariantHash) {
    var actor = drawingActors.current();
    if (actor == null || actor.userId() == null || actor.userId() <= 0)
      throw new IllegalArgumentException("请登录后删除计价物料");
    if (oaFormItemMapper.selectForCostingWrite(itemId) == null)
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", "报价产品不存在");
    var context = requireContext(oaNo, itemId);
    var current = readDraft(context);
    if (expectedVariantHash == null || !expectedVariantHash.equals(current.effectiveVariantHash()))
      throw new IllegalArgumentException("计价 BOM 已变化，请刷新后重试");
    if (sourcePath == null || !current.drawingPurchaseReviewPaths().contains(sourcePath))
      throw new IllegalArgumentException("请选择当前计价 BOM 中标为疑似重复的采购行");
    var change = new BusinessChangeLog();
    change.setBizDomain("QUOTE_BOM");
    change.setBizType(DRAWING_PURCHASE_REMOVAL);
    change.setBizId(itemId);
    change.setOaNo(context.oaNo());
    change.setOaFormItemId(itemId);
    change.setFieldName("sourceNodePath");
    change.setFieldLabel("删除计价采购行");
    change.setBeforeValue(drawingPurchaseScope(context, current.sourceBomBatchId()));
    change.setAfterValue(sourcePath);
    change.setChangedBy(actor.userId());
    change.setChangedByName(actor.userName());
    change.setChangeSource("QUOTATION");
    if (businessChanges.insert(change) != 1) throw new IllegalStateException("计价采购行删除记录保存失败");
    var updated = readDraft(context);
    if (!"DRAFT".equals(updated.state()) || updated.nodes().stream().anyMatch(node -> sourcePath.equals(node.sourceNodePath())))
      throw new IllegalStateException("未能更新计价 BOM，请刷新后重试");
    return updated;
  }

  private String drawingPurchaseScope(QueryContext context, String sourceBatch) {
    return context.costPeriodMonth() + "|" + context.organization().priceOrgCode() + "|" + sourceBatch;
  }

  private Set<String> removedDrawingPurchases(QueryContext context, String sourceBatch) {
    if (businessChanges == null) return Set.of();
    return businessChanges.removedDrawingPurchasePaths(context.oaFormItemId(), context.oaNo(),
        context.costPeriodMonth(), context.organization().priceOrgCode(), sourceBatch);
  }

  @Override
  @Transactional(readOnly = true)
  public QuoteEffectiveBomResponse readPreparedBom(String oaNo, Long itemId) {
    var preparation = activePreparation(itemId);
    var context = resolveContext(oaNo, itemId, preparation);
    var snapshot = compressors != null && compressors.candidate(readContext(context))
        ? compressors.snapshot(readContext(context), context.customerKey(), context.packageMethod(), false)
        : findMonthlyU9(context);
    if (snapshot != null && "NOT_FOUND".equals(snapshot.getSyncStatus()) && preparation != null) {
      snapshot = completeBom.existingSnapshot(itemId, context.costPeriodMonth(), context.businessUnit(),
          context.organization().priceOrgCode(), context.customerKey(), context.packageMethod());
      if (snapshot == null) {
        String reason = drawingPreparation.currentBlockReason(itemId, context.costPeriodMonth(),
            context.businessUnit(), context.organization().priceOrgCode());
        if (reason != null) return notPrepared(context, reason);
        snapshot = drawingPreparation.previewSnapshot(itemId, context.costPeriodMonth(), context.businessUnit(),
            context.organization().priceOrgCode(), context.customerKey(), context.packageMethod());
        if (snapshot == null) snapshot = findApprovedDrawingSnapshot(context);
      }
    }
    if (snapshot == null || !("SUCCESS".equals(snapshot.getSyncStatus()) || "DRAFT".equals(snapshot.getSyncStatus()))) {
      return notPrepared(context, "本产品尚无已准备的本次计价 BOM");
    }
    var raw = loadRawSnapshot(context, snapshot, false);
    return evaluateDraft(context, snapshot, Map.of(), raw).response();
  }

  private QuoteEffectiveBomResponse notPrepared(QueryContext context, String reason) {
    var warnings = baseWarnings(context);
    warnings.add(reason);
    return response("NOT_PREPARED", context, null, null, null, null, List.of(), List.of(),
        new QuoteEffectiveBomExclusionSummaryResponse(true, 0, Map.of()), List.of(), warnings);
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  public QuoteMaterialShapeScope materialShapeScope(String oaNo, Long itemId) {
    var context = requireContext(oaNo, itemId);
    var snapshot = findOrPrepareMonthlySnapshot(context);
    if (snapshot == null) throw failure("MONTHLY_BOM_NOT_READY", "本产品月度BOM尚未准备");
    return materialScope(context, snapshot.getId(), loadRawSnapshot(context, snapshot));
  }

  @Override
  // 旧整单入口也会在提交事务中预检。单品资料不可用时交给该产品的任务处理。
  @Transactional(readOnly = true, noRollbackFor = {QuoteEffectiveBomQueryException.class, IllegalArgumentException.class})
  public QuoteMaterialShapeScope previewMaterialChoices(String oaNo, Long itemId) {
    var preparation = activePreparation(itemId);
    var context = resolveContext(oaNo, itemId, preparation);
    var input = readContext(context);
    if (compressors.candidate(input)) {
      // 整机直购已确定没有待选物料。返回空范围，避免将它当作尚未准备 BOM 的产品。
      return new QuoteMaterialShapeScope(context.costPeriodMonth(), context.topProductCode(), null, List.of());
    }
    var source = currentU9.preview(input);
    if (source.status() == CurrentU9BomResult.Status.AVAILABLE) {
      var rows = source.monthlySnapshotId() == null
          ? monthlyDetails.readU9(input, source.syncBatchId(), source.subtreeRootId())
          : monthlyDetails.load(source.monthlySnapshotId());
      return materialScope(context, source.monthlySnapshotId(),
          new RawSnapshot(currentRawRows(context, rows), source.syncBatchId(), List.of(), List.of()));
    }
    if (source.status() != CurrentU9BomResult.Status.NOT_FOUND)
      throw failure("U9_BOM_CHECK_FAILED", firstText(source.message(), "读取 U9 BOM 失败"));
    if (preparation == null) return null;
    var snapshot = completeBom.existingSnapshot(itemId, context.costPeriodMonth(), context.businessUnit(),
        context.organization().priceOrgCode(), context.customerKey(), context.packageMethod());
    if (snapshot == null) snapshot = drawingPreparation.previewSnapshot(itemId, context.costPeriodMonth(),
        context.businessUnit(), context.organization().priceOrgCode(), context.customerKey(), context.packageMethod());
    if (snapshot == null) snapshot = findApprovedDrawingSnapshot(context);
    return snapshot == null ? null : materialScope(context, snapshot.getId(), loadRawSnapshot(context, snapshot, false));
  }

  private QuoteMaterialShapeScope materialScope(QueryContext context, Long snapshotId, RawSnapshot raw) {
    if (!raw.blockIssues().isEmpty()) throw failure("MONTHLY_BOM_NOT_READY", raw.blockIssues().getFirst().message());
    if (raw.rows().isEmpty()) throw failure("MONTHLY_BOM_NOT_READY", "本产品月度BOM明细为空");
    var groups = alternativeGroupResolver.resolve(raw.rows());
    var selections = resolveSelections(context, groups.groups(), Map.of());
    if (!groups.issues().isEmpty()) throw failure("BOM_SCOPE_BLOCKED", groups.issues().getFirst().message());
    if (!selections.issues().isEmpty()) throw failure("BOM_SCOPE_BLOCKED", selections.issues().getFirst().message());
    var selected = alternativeBranchPruner.prune(new BomAlternativePruneRequest(raw.rows(), groups.groups(), selections.selectedMaterialByGroup())).nodes();
    var materials = selected.stream().filter(r -> StringUtils.hasText(r.getMaterialCode()))
        .filter(r -> !QuoteItemOem.COMPRESSOR.equals(r.getSourceType()))
        .filter(r -> !isShapeLessStructureRoot(context, r.getMaterialCode(), List.of(r)))
        .map(r -> new QuoteMaterialShapeScope.Material(
            firstText(r.getPriceOrgCode(), context.organization().priceOrgCode()), r.getMaterialCode(),
            r.getMaterialName(), r.getMaterialSpec(), r.getShapeAttr())).distinct().toList();
    String fingerprint = com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec.sha256(
        snapshotId+"|"+materials+"|"+new java.util.TreeMap<>(selections.selectedMaterialByGroup()));
    // 只检查选中分支上仍能选择的关系，另一分支中隐藏的子组不要求确认。
    var paths = selected.stream().map(BomRawHierarchy::getPath).collect(Collectors.toSet());
    var confirmed = selections.responses().stream()
        .filter(choice -> QuoteBomAlternativeSelection.isManualSource(choice.selectionSource()))
        .map(QuoteEffectiveBomAlternativeResponse::alternativeGroupKey).collect(Collectors.toSet());
    var pending = groups.groups().stream()
        .filter(group -> !confirmed.contains(group.alternativeGroupKey()))
        .filter(group -> group.candidates().stream().anyMatch(c -> c.childType() == BomChildType.ALTERNATIVE))
        .filter(group -> group.candidates().stream().anyMatch(c -> paths.contains(c.path())))
        .map(group -> {
          String standard = group.standardCandidate().materialCode();
          String key = QuoteMaterialShapeScope.Alternative.relationKey(context.costPeriodMonth(),
              context.organization().priceOrgCode(), standard,
              group.candidates().stream().map(c -> c.childType() + ":" + c.materialCode()).toList());
          return new QuoteMaterialShapeScope.Alternative(key, standard);
        }).distinct().toList();
    return new QuoteMaterialShapeScope(context.costPeriodMonth(), context.topProductCode(), fingerprint, materials, pending);
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public QuoteEffectiveBomResponse rebuildPreview(String oaNo, Long oaFormItemId) {
    QueryContext context = requireContext(oaNo, oaFormItemId);
    return readDraft(context);
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @RetryOnConcurrency
  public QuoteEffectiveBomResponse previewAlternative(
      String oaNo,
      Long oaFormItemId,
      String periodMonth,
      String alternativeGroupKey,
      String selectedMaterialCode) {
    QueryContext context = requireContext(oaNo, oaFormItemId);
    String requestedMonth = required(periodMonth, "periodMonth");
    if (!sameText(requestedMonth, context.costPeriodMonth())) {
      throw failure(
          "EFFECTIVE_BOM_PERIOD_MISMATCH",
          "预览月份与当前核算月份不一致，当前月份=" + context.costPeriodMonth());
    }
    QuoteBomMonthlySnapshot snapshot = findOrPrepareMonthlySnapshot(context);
    Map<String, String> overrides =
        Map.of(
            required(alternativeGroupKey, "alternativeGroupKey"),
            required(selectedMaterialCode, "selectedMaterialCode"));
    return evaluateDraft(context, snapshot, overrides).response();
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @RetryOnConcurrency
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=false)
  public QuoteEffectiveBomCostingCandidate prepareCostingCandidate(String oaNo, Long oaFormItemId) {
    return prepareCandidate(requireContext(oaNo, oaFormItemId));
  }

  private QuoteEffectiveBomCostingCandidate prepareCandidate(QueryContext context) {
    QuoteBomMonthlySnapshot snapshot = findOrPrepareMonthlySnapshot(context);
    DraftEvaluation evaluation = evaluateDraft(context, snapshot);
    if (readyForCosting(evaluation)
        && evaluation.response().alternativeSelections().stream()
            .anyMatch(selection -> selection.selectionId() == null)) {
      RawSnapshot rawSnapshot = loadRawSnapshot(context, snapshot);
      BomAlternativeGroupResolution groups =
          alternativeGroupResolver.resolve(rawSnapshot.rows());
      selectionService.synchronize(
          selectionScope(context), groups.groups());
      evaluation = evaluateDraft(context, snapshot);
    }
    if (!"DRAFT".equals(evaluation.response().state())
        || evaluation.variantInput() == null) {
      String detail =
          evaluation.response().blockIssues().isEmpty()
              ? "当前最终BOM尚未就绪"
              : evaluation.response().blockIssues().getFirst().message();
      throw failure("EFFECTIVE_BOM_BLOCKED", detail);
    }
    // 首次从已审批技术树生成报价物料时，按正式核算流程建立记录。查看草稿不执行此步骤。
    if (TechnicalBomPreparationSource.isTechnical(snapshot.getBomSource())
        && activePreparation(context.oaFormItemId()) == null) {
      var prepared = preparations.prepareByOaFormItem(
          context.oaFormItemId(), CostPricingPeriodUtils.currentPricingDate(), context.costPeriodMonth());
      if (!prepared.ready() || !snapshot.getBomSource().equals(prepared.bodyBomSource())) {
        throw failure("EFFECTIVE_BOM_BLOCKED", "本产品的 BOM 来源已变化，请刷新后重新检查");
      }
    }
    return new QuoteEffectiveBomCostingCandidate(
        evaluation.response(),
        evaluation.alternativeSelectionIds(),
        evaluation.variantInput());
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  public QuoteEffectiveBomCostingCandidate prepareRepriceCandidate(
      com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation calculation) {
    var saved = calculation.input(); var bom = saved.context();
    var context = new QueryContext(saved.form().getOaNo(), saved.item().getId(), bom.productCode(),
        bom.costPeriodMonth(), bom.customerKey(), bom.customer().source().name(), bom.customer().warning(),
        bom.packageMethod(), bom.organization(), saved.form().getBusinessUnitType());
    var snapshot = monthlySnapshotMapper.selectById(calculation.bom().getSyncRecordId());
    if (snapshot == null || !"SUCCESS".equals(snapshot.getSyncStatus())
        || !context.costPeriodMonth().equals(snapshot.getCostPeriodMonth())
        || !context.topProductCode().equals(snapshot.getProductCode())
        || !context.organization().priceOrgCode().equals(snapshot.getPriceOrgCode()))
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", "已保存的目标月BOM归属不一致");
    var evaluation = evaluateDraft(context, snapshot);
    if (!"DRAFT".equals(evaluation.response().state()) || evaluation.variantInput() == null)
      throw failure("EFFECTIVE_BOM_BLOCKED", evaluation.response().blockIssues().isEmpty()
          ? "目标月计价BOM尚未就绪" : evaluation.response().blockIssues().getFirst().message());
    return new QuoteEffectiveBomCostingCandidate(evaluation.response(),
        evaluation.alternativeSelectionIds(), evaluation.variantInput());
  }

  private QuoteEffectiveBomResponse draftResponse(
      QueryContext context, QuoteBomMonthlySnapshot snapshot) {
    var raw = snapshot == null ? null : loadRawSnapshot(context, snapshot, snapshot.getId() != null);
    return evaluateDraft(context, snapshot, Map.of(), raw).response();
  }

  private DraftEvaluation evaluateDraft(
      QueryContext context, QuoteBomMonthlySnapshot snapshot) {
    return evaluateDraft(context, snapshot, Map.of());
  }

  private DraftEvaluation evaluateDraft(
      QueryContext context,
      QuoteBomMonthlySnapshot snapshot,
      Map<String, String> selectionOverrides) {
    return evaluateDraft(context, snapshot, selectionOverrides,
        snapshot == null ? null : loadRawSnapshot(context, snapshot));
  }

  /** Caller has resolved source rows; this path never prepares a card, synchronizes selections or saves rows. */
  @Override
  @Transactional(readOnly = true)
  public com.sanhua.marketingcost.service.effectivebom.EffectiveBomPreview previewInput(
      com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext input, List<BomRawHierarchy> rows) {
    var item = oaFormItemMapper.selectById(input.oaFormItemId());
    var form = item == null ? null : oaFormMapper.selectById(item.getOaFormId());
    if (form == null || !Objects.equals(form.getOaNo(), input.oaNo())
        || !Objects.equals(form.getBusinessUnitType(), input.businessUnitType()))
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", "临时BOM不属于当前报价产品");
    var resolved = contextResolver.resolveWithExistingCostPeriod(form, item, input.accountingMonth());
    if (!Objects.equals(resolved.productCode(), input.productCode())
        || !Objects.equals(resolved.organization(), input.organization()))
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", "临时BOM产品或组织已变化");
    var context = new QueryContext(input.oaNo(), input.oaFormItemId(), input.productCode(), input.accountingMonth(),
        resolved.customerKey(), resolved.customer().source().name(), resolved.customer().warning(),
        resolved.packageMethod(), resolved.organization(), input.businessUnitType());
    var snapshot = new QuoteBomMonthlySnapshot();
    snapshot.setBomBatchId(rows.isEmpty() ? "PREVIEW_EMPTY" : required(rows.getFirst().getBuildBatchId(), "BOM来源批次"));
    snapshot.setProductCode(input.productCode()); snapshot.setCostPeriodMonth(input.accountingMonth());
    snapshot.setPriceOrgCode(input.priceOrgCode()); snapshot.setBusinessUnitType(input.businessUnitType());
    snapshot.setBomSource(rows.isEmpty() ? "PREVIEW" : rows.getFirst().getSourceType());
    var evaluated = evaluateDraft(context, snapshot, Map.of(), new RawSnapshot(rows, snapshot.getBomBatchId(), List.of(), List.of()));
    return new com.sanhua.marketingcost.service.effectivebom.EffectiveBomPreview(evaluated.response(), evaluated.variantInput(), rows);
  }

  private DraftEvaluation evaluateDraft(QueryContext context, QuoteBomMonthlySnapshot snapshot,
      Map<String, String> selectionOverrides, RawSnapshot rawSnapshot) {
    List<String> warnings = baseWarnings(context);
    if (snapshot == null) {
      return blockedEvaluation(
          blockedResponse(
              context,
              null,
              List.of(
                  new QuoteEffectiveBomIssueResponse(
                      "MONTHLY_BOM_NOT_READY",
                      context.topProductCode(),
                      null,
                      "系统未能从已有原始BOM生成本次计价BOM，请联系管理员检查数据")),
              warnings));
    }

    if (QuoteItemOem.COMPRESSOR.equals(snapshot.getBomSource())) {
      warnings.add("OEM 压缩机按一件整机取价。");
    }
    warnings.addAll(rawSnapshot.warnings());
    if (!rawSnapshot.blockIssues().isEmpty()) {
      return blockedEvaluation(
          blockedResponse(context, snapshot, rawSnapshot.blockIssues(), warnings));
    }
    if (rawSnapshot.rows().isEmpty()) {
      return blockedEvaluation(
          blockedResponse(
              context,
              snapshot,
              List.of(
                  new QuoteEffectiveBomIssueResponse(
                      "MONTHLY_BOM_SOURCE_MISSING",
                      context.topProductCode(),
                      null,
                      "月度卡片指向的原始BOM层级不存在，来源批次="
                          + display(snapshot.getBomBatchId()))),
              warnings));
    }

    BomAlternativeGroupResolution groupResolution =
        alternativeGroupResolver.resolve(rawSnapshot.rows());
    SelectionSnapshot selections =
        resolveSelections(context, groupResolution.groups(), selectionOverrides);
    List<QuoteEffectiveBomIssueResponse> structureIssues =
        new ArrayList<>(groupResolution.issues().stream().map(this::toIssue).toList());
    structureIssues.addAll(selections.issues());
    if (!structureIssues.isEmpty()) {
      return blockedEvaluation(
          response(
              "BLOCKED",
              context,
              snapshot,
              rawSnapshot.sourceBuildBatchId(),
              null,
              null,
              List.of(),
              selections.responses(),
              new QuoteEffectiveBomExclusionSummaryResponse(true, 0, Map.of()),
              structureIssues,
              warnings));
    }

    List<BomRawHierarchy> selectedRows;
    try {
      selectedRows =
          alternativeBranchPruner
              .prune(
                  new BomAlternativePruneRequest(
                      rawSnapshot.rows(),
                      groupResolution.groups(),
                      selections.selectedMaterialByGroup()))
              .nodes();
    } catch (QuoteBomAlternativeSelectionException exception) {
      return blockedEvaluation(
          response(
              "BLOCKED",
              context,
              snapshot,
              rawSnapshot.sourceBuildBatchId(),
              null,
              null,
              List.of(),
              selections.responses(),
              new QuoteEffectiveBomExclusionSummaryResponse(true, 0, Map.of()),
              List.of(
                  new QuoteEffectiveBomIssueResponse(
                      exception.getCode(), null, null, exception.getMessage())),
              warnings));
    }

    Map<String, EffectiveBomShapeDecision> shapeDecisions =
        resolveShapes(context, selectedRows);
    boolean drawing = "E_DRAWING".equals(rawSnapshot.rows().getFirst().getSourceType());
    EffectiveBomBuildResult built =
        effectiveBomBuilder.build(
            new EffectiveBomBuildRequest(
                quantityBasis.normalize(rawSnapshot.rows()),
                groupResolution.groups(),
                selections.selectedMaterialByGroup(),
                shapeDecisions,
                MAX_DEPTH,
                drawing,
                drawing ? removedDrawingPurchases(context, rawSnapshot.sourceBuildBatchId()) : Set.of()));
    warnings.addAll(built.warnings());

    Map<String, QuoteEffectiveBomAlternativeResponse> selectionByGroup =
        selections.responses().stream()
            .collect(
                Collectors.toMap(
                    QuoteEffectiveBomAlternativeResponse::alternativeGroupKey,
                    Function.identity(),
                    (first, ignored) -> first,
                    LinkedHashMap::new));
    var priceShapeCatalog = shapeCatalog(context);
    var drawingUsage = drawing ? drawingPreparation.drawingUsage(rawSnapshot.rows())
        : Map.<String, QuoteEffectiveBomNodeResponse.DrawingUsage>of();
    var sourceParentPaths = rawSnapshot.rows().stream().map(row -> sourcePathKey(row.getPath()))
        .filter(path -> !path.isEmpty()).map(path -> path.substring(0, Math.max(0, path.lastIndexOf('/'))))
        .collect(Collectors.toSet());
    List<QuoteEffectiveBomNodeResponse> nodes =
        // Classification does not choose a shape: only this quotation's explicit selection does.
        built.nodes().stream()
            .map(node -> {
              boolean hasChildren=sourceParentPaths.contains(sourcePathKey(node.sourceNodePath()));
              return toNode(node, selectionByGroup.get(node.alternativeGroupKey()), priceShapeCatalog,
                  hasChildren, drawing && node.sourceNodePath() != null ? drawingUsage.get(node.sourceNodePath()) : null);
            })
            .toList();
    if (built.blocked()) {
      return blockedEvaluation(
          response(
              "BLOCKED",
              context,
              snapshot,
              rawSnapshot.sourceBuildBatchId(),
              null,
              null,
              nodes,
              selections.responses(),
              exclusionSummary(built.exclusions()),
              built.blockIssues().stream().map(this::toIssue).toList(),
              warnings));
    }
    EffectiveBomVariantInput variant =
        new EffectiveBomVariantInput(
            context.costPeriodMonth(),
            required(snapshot.getBomBatchId(), "sourceBomBatchId"),
            context.organization().priceOrgCode(),
            context.topProductCode(),
            context.packageMethod(),
            selections.selectedMaterialByGroup(),
            built);
    String currentVariantHash = effectiveBomVariantHasher.hash(variant);
    QuoteEffectiveBomResponse response =
        response(
            "DRAFT",
            context,
            snapshot,
            rawSnapshot.sourceBuildBatchId(),
            null,
            currentVariantHash,
            nodes,
            selections.responses(),
            exclusionSummary(built.exclusions()),
            List.of(),
            warnings,
            built.drawingPurchaseReviewPaths());
    return new DraftEvaluation(response, variant, selectionIds(selections.responses()));
  }

  private QueryContext requireContext(String oaNo, Long oaFormItemId) {
    var preparation = activePreparation(oaFormItemId);
    var context = resolveContext(oaNo, oaFormItemId, preparation);
    if (preparation == null && !completeBom.hasLocalBom(readContext(context))) {
      throw failure("EFFECTIVE_BOM_NOT_FOUND", "当前报价产品没有有效的BOM准备记录");
    }
    return context;
  }

  private QuoteBomPreparationRecord activePreparation(Long oaFormItemId) {
    if (oaFormItemId == null || oaFormItemId <= 0) {
      throw new IllegalArgumentException("oaFormItemId不能为空");
    }
    return preparationMapper.selectOne(
            Wrappers.<QuoteBomPreparationRecord>lambdaQuery()
                .eq(QuoteBomPreparationRecord::getOaFormItemId, oaFormItemId)
                .eq(QuoteBomPreparationRecord::getActiveFlag, ACTIVE)
                .orderByDesc(QuoteBomPreparationRecord::getUpdatedAt)
                .orderByDesc(QuoteBomPreparationRecord::getId)
                .last("LIMIT 1"));
  }

  private QueryContext resolveContext(String oaNo, Long oaFormItemId, QuoteBomPreparationRecord preparation) {
    String normalizedOaNo = required(oaNo, "oaNo");
    OaFormItem item = oaFormItemMapper.selectById(oaFormItemId);
    OaForm form =
        item == null || item.getOaFormId() == null
            ? null
            : oaFormMapper.selectById(item.getOaFormId());
    if (item == null
        || form == null
        || (preparation != null && (!Objects.equals(item.getOaFormId(), preparation.getOaFormId())
            || !sameText(normalizedOaNo, preparation.getOaNo())))
        || !sameText(normalizedOaNo, form.getOaNo())) {
      throw failure(
          "EFFECTIVE_BOM_SCOPE_INVALID", "路径OA单号、产品行与BOM准备记录不属于同一报价范围");
    }

    String businessUnit =
        firstText(
            item.getBusinessUnitType(),
            firstText(form.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType()));
    if (businessUnit == null) {
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", "报价产品行缺少业务单元");
    }
    String loginBusinessUnit = trimToNull(BusinessUnitContext.getCurrentBusinessUnitType());
    if (loginBusinessUnit != null
        && !BusinessUnitContext.isAdmin()
        && !sameText(loginBusinessUnit, businessUnit)) {
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", "当前登录业务单元不能访问该报价产品");
    }

    QuoteBomContext bomContext;
    try {
      bomContext =
          contextResolver.resolveWithExistingCostPeriod(
              form, item, pricingPeriods.currentMonth(form.getBusinessUnitType()));
    } catch (QuoteIngestException exception) {
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", exception.getMessage());
    }
    QuoteDataOrganization preparedOrganization;
    try {
      preparedOrganization =
           preparation == null ? bomContext.organization() : MaterialOrganization.normalizeQuoteDataOrganization(
              new QuoteDataOrganization(
                  preparation.getPriceOrgCode(),
                  preparation.getMaterialOrganizationCode()));
    } catch (IllegalArgumentException exception) {
      throw failure("EFFECTIVE_BOM_SCOPE_INVALID", exception.getMessage());
    }
    if (!sameText(
            preparedOrganization.priceOrgCode(), bomContext.organization().priceOrgCode())
        || !sameText(
            preparedOrganization.materialOrganizationCode(),
            bomContext.organization().materialOrganizationCode())) {
      throw failure(
          "EFFECTIVE_BOM_SCOPE_INVALID", "OA解析组织与BOM准备记录组织不一致，已阻断读取");
    }
    // 包装参考和早期无料号的准备记录都不能代替当前报价行决定本体料号。
    String topProductCode = required(bomContext.productCode(), "topProductCode");
    return new QueryContext(
        normalizedOaNo,
        oaFormItemId,
        topProductCode,
        bomContext.costPeriodMonth(),
        bomContext.customerKey(),
        bomContext.customer().source().name(),
        bomContext.customer().warning(),
        bomContext.packageMethod(),
        preparedOrganization,
        businessUnit.trim());
  }

  private QuoteBomReadContext readContext(QueryContext context) {
    var item = oaFormItemMapper.selectById(context.oaFormItemId());
    var now = java.time.LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    return new QuoteBomReadContext(item.getOaFormId(), item.getId(), context.oaNo(), context.costPeriodMonth(),
        context.businessUnit(), context.topProductCode(), item.getProductName(), item.getSpec(), item.getSunlModel(),
        context.organization().priceOrgCode(), context.organization().materialOrganizationCode(), now.toLocalDate(), now);
  }

  private QuoteEffectiveBomResponse readDraft(QueryContext context) {
    try {
      var snapshot=findOrPrepareMonthlySnapshot(context, false);
      var pending = snapshot == null && (compressors == null || !compressors.candidate(readContext(context)))
          ? completeBom.pending(context.oaFormItemId(), context.costPeriodMonth()) : null;
      if (pending!=null) {
        boolean submitted=pending==TechnicalBomPreparationSource.Pending.APPROVAL;
        return blockedResponse(context,null,List.of(new QuoteEffectiveBomIssueResponse(
            submitted ? "TECHNICAL_BOM_WAIT_APPROVAL" : "TECHNICAL_BOM_NOT_SUBMITTED",context.topProductCode(),null,
            submitted ? "技术已提交 BOM，待领导审批通过后核算" : "技术正在补录 BOM，提交并审批通过后可核算")),baseWarnings(context));
      }
      if (snapshot == null && compressors != null) {
        var input = readContext(context);
        if (compressors.candidate(input)) {
          String reason = "请点击“核算本产品”按料号或型号获取 OEM 压缩机整机价格。";
          String code = "OEM_COMPRESSOR_CHECK_REQUIRED";
          try {
            ProductCostingContextResolver.requireOaCostingInputs(oaFormMapper.selectById(input.oaFormId()), oaFormMapper);
          } catch (QuoteIngestException missing) {
            code = "OA_COSTING_INPUT_REQUIRED";
            reason = missing.getMessage();
          }
          return blockedResponse(context, null, List.of(new QuoteEffectiveBomIssueResponse(
              code, null, null, reason)), baseWarnings(context));
        }
      }
      return draftResponse(context,snapshot);
    } catch (QuoteEffectiveBomQueryException failure) {
      if (!"U9_BOM_CHECK_FAILED".equals(failure.getCode())
          && !"DRAWING_VERIFICATION_REQUIRED".equals(failure.getCode())
          && !DrawingHierarchy.ERROR.equals(failure.getCode())) throw failure;
      var issue = new QuoteEffectiveBomIssueResponse(failure.getCode(), context.topProductCode(),
          null, failure.getMessage());
      return blockedResponse(context, null, List.of(issue), baseWarnings(context));
    }
  }

  private QuoteBomMonthlySnapshot findMonthlySnapshot(QueryContext context) {
    var u9 = findMonthlyU9(context);
    if (u9 == null) return null;
    if ("SUCCESS".equals(u9.getSyncStatus()) && Objects.equals(u9.getActiveFlag(), ACTIVE)) return u9;
    return "NOT_FOUND".equals(u9.getSyncStatus()) ? findApprovedDrawingSnapshot(context) : null;
  }

  private QuoteBomMonthlySnapshot findMonthlyU9(QueryContext context) {
    U9MonthlySnapshotIdentity identity = U9MonthlySnapshotIdentity.of(
        context.businessUnit(), context.organization().priceOrgCode(),
        context.organization().materialOrganizationCode(), context.costPeriodMonth(),
        context.topProductCode());
    List<QuoteBomMonthlySnapshot> u9Rows =
        monthlySnapshotMapper.selectList(
            Wrappers.<QuoteBomMonthlySnapshot>lambdaQuery()
                .eq(QuoteBomMonthlySnapshot::getSnapshotIdentityKey, identity.identityKey())
                .eq(QuoteBomMonthlySnapshot::getActiveFlag, ACTIVE)
                .last("LIMIT 1"));
    return u9Rows == null || u9Rows.isEmpty() ? null : u9Rows.getFirst();
  }

  /** 仅在当月 U9 已明确无 BOM 后选择已审核图库。 */
  private QuoteBomMonthlySnapshot findApprovedDrawingSnapshot(QueryContext context) {
    List<QuoteBomMonthlySnapshot> rows =
        monthlySnapshotMapper.selectList(
            Wrappers.<QuoteBomMonthlySnapshot>lambdaQuery()
                .eq(QuoteBomMonthlySnapshot::getCostPeriodMonth, context.costPeriodMonth())
                .eq(QuoteBomMonthlySnapshot::getProductCode, context.topProductCode())
                .eq(QuoteBomMonthlySnapshot::getCustomerCode, context.customerKey())
                .eq(QuoteBomMonthlySnapshot::getPackageMethod, context.packageMethod())
                .eq(
                    QuoteBomMonthlySnapshot::getPriceOrgCode,
                    context.organization().priceOrgCode())
                .isNull(QuoteBomMonthlySnapshot::getSnapshotIdentityKey)
                .notIn(QuoteBomMonthlySnapshot::getBomSource, "TECH_REFERENCE", "TECH_UPLOAD")
                .eq(QuoteBomMonthlySnapshot::getSyncStatus, "SUCCESS")
                .eq(QuoteBomMonthlySnapshot::getActiveFlag, ACTIVE)
                .orderByDesc(QuoteBomMonthlySnapshot::getSyncAt)
                .orderByDesc(QuoteBomMonthlySnapshot::getId)
                .last("LIMIT 1"));
    return rows == null || rows.isEmpty() ? null : rows.getFirst();
  }

  /** 历史报价可能已有原始 BOM，但尚未建立新流程使用的内部月度关系。页面打开或刷新时只为当前 产品补齐这层技术关系，业务无需返回产品列表再次执行 BOM 同步。 */
  private QuoteBomMonthlySnapshot findOrPrepareMonthlySnapshot(QueryContext context) {
    return findOrPrepareMonthlySnapshot(context, true);
  }

  private QuoteBomMonthlySnapshot findOrPrepareMonthlySnapshot(QueryContext context, boolean persistDrawingDraft) {
    if (compressors != null && compressors.candidate(readContext(context))) {
      return compressors.snapshot(readContext(context), context.customerKey(), context.packageMethod(), persistDrawingDraft);
    }
    QuoteBomMonthlySnapshot snapshot = findMonthlySnapshot(context);
    if (snapshot != null && "U9".equals(snapshot.getBomSource())
        && !monthlyDetails.load(snapshot.getId()).isEmpty()) return snapshot;

    // 同月只有可用的 U9 BOM 可直接沿用；选取图库或技术补录前先核实当前料号。
    var checked =
        quoteBomStatusService.checkItemForCostRun(
            context.oaNo(), context.oaFormItemId(), context.costPeriodMonth());
    if (checked != null && "CHECK_FAILED".equals(checked.getBomStatus())) {
      throw failure("U9_BOM_CHECK_FAILED", firstText(checked.getErrorMessage(), "U9 BOM 查询失败，请重查"));
    }
    // 使用本次检查返回的快照，并在同一事务读视图内读取其不可变明细。
    // 并发首次创建的冲突由外层事务重试，不能混用新表头和旧明细读视图。
    if (checked != null
        && checked.getSyncRecordId() != null
        && List.of("SYNCED", "REUSED_CURRENT_MONTH", "MANUAL_ENTERED")
            .contains(checked.getBomStatus())) {
      QuoteBomMonthlySnapshot current = monthlySnapshotMapper.selectById(checked.getSyncRecordId());
      if (current != null
          && "SUCCESS".equals(current.getSyncStatus())
          && (Objects.equals(current.getActiveFlag(), ACTIVE)
              || QuoteItemOem.COMPRESSOR.equals(current.getBomSource())
              && Objects.equals(current.getSourceOaFormItemId(), context.oaFormItemId()))
          && Objects.equals(current.getProductCode(), context.topProductCode())
          && Objects.equals(current.getCostPeriodMonth(), context.costPeriodMonth())
          && Objects.equals(current.getPriceOrgCode(), context.organization().priceOrgCode())) {
        if (QuoteItemOem.COMPRESSOR.equals(current.getBomSource())) return current;
        if (!"U9".equals(current.getBomSource())) snapshot = current;
        else if (!monthlyDetails.load(current.getId()).isEmpty()) return current;
      }
    }
    if (snapshot == null || "U9".equals(snapshot.getBomSource())) snapshot = findMonthlySnapshot(context);
    if (snapshot == null || !"U9".equals(snapshot.getBomSource())) {
      var technical = completeBom.snapshot(context.oaFormItemId(), context.costPeriodMonth(), context.businessUnit(),
          context.organization().priceOrgCode(), context.customerKey(), context.packageMethod());
      if (technical != null) return technical;
      if (snapshot != null && TechnicalBomPreparationSource.isTechnical(snapshot.getBomSource())) return null;
    }
    if (snapshot != null && "U9".equals(snapshot.getBomSource())) {
      if (!monthlyDetails.load(snapshot.getId()).isEmpty()) return snapshot;
      snapshot = null;
    }
    if (snapshot == null && (checked == null || !"NO_BOM".equals(checked.getBomStatus()))) return null;
    // 只有本单草稿时也要检查当前 PDF，不能在预览或正式组树时回退到错误版本。
    var blocked = drawingPreparation.currentBlockReason(context.oaFormItemId(), context.costPeriodMonth(),
        context.businessUnit(), context.organization().priceOrgCode());
    if (DrawingHierarchy.isError(blocked)) throw failure(DrawingHierarchy.ERROR, blocked);
    if (blocked != null) {
      if (snapshot == null) return null;
      throw failure("DRAWING_VERIFICATION_REQUIRED", blocked);
    }
    var revised = drawingSnapshot(context, persistDrawingDraft);
    return revised != null ? revised : snapshot;
  }

  private QuoteBomMonthlySnapshot drawingSnapshot(QueryContext context, boolean persist) {
    return persist
        ? drawingPreparation.snapshot(context.oaFormItemId(), context.costPeriodMonth(), context.businessUnit(),
            context.organization().priceOrgCode(), context.customerKey(), context.packageMethod())
        : drawingPreparation.previewSnapshot(context.oaFormItemId(), context.costPeriodMonth(), context.businessUnit(),
            context.organization().priceOrgCode(), context.customerKey(), context.packageMethod());
  }

  private RawSnapshot loadRawSnapshot(QueryContext context, QuoteBomMonthlySnapshot snapshot) {
    return loadRawSnapshot(context, snapshot, true);
  }

  private RawSnapshot loadRawSnapshot(QueryContext context, QuoteBomMonthlySnapshot snapshot, boolean captureDetails) {
    List<BomRawHierarchy> frozenRows = monthlyDetails.load(snapshot.getId());
    if (frozenRows.isEmpty()) {
      var selectedDrawing = repriceBom.drawingHierarchy(snapshot);
      if (selectedDrawing != null) {
        if (captureDetails) monthlyDetails.save(snapshot.getId(), selectedDrawing);
        frozenRows = selectedDrawing;
      }
    }
    if (!frozenRows.isEmpty()) {
      if (snapshot.getBomBatchId() != null && snapshot.getBomBatchId().startsWith(ApprovedElectronicBomRawSnapshotPublisher.BATCH_PREFIX)
          && frozenRows.stream().anyMatch(ApprovedElectronicBomRawSnapshotPublisher::needsPricingUnit))
        drawingPreparation.restorePricingUnits(snapshot.getBomBatchId(), frozenRows);
      return new RawSnapshot(
          currentRawRows(context, frozenRows),
          snapshot.getBomBatchId(), List.of(), List.of());
    }
    String batchId = trimToNull(snapshot.getBomBatchId());
    if (batchId == null) {
      return new RawSnapshot(
          List.of(), null, List.of("月度卡片缺少原始BOM来源批次"), List.of());
    }
    LocalDate periodStart = YearMonth.parse(context.costPeriodMonth()).atDay(1);
    LocalDate synchronizedDate =
        snapshot.getSyncAt() == null ? null : snapshot.getSyncAt().toLocalDate();
    // 数据库时区可能落后于上海业务时区：上海已进入新核算月时，DB NOW() 仍可能是上月。
    // 月度卡片读取口径不能早于核算月首日，否则会误过滤本月首日生效的电子图库 BOM。
    LocalDate asOfDate = synchronizedDate == null || synchronizedDate.isBefore(periodStart)
        ? periodStart : synchronizedDate;
    List<BomRawHierarchy> candidates = "DRAFT".equals(snapshot.getSyncStatus())
        ? drawingPreparation.rows(snapshot) : rawHierarchyMapper.selectList(
            Wrappers.<BomRawHierarchy>lambdaQuery()
                .eq(BomRawHierarchy::getPriceOrgCode, context.organization().priceOrgCode())
                .eq(BomRawHierarchy::getTopProductCode, context.topProductCode())
                .eq(
                    BomRawHierarchy::getBomPurpose,
                    firstText(snapshot.getBomPurpose(), DEFAULT_BOM_PURPOSE))
                .and(
                    wrapper ->
                        wrapper
                            .eq(BomRawHierarchy::getBuildBatchId, batchId)
                            .or()
                            .eq(BomRawHierarchy::getSourceImportBatchId, batchId))
                .and(
                    wrapper ->
                        wrapper
                            .isNull(BomRawHierarchy::getEffectiveFrom)
                            .or()
                            .le(BomRawHierarchy::getEffectiveFrom, asOfDate))
                .and(
                    wrapper ->
                        wrapper
                            .isNull(BomRawHierarchy::getEffectiveTo)
                            .or()
                            .ge(BomRawHierarchy::getEffectiveTo, asOfDate))
                .orderByAsc(BomRawHierarchy::getLevel)
                .orderByAsc(BomRawHierarchy::getPath)
                .orderByAsc(BomRawHierarchy::getSortSeq)
                .orderByAsc(BomRawHierarchy::getId));
    if (candidates == null || candidates.isEmpty()) {
      return new RawSnapshot(List.of(), batchId, List.of(), List.of());
    }

    List<String> warnings = new ArrayList<>();
    List<BomRawHierarchy> exact =
        candidates.stream().filter(row -> sameText(batchId, row.getBuildBatchId())).toList();
    List<BomRawHierarchy> selected = exact;
    String sourceBuildBatchId = batchId;
    if (exact.isEmpty()) {
      sourceBuildBatchId = latestSourceBuildBatchId(candidates);
      String selectedBatch = sourceBuildBatchId;
      selected =
          candidates.stream()
              .filter(row -> sameText(selectedBatch, row.getBuildBatchId()))
              .toList();
      warnings.add(
          "月度卡片保存的是U9导入批次，已定位到对应层级构建批次="
              + display(sourceBuildBatchId));
    }
    if (batchId.startsWith(ApprovedElectronicBomRawSnapshotPublisher.BATCH_PREFIX)
        && selected.stream().anyMatch(ApprovedElectronicBomRawSnapshotPublisher::needsPricingUnit))
      drawingPreparation.restorePricingUnits(batchId, selected);
    List<BomRawHierarchy> pruned =
        BomEffectiveTreePruner.prune(selected, context.topProductCode());
    // 板换产品必须先完成“220采购件 -> 210同料号制造BOM”的既有跨组织展开，
    // 再进入替代料选择、形态解析和最终计价BOM构建；否则六步工作台会把该节点误当采购叶子截断。
    PlateCommercialMakeBomExpansionService.ExpansionResult expansion =
        crossOrganizationExpansionService.expand(
            pruned,
            context.topProductCode(),
            asOfDate,
            firstText(snapshot.getBomPurpose(), DEFAULT_BOM_PURPOSE),
            "U9",
            context.organization());
    if (expansion.hasGaps()) {
      List<QuoteEffectiveBomIssueResponse> issues =
          expansion.gaps().stream()
              .map(
                  gap ->
                      new QuoteEffectiveBomIssueResponse(
                          "CROSS_ORG_BOM_EXPANSION_FAILED", null, null, gap))
              .toList();
      return new RawSnapshot(
          expansion.rows(), sourceBuildBatchId, warnings, issues);
    }
    if (captureDetails && "SUCCESS".equals(snapshot.getSyncStatus()) && !expansion.rows().isEmpty()) {
      monthlyDetails.save(snapshot.getId(), expansion.rows());
    }
    return new RawSnapshot(
        currentRawRows(context, expansion.rows()),
        sourceBuildBatchId, warnings, List.of());
  }

  private List<BomRawHierarchy> currentRawRows(QueryContext context, List<BomRawHierarchy> rows) {
    if (rows.size() == 1 && QuoteItemOem.COMPRESSOR.equals(rows.getFirst().getSourceType())) return rows;
    boolean drawing = rows.stream().anyMatch(row -> "E_DRAWING".equals(row.getSourceType())
        || com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.purchaseNumber(
            row.getMaterialCode(), row.getMaterialSpec()) != null);
    var selected = drawing ? drawingPreparation.projectCostingRows(rows,
        context.organization().materialOrganizationCode(), CostPricingPeriodUtils.currentPricingDate()) : rows;
    return technicalContributions.merge(context.oaFormItemId(), context.costPeriodMonth(), selected);
  }

  private SelectionSnapshot resolveSelections(
      QueryContext context, List<BomAlternativeGroup> groups) {
    return resolveSelections(context, groups, Map.of());
  }

  private SelectionSnapshot resolveSelections(
      QueryContext context,
      List<BomAlternativeGroup> groups,
      Map<String, String> selectionOverrides) {
    QuoteBomAlternativeSelectionScope scope = selectionScope(context);
    Map<String, String> selected = new LinkedHashMap<>();
    List<QuoteEffectiveBomAlternativeResponse> responses = new ArrayList<>();
    List<QuoteEffectiveBomIssueResponse> issues = new ArrayList<>();
    Map<String, String> overrides =
        selectionOverrides == null ? Map.of() : selectionOverrides;
    Set<String> groupKeys =
        groups.stream().map(BomAlternativeGroup::alternativeGroupKey).collect(Collectors.toSet());
    for (String overrideGroupKey : overrides.keySet()) {
      if (!groupKeys.contains(overrideGroupKey)) {
        throw failure(
            "ALT_GROUP_NOT_FOUND",
            "当前月度原始BOM中不存在待预览的标准/替代组=" + display(overrideGroupKey));
      }
    }
    for (BomAlternativeGroup group : groups) {
      QuoteBomAlternativeSelection current =
          selectionRepository.findCurrent(scope, group.alternativeGroupKey());
      String standard = group.standardCandidate().materialCode();
      String overrideMaterial = trimToNull(overrides.get(group.alternativeGroupKey()));
      if (overrideMaterial != null
          && group.candidates().stream()
              .noneMatch(candidate -> sameText(candidate.materialCode(), overrideMaterial))) {
        throw failure(
            "ALT_CANDIDATE_INVALID",
            "料号"
                + display(overrideMaterial)
                + "不是当前标准/替代组的有效候选");
      }
      boolean currentExists = current != null;
      boolean usable =
          currentExists
              && QuoteBomAlternativeSelection.STATUS_ACTIVE.equals(current.getSelectionStatus())
              && group.candidates().stream()
                  .anyMatch(
                      candidate -> sameText(candidate.materialCode(), current.getSelectedMaterialCode()));
      String selectedMaterial =
          overrideMaterial != null
              ? overrideMaterial
              : currentExists ? current.getSelectedMaterialCode() : standard;
      if (overrideMaterial == null && currentExists && !usable) {
        issues.add(
            new QuoteEffectiveBomIssueResponse(
                "ALT_SOURCE_STALE",
                current.getSelectedMaterialCode(),
                current.getParentPath(),
                "当前已保存的标准/替代选择已不属于月度原始BOM候选，请先刷新替代选择"));
      }
      selected.put(group.alternativeGroupKey(), selectedMaterial);
      String childType =
          group.candidates().stream()
              .filter(candidate -> sameText(candidate.materialCode(), selectedMaterial))
              .map(candidate -> candidate.childType().name())
              .findFirst()
              .orElse(null);
      responses.add(
          new QuoteEffectiveBomAlternativeResponse(
              group.alternativeGroupKey(),
              standard,
              selectedMaterial,
              childType,
              overrideMaterial != null
                  ? "UNSAVED_PREVIEW"
                  : currentExists ? current.getSelectionSource() : "AUTO_STANDARD_PREVIEW",
              currentExists ? current.getSelectionVersion() : null,
              overrideMaterial == null && currentExists ? current.getId() : null,
              overrideMaterial == null && currentExists));
    }
    return new SelectionSnapshot(
        Map.copyOf(selected), List.copyOf(responses), List.copyOf(issues));
  }

  private Map<String, EffectiveBomShapeDecision> resolveShapes(
      QueryContext context, List<BomRawHierarchy> selectedRows) {
    Map<String, List<BomRawHierarchy>> rowsByMaterial = new LinkedHashMap<>();
    for (BomRawHierarchy row : selectedRows) {
      String materialCode = trimToNull(row.getMaterialCode());
      if (materialCode != null) {
        rowsByMaterial.computeIfAbsent(materialCode, ignored -> new ArrayList<>()).add(row);
      }
    }
    Map<String, EffectiveBomShapeDecision> decisions = new LinkedHashMap<>();
    Map<String, String> sourceShapeByMaterial = new LinkedHashMap<>();
    List<MaterialQuoteShapeRequest> requests = new ArrayList<>();
    for (Map.Entry<String, List<BomRawHierarchy>> entry : rowsByMaterial.entrySet()) {
      String materialCode = entry.getKey();
      if (QuoteItemOem.COMPRESSOR.equals(entry.getValue().getFirst().getSourceType())) {
        decisions.put(materialCode, EffectiveBomShapeDecision.u9(materialCode, "采购件", QuoteMaterialShape.PURCHASE));
        continue;
      }
      if (isShapeLessStructureRoot(context, materialCode, entry.getValue())) {
        decisions.put(materialCode, EffectiveBomShapeDecision.structureRoot(materialCode));
        continue;
      }
      Set<String> sourceShapes =
          entry.getValue().stream()
              .map(BomRawHierarchy::getShapeAttr)
              .map(QuoteEffectiveBomApplicationServiceImpl::normalizedText)
              .collect(Collectors.toCollection(LinkedHashSet::new));
      if (sourceShapes.size() > 1) {
        decisions.put(
            materialCode,
            EffectiveBomShapeDecision.blocked(
                materialCode, "同一原始BOM中该料号存在多个形态属性，不能任选"));
        continue;
      }
      String sourceShape = entry.getValue().getFirst().getShapeAttr();
      sourceShapeByMaterial.put(materialCode, sourceShape);
      String materialOrganizationCode =
          resolveNodeMaterialOrganization(
              context.organization().materialOrganizationCode(), entry.getValue());
      if (materialOrganizationCode == null) {
        decisions.put(
            materialCode,
            EffectiveBomShapeDecision.blocked(
                materialCode, "同一原始BOM中该料号跨多个组织出现，不能任选形态规则"));
        continue;
      }
      requests.add(
          new MaterialQuoteShapeRequest(
              materialOrganizationCode,
              materialCode,
              context.costPeriodMonth(),
              sourceShape));
    }

    Map<String, MaterialQuoteShapeResolution> resolutions;
    try {
      resolutions = materialShapeResolver.resolveAll(requests);
    } catch (RuntimeException exception) {
      String reason =
          "形态批量解析失败: "
              + firstText(exception.getMessage(), exception.getClass().getSimpleName());
      sourceShapeByMaterial.keySet().forEach(
          materialCode ->
              decisions.put(
                  materialCode,
                  EffectiveBomShapeDecision.blocked(materialCode, reason)));
      return Map.copyOf(decisions);
    }

    List<MaterialQuoteShapeResolution> supplierInputs =
        resolutions.values().stream()
            .filter(Objects::nonNull)
            .filter(resolution -> resolution.source() == MaterialQuoteShapeSource.SUPPLIER_RATIO)
            .toList();
    Map<String, SupplierRatioResolution> supplierResolutions;
    try {
      supplierResolutions = supplierRatioShapeResolver.resolveAll(supplierInputs);
    } catch (RuntimeException exception) {
      supplierResolutions = Map.of();
      String reason =
          "供货比例形态批量解析失败: "
              + firstText(exception.getMessage(), exception.getClass().getSimpleName());
      supplierInputs.forEach(
          resolution ->
              decisions.put(
                  resolution.materialCode(),
                  EffectiveBomShapeDecision.blocked(resolution.materialCode(), reason)));
    }

    for (String materialCode : sourceShapeByMaterial.keySet()) {
      if (decisions.containsKey(materialCode)) {
        continue;
      }
      MaterialQuoteShapeResolution resolution = resolutions.get(materialCode);
      if (resolution == null) {
        decisions.put(
            materialCode,
            EffectiveBomShapeDecision.blocked(materialCode, "形态解析服务未返回结果"));
      } else if (resolution.source() == MaterialQuoteShapeSource.SUPPLIER_RATIO) {
        SupplierRatioResolution supplier = supplierResolutions.get(materialCode);
        decisions.put(
            materialCode,
            supplier == null
                ? EffectiveBomShapeDecision.blocked(
                    materialCode, "供货比例形态解析服务未返回结果")
                : EffectiveBomShapeDecision.from(
                    supplier, sourceShapeByMaterial.get(materialCode)));
      } else {
        decisions.put(materialCode, EffectiveBomShapeDecision.from(resolution));
      }
    }
    if (quoteShapeInputs == null) return Map.copyOf(decisions);
    var organizations = new LinkedHashMap<String,String>();
    for (var request : requests) organizations.put(request.materialCode(),
        com.sanhua.marketingcost.enums.MaterialOrganization.fromCode(request.materialOrgCode()).getPriceOrgCode());
    // A supplier fallback deliberately omits actions for the untouched default. An explicit
    // quotation shape must still receive the matched material policy's conditional child rules.
    var policyActions = new LinkedHashMap<String,String>();
    resolutions.forEach((code,resolution) -> {
      if (resolution != null && resolution.actionConfigJson() != null)
        policyActions.put(code,resolution.actionConfigJson());
    });
    return quoteShapeInputs.apply(context.businessUnit(),context.costPeriodMonth(),context.oaFormItemId(),
        decisions,organizations,policyActions);
  }

  private static boolean isShapeLessStructureRoot(
      QueryContext context,
      String materialCode,
      List<BomRawHierarchy> rows) {
    return context != null
        && sameText(context.topProductCode(), materialCode)
        && rows != null
        && !rows.isEmpty()
        && rows.stream().allMatch(row -> Integer.valueOf(0).equals(row.getLevel()))
        && rows.stream().allMatch(row -> !StringUtils.hasText(row.getShapeAttr()));
  }

  private static String resolveNodeMaterialOrganization(
      String fallbackOrganizationCode, List<BomRawHierarchy> rows) {
    Set<String> organizations =
        rows.stream()
            .map(BomRawHierarchy::getPriceOrgCode)
            .map(QuoteEffectiveBomApplicationServiceImpl::trimToNull)
            .filter(Objects::nonNull)
            .map(MaterialOrganization::fromPriceOrgCode)
            .map(MaterialOrganization::getCode)
            .collect(Collectors.toCollection(LinkedHashSet::new));
    if (organizations.isEmpty()) {
      return fallbackOrganizationCode;
    }
    return organizations.size() == 1 ? organizations.iterator().next() : null;
  }

  private QuoteEffectiveBomResponse blockedResponse(
      QueryContext context,
      QuoteBomMonthlySnapshot snapshot,
      List<QuoteEffectiveBomIssueResponse> issues,
      List<String> warnings) {
    return response(
        "BLOCKED",
        context,
        snapshot,
        snapshot == null ? null : trimToNull(snapshot.getBomBatchId()),
        null,
        null,
        List.of(),
        List.of(),
        new QuoteEffectiveBomExclusionSummaryResponse(true, 0, Map.of()),
        issues,
        warnings);
  }

  private QuoteEffectiveBomResponse response(
      String state,
      QueryContext context,
      QuoteBomMonthlySnapshot snapshot,
      String sourceBomBatchId,
      String buildBatchId,
      String variantHash,
      List<QuoteEffectiveBomNodeResponse> nodes,
      List<QuoteEffectiveBomAlternativeResponse> selections,
      QuoteEffectiveBomExclusionSummaryResponse exclusions,
      List<QuoteEffectiveBomIssueResponse> issues,
      List<String> warnings) {
    return response(state, context, snapshot, sourceBomBatchId, buildBatchId, variantHash, nodes, selections,
        exclusions, issues, warnings, Set.of());
  }

  private QuoteEffectiveBomResponse response(
      String state, QueryContext context, QuoteBomMonthlySnapshot snapshot, String sourceBomBatchId,
      String buildBatchId, String variantHash, List<QuoteEffectiveBomNodeResponse> nodes,
      List<QuoteEffectiveBomAlternativeResponse> selections, QuoteEffectiveBomExclusionSummaryResponse exclusions,
      List<QuoteEffectiveBomIssueResponse> issues, List<String> warnings, Set<String> drawingPurchaseReviewPaths) {
    return new QuoteEffectiveBomResponse(
        state,
        context.oaNo(),
        context.oaFormItemId(),
        context.costPeriodMonth(),
        context.topProductCode(),
        context.customerKey(),
        context.customerKeySource(),
        context.packageMethod(),
        context.organization().priceOrgCode(),
        context.organization().materialOrganizationCode(),
        snapshot == null ? null : snapshot.getId(),
        sourceBomBatchId,
        buildBatchId,
        variantHash,
        snapshot == null ? null : snapshot.getSourceOaFormItemId(),
        nodes,
        selections,
        exclusions,
        issues,
        distinctWarnings(warnings),
        drawingPurchaseReviewPaths, netWeights.notes(context.businessUnit(), nodes));
  }

  private com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs.Catalog shapeCatalog(QueryContext context) {
    return quoteShapeInputs == null
        ? new com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs.Catalog(List.of(),List.of())
        : quoteShapeInputs.read(context.businessUnit(),context.costPeriodMonth(),context.oaFormItemId());
  }

  private QuoteEffectiveBomNodeResponse toNode(
      EffectiveBomNodeDraft node, QuoteEffectiveBomAlternativeResponse selection,
      com.sanhua.marketingcost.service.materialshape.QuoteMaterialShapeInputs.Catalog catalog,
      boolean sourceHasChildren, QuoteEffectiveBomNodeResponse.DrawingUsage drawingUsage) {
    var choice = catalog.choice(node.priceOrgCode(),node.materialCode());
    return new QuoteEffectiveBomNodeResponse(
        node.nodeKey(),
        node.parentNodeKey(),
        node.nodeLevel(),
        node.sortSeq(),
        node.nodePath(),
        node.materialCode(),
        node.materialName(),
        node.materialSpec(),
        node.qtyPerParent(),
        node.qtyPerTop(),
        node.sourceMaterialShape(),
        node.effectiveMaterialShape() == null ? null : node.effectiveMaterialShape().name(),
        node.shapeResolutionSource() == null ? null : node.shapeResolutionSource().name(),
        node.shapePolicyId(),
        node.shapePolicyFingerprint(),
        node.selectedSupplierRatioId(),
        node.selectedSupplierCode(),
        node.selectedSupplierName(),
        node.selectedSupplyRatio(),
        node.alternativeGroupKey(),
        node.alternativeChildType(),
        selection == null ? null : selection.selectionId(),
        selection == null ? null : selection.selectionSource(),
        node.sourceBomType(),
        node.sourceBomBatchId(),
        node.sourceHierarchyId(),
        node.sourceNodePath(),
        node.priceOrgCode(),
        catalog.multiple(node.priceOrgCode(),node.materialCode())
            && node.shapeResolutionSource()!=MaterialQuoteShapeSource.STRUCTURE_ROOT,
        catalog.shapes(node.priceOrgCode(),node.materialCode()).stream().sorted().toList(),
        choice==null ? 0 : choice.version(),sourceHasChildren, drawingUsage);
  }

  private static String sourcePathKey(String path) {
    return path==null ? "" : path.trim().replaceAll("^/+|/+$","");
  }

  private QuoteEffectiveBomIssueResponse toIssue(EffectiveBomBlockIssue issue) {
    return new QuoteEffectiveBomIssueResponse(
        issue.issueCode(), issue.materialCode(), issue.sourcePath(), issue.message());
  }

  private QuoteEffectiveBomIssueResponse toIssue(BomAlternativeGroupIssue issue) {
    return new QuoteEffectiveBomIssueResponse(
        issue.code(), issue.candidateMaterialCode(), issue.parentPath(), issue.message());
  }

  private QuoteEffectiveBomExclusionSummaryResponse exclusionSummary(
      List<EffectiveBomExclusion> exclusions) {
    Map<String, Integer> reasons = new LinkedHashMap<>();
    int total = 0;
    for (EffectiveBomExclusion exclusion : exclusions) {
      total += exclusion.excludedNodeCount();
      reasons.merge(exclusion.reasonCode(), exclusion.excludedNodeCount(), Integer::sum);
    }
    return new QuoteEffectiveBomExclusionSummaryResponse(true, total, reasons);
  }

  private List<String> baseWarnings(QueryContext context) {
    List<String> warnings = new ArrayList<>();
    if (StringUtils.hasText(context.customerWarning())) {
      warnings.add(context.customerWarning().trim());
    }
    return warnings;
  }

  private static boolean readyForCosting(DraftEvaluation evaluation) {
    return evaluation != null
        && "DRAFT".equals(evaluation.response().state())
        && evaluation.variantInput() != null;
  }

  private static QuoteBomAlternativeSelectionScope selectionScope(
      QueryContext context) {
    return new QuoteBomAlternativeSelectionScope(
        context.oaNo(),
        context.oaFormItemId(),
        context.topProductCode(),
        context.costPeriodMonth(),
        context.organization().priceOrgCode(),
        context.businessUnit());
  }

  private static String latestSourceBuildBatchId(List<BomRawHierarchy> rows) {
    return rows.stream()
        .filter(row -> StringUtils.hasText(row.getBuildBatchId()))
        .max(
            Comparator.comparing(
                    BomRawHierarchy::getBuiltAt,
                    Comparator.nullsFirst(Comparator.naturalOrder()))
                .thenComparing(
                    BomRawHierarchy::getBuildBatchId,
                    Comparator.nullsFirst(Comparator.naturalOrder())))
        .map(BomRawHierarchy::getBuildBatchId)
        .orElse(null);
  }

  private static List<String> distinctWarnings(List<String> warnings) {
    if (warnings == null || warnings.isEmpty()) {
      return List.of();
    }
    return warnings.stream().filter(StringUtils::hasText).map(String::trim).distinct().toList();
  }

  private static String required(String value, String field) {
    if (!StringUtils.hasText(value)) {
      throw new IllegalArgumentException(field + "不能为空");
    }
    return value.trim();
  }

  private static String firstText(String first, String second) {
    String value = trimToNull(first);
    return value == null ? trimToNull(second) : value;
  }

  private static String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }

  private static boolean sameText(String first, String second) {
    return Objects.equals(normalizedText(first), normalizedText(second));
  }

  private static String normalizedText(String value) {
    return StringUtils.hasText(value) ? value.trim().toUpperCase(Locale.ROOT) : null;
  }

  private static String display(Object value) {
    return value == null || value.toString().isBlank() ? "（空）" : value.toString().trim();
  }

  private static QuoteEffectiveBomQueryException failure(String code, String message) {
    return new QuoteEffectiveBomQueryException(code, message);
  }

  private static DraftEvaluation blockedEvaluation(
      QuoteEffectiveBomResponse response) {
    return new DraftEvaluation(response, null, Map.of());
  }

  private static Map<String, Long> selectionIds(
      List<QuoteEffectiveBomAlternativeResponse> selections) {
    Map<String, Long> result = new LinkedHashMap<>();
    for (QuoteEffectiveBomAlternativeResponse selection
        : selections == null
            ? List.<QuoteEffectiveBomAlternativeResponse>of()
            : selections) {
      if (StringUtils.hasText(selection.alternativeGroupKey())
          && selection.selectionId() != null) {
        result.put(selection.alternativeGroupKey().trim(), selection.selectionId());
      }
    }
    return Map.copyOf(result);
  }

  private record QueryContext(
      String oaNo,
      Long oaFormItemId,
      String topProductCode,
      String costPeriodMonth,
      String customerKey,
      String customerKeySource,
      String customerWarning,
      String packageMethod,
      QuoteDataOrganization organization,
      String businessUnit) {}

  private record RawSnapshot(
      List<BomRawHierarchy> rows,
      String sourceBuildBatchId,
      List<String> warnings,
      List<QuoteEffectiveBomIssueResponse> blockIssues) {}

  private record SelectionSnapshot(
      Map<String, String> selectedMaterialByGroup,
      List<QuoteEffectiveBomAlternativeResponse> responses,
      List<QuoteEffectiveBomIssueResponse> issues) {}

  private record DraftEvaluation(
      QuoteEffectiveBomResponse response,
      EffectiveBomVariantInput variantInput,
      Map<String, Long> alternativeSelectionIds) {}
}
