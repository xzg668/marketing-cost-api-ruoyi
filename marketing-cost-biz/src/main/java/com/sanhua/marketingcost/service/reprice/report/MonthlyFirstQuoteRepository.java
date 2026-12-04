package com.sanhua.marketingcost.service.reprice.report;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class MonthlyFirstQuoteRepository {
  static final String SAVED = """
      v.status IN ('SUCCESS','CONFIRMED','HISTORY') AND v.total_cost IS NOT NULL
      AND (v.reprice_no IS NULL OR v.reprice_no='')
      """;
  static final String FIRST_AT = "COALESCE(v.trial_finished_at,v.confirmed_at,v.created_at)";
  private static final String EFFECTIVE_AT = "COALESCE(v.confirmed_at,v.trial_finished_at,v.created_at)";
  private static final String COLUMNS = """
      (business_unit_type,period_month,product_code,close_revision,first_oa_no,first_item_id,
       first_version_id,first_quoted_at,effective_version_id,effective_at)
      """;
  private static final String KEY = "business_unit_type=? AND period_month=? AND product_code=? AND close_revision=?";
  private final JdbcTemplate jdbc;

  public MonthlyFirstQuoteRepository(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  record Quote(String unit, String month, String product, String oa, long item, long firstId,
               LocalDateTime firstAt, long effectiveId, LocalDateTime effectiveAt) {
    boolean precedes(Quote other) {
      int time = firstAt.compareTo(other.firstAt);
      if (time != 0) return time < 0;
      return item != other.item ? item < other.item : firstId < other.firstId;
    }
    boolean newerThan(Quote other) {
      int time = effectiveAt.compareTo(other.effectiveAt);
      return time != 0 ? time > 0 : effectiveId > other.effectiveId;
    }
  }

  List<Quote> source(long id) {
    return jdbc.query("""
        WITH ordinary AS (
          SELECT seed.business_unit_type,seed.pricing_month,seed.product_code,seed.oa_no,seed.oa_form_item_id,
                 v.id,%1$s AS finished,%3$s AS effective
          FROM lp_quote_cost_run_version seed JOIN lp_quote_cost_run_version v
            ON v.oa_form_item_id=seed.oa_form_item_id AND v.business_unit_type=seed.business_unit_type
            AND v.pricing_month=seed.pricing_month AND BINARY v.oa_no=BINARY seed.oa_no
            AND BINARY v.product_code=BINARY seed.product_code
          WHERE seed.id=? AND seed.status IN ('SUCCESS','CONFIRMED','HISTORY') AND seed.total_cost IS NOT NULL
            AND (seed.reprice_no IS NULL OR seed.reprice_no='') AND TRIM(seed.product_code)<>''
            AND seed.oa_no<>'' AND seed.pricing_month IS NOT NULL AND %2$s AND %1$s IS NOT NULL
        ), ranked AS (
          SELECT ordinary.*,ROW_NUMBER() OVER(ORDER BY finished,id) AS first_position,
            FIRST_VALUE(id) OVER(ORDER BY effective DESC,id DESC) AS latest_id,
            MAX(effective) OVER() AS latest_at FROM ordinary
        )
        SELECT business_unit_type,pricing_month AS period_month,product_code,oa_no AS first_oa_no,
          oa_form_item_id AS first_item_id,id AS first_version_id,finished AS first_quoted_at,
          latest_id AS effective_version_id,latest_at AS effective_at FROM ranked WHERE first_position=1
        """.formatted(FIRST_AT,SAVED,EFFECTIVE_AT), MonthlyFirstQuoteRepository::read, id);
  }

  void register(Quote incoming) {
    jdbc.update("INSERT INTO lp_monthly_first_quote " + COLUMNS + """
         VALUES(?,?,?,0,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE close_revision=0
        """, incoming.unit, incoming.month, incoming.product, incoming.oa, incoming.item,
        incoming.firstId, incoming.firstAt, incoming.effectiveId, incoming.effectiveAt);
    Quote current = jdbc.queryForObject("SELECT * FROM lp_monthly_first_quote WHERE " + KEY + " FOR UPDATE",
        MonthlyFirstQuoteRepository::read, incoming.unit, incoming.month, incoming.product, 0);
    boolean sameLine = incoming.item == current.item && incoming.oa.equals(current.oa);
    boolean first = incoming.precedes(current);
    boolean latest = sameLine && incoming.newerThan(current);
    if (!first && !latest) return;
    Quote origin = first ? incoming : current;
    Quote effective = !sameLine || latest ? incoming : current;
    jdbc.update("""
        UPDATE lp_monthly_first_quote SET first_oa_no=?,first_item_id=?,first_version_id=?,
          first_quoted_at=?,effective_version_id=?,effective_at=? WHERE
        """ + KEY, origin.oa, origin.item, origin.firstId, origin.firstAt, effective.effectiveId,
        effective.effectiveAt, incoming.unit, incoming.month, incoming.product, 0);
  }

  int freeze(long closeId) {
    return jdbc.update("INSERT INTO lp_monthly_first_quote " + COLUMNS + """
        WITH ranked AS (
          SELECT locked.business_unit_type,c.period_month,i.product_code,c.id AS close_id,i.oa_no,
            i.oa_form_item_id,v.id AS first_id,%1$s AS first_at,i.cost_version_id,
            COALESCE(locked.confirmed_at,locked.trial_finished_at,locked.created_at) AS locked_at,
            ROW_NUMBER() OVER(PARTITION BY i.product_code ORDER BY %1$s,i.oa_form_item_id,v.id) AS pos
          FROM lp_quote_month_close c JOIN lp_quote_month_close_item i ON i.close_id=c.id
          JOIN lp_quote_cost_run_version locked ON locked.id=i.cost_version_id
          JOIN lp_quote_cost_run_version v ON v.oa_form_item_id=i.oa_form_item_id
            AND v.pricing_month=c.period_month AND v.business_unit_type=locked.business_unit_type
            AND BINARY v.oa_no=BINARY i.oa_no AND BINARY v.product_code=BINARY i.product_code
          WHERE c.id=? AND c.revoked_at IS NULL AND TRIM(i.product_code)<>'' AND %2$s AND %1$s IS NOT NULL
        )
        SELECT business_unit_type,period_month,product_code,close_id,oa_no,oa_form_item_id,
          first_id,first_at,cost_version_id,locked_at FROM ranked WHERE pos=1
        ON DUPLICATE KEY UPDATE close_revision=lp_monthly_first_quote.close_revision
        """.formatted(FIRST_AT, SAVED), closeId);
  }

  public List<String> relatedOrders(String unit, String month, String product, long revision) {
    if (revision == 0) {
      return jdbc.queryForList("""
          SELECT DISTINCT v.oa_no FROM lp_quote_cost_run_version v
          WHERE v.business_unit_type=? AND v.pricing_month=? AND BINARY v.product_code=BINARY ? AND
          """ + SAVED + " ORDER BY v.oa_no", String.class, unit, month, product);
    }
    return jdbc.queryForList("""
        SELECT DISTINCT i.oa_no FROM lp_quote_month_close_item i JOIN lp_quote_month_close c ON c.id=i.close_id
        JOIN lp_quote_cost_run_version v ON v.id=i.cost_version_id WHERE c.id=? AND c.period_month=?
          AND v.business_unit_type=? AND i.product_code=? ORDER BY i.oa_no
        """, String.class, revision, month, unit, product);
  }

  private static Quote read(ResultSet rs, int row) throws SQLException {
    return new Quote(rs.getString("business_unit_type"),rs.getString("period_month"),
        rs.getString("product_code"),rs.getString("first_oa_no"),rs.getLong("first_item_id"),
        rs.getLong("first_version_id"),rs.getObject("first_quoted_at",LocalDateTime.class),
        rs.getLong("effective_version_id"),rs.getObject("effective_at",LocalDateTime.class));
  }
}
