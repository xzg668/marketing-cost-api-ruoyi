package com.sanhua.marketingcost.dto.technicaldata;

import java.math.BigDecimal;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.sanhua.marketingcost.dto.costing.ProductFeeAmountSerializer;
import java.time.LocalDateTime;
import java.util.List;

/** 新模块的固定版本内容。来源标识和本次值分开，null 表示尚未填写，不能等同于零。 */
public final class TechnicalDataSupplementContent {
  private TechnicalDataSupplementContent() {}

  public record ProductFees(
      Boolean includesNewToolingMouldCertificationFee,
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitToolingFee, @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitMouldFee,
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitCertificationFee, String currency,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitDepreciationFee,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Integer encodingVersion) implements ProductFeeAmountSerializer.VersionedFees {}

  public record DrawingBom(
      Long sourceVersionId, Long supplementVersionId, String materialMatchStatus,
      List<DrawingNode> nodes,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      DrawingEvidence evidence) {
    public DrawingBom { nodes = immutable(nodes); }
  }

  public record DrawingEvidence(Long oaFormItemId, String accountingMonth, String drawingNo,
      String fileSha256, String requestId, LocalDateTime acquiredAt,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String sourceType,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Long drawingResultId) {
    /** 旧冻结快照维持原字段和序列化指纹。 */
    public DrawingEvidence(Long oaFormItemId, String accountingMonth, String drawingNo,
        String fileSha256, String requestId, LocalDateTime acquiredAt) {
      this(oaFormItemId, accountingMonth, drawingNo, fileSha256, requestId, acquiredAt, null, null);
    }
  }

  public record DrawingNode(
      String itemKey, String parentItemKey, String sourceNodeId,
      String materialNo, String drawingNo, String name, String specification,
      BigDecimal quantityPerParent, String unit, String matchStatus,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal sourceWeight,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String sourceWeightUnit,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String sourceMaterial,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String sourceRemark) {}

  public record Manufacturing(List<RawMaterial> items,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      ManufacturingEvidence evidence,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
      List<DrawingSupply> supplies,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
      List<MakePartUsage> makePartUsages) {
    public Manufacturing(List<RawMaterial> items, ManufacturingEvidence evidence) { this(items, evidence, List.of()); }
    public Manufacturing(List<RawMaterial> items, ManufacturingEvidence evidence, List<DrawingSupply> supplies) {
      this(items, evidence, supplies, List.of());
    }
    /** 仅对本次取价合并两类投料，不参与图库组树和跨产品复用。 */
    public List<RawMaterial> pricingMaterials() {
      if (makePartUsages.isEmpty()) return items;
      return java.util.stream.Stream.concat(items.stream(), makePartUsages.stream().map(MakePartUsage::material)).toList();
    }
    public Manufacturing {
      items = immutable(items);
      supplies = supplies == null ? List.of() : List.copyOf(supplies);
      makePartUsages = makePartUsages == null ? List.of() : List.copyOf(makePartUsages);
    }
  }

  /** 已有下级的自制件按结算位置和原投料分别更正。未修改的行继续取原来源。 */
  public record MakePartUsage(String parentPath, String originalMaterialNo, RawMaterial material) {
    public static String key(String parentPath, String originalMaterialNo) {
      return parentPath + "#MATERIAL:" + originalMaterialNo;
    }
  }

  public record DrawingSupply(Long sourceNodeId, String drawingNo, String name, String mode, String unit,
      String itemNo, boolean catalogMatched,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal quantityPerParent) {
    public DrawingSupply(Long sourceNodeId, String drawingNo, String name, String mode, String unit,
        String itemNo, boolean catalogMatched) {
      this(sourceNodeId, drawingNo, name, mode, unit, itemNo, catalogMatched, null);
    }
  }

  public record ManufacturingEvidence(Long oaFormItemId, String accountingMonth,
      Long drawingSourceVersionId, String sourceFingerprint, LocalDateTime checkedAt) {}

  /** 原始单重仍在来源证据中。更正值和实际操作人随本行冻结，不由客户端声明。 */
  public record NetWeightChange(BigDecimal beforeG, BigDecimal afterG, Long changedBy,
      String changedByName, LocalDateTime changedAt,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
      boolean inherited) {
    public NetWeightChange(BigDecimal beforeG, BigDecimal afterG, Long changedBy, String changedByName,
        LocalDateTime changedAt) {
      this(beforeG, afterG, changedBy, changedByName, changedAt, false);
    }
  }

  public record ManufacturingNodeEvidence(String parentName, String parentDrawingNo,
      BigDecimal parentQuantity, BigDecimal sourceNetWeight, String sourceNetWeightUnit,
      String rawMaterialName, String rawMaterialSpec, String scrapStatus,
      List<ManufacturingScrap> scrapMappings,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean manualRaw,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean manualNetWeight,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean manualScrap,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String processType,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String rawMaterialModel,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean manualDrawingNo,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT) boolean manualModel,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String materialBasis,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) NetWeightChange netWeightChange) {
    public ManufacturingNodeEvidence(String name, String drawing, BigDecimal quantity, BigDecimal weight,
        String weightUnit, String rawName, String spec, String status, List<ManufacturingScrap> mappings,
        boolean manualRaw, boolean manualNetWeight, boolean manualScrap, String processType,
        String rawMaterialModel, boolean manualDrawingNo, boolean manualModel) {
      this(name, drawing, quantity, weight, weightUnit, rawName, spec, status, mappings, manualRaw,
          manualNetWeight, manualScrap, processType, rawMaterialModel, manualDrawingNo, manualModel, null, null);
    }
    public ManufacturingNodeEvidence(String name, String drawing, BigDecimal quantity, BigDecimal weight,
        String weightUnit, String rawName, String spec, String status, List<ManufacturingScrap> mappings,
        boolean manualRaw, boolean manualNetWeight, boolean manualScrap, String processType) {
      this(name, drawing, quantity, weight, weightUnit, rawName, spec, status, mappings,
          manualRaw, manualNetWeight, manualScrap, processType, null, false, false);
    }
    public ManufacturingNodeEvidence(String name, String drawing, BigDecimal quantity, BigDecimal weight,
        String weightUnit, String rawName, String spec, String status, List<ManufacturingScrap> mappings,
        boolean manualRaw, boolean manualNetWeight, boolean manualScrap) {
      this(name, drawing, quantity, weight, weightUnit, rawName, spec, status, mappings, manualRaw, manualNetWeight, manualScrap, null);
    }
    public ManufacturingNodeEvidence(String parentName, String parentDrawingNo, BigDecimal parentQuantity,
        BigDecimal sourceNetWeight, String sourceNetWeightUnit, String rawMaterialName, String rawMaterialSpec,
        String scrapStatus, List<ManufacturingScrap> scrapMappings) {
      this(parentName, parentDrawingNo, parentQuantity, sourceNetWeight, sourceNetWeightUnit, rawMaterialName,
          rawMaterialSpec, scrapStatus, scrapMappings, false, false, false);
    }
    public ManufacturingNodeEvidence { scrapMappings = immutable(scrapMappings); }
    public ManufacturingNodeEvidence withNetWeightChange(NetWeightChange change) {
      return new ManufacturingNodeEvidence(parentName, parentDrawingNo, parentQuantity, sourceNetWeight,
          sourceNetWeightUnit, rawMaterialName, rawMaterialSpec, scrapStatus, scrapMappings, manualRaw,
          manualNetWeight, manualScrap, processType, rawMaterialModel, manualDrawingNo, manualModel,
          materialBasis, change);
    }
  }

  public record ManufacturingScrap(String materialNo, String name, String unit,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String entryMode) {
    public ManufacturingScrap(String materialNo, String name, String unit) {
      this(materialNo, name, unit, null);
    }

    public static ManufacturingScrap fromMapping(com.sanhua.marketingcost.entity.MaterialScrapRef row) {
      return new ManufacturingScrap(row.getScrapCode(), row.getScrapName(), row.getScrapUnit(),
          "TECHNICAL".equals(row.getSourceType()) ? "APPROVED" : null);
    }
  }

  public record RawMaterial(
      String itemKey, String parentSourceNodeId, Long sourceVersionId,
      String parentMaterialNo, String rawMaterialNo, String rawMaterialDrawingNo,
      BigDecimal netWeightKg, BigDecimal quantityPerParent, String unit,
      String sourceReference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal grossWeightKg,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal netLengthMm,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      ManufacturingNodeEvidence evidence) {
    public RawMaterial withNetWeightChange(NetWeightChange change) {
      return new RawMaterial(itemKey, parentSourceNodeId, sourceVersionId, parentMaterialNo,
          rawMaterialNo, rawMaterialDrawingNo, change.afterG().movePointLeft(3), quantityPerParent,
          unit, sourceReference, grossWeightKg, netLengthMm, evidence.withNetWeightChange(change));
    }
  }

  public record Packaging(
      String referenceMaterialNo, String parentMaterialNo,
      BigDecimal sourceParentQuantity, BigDecimal parentQuantity,
      String parentQuantityUnit, String sourceReference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String entryMode,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataPackageReferenceResponse.Evidence source,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal parentBaseQuantity,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String quantityBasis,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal directAmount) {
    public Packaging(String referenceMaterialNo, String parentMaterialNo, BigDecimal sourceParentQuantity,
        BigDecimal parentQuantity, String parentQuantityUnit, String sourceReference, String entryMode,
        TechnicalDataPackageReferenceResponse.Evidence source, BigDecimal parentBaseQuantity, String quantityBasis) {
      this(referenceMaterialNo, parentMaterialNo, sourceParentQuantity, parentQuantity, parentQuantityUnit,
          sourceReference, entryMode, source, parentBaseQuantity, quantityBasis, null);
    }
  }

  public record PackageItemEvidence(String kind, String model, Long parentNodeId, Long sourceNodeId,
      String sourceTopProductCode, String sourceVersion, String sourcePath, String sourceFingerprint,
      BigDecimal sourceQuantity, String sourceUnit,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal confirmedUnitPrice) {
    public PackageItemEvidence(String kind, String model, Long parentNodeId, Long sourceNodeId,
        String sourceTopProductCode, String sourceVersion, String sourcePath, String sourceFingerprint,
        BigDecimal sourceQuantity, String sourceUnit) {
      this(kind, model, parentNodeId, sourceNodeId, sourceTopProductCode, sourceVersion,
          sourcePath, sourceFingerprint, sourceQuantity, sourceUnit, null);
    }

    public PackageItemEvidence withPrice(BigDecimal price) {
      return new PackageItemEvidence(kind, model, parentNodeId, sourceNodeId, sourceTopProductCode,
          sourceVersion, sourcePath, sourceFingerprint, sourceQuantity, sourceUnit, price);
    }
  }

  public record Solder(List<SolderItem> items,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String entryMode,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataSolderSource.ReferenceEvidence reference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry vacuum) {
    public Solder(List<SolderItem> items, String entryMode, TechnicalDataSolderSource.ReferenceEvidence reference) {
      this(items, entryMode, reference, null);
    }

    public Solder { items = immutable(items); }
  }

  public record SolderItem(
      String itemKey, String materialNo, String drawingNo,
      BigDecimal quantityPerProduct, String unit, String sourceReference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String name,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataSolderSource.ItemEvidence evidence) {}

  public record NetLoss(
      String bareMaterialNo, BigDecimal rate, String entryMode, String sourceReference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataNetLossReference reference) {}

  public record Prices(List<PriceItem> items) {
    public Prices { items = immutable(items); }
  }

  public record PriceItem(
      String itemKey, String materialNo, String organizationCode,
      String unit, String currency, String entryMode, BigDecimal unitPrice,
      String formula, String referenceMaterialNo, String sourceReference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      PriceParameters parameters,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      TechnicalDataPriceReference reference,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String notes,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String specification,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String name) {
    public PriceItem(String itemKey,String materialNo,String organizationCode,String unit,String currency,String entryMode,
        BigDecimal unitPrice,String formula,String referenceMaterialNo,String sourceReference,PriceParameters parameters,
        TechnicalDataPriceReference reference,String notes) {
      this(itemKey,materialNo,organizationCode,unit,currency,entryMode,unitPrice,formula,referenceMaterialNo,sourceReference,parameters,reference,notes,null,null);
    }
    public String claimKey(String businessUnit) { return TechnicalDataPriceIdentity.claim(materialNo,specification,organizationCode,businessUnit,unit,currency); }
    public String label() { return materialNo==null || materialNo.isBlank()?specification:materialNo; }
  }

  public record PriceParameters(BigDecimal blankWeight, BigDecimal netWeight,
      String weightUnit, BigDecimal processFee, BigDecimal agentFee, String feeUnit) {}

  public record SourceFactSnapshot(
      String moduleType, String availability, String reasonCode, String reason,
      String sourceReference, LocalDateTime checkedAt) {}

  public record Dependency(String moduleType, String sourceModuleType, Long sourceVersionId, String contentHash) {}

  public record SourceSnapshot(String productSourceJson, List<SourceFactSnapshot> modules,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
      List<Dependency> dependencies) {
    public SourceSnapshot(String productSourceJson, List<SourceFactSnapshot> modules) { this(productSourceJson, modules, List.of()); }
  }

  public record SupplementSnapshot(
      TechnicalDataSupplementContent.ProductFees productFees,
      TechnicalDataSupplementContent.DrawingBom drawingBom,
      TechnicalDataSupplementContent.Manufacturing manufacturing,
      TechnicalDataSupplementContent.Packaging packaging,
      TechnicalDataSupplementContent.Solder solder,
      TechnicalDataSupplementContent.NetLoss netLoss,
      TechnicalDataSupplementContent.Prices prices,
      SourceSnapshot sources,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      com.sanhua.marketingcost.service.platematerial.PlateMaterialSnapshot plateMaterial,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomContent technicalBom) {}

  private static <T> List<T> immutable(List<T> values) {
    return values == null ? null : List.copyOf(values);
  }
}
