package com.sanhua.marketingcost.dto;

import java.math.BigDecimal;
import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.sanhua.marketingcost.dto.costing.ProductFeeAmountSerializer;
import java.time.LocalDateTime;
import java.util.List;

/** Immutable, reviewed technical-data input selected for one costing object and month. */
public record EffectiveTechnicalDataInput(
    Long productId,
    Long versionId,
    Integer versionNo,
    String accountingMonth,
    String sourceType,
    String contentFingerprint,
    LocalDateTime retrievedAt,
    boolean packageRequired,
    boolean auxiliaryRequired,
    boolean salaryRequired,
    BigDecimal packageTotalAmount,
    BigDecimal auxiliaryTotalAmount,
    BigDecimal salaryTotalAmount,
    List<PackageLine> packageItems,
    List<AuxiliaryLine> auxiliaryItems,
    List<SalaryLine> salaryItems,
    ProductFees productFees,
    BigDecimal netLossRate,
    String productProperty,
    List<ModuleSource> moduleSources,
    List<MaterialLine> materialItems,
    List<PriceSource> priceSources,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    PlateMaterialEvidence plateMaterial,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    String auxiliaryProductCode,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    FurnaceCostSheet furnace) {

  public EffectiveTechnicalDataInput(Long productId, Long versionId, Integer versionNo,
      String accountingMonth, String sourceType, String contentFingerprint, LocalDateTime retrievedAt,
      boolean packageRequired, boolean auxiliaryRequired, boolean salaryRequired,
      BigDecimal packageTotalAmount, BigDecimal auxiliaryTotalAmount, BigDecimal salaryTotalAmount,
      List<PackageLine> packageItems, List<AuxiliaryLine> auxiliaryItems, List<SalaryLine> salaryItems,
      ProductFees productFees, BigDecimal netLossRate, String productProperty,
      List<ModuleSource> moduleSources, List<MaterialLine> materialItems, List<PriceSource> priceSources,
      PlateMaterialEvidence plateMaterial, String auxiliaryProductCode) {
    this(productId,versionId,versionNo,accountingMonth,sourceType,contentFingerprint,retrievedAt,
        packageRequired,auxiliaryRequired,salaryRequired,packageTotalAmount,auxiliaryTotalAmount,salaryTotalAmount,
        packageItems,auxiliaryItems,salaryItems,productFees,netLossRate,productProperty,moduleSources,
        materialItems,priceSources,plateMaterial,auxiliaryProductCode,null);
  }

  public EffectiveTechnicalDataInput(Long productId, Long versionId, Integer versionNo,
      String accountingMonth, String sourceType, String contentFingerprint, LocalDateTime retrievedAt,
      boolean packageRequired, boolean auxiliaryRequired, boolean salaryRequired,
      BigDecimal packageTotalAmount, BigDecimal auxiliaryTotalAmount, BigDecimal salaryTotalAmount,
      List<PackageLine> packageItems, List<AuxiliaryLine> auxiliaryItems, List<SalaryLine> salaryItems,
      ProductFees productFees, BigDecimal netLossRate, String productProperty,
      List<ModuleSource> moduleSources, List<MaterialLine> materialItems, List<PriceSource> priceSources,
      PlateMaterialEvidence plateMaterial) {
    this(productId,versionId,versionNo,accountingMonth,sourceType,contentFingerprint,retrievedAt,
        packageRequired,auxiliaryRequired,salaryRequired,packageTotalAmount,auxiliaryTotalAmount,salaryTotalAmount,
        packageItems,auxiliaryItems,salaryItems,productFees,netLossRate,productProperty,moduleSources,
        materialItems,priceSources,plateMaterial,null);
  }


  public static final String SOURCE_EFFECTIVE_VERSION = "QUOTE_TECH_EFFECTIVE_VERSION";

  public EffectiveTechnicalDataInput {
    packageItems = packageItems == null ? List.of() : List.copyOf(packageItems);
    auxiliaryItems = auxiliaryItems == null ? List.of() : List.copyOf(auxiliaryItems);
    salaryItems = salaryItems == null ? List.of() : List.copyOf(salaryItems);
    moduleSources = moduleSources == null ? List.of() : List.copyOf(moduleSources);
    materialItems = materialItems == null ? List.of() : List.copyOf(materialItems);
    priceSources = priceSources == null ? List.of() : List.copyOf(priceSources);
  }

  /** 旧四模块有效版本仍可读取；新九模块调用完整构造器，记录各模块实际来源。 */
  public EffectiveTechnicalDataInput(Long productId, Long versionId, Integer versionNo,
      String accountingMonth, String sourceType, String contentFingerprint, LocalDateTime retrievedAt,
      boolean packageRequired, boolean auxiliaryRequired, boolean salaryRequired,
      BigDecimal packageTotalAmount, BigDecimal auxiliaryTotalAmount, BigDecimal salaryTotalAmount,
      List<PackageLine> packageItems, List<AuxiliaryLine> auxiliaryItems, List<SalaryLine> salaryItems,
      ProductFees productFees, BigDecimal netLossRate) {
    this(productId,versionId,versionNo,accountingMonth,sourceType,contentFingerprint,retrievedAt,
        packageRequired,auxiliaryRequired,salaryRequired,packageTotalAmount,auxiliaryTotalAmount,salaryTotalAmount,
        packageItems,auxiliaryItems,salaryItems,productFees,netLossRate,null,List.of(),List.of());
  }

  public EffectiveTechnicalDataInput(Long productId, Long versionId, Integer versionNo,
      String accountingMonth, String sourceType, String contentFingerprint, LocalDateTime retrievedAt,
      boolean packageRequired, boolean auxiliaryRequired, boolean salaryRequired,
      BigDecimal packageTotalAmount, BigDecimal auxiliaryTotalAmount, BigDecimal salaryTotalAmount,
      List<PackageLine> packageItems, List<AuxiliaryLine> auxiliaryItems, List<SalaryLine> salaryItems,
      ProductFees productFees, BigDecimal netLossRate, String productProperty,
      List<ModuleSource> moduleSources, List<MaterialLine> materialItems) {
    this(productId, versionId, versionNo, accountingMonth, sourceType, contentFingerprint, retrievedAt,
        packageRequired, auxiliaryRequired, salaryRequired, packageTotalAmount, auxiliaryTotalAmount,
        salaryTotalAmount, packageItems, auxiliaryItems, salaryItems, productFees, netLossRate,
        productProperty, moduleSources, materialItems, List.of(), null);
  }

  /** Collected PROFILE evidence only; no material-specific price or fee rule is implied. */
  public record PlateMaterialEvidence(String mode, String material, String revision,
      String businessUnitType, String model, String materialOrganizationCode,
      Long mappingId, Integer mappingVersion, List<Long> materialMasterIds) {
    public PlateMaterialEvidence {
      materialMasterIds = materialMasterIds == null ? List.of() : List.copyOf(materialMasterIds);
    }
  }

  public record PriceSource(String materialNo, String priceType, Long priceRecordId,
      Long productId, Long versionId, Long approvedModuleVersionId, String contentFingerprint) {}

  /** 汇总版本仅作旧数据回退；共享模块记录其真正的批准来源。 */
  public Long sourceVersionId(String moduleType) {
    return moduleSources.stream().filter(source -> moduleType.equals(source.moduleType()))
        .map(ModuleSource::versionId).findFirst().orElse(versionId);
  }

  public String productFeeSourceModule() {
    return moduleSources.stream().anyMatch(source -> "PRODUCT_FEES".equals(source.moduleType()))
        ? "PRODUCT_FEES" : "PROFILE";
  }

  public record ModuleSource(String moduleType, Long productId, Long versionId,
      Long approvedModuleVersionId, String contentFingerprint,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
      boolean suppliesStandardClassification) {
    public ModuleSource(String moduleType, Long productId, Long versionId, Long approvedModuleVersionId, String contentFingerprint) {
      this(moduleType, productId, versionId, approvedModuleVersionId, contentFingerprint, false);
    }
  }

  /** 待进入正常 BOM/部品计价的数量，不在资料读取阶段复制参考单价或预算金额。 */
  public record MaterialLine(String moduleType, String itemKey, String materialNo, String name,
      BigDecimal quantityPerProduct, String unit, Long versionId,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      String specification,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
      boolean manualIdentity) {
    public String sourceSegment() {
      return materialNo + "@TECH_" + itemKey.replace(':', '_');
    }

    public MaterialLine(String moduleType, String itemKey, String materialNo, String name,
        BigDecimal quantityPerProduct, String unit, Long versionId) {
      this(moduleType, itemKey, materialNo, name, quantityPerProduct, unit, versionId, null, false);
    }
  }

  /** 最终有效 PROFILE 的四项可空单件金额；编码版本保留历史零值含义。 */
  public record ProductFees(
      Boolean hasAdditionalFees,
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitToolingFee,
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitMouldFee,
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitCertificationFee,
      String currency,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      @JsonSerialize(using = ProductFeeAmountSerializer.class) BigDecimal unitDepreciationFee,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      Integer encodingVersion) implements ProductFeeAmountSerializer.VersionedFees {}

  public record PackageLine(
      Long id,
      Integer lineNo,
      String materialNo,
      String name,
      BigDecimal quantity,
      String unit,
      BigDecimal unitPrice,
      BigDecimal amount) {}

  public record AuxiliaryLine(
      Long id,
      Integer lineNo,
      String subjectCode,
      String subjectName,
      String name,
      BigDecimal standardQuantity,
      String standardUnit,
      BigDecimal unitPrice,
      BigDecimal lossRate,
      BigDecimal amount,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      BigDecimal excludedSurfaceAmount) {
    public AuxiliaryLine(Long id, Integer lineNo, String subjectCode, String subjectName, String name,
        BigDecimal standardQuantity, String standardUnit, BigDecimal unitPrice, BigDecimal lossRate, BigDecimal amount) {
      this(id, lineNo, subjectCode, subjectName, name, standardQuantity, standardUnit, unitPrice, lossRate, amount, null);
    }
  }

  public record SalaryLine(
      Long id,
      Integer lineNo,
      String laborType,
      BigDecimal amount,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
      FinanceSalaryPeriod financePeriod) {
    public SalaryLine(Long id, Integer lineNo, String laborType, BigDecimal amount) {
      this(id, lineNo, laborType, amount, null);
    }
  }

  public record FinanceSalaryPeriod(String materialNo, String period, Long effectiveId,
      String operator, CostAmountComposition composition) {}
}
