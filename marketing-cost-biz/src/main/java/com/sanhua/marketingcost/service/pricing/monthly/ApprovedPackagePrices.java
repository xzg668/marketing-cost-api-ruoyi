package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import com.sanhua.marketingcost.mapper.QuoteTechPackageItemMapper;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionRetryPolicy.Failure;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.*;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataCostingSources;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPackageRules;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataVersionContentCodec;
import java.math.BigDecimal;
import java.util.*;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 本产品按已批准的包装行计价。其他产品穷尽原来源后，才可尝试同月同组织的已批准包装价。 */
@Component
public class ApprovedPackagePrices {
  private final TechnicalDataSharedModuleRepository owners;
  private final TechnicalDataCostingSources approvals;
  private final QuoteTechPackageItemMapper lines;
  private final TechnicalDataVersionContentCodec content;
  private final MonthlyPriceDocumentCodec documents;

  public ApprovedPackagePrices(TechnicalDataSharedModuleRepository owners,
      @org.springframework.context.annotation.Lazy TechnicalDataCostingSources approvals,
      QuoteTechPackageItemMapper lines, TechnicalDataVersionContentCodec content, MonthlyPriceDocumentCodec documents) {
    this.owners = owners;
    this.approvals = approvals;
    this.lines = lines;
    this.content = content;
    this.documents = documents;
  }

  record Selected(long id, long versionId, long oaFormItemId, long moduleVersionId, String fingerprint,
      String materialCode, String specification, String unit, String orgCode, BigDecimal fixedPrice) {}
  record Source(Selected selected) {}
  record Snapshot(int snapshotSchema, String sourceKind, Source source, String unit, String currency, TaxBasis taxBasis) {}

  static boolean eligible(Item item) {
    return item.purpose() == Purpose.PACKAGE && item.materialCode() != null && !item.materialCode().isBlank()
        && item.supplier() == null && item.taxBasis() != TaxBasis.INCLUDED;
  }

  Map<Item,Selected> select(Context context, Collection<Item> items, Map<Item, Problem> problems) {
    var byOrg = items.stream().filter(ApprovedPackagePrices::eligible).distinct()
        .collect(Collectors.groupingBy(Item::organization));
    if (byOrg.isEmpty()) return Map.of();
    var result = new LinkedHashMap<Item,Selected>();
    byOrg.forEach((org, group) -> {
      var byCode = group.stream().collect(Collectors.groupingBy(Item::materialCode));
      var candidates = owners.packagePrices(context.businessUnitType(), org, context.month().toString(),
          List.copyOf(byCode.keySet()));
      for (var owner : candidates) {
        boolean own = Objects.equals(context.oaFormItemId(), owner.quoteItemId());
        if (!own && group.stream().noneMatch(item -> missing(problems.get(item)) && !result.containsKey(item))) continue;
        TechnicalDataCostingSources.Source source;
        try {
          source = approvals.approvedPackagePrice(owner, context.oaFormItemId());
        } catch (EffectiveTechnicalDataException unavailable) {
          // 待审批不能取用。原单资料损坏时也不能静默改用另一个价格。
          if (own && !Set.of("TECH_DATA_TASK_NOT_SUBMITTED", "TECH_DATA_FINANCE_CONFIRMATION_REQUIRED",
              "TECH_DATA_APPROVAL_REQUIRED").contains(unavailable.errorCode())) throw unavailable;
          continue;
        }
        var version = source.version();
        var packaging = content.packaging(version);
        if (packaging == null || !"UPLOAD".equals(packaging.entryMode())) continue;
        for (var line : lines.selectByVersionId(version.getId())) {
          var evidence = content.packageEvidence(line);
          if (evidence == null || evidence.confirmedUnitPrice() == null) continue;
          String code = TechnicalDataPackageRules.priceCode(line, evidence);
          for (var item : byCode.getOrDefault(code, List.of())) {
            if (!matches(item, line) || !own && (!missing(problems.get(item)) || result.containsKey(item))) continue;
            result.put(item, new Selected(line.getId(), version.getId(), owner.quoteItemId(), owner.versionId(),
                version.getContentFingerprint(), code, line.getComponentSpec(),
                line.getOriginalUnit(), org, evidence.confirmedUnitPrice()));
          }
        }
      }
    });
    return result;
  }

  private static boolean missing(Problem problem) {
    return problem != null && problem.reason() == Failure.MISSING;
  }

  private static boolean matches(Item item, QuoteTechPackageItem line) {
    return Objects.equals(item.unit(), line.getOriginalUnit())
        && Objects.toString(item.specification(), "").trim().equals(Objects.toString(line.getComponentSpec(), "").trim());
  }

  MonthlyPriceRequest request(Context context, Item item, Selected selected) {
    var family = new MonthlyPriceFamilyKey(context.month(), context.businessUnitType(), item.materialCode(),
        item.specification(), item.unit(), "CNY", TaxBasis.EXCLUDED, null, false, selected.id());
    return new MonthlyPriceRequest(family, item.organization(), item.conditions(), item.basisQuantity(),
        context.annualUsage() == null ? null : context.annualUsage().piecesIfKnown());
  }

  Candidate candidate(Selected selected) {
    var snapshot = new Snapshot(1, "TECH_PACKAGE", new Source(selected), selected.unit(), "CNY", TaxBasis.EXCLUDED);
    var fact = PriceFact.normal(selected.fixedPrice(),
        SourceEvidence.ofJson(documents.unwrap(documents.encode(snapshot))), Set.of());
    var coverage = MonthlyPriceApplicability.of(new MonthlyPriceCoverage(Set.of(selected.orgCode()),
        QuantityInterval.all(), ConditionDomain.any()));
    return new Candidate(new Selection(null, coverage, fact), null);
  }
}
