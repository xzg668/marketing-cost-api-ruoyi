package com.sanhua.marketingcost.mapper;

import com.sanhua.marketingcost.dto.AuxCostItemDto;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface AuxCostItemMapper {
  @Select(
      """
          <script>
          SELECT
            e.parent_code AS materialCode,
            NULL AS refMaterialCode,
            e.subject_code AS auxSubjectCode,
            e.subject_name AS auxSubjectName,
            NULL AS floatRate,
            e.amount_yuan AS unitPrice,
            e.source_row_ids AS sourceRowIds,e.period AS sourcePeriod,e.source_table AS sourceTable,
            'DIRECT' AS amountCalcMode,
            NULL AS displayOrder,
            'CMS_EFFECTIVE' AS source
          FROM cms_cost_source_effective e
          WHERE e.cost_year = #{costYear}
            AND e.source_type = 'AUX_SUBJECT'
            AND e.period &lt;= #{pricingMonth}
            AND e.business_unit_type = #{businessUnitType}
            AND (e.subject_name IS NULL OR TRIM(e.subject_name) &lt;&gt; '包装辅料')
            AND e.parent_code IN
              <foreach collection="materialCodes" item="code" open="(" separator="," close=")">
                #{code}
              </foreach>
          ORDER BY e.subject_code ASC
          </script>
          """)
  List<AuxCostItemDto> selectEffectiveAuxCostItems(
      @Param("costYear") int costYear,
      @Param("materialCodes") Collection<String> materialCodes,
      @Param("businessUnitType") String businessUnitType,
      @Param("pricingMonth") String pricingMonth);

  record BomMaterial(String code, String name) {}

  /** 调价使用本次价格准备批次对应的树，报价使用该产品当月的生效树。 */
  @Select("""
      <script>
      SELECT DISTINCT n.material_code, n.material_name
      FROM lp_quote_effective_bom_node n
      <choose>
        <when test="repricePrepareNo != null">
          JOIN (
            SELECT DISTINCT CONVERT(b.build_batch_id USING utf8mb4) COLLATE utf8mb4_unicode_ci AS build_batch_id
            FROM lp_price_prepare_item p JOIN lp_bom_costing_row b ON b.id=p.bom_row_id
            WHERE p.prepare_no=#{repricePrepareNo} AND p.oa_form_item_id=#{itemId}
              AND p.period_month=#{month} AND p.business_unit_type=#{unit}
          ) prepared ON prepared.build_batch_id=n.build_batch_id
        </when>
        <otherwise>
          JOIN lp_quote_costing_workspace w ON w.current_bom_build_batch_id=n.build_batch_id
          WHERE w.oa_form_item_id=#{itemId} AND w.period_month=#{month} AND w.business_unit_type=#{unit}
        </otherwise>
      </choose>
      </script>
      """)
  List<BomMaterial> surfaceBom(@Param("unit") String unit, @Param("itemId") Long itemId,
      @Param("month") String month, @Param("repricePrepareNo") String repricePrepareNo);

  @Select("""
      <script>SELECT DISTINCT material_code FROM lp_material_master_raw
      WHERE organization_code=#{unit} AND active_flag=1 AND material_name LIKE '%烧结基座%'
      AND material_name NOT LIKE '%毛坯%' AND material_code IN
      <foreach collection="codes" item="code" open="(" separator="," close=")">#{code}</foreach></script>
      """)
  List<String> sinteredBaseCodes(@Param("unit") String unit,@Param("codes") Collection<String> codes);
}
