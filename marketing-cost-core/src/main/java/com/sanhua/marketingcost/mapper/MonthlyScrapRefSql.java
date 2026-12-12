package com.sanhua.marketingcost.mapper;

/** Period selection shared by quotation costing, formula preparation and input revisions. */
public final class MonthlyScrapRefSql {
  private MonthlyScrapRefSql() {}

  public static String mybatis() { return mapperQuery(false, false); }
  public static String batch() { return mapperQuery(false, true); }
  public static String settlement() { return mapperQuery(true, false); }
  private static String mapperQuery(boolean global, boolean requested) {
    String codes = "<foreach collection='codes' item='code' open='(' separator=',' close=')'>#{code}</foreach>";
    String projection = requested
        ? "SELECT r.*,req.code requested_material_code FROM ranked r JOIN ("
          + "<foreach collection='codes' item='code' separator=' UNION ALL '>SELECT CONVERT(#{code} USING utf8mb4) COLLATE utf8mb4_0900_ai_ci code</foreach>"
          + ") req ON r.material_code=req.code WHERE precedence_rank=1 ORDER BY req.code,r.id,r.scrap_code"
        : effectiveRows();
    return "<script>" + choices("#{unit}", "#{month}", "#{date}", " AND material_code IN " + codes, global, projection)
        .replace("<=", "&lt;=").replace("<>", "!=") + "</script>";
  }

  public static String select(String unit, String month, String date, String scope, boolean global) {
    return choices(unit, month, date, scope, global, effectiveRows());
  }

  private static String effectiveRows() {
    return "SELECT * FROM ranked WHERE precedence_rank=1 ORDER BY material_code,id,scrap_code";
  }

  private static String choices(String unit, String month, String date, String scope, boolean global, String projection) {
    String unitFilter = global ? "(business_unit_type=" + unit + " OR business_unit_type IS NULL)" : "business_unit_type=" + unit;
    String rows = EffectiveScrapSql.rows(month, " AND " + unitFilter + scope);
    return "WITH ranked AS (SELECT e.*,1 precedence_rank FROM (" + rows + ") e " +
        "WHERE (" + date + " IS NULL OR ((effective_from IS NULL OR effective_from<=" + date +
        ") AND (effective_to IS NULL OR effective_to>=" + date + ")))) " + projection;
  }
}
