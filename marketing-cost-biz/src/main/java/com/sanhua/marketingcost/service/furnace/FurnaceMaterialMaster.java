package com.sanhua.marketingcost.service.furnace;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
public class FurnaceMaterialMaster {
  public record Identity(String drawing, String specification) {}

  private final JdbcTemplate db;

  public FurnaceMaterialMaster(JdbcTemplate db) { this.db = db; }

  /** 补录可能早于首次核算同步。优先读本组织当前有效档案，缺档时再查本事业部已同步的料品。 */
  public Map<String, Identity> components(String organization, Collection<String> codes) {
    if (codes.isEmpty()) return Map.of();
    var matches = new LinkedHashMap<String, Identity>();
    new NamedParameterJdbcTemplate(db).query("""
        SELECT material_code, drawing_no, material_spec
        FROM lp_material_master_raw
        WHERE organization_code=:org AND active_flag=1 AND material_code IN (:codes)
        UNION ALL
        SELECT m.material_code, m.drawing_no, m.item_spec
        FROM lp_material_master m
        WHERE :org='COMMERCIAL' AND m.business_unit_type='COMMERCIAL' AND m.material_code IN (:codes)
          AND NOT EXISTS (SELECT 1 FROM lp_material_master_raw r
              WHERE r.organization_code=:org AND r.active_flag=1 AND r.material_code=m.material_code)
        """, Map.of("org", organization, "codes", codes), row -> {
          matches.put(FurnaceProcesses.normalized(row.getString(1)), new Identity(row.getString(2), row.getString(3)));
        });
    return matches;
  }

  public FurnaceDivision division(String businessUnit, String materialNo, String model) {
    if (!"COMMERCIAL".equals(businessUnit)) return FurnaceDivision.OTHER;
    // 有料号但档案未建全时也不能借用同型号的其他成品。
    boolean numbered = materialNo != null && !materialNo.isBlank();
    if (!numbered && (model == null || model.isBlank())) return FurnaceDivision.UNKNOWN;
    String key = numbered ? materialNo.strip() : model.strip();
    var sql = "SELECT DISTINCT biz_unit FROM lp_material_master WHERE business_unit_type='COMMERCIAL' "
        + "AND NULLIF(TRIM(biz_unit),'') IS NOT NULL AND " + (numbered ? "material_code=?" : "item_model=?");
    var units = db.queryForList(sql, String.class, key);
    if (!units.isEmpty()) return FurnaceDivision.from(units);

    // 报价补录经常早于核算同步。仍按原来的料号或完整型号查商用组织有效档案。
    var active = "SELECT DISTINCT production_division FROM lp_material_master_raw "
        + "WHERE organization_code='COMMERCIAL' AND active_flag=1 AND "
        + (numbered ? "material_code=?" : "material_model=?");
    return FurnaceDivision.from(db.queryForList(active, String.class, key));
  }
}
