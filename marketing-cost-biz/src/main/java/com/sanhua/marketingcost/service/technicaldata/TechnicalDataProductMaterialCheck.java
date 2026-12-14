package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.service.quotebom.CurrentU9BomResult;
import com.sanhua.marketingcost.service.quotebom.MonthlyBomSnapshotDetailService;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.Year;
import java.time.YearMonth;
import java.util.List;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

@Component
public class TechnicalDataProductMaterialCheck {
  static final String PROPERTY_AVAILABLE = "PRODUCT_PROPERTY_AVAILABLE";
  static final String PROPERTY_MISSING = "PRODUCT_PROPERTY_MISSING";
  private final CostRunCacheLookupService properties;
  private final MaterialMasterRawMapper materials;
  private final AuxCostItemMapper auxiliaryCosts;
  private final MonthlyBomSnapshotDetailService monthly;
  private final QuoteBomSupplementDetailMapper drawingDetails;

  public TechnicalDataProductMaterialCheck(CostRunCacheLookupService properties, MaterialMasterRawMapper materials,
      AuxCostItemMapper auxiliaryCosts, MonthlyBomSnapshotDetailService monthly, QuoteBomSupplementDetailMapper drawingDetails) {
    this.properties = properties;
    this.materials = materials;
    this.auxiliaryCosts = auxiliaryCosts;
    this.monthly = monthly;
    this.drawingDetails = drawingDetails;
  }

  TechnicalDataSourceFact profile(QuoteBomReadContext context) {
    var type = TechnicalDataModuleType.PROFILE;
    if (ProductPropertyCoefficients.isPlateOrganization(context.materialOrganizationCode())) return plateProfile(context);
    try {
      int year = Year.now(CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
      String code = context.productCode();
      String model = context.productModel();
      if (StringUtils.hasText(code) && !ProductPropertyCoefficients.isModelOnly(code, model)) {
        String bare = materials.selectActiveBareCode(code.trim(), context.materialOrganizationCode());
        for (String candidate : ProductPropertyCoefficients.lookupCodes(code, bare)) {
          var property = properties.findProductProperty(candidate, year, context.businessUnitType());
          if (property == null) continue;
          if (ProductPropertyCoefficients.isPlate(property)) return plateProfile(context);
          if (!ProductPropertyCoefficients.isStandardClassification(property.getProductAttr())) {
            return missingProperty(context, year, candidate, "");
          }
          return fact(context, type, TechnicalDataAvailability.AVAILABLE, PROPERTY_AVAILABLE,
              "产品属性对照表已维护" + property.getProductAttr(), "PRODUCT_PROPERTY:" + property.getId() + ":" + property.getProductAttr());
        }
      }
      if (StringUtils.hasText(model)) {
        model = model.trim();
        var candidates = properties.findProductPropertiesByModel(model, year, context.businessUnitType());
        if (ProductPropertyCoefficients.allPlate(candidates)) return plateProfile(context);
        var match = ProductPropertyCoefficients.byModel(candidates,
            attribute -> properties.findProductPropertyCoefficient(attribute, year, context.businessUnitType()));
        if (match.suppliesClassification()) {
          var source = candidates.stream().map(row -> String.valueOf(row.getId())).collect(Collectors.joining(","));
          return fact(context, type, TechnicalDataAvailability.AVAILABLE, PROPERTY_AVAILABLE,
              "产品属性对照表按型号 " + model + " 匹配，系数 " + match.coefficient().stripTrailingZeros().toPlainString(),
              "PRODUCT_PROPERTY_MODEL:" + model + ":" + source);
        }
        if (match.conflicting()) {
          return missingProperty(context, year, model, "型号 " + model + " 对应多条产品属性且系数不一致，");
        }
      }
      return missingProperty(context, year, model == null ? code : model, "");
    } catch (RuntimeException error) {
      return error(context, type, "产品属性对照表查询失败，请重查");
    }
  }

  private TechnicalDataSourceFact plateProfile(QuoteBomReadContext context) {
    return fact(context, TechnicalDataModuleType.PROFILE, TechnicalDataAvailability.AVAILABLE, PROPERTY_AVAILABLE,
        "板换产品统一按系数 1.0 核算", "PRODUCT_PROPERTY:PLATE:1");
  }

  private TechnicalDataSourceFact missingProperty(QuoteBomReadContext context, int year, String identity, String reason) {
    return fact(context, TechnicalDataModuleType.PROFILE, TechnicalDataAvailability.MISSING, PROPERTY_MISSING,
        reason + ProductPropertyCoefficients.MISSING_MESSAGE, context.businessUnitType() + ":" + year + ":" + identity);
  }

  TechnicalDataSourceFact auxiliary(QuoteBomReadContext context) {
    var type = TechnicalDataModuleType.AUXILIARY;
    try {
      var rows = auxiliaryCosts.selectEffectiveAuxCostItems(YearMonth.parse(context.accountingMonth()).getYear(),
          List.of(context.productCode()), context.businessUnitType(), context.accountingMonth());
      if (!rows.isEmpty()) {
        if (rows.stream().anyMatch(row -> !StringUtils.hasText(row.getAuxSubjectCode())
            || !StringUtils.hasText(row.getAuxSubjectName()) || row.getUnitPrice() == null || row.getUnitPrice().signum() < 0))
          return error(context, type, "CMS 辅料的科目或金额不完整，请核实来源");
        return fact(context, type, TechnicalDataAvailability.AVAILABLE, "CMS_AUXILIARY_AVAILABLE",
            "已有本报价料号的 CMS 非包装辅料费用", "CMS_AUX:" + context.productCode() + ":" + context.accountingMonth());
      }
      return missing(context, type, "本报价料号没有有效的 CMS 非包装辅料费用，请补录辅料");
    } catch (RuntimeException error) {
      return error(context, type, "CMS 辅料查询失败，请重查");
    }
  }

  private record Line(String code, String category, BigDecimal quantity, String unit, String organization) {}

  TechnicalDataSourceFact solder(QuoteBomReadContext context, CurrentU9BomResult original,
      TechnicalBomSavedSourceQuery.Saved complete, Long drawingVersion, List<QuoteBomSupplementDetail> savedRows) {
    var type = TechnicalDataModuleType.SOLDER;
    try {
      List<Line> lines;
      String reference;
      if (original.status() == CurrentU9BomResult.Status.AVAILABLE) {
        var id = original.monthlySnapshotId();
        var rows = id == null ? monthly.readU9(context, original.syncBatchId(), original.subtreeRootId()) : monthly.load(id);
        if (rows.isEmpty()) return error(context, type, "已选定的 U9 BOM 缺少明细，请重新核实");
        reference = id == null ? "U9:" + original.syncBatchId() : "MONTHLY_BOM:" + id;
        return solderFromRows(context, rows, reference);
      } else if (complete != null) {
        return completeSolder(context, complete.bom(), "TECH_BOM:" + complete.version().getId());
      } else {
        reference = "DRAWING:" + drawingVersion;
        var rows = savedRows != null ? savedRows : drawingVersion == null ? List.<QuoteBomSupplementDetail>of()
            : drawingDetails.selectList(Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
                .eq(QuoteBomSupplementDetail::getSupplementVersionId, drawingVersion));
        lines = rows.stream().filter(row -> row.getLevel() != null && row.getLevel() > 0)
            .map(row -> new Line(row.getMaterialCode(), row.getMainCategoryCode(), row.getQtyPerTop(),
                row.getUnit(), context.materialOrganizationCode())).toList();
      }
      return checkSolderLines(context, lines, reference);
    } catch (RuntimeException error) {
      return error(context, type, "本次 BOM 焊料明细查询失败，请重查");
    }
  }

  TechnicalDataSourceFact solderFromRows(QuoteBomReadContext context, List<com.sanhua.marketingcost.entity.BomRawHierarchy> rows,
      String reference) {
    var lines = rows.stream().filter(row -> row.getLevel() != null && row.getLevel() > 0)
        .map(row -> new Line(row.getMaterialCode(), row.getMaterialCategory1(), row.getQtyPerTop(), row.getFrozenPricingUnit(),
            MaterialOrganization.fromPriceOrgCode(row.getPriceOrgCode()).getCode())).toList();
    return checkSolderLines(context, lines, reference);
  }

  TechnicalDataSourceFact completeSolder(QuoteBomReadContext context, TechnicalBomContent bom, String reference) {
    var lines = bom.nodes().stream().map(row -> new Line(row.resolvedMaterialCode(), row.categoryCode(),
        row.quantityPerTop(), row.purchasingUnit(), context.materialOrganizationCode())).toList();
    return checkSolderLines(context, lines, reference);
  }

  static boolean separateMaterials(List<TechnicalDataSourceFact> facts) {
    return facts.stream().anyMatch(f -> f.moduleType() == TechnicalDataModuleType.SOLDER &&
        java.util.Set.of("BOM_SOLDER_AVAILABLE", "SOLDER_SOURCE_ERROR", TechnicalDataGalleryReturnMaterials.MISSING).contains(f.reasonCode()));
  }

  private TechnicalDataSourceFact checkSolderLines(QuoteBomReadContext context, List<Line> lines, String reference) {
    var type = TechnicalDataModuleType.SOLDER;
    boolean found = false;
    for (var group : lines.stream().filter(row -> StringUtils.hasText(row.code()))
        .collect(Collectors.groupingBy(Line::organization)).entrySet()) {
      var lookups = group.getValue().stream().filter(row -> !StringUtils.hasText(row.category()) || !StringUtils.hasText(row.unit()))
          .map(Line::code).distinct().toList();
      var masters = lookups.isEmpty() ? java.util.Map.<String, MaterialMasterRaw>of() :
          materials.selectByLatestBatchAndCodes(lookups, null, group.getKey()).stream()
              .collect(Collectors.toMap(MaterialMasterRaw::getMaterialCode, Function.identity()));
      for (var row : group.getValue()) {
        var master = masters.get(row.code());
        String category = StringUtils.hasText(row.category()) ? row.category() : master == null ? null : master.getMainCategoryCode();
        if (!TechnicalDataSolderRules.eligible(category)) continue;
        String unit = StringUtils.hasText(row.unit()) ? row.unit() : master == null ? null : master.getUnit();
        try {
          TechnicalDataSolderRules.toKg(row.quantity(), unit);
        } catch (IllegalArgumentException invalid) {
          return missing(context, type, "焊料 " + row.code() + " 缺少可用于核算的单件用量或重量单位，请补录完整焊料明细");
        }
        found = true;
      }
    }
    return found ? fact(context, type, TechnicalDataAvailability.AVAILABLE, "BOM_SOLDER_AVAILABLE",
        "本次 BOM 已提供焊料和单件用量", reference)
        : missing(context, type, "本次 BOM 没有可用于核算的焊料明细，请到技术补录工作台补录焊料");
  }

  private TechnicalDataSourceFact missing(QuoteBomReadContext context, TechnicalDataModuleType type, String message) {
    return fact(context, type, TechnicalDataAvailability.MISSING, TechnicalDataGalleryReturnMaterials.MISSING, message, context.productCode());
  }

  private TechnicalDataSourceFact error(QuoteBomReadContext context, TechnicalDataModuleType type, String message) {
    return fact(context, type, TechnicalDataAvailability.ERROR, type.name() + "_SOURCE_ERROR", message, null);
  }

  private TechnicalDataSourceFact fact(QuoteBomReadContext context, TechnicalDataModuleType type,
      TechnicalDataAvailability availability, String reason, String message, String source) {
    return new TechnicalDataSourceFact(type, availability, reason, message, source, context.scanAt());
  }
}
