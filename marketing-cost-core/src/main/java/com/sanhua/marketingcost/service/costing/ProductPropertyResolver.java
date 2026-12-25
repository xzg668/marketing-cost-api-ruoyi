package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.CostRunFeeQuery;
import com.sanhua.marketingcost.dto.CostRunFeeQuery.PropertyContext;
import com.sanhua.marketingcost.dto.CostRunFeeQuery.PropertyFacts;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.entity.ProductPropertyRule;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.CostRunCacheLookupService;
import com.sanhua.marketingcost.service.pricing.monthly.AnnualUsageInput;
import java.math.BigDecimal;
import java.util.List;
import java.util.stream.Collectors;
import org.springframework.util.StringUtils;

/** 预览和核算共用同一分类。批量核算时所有数据只从该行已冻结的资料读取。 */
public final class ProductPropertyResolver {
  public static final String OEM_STANDARD_REFERENCE = "OEM_DEFAULT:标准品";
  public static final String OEM_STANDARD_REASON = "报价行已选 OEM，按标准品核算，系数 1.0";
  private static final String IMPORTED_CODE = "PRODUCT_PROPERTY:";
  private static final String IMPORTED_MODEL = "PRODUCT_PROPERTY_MODEL:";
  private static final Decision OEM_STANDARD = new Decision("标准品", BigDecimal.ONE,
      OEM_STANDARD_REASON + "；属性=标准品", OEM_STANDARD_REFERENCE, null);

  private final CostRunCacheLookupService properties;
  private final MaterialMasterRawMapper materials;
  private final CostRunPreparedInputs.Catalog prepared;
  private final int year;
  private final String unit;

  public ProductPropertyResolver(CostRunCacheLookupService properties, MaterialMasterRawMapper materials,
      CostRunPreparedInputs prepared, int year, String unit) {
    this.properties = properties;
    this.materials = materials;
    this.prepared = prepared == null ? null : prepared.fees();
    this.year = year;
    this.unit = unit;
  }

  public record Decision(String attribute, BigDecimal coefficient, String remark, String reference, String problem) {
    public boolean classified() {
      return problem == null && (ProductPropertyCoefficients.isCostingClassification(attribute)
          || "型号匹配（系数一致）".equals(attribute));
    }
  }

  private record Imported(String code, List<ProductProperty> rows) {
    String match(String model) {
      return code != null ? "属性匹配料号=" + code : "属性匹配型号=" + model + "；匹配记录=" + rows.size();
    }

    String reference(String model) {
      return (code == null ? IMPORTED_MODEL + model + ":" : IMPORTED_CODE)
          + rows.stream().map(p -> String.valueOf(p.getId())).collect(Collectors.joining(","));
    }
  }

  public static boolean isImportedCustomProduct(String reference) {
    return (reference.startsWith(IMPORTED_CODE) || reference.startsWith(IMPORTED_MODEL))
        && reference.endsWith(":" + ProductPropertyCoefficients.CUSTOM_PRODUCT);
  }

  public Decision resolve(String productCode, String productModel, String org, Long itemId, QuoteItemOem option) {
    if (option.enabled()) return OEM_STANDARD;
    if (ProductPropertyCoefficients.isPlateOrganization(org)) return plate("产品属性来源=板换组织");
    String model = StringUtils.hasText(productModel) ? productModel.trim() : null;
    String code = !StringUtils.hasText(productCode) || ProductPropertyCoefficients.isModelOnly(productCode, model)
        ? null : productCode.trim();
    var raw = prepared == null || code == null || org == null ? null
        : prepared.one(new CostRunFeeQuery.Material(code, org), MaterialMasterRaw.class);
    String bare = code == null || org == null ? null : prepared == null
        ? materials.selectActiveBareCode(code, org) : raw == null ? null : raw.getBareCode();
    // 兼容仅在属性表标明板换事业部的旧产品。普通导入分类不能覆盖特殊型号或 U9。
    var imported = imported(code, bare, model);
    if (ProductPropertyCoefficients.allPlate(imported.rows())) {
      return plate("产品属性来源=lp_product_property；" + imported.match(model));
    }
    var facts = facts(itemId, model);
    if (facts != null && facts.specialAttribute() != null) {
      String attr = facts.specialAttribute();
      return result(attr, annualCoefficient(attr), "产品属性来源=财务特殊型号配置；属性匹配型号=" + model,
          "SPECIAL_MODEL:" + facts.specialId());
    }
    BigDecimal pieces = facts == null ? null : new AnnualUsageInput(facts.annualVolume(), facts.annualUnit()).piecesIfKnown();
    boolean highVolume = pieces != null && pieces.compareTo(BigDecimal.valueOf(100_000)) >= 0;
    String quote = pieces == null ? "" : "；报价预计年用量（只）=" + pieces.toPlainString();
    if (org != null) {
      String attr = code == null ? null : prepared == null
          ? materials.selectActiveProductAttr(code, org) : raw == null ? null : raw.getProductAttr();
      var query = new CostRunFeeQuery.U9PropertyModel(model, org);
      var u9 = ProductPropertyCoefficients.matchU9(attr, model, () -> prepared == null
          ? materials.selectModelAttributes(List.of(query)) : prepared.require(query, MaterialMasterRawMapper.ModelAttribute.class));
      if (u9.conflicting()) return missing(u9.conflictMessage(model));
      if (u9.attribute() != null) {
        String identity = u9.byModel() ? "型号=" + model : "料号=" + code;
        String source = "产品属性来源=U9料品档案；属性匹配" + identity + "；档案值=" + u9.rawValue();
        String ref = "U9:" + org + ":" + identity + ":" + u9.rawValue();
        if ("非标品".equals(u9.attribute())) {
          if (highVolume) return promoted(source + quote, ref);
          source += quote;
          if (!imported.rows().isEmpty()) {
            long high = imported.rows().stream().filter(ProductPropertyCoefficients::reachesUsageThreshold).count();
            if (high > 0 && high != imported.rows().size()) {
              return missing("型号 " + model + " 对应多条导入年用量，按 10 万只判断的结果不一致，请核实产品属性对照表");
            }
            source += "；用量来源=lp_product_property；" + imported.match(model) + usage(imported.rows());
            if (high > 0) return promoted(source, ref);
          }
        }
        return result(u9.attribute(), annualCoefficient(u9.attribute()), source, ref);
      }
    }

    if (imported.rows().isEmpty()) return missing(ProductPropertyCoefficients.MISSING_MESSAGE);
    String source = "产品属性来源=lp_product_property；" + imported.match(model);
    String ref = imported.reference(model);
    if (imported.code() != null) {
      var row = imported.rows().getFirst();
      if ("非标品".equals(row.getProductAttr())) {
        source += quote;
        if (highVolume) return promoted(source, ref);
        source += usage(imported.rows());
        if (ProductPropertyCoefficients.reachesUsageThreshold(row)) return promoted(source, ref);
      }
      var coefficient = prepared == null && row.getCoefficient() != null ? row.getCoefficient() : annualCoefficient(row.getProductAttr());
      return result(row.getProductAttr(), coefficient, source, ref);
    }
    var match = ProductPropertyCoefficients.byModel(imported.rows(), this::annualCoefficient, highVolume);
    if (match.conflicting()) return missing("型号 " + model + " 对应多条产品属性且系数不一致，"
        + ProductPropertyCoefficients.MISSING_MESSAGE);
    if (match.coefficient() == null) return missing("型号 " + model + " 缺少本年度产品属性规则");
    if (imported.rows().stream().anyMatch(row -> "非标品".equals(row.getProductAttr()))) {
      source += quote + (highVolume ? "" : usage(imported.rows()));
      if ("标准品".equals(match.attribute())) source += "；原属性=非标品；年用量达到10万只";
    }
    return result(match.attribute() == null ? "型号匹配（系数一致）" : match.attribute(), match.coefficient(), source, ref);
  }

  private PropertyFacts facts(Long itemId, String model) {
    if (itemId == null && model == null) return null;
    var query = new PropertyContext(itemId, unit, model);
    if (prepared != null) return prepared.one(query, PropertyFacts.class);
    var rows = properties.readPropertyFacts(List.of(query));
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private Imported imported(String code, String bare, String model) {
    for (String candidate : ProductPropertyCoefficients.lookupCodes(code, bare)) {
      var row = prepared == null ? properties.findProductProperty(candidate, year, unit)
          : prepared.one(new CostRunFeeQuery.Property(year, candidate, unit), ProductProperty.class);
      if (row != null) return new Imported(candidate, List.of(row));
    }
    if (model == null || !StringUtils.hasText(unit)) return new Imported(null, List.of());
    var rows = prepared == null ? properties.findProductPropertiesByModel(model, year, unit)
        : prepared.require(new CostRunFeeQuery.PropertyModel(year, model, unit), ProductProperty.class);
    return new Imported(null, rows);
  }

  private BigDecimal annualCoefficient(String attr) {
    if (!StringUtils.hasText(attr) || !StringUtils.hasText(unit)) return null;
    if (prepared == null) return properties.findProductPropertyCoefficient(attr, year, unit);
    var rule = prepared.one(new CostRunFeeQuery.PropertyRule(year, attr, unit), ProductPropertyRule.class);
    return ProductPropertyCoefficients.from(rule, attr, year);
  }

  private static String usage(List<ProductProperty> rows) {
    var values = rows.stream().map(ProductProperty::getEstimatedAnnualUsageWan)
        .map(value -> value == null ? "未填" : value.stripTrailingZeros().toPlainString()).distinct().limit(4).toList();
    return "；预计年用量（万只）=" + String.join("/", values);
  }

  private Decision promoted(String source, String ref) {
    return result("标准品", BigDecimal.ONE, source + "；原属性=非标品；年用量达到10万只", ref);
  }

  private Decision plate(String source) {
    return result("标准品", BigDecimal.ONE, source + "；板换产品统一按系数 1.0 核算", "PRODUCT_PROPERTY:PLATE");
  }

  private Decision result(String attr, BigDecimal coefficient, String source, String ref) {
    return new Decision(attr, coefficient, source + "；属性=" + attr + "；规则年度=" + year, ref + ":" + attr, null);
  }

  private static Decision missing(String reason) {
    return new Decision(null, null, null, null, reason);
  }
}
