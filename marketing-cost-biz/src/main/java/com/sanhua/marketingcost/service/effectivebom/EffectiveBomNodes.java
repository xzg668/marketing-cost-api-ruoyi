package com.sanhua.marketingcost.service.effectivebom;

import com.sanhua.marketingcost.entity.QuoteEffectiveBomNode;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.util.StringUtils;

/** One node projection shared by persisted variants and temporary settlement inputs. */
public final class EffectiveBomNodes {
  private EffectiveBomNodes() {}
  private static final Comparator<QuoteEffectiveBomNode> NODE_ORDER =
      Comparator.comparing(
              QuoteEffectiveBomNode::getNodePath,
              Comparator.nullsFirst(Comparator.naturalOrder()))
          .thenComparing(
              QuoteEffectiveBomNode::getNodeKey,
              Comparator.nullsFirst(Comparator.naturalOrder()));

  public static List<QuoteEffectiveBomNode> project(
      QuoteEffectiveBomPersistenceRequest request,
      String variantHash,
      String buildBatchId, LocalDateTime createdAt) {
    EffectiveBomVariantInput input = request.variantInput();
    Map<String, Long> selectionIds =
        request.alternativeSelectionIdByGroupKey();
    List<QuoteEffectiveBomNode> result = new ArrayList<>();
    Set<String> nodeKeys = new HashSet<>();
    for (EffectiveBomNodeDraft draft : input.buildResult().nodes()) {
      validateDraft(draft);
      if (!nodeKeys.add(draft.nodeKey())) {
        throw new IllegalArgumentException(
            "最终有效BOM节点键重复: " + draft.nodeKey());
      }
      QuoteEffectiveBomNode node = new QuoteEffectiveBomNode();
      node.setBuildBatchId(buildBatchId);
      node.setOriginMonthlySnapshotId(request.originMonthlySnapshotId());
      node.setEffectiveVariantHash(variantHash);
      node.setTopProductCode(normalize(input.topProductCode()));
      node.setCostPeriodMonth(normalize(input.costPeriodMonth()));
      node.setPriceOrgCode(
          normalize(draft.priceOrgCode()) == null
              ? normalize(input.priceOrgCode())
              : normalize(draft.priceOrgCode()));
      node.setNodeKey(draft.nodeKey());
      node.setParentNodeKey(draft.parentNodeKey());
      node.setNodeLevel(draft.nodeLevel());
      node.setSortSeq(draft.sortSeq());
      node.setNodePath(draft.nodePath());
      node.setMaterialCode(draft.materialCode());
      node.setMaterialName(draft.materialName());
      node.setMaterialSpec(draft.materialSpec());
      node.setMaterialUnit(draft.materialUnit());
      node.setQtyPerParent(draft.qtyPerParent());
      node.setQtyPerTop(draft.qtyPerTop());
      node.setSourceMaterialShape(draft.sourceMaterialShape());
      node.setEffectiveMaterialShape(draft.effectiveMaterialShape().name());
      node.setShapeResolutionSource(draft.shapeResolutionSource().name());
      node.setShapePolicyId(draft.shapePolicyId());
      node.setShapePolicyFingerprint(draft.shapePolicyFingerprint());
      node.setSelectedSupplierRatioId(draft.selectedSupplierRatioId());
      node.setSelectedSupplierCode(draft.selectedSupplierCode());
      node.setSelectedSupplierName(draft.selectedSupplierName());
      node.setSelectedSupplyRatio(draft.selectedSupplyRatio());
      node.setAlternativeGroupKey(draft.alternativeGroupKey());
      node.setAlternativeChildType(draft.alternativeChildType());
      node.setAlternativeSelectionId(
          selectionIds.get(draft.alternativeGroupKey()));
      node.setAlternativeSelectionSource(draft.alternativeSelectionSource());
      node.setSourceBomType(draft.sourceBomType());
      node.setSourceBomBatchId(draft.sourceBomBatchId());
      node.setSourceHierarchyId(draft.sourceHierarchyId());
      node.setSourceNodePath(draft.sourceNodePath());
      node.setCreatedAt(createdAt);
      node.setCreatedBy(request.createdBy());
      result.add(node);
    }
    result.sort(NODE_ORDER);
    return List.copyOf(result);
  }

  private static void validateDraft(EffectiveBomNodeDraft draft) {
    if (draft == null) {
      throw new IllegalArgumentException("最终有效BOM不能包含空节点");
    }
    requireText(draft.nodeKey(), "节点键");
    requireText(draft.nodePath(), "节点路径");
    if (!org.springframework.util.StringUtils.hasText(draft.materialCode()))
      requireText(draft.materialSpec(), "无料号节点规格");
    requireText(draft.sourceBomType(), "原始BOM类型");
    if (draft.nodeLevel() == null
        || draft.sortSeq() == null
        || draft.qtyPerParent() == null
        || draft.qtyPerTop() == null
        || draft.effectiveMaterialShape() == null
        || draft.shapeResolutionSource() == null) {
      throw new IllegalArgumentException(
          "最终有效BOM节点缺少层级、排序、数量或形态: " + draft.nodeKey());
    }
  }

  private static void requireText(String value, String field) {
    if (!StringUtils.hasText(value)) {
      throw new IllegalArgumentException(field + "不能为空");
    }
  }

  private static String normalize(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }
}
