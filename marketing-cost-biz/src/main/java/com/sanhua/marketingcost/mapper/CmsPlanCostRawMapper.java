package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.CmsPlanCostRaw;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

@Mapper
public interface CmsPlanCostRawMapper extends BaseMapper<CmsPlanCostRaw> {
  /** 先选首个审批通过的计划月，再检查工资；后续零值不能代替较早已审批的非零或空值。 */
  @Select("""
      <script>
      WITH approved AS (
        SELECT parent_code, period, MIN(id) AS id,
               MIN(CASE WHEN salary_cost = 0 THEN 1 ELSE 0 END) AS all_zero
        FROM cms_plan_cost_raw
        WHERE business_unit_type = #{unit}
          AND period IN <foreach collection="months" item="m" open="(" separator="," close=")">#{m}</foreach>
          <if test="code != null">AND parent_code = #{code}</if>
        GROUP BY parent_code, period
        HAVING MIN(CASE WHEN business_status = 'finishStatus'
                     AND COALESCE(unapproved_items, '') NOT LIKE '%工时%'
                     AND COALESCE(unapproved_items, '') NOT LIKE '%辅料%' THEN 1 ELSE 0 END) = 1
      ), ranked AS (
        SELECT approved.*, ROW_NUMBER() OVER (PARTITION BY parent_code ORDER BY period) AS seq FROM approved
      )
      SELECT id, parent_code, period AS effective_period FROM ranked WHERE seq = 1 AND all_zero = 1
      </script>
      """)
  List<CmsPlanCostRaw> firstApprovedZeroSalaryPlans(@Param("months") Collection<String> months,
      @Param("unit") String businessUnitType, @Param("code") String parentCode);

  @Insert({
    "INSERT INTO cms_plan_cost_raw (",
    "  import_batch_id, row_no, first_unit_code, first_unit_name, parent_code, parent_name,",
    "  parent_spec, parent_type, unit, working_hours, effective_date, effective_period,",
    "  main_material_cost, aux_material_cost, salary_cost, fund_cost, loss_cost, total_plan_cost,",
    "  business_status, unapproved_items, description, oa_no, business_unit_type",
    ") VALUES (",
    "  #{row.importBatchId}, #{row.rowNo}, #{row.firstUnitCode}, #{row.firstUnitName}, #{row.parentCode}, #{row.parentName},",
    "  #{row.parentSpec}, #{row.parentType}, #{row.unit}, #{row.workingHours}, #{row.effectiveDate}, #{row.effectivePeriod},",
    "  #{row.mainMaterialCost}, #{row.auxMaterialCost}, #{row.salaryCost}, #{row.fundCost}, #{row.lossCost}, #{row.totalPlanCost},",
    "  #{row.businessStatus}, #{row.unapprovedItems}, #{row.description}, #{row.oaNo}, #{row.businessUnitType}",
    ") ON DUPLICATE KEY UPDATE",
    "  import_batch_id = VALUES(import_batch_id),",
    "  row_no = VALUES(row_no),",
    "  first_unit_code = VALUES(first_unit_code),",
    "  first_unit_name = VALUES(first_unit_name),",
    "  parent_name = VALUES(parent_name),",
    "  parent_spec = VALUES(parent_spec),",
    "  parent_type = VALUES(parent_type),",
    "  unit = VALUES(unit),",
    "  working_hours = VALUES(working_hours),",
    "  effective_date = VALUES(effective_date),",
    "  main_material_cost = VALUES(main_material_cost),",
    "  aux_material_cost = VALUES(aux_material_cost),",
    "  salary_cost = VALUES(salary_cost),",
    "  fund_cost = VALUES(fund_cost),",
    "  loss_cost = VALUES(loss_cost),",
    "  total_plan_cost = VALUES(total_plan_cost),",
    "  business_status = VALUES(business_status),",
    "  unapproved_items = VALUES(unapproved_items),",
    "  description = VALUES(description),",
    "  oa_no = VALUES(oa_no)"
  })
  int upsert(@Param("row") CmsPlanCostRaw row);
}
