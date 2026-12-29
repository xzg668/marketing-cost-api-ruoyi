package com.sanhua.marketingcost.service.electronicdrawing;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomNodeResponse.DrawingUsage;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomMonthlySnapshot;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.entity.QuoteBomSupplementVersion;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.QuoteBomMonthlySnapshotMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementVersionMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomService.DraftChange;
import com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher;
import com.sanhua.marketingcost.service.quotebom.ApprovedElectronicBomRawSnapshotPublisher.PublicationContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataCostingSources;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataDrawingSnapshot;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataVersionContentCodec;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** U9 明确无 BOM 时，提供本报价组树草稿或原产品已提交资料的报价范围内快照。 */
@Service
public class ElectronicDrawingPreparationSource {
  private static final String PREFIX = "ED_DRAFT:";
  private final TechnicalDataCostingSources technicalSources;
  private final TechnicalDataVersionContentCodec content;
  private final OaMessageCodec json;
  private final ElectronicDrawingSourceNodeRepository sourceNodes;
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final QuoteBomSupplementVersionMapper versions;
  private final QuoteBomMonthlySnapshotMapper snapshots;
  private final ApprovedElectronicBomRawSnapshotPublisher converter;
  private final DrawingVerificationService verifications;
  private final MaterialMasterRawMapper materials;
  private final OaFormItemMapper items;
  private final ElectronicDrawingHybridBomService hybrid;
  @org.springframework.beans.factory.annotation.Autowired
  private ElectronicDrawingU9UsageMapper usage;

  public ElectronicDrawingPreparationSource(
      ElectronicDrawingWorkflowContextPort contexts,
      QuoteBomSupplementVersionMapper versions,
      QuoteBomMonthlySnapshotMapper snapshots,
      ApprovedElectronicBomRawSnapshotPublisher converter,
      TechnicalDataCostingSources technicalSources,
      TechnicalDataVersionContentCodec content,
      OaMessageCodec json,
      ElectronicDrawingSourceNodeRepository sourceNodes,
      DrawingVerificationService verifications,
      MaterialMasterRawMapper materials,
      OaFormItemMapper items,
      ElectronicDrawingHybridBomService hybrid) {
    this.verifications = verifications;
    this.technicalSources = technicalSources;
    this.content = content;
    this.json = json;
    this.sourceNodes = sourceNodes;
    this.contexts = contexts;
    this.versions = versions;
    this.snapshots = snapshots;
    this.converter = converter;
    this.materials = materials;
    this.items = items;
    this.hybrid = hybrid;
  }

  /** 已有月度快照可直接查看；主动核算产生的新核验未完成时，禁止退回旧快照。 */
  public String currentBlockReason(Long itemId, String month, String businessUnit, String org) {
    var context = contexts.load(itemId, businessUnit, org, month);
    var current = verifications.current(context).orElse(null);
    // 月度快照不能覆盖当前任务的核验失败或未完成状态。
    if (current == null) return null;
    if (DrawingHierarchy.ERROR.equals(current.getErrorCode())) return current.getErrorMessage();
    if (!"RECEIVED".equals(current.getTaskState()))
      return "WAIT_REVIEW".equals(current.getTaskState()) ? "最新图库明细待确认，请先完成图库核对"
          : "本次图库核验尚未完成，请查看取图结果后继续";
    var source = context.sourceVersionId() == null ? null : versions.selectById(context.sourceVersionId());
    if (source == null || !Objects.equals(source.getDrawingResultId(), current.getCurrentResultId())
        || !Objects.equals(current.getConsumedResultId(), current.getCurrentResultId()))
      return "最新图库明细已接收，等待处理明细变化及对应补录资料";
    if (!context.published() && (!ElectronicDrawingWorkflowStage.COMPOSED.equals(context.workflowStage())
        || hybrid.draftChange(context) == DraftChange.MATERIAL_MATCH))
      return "最新图库明细尚未形成完整 BOM，请处理变化节点的料号或补录资料";
    return null;
  }

  @Transactional
  public QuoteBomMonthlySnapshot snapshot(
      Long itemId,
      String month,
      String businessUnit,
      String org,
      String customer,
      String packageMethod) {
    return composedSnapshot(itemId, month, businessUnit, org, customer, packageMethod, true);
  }

  public QuoteBomMonthlySnapshot previewSnapshot(
      Long itemId, String month, String businessUnit, String org, String customer, String packageMethod) {
    return composedSnapshot(itemId, month, businessUnit, org, customer, packageMethod, false);
  }

  private QuoteBomMonthlySnapshot composedSnapshot(
      Long itemId, String month, String businessUnit, String org, String customer, String packageMethod,
      boolean persist) {
    var context = contexts.load(itemId, businessUnit, org, month);
    var draft = draft(context);
    if (draft == null) return null;
    if (persist && draft.projected() != null)
      throw new IllegalStateException("图库制造件的下级已更新，请重新核算本产品");
    String batch = draft.batch();
    if (persist) items.selectForCostingWrite(itemId);
    var existing =
        snapshots.selectList(
            Wrappers.<QuoteBomMonthlySnapshot>lambdaQuery()
                .eq(QuoteBomMonthlySnapshot::getSourceOaFormItemId, itemId)
                .eq(QuoteBomMonthlySnapshot::getCostPeriodMonth, month)
                .eq(QuoteBomMonthlySnapshot::getPriceOrgCode, org)
                .eq(QuoteBomMonthlySnapshot::getSyncStatus, "DRAFT")
                .eq(QuoteBomMonthlySnapshot::getActiveFlag, 1)
                .likeRight(QuoteBomMonthlySnapshot::getBomBatchId, PREFIX)
                .orderByAsc(QuoteBomMonthlySnapshot::getId)
                .last(persist ? "FOR UPDATE" : ""));
    var current = existing.stream().filter(row -> batch.equals(row.getBomBatchId())
        && draft.fingerprint().equals(row.getStructureFingerprint())).findFirst();
    if (persist) {
      var retired = existing.stream().filter(row -> current.orElse(null) != row)
          .map(QuoteBomMonthlySnapshot::getId).toList();
      if (!retired.isEmpty()) {
        snapshots.update(null, Wrappers.<QuoteBomMonthlySnapshot>lambdaUpdate()
            .in(QuoteBomMonthlySnapshot::getId, retired)
            .set(QuoteBomMonthlySnapshot::getActiveFlag, 0));
      }
    }
    if (current.isPresent()) return current.get();
    var result = new QuoteBomMonthlySnapshot();
    result.setProductCode(context.quoteProductCode());
    result.setPriceOrgCode(org);
    result.setBusinessUnitType(businessUnit);
    result.setMaterialOrganizationCode(context.materialOrgCode());
    result.setCustomerCode(customer);
    result.setPackageMethod(packageMethod);
    result.setCostPeriodMonth(month);
    result.setBomSource(draft.version().getBomSource());
    result.setBomPurpose("主制造");
    result.setBomVersion("ED-" + context.sourceVersionId());
    result.setSyncType("TECH_PREPARATION");
    result.setSyncStatus("DRAFT");
    result.setSyncAt(LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE));
    result.setSyncBy("系统");
    result.setSourceOaNo(context.oaNo());
    result.setSourceOaFormItemId(itemId);
    result.setBomBatchId(batch);
    result.setStructureFingerprint(draft.fingerprint());
    result.setLineCount(draftRows(context, draft).size());
    result.setActiveFlag(1);
    if (persist) snapshots.insert(result);
    return result;
  }

  public void restorePricingUnits(String batch, List<BomRawHierarchy> rows) {
    converter.restorePricingUnits(batch, rows);
  }

  /** Resolve only the current costing projection. The approved drawing stays frozen. */
  public List<BomRawHierarchy> projectCostingRows(
      List<BomRawHierarchy> rows, String organization, LocalDate pricingDate) {
    var resolved = resolvePurchaseMaterials(rows, organization);
    var currentNodes = DrawingPurchaseUsage.currentNodes(usage, resolved.stream().map(BomRawHierarchy::getSourceLineKey).toList());
    var occurrences = resolved.stream().map(row -> drawingOccurrence(row, currentNodes))
        .filter(Objects::nonNull).distinct().toList();
    if (occurrences.isEmpty()) return resolved;
    // 金丝卷的已有规则允许没有最新档案的冻结料号，继续按其原发料关系处理。
    var reels = usage.reelUsage(occurrences, pricingDate).stream().collect(
        java.util.stream.Collectors.toMap(ElectronicDrawingU9UsageMapper.ReelUsage::nodeId,
            ElectronicDrawingU9UsageMapper.ReelUsage::quantity));
    var nodes = usage.drawingRows(occurrences.stream().map(o -> o.nodeId()).toList()).stream()
        .collect(java.util.stream.Collectors.toMap(node -> node.getId(), node -> node));
    var parents = occurrences.stream().collect(java.util.stream.Collectors.groupingBy(
        ElectronicDrawingU9UsageMapper.DrawingOccurrence::priceOrg,
        java.util.stream.Collectors.mapping(ElectronicDrawingU9UsageMapper.DrawingOccurrence::parentCode,
            java.util.stream.Collectors.toSet())));
    var byOrg = new LinkedHashMap<String, java.util.Map<String, List<ElectronicDrawingU9UsageMapper.DirectIssue>>>();
    parents.forEach((org, codes) -> byOrg.put(org, DrawingPurchaseUsage.issues(usage, codes, org, organization, pricingDate)));
    var projectedRows = new java.util.ArrayList<BomRawHierarchy>();
    for (var row : resolved) {
      var occurrence = drawingOccurrence(row, currentNodes);
      if (occurrence == null) {
        projectedRows.add(row);
        continue;
      }
      var match = DrawingPurchaseUsage.match(nodes.get(occurrence.nodeId()), row.getMaterialCode(),
          byOrg.get(occurrence.priceOrg()).get(row.getParentCode()));
      var actual = match == null ? reels.get(occurrence.nodeId()) : match.actual();
      if (actual == null) {
        projectedRows.add(row);
        continue;
      }
      var projected = new BomRawHierarchy();
      org.springframework.beans.BeanUtils.copyProperties(row, projected);
      if (match != null) {
        projected.setMaterialCode(match.issue().materialCode());
        projected.setMaterialSpec(match.issue().specification());
        projected.setFrozenPricingUnit(match.issue().unit());
      }
      var perParent = actual.setScale(16, RoundingMode.HALF_UP);
      projected.setQtyPerParent(perParent);
      projected.setQtyPerTop(row.getQtyPerTop().multiply(perParent)
          .divide(row.getQtyPerParent(), 16, RoundingMode.HALF_UP));
      projectedRows.add(projected);
    }
    return List.copyOf(projectedRows);
  }

  /** 树上拆出图库件数和单件用量。使用已经算好的计价行，不再次取价或换算。 */
  public Map<String, DrawingUsage> drawingUsage(List<BomRawHierarchy> rows) {
    var currentNodes = DrawingPurchaseUsage.currentNodes(usage, rows.stream().map(BomRawHierarchy::getSourceLineKey).toList());
    Map<Long, BomRawHierarchy> byId = new LinkedHashMap<>();
    for (var row : rows) {
      if (DrawingPurchaseUsage.unit(row.getFrozenPricingUnit()) == null)
        continue;
      var occurrence = drawingOccurrence(row, currentNodes);
      if (occurrence != null) byId.put(occurrence.nodeId(), row);
    }
    if (byId.isEmpty()) return Map.of();
    var result = new LinkedHashMap<String, DrawingUsage>();
    for (var node : usage.drawingRows(byId.keySet())) {
      if (node.getQuantityUnit() != null || node.getQty() == null || node.getQty().signum() <= 0) continue;
      var row = byId.get(node.getId());
      var perPiece = row.getQtyPerParent().divide(node.getQty(), 16, RoundingMode.HALF_UP);
      result.put(row.getPath(), new DrawingUsage(node.getQty(), perPiece, row.getFrozenPricingUnit()));
    }
    return result;
  }

  private static ElectronicDrawingU9UsageMapper.DrawingOccurrence drawingOccurrence(
      BomRawHierarchy row, Map<Long, Map<String, Long>> currentNodes) {
    String key = row.getSourceLineKey();
    String path = row.getPath();
    if (key == null || !key.startsWith("E_DRAWING|") || path == null
        || !"采购件".equals(row.getShapeAttr()) || !Integer.valueOf(1).equals(row.getIsLeaf())
        || row.getParentCode() == null || row.getPriceOrgCode() == null
        || row.getQtyPerParent() == null || row.getQtyPerParent().signum() <= 0 || row.getQtyPerTop() == null) {
      return null;
    }
    Long id = DrawingPurchaseUsage.nodeId(currentNodes, key, path);
    if (id == null) return null;
    return new ElectronicDrawingU9UsageMapper.DrawingOccurrence(id,
        row.getParentCode(), row.getMaterialCode(), row.getPriceOrgCode());
  }

  public List<BomRawHierarchy> resolvePurchaseMaterials(List<BomRawHierarchy> rows, String organization) {
    var numbers = new LinkedHashSet<String>();
    for (var row : rows) {
      String number = declaredPurchase(row);
      if (number != null) numbers.add(number);
    }
    if (numbers.isEmpty()) return rows;

    var catalog = materials.selectDrawingRecipeCandidates(numbers, organization);
    var matches = new LinkedHashMap<String, MaterialMasterRaw>();
    for (String number : numbers) {
      var candidates = catalog.stream().filter(row -> ElectronicDrawingRecipe.matches(row, number)).toList();
      var byCode = candidates.stream().filter(row -> number.equalsIgnoreCase(row.getMaterialCode())).toList();
      var selected = byCode.isEmpty() ? candidates : byCode;
      if (selected.stream().map(MaterialMasterRaw::getMaterialCode).distinct().count() == 1) {
        matches.put(number, selected.getFirst());
      }
    }
    if (matches.isEmpty()) return rows;
    return rows.stream().map(row -> {
      var matched = matches.get(declaredPurchase(row));
      if (matched == null) return row;
      var projected = new BomRawHierarchy();
      org.springframework.beans.BeanUtils.copyProperties(row, projected);
      projected.setMaterialCode(matched.getMaterialCode());
      projected.setMaterialSpec(org.springframework.util.StringUtils.hasText(matched.getMaterialSpec())
          ? matched.getMaterialSpec() : declaredPurchase(row));
      return projected;
    }).toList();
  }

  private static String declaredPurchase(BomRawHierarchy row) {
    if (!ElectronicDrawingBomScope.DRAWING_NODE.equals(TechnicalBomPreparationSource.costingSourceCategory(row))
        || !"采购件".equals(row.getShapeAttr()) || !Integer.valueOf(1).equals(row.getIsLeaf())) return null;
    return ElectronicDrawingSupplyMode.purchaseNumber(row.getMaterialCode(), row.getMaterialSpec());
  }

  public List<BomRawHierarchy> rows(QuoteBomMonthlySnapshot snapshot) {
    if (snapshot.getBomBatchId().startsWith("ED_SHARED:")) {
      var shared =
          technicalSources.sharedDrawing(
              snapshot.getSourceOaFormItemId(), snapshot.getCostPeriodMonth());
      if (shared == null) throw new IllegalStateException("原批准图库来源已变化，请重新检查");
      var original =
          sharedContext(shared, snapshot.getBusinessUnitType(), snapshot.getPriceOrgCode());
      String batch = sharedBatch(shared, original);
      if (!Objects.equals(batch, snapshot.getBomBatchId())
          || !Objects.equals(
              versions.selectById(original.sourceVersionId()).getCompositionFingerprint(),
              snapshot.getStructureFingerprint())) {
        throw new IllegalStateException("原批准图库组树已变化，请重新检查");
      }
      return converter.preview(
          new PublicationContext(
              original.sourceVersionId(),
              snapshot.getProductCode(),
              null,
              snapshot.getPriceOrgCode(),
              snapshot.getBusinessUnitType(),
              snapshot.getCostPeriodMonth()),
          batch);
    }
    var context =
        contexts.load(
            snapshot.getSourceOaFormItemId(),
            snapshot.getBusinessUnitType(),
            snapshot.getPriceOrgCode(),
            snapshot.getCostPeriodMonth());
    var draft = draft(context);
    if (draft == null || !Objects.equals(draft.batch(), snapshot.getBomBatchId())
        || !Objects.equals(draft.fingerprint(), snapshot.getStructureFingerprint())) {
      throw new IllegalStateException("电子图库草稿已变化，请重新检查 BOM");
    }
    return draftRows(context, draft);
  }

  /** Uses the original scoped conversion without allocating a draft monthly snapshot. */
  public record PreviewRows(List<BomRawHierarchy> rows,
      List<ElectronicDrawingHybridBomAssembler.PreviewIssue> issues,
      List<com.sanhua.marketingcost.entity.QuoteBomSupplementDetail> details,
      java.util.Set<Long> deferredRawParents) {
    public PreviewRows(List<BomRawHierarchy> rows,List<ElectronicDrawingHybridBomAssembler.PreviewIssue> issues,
        List<com.sanhua.marketingcost.entity.QuoteBomSupplementDetail> details) {
      this(rows, issues, details, java.util.Set.of());
    }
    public PreviewRows(List<BomRawHierarchy> rows,List<ElectronicDrawingHybridBomAssembler.PreviewIssue> issues) {
      this(rows,issues,List.of());
    }
  }

  /** 只读本次报价可见的零件图号，不采用月度快照，也不读取别人的制造件草稿。 */
  public List<QuoteBomSupplementDetail> componentDetails(Long itemId, String month, String businessUnit, String org) {
    var context = contexts.load(itemId, businessUnit, org, month);
    if (composed(context)) {
      requireVersion(context, context.published());
      return converter.previewDetails(context.sourceVersionId());
    }
    if (context.sourceVersionId() != null) return hybrid.preview(context, List.of()).details();
    var shared = technicalSources.sharedDrawing(itemId, month);
    if (shared == null) return List.of();
    return converter.previewDetails(sharedContext(shared, businessUnit, org).sourceVersionId());
  }

  private boolean composed(ElectronicDrawingWorkContext context) {
    return context.published() || ElectronicDrawingWorkflowStage.COMPOSED.equals(context.workflowStage())
        && hybrid.draftChange(context) == DraftChange.NONE;
  }

  public PreviewRows previewRows(Long itemId, String month, String businessUnit, String org) {
    return previewRows(itemId,month,businessUnit,org,null);
  }

  public PreviewRows previewRows(Long itemId,String month,String businessUnit,String org,
      List<ElectronicDrawingHybridBomAssembler.ManufacturingRawNode> manufacturing) {
    return previewRows(contexts.load(itemId,businessUnit,org,month),manufacturing,null);
  }

  /** A visible saved input can fill an uncomposed tree. Composed and published trees retain their own details. */
  public PreviewRows previewSavedManufacturing(Long itemId,String month,String businessUnit,String org,
      java.util.function.Function<ElectronicDrawingWorkContext,List<ElectronicDrawingHybridBomAssembler.ManufacturingRawNode>> savedInputs) {
    return previewRows(contexts.load(itemId,businessUnit,org,month),null,savedInputs);
  }

  private PreviewRows previewRows(ElectronicDrawingWorkContext context,
      List<ElectronicDrawingHybridBomAssembler.ManufacturingRawNode> manufacturing,
      java.util.function.Function<ElectronicDrawingWorkContext,List<ElectronicDrawingHybridBomAssembler.ManufacturingRawNode>> savedInputs) {
    // 退回修改仅预览本次输入。已发布资料继续供无输入的查询使用，保存由制造件服务另建修订。
    if (context.published() && manufacturing != null) requireVersion(context, true);
    if (manufacturing == null && composed(context)) {
      requireVersion(context, context.published());
      return new PreviewRows(preview(context, "ED_PREVIEW:" + context.sourceVersionId()),List.of());
    }
    if (context.sourceVersionId()!=null) {
      if (savedInputs != null) {
        try {
          manufacturing = savedInputs.apply(context);
        } catch (ElectronicDrawingHybridBomException error) {
          if (!ElectronicDrawingHybridBomException.MAPPING_INCOMPLETE.equals(error.code())) throw error;
          var issue = new ElectronicDrawingHybridBomAssembler.PreviewIssue(null, null, error.code(),
              error.getMessage() + "。请在「BOM补录」核实当前图库的制造件关系");
          return new PreviewRows(List.of(), List.of(issue));
        }
      }
      var partial=hybrid.preview(context,manufacturing==null?List.of():manufacturing);
      var rows=partial.details().isEmpty()?List.<BomRawHierarchy>of():converter.preview(publication(context),
          "ED_PREVIEW:" + context.sourceVersionId(), partial.details());
      // 组树器已校验所有传入原料的父节点身份。计价母件有缺口时，同分支已填的兄弟件也会暂时退出预览。
      var deferred = new java.util.HashSet<Long>();
      if (manufacturing != null && !rows.isEmpty() && !partial.issues().isEmpty()) {
        for (var raw : manufacturing) deferred.add(raw.parentSourceNodeId());
        for (var detail : partial.details()) deferred.remove(detail.getSourceElectronicNodeId());
      }
      return new PreviewRows(rows, partial.issues(), partial.details(), java.util.Set.copyOf(deferred));
    }
    var shared = technicalSources.sharedDrawing(context.oaFormItemId(), context.accountingMonth());
    if (shared == null) return new PreviewRows(List.of(),List.of());
    var original = sharedContext(shared, context.businessUnitType(), context.priceOrgCode());
    return new PreviewRows(preview(original, sharedBatch(shared, original)),List.of());
  }

  /** 财务归类完成后接续本单已组好的图库；图号取已确认来源，客户图号允许未填写。 */
  public String composedDrawingNo(Long itemId, String month, String businessUnit, String org) {
    var context = contexts.load(itemId, businessUnit, org, month);
    if (!ElectronicDrawingWorkflowStage.COMPOSED.equals(context.workflowStage())) return null;
    return requireVersion(context, true).getElectronicDrawingNo();
  }

  private ElectronicDrawingWorkContext sharedContext(
      TechnicalDataCostingSources.Source shared, String businessUnit, String org) {
    var original =
        contexts.load(
            shared.product().getOaFormItemId(),
            businessUnit,
            org,
            shared.product().getAccountingMonth());
    var frozen = content.drawingBom(shared.version());
    if (frozen == null || !Objects.equals(original.sourceVersionId(), frozen.sourceVersionId())) {
      throw new IllegalStateException("电子图库来源版本已更新，请重新检查本次报价资料");
    }
    var actual =
        TechnicalDataDrawingSnapshot.from(
            original,
            versions.selectById(original.sourceVersionId()),
            sourceNodes.findByVersionId(original.sourceVersionId()));
    if (!json.dataFingerprint(frozen).equals(json.dataFingerprint(actual))) {
      throw new IllegalStateException("原图库节点与批准快照不一致，请重新检查来源及受影响资料");
    }
    requireVersion(original, true); // 允许复用已发布版本，仍严格核验原产品和组织身份。
    return original;
  }

  private String sharedBatch(
      TechnicalDataCostingSources.Source shared, ElectronicDrawingWorkContext original) {
    String fingerprint =
        versions.selectById(original.sourceVersionId()).getCompositionFingerprint();
    return "ED_SHARED:"
        + shared.version().getId()
        + ":"
        + original.sourceVersionId()
        + ":"
        + fingerprint.substring(0, Math.min(24, fingerprint.length()));
  }

  private record Draft(QuoteBomSupplementVersion version, String fingerprint,
      List<QuoteBomSupplementDetail> projected) {
    String batch() {
      // 沿用核算链 64 字符批次契约，读取时还要核验完整指纹。
      return PREFIX + version.getId() + ":" + fingerprint.substring(0, Math.min(32, fingerprint.length()));
    }
  }

  /** 旧草稿只变更了下级来源时，可预览当前整树，不复用旧批次或提前写月度卡片。 */
  private Draft draft(ElectronicDrawingWorkContext context) {
    if (!ElectronicDrawingWorkflowStage.COMPOSED.equals(context.workflowStage()) || context.published()) return null;
    var change = hybrid.draftChange(context);
    if (change == DraftChange.MATERIAL_MATCH) return null;
    var version = requireVersion(context, false);
    if (change != DraftChange.U9_CHILDREN) return new Draft(version, version.getCompositionFingerprint(), null);
    var preview = hybrid.preview(context, List.of());
    if (!preview.issues().isEmpty()) throw new IllegalStateException(preview.issues().getFirst().message());
    return new Draft(version, preview.fingerprint(), preview.details());
  }

  private List<BomRawHierarchy> draftRows(ElectronicDrawingWorkContext context, Draft draft) {
    if (draft.projected() == null) return preview(context, draft.batch());
    return converter.preview(publication(context), draft.batch(), draft.projected());
  }

  private QuoteBomSupplementVersion requireVersion(
      ElectronicDrawingWorkContext context, boolean allowApproved) {
    var version =
        context.sourceVersionId() == null ? null : versions.selectById(context.sourceVersionId());
    if (version == null
        || !context.active()
        || !Objects.equals(version.getPreparationId(), context.preparationId())
        || !Objects.equals(version.getPeriodMonth(), context.accountingMonth())
        || !Objects.equals(version.getQuoteProductCode(), context.quoteProductCode())
        || !Objects.equals(version.getMaterialOrgCode(), context.materialOrgCode())
        || !("DRAFT".equals(version.getVersionStatus())
            || allowApproved && "APPROVED".equals(version.getVersionStatus()))
        || !Objects.equals(version.getActiveFlag(), 1)
        || version.getCompositionFingerprint() == null
        || version.getCompositionFingerprint().isBlank()) {
      throw new IllegalStateException("电子图库版本与原报价产品、月份、组织或可用状态不一致");
    }
    return version;
  }

  private List<BomRawHierarchy> preview(ElectronicDrawingWorkContext context, String batch) {
    return converter.preview(publication(context), batch);
  }

  private PublicationContext publication(ElectronicDrawingWorkContext context) {
    return new PublicationContext(context.sourceVersionId(), context.quoteProductCode(), context.temporaryProductKey(),
        context.priceOrgCode(), context.businessUnitType(), context.accountingMonth());
  }
}
