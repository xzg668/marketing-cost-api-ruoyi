package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.service.technicaldata.TechnicalManufacturingInputs;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext;
import java.math.BigDecimal;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.util.StringUtils;

/** 单次价格准备使用的场景上下文；FCQ-04 只固化上下文，变量覆盖执行由 FCQ-05 接入。 */
public record PricePrepareScenarioContext(
    QuotePriceScenarioType scenarioType,
    String scenarioGroupNo,
    String sourcePrepareNo,
    Map<String, BigDecimal> variableOverrides,
    com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext supplierReviews,
    com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Scope monthlyPrices,
    com.sanhua.marketingcost.service.technicaldata.TechnicalBomCalculationInput technicalInput,
    TechnicalManufacturingInputs.Read manufacturingRead) {

  public PricePrepareScenarioContext(QuotePriceScenarioType scenarioType, String scenarioGroupNo,
      String sourcePrepareNo, Map<String, BigDecimal> variableOverrides, SupplierPriceReviewContext supplierReviews,
      com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Scope monthlyPrices,
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomCalculationInput technicalInput) {
    this(scenarioType, scenarioGroupNo, sourcePrepareNo, variableOverrides, supplierReviews,
        monthlyPrices, technicalInput, new TechnicalManufacturingInputs.Read());
  }

  public PricePrepareScenarioContext(QuotePriceScenarioType scenarioType,String scenarioGroupNo,
      String sourcePrepareNo,Map<String,BigDecimal> variableOverrides,SupplierPriceReviewContext supplierReviews,
      com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Scope monthlyPrices) {
    this(scenarioType,scenarioGroupNo,sourcePrepareNo,variableOverrides,supplierReviews,monthlyPrices,null);
  }
  public PricePrepareScenarioContext withTechnicalInput(
      com.sanhua.marketingcost.service.technicaldata.TechnicalBomCalculationInput input) {
    return new PricePrepareScenarioContext(scenarioType,scenarioGroupNo,sourcePrepareNo,variableOverrides,
        supplierReviews,monthlyPrices,java.util.Objects.requireNonNull(input));
  }

  public PricePrepareScenarioContext(QuotePriceScenarioType scenarioType, String scenarioGroupNo,
      String sourcePrepareNo, Map<String, BigDecimal> variableOverrides, SupplierPriceReviewContext supplierReviews) {
    this(scenarioType, scenarioGroupNo, sourcePrepareNo, variableOverrides, supplierReviews,
        new com.sanhua.marketingcost.service.pricing.monthly.QuotationPriceSession.Scope());
  }

  public PricePrepareScenarioContext(QuotePriceScenarioType scenarioType, String scenarioGroupNo,
      String sourcePrepareNo, Map<String, BigDecimal> variableOverrides) {
    this(scenarioType, scenarioGroupNo, sourcePrepareNo, variableOverrides,
        new com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext(null));
  }

  public PricePrepareScenarioContext forOrganization(String orgCode) {
    return new PricePrepareScenarioContext(scenarioType, scenarioGroupNo, sourcePrepareNo,
        variableOverrides, supplierReviews.forOrganization(orgCode), monthlyPrices, technicalInput, manufacturingRead);
  }

  /** 补录价格检查沿用原报价明细的组织范围，不能从登录业务单元推断。 */
  public static PricePrepareScenarioContext oaLocked(Long itemId, String orgCode) {
    var organization = MaterialOrganization.fromPriceOrgCode(orgCode);
    var reviews = new SupplierPriceReviewContext(itemId)
        .forOrganization(organization.getPriceOrgCode());
    return new PricePrepareScenarioContext(QuotePriceScenarioType.OA_LOCKED, null, null, Map.of(), reviews);
  }

  public PricePrepareScenarioContext {
    scenarioType = scenarioType == null ? QuotePriceScenarioType.OA_LOCKED : scenarioType;
    scenarioGroupNo = trimToNull(scenarioGroupNo);
    sourcePrepareNo = trimToNull(sourcePrepareNo);
    variableOverrides = immutableOverrides(variableOverrides);
    if (scenarioType == QuotePriceScenarioType.FINANCE_QUOTE_BASE) {
      if (scenarioGroupNo == null || sourcePrepareNo == null) {
        throw new IllegalArgumentException(
            "FINANCE_QUOTE_BASE场景必须提供scenarioGroupNo和sourcePrepareNo");
      }
      BigDecimal cu = variableOverrides.get("Cu");
      if (!variableOverrides.isEmpty() && (variableOverrides.size() != 1 || cu == null || cu.compareTo(BigDecimal.ZERO) <= 0)) {
        throw new IllegalArgumentException("FINANCE_QUOTE_BASE场景只允许覆盖大于0的Cu");
      }
    } else if (!variableOverrides.isEmpty()) {
      throw new IllegalArgumentException("OA_LOCKED场景不允许变量覆盖");
    }
  }

  private static Map<String, BigDecimal> immutableOverrides(
      Map<String, BigDecimal> overrides) {
    if (overrides == null || overrides.isEmpty()) {
      return Map.of();
    }
    Map<String, BigDecimal> normalized = new LinkedHashMap<>();
    for (Map.Entry<String, BigDecimal> entry : overrides.entrySet()) {
      String variableCode = trimToNull(entry.getKey());
      if (variableCode == null) {
        throw new IllegalArgumentException("variableOverrides变量编码不能为空");
      }
      if (entry.getValue() == null) {
        throw new IllegalArgumentException("variableOverrides[" + variableCode + "]不能为空");
      }
      if (normalized.putIfAbsent(variableCode, entry.getValue()) != null) {
        throw new IllegalArgumentException("variableOverrides变量编码重复: " + variableCode);
      }
    }
    return Collections.unmodifiableMap(normalized);
  }

  private static String trimToNull(String value) {
    return StringUtils.hasText(value) ? value.trim() : null;
  }
}
