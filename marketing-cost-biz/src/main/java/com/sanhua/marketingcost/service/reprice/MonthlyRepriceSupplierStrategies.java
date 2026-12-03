package com.sanhua.marketingcost.service.reprice;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.mapper.MonthlyRepriceContractMapper.LegacyProcessingFeeRow;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Snapshot;
import com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext.ProcessingFeePreference;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext.ProcessingFeeScope;
import com.sanhua.marketingcost.service.pricing.SupplierPriceScope;
import com.sanhua.marketingcost.service.pricing.SupplierPriceSelectionService;
import com.sanhua.marketingcost.service.pricing.monthly.MaterialShapePriceScope;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyBomPricingScope;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceFamilyKey;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceRequest;
import java.io.IOException;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Projects a saved supplier strategy onto the selected consumer's target month. */
final class MonthlyRepriceSupplierStrategies {
  private MonthlyRepriceSupplierStrategies() {}

  record Inherited(Set<SupplierPriceScope> highestPriceScopes, Map<ProcessingFeeScope, ProcessingFeePreference> processingFees) {}

  static Inherited inherited(MonthlyRepriceCalculation task, Snapshot source,
      List<LegacyProcessingFeeRow> legacyFeeRows, ObjectMapper json) {
    var none = new Inherited(Set.of(), Map.of());
    // Old successful quotations without an adopted monthly-price snapshot have no such evidence.
    if (source == null) return none;
    var input = task.input();
    String unit = input.form().getBusinessUnitType();
    String oaNo = input.form().getOaNo();
    Long itemId = input.item().getId();
    String targetMonth = input.context().costPeriodMonth();
    if (source.versionId() != task.sourceCostVersionId() || !Objects.equals(unit, source.businessUnitType())
        || !Objects.equals(oaNo, source.oaNo()) || !Objects.equals(itemId, source.oaFormItemId())
        || !Objects.equals(input.context().productCode(), source.productCode()))
      throw new IllegalStateException("调价沿用供货策略的原成本与固定产品行不一致");
    YearMonth month = YearMonth.parse(targetMonth);
    if (!YearMonth.parse(source.pricingMonth()).isBefore(month)) return none;

    var scopes = new LinkedHashSet<SupplierPriceScope>();
    var feeSources = new LinkedHashMap<ProcessingFeeScope, ProcessingFeePreference>();
    var conflictingFees = new HashSet<ProcessingFeeScope>();
    var legacyFees = legacyProcessingFees(source, legacyFeeRows);
    for (var adopted : source.calculation().adoptedPrices()) {
      var selection = adopted.selection();
      var request = adopted.request();
      if (selection.monthlyPriceId() == null || selection.monthlyPriceId() <= 0
          || !unit.equals(request.family().businessUnitType())
          || !source.pricingMonth().equals(request.family().month().toString())
          || !selection.applicability().matches(request)) continue;
      var evidence = evidence(json, selection.fact().evidence().json());
      var saved = evidence.path("source");
      var selected = saved.path("selected");
      if (!selected.isObject()) continue;
      String kind = evidence.path("sourceKind").asText();
      String type = switch (kind) {
        case "PURCHASE_FIXED" -> "FIXED";
        case "RANGE_FACTOR" -> "RANGE";
        case "LINKED", "INQUIRY", "ODS_ORDER", "ODS_TIER", "SCRAP_PRICE" -> kind;
        default -> "";
      };
      if (type.isEmpty()) continue;
      String org = switch (kind) {
        case "PURCHASE_FIXED", "RANGE_FACTOR", "LINKED" -> selected.path("orgCode").asText();
        case "ODS_ORDER", "ODS_TIER" -> odsOrganization(selected.path("companyName").asText());
        default -> request.priceOrgCode();
      };
      if (!"210".equals(org) && !"220".equals(org)) continue;
      String rule = saved.path("selectionRule").asText();
      if (SupplierPriceSelectionService.FALLBACK_HIGH.equals(rule)
          || SupplierPriceSelectionService.REPRICE_FALLBACK_HIGH.equals(rule)) {
        scopes.add(new SupplierPriceScope(unit, oaNo, itemId, targetMonth, task.priceAsOfTime().toLocalDate(),
            org, request.materialCode(), type));
      }
      String feeType = processingFeeType(kind, selected);
      if (feeType == null || !org.equals(request.priceOrgCode())
          || !request.materialCode().equals(selected.path("materialCode").asText())
          || !isProcessingFee(evidence, request, legacyFees)) continue;
      var family = request.family();
      var key = new ProcessingFeeScope(new MonthlyPriceFamilyKey(month, family.businessUnitType(), family.materialCode(),
          family.specification(), family.unit(), family.currency(), family.taxBasis(), family.requestedSupplierCode(),
          family.specificationOnly()), org);
      boolean legacyFallback = "FIXED".equals(feeType) && legacyFees.contains(request)
          && !MaterialShapePriceScope.isProcessingFee(request.conditions().materialShapeScope())
          && !evidence.hasNonNull("specialPricePolicy")
          && expiredBeforeMonth(selected.path("effectiveTo").asText(), source.pricingMonth());
      var preference = new ProcessingFeePreference(source.versionId(), feeType, legacyFallback);
      var previous = feeSources.putIfAbsent(key, preference);
      if (previous != null) {
        if (!feeType.equals(previous.sourceType())) conflictingFees.add(key);
        else if (previous.legacyFixedPriceFallback() && !legacyFallback) feeSources.put(key, preference);
      }
    }
    conflictingFees.forEach(feeSources::remove);
    return new Inherited(Set.copyOf(scopes), Map.copyOf(feeSources));
  }

  private record FeeOccurrence(String priceOrgCode, String materialCode, String path) {}

  private static Set<MonthlyPriceRequest> legacyProcessingFees(Snapshot source, List<LegacyProcessingFeeRow> legacyRows) {
    if (legacyRows.isEmpty()) return Set.of();
    var rows = new HashSet<FeeOccurrence>();
    for (var row : legacyRows) if (row.sourceCostVersionId() == source.versionId()) {
      rows.add(new FeeOccurrence(row.priceOrgCode(), row.materialCode(), MonthlyBomPricingScope.pathKey(row.path())));
    }
    var fees = new HashSet<MonthlyPriceRequest>();
    for (var use : source.calculation().effectiveUses()) {
      var request = use.request();
      if (rows.contains(new FeeOccurrence(request.priceOrgCode(), request.materialCode(),
          MonthlyBomPricingScope.pathKey(use.path())))) fees.add(request);
    }
    return fees;
  }

  private static boolean isProcessingFee(JsonNode evidence, MonthlyPriceRequest request, Set<MonthlyPriceRequest> legacyFees) {
    return MaterialShapePriceScope.isProcessingFee(request.conditions().materialShapeScope())
        || MaterialSpecialPricePolicy.OUTSOURCE_PROCESS_FEE.equals(evidence.path("specialPricePolicy").path("usage").asText())
        || legacyFees.contains(request);
  }

  private static String processingFeeType(String kind, JsonNode selected) {
    return switch (kind) {
      case "PURCHASE_FIXED" -> "SRM".equalsIgnoreCase(selected.path("sourceSystem").asText()) ? "FIXED" : null;
      case "ODS_ORDER" -> "ORDER";
      default -> null;
    };
  }

  private static boolean expiredBeforeMonth(String date, String month) {
    try { return java.time.LocalDate.parse(date).isBefore(YearMonth.parse(month).atDay(1)); }
    catch (java.time.format.DateTimeParseException invalid) { return false; }
  }

  private static String odsOrganization(String company) {
    return switch (company) {
      case "浙江三花商用制冷有限公司" -> "210";
      case "浙江三花板换科技有限公司" -> "220";
      default -> "";
    };
  }

  private static JsonNode evidence(ObjectMapper json, String saved) {
    try {
      return json.readTree(saved);
    } catch (IOException invalid) {
      throw new IllegalStateException("原成本已采用月价的取价依据不可读取", invalid);
    }
  }
}
