package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.annotation.DataScope;
import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.dto.CostRunFeeQuery;
import org.apache.ibatis.annotations.Select;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

public interface ProductPropertyMapper extends BaseMapper<ProductProperty> {

  /** 型号配置不分年度。年用量及单位只取本次报价行，不能按型号借用其他报价行的用量。 */
  @Select("""
      <script>
        <foreach collection="queries" item="q" index="slot" separator=" UNION ALL ">
          SELECT CAST(#{slot} AS SIGNED) AS slot, s.id AS special_id, s.product_attr AS special_attribute,
                 i.annual_volume, x.field_value AS annual_unit
            FROM (SELECT 1) anchor
            LEFT JOIN lp_special_model_property s
              ON s.business_unit_type=#{q.businessUnitType} AND s.model_key=#{q.model}
            LEFT JOIN oa_form_item i ON i.id=#{q.itemId}
            LEFT JOIN lp_oa_form_item_extra_field x
              ON x.oa_form_item_id=i.id AND x.field_code='ANNUAL_VOLUME_UNIT'
        </foreach>
        ORDER BY slot
      </script>
      """)
  List<CostRunFeeQuery.PropertyFacts> selectPropertyFacts(@Param("queries") List<CostRunFeeQuery.PropertyContext> queries);

  /** V21：selectList 走数据隔离 */
  @DataScope
  @Override
  List<ProductProperty> selectList(@Param("ew") Wrapper<ProductProperty> queryWrapper);

  @Insert({
      "<script>",
      "INSERT INTO lp_product_property",
      "(business_unit_type, property_year, business_division, product_code, product_name,",
      " product_spec, product_model, product_attr, estimated_annual_usage_wan, remark,",
      " source_type, source_batch_no, created_at, updated_at)",
      "VALUES",
      "<foreach collection='rows' item='row' separator=','>",
      "(#{row.businessUnitType}, #{row.propertyYear}, #{row.businessDivision}, #{row.productCode},",
      " #{row.productName}, #{row.productSpec}, #{row.productModel}, #{row.productAttr},",
      " #{row.estimatedAnnualUsageWan,jdbcType=DECIMAL},",
      " #{row.remark}, #{row.sourceType}, #{row.sourceBatchNo}, NOW(), NOW())",
      "</foreach>",
      "ON DUPLICATE KEY UPDATE",
      " business_division=VALUES(business_division), product_name=VALUES(product_name),",
      " product_spec=VALUES(product_spec), product_model=VALUES(product_model),",
      " product_attr=VALUES(product_attr), remark=VALUES(remark),",
      " <if test='updateAnnualUsage'>estimated_annual_usage_wan=VALUES(estimated_annual_usage_wan),</if>",
      " source_type=VALUES(source_type), source_batch_no=VALUES(source_batch_no), updated_at=NOW()",
      "</script>"
  })
  int upsertBatch(@Param("rows") List<ProductProperty> rows,
      @Param("updateAnnualUsage") boolean updateAnnualUsage);
}
