package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.dto.FinanceFactorImportContext;
import com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader;
import com.sanhua.marketingcost.service.impl.OriginalLinkedPublicationSource;
import com.sanhua.marketingcost.service.pricing.BoardStainlessGrade;
import com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices;
import com.sanhua.marketingcost.service.pricing.FactorPriceSnapshot;
import com.sanhua.marketingcost.service.pricing.FactorPriceUnit;
import com.sanhua.marketingcost.service.pricing.PriceFactorContext;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Splits quotation factors by their published organization without changing the adopted rule. */
public record BoardLinkedQuotationFactors(PriceFactorContext board, FactorPriceSnapshot commercial,
    FactorPriceSnapshot.CuBand customerBand) {
  public static final String VERSION = "BOARD_LINKED_COMMERCIAL_CU_BANDS_V1";

  public static boolean isBoard(String unit, String organization) {
    return "COMMERCIAL".equals(unit) && "220".equals(organization);
  }

  static boolean usesCommercial(String key) {
    return BoardStainlessGrade.fromFactorKey(key) == null;
  }

  static FactorPriceSnapshot commercial(FinanceFactorPriceReader finance, String month, String material) {
    return finance.readDefault(new FinanceFactorImportContext("COMMERCIAL", "210", month, null, null),
        material).financial();
  }

  /** Indicates the specific adopted scopes that must be recalculated under the board policy. */
  public static boolean applies(MonthlyPriceDocumentCodec codec, MonthlyAdoptionPlan.Selection selection) {
    if (selection.applicability().fragments().stream().noneMatch(
        coverage -> coverage.organizations().contains("220"))) return false;
    var root = codec.decode(codec.wrap(selection.fact().evidence().json()), JsonNode.class);
    if (!"LINKED".equals(root.path("sourceKind").asText())) return false;
    var source = root.path("source");
    var calculation = codec.decode(codec.wrap(source.path("calculationJson").asText()), JsonNode.class);
    var scope = calculation.path("context").path("financial").path("scope");
    if (!isBoard(scope.path("businessUnitType").asText(), scope.path("priceOrgCode").asText())) return false;
    var keys = new HashSet<String>();
    calculation.path("factorBindings").forEach(binding -> keys.add(binding.path("canonicalKey").asText()));
    if (keys.stream().anyMatch(BoardLinkedQuotationFactors::usesCommercial)) return true;
    var publication = codec.decode(codec.wrap(source.path("selectedPublication").path("calculationJson").asText()),
        JsonNode.class);
    return OriginalLinkedPublicationSource.mayNeedQuotationBinding(
        publication.path("linkedRule").path("sourceFormulaText").asText(), keys);
  }

  BigDecimal financialPrice(String key, FactorPriceUnit unit) {
    return price(key, unit, commercial.factors(), commercial.scope().schemeCode());
  }

  BigDecimal customerPrice(String key, FactorPriceUnit unit) {
    return customerBand == null ? financialPrice(key, unit)
        : price(key, unit, customerBand.factors(), customerBand.schemeCode());
  }

  PriceFactorContext stainlessEvidence(Set<String> keys) {
    var original = board.financial();
    var factors = new LinkedHashMap<String, FactorPriceSnapshot.FactorValue>();
    for (String key : keys) {
      String canonical = CustomerMaterialPrices.canonicalKey(key);
      var value = original.factors().get(canonical);
      if (value != null) factors.put(canonical, value);
    }
    return board.withFinancialSnapshot(new FactorPriceSnapshot(original.scope(), original.batchId(),
        original.revision(), original.fileName(), original.fileSha256(), original.contentHash(), factors,
        original.schemeCodes(), original.publishedBy(), original.publishedAt(), original.publicationNote()));
  }

  private BigDecimal price(String key, FactorPriceUnit unit,
      Map<String, FactorPriceSnapshot.FactorValue> factors, String scheme) {
    if (!usesCommercial(key)) return board.requiredPrice(key, unit, true);
    var factor = factors.get(CustomerMaterialPrices.canonicalKey(key));
    if (factor == null || factor.price() == null || !factor.taxIncluded())
      throw new IllegalArgumentException("物料=" + board.materialCode() + "，商用210财务基价"
          + commercial.scope().priceMonth() + "/" + scheme + "缺少可用因素=" + key);
    return FactorPriceUnit.require(factor.unit()).convert(factor.price(), unit);
  }
}
