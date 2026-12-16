package com.sanhua.marketingcost.service.costing;

import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.util.StringUtils;

/** 专用费率和整机取价按同一品名识别。档案仅补全采购身份，不展开制造结构。 */
public record OemCompressorMaterial(String code, String name, String model, String unit) {
  private static String text(String value) {
    return !StringUtils.hasText(value) || Set.of("/", "／", "-", "—").contains(value.strip()) ? null : value.strip();
  }

  public static boolean matches(JdbcTemplate jdbc, String org, String code, String name, String model, String spec) {
    String explicit = text(name);
    if (explicit != null) return explicit.contains("压缩机");
    return resolve(jdbc, org, code, null, model, spec) != null;
  }

  public static OemCompressorMaterial resolve(JdbcTemplate jdbc, String org, String code, String name,
      String model, String spec) {
    name = text(name);
    if (name != null && !name.contains("压缩机")) return null;
    model = text(model);
    if (code == null || ProductPropertyCoefficients.isModelOnly(code, model)
        || code.startsWith("SPEC:") || code.startsWith("SPEC#")) {
      code = null;
      if (model == null) model = text(spec);
    }
    if (code == null && model == null) return null;
    String query = """
        SELECT material_code, material_name, material_model, unit FROM lp_material_master_raw
        WHERE active_flag=1 AND organization_code=? AND
        """ + (code == null ? "LEFT(TRIM(material_model),8)=LEFT(?,8) AND TRIM(material_model)=?" : "material_code=?")
        + " ORDER BY material_code LIMIT 2";
    var rows = jdbc.query(query, (rs, i) -> new OemCompressorMaterial(rs.getString(1), text(rs.getString(2)),
        text(rs.getString(3)), text(rs.getString(4))),
        code == null ? new Object[]{org, model, model} : new Object[]{org, code});
    // 型号歧义不能据第一条档案选料号或推断名称。
    var master = rows.size() == 1 ? rows.getFirst() : null;
    if (name == null && master != null) name = master.name();
    if (name == null || !name.contains("压缩机")) return null;
    if (code == null && master != null) code = master.code();
    if (model == null && master != null) model = master.model();
    return new OemCompressorMaterial(code == null ? "" : code, name, model, master == null || master.unit() == null ? "件" : master.unit());
  }
}
