package com.sanhua.marketingcost.mapper;

import java.time.LocalDate;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

/** 仅发现可能命中的成品，实际可用版本及父子关系由正式 BOM 读取服务核实。 */
@Mapper
public interface TechnicalDataPackageReferenceMapper {
  @Select("""
      SELECT DISTINCT h.top_product_code
        FROM lp_bom_raw_hierarchy h
        LEFT JOIN lp_material_master_raw m
          ON m.material_code=h.material_code AND m.organization_code=#{materialOrg} AND m.active_flag=1
       WHERE h.material_code=#{code} AND h.source_type='U9' AND h.price_org_code=#{priceOrg}
         AND (h.business_unit_type=#{businessUnit} OR h.business_unit_type IS NULL)
         AND h.effective_from<=#{effectiveDate}
         AND (h.effective_to IS NULL OR h.effective_to>=#{effectiveDate})
         AND COALESCE(NULLIF(TRIM(m.main_category_name),''),h.material_category_2)='包装组件'
       ORDER BY h.top_product_code
      """)
  List<String> exactComponentProducts(@Param("code") String code, @Param("priceOrg") String priceOrg,
      @Param("materialOrg") String materialOrg, @Param("businessUnit") String businessUnit,
      @Param("effectiveDate") LocalDate effectiveDate);

  @Select("""
      SELECT p.code
        FROM (
          SELECT DISTINCT h.top_product_code AS code, 0 AS priority, 0 AS catalog_product
            FROM lp_bom_raw_hierarchy h
           WHERE h.top_product_code=#{keyword} AND h.price_org_code=#{priceOrg} AND h.level=0
          UNION ALL
          SELECT m.material_code, CASE WHEN m.material_code=#{keyword} THEN 0 ELSE 1 END,
                 (m.main_category_code LIKE '10%' OR m.main_category_code LIKE '11%')
            FROM lp_material_master_raw m
           WHERE m.organization_code=#{materialOrg} AND m.active_flag=1
             AND (m.material_code=#{keyword}
               OR (LEFT(TRIM(m.material_model),8)=LEFT(#{keyword},8) AND TRIM(m.material_model)=#{keyword}))
        ) p
       WHERE p.catalog_product=1 OR EXISTS (
         SELECT 1 FROM lp_bom_raw_hierarchy h
          WHERE h.top_product_code=p.code AND h.level=0 AND h.source_type='U9' AND h.price_org_code=#{priceOrg}
            AND (h.business_unit_type=#{businessUnit} OR h.business_unit_type IS NULL)
            AND h.effective_from<=#{effectiveDate} AND (h.effective_to IS NULL OR h.effective_to>=#{effectiveDate})
       )
       GROUP BY p.code ORDER BY MIN(p.priority),p.code
      """)
  List<String> exactFinishedProducts(@Param("keyword") String keyword, @Param("priceOrg") String priceOrg,
      @Param("materialOrg") String materialOrg, @Param("businessUnit") String businessUnit,
      @Param("effectiveDate") LocalDate effectiveDate);

  @Select("""
      SELECT DISTINCT h.top_product_code
        FROM lp_bom_raw_hierarchy h
        LEFT JOIN (
          SELECT DISTINCT material_code FROM lp_material_master_raw
           WHERE organization_code=#{materialOrg} AND active_flag=1
             AND (LOCATE(#{keyword},material_model)>0 OR LOCATE(#{keyword},drawing_no)>0
               OR LOCATE(#{keyword},material_spec)>0)
        ) m ON m.material_code=h.material_code
       WHERE h.source_type='U9' AND h.price_org_code=#{priceOrg}
         AND (h.business_unit_type=#{businessUnit} OR h.business_unit_type IS NULL)
         AND h.effective_from<=#{effectiveDate}
         AND (h.effective_to IS NULL OR h.effective_to>=#{effectiveDate})
         AND (LOCATE(#{keyword},h.material_code)>0 OR LOCATE(#{keyword},h.material_name)>0
           OR LOCATE(#{keyword},h.material_spec)>0 OR m.material_code IS NOT NULL)
       ORDER BY h.top_product_code
       LIMIT 101
      """)
  List<String> searchProducts(@Param("keyword") String keyword, @Param("priceOrg") String priceOrg,
      @Param("materialOrg") String materialOrg, @Param("businessUnit") String businessUnit,
      @Param("effectiveDate") LocalDate effectiveDate);
}
