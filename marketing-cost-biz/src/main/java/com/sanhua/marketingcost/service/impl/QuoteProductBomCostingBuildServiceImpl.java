package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.QuoteDataOrganization;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomCostingBuildResponse;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.BomCostingRowSourceRef;
import com.sanhua.marketingcost.entity.BomCostingRowSubRef;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.entity.QuoteBomPreparationRecord;
import com.sanhua.marketingcost.entity.QuoteBomStatus;
import com.sanhua.marketingcost.entity.QuoteEffectiveBomNode;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import com.sanhua.marketingcost.mapper.BomCostingRowMapper;
import com.sanhua.marketingcost.mapper.BomCostingRowSourceRefMapper;
import com.sanhua.marketingcost.mapper.BomCostingRowSubRefMapper;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper;
import com.sanhua.marketingcost.mapper.QuoteBomStatusMapper;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.BomByproductCostRuleQueryService;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceProblem;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationBomPricing;
import com.sanhua.marketingcost.service.technicaldata.OemCompressorPricing;
import com.sanhua.marketingcost.service.BomSettlementRuleQueryService;
import com.sanhua.marketingcost.service.QuoteProductBomCostingBuildService;
import com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomRepository;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.settlement.BomByproductSettlementAdapter;
import com.sanhua.marketingcost.service.materialshape.OutsourceScrapIssue;
import com.sanhua.marketingcost.service.materialshape.QuotationMaterialShapeGap;
import com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult;
import com.sanhua.marketingcost.service.settlement.BomScrapMappingGap;
import com.sanhua.marketingcost.service.settlement.BomSettlementBuildRequest;
import com.sanhua.marketingcost.service.settlement.BomSettlementNode;
import com.sanhua.marketingcost.service.settlement.BomSettlementRowBuildEngine;
import com.sanhua.marketingcost.service.settlement.BomSettlementRowBuildResult;
import com.sanhua.marketingcost.service.settlement.BomSettlementSourceRef;
import com.sanhua.marketingcost.service.settlement.BomSettlementSourceRefCandidate;
import com.sanhua.marketingcost.service.settlement.BomSettlementSubRefCandidate;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class QuoteProductBomCostingBuildServiceImpl
    implements QuoteProductBomCostingBuildService {

  private static final String PREPARATION_READY = "READY";
  private static final String PRODUCT_TYPE_NON_BARE = "NON_BARE";
  private static final String SOURCE_EFFECTIVE_BOM = "EFFECTIVE_BOM";
  private static final String SOURCE_ELECTRONIC_DRAWING = "E_DRAWING";
  private static final int ACTIVE = 1;

  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.costing.QuoteItemOemStore quoteItemOem;
  private final BomSettlementRuleQueryService settlementRuleQueryService;
  private final BomByproductCostRuleQueryService byproductRuleQueryService;
  private final BomByproductSettlementAdapter byproductSettlementAdapter;
  private final BomSettlementRowBuildEngine buildEngine;
  private final QuoteBomPreparationRecordMapper preparationRecordMapper;
  private final QuoteBomStatusMapper statusMapper;
  private final BomCostingRowMapper costingRowMapper;
  private final BomCostingRowSourceRefMapper sourceRefMapper;
  private final BomCostingRowSubRefMapper subRefMapper;
  private final OaFormItemMapper oaFormItemMapper;
  private final QuoteEffectiveBomRepository effectiveBomRepository;
  private final BomRawHierarchyMapper rawHierarchyMapper;
  private final MonthlyBomSnapshotDetailService monthlyDetails;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs manufacturingInputs;
  private final com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationBomPricing monthlyPricing;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource completeBom;
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingPreparationSource drawingPreparation;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.materialshape.OutsourceScrapPreparation outsourceScrap;

  public QuoteProductBomCostingBuildServiceImpl(
      BomSettlementRuleQueryService settlementRuleQueryService,
      BomByproductCostRuleQueryService byproductRuleQueryService,
      BomByproductSettlementAdapter byproductSettlementAdapter,
      BomSettlementRowBuildEngine buildEngine,
      QuoteBomPreparationRecordMapper preparationRecordMapper,
      QuoteBomStatusMapper statusMapper,
      BomCostingRowMapper costingRowMapper,
      BomCostingRowSourceRefMapper sourceRefMapper,
      BomCostingRowSubRefMapper subRefMapper,
      OaFormItemMapper oaFormItemMapper,
      QuoteEffectiveBomRepository effectiveBomRepository,
      BomRawHierarchyMapper rawHierarchyMapper,
      MonthlyBomSnapshotDetailService monthlyDetails,
      com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs manufacturingInputs,
      com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationBomPricing monthlyPricing,
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomPreparationSource completeBom,
      com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingPreparationSource drawingPreparation) {
    this.completeBom = completeBom;
    this.drawingPreparation = drawingPreparation;
    this.settlementRuleQueryService = settlementRuleQueryService;
    this.byproductRuleQueryService = byproductRuleQueryService;
    this.byproductSettlementAdapter = byproductSettlementAdapter;
    this.buildEngine = buildEngine;
    this.preparationRecordMapper = preparationRecordMapper;
    this.statusMapper = statusMapper;
    this.costingRowMapper = costingRowMapper;
    this.sourceRefMapper = sourceRefMapper;
    this.subRefMapper = subRefMapper;
    this.oaFormItemMapper = oaFormItemMapper;
    this.effectiveBomRepository = effectiveBomRepository;
    this.rawHierarchyMapper = rawHierarchyMapper;
    this.monthlyDetails = monthlyDetails;
    this.manufacturingInputs = manufacturingInputs;
    this.monthlyPricing = monthlyPricing;
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  @com.sanhua.marketingcost.service.reprice.QuotationWrite(holdUntilCompletion=true)
  public QuoteBomCostingBuildResponse buildFromEffectiveBom(
      Long oaFormItemId, String effectiveBuildBatchId) {
    BuildPlan plan = planFromEffectiveBom(oaFormItemId, effectiveBuildBatchId);
    cleanupExisting(plan.record(), plan.periodMonth());
    Map<String, Long> costingRowIdByPath = new HashMap<>();
    int rowsWritten = writeBuiltRows(plan.rows().rows(), costingRowIdByPath);
    aliasCostingRowIds(plan.rows().pathAliases(), costingRowIdByPath);
    writeBuiltSubRefs(plan.subRefs(), costingRowIdByPath);
    SourceRefWriteResult sourceRefs = writeBuiltSourceRefs(plan.sourceRefs(), costingRowIdByPath);
    updateBuildBatch(plan.record(), plan.buildBatchId(), plan.periodMonth());
    return response(
        plan.record(), plan.buildBatchId(), rowsWritten, sourceRefs.sourceRefsWritten(),
        countSubtreeRequired(plan.rows().rows()), sourceRefs.sourceTypeCounts(),
        plan.warnings(), plan.periodMonth());
  }

  @Override
  @Transactional(readOnly = true)
  public Preview previewFromEffectiveBom(
      Long oaFormItemId, String effectiveBuildBatchId) {
    var plan = planFromEffectiveBom(oaFormItemId, effectiveBuildBatchId);
    return plan.preview();
  }

  @Override
  @Transactional(readOnly = true, noRollbackFor = {IllegalArgumentException.class, IllegalStateException.class})
  public Preview previewInput(com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext context,
      com.sanhua.marketingcost.service.effectivebom.EffectiveBomPreview bom,
      Map<String,com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.Input> manufacturing) {
    if (bom.variant() == null || bom.variant().buildResult().blocked())
      throw new QuoteIngestException("当前BOM尚未完成结算检查");
    var record = new QuoteBomPreparationRecord();
    record.setOaNo(context.oaNo()); record.setOaFormId(context.oaFormId()); record.setOaFormItemId(context.oaFormItemId());
    record.setQuoteProductCode(context.productCode()); record.setSourceTopProductCode(context.productCode());
    record.setProductType(PRODUCT_TYPE_NON_BARE); record.setPriceOrgCode(context.priceOrgCode());
    record.setMaterialOrganizationCode(context.materialOrganizationCode()); record.setCostPeriodMonth(context.accountingMonth());
    record.setPreparationStatus(PREPARATION_READY);
    String build = "PREVIEW:" + bom.response().effectiveVariantHash().substring(0, 48);
    var nodes = com.sanhua.marketingcost.service.effectivebom.EffectiveBomNodes.project(
        new com.sanhua.marketingcost.service.effectivebom.QuoteEffectiveBomPersistenceRequest(null, null, Map.of(), bom.variant()),
        bom.response().effectiveVariantHash(), build, context.scanAt());
    var lines = effectiveLines(record, nodes, bom.sourceRows());
    var plan = applyRules(record, YearMonth.parse(context.accountingMonth()).atDay(1), context.accountingMonth(),
        lines, build, nodes.stream().filter(node -> node.getMaterialUnit() != null && !node.getMaterialUnit().isBlank())
            .collect(java.util.stream.Collectors.toMap(QuoteEffectiveBomNode::getNodePath, QuoteEffectiveBomNode::getMaterialUnit)),
        YearMonth.parse(context.accountingMonth()).atDay(1).atStartOfDay(),
        java.util.Objects.requireNonNull(manufacturing));
    return plan.preview();
  }

  @Override
  @Transactional(readOnly = true)
  public Preview previewForReprice(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation input,
      String build) {
    var plan = planForReprice(input, build);
    return plan.preview();
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  public void buildForReprice(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation input,
      String build) {
    var plan = planForReprice(input, build);
    cleanupExisting(plan.record(), plan.periodMonth(), input.repriceNo());
    var ids = new HashMap<String, Long>();
    writeBuiltRows(plan.rows().rows(), ids);
    aliasCostingRowIds(plan.rows().pathAliases(), ids);
    writeBuiltSubRefs(plan.subRefs(), ids);
    writeBuiltSourceRefs(plan.sourceRefs(), ids);
  }

  private BuildPlan planForReprice(com.sanhua.marketingcost.service.reprice.MonthlyRepriceCalculation input,
      String build) {
    var saved = input.input(); var context = saved.context();
    var record = new QuoteBomPreparationRecord();
    record.setOaNo(saved.form().getOaNo()); record.setOaFormId(saved.form().getId());
    record.setOaFormItemId(saved.item().getId()); record.setQuoteProductCode(context.productCode());
    record.setSourceTopProductCode(context.productCode()); record.setProductType(PRODUCT_TYPE_NON_BARE);
    record.setPriceOrgCode(context.organization().priceOrgCode());
    record.setMaterialOrganizationCode(context.organization().materialOrganizationCode());
    record.setCostPeriodMonth(context.costPeriodMonth()); record.setPreparationStatus(PREPARATION_READY);
    var nodes = effectiveBomRepository.findNodesByBuildBatchId(build);
    if (nodes == null || nodes.isEmpty()) throw new QuoteIngestException("目标月有效BOM不存在");
    validateEffectiveNodes(record, build, context.costPeriodMonth(), nodes);
    var lines = effectiveLines(record, nodes, input.bom().getSyncRecordId());
    var plan = applyRules(record, input.priceAsOfTime().toLocalDate(), context.costPeriodMonth(), lines, build,
        nodes.stream().filter(n -> n.getMaterialUnit() != null && !n.getMaterialUnit().isBlank())
            .collect(java.util.stream.Collectors.toMap(QuoteEffectiveBomNode::getNodePath, QuoteEffectiveBomNode::getMaterialUnit)), input.priceAsOfTime());
    // 月度调价不经过报价工作台，仍须在写入调价明细前阻断缺少回收依据的产品。
    if (!plan.outsourceScrapIssues().isEmpty()) {
      throw new QuotationMaterialShapeGap(plan.outsourceScrapIssues().getFirst());
    }
    if (!plan.missingScrapMappings().isEmpty()) {
      throw new QuoteIngestException(plan.missingScrapMappings().getFirst().message());
    }
    plan.rows().rows().forEach(row -> row.setCalculationScope(input.repriceNo()));
    return plan;
  }

  private BuildPlan planFromEffectiveBom(Long oaFormItemId, String effectiveBuildBatchId) {
    if (oaFormItemId == null) {
      throw new QuoteIngestException("报价产品行 ID 不能为空");
    }
    String buildBatchId = trimToNull(effectiveBuildBatchId);
    if (buildBatchId == null) {
      throw new QuoteIngestException("最终有效BOM构建编号不能为空");
    }
    if (effectiveBomRepository == null) {
      throw new IllegalStateException("最终有效BOM仓储未配置");
    }
    List<QuoteEffectiveBomNode> nodes =
        effectiveBomRepository.findNodesByBuildBatchId(buildBatchId);
    if (nodes == null || nodes.isEmpty()) {
      throw new QuoteIngestException("最终有效BOM不存在: " + buildBatchId);
    }
    // 准备记录按“产品 + 月份”隔离，不能按更新时间选中另一个月份后改写其月份。
    String periodMonth =
        requiredText(nodes.getFirst().getCostPeriodMonth(), "最终有效BOM核算月份");
    QuoteBomPreparationRecord record = loadActiveRecordByItem(oaFormItemId, periodMonth);
    if (record == null) {
      throw new QuoteIngestException("报价产品行尚未完成 " + periodMonth + " 月份的 BOM 准备");
    }
    requireBuildable(record, nodes);
    validateEffectiveNodes(record, buildBatchId, periodMonth, nodes);
    List<PreparedLine> lines = effectiveLines(record, nodes);
    return applyRules(
            record,
            YearMonth.parse(periodMonth).atDay(1),
            periodMonth,
            lines,
            buildBatchId,
            nodes.stream().filter(node -> node.getMaterialUnit() != null && !node.getMaterialUnit().isBlank())
                .collect(java.util.stream.Collectors.toMap(QuoteEffectiveBomNode::getNodePath, QuoteEffectiveBomNode::getMaterialUnit)),
            YearMonth.parse(periodMonth).atDay(1).atStartOfDay());
  }

  private List<PreparedLine> effectiveLines(
      QuoteBomPreparationRecord record, List<QuoteEffectiveBomNode> nodes) {
    return effectiveLines(record, nodes, (Long) null);
  }

  private List<PreparedLine> effectiveLines(QuoteBomPreparationRecord record,
      List<QuoteEffectiveBomNode> nodes, Long snapshotId) {
    Map<Long, com.sanhua.marketingcost.entity.BomRawHierarchy> rawById = new HashMap<>();
    // 后续 U9 同步会更新准备状态。已生成的有效 BOM 应按该批次自己的快照取证。
    Long sourceSnapshotId = snapshotId != null ? snapshotId : nodes.getFirst().getOriginMonthlySnapshotId();
    if (sourceSnapshotId == null && record.getQuoteBomStatusId() != null) {
      QuoteBomStatus status = statusMapper.selectById(record.getQuoteBomStatusId());
      if (status != null) sourceSnapshotId = status.getSyncRecordId();
    }
    List<com.sanhua.marketingcost.entity.BomRawHierarchy> frozen = monthlyDetails.load(sourceSnapshotId);
    if (!frozen.isEmpty()) {
      for (com.sanhua.marketingcost.entity.BomRawHierarchy row : frozen) {
        if (row.getId() != null) rawById.put(row.getId(), row);
      }
    } else if (rawHierarchyMapper != null) {
      List<Long> sourceIds =
          nodes.stream()
              .map(QuoteEffectiveBomNode::getSourceHierarchyId)
              .filter(java.util.Objects::nonNull)
              .distinct()
              .toList();
      if (!sourceIds.isEmpty()) {
        List<com.sanhua.marketingcost.entity.BomRawHierarchy> sourceRows =
            rawHierarchyMapper.selectBatchIds(sourceIds);
        for (com.sanhua.marketingcost.entity.BomRawHierarchy row
            : sourceRows == null
                ? List.<com.sanhua.marketingcost.entity.BomRawHierarchy>of()
                : sourceRows) {
          if (row.getId() != null) {
            rawById.put(row.getId(), row);
          }
        }
      }
    }

    return effectiveLines(record, nodes, frozen.isEmpty() ? List.copyOf(rawById.values()) : frozen);
  }

  private List<PreparedLine> effectiveLines(QuoteBomPreparationRecord record, List<QuoteEffectiveBomNode> nodes,
      List<com.sanhua.marketingcost.entity.BomRawHierarchy> sourceRows) {
    Map<Long, com.sanhua.marketingcost.entity.BomRawHierarchy> rawById = new HashMap<>();
    Map<String, com.sanhua.marketingcost.entity.BomRawHierarchy> rawByKey = new HashMap<>();
    Map<String, com.sanhua.marketingcost.entity.BomRawHierarchy> projectedPurchases = new HashMap<>();
    if (sourceRows.stream().anyMatch(row ->
        com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.purchaseNumber(
            row.getMaterialCode(), row.getMaterialSpec()) != null)) {
      var organization = firstText(record.getMaterialOrganizationCode(),
          materialOrganizationForPriceOrg(record.getPriceOrgCode(), record.getQuoteProductCode()));
      for (var row : drawingPreparation.projectCostingRows(sourceRows, organization,
          com.sanhua.marketingcost.util.CostPricingPeriodUtils.currentPricingDate())) {
        projectedPurchases.put(row.getPath(), row);
      }
    }
    for (var row : sourceRows) {
      if(row.getId()!=null) rawById.put(row.getId(),row);
      if(TechnicalBomPreparationSource.isTechnical(row.getSourceType())) {
        if(rawByKey.putIfAbsent("SOURCE:"+row.getSourceLineKey(),row)!=null)
          throw new QuoteIngestException("完整技术BOM来源实例重复");
      }
    }
    Map<String, QuoteEffectiveBomNode> nodeByKey = new HashMap<>();
    for (QuoteEffectiveBomNode node : nodes) {
      QuoteEffectiveBomNode duplicate = nodeByKey.put(node.getNodeKey(), node);
      if (duplicate != null) {
        throw new QuoteIngestException("最终有效BOM节点键重复: " + node.getNodeKey());
      }
    }
    List<PreparedLine> result = new ArrayList<>();
    for (QuoteEffectiveBomNode node : nodes.stream()
        .sorted(
            Comparator.comparing(
                    QuoteEffectiveBomNode::getNodePath,
                    Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(
                    QuoteEffectiveBomNode::getSortSeq,
                    Comparator.nullsLast(Comparator.naturalOrder())))
        .toList()) {
      com.sanhua.marketingcost.entity.BomRawHierarchy raw =
          rawById.get(node.getSourceHierarchyId());
      if(raw==null && TechnicalBomPreparationSource.isTechnical(node.getSourceBomType())) {
        raw=rawByKey.get(node.getNodeKey());
        if(raw==null || !java.util.Objects.equals(raw.getPath(),node.getSourceNodePath()))
          throw new QuoteIngestException("完整技术BOM缺少本实例的冻结来源");
      }
      if (raw != null && !java.util.Objects.equals(raw.getMaterialCode(), node.getMaterialCode())) {
        var projected = projectedPurchases.get(raw.getPath());
        if (projected != null && java.util.Objects.equals(projected.getMaterialCode(), node.getMaterialCode())) {
          raw = projected;
        }
      }
      if (raw != null
          && (!java.util.Objects.equals(
                  trimToNull(raw.getMaterialCode()),
                  trimToNull(node.getMaterialCode()))
              || !java.util.Objects.equals(
                  trimToNull(raw.getBuildBatchId()),
                  trimToNull(node.getSourceBomBatchId())))) {
        throw new QuoteIngestException(
            "最终有效BOM节点与冻结来源层级证据不一致: " + node.getNodeKey());
      }
      QuoteEffectiveBomNode parent = nodeByKey.get(node.getParentNodeKey());
      result.add(
          new PreparedLine(
              technicalModule(node) == null ? SOURCE_EFFECTIVE_BOM : node.getSourceBomType(),
              node.getSortSeq(),
              node.getNodeLevel(),
              parent == null ? null : parent.getMaterialCode(),
              java.util.Objects.toString(node.getMaterialCode(), ""),
              node.getMaterialName(),
              node.getMaterialSpec(),
              settlementShapeLabel(node),
              raw == null ? null : raw.getMaterialCategory1(),
              raw == null ? null : raw.getMaterialCategory2(),
              raw == null ? null : TechnicalBomPreparationSource.costingSourceCategory(raw),
              raw == null ? technicalCostElement(node) : raw.getCostElementCode(),
              raw == null ? null : raw.getBomPurpose(),
              raw == null ? null : raw.getBomVersion(),
              node.getQtyPerParent(),
              node.getQtyPerTop(),
              node.getNodePath(),
              node.getSourceHierarchyId(),
              null,
              null,
              null,
              null,
              null,
              node.getTopProductCode(),
              null,
              null,
              raw == null ? null : raw.getSourceU9RowId(),
              node.getSourceNodePath(),
              node.getPriceOrgCode(),
              materialOrganizationForPriceOrg(node.getPriceOrgCode(), node.getMaterialCode()),
              raw == null ? node.getSourceBomType() : raw.getSourceType(), raw));
    }
    return result;
  }

  private static String technicalModule(QuoteEffectiveBomNode node) {
    return switch (java.util.Objects.toString(node.getSourceBomType(), "")) {
      case "TECH_PACKAGE" -> "PACKAGE";
      case "TECH_SOLDER" -> "SOLDER";
      default -> null;
    };
  }

  private static String technicalCostElement(QuoteEffectiveBomNode node) {
    return switch (java.util.Objects.toString(technicalModule(node), "")) {
      case "PACKAGE" -> "主要材料-包装材料";
      case "SOLDER" -> "主要材料-焊料";
      default -> null;
    };
  }

  /**
   * 最终有效 BOM 内部使用稳定英文形态编码，但现有结算引擎及其下游快照沿用 U9 中文形态契约。 在唯一接入边界完成转换，保证无形态覆盖时最终 BOM 替换原始 BOM
   * 后的结算行为完全一致。
   */
  private static String settlementShapeLabel(QuoteEffectiveBomNode node) {
    String effectiveShape = node == null ? null : trimToNull(node.getEffectiveMaterialShape());
    if (effectiveShape == null) {
      throw new QuoteIngestException(
          "最终有效BOM节点缺少最终形态: " + (node == null ? "<空节点>" : node.getMaterialCode()));
    }
    try {
      return QuoteMaterialShape.fromU9(effectiveShape).getLabel();
    } catch (IllegalArgumentException exception) {
      throw new QuoteIngestException(
          "最终有效BOM节点形态非法: " + node.getMaterialCode() + " / " + effectiveShape);
    }
  }

  private void validateEffectiveNodes(
      QuoteBomPreparationRecord record,
      String buildBatchId,
      String periodMonth,
      List<QuoteEffectiveBomNode> nodes) {
    String expectedProduct = requiredText(formalProductCode(record), "最终BOM顶层产品");
    String expectedOrg = requiredOrganization(record).priceOrgCode();
    for (QuoteEffectiveBomNode node : nodes) {
      String nodeOrg = trimToNull(node.getPriceOrgCode());
      boolean organizationMatches =
          expectedOrg.equals(nodeOrg)
              || (MaterialOrganization.PLATE.getPriceOrgCode().equals(expectedOrg)
                  && MaterialOrganization.COMMERCIAL.getPriceOrgCode().equals(nodeOrg));
      if (!buildBatchId.equals(trimToNull(node.getBuildBatchId()))
          || !expectedProduct.equals(trimToNull(node.getTopProductCode()))
          || !periodMonth.equals(trimToNull(node.getCostPeriodMonth()))
          || !organizationMatches) {
        throw new QuoteIngestException(
            "最终有效BOM节点与当前产品、月份、组织或构建编号不一致");
      }
      if (trimToNull(node.getNodeKey()) == null
          || trimToNull(node.getNodePath()) == null
          || (trimToNull(node.getMaterialCode()) == null && trimToNull(node.getMaterialSpec()) == null)) {
        throw new QuoteIngestException("最终有效BOM存在缺少节点键、路径或料号/规格的记录");
      }
    }
  }

  private static String formalProductCode(QuoteBomPreparationRecord record) {
    if (PRODUCT_TYPE_NON_BARE.equals(record.getProductType())) {
      return trimToNull(record.getQuoteProductCode());
    }
    return firstText(
        firstText(record.getSourceTopProductCode(), record.getReferenceFinishedCode()),
        record.getQuoteProductCode());
  }

  private static String materialOrganizationForPriceOrg(
      String priceOrgCode, String materialCode) {
    try {
      return MaterialOrganization.fromPriceOrgCode(priceOrgCode).getCode();
    } catch (IllegalArgumentException exception) {
      throw new QuoteIngestException(
          "最终有效BOM节点报价组织非法: " + firstText(materialCode, "<空料号>"));
    }
  }

  private BuildPlan applyRules(
      QuoteBomPreparationRecord record,
      LocalDate quoteDate,
      String periodMonth,
      List<PreparedLine> inputLines,
      String requiredBuildBatchId,
      Map<String, String> frozenUnits, LocalDateTime priceAsOfTime) {
    return applyRules(record,quoteDate,periodMonth,inputLines,requiredBuildBatchId,frozenUnits,priceAsOfTime,null);
  }

  private BuildPlan applyRules(QuoteBomPreparationRecord record,LocalDate quoteDate,String periodMonth,
      List<PreparedLine> inputLines,String requiredBuildBatchId,Map<String,String> frozenUnits,LocalDateTime priceAsOfTime,
      Map<String,com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs.Input> manufacturing) {
    if (quoteItemOem != null && quoteItemOem.forItem(record.getOaFormItemId()).enabled()) {
      inputLines = withoutOemSolder(inputLines);
    }
    List<PreparedLine> lines =
        inputLines.stream()
            .filter(line -> trimToNull(line.materialCode()) != null || trimToNull(line.materialSpec()) != null)
            .sorted(Comparator.comparing(PreparedLine::path))
            .toList();
    Map<String, List<PreparedLine>> childrenByParentPath = new HashMap<>();
    for (PreparedLine line : lines) {
      String parentPath = parentPathOf(line.path());
      if (parentPath != null) {
        childrenByParentPath.computeIfAbsent(parentPath, ignored -> new ArrayList<>()).add(line);
      }
    }
    String buildBatchId = requiredText(requiredBuildBatchId, "最终有效BOM构建编号");
    LocalDateTime builtAt = LocalDateTime.now();
    QuoteDataOrganization organization = requiredOrganization(record);
    String settlementScope = resolveBusinessUnitType(record.getOaFormItemId());

    // 报价 BOM 入口只负责把正式 BOM / 补录 BOM / 包装参考归一成标准节点；
    // 结算行取舍、上卷、附加行等业务规则统一交给 BomSettlementRowBuildEngine。
    List<BomSettlementNode> nodes = new ArrayList<>();
    for (PreparedLine line : lines) {
      nodes.add(toSettlementNode(record, line, settlementScope,
          childrenByParentPath.getOrDefault(line.path(), List.of()).isEmpty()));
    }
    MonthlyQuotationBomPricing.View pricing;
    try {
      pricing = monthlyPricing.select(record.getOaNo(), record.getOaFormItemId(), settlementScope, periodMonth,
          organization.priceOrgCode(), priceAsOfTime, nodes, frozenUnits);
    } catch (MonthlyPriceProblem problem) {
      if (QuoteItemOem.COMPRESSOR.equals(record.getReuseType()) && lines.size() == 1
          && problem.reason() == MonthlyAdoptionRetryPolicy.Failure.MISSING) {
        var unit = lines.getFirst();
        throw new OemCompressorPricing.MissingPrice(firstText(unit.materialSpec(), unit.materialCode()), problem);
      }
      throw problem;
    }
    var originalNodes = List.copyOf(nodes);
    nodes = new ArrayList<>(pricing.visible());
    BomByproductSettlementReadResult byproductRead =
        byproductSettlementAdapter.read(
            nodes, quoteDate, organization.priceOrgCode(), settlementScope, "主制造", periodMonth);
    byproductRead = manufacturing==null
        ? manufacturingInputs.byproducts(record.getOaFormItemId(), periodMonth, settlementScope, nodes, byproductRead)
        : manufacturingInputs.previewByproductsFromInputs(periodMonth,settlementScope,nodes,byproductRead,manufacturing);
    var settlementRequest = new BomSettlementBuildRequest(
            record.getOaNo(),
            record.getQuoteProductCode(),
            quoteDate,
            periodMonth,
            buildBatchId,
            builtAt,
            settlementScope,
            "主制造",
            nodes,
            settlementRuleQueryService.listEnabledCandidates(),
            byproductRead.byproducts(),
            byproductRead.scrapRefs(),
            byproductRuleQueryService.listEnabledCandidates());
    var householdPaths = pricing.scope().household().stream().map(use ->
            com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.pathKey(use.path()))
            .collect(java.util.stream.Collectors.toSet());
    var shapePricePaths = outsourceScrap==null ? java.util.Set.<String>of()
        : outsourceScrap.selectedPricePaths(record,settlementScope,periodMonth,nodes);
    BomSettlementRowBuildResult built = shapePricePaths.isEmpty() ? buildEngine.build(settlementRequest,householdPaths)
        : buildEngine.build(settlementRequest,householdPaths,shapePricePaths);
    monthlyPricing.stamp(built, pricing);
    List<OutsourceScrapIssue> outsourceScrapIssues = List.of();
    if (outsourceScrap != null) {
      var recovery = outsourceScrap.prepare(record, nodes, built, settlementScope, periodMonth, priceAsOfTime);
      built = recovery.settlement();
      outsourceScrapIssues = recovery.issues();
    }

    List<BomCostingRow> costingRows = stampRowsForQuoteItem(record, built.costingRows());
    // 先按位置核对实际留在结算里的原料。上卷件由制造件计价检查，不能再报一遍。
    var missingMappings = byproductRead.missingScrapMappings().stream()
        .filter(gap -> costingRows.stream().anyMatch(gap::appliesTo))
        .sorted(java.util.Comparator.comparing(BomScrapMappingGap::parentPath)).toList();
    var refs = new ArrayList<>(built.subRefs());
    var packageRows = costingRows.stream().filter(row -> "PACKAGE_PARENT".equals(row.getSettlementRowType())).toList();
    for (var row : costingRows) {
      row.setSupplementalPackaging(built.sourceRefs().stream().anyMatch(ref ->
          java.util.Objects.equals(ref.costingRowPath(), row.getPath()) && ref.sourceRef() != null
              && "TECH_PACKAGE".equals(ref.sourceRef().getSourcePartType())));
      String root = com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.pathKey(row.getPath());
      originalNodes.stream().filter(node -> root.equals(
          com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.pathKey(node.path())))
          .filter(node -> node.sourceRef() != null)
          .findFirst().ifPresent(node -> row.setCurrentSourcePath(node.sourceRef().sourcePath()));
      var householdChildren = new java.util.LinkedHashMap<String, String>();
      for (var use : pricing.scope().household()) {
        String path = com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.pathKey(use.path());
        if (!path.startsWith(root + "/")) continue;
        originalNodes.stream().filter(node -> path.equals(
            com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.pathKey(node.path())))
            .filter(node -> node.sourceRef() != null && node.sourceRef().sourcePath() != null)
            .forEach(node -> householdChildren.put(node.sourceRef().sourcePath(), path));
      }
      row.setHouseholdChildPaths(householdChildren);
    }
    if (!packageRows.isEmpty()) {
      var packaging = new com.sanhua.marketingcost.service.settlement.PackageSettlement(nodes);
      var sources = new HashMap<String, com.sanhua.marketingcost.entity.BomRawHierarchy>();
      lines.forEach(line -> sources.put(line.path(), line.source()));
      packageRows.forEach(row -> packaging.attach(row, sources, pricing.units(), refs));
    }
    for (var row : costingRows) {
      row.setCurrentSubRefs(refs.stream()
          .filter(ref -> java.util.Objects.equals(ref.costingRowPath(), row.getPath()))
          .map(BomSettlementSubRefCandidate::subRef).toList());
    }
    boolean preserveElectronicDrawingOccurrences =
        lines.stream()
            .anyMatch(line -> SOURCE_ELECTRONIC_DRAWING.equals(line.sourceBomType()));
    BomCostingRowAggregation.Result aggregatedRows = preserveElectronicDrawingOccurrences
        ? BomCostingRowAggregation.preserveOccurrences(costingRows)
        : BomCostingRowAggregation.aggregate(costingRows);
    List<String> warnings = new ArrayList<>();
    warnings.addAll(byproductRead.warnings());
    warnings.addAll(built.warnings());
    return new BuildPlan(record, periodMonth, buildBatchId, aggregatedRows,
        List.copyOf(refs), built.sourceRefs(), List.copyOf(warnings), pricing.scope(),
        byproductRead.inputIssues(), outsourceScrapIssues, missingMappings);
  }

  private List<BomCostingRow> stampRowsForQuoteItem(
      QuoteBomPreparationRecord record, List<BomCostingRow> rows) {
    if (rows == null || rows.isEmpty()) {
      return List.of();
    }
    QuoteDataOrganization organization = requiredOrganization(record);
    for (BomCostingRow row : rows) {
      row.setOaFormItemId(record.getOaFormItemId());
      if (!StringUtils.hasText(row.getPriceOrgCode())) {
        row.setPriceOrgCode(organization.priceOrgCode());
      }
      if (!StringUtils.hasText(row.getMaterialOrganizationCode())) {
        row.setMaterialOrganizationCode(organization.materialOrganizationCode());
      }
      if (row.getManualModified() == null) {
        row.setManualModified(0);
      }
    }
    return rows;
  }

  private QuoteDataOrganization requiredOrganization(QuoteBomPreparationRecord record) {
    String priceOrgCode = record == null ? null : trimToNull(record.getPriceOrgCode());
    String materialOrganizationCode =
        record == null ? null : trimToNull(record.getMaterialOrganizationCode());
    if (!StringUtils.hasText(priceOrgCode) || !StringUtils.hasText(materialOrganizationCode)) {
      throw new QuoteIngestException("BOM 准备记录缺少上游组织，不能生成结算行");
    }
    return MaterialOrganization.normalizeQuoteDataOrganization(
        new QuoteDataOrganization(priceOrgCode, materialOrganizationCode));
  }

  private String resolveBusinessUnitType(Long oaFormItemId) {
    OaFormItem item = oaFormItemId == null ? null : oaFormItemMapper.selectById(oaFormItemId);
    String businessUnitType = firstText(
        item == null ? null : item.getBusinessUnitType(),
        BusinessUnitContext.getCurrentBusinessUnitType());
    if (!StringUtils.hasText(businessUnitType)) {
      throw new QuoteIngestException("报价产品行缺少业务单元，不能生成结算行");
    }
    return businessUnitType;
  }

  private BomSettlementNode toSettlementNode(
      QuoteBomPreparationRecord record, PreparedLine line, String buType, boolean leaf) {
    return new BomSettlementNode(
        line.sourceRawHierarchyId(),
        record.getQuoteProductCode(),
        line.parentCode(),
        line.materialCode(),
        line.level(),
        line.path(),
        line.qtyPerParent(),
        line.qtyPerTop(),
        line.materialName(),
        line.materialSpec(),
        line.shapeAttr(),
        line.sourceCategory(),
        line.costElementCode(),
        line.mainCategoryCode(),
        firstText(line.mainCategoryName(), line.mainCategoryCode()),
        line.mainCategoryCode(),
        firstText(line.bomPurpose(), "主制造"),
        line.bomVersion(),
        null,
        leaf ? 1 : 0,
        null,
        null,
        null,
        firstText(line.priceOrgCode(), record.getPriceOrgCode()),
        firstText(line.materialOrganizationCode(), record.getMaterialOrganizationCode()),
        buType,
        settlementSourceRef(record, line));
  }

  private BomSettlementSourceRef settlementSourceRef(
      QuoteBomPreparationRecord record, PreparedLine line) {
    return new BomSettlementSourceRef(
        record.getOaNo(),
        record.getOaFormItemId(),
        record.getQuoteProductCode(),
        line.sourceType(),
        line.sourceRawHierarchyId(),
        record.getId(),
        line.supplementVersionId(),
        line.supplementDetailId(),
        line.packageReferenceId(),
        line.packageReferenceDetailId(),
        line.referenceFinishedCode(),
        firstText(line.sourceTopProductCode(), record.getSourceTopProductCode()),
        line.sourceSnapshotId(),
        line.sourceSnapshotDetailId(),
        line.sourceU9BomId(),
        firstText(line.sourcePath(), line.path()));
  }

  private int writeBuiltRows(List<BomCostingRow> rows, Map<String, Long> costingRowIdByPath) {
    int rowsWritten = 0;
    for (BomCostingRow row : rows == null ? List.<BomCostingRow>of() : rows) {
      if (costingRowMapper.insert(row) <= 0) {
        continue;
      }
      if(outsourceScrap!=null) outsourceScrap.save(row);
      rowsWritten++;
      costingRowIdByPath.put(row.getPath(), row.getId());
    }
    return rowsWritten;
  }

  private static void aliasCostingRowIds(
      Map<String, String> pathAliases, Map<String, Long> costingRowIdByPath) {
    if (pathAliases == null || pathAliases.isEmpty() || costingRowIdByPath == null) {
      return;
    }
    for (Map.Entry<String, String> alias : pathAliases.entrySet()) {
      Long id = costingRowIdByPath.get(alias.getValue());
      if (id != null) {
        costingRowIdByPath.put(alias.getKey(), id);
      }
    }
  }

  private int writeBuiltSubRefs(
      List<BomSettlementSubRefCandidate> candidates, Map<String, Long> costingRowIdByPath) {
    int written = 0;
    for (BomSettlementSubRefCandidate candidate
        : candidates == null ? List.<BomSettlementSubRefCandidate>of() : candidates) {
      Long costingRowId = costingRowIdByPath.get(candidate.costingRowPath());
      if (costingRowId == null || candidate.subRef() == null) {
        continue;
      }
      candidate.subRef().setCostingRowId(costingRowId);
      subRefMapper.insert(candidate.subRef());
      written++;
    }
    return written;
  }

  private SourceRefWriteResult writeBuiltSourceRefs(
      List<BomSettlementSourceRefCandidate> candidates, Map<String, Long> costingRowIdByPath) {
    int written = 0;
    Map<String, Integer> sourceTypeCounts = new LinkedHashMap<>();
    for (BomSettlementSourceRefCandidate candidate
        : candidates == null ? List.<BomSettlementSourceRefCandidate>of() : candidates) {
      Long costingRowId = costingRowIdByPath.get(candidate.costingRowPath());
      if (costingRowId == null || candidate.sourceRef() == null) {
        continue;
      }
      candidate.sourceRef().setCostingRowId(costingRowId);
      sourceRefMapper.insert(candidate.sourceRef());
      written++;
      increment(sourceTypeCounts, candidate.sourceRef().getSourcePartType(), 1);
    }
    return new SourceRefWriteResult(written, sourceTypeCounts);
  }

  private static int countSubtreeRequired(List<BomCostingRow> rows) {
    int count = 0;
    for (BomCostingRow row : rows == null ? List.<BomCostingRow>of() : rows) {
      if (Integer.valueOf(1).equals(row.getSubtreeCostRequired())) {
        count++;
      }
    }
    return count;
  }

  private void requireBuildable(QuoteBomPreparationRecord record, List<QuoteEffectiveBomNode> nodes) {
    if (PREPARATION_READY.equals(record.getPreparationStatus())) return;
    if (completeBom.matchesSavedPreparation(record, nodes)) return;
    // 本产品已组树草稿可检查缺价；它仍未发布，正式成本会再核验审批和财务确认。
    String draftPrefix = "ED_DRAFT:" + record.getElectronicSourceVersionId() + ":";
    boolean composedDraft = record.getElectronicSourceVersionId() != null
        && com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage.COMPOSED
            .equals(record.getElectronicWorkflowStage())
        && nodes.stream().anyMatch(node -> node.getSourceBomBatchId() != null
            && node.getSourceBomBatchId().startsWith(draftPrefix))
        && nodes.stream().allMatch(node -> node.getSourceBomBatchId() != null
            && (node.getSourceBomBatchId().startsWith(draftPrefix)
                || "TECH_PACKAGE".equals(node.getSourceBomType()) || "TECH_SOLDER".equals(node.getSourceBomType())));
    if (!composedDraft) {
      throw new QuoteIngestException("BOM 准备结果尚未就绪，不能生成结算行");
    }
  }

  private void cleanupExisting(QuoteBomPreparationRecord record, String periodMonth) {
    cleanupExisting(record, periodMonth, "");
  }

  private void cleanupExisting(QuoteBomPreparationRecord record, String periodMonth, String scope) {
    List<BomCostingRow> existingRows =
        costingRowMapper.selectList(
            Wrappers.<BomCostingRow>lambdaQuery()
                .select(BomCostingRow::getId)
                .eq(BomCostingRow::getCalculationScope, scope)
                .eq(BomCostingRow::getOaNo, record.getOaNo())
                .eq(BomCostingRow::getOaFormItemId, record.getOaFormItemId())
                .eq(BomCostingRow::getTopProductCode, record.getQuoteProductCode())
                .eq(BomCostingRow::getPeriodMonth, periodMonth)
                .orderByAsc(BomCostingRow::getId));
    List<Long> existingRowIds = new ArrayList<>();
    for (BomCostingRow row : existingRows == null ? List.<BomCostingRow>of() : existingRows) {
      if (row.getId() != null) {
        existingRowIds.add(row.getId());
      }
    }
    if (existingRowIds.isEmpty()) return;
    var subIds =
        subRefMapper
            .selectList(
                Wrappers.<BomCostingRowSubRef>lambdaQuery()
                    .select(BomCostingRowSubRef::getId)
                    .in(BomCostingRowSubRef::getCostingRowId, existingRowIds)
                    .orderByAsc(BomCostingRowSubRef::getId))
            .stream()
            .map(BomCostingRowSubRef::getId)
            .toList();
    if (!subIds.isEmpty()) subRefMapper.deleteBatchIds(subIds);
    var sourceIds =
        sourceRefMapper
            .selectList(
                Wrappers.<BomCostingRowSourceRef>lambdaQuery()
                    .select(BomCostingRowSourceRef::getId)
                    .in(BomCostingRowSourceRef::getCostingRowId, existingRowIds)
                    .orderByAsc(BomCostingRowSourceRef::getId))
            .stream()
            .map(BomCostingRowSourceRef::getId)
            .toList();
    if (!sourceIds.isEmpty()) sourceRefMapper.deleteBatchIds(sourceIds);
    costingRowMapper.deleteBatchIds(existingRowIds);
  }

  private QuoteBomPreparationRecord loadActiveRecordByItem(Long oaFormItemId, String periodMonth) {
    return preparationRecordMapper.selectOne(
        Wrappers.<QuoteBomPreparationRecord>lambdaQuery()
            .eq(QuoteBomPreparationRecord::getOaFormItemId, oaFormItemId)
            .eq(QuoteBomPreparationRecord::getCostPeriodMonth, periodMonth)
            .eq(QuoteBomPreparationRecord::getActiveFlag, ACTIVE)
            .orderByDesc(QuoteBomPreparationRecord::getUpdatedAt)
            .orderByDesc(QuoteBomPreparationRecord::getId)
            .last("LIMIT 1"));
  }

  private void updateBuildBatch(
      QuoteBomPreparationRecord record, String buildBatchId, String periodMonth) {
    record.setCostingBuildBatchId(buildBatchId);
    record.setUpdatedAt(LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE));
    preparationRecordMapper.updateById(record);
    if (record.getQuoteBomStatusId() != null) {
      QuoteBomStatus status = statusMapper.selectById(record.getQuoteBomStatusId());
      if (status != null) {
        status.setPreparationRecordId(record.getId());
        status.setCostingBuildBatchId(buildBatchId);
        status.setCostPeriodMonth(periodMonth);
        status.setUpdatedAt(LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE));
        statusMapper.updateById(status);
      }
    }
  }

  private QuoteBomCostingBuildResponse response(
      QuoteBomPreparationRecord record,
      String buildBatchId,
      int rowsWritten,
      int sourceRefsWritten,
      int subtreeRequiredCount,
      Map<String, Integer> sourceTypeCounts,
      List<String> warnings,
      String periodMonth) {
    return new QuoteBomCostingBuildResponse(
        record.getId(),
        record.getOaFormItemId(),
        record.getOaNo(),
        record.getQuoteProductCode(),
        record.getProductType(),
        periodMonth,
        buildBatchId,
        rowsWritten,
        sourceRefsWritten,
        subtreeRequiredCount,
        sourceTypeCounts == null ? Map.of() : Map.copyOf(sourceTypeCounts),
        warnings == null ? List.of() : List.copyOf(warnings),
        LocalDateTime.now());
  }

  // 在月价、取价以及结算之前排除焊料分支，原始 BOM 和其他报价行保持原样。
  private static List<PreparedLine> withoutOemSolder(List<PreparedLine> lines) {
    var removed = new java.util.HashSet<String>();
    for (var line : lines) {
      if (line.level() == null || line.level() < 1) continue;
      if ("TECH_SOLDER".equals(line.sourceType())
          || com.sanhua.marketingcost.service.technicaldata.TechnicalDataSolderRules.eligible(line.mainCategoryCode())
          || (!"181811435".equals(line.mainCategoryCode()) && ("No103".equals(line.costElementCode())
              || "主要材料-焊料".equals(line.costElementCode())))) {
        removed.add(line.path());
      }
    }
    if (removed.isEmpty()) return lines;
    return lines.stream().filter(line -> {
      for (String path = line.path(); path != null; path = parentPathOf(path)) {
        if (removed.contains(path)) return false;
      }
      return true;
    }).toList();
  }

  private static String parentPathOf(String path) {
    if (path == null || path.length() < 2) {
      return null;
    }
    String trimmed = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
    int lastSlash = trimmed.lastIndexOf('/');
    if (lastSlash <= 0) {
      return null;
    }
    return trimmed.substring(0, lastSlash + 1);
  }

  private static void increment(Map<String, Integer> counts, String sourceType, int delta) {
    if (delta <= 0) {
      return;
    }
    counts.put(sourceType, counts.getOrDefault(sourceType, 0) + delta);
  }

  private static String firstText(String first, String second) {
    String normalized = trimToNull(first);
    return normalized == null ? trimToNull(second) : normalized;
  }

  private static String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }

  private static String requiredText(String value, String field) {
    String normalized = trimToNull(value);
    if (normalized == null) {
      throw new QuoteIngestException(field + "不能为空");
    }
    return normalized;
  }

  private record PreparedLine(
      String sourceType,
      Integer lineNo,
      Integer level,
      String parentCode,
      String materialCode,
      String materialName,
      String materialSpec,
      String shapeAttr,
      String mainCategoryCode,
      String mainCategoryName,
      String sourceCategory,
      String costElementCode,
      String bomPurpose,
      String bomVersion,
      BigDecimal qtyPerParent,
      BigDecimal qtyPerTop,
      String path,
      Long sourceRawHierarchyId,
      Long supplementVersionId,
      Long supplementDetailId,
      Long packageReferenceId,
      Long packageReferenceDetailId,
      String referenceFinishedCode,
      String sourceTopProductCode,
      Long sourceSnapshotId,
      Long sourceSnapshotDetailId,
      Long sourceU9BomId,
      String sourcePath,
      String priceOrgCode,
      String materialOrganizationCode,
      String sourceBomType,
      com.sanhua.marketingcost.entity.BomRawHierarchy source) {}

  private record BuildPlan(
      QuoteBomPreparationRecord record,
      String periodMonth,
      String buildBatchId,
      BomCostingRowAggregation.Result rows,
      List<BomSettlementSubRefCandidate> subRefs,
      List<BomSettlementSourceRefCandidate> sourceRefs,
      List<String> warnings,
      com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope.Scope pricingScope,
      List<String> inputIssues, List<OutsourceScrapIssue> outsourceScrapIssues,
      List<BomScrapMappingGap> missingScrapMappings) {
    Preview preview() {
      return new Preview(rows.rows(), pricingScope, inputIssues, outsourceScrapIssues, missingScrapMappings);
    }
  }

  private record SourceRefWriteResult(
      int sourceRefsWritten,
      Map<String, Integer> sourceTypeCounts) {}

}
