package com.sanhua.marketingcost.mapper;

/** 工资、辅料的候选发现。料号即使没有档案也可命中 CMS，型号只查本组织有效档案。 */
final class TechnicalReferenceProductSql {
  private TechnicalReferenceProductSql() {}

  static final String EXACT = """
      SELECT DISTINCT e.parent_code
        FROM (
          SELECT #{keyword} AS code
          UNION
          SELECT material_code FROM lp_material_master_raw
           WHERE organization_code=#{materialOrg} AND active_flag=1
             AND LEFT(TRIM(material_model),8)=LEFT(#{keyword},8) AND TRIM(material_model)=#{keyword}
        ) p JOIN cms_cost_source_effective e ON e.parent_code=p.code
      """;
  static final String LIMIT = " ORDER BY e.parent_code LIMIT 101";

  // 同一成品的多条科目只关联一次料品档案。保留原有的字面包含查询。
  static final String TEXT = """
      SELECT DISTINCT e.parent_code FROM (
        SELECT DISTINCT e.parent_code FROM cms_cost_source_effective e
      """;
  static final String MATCH = """
        ) e LEFT JOIN lp_material_master_raw m
          ON m.material_code=e.parent_code AND m.organization_code=#{materialOrg} AND m.active_flag=1
       WHERE LOCATE(#{keyword},e.parent_code)>0 OR LOCATE(#{keyword},m.material_name)>0
          OR LOCATE(#{keyword},m.material_model)>0 OR LOCATE(#{keyword},m.material_spec)>0
      """ + LIMIT;
}
