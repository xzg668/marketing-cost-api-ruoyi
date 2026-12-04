package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
@Transactional(readOnly = true)
public class FinancialReportSources {
  public record Pair(String productCode, String oaNo, long itemId, LocalDateTime firstQuotedAt,
                     String originMonth, long sourceVersionId, Long baselineVersionId,
                     Long comparisonVersionId, String baselineState, String comparisonState) {}

  private record Origin(String product, String oa, long item, LocalDateTime time, String month,
                        long source, int priority, Long version) {}
  private record Target(Long version, String state) {}
  private static final Target MISSING = new Target(null,"NOT_CALCULATED");
  private final NamedParameterJdbcTemplate db;

  public FinancialReportSources(JdbcTemplate jdbc) {
    this.db = new NamedParameterJdbcTemplate(jdbc);
  }

  public long count(Scope scope) {
    return db.queryForObject("SELECT COUNT(*) FROM (" + FinancialReportSourceSql.origins() + ") matched",
        params(scope),Long.class);
  }

  public List<Pair> page(Scope scope) {
    var params = params(scope);
    var origins = db.query(FinancialReportSourceSql.origins() + " LIMIT :size OFFSET :offset",params,
        (rs,row) -> new Origin(rs.getString("product_code"),rs.getString("oa"),rs.getLong("item"),
            rs.getObject("first_at",LocalDateTime.class),rs.getString("origin_month"),
            rs.getLong("source_id"),rs.getInt("priority"),rs.getObject("validated_id",Long.class)));
    if (origins.isEmpty()) return List.of();
    var ids = origins.stream().filter(o -> o.priority != 1).map(Origin::source).distinct().toList();
    Map<Long,Target> targets = new HashMap<>();
    if (!ids.isEmpty()) {
      db.query(FinancialReportSourceSql.targets(scope.review()),params.addValue("ids",ids),rs -> {
        targets.putIfAbsent(rs.getLong("source_id"),
            new Target(rs.getObject("target_id",Long.class),rs.getString("target_state")));
      });
    }
    Target missing = MISSING;
    if (!scope.review() && targets.size() < ids.size() && Boolean.TRUE.equals(db.queryForObject("""
        SELECT EXISTS(SELECT 1 FROM lp_monthly_reprice_batch WHERE business_unit_type=:unit
          AND pricing_month=:target AND confirmed_at IS NULL AND status<>'CONFIRMED')
        """,params,Boolean.class))) {
      missing = new Target(null,"UNPUBLISHED");
    }
    Target absent = missing;
    return origins.stream().map(o -> {
      Target target = o.priority == 1
          ? new Target(o.version,o.version == null ? "DATA_ISSUE" : "CLOSED")
          : targets.getOrDefault(o.source,absent);
      return new Pair(o.product,o.oa,o.item,o.time,o.month,o.source,o.priority == 0 ? o.version : null,
          target.version,o.priority == 0 ? (o.version == null ? "DATA_ISSUE" : "CLOSED") : "ABSENT",target.state);
    }).toList();
  }

  private static MapSqlParameterSource params(Scope s) {
    return new MapSqlParameterSource().addValue("unit",s.unit()).addValue("base",s.baseline())
        .addValue("target",s.comparison()).addValue("review",s.review()).addValue("oa",s.oa())
        .addValue("item",s.item()).addValue("product",s.product()).addValue("size",s.size())
        .addValue("offset",s.offset());
  }
}
