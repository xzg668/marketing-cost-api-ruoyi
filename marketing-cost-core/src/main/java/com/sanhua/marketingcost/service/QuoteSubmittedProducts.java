package com.sanhua.marketingcost.service;

import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 整单尚未提交时，只保护前面各事业部已由 OA 确认接收的行。退回后恢复开放。 */
@Service
public class QuoteSubmittedProducts {
  public static final String LATEST_EFFECTIVE = """
      SELECT * FROM lp_quote_final_submission
      WHERE oa_form_id=? AND status NOT IN ('NOT_SENT','REJECTED') ORDER BY id DESC LIMIT 1
      """;
  private final JdbcTemplate jdbc;
  private final IncompleteQuoteRepricing repricing;

  public QuoteSubmittedProducts(JdbcTemplate jdbc, IncompleteQuoteRepricing repricing) {
    this.jdbc = jdbc;
    this.repricing = repricing;
  }

  public Set<Long> handedOff(long formId) {
    record Sent(long itemId, String unit, String month) {}
    var sent = jdbc.query("""
        SELECT item.item_id, current_round.business_unit_type, current_round.accounting_month FROM (%s) current_round
        JOIN JSON_TABLE(current_round.cost_snapshot_json, '$[*]' COLUMNS(item_id BIGINT PATH '$.itemId')) item
        WHERE current_round.status='PARTIAL'
        """.formatted(LATEST_EFFECTIVE), (rs, n) -> new Sent(rs.getLong(1), rs.getString(2), rs.getString(3)), formId);
    if (sent.isEmpty()) return Set.of();
    var prior = sent.getFirst();
    if (repricing.reopensPartial(formId, prior.unit(), prior.month())) return Set.of();
    return Set.copyOf(sent.stream().map(Sent::itemId).toList());
  }

  public void requireOpen(long formId, long itemId) {
    if (handedOff(formId).contains(itemId)) throw new IllegalArgumentException("本产品成本已提交 OA，不能再次修改或核算");
  }
}
