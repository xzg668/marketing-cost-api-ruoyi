package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.*;
import java.util.function.Predicate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/** Stop reuse of adopted prices while keeping historical prices readable by ID. */
@Component
public class VoidedSourceMonthlyPrices {
  private record Adopted(long id, boolean selected, Set<Long> dependencies) {}

  private final NamedParameterJdbcTemplate jdbc;
  private final MonthlyPriceDocumentCodec codec;

  public VoidedSourceMonthlyPrices(NamedParameterJdbcTemplate jdbc, MonthlyPriceDocumentCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  @Transactional(isolation = Isolation.REPEATABLE_READ)
  public int voidAdoptedPrice(String unit, long id) {
    if (!"COMMERCIAL".equals(unit) && !"HOUSEHOLD".equals(unit))
      throw new AccessDeniedException("缺少有效业务单元");
    if (id <= 0) throw new IllegalArgumentException("月价ID必须大于0");
    var scope = jdbc.query("""
        SELECT pricing_month,disabled FROM lp_material_monthly_price
        WHERE id=:id AND business_unit_type=:unit
        """, Map.of("id", id, "unit", unit),
        (row, index) -> Map.entry(row.getString("pricing_month"), row.getBoolean("disabled")));
    if (scope.isEmpty()) throw new AccessDeniedException("月价不存在或不属于当前业务单元");
    var target = scope.getFirst();
    if (target.getValue()) return 0;
    return disableMonth(unit, target.getKey(), Set.of(id)).size();
  }

  /** 同一产品的包装固定价重新确认后，只撤下由该产品旧版本产生的不同金额。 */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public int revisedPackagePrices(String unit, String month, long productId, long versionId, Set<String> itemKeys) {
    if (itemKeys.isEmpty()) return 0;
    var ids = jdbc.queryForList("""
        SELECT m.id FROM lp_material_monthly_price m
        JOIN lp_price_fixed_item prior ON prior.id=m.source_record_id
        JOIN lp_quote_tech_data_version v ON v.id=prior.technical_version_id
        JOIN lp_price_fixed_item revised ON revised.technical_version_id=:version
          AND revised.technical_item_key=prior.technical_item_key
          AND revised.org_code=prior.org_code AND revised.unit=prior.unit
          AND revised.material_code=prior.material_code
        WHERE m.business_unit_type=:unit AND m.pricing_month=:month AND m.disabled=0
          AND m.superseded_by_finance_batch_id IS NULL AND m.source_type='TECH_FIXED'
          AND v.product_id=:product AND v.id<:version AND revised.technical_item_key IN (:keys)
          AND revised.technical_publication_status='AVAILABLE'
          AND revised.fixed_price<>m.unit_price
        """, Map.of("unit",unit,"month",month,"product",productId,"version",versionId,"keys",itemKeys), Long.class);
    return ids.isEmpty() ? 0 : disableMonth(unit, month, Set.copyOf(ids)).size();
  }

  Set<Long> disableMonth(String unit, String month, Set<Long> ids) {
    // Saved dependencies share the price month. The range lock also covers a concurrent adoption
    // that would otherwise add a dependent between reading the graph and disabling its inputs.
    var rows = jdbc.query("""
        SELECT id,first_use_json
        FROM lp_material_monthly_price FORCE INDEX (idx_monthly_price_query)
        WHERE business_unit_type=:unit AND pricing_month=:month AND disabled=0
        ORDER BY family_hash,applicability_hash,id FOR UPDATE
        """, Map.of("unit", unit, "month", month), (row, index) -> {
      long rowId = row.getLong("id");
      return adopted(rowId, ids.contains(rowId), row.getString("first_use_json"));
    });
    return disable(unit, rows);
  }

  public void household(String unit, Collection<Long> ids) {
    retire(unit, Set.of("HOUSEHOLD_INQUIRY"), ids, Set.of());
  }

  public void settlement(String unit, Collection<Long> ids) {
    var blocked = new HashSet<>(jdbc.queryForList("""
        SELECT m.id FROM lp_material_monthly_price m
        WHERE m.business_unit_type=:unit AND m.disabled=0 AND m.source_type IN ('SETTLE_FIXED','SETTLE_LINKED')
          AND (SELECT p.id FROM lp_settlement_price p WHERE p.business_unit_type=m.business_unit_type COLLATE utf8mb4_unicode_ci
            AND p.material_code=m.material_code COLLATE utf8mb4_unicode_ci
            AND p.price_type=m.source_type COLLATE utf8mb4_unicode_ci AND p.active=1 AND p.price_month<=m.pricing_month COLLATE utf8mb4_unicode_ci
            ORDER BY p.price_month DESC,p.revision_no DESC LIMIT 1) IN (:ids)
        """, Map.of("unit",unit,"ids",ids), Long.class));
    retire(unit, Set.of("SETTLE_FIXED", "SETTLE_LINKED"), ids, blocked);
  }

  public void invoice(String unit,long batch) {
    retire(unit,Set.of("INVOICE"),evidence->PriceImportReferences.invoice(evidence).contains(batch),Set.of());
  }

  public void invoiceRow(String unit,long id,long batch) {
    retire(unit,Set.of("INVOICE"),evidence->PriceImportReferences.invoiceRows(evidence)
        .stream().anyMatch(row->row.path("id").asLong()==id && row.path("batch_id").asLong()==batch),Set.of());
  }

  /** 只替换同月已采用的上一版询价。失效后重导允许沿用原范围，单独停用的月价保持停用。 */
  @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
  public Set<Long> revisedInquiries(String unit, String month, long batchId) {
    var scope = Map.of("unit", unit, "month", month, "batch", batchId);
    var prior = new HashSet<Long>();
    var withdrawn = new HashSet<Long>();
    jdbc.query("""
        SELECT DISTINCT prior.id, prior.row_voided, b.status
        FROM lp_inquiry_rule latest
        JOIN lp_inquiry_rule prior ON prior.business_unit_type=latest.business_unit_type
          AND prior.identity_key=latest.identity_key
          AND prior.batch_id=(
            SELECT p.batch_id FROM lp_inquiry_rule p
            WHERE p.business_unit_type=latest.business_unit_type AND p.identity_key=latest.identity_key
              AND p.batch_id<latest.batch_id AND p.price_month<=latest.price_month
            ORDER BY p.price_month DESC,p.batch_id DESC LIMIT 1)
        JOIN lp_inquiry_import_batch b ON b.id=prior.batch_id
        WHERE latest.business_unit_type=:unit AND latest.batch_id=:batch
        """, scope, row -> {
      long id = row.getLong("id");
      prior.add(id);
      if (row.getBoolean("row_voided") || "VOIDED".equals(row.getString("status"))) withdrawn.add(id);
    });
    var prices = new LinkedHashSet<Long>();
    if (prior.isEmpty()) return prices;

    var affected = new TreeMap<String, Set<Long>>();
    jdbc.query("""
        SELECT id,pricing_month,disabled,source_evidence_json
        FROM lp_material_monthly_price FORCE INDEX (idx_monthly_price_query)
        WHERE business_unit_type=:unit AND pricing_month>=:month AND (pricing_month=:month OR disabled=0)
          AND superseded_by_finance_batch_id IS NULL AND source_type='INQUIRY'
        ORDER BY pricing_month,material_code,id FOR UPDATE
        """, scope, row -> {
      var evidence = codec.decode(row.getString("source_evidence_json"), JsonNode.class);
      var ids = PriceImportReferences.inquiryRows(evidence);
      ids.retainAll(prior);
      if (ids.isEmpty()) return;
      String pricingMonth = row.getString("pricing_month");
      long id = row.getLong("id");
      boolean active = !row.getBoolean("disabled");
      if (month.equals(pricingMonth) && (active || !Collections.disjoint(ids, withdrawn))) prices.add(id);
      if (active)
        affected.computeIfAbsent(pricingMonth, ignored -> new HashSet<>()).add(id);
    });
    affected.forEach((pricingMonth, ids) -> disableMonth(unit, pricingMonth, ids));
    return prices;
  }

  public void inquiryRow(String unit,long id) {
    retire(unit,Set.of("INQUIRY"),evidence->PriceImportReferences.inquiryRows(evidence).contains(id),Set.of());
  }

  public void linkedRow(String unit,long id) {
    retire(unit,Set.of("LINKED","LINKED_LEGACY"),evidence->PriceImportReferences.linkedRows(evidence).contains(id),Set.of());
  }

  public void settlementRow(String unit,long id) {
    retire(unit,Set.of("SETTLE_FIXED","SETTLE_LINKED"),Set.of(id),Set.of());
  }

  public void scrapRow(String unit,long id,int ruleRevision) {
    retire(unit,Set.of("SCRAP_PRICE"),evidence->PriceImportReferences.scrapRows(evidence)
        .stream().anyMatch(row->row.path("id").asLong()==id && row.path("ruleRevision").asInt()==ruleRevision),Set.of());
  }

  public void scrap(String unit,String batch) {
    retire(unit,Set.of("SCRAP_PRICE"),evidence->PriceImportReferences.scrap(evidence).contains(batch),Set.of());
  }

  public void range(String unit,Collection<Long> batches) {
    retire(unit,Set.of("RANGE_FACTOR","RANGE_LEGACY_FACTOR"),evidence->PriceImportReferences.range(evidence).stream().anyMatch(batches::contains),Set.of());
  }

  public void rangeRow(String unit,long id) {
    retire(unit,Set.of("RANGE_FACTOR","RANGE_LEGACY_FACTOR","RANGE_QTY"),
        evidence->PriceImportReferences.usesRangeRow(evidence,id),Set.of());
  }

  private void retire(String unit, Set<String> types, Collection<Long> ids, Set<Long> blocked) {
    if (!ids.isEmpty()) retire(unit,types,null,blocked,Set.copyOf(ids));
  }

  private void retire(String unit, Set<String> types, Predicate<JsonNode> fromBatch, Set<Long> blocked) {
    retire(unit,types,fromBatch,blocked,Set.of());
  }

  private void retire(String unit, Set<String> types, Predicate<JsonNode> fromBatch, Set<Long> blocked, Set<Long> sourceIds) {
    var rows = jdbc.query("""
        SELECT id,source_type,source_record_id,first_use_json,source_evidence_json
        FROM lp_material_monthly_price
        WHERE business_unit_type=:unit AND disabled=0
        ORDER BY family_hash,applicability_hash,id FOR UPDATE
        """, Map.of("unit", unit), (row, index) -> {
      return adopted(row.getLong("id"),
          blocked.contains(row.getLong("id")) || (types.contains(row.getString("source_type"))
              && (fromBatch == null ? sourceIds.contains(row.getLong("source_record_id"))
                  : fromBatch.test(codec.decode(row.getString("source_evidence_json"),JsonNode.class)))),
          row.getString("first_use_json"));
    });
    disable(unit, rows);
  }

  private Adopted adopted(long id, boolean selected, String firstUse) {
    var dependencies = new HashSet<Long>();
    codec.decode(firstUse, JsonNode.class).path("dependencies")
        .forEach(value -> dependencies.add(value.path("monthlyPriceId").asLong()));
    return new Adopted(id, selected, dependencies);
  }

  private Set<Long> disable(String unit, List<Adopted> rows) {
    var dependents = new HashMap<Long, List<Long>>();
    var retired = new LinkedHashSet<Long>();
    for (var row : rows) {
      if (row.selected()) retired.add(row.id());
      for (long dependency : row.dependencies())
        dependents.computeIfAbsent(dependency, ignored -> new ArrayList<>()).add(row.id());
    }
    var queue = new ArrayDeque<>(retired);
    while (!queue.isEmpty())
      for (long id : dependents.getOrDefault(queue.removeFirst(), List.of()))
        if (retired.add(id)) queue.addLast(id);
    var updates = retired.stream().map(id -> Map.of("id", id, "unit", unit)).toList();
    if (!updates.isEmpty())
      jdbc.batchUpdate("""
          UPDATE lp_material_monthly_price SET disabled=1
          WHERE id=:id AND business_unit_type=:unit AND disabled=0
          """,
          updates.toArray(Map[]::new));
    return retired;
  }
}
