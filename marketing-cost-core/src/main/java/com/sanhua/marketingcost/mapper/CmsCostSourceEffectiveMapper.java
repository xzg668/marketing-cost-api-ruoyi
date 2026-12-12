package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.CmsCostSourceEffective;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface CmsCostSourceEffectiveMapper extends BaseMapper<CmsCostSourceEffective> {
  record CorrectedPeriod(long correctionId, String productCode, String originalPeriod,
      BigDecimal originalAmount, String adoptedPeriod) {}

  @Select("""
      SELECT w.id AS correction_id, w.product_code, COALESCE(w.cms_period,e.period,
        (SELECT l.old_period FROM cms_cost_source_effective_log l WHERE l.parent_code=w.product_code
         AND l.cost_year=w.cost_year AND l.business_unit_type=w.business_unit_type
         AND l.source_type='SALARY_DIRECT' AND l.action_type='CANCEL' AND l.old_amount_yuan=w.cms_amount
         ORDER BY l.id DESC LIMIT 1)) AS original_period, w.cms_amount AS original_amount, w.adopted_period
      FROM lp_finance_direct_wage_override w
      LEFT JOIN cms_cost_source_effective e ON e.parent_code=w.product_code AND e.cost_year=w.cost_year
        AND e.business_unit_type=w.business_unit_type AND e.source_type='SALARY_DIRECT'
      WHERE w.cost_year=#{year} AND w.business_unit_type=#{unit}
        AND NOT EXISTS (SELECT 1 FROM lp_finance_direct_wage_override newer
          WHERE newer.product_code=w.product_code AND newer.cost_year=w.cost_year
            AND newer.business_unit_type=w.business_unit_type AND newer.revision>w.revision)
        AND (w.adopted_period IS NOT NULL OR (""" + FinanceDirectWageMapper.ACTIVE + "))")
  List<CorrectedPeriod> correctedPeriods(int year, String unit);

  @Select("""
      SELECT id FROM lp_finance_direct_wage_override WHERE cost_year=#{year}
        AND business_unit_type=#{unit} AND product_code=#{code} ORDER BY revision DESC LIMIT 1 FOR UPDATE
      """)
  Long lockCurrentCorrection(int year, String unit, String code);

  @Update("""
      UPDATE lp_finance_direct_wage_override SET cms_period=COALESCE(cms_period,#{originalPeriod}),
        adopted_period=#{adoptedPeriod} WHERE id=#{correctionId}
      """)
  int adoptCorrectedPeriod(long correctionId, String originalPeriod, String adoptedPeriod);

  /** 工资使用年度已选定的生效来源；两项来源期间可不同，不再按报价月份截断。 */
  default List<CmsCostSourceEffective> selectSalarySources(
      int costYear, String businessUnit, Collection<String> productCodes) {
    if (productCodes == null || productCodes.isEmpty()) return List.of();
    return selectList(Wrappers.<CmsCostSourceEffective>lambdaQuery()
        .eq(CmsCostSourceEffective::getCostYear, costYear)
        .eq(CmsCostSourceEffective::getBusinessUnitType, businessUnit)
        .in(CmsCostSourceEffective::getParentCode, productCodes)
        .in(CmsCostSourceEffective::getSourceType, List.of("SALARY_DIRECT", "SALARY_INDIRECT"))
        .orderByAsc(CmsCostSourceEffective::getParentCode, CmsCostSourceEffective::getSourceType,
            CmsCostSourceEffective::getId));
  }
}
