package com.sanhua.marketingcost.service.quotebom;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

/** 将财务已审核的电子图库 BOM 固化到统一原始层，供最终有效 BOM 按批次读取。 */
@Service
public class ApprovedElectronicBomRawSnapshotPublisher {
  public static final String SOURCE_TYPE = "E_DRAWING";
  public static final String BATCH_PREFIX = "SUPPLEMENT_VERSION:";
  private static final String DEFAULT_PURPOSE = "主制造";

  private final QuoteBomSupplementDetailMapper detailMapper;
  private final BomRawHierarchyMapper rawMapper;

  public ApprovedElectronicBomRawSnapshotPublisher(
      QuoteBomSupplementDetailMapper detailMapper, BomRawHierarchyMapper rawMapper) {
    this.detailMapper = detailMapper;
    this.rawMapper = rawMapper;
  }

  public String publish(PublicationContext product) {
    if (product == null || product.supplementVersionId() == null
        || product.supplementVersionId() <= 0) {
      throw new IllegalArgumentException("电子图库BOM缺少补录版本");
    }
    String productCode =
        required(
            first(product.productCode(), product.temporaryProductKey()),
            "电子图库BOM缺少产品料号、型号或图号身份");
    String priceOrg = required(product.priceOrgCode(), "电子图库BOM缺少报价组织");
    String businessUnit = required(product.businessUnitType(), "电子图库BOM缺少业务单元");
    String batchId = BATCH_PREFIX + product.supplementVersionId();
    List<QuoteBomSupplementDetail> details = detailMapper.selectList(
        Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
            .eq(QuoteBomSupplementDetail::getSupplementVersionId, product.supplementVersionId())
            .orderByAsc(QuoteBomSupplementDetail::getLevel)
            .orderByAsc(QuoteBomSupplementDetail::getPath)
            .orderByAsc(QuoteBomSupplementDetail::getSortSeq)
            .orderByAsc(QuoteBomSupplementDetail::getLineNo));
    if (details == null || details.isEmpty()) {
      throw new IllegalStateException("已审核电子图库BOM没有明细");
    }
    List<BomRawHierarchy> existing = rawMapper.selectList(
        Wrappers.<BomRawHierarchy>lambdaQuery()
            .eq(BomRawHierarchy::getBuildBatchId, batchId)
            .eq(BomRawHierarchy::getPriceOrgCode, priceOrg)
            .eq(BomRawHierarchy::getTopProductCode, productCode));
    if (existing != null && !existing.isEmpty()) {
      if (existing.size() != details.size()) {
        throw new IllegalStateException("电子图库BOM原始快照不完整，禁止覆盖");
      }
      validateExisting(existing, details, product, productCode, priceOrg, businessUnit, batchId);
      return batchId;
    }

    Set<String> parentPaths = structuralParentPaths(details);
    Map<String, QuoteBomSupplementDetail> detailsByPath = details.stream().collect(Collectors.toMap(
        QuoteBomSupplementDetail::getPath, Function.identity()));
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    YearMonth approvedMonth = YearMonth.parse(required(
        product.accountingMonth(), "电子图库BOM缺少核算月份"));
    for (QuoteBomSupplementDetail detail : details.stream()
        .sorted(Comparator.comparing(
            row -> row.getLineNo() == null ? Integer.MAX_VALUE : row.getLineNo()))
        .toList()) {
      BomRawHierarchy row = toRaw(
          detail, product, productCode, priceOrg, businessUnit, batchId,
          parentPaths, detailsByPath, approvedMonth, now);
      rawMapper.insert(row);
    }
    return batchId;
  }

  private BomRawHierarchy toRaw(
      QuoteBomSupplementDetail detail,
      PublicationContext product,
      String productCode,
      String priceOrg,
      String businessUnit,
      String batchId,
      Set<String> parentPaths,
      Map<String, QuoteBomSupplementDetail> detailsByPath,
      YearMonth approvedMonth,
      LocalDateTime builtAt) {
    BomRawHierarchy row = new BomRawHierarchy();
    row.setPriceOrgCode(priceOrg);
    row.setTopProductCode(productCode);
    row.setMaterialCode(required(detail.getMaterialCode(), "电子图库BOM节点料号不能为空"));
    row.setParentCode(detail.getLevel() != null && detail.getLevel() == 0
        ? row.getMaterialCode()
        : required(detail.getParentCode(), "电子图库BOM父项料号不能为空"));
    row.setLevel(detail.getLevel());
    row.setPath(required(detail.getPath(), "电子图库BOM节点路径不能为空"));
    row.setSortSeq(detail.getSortSeq());
    row.setSourceU9RowId(detail.getSourceU9BomId() == null
        ? detail.getSourceRawHierarchyId()
        : detail.getSourceU9BomId());
    row.setSourceLineKey(sourceLineKey(product.supplementVersionId(), detail));
    row.setQtyPerParent(relativeQuantity(detail, detailsByPath));
    row.setQtyPerTop(detail.getQtyPerTop());
    if (technicalPricingRow(row)) row.setFrozenPricingUnit(required(detail.getUnit(), "技术用料缺少计价单位"));
    row.setMaterialName(detail.getMaterialName());
    row.setMaterialSpec(detail.getMaterialSpec());
    row.setShapeAttr(detail.getShapeAttr());
    row.setSourceCategory(detail.getSourceCategory());
    row.setCostElementCode(detail.getCostElementCode());
    row.setMaterialCategory1(detail.getMainCategoryCode());
    row.setBomPurpose(DEFAULT_PURPOSE);
    row.setBomVersion(first(detail.getBomVersion(), "ED-" + product.supplementVersionId()));
    row.setBomStatus("APPROVED");
    // 叶子身份属于结构位置，不能按料号推断：同一料号可能在一个分支是父件，
    // 在另一个分支又是末级采购件。
    row.setIsLeaf(parentPaths.contains(normalizePath(row.getPath())) ? 0 : 1);
    row.setEffectiveFrom(approvedMonth.atDay(1));
    row.setEffectiveTo(null);
    // source_type 表示整批正式来源。混合树里的 U9 展开节点仍属于电子图库补充批次；
    // source_u9_row_id 仅保留当时导入批次的来源记录，不用于重导入后的业务关联。
    // 不能标成正式 U9，否则后续 U9 首查
    // 会把这些无 U9 根节点的复制行误判成“存在但断根的正式 U9 BOM”。
    row.setSourceType(SOURCE_TYPE);
    row.setSourceImportBatchId(batchId);
    row.setBuildBatchId(batchId);
    row.setBuiltAt(builtAt);
    row.setBusinessUnitType(businessUnit);
    return row;
  }

  private BigDecimal relativeQuantity(QuoteBomSupplementDetail detail,
      Map<String, QuoteBomSupplementDetail> detailsByPath) {
    if (detail.getLevel() != null && detail.getLevel() == 0) return BigDecimal.ONE;
    // 统一原始层只保存相对父用量，不保存母件底数。图库明细已完成重量与 U9 底数换算，
    // 以累计用量反推相对用量，避免下游重新展开时把件数或底数再算一遍。
    QuoteBomSupplementDetail parent = detailsByPath.get(parentPath(detail.getPath()));
    if (parent == null || detail.getQtyPerTop() == null
        || parent.getQtyPerTop() == null || parent.getQtyPerTop().signum() <= 0) {
      throw new IllegalStateException("电子图库 BOM 缺少有效父项累计用量：" + detail.getMaterialCode());
    }
    return detail.getQtyPerTop().divide(parent.getQtyPerTop(), 16, RoundingMode.HALF_UP);
  }

  /** 当前报价准备价格时复用同一字段转换；只返回草稿，不发布原始层或审批版本。 */
  public List<BomRawHierarchy> preview(PublicationContext product, String batchId) {
    return hierarchy(product, batchId, previewDetails(product.supplementVersionId()), "DRAFT");
  }

  /** 图号只保存在组树明细中，转为核算行后无法从料号可靠还原。 */
  public List<QuoteBomSupplementDetail> previewDetails(Long versionId) {
    return detailMapper.selectList(Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
        .eq(QuoteBomSupplementDetail::getSupplementVersionId, versionId)
        .orderByAsc(QuoteBomSupplementDetail::getLineNo));
  }

  /** 已校验的调价来源直接使用已组树明细，不要求在公共原始层再存一份副本。 */
  public List<BomRawHierarchy> approvedRows(
      PublicationContext product, List<QuoteBomSupplementDetail> details) {
    return hierarchy(product, BATCH_PREFIX + product.supplementVersionId(), details, "APPROVED");
  }

  public List<BomRawHierarchy> preview(PublicationContext product,String batchId,List<QuoteBomSupplementDetail> details) {
    return hierarchy(product,batchId,details,"DRAFT");
  }

  private List<BomRawHierarchy> hierarchy(PublicationContext product, String batchId,
      List<QuoteBomSupplementDetail> details, String status) {
    if (details == null || details.isEmpty()) throw new IllegalStateException("电子图库版本没有已组树明细");
    Set<String> parents = structuralParentPaths(details);
    Map<String, QuoteBomSupplementDetail> detailsByPath = details.stream().collect(Collectors.toMap(
        QuoteBomSupplementDetail::getPath, Function.identity()));
    return details.stream().map(detail -> {
      var row = toRaw(detail, product, product.productCode(), product.priceOrgCode(),
          product.businessUnitType(), batchId, parents, detailsByPath, YearMonth.parse(product.accountingMonth()), null);
      row.setBomStatus(status);
      return row;
    }).toList();
  }

  private void validateExisting(
      List<BomRawHierarchy> existing,
      List<QuoteBomSupplementDetail> details,
      PublicationContext product,
      String productCode,
      String priceOrg,
      String businessUnit,
      String batchId) {
    Set<String> parentPaths = structuralParentPaths(details);
    Map<String, QuoteBomSupplementDetail> detailsByPath = details.stream().collect(Collectors.toMap(
        QuoteBomSupplementDetail::getPath, Function.identity()));
    YearMonth month = YearMonth.parse(required(
        product.accountingMonth(), "电子图库BOM缺少核算月份"));
    // 历史 source_line_key 曾包含 U9 行 ID；按已审核版本的结构路径校验，可兼容旧快照。
    Map<String, BomRawHierarchy> byPath = existing.stream().collect(Collectors.toMap(
        BomRawHierarchy::getPath, Function.identity()));
    for (QuoteBomSupplementDetail detail : details) {
      BomRawHierarchy expected = toRaw(
          detail, product, productCode, priceOrg, businessUnit, batchId,
          parentPaths, detailsByPath, month, null);
      BomRawHierarchy actual = byPath.get(expected.getPath());
      if (actual == null || !sameRaw(actual, expected)) {
        throw new IllegalStateException("电子图库BOM原始快照与已发布版本不一致，禁止覆盖");
      }
    }
  }

  private boolean sameRaw(BomRawHierarchy left, BomRawHierarchy right) {
    return Objects.equals(left.getPriceOrgCode(), right.getPriceOrgCode())
        && Objects.equals(left.getTopProductCode(), right.getTopProductCode())
        && Objects.equals(left.getParentCode(), right.getParentCode())
        && Objects.equals(left.getMaterialCode(), right.getMaterialCode())
        && Objects.equals(left.getLevel(), right.getLevel())
        && Objects.equals(left.getPath(), right.getPath())
        && Objects.equals(left.getSortSeq(), right.getSortSeq())
        && decimalEquals(left.getQtyPerParent(), right.getQtyPerParent())
        && decimalEquals(left.getQtyPerTop(), right.getQtyPerTop())
        && Objects.equals(left.getMaterialName(), right.getMaterialName())
        && Objects.equals(left.getMaterialSpec(), right.getMaterialSpec())
        && Objects.equals(left.getShapeAttr(), right.getShapeAttr())
        && Objects.equals(left.getSourceCategory(), right.getSourceCategory())
        && Objects.equals(left.getCostElementCode(), right.getCostElementCode())
        && Objects.equals(left.getMaterialCategory1(), right.getMaterialCategory1())
        && Objects.equals(left.getBomPurpose(), right.getBomPurpose())
        && Objects.equals(left.getBomVersion(), right.getBomVersion())
        && Objects.equals(left.getBomStatus(), right.getBomStatus())
        && Objects.equals(left.getIsLeaf(), right.getIsLeaf())
        && Objects.equals(left.getEffectiveFrom(), right.getEffectiveFrom())
        && Objects.equals(left.getEffectiveTo(), right.getEffectiveTo())
        && Objects.equals(left.getSourceType(), right.getSourceType())
        && Objects.equals(left.getSourceImportBatchId(), right.getSourceImportBatchId())
        && Objects.equals(left.getBuildBatchId(), right.getBuildBatchId())
        && Objects.equals(left.getBusinessUnitType(), right.getBusinessUnitType());
  }

  private boolean decimalEquals(BigDecimal left, BigDecimal right) {
    if (left == null || right == null) return left == right;
    return left.compareTo(right) == 0;
  }

  private Set<String> structuralParentPaths(List<QuoteBomSupplementDetail> details) {
    Set<String> result = new HashSet<>();
    for (QuoteBomSupplementDetail detail : details) {
      String parentPath = parentPath(detail == null ? null : detail.getPath());
      if (parentPath != null) {
        result.add(parentPath);
      }
    }
    return result;
  }

  private String parentPath(String path) {
    String normalized = normalizePath(path);
    if (normalized == null) {
      return null;
    }
    int separator = normalized.lastIndexOf('/', normalized.length() - 2);
    return separator <= 0 ? null : normalized.substring(0, separator + 1);
  }

  private String normalizePath(String path) {
    if (!StringUtils.hasText(path)) {
      return null;
    }
    String normalized = path.trim();
    return normalized.endsWith("/") ? normalized : normalized + "/";
  }

  private static boolean technicalPricingRow(BomRawHierarchy row) {
    return (row.getSourceLineKey() != null && row.getSourceLineKey().startsWith("TECH_RAW|"))
        || com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.isPriceCode(row.getMaterialCode());
  }

  public static boolean needsPricingUnit(BomRawHierarchy row) {
    return technicalPricingRow(row) && !StringUtils.hasText(row.getFrozenPricingUnit());
  }

  /** Raw hierarchy rows predate frozen units. Restore drawing declarations from the exact approved detail. */
  public void restorePricingUnits(String batch, List<BomRawHierarchy> rows) {
    if (batch == null || !batch.startsWith(BATCH_PREFIX)) return;
    var missing = rows.stream().filter(ApprovedElectronicBomRawSnapshotPublisher::needsPricingUnit).toList();
    if (missing.isEmpty()) return;
    long version = Long.parseLong(batch.substring(BATCH_PREFIX.length()));
    var details = detailMapper.selectList(Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
        .eq(QuoteBomSupplementDetail::getSupplementVersionId, version))
        .stream().collect(Collectors.toMap(QuoteBomSupplementDetail::getPath, Function.identity()));
    for (var row : missing) {
      var detail = details.get(row.getPath());
      if (!batch.equals(row.getBuildBatchId()) || detail == null || !Objects.equals(row.getMaterialCode(),detail.getMaterialCode())
          || !Objects.equals(row.getSourceLineKey(), sourceLineKey(version, detail)))
        throw new IllegalStateException("技术用料与已发布图库不一致，请重新核实");
      row.setFrozenPricingUnit(required(detail.getUnit(), "技术用料缺少计价单位"));
    }
  }

  private String sourceLineKey(Long versionId, QuoteBomSupplementDetail detail) {
    return first(detail.getNodeSourceType(), SOURCE_TYPE) + "|" + versionId + "|"
        + detail.getLineNo();
  }

  private String required(String value, String message) {
    if (!StringUtils.hasText(value)) throw new IllegalArgumentException(message);
    return value.trim();
  }

  private String first(String value, String fallback) {
    return StringUtils.hasText(value) ? value.trim() : fallback;
  }

  /** 正式BOM发布所需的最小身份，不携带任何协作任务实体。 */
  public record PublicationContext(
      Long supplementVersionId,
      String productCode,
      String temporaryProductKey,
      String priceOrgCode,
      String businessUnitType,
      String accountingMonth) {}
}
