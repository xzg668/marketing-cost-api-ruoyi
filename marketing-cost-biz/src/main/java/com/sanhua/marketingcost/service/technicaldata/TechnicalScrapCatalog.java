package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingScrap;
import com.sanhua.marketingcost.mapper.EffectiveScrapSql;
import java.text.Normalizer;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 从本事业部当月可用的回收料中选用。本单的选择不会修改公共映射。 */
@Component
public class TechnicalScrapCatalog {
  private final NamedParameterJdbcTemplate jdbc;
  private static final Pattern SEPARATORS = Pattern.compile("[\\s,，、_-]+");
  private static final Pattern STAINLESS = Pattern.compile("(?:SUS|不锈钢)(?=[0-9]{3})");
  private static final String CATALOG = """
      SELECT c.code, COALESCE(NULLIF(c.name,''),s.material_name) AS name,
             COALESCE(NULLIF(c.unit,''),s.unit) AS unit,
             COALESCE(NULLIF(c.spec,''),s.material_spec) AS spec, s.material_model,
             c.raw_code, c.raw_name, c.raw_spec, m.material_model AS raw_model, m.global_seg_4_material
        FROM (
          SELECT scrap_code AS code, scrap_name AS name, scrap_unit AS unit, scrap_spec AS spec,
                 material_code AS raw_code, material_name AS raw_name, material_spec AS raw_spec
            FROM (%s) effective
          UNION ALL
          SELECT material_code COLLATE utf8mb4_0900_ai_ci, material_name COLLATE utf8mb4_0900_ai_ci,
                 unit COLLATE utf8mb4_0900_ai_ci, specification COLLATE utf8mb4_0900_ai_ci, NULL, NULL, NULL
            FROM lp_scrap_price WHERE business_unit_type=:unit AND price_month=:month AND voided=0
        ) c
        LEFT JOIN lp_material_master_raw s ON s.material_code=c.code AND s.organization_code=:org AND s.active_flag=1
        LEFT JOIN lp_material_master_raw m ON m.material_code=c.raw_code AND m.organization_code=:org AND m.active_flag=1
       WHERE c.code IS NOT NULL AND TRIM(c.code)<>''
      """.formatted(EffectiveScrapSql.rows(":month", " AND business_unit_type=:unit"));

  public TechnicalScrapCatalog(JdbcTemplate jdbc) {
    this.jdbc = new NamedParameterJdbcTemplate(jdbc);
  }

  public record Option(String materialNo, String name, String unit, String model, String specification,
      String matchedMaterial) {}
  private record Match(int rank, Option option) {}

  public List<Option> search(String unitType, String month, String org, String keyword) {
    String term = STAINLESS.matcher(normalize(keyword)).replaceAll("");
    if (term.isEmpty()) return List.of();
    var raw = List.of("raw_code", "raw_name", "raw_spec", "raw_model", "global_seg_4_material");
    var matches = jdbc.query(CATALOG, Map.of("unit", unitType, "month", month, "org", org), (rs, i) -> {
      var code = rs.getString("code").trim();
      var name = rs.getString("name");
      var unit = rs.getString("unit");
      var model = rs.getString("material_model");
      var spec = rs.getString("spec");
      if (!"kg".equals(TechnicalBomValidation.unit(unit)) && !"g".equals(TechnicalBomValidation.unit(unit))) return null;
      String basis = null;
      int rank;
      if (code.equalsIgnoreCase(keyword.trim())) rank = 0;
      else if (normalize(code).contains(term) || normalize(name).contains(term)
          || normalize(model).contains(term) || normalize(spec).contains(term)) rank = 1;
      else {
        for (var field : raw) {
          var text = rs.getString(field);
          if (normalize(text).contains(term)) { basis = text; break; }
        }
        if (basis == null) return null;
        rank = 2;
      }
      return new Match(rank, new Option(code, name, unit, model, spec, basis));
    });
    var result = new LinkedHashMap<String, Option>();
    matches.stream().filter(java.util.Objects::nonNull)
        .sorted(Comparator.comparingInt(Match::rank).thenComparing(m -> m.option().materialNo())
            .thenComparing(m -> m.option().name() == null)
            .thenComparing(m -> java.util.Objects.toString(m.option().matchedMaterial(), "")))
        .forEach(m -> result.putIfAbsent(m.option().materialNo(), m.option()));
    return result.values().stream().limit(50).toList();
  }

  /** 手填值就是废料标识。按技术补价的公斤口径取价，不创建 U9 主档。 */
  ManufacturingScrap resolve(String unitType, String month, String org, String code, String text, boolean noScrap) {
    if (noScrap) {
      if (code != null && !code.isBlank() || text != null && !text.isBlank())
        throw new IllegalArgumentException("已选无废料，不能同时填写回收废料");
      return null;
    }
    if (text != null && !text.isBlank()) {
      String value = text.strip();
      if (code != null && !code.isBlank()) throw new IllegalArgumentException("请选择或手填一种回收废料");
      if (value.length() > 64) throw new IllegalArgumentException("回收废料最多填写 64 个字符");
      return new ManufacturingScrap(value, value, "KG", "MANUAL");
    }
    if (code == null || code.isBlank()) throw new IllegalArgumentException("请选择或手填回收废料");
    var choice = search(unitType, month, org, code).stream().filter(row -> row.materialNo().equals(code)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("回收废料已变化，请按当前月份重新选择"));
    return new ManufacturingScrap(choice.materialNo(), choice.name(), choice.unit(), "SELECTED");
  }

  private static String normalize(String value) {
    if (value == null) return "";
    String text = Normalizer.normalize(value, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
    return SEPARATORS.matcher(text).replaceAll("");
  }
}
