package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.costing.CmsProductLookup;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingHybridBomService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.costing.ProductPropertyResolver;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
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
  @org.springframework.beans.factory.annotation.Autowired
  private CmsProductLookup cms;
  private final CostRunCacheLookupService properties;
  private final MaterialMasterRawMapper materials;
  private final AuxCostItemMapper auxiliaryCosts;
  private final MonthlyBomSnapshotDetailService monthly;
  private final ElectronicDrawingHybridBomService drawings;

  public TechnicalDataProductMaterialCheck(CostRunCacheLookupService properties, MaterialMasterRawMapper materials,
      AuxCostItemMapper auxiliaryCosts, MonthlyBomSnapshotDetailService monthly, ElectronicDrawingHybridBomService drawings) {
    this.properties = properties;
    this.materials = materials;
    this.auxiliaryCosts = auxiliaryCosts;
    this.monthly = monthly;
    this.drawings = drawings;
  }

  TechnicalDataSourceFact profile(QuoteBomReadContext context) {
    return profile(context, true);
  }

  TechnicalDataSourceFact profile(QuoteBomReadContext context, boolean needsClassification) {
    return profile(context, needsClassification, QuoteItemOem.ORDINARY);
  }

  TechnicalDataSourceFact profile(QuoteBomReadContext context, boolean needsClassification, QuoteItemOem oem) {
    var type = TechnicalDataModuleType.PROFILE;
    try {
      int year = Year.now(CostPricingPeriodUtils.BUSINESS_ZONE).getValue();
      String model = context.productModel();
      var result = new ProductPropertyResolver(properties, materials, null, year, context.businessUnitType())
          .resolve(context.productCode(), model, context.materialOrganizationCode(), context.oaFormItemId(), oem);
      if (result.problem() != null || (needsClassification && !result.classified())) {
        return fact(context, type, TechnicalDataAvailability.MISSING, PROPERTY_MISSING,
            result.problem() == null ? ProductPropertyCoefficients.MISSING_MESSAGE : result.problem(),
            context.businessUnitType() + ":" + year + ":" + (model == null ? context.productCode() : model));
      }
      String source = result.reference();
      String reason;
      if (ProductPropertyResolver.OEM_STANDARD_REFERENCE.equals(source)) reason = ProductPropertyResolver.OEM_STANDARD_REASON;
      else if (source.startsWith("PRODUCT_PROPERTY:PLATE:")) reason = "板换产品统一按标准品核算，系数 1.0";
      else if (source.startsWith("U9:")) reason = "U9 料品档案按" + (source.contains(":型号=")
          ? "型号 " + model : "料号 " + context.productCode()) + " 匹配，按" + result.attribute() + "核算";
      else if (source.startsWith("SPECIAL_MODEL:")) reason = "财务特殊型号 " + model + " 指定为" + result.attribute();
      else if (source.startsWith("PRODUCT_PROPERTY_MODEL:")) reason = "产品属性对照表按型号 " + model.trim()
          + " 匹配，按" + result.attribute() + "核算";
      else reason = "产品属性对照表已维护，按" + result.attribute() + "核算";
      return fact(context, type, TechnicalDataAvailability.AVAILABLE, PROPERTY_AVAILABLE, reason, source);
    } catch (RuntimeException error) {
      return error(context, type, "产品属性查询失败，请重查");
    }
  }

  CmsProductLookup.Match cmsProduct(QuoteBomReadContext context) {
    if (!ProductPropertyCoefficients.isModelOnly(context.productCode(),context.productModel()))
      return new CmsProductLookup.Match(context.productModel(), context.materialOrganizationCode(), List.of(), context.productCode(),false);
    return cms.inspect(context.oaFormItemId(),context.accountingMonth(),context.materialOrganizationCode(),
        context.productCode(),context.productModel());
  }

  static TechnicalDataSourceFact awaitingCms(QuoteBomReadContext context, TechnicalDataModuleType type) {
    return new TechnicalDataSourceFact(type, TechnicalDataAvailability.UNCONFIRMED, "CMS_PRODUCT_SELECTION",
        "型号 " + context.productModel() + " 对应多个成品，请选择工资和辅料使用的料号", null, context.scanAt());
  }

  TechnicalDataSourceFact auxiliary(QuoteBomReadContext context) {
    return auxiliary(context, null);
  }

  /** 只有本品没有有效科目才允许使用参考品。零金额是有效输入，异常数据不降级。 */
  TechnicalDataSourceFact auxiliary(QuoteBomReadContext context, TechnicalBomContent bom) {
    var type = TechnicalDataModuleType.AUXILIARY;
    try {
      var match = cmsProduct(context);
      if (match.awaitingChoice()) return awaitingCms(context, type);
      var code = match.selected();
      int year = YearMonth.parse(context.accountingMonth()).getYear();
      var rows = code == null ? List.<com.sanhua.marketingcost.dto.AuxCostItemDto>of()
          : auxiliaryCosts.selectEffectiveAuxCostItems(year, List.of(code), context.businessUnitType(), context.accountingMonth());
      String fallback = bom == null || bom.reference() == null ? null : bom.reference().productCode();
      boolean reference = rows.isEmpty() && StringUtils.hasText(fallback) && !fallback.equals(code);
      if (reference) {
        code = fallback;
        rows = auxiliaryCosts.selectEffectiveAuxCostItems(year, List.of(code), context.businessUnitType(), context.accountingMonth());
      }
      if (!rows.isEmpty()) {
        if (rows.stream().anyMatch(row -> !StringUtils.hasText(row.getAuxSubjectCode())
            || !StringUtils.hasText(row.getAuxSubjectName()) || row.getUnitPrice() == null || row.getUnitPrice().signum() < 0))
          return error(context, type, "CMS 辅料的科目或金额不完整，请核实来源");
        // 本品与参考品只采用其中一份辅料。有效零元同样表示 CMS 已提供用电依据。
        boolean power = PlateVacuumPower.applies(context.materialOrganizationCode())
            && rows.stream().anyMatch(row -> PlateVacuumPower.CMS_ELECTRICITY.equals(row.getAuxSubjectCode().trim()));
        String reason = reference ? "沿用参考成品 " + code + " 的 CMS 非包装辅料" : "已有本报价料号的 CMS 非包装辅料费用";
        return fact(context, type, TechnicalDataAvailability.AVAILABLE,
            power ? TechnicalVacuumPower.CMS_INCLUDED : "CMS_AUXILIARY_AVAILABLE",
            power ? reason + "，已含电费类，无需补录真空炉用电" : reason,
            "CMS_AUX:" + code + ":" + context.accountingMonth()).withCmsParent(code);
      }
      return missing(context, type, reference ? "本产品和参考成品均无生效的 CMS 非包装辅料，请补录辅料"
          : "本报价料号没有有效的 CMS 非包装辅料费用，请补录辅料");
    } catch (RuntimeException error) {
      return error(context, type, "CMS 辅料查询失败，请重查");
    }
  }

  private record Line(String code, String category, BigDecimal quantity, String unit, String organization) {}

  TechnicalDataSourceFact solder(QuoteBomReadContext context, CurrentU9BomResult original,
      TechnicalBomSavedSourceQuery.Saved complete, ElectronicDrawingWorkContext drawing, List<QuoteBomSupplementDetail> savedRows) {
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
        boolean composed = drawing != null && drawing.compositionFingerprint() != null;
        reference = "DRAWING:" + (composed ? drawing.sourceVersionId() : null);
        var rows = savedRows != null ? savedRows
            : composed ? drawings.materialDetails(drawing) : List.<QuoteBomSupplementDetail>of();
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
        row.quantityPerTop(), row.purchasingUnit(), row.reference() == null || row.reference().materialOrgCode() == null
            ? context.materialOrganizationCode() : row.reference().materialOrgCode())).toList();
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
          return error(context, type, "已识别焊料 " + row.code() + "，请核对这行的单件用量和重量单位");
        }
        found = true;
      }
    }
    return found ? fact(context, type, TechnicalDataAvailability.AVAILABLE, "BOM_SOLDER_AVAILABLE",
        "本次 BOM 已提供焊料和单件用量", reference)
        : missing(context, type, "本次 BOM 没有焊料，请确认是否使用焊料");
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
