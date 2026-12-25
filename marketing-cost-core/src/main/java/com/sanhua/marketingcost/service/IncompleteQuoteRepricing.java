package com.sanhua.marketingcost.service;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/** 只处理调价已生效、最近一次有效结账只覆盖部分产品的在办 OA 单。 */
@Service
public class IncompleteQuoteRepricing {
  public record PreviousClose(String closedMonth, int closedProducts, int totalProducts,
      String periodMonth, int currentProducts) {
    public boolean needsCosting() { return currentProducts < totalProducts; }
  }

  private final NamedParameterJdbcTemplate jdbc;
  private final QuoteMonthCloseLocks locks;
  private final QuotePricingPeriod periods;

  public IncompleteQuoteRepricing(NamedParameterJdbcTemplate jdbc, QuoteMonthCloseLocks locks,
      QuotePricingPeriod periods) {
    this.jdbc = jdbc;
    this.locks = locks;
    this.periods = periods;
  }

  public PreviousClose forOrder(long formId, String unit, String period) {
    return forOrders(List.of(formId), unit, period).get(formId);
  }

  public boolean enabledFor(String unit) {
    return QuoteMonthCloseLocks.COMMERCIAL.equals(unit) && locks.permitsChanges();
  }

  public boolean reopensPartial(long formId, String unit, String submittedMonth) {
    if (!enabledFor(unit)) return false;
    String active = periods.currentMonth(unit);
    return submittedMonth.compareTo(active) < 0 && forOrder(formId, unit, active) != null;
  }

  /** 按产品行核对，不能用料号去重或用调价批次成本补齐。只读当前普通核算的进度，提交仍逐行校验保存的版本。 */
  public Map<Long, PreviousClose> forOrders(Collection<Long> ids, String unit, String period) {
    if (ids.isEmpty() || !enabledFor(unit)) return Map.of();
    String month = period == null ? periods.currentMonth(unit) : period;
    var result = new LinkedHashMap<Long, PreviousClose>();
    jdbc.query("""
        WITH history AS (
          SELECT i.oa_form_id, c.active_period_month, COUNT(*) AS closed_count,
            ROW_NUMBER() OVER (PARTITION BY i.oa_form_id ORDER BY c.active_period_month DESC) AS pos
          FROM oa_form_item i JOIN oa_form f ON f.id=i.oa_form_id
          JOIN lp_quote_month_close_item ci ON ci.oa_form_item_id=i.id AND BINARY ci.oa_no=BINARY f.oa_no
          JOIN lp_quote_month_close c ON c.id=ci.close_id
          WHERE i.oa_form_id IN (:ids) AND f.deleted=0 AND i.deleted=0
            AND f.business_unit_type=:unit AND i.business_unit_type=:unit AND c.active_period_month<:month
          GROUP BY i.oa_form_id,c.active_period_month
        )
        SELECT h.oa_form_id, h.active_period_month, h.closed_count, COUNT(*) total_count, COUNT(v.id) current_count
        FROM history h JOIN lp_oa_quote_document d ON d.oa_form_id=h.oa_form_id
        JOIN oa_form_item i ON i.oa_form_id=h.oa_form_id AND i.deleted=0 AND i.business_unit_type=:unit
        LEFT JOIN lp_quote_costing_workspace w ON w.oa_form_item_id=i.id AND w.period_month=:month
          AND w.business_unit_type=:unit AND w.workspace_status='SUCCESS'
        LEFT JOIN lp_quote_cost_run_version v ON v.id=i.confirmed_cost_version_id AND v.id=w.current_cost_version_id
          AND v.oa_form_item_id=i.id AND v.business_unit_type=:unit AND v.pricing_month=:month
          AND (v.reprice_no IS NULL OR v.reprice_no='') AND v.status IN ('SUCCESS','CONFIRMED')
          AND v.final_quote_amount>=0
        LEFT JOIN lp_oa_workflow_state flow ON flow.source_system=d.source_system AND flow.environment=d.environment
          AND flow.workflow_request_id=d.external_document_id
        LEFT JOIN lp_quote_final_submission s ON s.id=(
          SELECT MAX(id) FROM lp_quote_final_submission WHERE oa_form_id=h.oa_form_id
            AND status NOT IN ('NOT_SENT','REJECTED'))
        WHERE h.pos=1 AND EXISTS (SELECT 1 FROM lp_monthly_reprice_batch b
          WHERE b.business_unit_type=:unit AND b.contract_version=1 AND b.pricing_month=:month
            AND b.confirmed_at IS NOT NULL)
          AND flow.sync_error IS NULL AND (COALESCE(flow.applied_version,0)=0 OR
            (flow.state IN ('COSTING','RECOSTING','TECHNICAL') AND flow.form_version=d.source_version
              AND flow.observed_form_version<=d.source_version))
          AND (s.id IS NULL OR (s.status='PARTIAL' AND s.source_form_version=d.source_version
            AND BINARY s.external_document_id=BINARY d.external_document_id
            AND BINARY s.source_system=BINARY d.source_system AND BINARY s.environment=BINARY d.environment
            AND s.accounting_month<=:month))
        GROUP BY h.oa_form_id,h.active_period_month,h.closed_count
        HAVING h.closed_count < COUNT(*)
        """, Map.of("ids", ids, "unit", unit, "month", month), rs -> {
      result.put(rs.getLong("oa_form_id"), new PreviousClose(rs.getString("active_period_month"),
          rs.getInt("closed_count"), rs.getInt("total_count"), month, rs.getInt("current_count")));
    });
    return result;
  }
}
