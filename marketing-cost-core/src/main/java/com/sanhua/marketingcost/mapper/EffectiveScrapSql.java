package com.sanhua.marketingcost.mapper;

/** Select the whole mapping group before applying any scrap-code or text filter. */
public final class EffectiveScrapSql {
  private EffectiveScrapSql() {}

  public static String rows(String month, String scope) {
    return """
        SELECT v.* FROM (
          SELECT h.*, DENSE_RANK() OVER (
            PARTITION BY business_unit_type, material_code
            ORDER BY CASE WHEN origin='FINANCE' AND effective_month=%1$s THEN 0
                          WHEN origin='CONFIRMED' AND effective_month=%1$s THEN 1
                          WHEN origin='CMS' THEN 2 ELSE 3 END, effective_month DESC, origin ASC
          ) AS version_rank
          FROM lp_material_scrap_effective_ref h WHERE effective_month<=%1$s %2$s
        ) v WHERE version_rank=1
        """.formatted(month, scope);
  }

  public static String page() {
    String sql = rows("#{month}", " AND business_unit_type=#{unit}");
    return "<script>SELECT * FROM (" + sql.replace("<=", "&lt;=") + ") effective " +
        "${ew.customSqlSegment}</script>";
  }
}
