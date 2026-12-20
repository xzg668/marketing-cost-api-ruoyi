package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.service.pricing.MaterialSpecialPricePolicies;
import com.sanhua.marketingcost.service.pricing.household.HouseholdInquiryModels.PublishResult;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPriceService.InquiryPublication;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyMaterialPrices.Candidate;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 同月重传沿用原锁价范围。未采用过的家用询价仍在首次核算时锁价。 */
@Component
public class HouseholdReimportPrices {
  private final NamedParameterJdbcTemplate jdbc;
  private final MonthlyPriceStorage prices;
  private final HouseholdMonthlyPriceSource household;
  private final InquiryMonthlyPrices adoption;
  private final MaterialSpecialPricePolicies policies;

  public HouseholdReimportPrices(NamedParameterJdbcTemplate jdbc, MonthlyPriceStorage prices,
      HouseholdMonthlyPriceSource household, InquiryMonthlyPrices adoption, MaterialSpecialPricePolicies policies) {
    this.jdbc = jdbc;
    this.prices = prices;
    this.household = household;
    this.adoption = adoption;
    this.policies = policies;
  }

  public void apply(String unit, String actor, String month, PublishResult publication) {
    var period = YearMonth.parse(month);
    var ids = publication.rows().stream().map(row -> row.versionId()).distinct().toList();
    var targets = new LinkedHashMap<Long, Long>();
    for (int start = 0; start < ids.size(); start += 256)
      findPriorLocks(unit, month, ids.subList(start, Math.min(start + 256, ids.size())), targets);
    if (targets.isEmpty()) return;

    var prior = prices.readByIds(unit, targets.keySet());
    var probes = new LinkedHashMap<MonthlyPriceRequest,Long>();
    for (var old : prior) {
      if (old.applicability().specialPolicyRevision() != null) continue;
      for (var part : old.applicability().fragments()) {
        for (String org : part.organizations())
          probes.put(new MonthlyPriceRequest(old.family(), org, NonCuConditions.empty(), BigDecimal.ONE), targets.get(old.id()));
      }
    }
    probes.keySet().removeAll(policies.read(probes.keySet(), true).keySet());
    if (probes.isEmpty()) return;
    var resolved = household.readForScope(new HouseholdMonthlyPriceSource.Scope(unit, period), probes.keySet(), true);
    var candidates = new LinkedHashMap<MonthlyPriceRequest, Candidate>();
    resolved.values().forEach((request, match) -> {
      if (Objects.equals(probes.get(request), match.householdSourceId())) candidates.put(request, match);
    });
    if (candidates.isEmpty()) return;
    var published = jdbc.queryForObject("""
        SELECT published_at FROM lp_household_inquiry_import_batch
        WHERE id=:batch AND business_unit_type=:unit AND status='PUBLISHED'
        """, Map.of("batch", publication.batchId(), "unit", unit), LocalDateTime.class);
    adoption.save(new InquiryPublication("HOUSEHOLD_INQUIRY", publication.batchId(), published), actor, candidates, prior);
  }

  // 同文件在升级后首次重发也能接续上一版已锁的价格。本版本被手工失效过的月价不再补建。
  private void findPriorLocks(String unit, String month, List<Long> ids, Map<Long, Long> targets) {
    jdbc.query("""
        SELECT m.id AS original_price_id, p.id
        FROM lp_household_inquiry_price p
        JOIN lp_household_inquiry_import_batch b ON b.id=p.import_batch_id
        JOIN lp_household_inquiry_price old ON old.id=p.previous_price_id
          AND old.business_unit_type=p.business_unit_type AND old.match_key=p.match_key
        JOIN lp_household_inquiry_import_batch previous ON previous.id=old.import_batch_id
        JOIN lp_material_monthly_price m ON m.business_unit_type=:unit AND m.pricing_month=:month
          AND m.source_type='HOUSEHOLD_INQUIRY' AND m.household_source_id=old.id
          AND m.superseded_by_finance_batch_id IS NULL
        WHERE p.business_unit_type=:unit AND p.id IN (:ids) AND p.row_voided=0
          AND b.status='PUBLISHED' AND b.source_month=:month AND previous.source_month<=:month
          AND (old.row_voided=1 OR previous.status='VOIDED' OR m.disabled=0)
          AND NOT EXISTS (SELECT 1 FROM lp_material_monthly_price used
            WHERE used.business_unit_type=:unit AND used.pricing_month=:month AND used.household_source_id=p.id)
        """, Map.of("unit", unit, "ids", ids, "month", month), row -> {
      targets.put(row.getLong("original_price_id"), row.getLong("id"));
    });
  }
}
