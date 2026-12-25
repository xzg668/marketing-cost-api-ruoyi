package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Packaging;
import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PackageItemEvidence;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 保存 BOM 原始用量及包装组件底数，只在消费边界折算一次。 */
public final class TechnicalDataPackageRules {
  public static final String QUANTITY_BASIS = "PACKAGE_PARENT";
  public static final String DIRECT_AMOUNT = "DIRECT_AMOUNT";
  // 历史 MANUAL 行保留按规格取价的依据。新行以技术员填写的型号或图号作为取价料号。
  static final String MODEL_CODE = "MODEL_CODE";
  static final String UPLOAD_CODE = "UPLOAD_CODE";
  // 未关联本单固定补录价的上传值只供核对。历史版本的其他参考价不能当作本次上传值。
  static final String UPLOAD_PREVIEW = "UPLOAD_PREVIEW";
  static final String UPLOAD_FIXED = "UPLOAD_FIXED";

  // 旧表可能把独立斜杠原样保存。提交指纹仍读原文，仅在本次识别包装件时按图号取价。
  public static String priceCode(QuoteTechPackageItem item, PackageItemEvidence evidence) {
    return evidence != null && UPLOAD_CODE.equals(evidence.kind())
        ? uploadCode(item.getComponentMaterialNo(), evidence.model()) : item.getComponentMaterialNo();
  }

  static String uploadCode(String code, String model) {
    if (hasCode(code)) return code.trim();
    return hasCode(model) ? model.trim() : null;
  }

  private static boolean hasCode(String code) {
    return code != null && !code.isBlank() && !"/".equals(code.trim()) && !"／".equals(code.trim());
  }

  static BigDecimal uploadedUnitPrice(QuoteTechPackageItem row) {
    return UPLOAD_PREVIEW.equals(row.getPriceBasisType()) ? row.getReferenceUnitPrice() : null;
  }

  /** 包装表自身已提供取价编号和单位，无需用料品档案补全。 */
  public static boolean declaredCode(QuoteTechPackageItem item,
      PackageItemEvidence evidence) {
    return evidence != null && (UPLOAD_CODE.equals(evidence.kind())
        || MODEL_CODE.equals(evidence.kind()) && Objects.equals(item.getComponentMaterialNo(), evidence.model()));
  }

  static final Set<String> ENTRY_MODES = Set.of("MANUAL", "UPLOAD", "REFERENCE", DIRECT_AMOUNT);
  private static final String LEGACY_PARENT_UNIT = "包装组件/件产品";
  private TechnicalDataPackageRules() {}

  public static List<String> validate(Packaging packaging, List<QuoteTechPackageItem> items) {
    var issues = new ArrayList<String>();
    if (packaging == null || packaging.entryMode() == null) return List.of("请重新确认包装方式及母件底数，旧资料保留供对照");
    if (isDirectAmount(packaging)) {
      if (packaging.parentBaseQuantity() != null || packaging.source() != null || items != null && !items.isEmpty()) {
        return List.of("直接填写只需填写包装费用");
      }
      var amount = packaging.directAmount();
      if (amount == null) return List.of("请填写每件产品的包装费用");
      if (amount.signum() < 0) return List.of("包装费用不能小于 0");
      if (amount.stripTrailingZeros().scale() > 6 || amount.precision() - amount.scale() > 12) {
        return List.of("包装费用最多 12 位整数和 6 位小数");
      }
      return List.of();
    }
    if (!ENTRY_MODES.contains(packaging.entryMode())) issues.add("包装填写方式无效");
    if (packaging.directAmount() != null) issues.add("按子件计价时不能同时填写包装费用");
    if (usesPackageBase(packaging)) {
      if (!positive(packaging.parentBaseQuantity())) issues.add("请填写大于 0 的母件底数");
    } else {
      if (!positive(packaging.parentQuantity())) issues.add("历史母件用量不完整");
      if (packaging.quantityBasis() != null || !LEGACY_PARENT_UNIT.equals(packaging.parentQuantityUnit())) issues.add("包装用量口径不明确");
    }
    if ("REFERENCE".equals(packaging.entryMode()) && (packaging.source() == null
        || !Objects.equals(packaging.referenceMaterialNo(), packaging.source().topProductCode())
        || !Objects.equals(packaging.parentMaterialNo(), packaging.source().parentMaterialNo()))) issues.add("请选择明确的包装来源");
    if (items == null || items.isEmpty()) issues.add("请至少填写一条包装子件");
    var keys = new HashSet<List<String>>();
    if (items != null) for (var item : items) {
      String prefix = "第 " + item.getLineNo() + " 行";
      if (item.getComponentMaterialNo() == null || item.getComponentMaterialNo().isBlank()) issues.add(prefix + "缺少料号或型号");
      if (item.getComponentName() == null || item.getComponentName().isBlank()) issues.add(prefix + "缺少名称");
      if (!positive(item.getQuantity())) issues.add(prefix + "子件用量必须大于 0");
      if (item.getOriginalUnit() == null || item.getOriginalUnit().isBlank()) issues.add(prefix + "缺少单位");
      if (item.getStandardQuantity() == null || item.getQuantity().compareTo(item.getStandardQuantity()) != 0
          || !Objects.equals(item.getOriginalUnit(), item.getStandardUnit())
          || item.getConversionFactor() == null || item.getConversionFactor().compareTo(BigDecimal.ONE) != 0) issues.add(prefix + "请保存子件原始用量，不得提前折算");
      var identity = item.getSourceReferenceId() != null ? List.of("SOURCE", item.getSourceReferenceId())
          : List.of("MANUAL", Objects.toString(item.getComponentMaterialNo(), ""),
              Objects.toString(item.getComponentSpec(), ""), Objects.toString(item.getOriginalUnit(), ""));
      if (!keys.add(identity)) issues.add(prefix + "重复选择同一子件来源");
    }
    return List.copyOf(issues);
  }

  public static BigDecimal perProduct(Packaging packaging, QuoteTechPackageItem item) {
    if (packaging == null || !positive(item.getQuantity())) throw new IllegalArgumentException("包装用量不完整，不能计算每产品用量");
    if (usesPackageBase(packaging)) {
      if (!positive(packaging.parentBaseQuantity())) throw new IllegalArgumentException("母件底数必须大于 0");
      return item.getQuantity().divide(packaging.parentBaseQuantity(), 8, java.math.RoundingMode.HALF_UP);
    }
    // 已冻结历史按原快照解释，不能给旧的每件产品用量再次除底数。
    if (packaging.quantityBasis() != null || !LEGACY_PARENT_UNIT.equals(packaging.parentQuantityUnit())
        || !positive(packaging.parentQuantity())) throw new IllegalArgumentException("包装用量口径不明确");
    return packaging.parentQuantity().multiply(item.getQuantity());
  }

  public static boolean usesPackageBase(Packaging packaging) {
    return packaging != null && QUANTITY_BASIS.equals(packaging.quantityBasis());
  }

  public static boolean isDirectAmount(Packaging packaging) {
    return packaging != null && DIRECT_AMOUNT.equals(packaging.entryMode());
  }

  public static boolean canCalculate(Packaging packaging, QuoteTechPackageItem item) {
    return packaging != null && positive(item.getQuantity()) && (usesPackageBase(packaging)
        ? positive(packaging.parentBaseQuantity()) : packaging.quantityBasis() == null
            && LEGACY_PARENT_UNIT.equals(packaging.parentQuantityUnit()) && positive(packaging.parentQuantity()));
  }

  public static BigDecimal quantity(BigDecimal value, String label, boolean nullable) {
    if (value == null && nullable) return null;
    if (!positive(value)) throw new IllegalArgumentException(label + "必须大于 0");
    if (value.stripTrailingZeros().scale() > 8 || value.precision() - value.scale() > 12) throw new IllegalArgumentException(label + "最多 12 位整数和 8 位小数");
    return value;
  }
  private static boolean positive(BigDecimal value) { return value != null && value.signum() > 0; }
}
