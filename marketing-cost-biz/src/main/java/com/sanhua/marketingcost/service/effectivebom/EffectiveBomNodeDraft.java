package com.sanhua.marketingcost.service.effectivebom;

import com.sanhua.marketingcost.enums.QuoteMaterialShape;
import com.sanhua.marketingcost.service.materialshape.MaterialQuoteShapeSource;
import java.math.BigDecimal;

/** 尚未落库的最终有效 BOM 节点快照。 */
public record EffectiveBomNodeDraft(
    String nodeKey,
    String parentNodeKey,
    Integer nodeLevel,
    Integer sortSeq,
    String nodePath,
    String materialCode,
    String materialName,
    String materialSpec,
    String priceOrgCode,
    BigDecimal qtyPerParent,
    BigDecimal qtyPerTop,
    String sourceMaterialShape,
    QuoteMaterialShape effectiveMaterialShape,
    MaterialQuoteShapeSource shapeResolutionSource,
    Long shapePolicyId,
    String shapePolicyFingerprint,
    Long selectedSupplierRatioId,
    String selectedSupplierCode,
    String selectedSupplierName,
    BigDecimal selectedSupplyRatio,
    String alternativeGroupKey,
    String alternativeChildType,
    String alternativeSelectionSource,
    String sourceBomType,
    String sourceBomBatchId,
    Long sourceHierarchyId,
    String sourceNodePath,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    String materialUnit) {
  public EffectiveBomNodeDraft(
    String nodeKey,
    String parentNodeKey,
    Integer nodeLevel,
    Integer sortSeq,
    String nodePath,
    String materialCode,
    String materialName,
    String materialSpec,
    String priceOrgCode,
    BigDecimal qtyPerParent,
    BigDecimal qtyPerTop,
    String sourceMaterialShape,
    QuoteMaterialShape effectiveMaterialShape,
    MaterialQuoteShapeSource shapeResolutionSource,
    Long shapePolicyId,
    String shapePolicyFingerprint,
    Long selectedSupplierRatioId,
    String selectedSupplierCode,
    String selectedSupplierName,
    BigDecimal selectedSupplyRatio,
    String alternativeGroupKey,
    String alternativeChildType,
    String alternativeSelectionSource,
    String sourceBomType,
    String sourceBomBatchId,
    Long sourceHierarchyId,
    String sourceNodePath) {
    this(nodeKey, parentNodeKey, nodeLevel, sortSeq, nodePath, materialCode, materialName, materialSpec, priceOrgCode, qtyPerParent, qtyPerTop, sourceMaterialShape, effectiveMaterialShape, shapeResolutionSource, shapePolicyId, shapePolicyFingerprint, selectedSupplierRatioId, selectedSupplierCode, selectedSupplierName, selectedSupplyRatio, alternativeGroupKey, alternativeChildType, alternativeSelectionSource, sourceBomType, sourceBomBatchId, sourceHierarchyId, sourceNodePath, null);
  }
}
