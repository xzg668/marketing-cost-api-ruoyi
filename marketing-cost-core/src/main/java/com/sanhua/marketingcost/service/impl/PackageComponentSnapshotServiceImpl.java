package com.sanhua.marketingcost.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.PackageSnapshotDetailResult;
import com.sanhua.marketingcost.dto.PackageSnapshotRequest;
import com.sanhua.marketingcost.dto.PackageSnapshotResult;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.PackageComponentGapItem;
import com.sanhua.marketingcost.entity.PackageComponentSnapshot;
import com.sanhua.marketingcost.entity.PackageComponentSnapshotDetail;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.BomU9SourceMapper;
import com.sanhua.marketingcost.mapper.PackageComponentGapItemMapper;
import com.sanhua.marketingcost.mapper.PackageComponentSnapshotDetailMapper;
import com.sanhua.marketingcost.mapper.PackageComponentSnapshotMapper;
import com.sanhua.marketingcost.service.PackageComponentSnapshotService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

@Service
public class PackageComponentSnapshotServiceImpl implements PackageComponentSnapshotService {

  private static final String DEFAULT_BOM_SOURCE_TYPE = "U9";
  private static final String DEFAULT_BOM_PURPOSE = "主制造";
  private static final String SNAPSHOT_STATUS_NORMAL = "NORMAL";
  private static final String SNAPSHOT_STATUS_MISSING_STRUCTURE = "MISSING_STRUCTURE";
  private static final String SNAPSHOT_SOURCE_BOM = "BOM";
  private static final String GAP_TYPE_MISSING_STRUCTURE = "MISSING_STRUCTURE";
  private static final String GAP_STATUS_PENDING_MAINTAIN = "PENDING_MAINTAIN";
  private static final String OA_PUSH_STATUS_NOT_PUSHED = "NOT_PUSHED";

  private final PackageComponentSnapshotMapper snapshotMapper;
  private final PackageComponentSnapshotDetailMapper snapshotDetailMapper;
  private final PackageComponentGapItemMapper gapItemMapper;
  private final BomRawHierarchyMapper bomRawHierarchyMapper;
  private final BomU9SourceMapper bomU9SourceMapper;

  public PackageComponentSnapshotServiceImpl(
      PackageComponentSnapshotMapper snapshotMapper,
      PackageComponentSnapshotDetailMapper snapshotDetailMapper,
      PackageComponentGapItemMapper gapItemMapper,
      BomRawHierarchyMapper bomRawHierarchyMapper,
      BomU9SourceMapper bomU9SourceMapper) {
    this.snapshotMapper = snapshotMapper;
    this.snapshotDetailMapper = snapshotDetailMapper;
    this.gapItemMapper = gapItemMapper;
    this.bomRawHierarchyMapper = bomRawHierarchyMapper;
    this.bomU9SourceMapper = bomU9SourceMapper;
  }

  @Override
  @Transactional(rollbackFor = Exception.class)
  public PackageSnapshotResult ensureSnapshot(PackageSnapshotRequest request) {
    NormalizedRequest req = normalize(request);
    PackageComponentSnapshot existing =
        selectByPackagePeriodAndTop(
            req.packageMaterialCode, req.periodMonth, req.topProductCode, req.priceOrgCode);
    if (existing != null) {
      List<PackageComponentSnapshotDetail> existingDetails = selectDetails(existing.getId());
      if (SNAPSHOT_STATUS_NORMAL.equals(existing.getStatus()) || !existingDetails.isEmpty()) {
        return PackageSnapshotResult.of(existing, existingDetails, false);
      }
    }
    if (!StringUtils.hasText(req.topProductCode)) {
      throw new IllegalArgumentException("topProductCode 必填：包装组件取结构必须指定来源顶层产品");
    }

    BomRawHierarchy parent = selectSourceParent(req);
    if (parent == null) {
      return createMissingSnapshot(req, "未在 lp_bom_raw_hierarchy 找到包装父料号结构");
    }

    List<BomRawHierarchy> children = selectDirectChildren(req, parent);
    if (children.isEmpty()) {
      return createMissingSnapshot(req, "包装父料号在 lp_bom_raw_hierarchy 中没有直接子件");
    }

    PackageComponentSnapshot snapshot = buildNormalSnapshot(req, parent);
    if (existing != null) {
      snapshot.setId(existing.getId());
      snapshotDetailMapper.delete(
          Wrappers.<PackageComponentSnapshotDetail>lambdaQuery()
              .eq(PackageComponentSnapshotDetail::getSnapshotId, existing.getId()));
      snapshotMapper.updateById(snapshot);
    } else {
      try {
        snapshotMapper.insert(snapshot);
      } catch (DuplicateKeyException ex) {
        PackageComponentSnapshot concurrent =
            selectByPackagePeriodAndTop(
                req.packageMaterialCode, req.periodMonth, req.topProductCode, req.priceOrgCode);
        if (concurrent != null) {
          return PackageSnapshotResult.of(concurrent, selectDetails(concurrent.getId()), false);
        }
        throw ex;
      }
    }

    List<PackageComponentSnapshotDetail> details = buildDetails(snapshot, children);
    for (PackageComponentSnapshotDetail detail : details) {
      snapshotDetailMapper.insert(detail);
    }
    return PackageSnapshotResult.of(snapshot, details, true);
  }

  @Override
  @Transactional(readOnly = true)
  public PackageSnapshotResult previewSnapshot(PackageSnapshotRequest request) {
    NormalizedRequest req = normalize(request);
    if (request.getPackageSelection() != null) return previewSelection(req, request.getPackageSelection());
    PackageComponentSnapshot existing =
        selectByPackagePeriodAndTop(
            req.packageMaterialCode, req.periodMonth, req.topProductCode, req.priceOrgCode);
    if (existing != null && (req.sourceParentPath == null
        || (req.sourceParentPath.equals(existing.getSourcePath())
            && java.util.Objects.equals(req.sourceParentHierarchyId, existing.getSourceRawHierarchyId())))) {
      List<PackageComponentSnapshotDetail> existingDetails = selectDetails(existing.getId());
      if (SNAPSHOT_STATUS_NORMAL.equals(existing.getStatus()) || !existingDetails.isEmpty()) {
        return PackageSnapshotResult.of(existing, existingDetails, false);
      }
    }
    if (!StringUtils.hasText(req.topProductCode)) {
      throw new IllegalArgumentException("topProductCode 必填：包装组件取结构必须指定来源顶层产品");
    }
    BomRawHierarchy parent = selectSourceParent(req);
    if (parent == null) {
      return missingPreview(req, "未在 lp_bom_raw_hierarchy 找到包装父料号结构");
    }
    List<BomRawHierarchy> children = selectDirectChildren(req, parent);
    if (children.isEmpty()) {
      return missingPreview(req, "包装父料号在 lp_bom_raw_hierarchy 中没有直接子件");
    }
    PackageComponentSnapshot snapshot = buildNormalSnapshot(req, parent);
    List<PackageComponentSnapshotDetail> details = buildDetails(snapshot, children);
    return PackageSnapshotResult.of(snapshot, details, false);
  }

  /** 当前报价以本次结算路径为准。旧共享快照只可补同一来源丢失的底数，不能覆盖本次选料。 */
  private PackageSnapshotResult previewSelection(NormalizedRequest req,
      com.sanhua.marketingcost.dto.PackageBomSelection selection) {
    var parent = selection.parent();
    if (!req.packageMaterialCode.equals(parent.getMaterialCode())
        || !req.priceOrgCode.equals(parent.getPriceOrgCode())) {
      throw new IllegalArgumentException("计价树包装与报价料号或组织不一致");
    }
    if (selection.materials().isEmpty()) return missingPreview(req, "计价树包装组件没有可用下级材料");
    var snapshot = buildNormalSnapshot(req, parent);
    var children = selection.materials().stream().map(material -> material.source()).toList();
    var details = buildDetails(snapshot, children);
    if (snapshot.getPackageParentBaseQty() == null && "U9".equals(parent.getSourceType())) {
      var saved = selectByPackagePeriodAndTop(req.packageMaterialCode, req.periodMonth, req.topProductCode, req.priceOrgCode);
      if (saved != null && sameParent(saved, parent, children)) {
        snapshot.setPackageParentBaseQty(saved.getPackageParentBaseQty());
      }
    }
    return PackageSnapshotResult.of(snapshot, details, false);
  }

  private boolean sameParent(PackageComponentSnapshot saved, BomRawHierarchy parent, List<BomRawHierarchy> children) {
    if (saved.getSourcePath() != null) {
      return saved.getSourcePath().equals(parent.getPath())
          && java.util.Objects.equals(saved.getSourceRawHierarchyId(), parent.getId());
    }
    // 最早的直接子件快照没有父路径，逐行核对原始子件身份。
    var details = selectDetails(saved.getId());
    return details.size() == children.size() && children.stream().allMatch(child ->
        details.stream().anyMatch(detail -> java.util.Objects.equals(detail.getSourcePath(), child.getPath())
            && java.util.Objects.equals(detail.getSourceHierarchyId(), child.getId())
            && java.util.Objects.equals(detail.getChildMaterialCode(), child.getMaterialCode())));
  }

  @Override
  @Transactional(readOnly=true)
  public PackageSnapshotResult previewInput(PackageSnapshotRequest request,BomRawHierarchy parent,
      List<BomRawHierarchy> children) {
    var req=normalize(request);
    if(parent==null) return missingPreview(req,"当前BOM没有可确认的包装父件");
    if(!java.util.Objects.equals(req.packageMaterialCode,parent.getMaterialCode())
        || !java.util.Objects.equals(req.priceOrgCode,parent.getPriceOrgCode())
        || !java.util.Objects.equals(req.topProductCode,parent.getTopProductCode()))
      throw new IllegalArgumentException("当前包装结构与报价、物料或组织不一致");
    if(children.isEmpty()) return missingPreview(req,"当前包装父件缺少已确认的直接子件");
    for(var child:children) if(!java.util.Objects.equals(parent.getTopProductCode(),child.getTopProductCode())
        || !java.util.Objects.equals(parent.getLevel()+1,child.getLevel())
        || !java.util.Objects.equals(parent.getMaterialCode(),child.getParentCode())
        || child.getPath()==null || !child.getPath().startsWith(parent.getPath()))
      throw new IllegalArgumentException("当前包装子件不属于所选父节点");
    var snapshot=buildNormalSnapshot(req,parent);
    return PackageSnapshotResult.of(snapshot,buildDetails(snapshot,children),false);
  }

  @Override
  public PackageSnapshotDetailResult getSnapshotDetail(Long snapshotId) {
    PackageSnapshotDetailResult result = new PackageSnapshotDetailResult();
    if (snapshotId == null) {
      return result;
    }
    PackageComponentSnapshot snapshot = snapshotMapper.selectById(snapshotId);
    result.setSnapshot(snapshot);
    result.setDetails(snapshot == null ? List.of() : selectDetails(snapshotId));
    return result;
  }

  private PackageSnapshotResult createMissingSnapshot(NormalizedRequest req, String reason) {
    PackageComponentSnapshot snapshot = new PackageComponentSnapshot();
    snapshot.setPackageMaterialCode(req.packageMaterialCode);
    snapshot.setPriceOrgCode(req.priceOrgCode);
    snapshot.setPeriodMonth(req.periodMonth);
    snapshot.setStatus(SNAPSHOT_STATUS_MISSING_STRUCTURE);
    snapshot.setSourceType(SNAPSHOT_SOURCE_BOM);
    snapshot.setSourceQuoteNo(req.quoteNo);
    snapshot.setSourceOaNo(req.oaNo);
    snapshot.setSourceTopProductCode(req.topProductCode);
    snapshot.setSourceBomPurpose(req.bomPurpose);
    snapshot.setSourceBomSourceType(req.sourceType);
    snapshot.setSourceAsOfDate(req.asOfDate);
    snapshot.setMissingReason(reason);
    snapshot.setLockedAt(LocalDateTime.now());
    try {
      snapshotMapper.insert(snapshot);
    } catch (DuplicateKeyException ex) {
      PackageComponentSnapshot concurrent =
          selectByPackagePeriodAndTop(
              req.packageMaterialCode, req.periodMonth, req.topProductCode, req.priceOrgCode);
      if (concurrent != null) {
        return PackageSnapshotResult.of(concurrent, selectDetails(concurrent.getId()), false);
      }
      throw ex;
    }

    upsertGap(buildMissingStructureGap(req, snapshot, reason));

    PackageSnapshotResult result = PackageSnapshotResult.of(snapshot, List.of(), true);
    result.getWarnings().add(reason);
    return result;
  }

  private PackageSnapshotResult missingPreview(NormalizedRequest req, String reason) {
    PackageComponentSnapshot snapshot = new PackageComponentSnapshot();
    snapshot.setPackageMaterialCode(req.packageMaterialCode);
    snapshot.setPriceOrgCode(req.priceOrgCode);
    snapshot.setPeriodMonth(req.periodMonth);
    snapshot.setStatus(SNAPSHOT_STATUS_MISSING_STRUCTURE);
    snapshot.setSourceType(SNAPSHOT_SOURCE_BOM);
    snapshot.setSourceQuoteNo(req.quoteNo);
    snapshot.setSourceOaNo(req.oaNo);
    snapshot.setSourceTopProductCode(req.topProductCode);
    snapshot.setSourceBomPurpose(req.bomPurpose);
    snapshot.setSourceBomSourceType(req.sourceType);
    snapshot.setSourceAsOfDate(req.asOfDate);
    snapshot.setMissingReason(reason);
    PackageSnapshotResult result = PackageSnapshotResult.of(snapshot, List.of(), false);
    result.getWarnings().add(reason);
    return result;
  }

  private PackageComponentSnapshot buildNormalSnapshot(NormalizedRequest req, BomRawHierarchy parent) {
    PackageComponentSnapshot snapshot = new PackageComponentSnapshot();
    snapshot.setPackageMaterialCode(req.packageMaterialCode);
    snapshot.setPriceOrgCode(req.priceOrgCode);
    snapshot.setPackageMaterialName(parent.getMaterialName());
    snapshot.setPeriodMonth(req.periodMonth);
    snapshot.setStatus(SNAPSHOT_STATUS_NORMAL);
    snapshot.setSourceType(SNAPSHOT_SOURCE_BOM);
    snapshot.setSourceQuoteNo(req.quoteNo);
    snapshot.setSourceOaNo(req.oaNo);
    snapshot.setSourceTopProductCode(parent.getTopProductCode());
    snapshot.setSourceBomPurpose(parent.getBomPurpose());
    snapshot.setSourceBomSourceType(parent.getSourceType());
    snapshot.setSourceAsOfDate(req.asOfDate);
    snapshot.setSourceRawHierarchyId(parent.getId());
    snapshot.setSourcePath(parent.getPath());
    snapshot.setPackageQtyPerParent(parent.getQtyPerParent());
    snapshot.setPackageQtyPerTop(parent.getQtyPerTop());
    snapshot.setPackageParentBaseQty(resolveParentBaseQty(parent));
    snapshot.setMissingReason("");
    snapshot.setLockedAt(LocalDateTime.now());
    return snapshot;
  }

  private PackageComponentGapItem buildMissingStructureGap(
      NormalizedRequest req, PackageComponentSnapshot snapshot, String reason) {
    PackageComponentGapItem gap = new PackageComponentGapItem();
    gap.setPeriodMonth(req.periodMonth);
    gap.setQuoteNo(req.quoteNo);
    gap.setOaNo(req.oaNo);
    gap.setTopProductCode(req.topProductCode);
    gap.setPackageMaterialCode(req.packageMaterialCode);
    gap.setPackageMaterialName(snapshot.getPackageMaterialName());
    gap.setGapType(GAP_TYPE_MISSING_STRUCTURE);
    gap.setMissingMaterialCode(req.packageMaterialCode);
    gap.setMissingReason(reason);
    gap.setStatus(GAP_STATUS_PENDING_MAINTAIN);
    gap.setOaPushStatus(OA_PUSH_STATUS_NOT_PUSHED);
    return gap;
  }

  private void upsertGap(PackageComponentGapItem gap) {
    Long existingId = findExistingGapId(gap);
    if (existingId == null) {
      gapItemMapper.insert(gap);
      return;
    }
    gap.setId(existingId);
    gapItemMapper.updateById(gap);
  }

  private Long findExistingGapId(PackageComponentGapItem gap) {
    if (gap == null
        || !StringUtils.hasText(gap.getPeriodMonth())
        || !StringUtils.hasText(gap.getPackageMaterialCode())
        || !StringUtils.hasText(gap.getGapType())) {
      return null;
    }
    var query = Wrappers.lambdaQuery(PackageComponentGapItem.class)
        .eq(PackageComponentGapItem::getPeriodMonth, trimToNull(gap.getPeriodMonth()))
        .eq(PackageComponentGapItem::getPackageMaterialCode, trimToNull(gap.getPackageMaterialCode()))
        .eq(PackageComponentGapItem::getGapType, trimToNull(gap.getGapType()))
        .orderByDesc(PackageComponentGapItem::getId)
        .last("LIMIT 1");
    eqNullable(query, PackageComponentGapItem::getQuoteNo, gap.getQuoteNo());
    eqNullable(query, PackageComponentGapItem::getOaNo, gap.getOaNo());
    eqNullable(query, PackageComponentGapItem::getTopProductCode, gap.getTopProductCode());
    eqNullable(query, PackageComponentGapItem::getLineNo, gap.getLineNo());
    eqNullable(query, PackageComponentGapItem::getChildMaterialCode, gap.getChildMaterialCode());
    eqNullable(query, PackageComponentGapItem::getMissingMaterialCode, gap.getMissingMaterialCode());
    List<PackageComponentGapItem> existingRows = gapItemMapper.selectList(query);
    if (existingRows == null || existingRows.isEmpty()) {
      return null;
    }
    return existingRows.get(0).getId();
  }

  private <T> void eqNullable(
      com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<PackageComponentGapItem> query,
      com.baomidou.mybatisplus.core.toolkit.support.SFunction<PackageComponentGapItem, T> column,
      T value) {
    if (value instanceof String text) {
      String trimmed = trimToNull(text);
      if (trimmed == null) {
        query.isNull(column);
      } else {
        query.eq(column, trimmed);
      }
      return;
    }
    if (value == null) {
      query.isNull(column);
    } else {
      query.eq(column, value);
    }
  }

  private List<PackageComponentSnapshotDetail> buildDetails(
      PackageComponentSnapshot snapshot, List<BomRawHierarchy> children) {
    List<PackageComponentSnapshotDetail> details = new ArrayList<>(children.size());
    int lineNo = 1;
    for (BomRawHierarchy child : children) {
      PackageComponentSnapshotDetail detail = new PackageComponentSnapshotDetail();
      detail.setSnapshotId(snapshot.getId());
      detail.setPackageMaterialCode(snapshot.getPackageMaterialCode());
      detail.setPeriodMonth(snapshot.getPeriodMonth());
      detail.setLineNo(lineNo++);
      detail.setChildMaterialCode(child.getMaterialCode());
      detail.setChildMaterialName(child.getMaterialName());
      detail.setChildMaterialSpec(child.getMaterialSpec());
      detail.setChildShapeAttr(child.getShapeAttr());
      detail.setQtyPerParent(child.getQtyPerParent());
      detail.setQtyPerTop(child.getQtyPerTop());
      detail.setChildParentBaseQty(resolveParentBaseQty(child));
      detail.setSourceHierarchyId(child.getId());
      detail.setSourceParentCode(child.getParentCode());
      detail.setSourcePath(child.getPath());
      detail.setSourceSortSeq(child.getSortSeq());
      details.add(detail);
    }
    return details;
  }

  private BomRawHierarchy selectSourceParent(NormalizedRequest req) {
    List<BomRawHierarchy> rows =
        bomRawHierarchyMapper.selectList(
            Wrappers.<BomRawHierarchy>lambdaQuery()
                .eq(BomRawHierarchy::getMaterialCode, req.packageMaterialCode)
                .eq(req.sourceParentPath != null, BomRawHierarchy::getPath, req.sourceParentPath)
                .eq(req.sourceParentHierarchyId != null, BomRawHierarchy::getId, req.sourceParentHierarchyId)
                .eq(BomRawHierarchy::getPriceOrgCode, req.priceOrgCode)
                .eq(BomRawHierarchy::getSourceType, req.sourceType)
                .eq(StringUtils.hasText(req.topProductCode),
                    BomRawHierarchy::getTopProductCode, req.topProductCode)
                .eq(StringUtils.hasText(req.bomPurpose), BomRawHierarchy::getBomPurpose, req.bomPurpose)
                .le(req.asOfDate != null, BomRawHierarchy::getEffectiveFrom, req.asOfDate)
                .and(req.asOfDate != null,
                    w -> w.ge(BomRawHierarchy::getEffectiveTo, req.asOfDate)
                        .or()
                        .isNull(BomRawHierarchy::getEffectiveTo)));
    if (rows == null || rows.isEmpty()) {
      return null;
    }
    List<BomRawHierarchy> sorted = new ArrayList<>(rows);
    sorted.sort(Comparator
        .comparing((BomRawHierarchy r) -> r.getBuiltAt() == null ? LocalDateTime.MIN : r.getBuiltAt())
        .reversed()
        .thenComparing((BomRawHierarchy r) -> r.getId() == null ? Long.MIN_VALUE : r.getId(), Comparator.reverseOrder()));
    return sorted.get(0);
  }

  private List<BomRawHierarchy> selectDirectChildren(NormalizedRequest req, BomRawHierarchy parent) {
    Integer childLevel = parent.getLevel() == null ? null : parent.getLevel() + 1;
    List<BomRawHierarchy> rows =
        bomRawHierarchyMapper.selectList(
            Wrappers.<BomRawHierarchy>lambdaQuery()
                .eq(BomRawHierarchy::getTopProductCode, parent.getTopProductCode())
                .eq(BomRawHierarchy::getPriceOrgCode, req.priceOrgCode)
                .eq(BomRawHierarchy::getSourceType, parent.getSourceType())
                .eq(req.sourceParentPath != null, BomRawHierarchy::getBuildBatchId, parent.getBuildBatchId())
                .eq(StringUtils.hasText(parent.getBomPurpose()),
                    BomRawHierarchy::getBomPurpose, parent.getBomPurpose())
                .isNull(!StringUtils.hasText(parent.getBomPurpose()), BomRawHierarchy::getBomPurpose)
                .eq(BomRawHierarchy::getParentCode, parent.getMaterialCode())
                .eq(childLevel != null, BomRawHierarchy::getLevel, childLevel)
                .likeRight(StringUtils.hasText(parent.getPath()), BomRawHierarchy::getPath, parent.getPath())
                .le(req.asOfDate != null, BomRawHierarchy::getEffectiveFrom, req.asOfDate)
                .and(req.asOfDate != null,
                    w -> w.ge(BomRawHierarchy::getEffectiveTo, req.asOfDate)
                        .or()
                        .isNull(BomRawHierarchy::getEffectiveTo)));
    if (rows == null || rows.isEmpty()) {
      return List.of();
    }
    return rows.stream()
        .filter(r -> r.getId() == null || !r.getId().equals(parent.getId()))
        .sorted(Comparator
            .comparing((BomRawHierarchy r) -> r.getSortSeq() == null ? Integer.MAX_VALUE : r.getSortSeq())
            .thenComparing(r -> r.getPath() == null ? "" : r.getPath())
            .thenComparing(r -> r.getId() == null ? Long.MAX_VALUE : r.getId()))
        .toList();
  }

  private BigDecimal resolveParentBaseQty(BomRawHierarchy row) {
    return row.getFrozenU9ParentBaseQty() != null ? row.getFrozenU9ParentBaseQty()
        : com.sanhua.marketingcost.bom.U9BomBaseQuantity.read(bomU9SourceMapper, row);
  }

  private PackageComponentSnapshot selectByPackagePeriodAndTop(
      String packageMaterialCode, String periodMonth, String topProductCode, String priceOrgCode) {
    return snapshotMapper.selectOne(
        Wrappers.<PackageComponentSnapshot>lambdaQuery()
            .eq(PackageComponentSnapshot::getPackageMaterialCode, packageMaterialCode)
            .eq(PackageComponentSnapshot::getPriceOrgCode, priceOrgCode)
            .eq(PackageComponentSnapshot::getPeriodMonth, periodMonth)
            .eq(PackageComponentSnapshot::getSourceTopProductCode, topProductCode)
            .last("LIMIT 1"));
  }

  private List<PackageComponentSnapshotDetail> selectDetails(Long snapshotId) {
    if (snapshotId == null) {
      return List.of();
    }
    return snapshotDetailMapper.selectList(
        Wrappers.<PackageComponentSnapshotDetail>lambdaQuery()
            .eq(PackageComponentSnapshotDetail::getSnapshotId, snapshotId)
            .orderByAsc(PackageComponentSnapshotDetail::getLineNo));
  }

  private NormalizedRequest normalize(PackageSnapshotRequest request) {
    if (request == null) {
      throw new IllegalArgumentException("request 必填");
    }
    String packageMaterialCode = trimToNull(request.getPackageMaterialCode());
    if (packageMaterialCode == null) {
      throw new IllegalArgumentException("packageMaterialCode 必填");
    }
    String periodMonth = trimToNull(request.getPeriodMonth());
    if (periodMonth == null) {
      periodMonth = YearMonth.now().toString();
    }
    return new NormalizedRequest(
        packageMaterialCode,
        periodMonth,
        trimToNull(request.getQuoteNo()),
        trimToNull(request.getOaNo()),
        trimToNull(request.getTopProductCode()),
        requiredPriceOrgCode(request.getPriceOrgCode()),
        DEFAULT_BOM_PURPOSE,
        trimToNull(request.getSourceType()) == null ? DEFAULT_BOM_SOURCE_TYPE : trimToNull(request.getSourceType()),
        request.getAsOfDate(), trimToNull(request.getSourceParentPath()), request.getSourceParentHierarchyId());
  }

  private String requiredPriceOrgCode(String priceOrgCode) {
    if (!StringUtils.hasText(priceOrgCode)) {
      throw new IllegalArgumentException("priceOrgCode 必须由上游报价产品行传入");
    }
    return MaterialOrganization.fromPriceOrgCode(priceOrgCode).getPriceOrgCode();
  }

  private String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }

  private record NormalizedRequest(
      String packageMaterialCode,
      String periodMonth,
      String quoteNo,
      String oaNo,
      String topProductCode,
      String priceOrgCode,
      String bomPurpose,
      String sourceType,
      LocalDate asOfDate,
      String sourceParentPath,
      Long sourceParentHierarchyId) {}
}
