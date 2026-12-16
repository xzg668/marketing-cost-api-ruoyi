package com.sanhua.marketingcost.service.costing;

import java.util.List;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 工资和非包装辅料共用一份成品选择。该选择不会改变报价、包装、费率或 BOM 的产品身份。 */
@Component
public class CmsProductLookup {
  private final JdbcTemplate jdbc;

  public CmsProductLookup(JdbcTemplate jdbc) {
    this.jdbc = jdbc;
  }

  public record Candidate(String materialCode, String model, String specification, String name) {}

  public record Match(String model, String organization, List<Candidate> candidates, String selected, boolean saved) {
    public boolean awaitingChoice() { return selected == null && candidates.size() > 1; }

    public String requireResolved() {
      if (awaitingChoice()) throw new IllegalArgumentException("型号 " + model + " 对应多个成品，请先选择工资和辅料使用的料号");
      return selected;
    }
  }

  public Match inspect(Long itemId, String month, String organization, String code, String model) {
    if (!ProductPropertyCoefficients.isModelOnly(code, model))
      return new Match(model, organization, List.of(), code, false);
    String value = model.trim();
    var candidates = jdbc.query("""
        SELECT m.material_code,m.material_model,m.material_spec,m.material_name
          FROM lp_material_master_raw m
         WHERE m.organization_code=? AND m.active_flag=1 AND m.main_category_code LIKE '10%'
           AND LEFT(TRIM(m.material_model),8)=LEFT(?,8) AND TRIM(m.material_model)=?
         ORDER BY m.material_code
        """, (rs,n) -> new Candidate(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4)),
        organization, value, value);
    if (candidates.size() < 2)
      return new Match(value, organization, List.copyOf(candidates),
          candidates.isEmpty() ? null : candidates.getFirst().materialCode(), false);
    var codes = jdbc.queryForList("""
        SELECT material_code FROM lp_quote_model_cms_choice
        WHERE oa_form_item_id=? AND period_month=? AND material_org=? AND quote_model=?
        """, String.class, itemId, month, organization, value);
    var selected = codes.isEmpty() ? null : codes.getFirst();
    boolean valid = candidates.stream().anyMatch(row -> Objects.equals(row.materialCode(), selected));
    return new Match(value, organization, List.copyOf(candidates), valid ? selected : null, valid);
  }
}
