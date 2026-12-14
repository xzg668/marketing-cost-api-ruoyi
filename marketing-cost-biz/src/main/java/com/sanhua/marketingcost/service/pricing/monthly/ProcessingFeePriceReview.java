package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicy;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

/** 预览与核算使用相同的加工费来源，查询不采用月价。 */
@Component
public final class ProcessingFeePriceReview {
  public static final String CONFIRMATION_MESSAGE = "有多个可用的委外加工费来源，请财务在「取价来源」确认一个后再核算";
  public record Option(String type, BigDecimal unitPrice, String unit, String taxBasis,
      String supplierName, String approval, Long inquiryRuleId) {}
  public record Review(String confirmedType, List<Option> options, long policyVersion) {
    String confirmationMessage() {
      return options.stream().anyMatch(o -> MaterialSpecialPricePolicy.INQUIRY_FIXED.equals(o.type()))
          ? "有多个可用的委外加工费来源，请在「取价来源」确认一个后再核算" : CONFIRMATION_MESSAGE;
    }
    @JsonProperty
    public boolean requiresConfirmation() {
      return confirmedType == null && options.stream().map(Option::type).distinct().count() > 1;
    }
  }

  private final MonthlyFixedPriceSource fixed;
  private final MonthlyOdsPriceSource ods;
  private final MonthlyPriceDocumentCodec codec;
  private final MonthlyInquiryPriceSource inquiries;

  public ProcessingFeePriceReview(MonthlyFixedPriceSource fixed,
      MonthlyOdsPriceSource ods,
      MonthlyPriceDocumentCodec codec, MonthlyInquiryPriceSource inquiries) {
    this.fixed = fixed;
    this.ods = ods;
    this.codec = codec;
    this.inquiries = inquiries;
  }

  Map<MonthlyQuotationPrices.Item, Review> read(MonthlyMaterialPrices.Context context,
      Map<MonthlyQuotationPrices.Item, List<MonthlyPriceRequest>> requests,
      Map<MonthlyPriceRequest, MaterialSpecialPricePolicy> rules) {
    var all = new LinkedHashSet<MonthlyPriceRequest>();
    requests.values().forEach(all::addAll);
    if (all.isEmpty()) return Map.of();
    var reviewContext = new MonthlyMaterialPrices.Context(context.businessUnitType(), context.oaNo(),
        context.oaFormItemId(), context.productCode(), context.month(), context.priceAsOfTime(), context.actor(),
        context.consumerOrg(), new SupplierPriceReviewContext(context.oaFormItemId()).forOrganization(context.consumerOrg()),
        context.annualUsage());
    var contracts = MaterialShapePriceScope.read("FIXED", all, batch -> fixed.readProcessingFees(reviewContext, batch));
    var orders = MaterialShapePriceScope.read("ORDER", all,
        batch -> ods.comparablePrices(reviewContext, batch, false, new LinkedHashSet<>()));
    var inquiryFees = MaterialShapePriceScope.read("INQUIRY", all,
        batch -> inquiries.readFixedFees(reviewContext, batch));
    var result = new LinkedHashMap<MonthlyQuotationPrices.Item, Review>();
    requests.forEach((input, variants) -> {
      var rule = variants.stream().map(rules::get).filter(r -> r != null && r.processingFee())
          .findFirst().orElse(null);
      var options = new ArrayList<Option>();
      addOptions(options, variants, "FIXED", contracts.values());
      addOptions(options, variants, "ORDER", orders.values());
      addOptions(options, variants, MaterialSpecialPricePolicy.INQUIRY_FIXED, inquiryFees.values());
      result.put(input, new Review(rule != null && rule.enabled() ? rule.priceType() : null,
          List.copyOf(options), rule == null ? 0L : rule.version()));
    });
    return Map.copyOf(result);
  }

  private void addOptions(List<Option> options, Collection<MonthlyPriceRequest> variants,
      String type, Map<MonthlyPriceRequest, MonthlyMaterialPrices.Candidate> candidates) {
    for (var request : variants) {
      var candidate = candidates.get(request);
      if (candidate == null) continue;
      var fact = candidate.selection().fact();
      var raw = codec.decode(codec.wrap(fact.evidence().json()), JsonNode.class).path("source").path("selected");
      options.add(new Option(type, fact.price(), request.family().unit(), request.family().taxBasis().name(),
          raw.path("supplierName").asText(null), raw.path("FIXED".equals(type) ? "remark" : "source").asText(null),
          MaterialSpecialPricePolicy.INQUIRY_FIXED.equals(type) ? raw.path("id").longValue() : null));
    }
  }
}
