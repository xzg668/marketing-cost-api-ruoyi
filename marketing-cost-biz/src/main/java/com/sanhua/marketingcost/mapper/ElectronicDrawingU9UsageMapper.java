package com.sanhua.marketingcost.mapper;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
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

  @Select("""
      <script>
      SELECT id, drawing_code, source_name, material, qty, quantity_unit, match_status,
             technical_item_no, resolved_material_code, reference_weight, reference_weight_unit
      FROM lp_electronic_drawing_source_node WHERE id IN
        <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
      </script>
      """)
  List<ElectronicDrawingSourceNode> drawingRows(@Param("ids") java.util.Collection<Long> ids);

  /** 复用已审树时路径里的 ED 编号不换，明细上的来源节点才含本次核实后的件数。 */
  @Select("""
      <script>
      SELECT supplement_version_id AS versionId, path AS sourcePath, source_electronic_node_id AS nodeId
      FROM lp_quote_bom_supplement_detail
      WHERE node_source_type='E_DRAWING' AND source_electronic_node_id IS NOT NULL
        AND supplement_version_id IN
        <foreach collection="versions" item="version" open="(" separator="," close=")">#{version}</foreach>
      </script>
      """)
  List<CurrentNode> currentNodes(@Param("versions") java.util.Collection<Long> versions);

  record CurrentNode(Long versionId, String sourcePath, Long nodeId) {}

  /** 同一图库零件在不同母件下的发料量可以不同。计件用量已是图库件数。 */
  @Select("""
      <script>
      SELECT u.parent_material_no AS parentCode, u.child_material_no AS materialCode,
             m.material_name AS name, m.material_spec AS specification, m.drawing_no AS drawingNo,
             m.unit AS unit, u.issue_unit AS issueUnit, u.stock_unit AS stockUnit,
             u.qty_per_parent AS quantity, COALESCE(u.parent_base_qty,1) AS base,
             u.effective_from AS effectiveFrom, u.id AS sourceId
      FROM lp_bom_u9_source u
      JOIN lp_material_master_raw m ON m.material_code=u.child_material_no
        AND m.organization_code=#{materialOrg} AND m.active_flag=1 AND m.shape_attr='采购件'
      WHERE u.price_org_code=#{priceOrg} AND u.parent_material_no IN
        <foreach collection="parents" item="code" open="(" separator="," close=")">#{code}</foreach>
        AND u.bom_purpose='主制造' AND u.bom_status='已核准' AND u.child_type='标准'
        AND u.production_unit IN ('只','件','个','颗','粒','台','套','支','片','根','块','pc','pcs','ea')
        AND (u.effective_from IS NULL OR u.effective_from &lt;= #{day})
        AND (u.effective_to IS NULL OR u.effective_to &gt;= #{day})
        AND (u.parent_base_qty IS NULL OR u.parent_base_qty &gt; 0) AND u.qty_per_parent &gt; 0
        AND (u.u9_is_cost_flag IS NULL OR u.u9_is_cost_flag=1)
        AND u.issue_unit IN ('千克','公斤','kg','克','g','米','m','升','L','毫升','mL','平方米','㎡','m²')
      ORDER BY u.effective_from DESC, u.id DESC
      </script>
      """)
  List<DirectIssue> directIssues(@Param("parents") java.util.Collection<String> parents,
      @Param("priceOrg") String priceOrg, @Param("materialOrg") String materialOrg, @Param("day") LocalDate day);

  record DirectIssue(String parentCode, String materialCode, String name, String specification,
      String drawingNo, String unit, String issueUnit, String stockUnit, BigDecimal quantity, BigDecimal base,
      LocalDate effectiveFrom, Long sourceId) {}

  /** 只认本单本月当前制造件版本中的同一图库行。配方和财务修正已有实际用量，不再转换。 */
  @Select("""
      SELECT d.id AS nodeId, j.unit AS unit, j.actual AS actual
      FROM lp_quote_tech_product p
      JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.module_type='MANUFACTURING' AND m.required_flag=1
      JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id AND v.product_id=p.id
      JOIN JSON_TABLE(v.manufacturing_json,'$.supplies[*]' COLUMNS(
        node_id BIGINT PATH '$.sourceNodeId', mode VARCHAR(20) PATH '$.mode',
        item_no VARCHAR(128) PATH '$.itemNo', unit VARCHAR(16) PATH '$.unit',
        actual DECIMAL(38,16) PATH '$.quantityPerParent')) j
      JOIN lp_electronic_drawing_source_node d ON d.id=j.node_id AND d.supplement_version_id=#{source}
      WHERE p.active_flag=1 AND p.oa_form_item_id=#{item} AND p.accounting_month=#{month}
        AND JSON_EXTRACT(v.manufacturing_json,'$.evidence.drawingSourceVersionId')=#{source}
        AND j.mode='PURCHASE' AND j.actual>0 AND d.match_status='TECH_PURCHASE'
        AND d.quantity_unit IS NULL AND d.resolved_material_code IS NULL
        AND BINARY j.item_no=BINARY d.technical_item_no
      """)
  List<PurchaseAmount> purchaseAmounts(@Param("item") Long item, @Param("month") String month,
      @Param("source") Long source);

  record PurchaseAmount(Long nodeId, String unit, BigDecimal actual) {}
}
