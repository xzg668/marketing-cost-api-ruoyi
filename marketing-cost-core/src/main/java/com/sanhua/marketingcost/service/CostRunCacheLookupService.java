package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.entity.DepartmentFundRate;
import com.sanhua.marketingcost.entity.ManufactureRate;
import com.sanhua.marketingcost.entity.OtherExpenseRate;
import com.sanhua.marketingcost.entity.ProductProperty;
import com.sanhua.marketingcost.dto.CostRunFeeQuery;
import com.sanhua.marketingcost.entity.ThreeExpenseDimensionMapping;
import com.sanhua.marketingcost.entity.ThreeExpenseRate;
import java.math.BigDecimal;
import java.util.List;

/**
 * T19：试算路径专用缓存查询。
 *
 * <p>原 trial 直接 mapper.selectOne 查 5 张 rate 表 + ProductProperty，每次试算都打 SQL。
 * 把这些"按 (businessUnit) / (productCode) 取最新一条"的精确查询抽到这里，加 @Cacheable
 * 让重复试算（5 分钟 TTL 内）命中缓存，第二次 SQL 数显著下降。
 *
 * <p>语义跟 admin service 的 list 方法（LIKE 模糊 + 列表）不同，所以单独成 service。
 * admin 改这些表会触发 @CacheEvict 清除（业务保证）。
 */
public interface CostRunCacheLookupService {

  /** 按 businessUnit 精确取最新 1 条 manufacture_rate；无返 null */
  ManufactureRate findManufactureRate(String businessUnit);

  /** 按 businessUnit 精确取最新 1 条 three_expense_rate；无返 null */
  ThreeExpenseRate findThreeExpenseRate(String businessUnit);

  /** 按报价单标准化后的核算维度精确取三项费用率；无返 null */
  ThreeExpenseRate findThreeExpenseRate(
      String businessUnitType,
      String periodMonth,
      String standardCompany,
      String productionDivision,
      String applicantDepartment,
      String applicantOffice,
      String productCategory,
      String productLine);

  /** 查询 OA 原始维度到三项费用标准维度的映射；无返 null */
  ThreeExpenseDimensionMapping findThreeExpenseDimensionMapping(
      String businessUnitType, String dimensionType, String sourceSystem, String sourceValue);

  /** 按 businessUnit 精确取最新 1 条 department_fund_rate；无返 null */
  DepartmentFundRate findDepartmentFundRate(String businessUnit);

  /** 按 productCode 取该料号所有 other_expense_rate（id ASC）；无返空 list */
  List<OtherExpenseRate> findOtherExpenseRates(String productCode);

  /** 按年度 + 业务单元 + 产品料号取产品属性，并按年度规则计算系数；无返 null。 */
  ProductProperty findProductProperty(String productCode, Integer propertyYear, String businessUnitType);

  /** 查询同一年度、业务单元内该型号的全部属性记录。 */
  List<ProductProperty> findProductPropertiesByModel(String productModel, int propertyYear, String businessUnitType);

  List<CostRunFeeQuery.PropertyFacts> readPropertyFacts(List<CostRunFeeQuery.PropertyContext> queries);

  /** 已批准属性也使用同年度公共属性规则，不在补录中另定系数。 */
  BigDecimal findProductPropertyCoefficient(String productAttr, Integer propertyYear, String businessUnitType);
}
