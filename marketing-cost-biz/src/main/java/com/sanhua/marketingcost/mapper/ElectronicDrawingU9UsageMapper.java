package com.sanhua.marketingcost.mapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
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

  /** For reels, the drawing is an occurrence count. The exact U9 parent supplies the issue quantity. */
  @Select("""
      <script>
      WITH requested AS (
        <foreach collection="rows" item="row" separator=" UNION ALL ">
          SELECT #{row.nodeId} AS node_id, #{row.parentCode} AS parent_code,
                 #{row.materialCode} AS material_code, #{row.priceOrg} AS price_org
        </foreach>
      ), eligible AS (
        SELECT r.node_id AS nodeId, CAST(d.qty AS DECIMAL(38,16))
                 * (CAST(u.qty_per_parent AS DECIMAL(38,16)) / COALESCE(u.parent_base_qty,1)) AS quantity,
               ROW_NUMBER() OVER (PARTITION BY r.node_id ORDER BY u.effective_from DESC,
                      COALESCE(u.effective_to,'9999-12-31') DESC,u.id DESC) AS position
        FROM requested r
        JOIN lp_electronic_drawing_source_node d ON d.id=r.node_id
        JOIN lp_bom_u9_source u ON u.child_material_no=r.material_code
          AND u.parent_material_no=r.parent_code AND u.price_org_code=r.price_org
        WHERE NULLIF(TRIM(d.quantity_unit),'') IS NULL AND d.qty &gt; 0
          AND u.bom_purpose='主制造' AND u.bom_status='已核准' AND u.child_type='标准'
          AND u.issue_unit='卷' AND u.stock_unit='卷'
          AND u.production_unit IN ('只','件','个','颗','粒','台','套','支','片','根','块','pc','pcs','ea')
          AND (u.effective_from IS NULL OR u.effective_from &lt;= #{day})
          AND (u.effective_to IS NULL OR u.effective_to &gt;= #{day})
          AND (u.parent_base_qty IS NULL OR u.parent_base_qty &gt; 0) AND u.qty_per_parent &gt; 0
          AND (u.u9_is_cost_flag IS NULL OR u.u9_is_cost_flag=1)
      )
      SELECT nodeId,quantity FROM eligible WHERE position=1
      </script>
      """)
  List<ReelUsage> reelUsage(@Param("rows") List<DrawingOccurrence> rows, @Param("day") LocalDate day);

  record DrawingOccurrence(long nodeId, String parentCode, String materialCode, String priceOrg) {}
  record ReelUsage(long nodeId, BigDecimal quantity) {}
}
