package com.sanhua.marketingcost.mapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface ElectronicDrawingU9UsageMapper {
  /** Return the latest effective BOM issue quantity in grams for one countable parent. */
  @Select("""
      SELECT CAST(qty_per_parent AS DECIMAL(38,16))
             * CASE WHEN LOWER(TRIM(issue_unit)) IN ('kg','千克','公斤') THEN 1000 ELSE 1 END
             / COALESCE(parent_base_qty, 1)
      FROM lp_bom_u9_source
      WHERE child_material_no = #{material} AND price_org_code = #{org}
        AND bom_purpose = '主制造' AND bom_status = '已核准'
        AND (effective_from IS NULL OR effective_from <= #{day})
        AND (effective_to IS NULL OR effective_to >= #{day})
        AND (parent_base_qty IS NULL OR parent_base_qty > 0) AND qty_per_parent > 0
        AND LOWER(TRIM(issue_unit)) IN ('g','克','kg','千克','公斤')
        AND LOWER(TRIM(production_unit)) IN ('只','件','个','颗','粒','台','套','支','片','根','块','pc','pcs','ea')
        AND (u9_is_cost_flag IS NULL OR u9_is_cost_flag = 1)
      ORDER BY effective_from DESC, COALESCE(effective_to,'9999-12-31') DESC, id DESC
      LIMIT 1
      """)
  BigDecimal latestUsageGrams(@Param("material") String material, @Param("org") String priceOrg,
      @Param("day") LocalDate businessDate);
}
