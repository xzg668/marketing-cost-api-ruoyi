package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.mapper.monthly.MonthlyPriceQueryMapper;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 核算月内每个报价产品只看当前成本实际用料，不按开单时间、调价时间或旧月价编号过滤。 */
@Service
public class MonthlyQuoteUsage {
  public record Product(long formId, String oaNo, long itemId, String productName, String model,
      String materialNo, String productCode, long versionId, String usedPrices, String submissionStatus,
      String workspaceStatus) {
    boolean neverSubmitted() { return submissionStatus == null; }
  }

  // 部分提交的快照只覆盖已办理的产品。退回仍保留原提交事实，回执未明时也不自动改成本。
  private static final String SUBMISSION = """
      SELECT s.status FROM lp_quote_final_submission s
      WHERE s.oa_form_id=f.id AND s.business_unit_type=:unit AND s.accounting_month=:month
        AND s.status NOT IN ('NOT_SENT','REJECTED')
        AND JSON_CONTAINS(s.cost_snapshot_json,JSON_OBJECT('itemId',i.id))
      ORDER BY s.id DESC LIMIT 1
      """;
  private static final String USAGE = """
      SELECT f.id form_id,f.oa_no,i.id item_id,i.product_name,
             COALESCE(NULLIF(TRIM(i.sunl_model),''),i.spec) model,i.material_no,
             v.id version_id,v.product_code,w.workspace_status,(%s) submission_status,
             GROUP_CONCAT(DISTINCT p.unit_price ORDER BY p.unit_price) used_prices
      FROM lp_quote_cost_run_version v FORCE INDEX (idx_quote_cost_monthly_lookup)
      JOIN lp_quote_costing_workspace w ON w.current_cost_version_id=v.id
        AND w.oa_form_item_id=v.oa_form_item_id AND w.period_month=:month AND w.business_unit_type=:unit
      JOIN oa_form_item i ON i.id=v.oa_form_item_id AND i.deleted=0 AND i.business_unit_type=:unit
      JOIN oa_form f ON f.id=i.oa_form_id AND f.deleted=0 AND f.business_unit_type=:unit
        AND BINARY f.oa_no=BINARY v.oa_no
      JOIN JSON_TABLE(%s,'$[*]' COLUMNS(price_id BIGINT PATH '$.selection.monthlyPriceId')) used
      JOIN lp_material_monthly_price p ON p.id=used.price_id AND p.business_unit_type=:unit
        AND p.pricing_month=:month
      WHERE v.business_unit_type=:unit AND v.pricing_month=:month AND v.jianji_snapshot_version=1
        AND v.status IN ('SUCCESS','CONFIRMED') AND (%s)
        AND EXISTS (
          SELECT 1 FROM lp_material_monthly_price target
          WHERE target.id IN (:ids) AND target.business_unit_type=:unit AND target.pricing_month=:month
            AND BINARY target.material_code=BINARY p.material_code
            AND (p.material_code<>'' OR BINARY target.specification=BINARY p.specification))
      GROUP BY f.id,i.id,v.id,w.id
      ORDER BY f.oa_no,i.seq,i.id
      """;

  private final NamedParameterJdbcTemplate jdbc;
  private final MonthlyPriceQueryService prices;
  private final QuotePricingPeriod periods;

  public MonthlyQuoteUsage(NamedParameterJdbcTemplate jdbc, MonthlyPriceQueryService prices, QuotePricingPeriod periods) {
    this.jdbc = jdbc;
    this.prices = prices;
    this.periods = periods;
  }

  @Transactional(readOnly = true)
  public List<Product> quotations(String unit, long id) {
    var row = prices.own(unit, id);
    String month = periods.requireActiveMonth(row.getPricingMonth(), unit);
    return affected(unit, month, Set.of(id));
  }

  /** 以与 OA 提交相同的单头锁串行校验提交记录。始终按单头顺序加锁。 */
  long lockForms(String unit, String oaNo, Set<Long> forms) {
    String related = forms.isEmpty() ? "" : " OR id IN (:forms)";
    var locked = jdbc.query("""
        SELECT id,oa_no FROM oa_form WHERE business_unit_type=:unit AND deleted=0 AND (oa_no=:oa%s)
        ORDER BY id FOR UPDATE
        """.formatted(related), Map.of("unit", unit, "oa", oaNo, "forms", forms),
        (row, n) -> Map.entry(row.getString("oa_no"), row.getLong("id")));
    return locked.stream().filter(row -> oaNo.equals(row.getKey())).mapToLong(Map.Entry::getValue)
        .findFirst().orElseThrow(() -> new IllegalArgumentException("当前报价单已变化，请刷新后重新核算"));
  }

  /** 取得产品执行锁后再次核验，入队后已提交、退回或已手工更新的产品不再覆盖。 */
  public boolean pending(String unit, String month, long itemId, long versionId) {
    return !jdbc.queryForList("""
        SELECT w.id FROM lp_quote_costing_workspace w
        JOIN oa_form_item i ON i.id=w.oa_form_item_id AND i.deleted=0
        JOIN oa_form f ON f.id=i.oa_form_id AND f.deleted=0
        WHERE w.oa_form_item_id=:item AND w.period_month=:month AND w.business_unit_type=:unit
          AND w.current_cost_version_id=:version AND i.confirmed_cost_version_id=:version
          AND NOT EXISTS (%s)
        """.formatted(SUBMISSION), Map.of("unit", unit, "month", month, "item", itemId,
            "version", versionId), Long.class).isEmpty();
  }

  List<Product> affected(String unit, String month, Set<Long> priceIds) {
    if (priceIds.isEmpty()) return List.of();
    var params = Map.of("unit", unit, "month", month, "ids", priceIds);
    String sql = USAGE.formatted(SUBMISSION, MonthlyPriceQueryMapper.ADOPTED,
        QuoteVisibilityContext.formCondition("f"));
    return jdbc.query(sql, params, (row, index) -> new Product(row.getLong("form_id"),
        row.getString("oa_no"), row.getLong("item_id"), row.getString("product_name"),
        row.getString("model"), row.getString("material_no"), row.getString("product_code"),
        row.getLong("version_id"),
        Arrays.stream(row.getString("used_prices").split(","))
            .map(value -> new BigDecimal(value).stripTrailingZeros().toPlainString())
            .collect(java.util.stream.Collectors.joining(" / ")),
        row.getString("submission_status"), row.getString("workspace_status")));
  }
}
