package com.sanhua.marketingcost.service.jjb;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper.BoardFactor;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Stored;
import com.sanhua.marketingcost.service.costing.MonthlyProductCost.AdoptedPrice;
import com.sanhua.marketingcost.service.pricing.FactorPriceScope.Condition;
import com.sanhua.marketingcost.service.pricing.monthly.BoardLinkedQuotationFactors;
import com.sanhua.marketingcost.service.pricing.monthly.BoardTerms;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceRequest;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** One saved sheet's board publication. Neither today's OA form nor the commercial Cu band selects it. */
final class JjbBoardBasePrices {
  private final FactorUploadBatchMapper archive;
  private final String month;
  private final Condition condition;
  private final LocalDateTime costedAt;
  private final Set<Long> batches = new HashSet<>();

  private JjbBoardBasePrices(FactorUploadBatchMapper archive, String month, Condition condition, LocalDateTime costedAt) {
    this.archive = archive;
    this.month = month;
    this.condition = condition;
    this.costedAt = costedAt;
  }

  static JjbBoardBasePrices forVersion(Stored stored, FactorUploadBatchMapper archive) {
    var snapshot = stored.snapshot();
    if (archive == null || snapshot == null) return null;
    var requests = snapshot.calculation().adoptedPrices().stream().map(AdoptedPrice::request).toList();
    String org = snapshot.pricingBom() == null ? null : snapshot.pricingBom().priceOrgCode();
    if (org == null) {
      var organizations = requests.stream().map(MonthlyPriceRequest::priceOrgCode).distinct().toList();
      if (organizations.size() != 1) return null;
      org = organizations.getFirst();
    }
    if (!BoardLinkedQuotationFactors.isBoard(snapshot.businessUnitType(), org)) return null;
    // The original 220 requests retain the tender flag even for fixed prices without a formula.
    var boardRequests = requests.stream().filter(r -> "220".equals(r.priceOrgCode())).toList();
    if (boardRequests.isEmpty()) return null;
    boolean tender = boardRequests.stream().map(r -> r.conditions().boardTerms())
        .filter(Objects::nonNull).anyMatch(BoardTerms::finalTender);
    return new JjbBoardBasePrices(archive, snapshot.pricingMonth(),
        tender ? Condition.TENDER : Condition.NON_TENDER, stored.version().getTrialFinishedAt());
  }

  void capture(JsonNode financial) {
    var scope = financial.path("scope");
    if (BoardLinkedQuotationFactors.isBoard(scope.path("businessUnitType").asText(), scope.path("priceOrgCode").asText())
        && month.equals(scope.path("priceMonth").asText()) && financial.path("batchId").canConvertToLong()) {
      batches.add(financial.get("batchId").longValue());
    }
  }

  List<BoardFactor> factors(List<String> warnings) {
    if (batches.size() > 1) {
      warnings.add("本版本引用了多个板换财务基价批次，未引用的不锈钢基价留空");
      return List.of();
    }
    if (batches.isEmpty() && costedAt == null) return List.of();
    return archive.archivedBoardFactors(month, condition, batches.stream().findFirst().orElse(null), costedAt);
  }
}
