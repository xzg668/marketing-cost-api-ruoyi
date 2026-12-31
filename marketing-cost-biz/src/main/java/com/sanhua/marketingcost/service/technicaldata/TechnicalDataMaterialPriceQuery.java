package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Solder;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 原材料、废料和焊料使用同一次取价检查；需求随当前明细重建，不另存一套缺价表。 */
@Service
@Transactional(readOnly = true)
public class TechnicalDataMaterialPriceQuery {
  public record PriceRequirement(String materialNo, String role, String status,
      BigDecimal unitPrice, String priceType, String message,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String priceUnit) {
    public PriceRequirement(String materialNo, String role, String status, BigDecimal unitPrice, String priceType, String message) {
      this(materialNo, role, status, unitPrice, priceType, message, null);
    }
  }
  private static final Logger log = LoggerFactory.getLogger(TechnicalDataMaterialPriceQuery.class);
  private final MakePartMaterialPriceResolveService prices;

  public TechnicalDataMaterialPriceQuery(MakePartMaterialPriceResolveService prices) {
    this.prices = prices;
  }

  /** Check each identified U9 purchase once, with the quotation's own month and price organization. */
  public List<PriceRequirement> checkDrawingPurchases(ElectronicDrawingWorkContext context, Collection<String> codes) {
    var demands = new LinkedHashMap<String, String>();
    for (String code : codes) {
      if (code != null && !code.isBlank()) demands.put(code.trim(), "DRAWING_PURCHASE");
    }
    return check(context.oaNo(), context.oaFormItemId(), context.accountingMonth(),
        context.businessUnitType(), context.applicableOrgCode(), demands, Map.of());
  }

  public List<PriceRequirement> checkDrawingPurchaseModels(ElectronicDrawingWorkContext context, Manufacturing saved) {
    if (saved == null) return List.of();
    var modelOnly = saved.supplies().stream().filter(supply -> supply.quantityPerParent() != null
        && !supply.catalogMatched() && "PURCHASE".equals(supply.mode())).toList();
    var declarations = TechnicalDataDrawingPriceInputs.from(new Manufacturing(List.of(), null, modelOnly));
    return declarations.stream().distinct().map(input -> {
      var row = check(context.oaNo(), context.oaFormItemId(), context.accountingMonth(), context.businessUnitType(),
          context.applicableOrgCode(), Map.of(input.code(), input.role()), Map.of(input.code(), input)).getFirst();
      return new PriceRequirement(row.materialNo(), row.role(), row.status(), row.unitPrice(), row.priceType(), row.message(), input.unit());
    }).toList();
  }

  public List<PriceRequirement> check(ElectronicDrawingWorkContext context, Manufacturing content) {
    if (content == null || content.items() == null) return List.of();
    var demands = new LinkedHashMap<String, String>();
    for (var row : content.pricingMaterials()) {
      demands.put(row.rawMaterialNo(), "RAW");
      if (row.evidence() != null && "MATCHED".equals(row.evidence().scrapStatus())) {
        for (var scrap : row.evidence().scrapMappings())
          demands.putIfAbsent(scrap.materialNo(), "SCRAP");
      }
    }
    var drawingInputs = new LinkedHashMap<String, TechnicalDataDrawingPriceInputs>();
    for (var declaration : TechnicalDataDrawingPriceInputs.from(content)) {
      if ("RAW".equals(declaration.role()) || "SCRAP".equals(declaration.role()))
        drawingInputs.putIfAbsent(declaration.code(), declaration);
    }
    return check(context.oaNo(), context.oaFormItemId(), context.accountingMonth(), context.businessUnitType(), context.applicableOrgCode(), demands, drawingInputs);
  }

  public List<PriceRequirement> check(QuoteTechTask task, QuoteTechProduct product, Solder content) {
    if (content == null || content.items() == null) return List.of();
    var demands = new LinkedHashMap<String, String>();
    content.items().forEach(row -> demands.put(row.materialNo(), "SOLDER"));
    return check(task.getOaNo(), product.getOaFormItemId(), product.getAccountingMonth(), task.getBusinessUnitType(), task.getApplicableOrgCode(), demands, Map.of());
  }

  private List<PriceRequirement> check(String oaNo, Long itemId, String month, String businessUnit, String orgCode, Map<String, String> demands, Map<String, TechnicalDataDrawingPriceInputs> drawingInputs) {
    if (demands.isEmpty()) return List.of();
    LocalDateTime now = LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE);
    var scenario = PricePrepareScenarioContext.oaLocked(itemId, orgCode);
    return demands.entrySet().stream()
        .map(
            entry -> {
              try {
                var purpose = switch (entry.getValue()) {
                  case "SCRAP" -> MakePartMaterialPriceResolveService.Purpose.SCRAP;
                  case "SOLDER" -> MakePartMaterialPriceResolveService.Purpose.SUPPLEMENTAL_SOLDER;
                  default -> MakePartMaterialPriceResolveService.Purpose.MATERIAL;
                };
                var declared = drawingInputs.get(entry.getKey());
                var result = declared != null && declared.role().equals(entry.getValue())
                    ? prices.calculateDrawingUnitPrice(declared.code(), declared.unit(), declared.specification(),
                        month, now, oaNo, businessUnit, scenario, purpose)
                    : prices.calculateMaterialUnitPrice(entry.getKey(), month, now.toLocalDate(), now,
                        oaNo, businessUnit, scenario, purpose);
                if (result == null) throw new IllegalStateException("取价服务未返回结果");
                return new PriceRequirement(
                    entry.getKey(),
                    entry.getValue(),
                    result.getStatus(),
                    result.getUnitPrice(),
                    result.getPriceType(),
                    result.getRemark());
              } catch (RuntimeException exception) {
                log.warn(
                    "technical material price check failed: itemId={} month={} material={}",
                    itemId,
                    month,
                    entry.getKey(),
                    exception);
                return new PriceRequirement(
                    entry.getKey(), entry.getValue(), "ERROR", null, null, "取价检查失败，请重新检查");
              }
            })
        .toList();
  }
}
