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

  public QuoteSubmittedProducts(JdbcTemplate jdbc) { this.jdbc = jdbc; }

  public Set<Long> handedOff(long formId) {
    return Set.copyOf(jdbc.queryForList("""
        SELECT item.item_id FROM (%s) current_round
        JOIN JSON_TABLE(current_round.cost_snapshot_json, '$[*]' COLUMNS(item_id BIGINT PATH '$.itemId')) item
        WHERE current_round.status='PARTIAL'
        """.formatted(LATEST_EFFECTIVE), Long.class, formId));
  }

  public void requireOpen(long formId, long itemId) {
    if (handedOff(formId).contains(itemId)) throw new IllegalArgumentException("本产品成本已提交 OA，不能再次修改或核算");
  }
}
