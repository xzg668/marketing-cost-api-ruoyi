package com.sanhua.marketingcost.mapper;

import com.sanhua.marketingcost.dto.CostAmountComposition;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.annotations.*;

@Mapper
public interface FinanceDirectWageMapper {
  String TABLE = "lp_finance_direct_wage";
  String OVERRIDE_TABLE = "lp_finance_direct_wage_override";

  interface ManualWage {
    long id();
    String productCode();
    int costYear();
    BigDecimal amountYuan();
    String note();
    long revision();
    @com.fasterxml.jackson.annotation.JsonProperty("amountText")
    default String amountText() { return amountYuan().toPlainString(); }
    default String sourceTable() { return TABLE; }
    default String label() { return "财务补录"; }
    default String explanation() { return "本次直接人工采用财务按成品料号和年度补录的每件金额。"; }
    default CostAmountComposition evidence() {
      return new CostAmountComposition("SAVED", explanation(), amountYuan().toPlainString(), "0",
          note(), List.of(), List.of(detail()));
    }
    default Map<String,String> detail() {
      return Map.of("sourceTable", sourceTable(), "sourceId", String.valueOf(id()), "priceSource", label(),
          "parentCode", productCode(), "period", String.valueOf(costYear()), "amountYuan", amountYuan().toPlainString(),
          "note", note());
    }
  }

  record Wage(long id, String productCode, int costYear, BigDecimal amountYuan, String note, long revision)
      implements ManualWage {}

  record Correction(long id, String productCode, int costYear, BigDecimal amountYuan, String note,
      long revision, BigDecimal cmsAmount, boolean active, String cmsPeriod) implements ManualWage {
    public String sourceTable() { return OVERRIDE_TABLE; }
    public String label() { return "财务临时修正"; }
    public String explanation() { return "原 CMS 直接人工 " + cmsAmount.toPlainString() + " 元/件，本次采用财务临时修正金额。"; }
  }

  // 仅已生效的不同金额终止本次修正。金额改过又调回时，生效日志仍保留该次变动。
  String ACTIVE = """
      w.adopted_period IS NULL
      AND NOT EXISTS (SELECT 1 FROM cms_cost_source_effective e WHERE e.parent_code=w.product_code
        AND e.cost_year=w.cost_year AND e.business_unit_type=w.business_unit_type AND e.source_type='SALARY_DIRECT'
        AND (e.amount_yuan IS NULL OR e.amount_yuan != w.cms_amount))
      AND NOT EXISTS (SELECT 1 FROM cms_cost_source_effective_log l WHERE l.parent_code=w.product_code
        AND l.cost_year=w.cost_year AND l.business_unit_type=w.business_unit_type AND l.source_type='SALARY_DIRECT'
        AND l.id>w.cms_log_id AND l.action_type IN ('DEFAULT','REFRESH') AND l.new_amount_yuan != w.cms_amount)
      """;

  @Select("""
      SELECT w.id,w.product_code,w.cost_year,w.amount_yuan,w.note,w.revision,w.cms_amount,
      (""" + ACTIVE + ") AS active, w.cms_period " + """
      FROM lp_finance_direct_wage_override w
      WHERE w.product_code=#{code} AND w.cost_year=#{year} AND w.business_unit_type=#{unit}
      ORDER BY w.revision DESC LIMIT 1
      """)
  Correction latestCorrection(@Param("code") String code, @Param("year") int year, @Param("unit") String unit);

  @Select("""
      SELECT COALESCE(MAX(id),0) FROM cms_cost_source_effective_log
      WHERE parent_code=#{code} AND cost_year=#{year} AND business_unit_type=#{unit} AND source_type='SALARY_DIRECT'
        AND action_type IN ('DEFAULT','REFRESH') AND new_amount_yuan IS NOT NULL
        AND (old_amount_yuan IS NULL OR old_amount_yuan != new_amount_yuan OR new_amount_yuan != #{amount})
      """)
  long lastCmsChange(@Param("code") String code, @Param("year") int year, @Param("unit") String unit,
      @Param("amount") BigDecimal currentAmount);

  @Insert("""
      INSERT INTO lp_finance_direct_wage_override
        (product_code,cost_year,business_unit_type,amount_yuan,note,revision,cms_amount,cms_log_id,updated_by,cms_period)
      VALUES(#{code},#{year},#{unit},#{amount},#{note},#{revision},#{cmsAmount},#{cmsLogId},#{operator},#{period})
      """)
  int addCorrection(@Param("code") String code, @Param("year") int year, @Param("unit") String unit,
      @Param("amount") BigDecimal amount, @Param("note") String note, @Param("revision") long revision,
      @Param("cmsAmount") BigDecimal cmsAmount, @Param("cmsLogId") long cmsLogId, @Param("operator") String operator,
      @Param("period") String period);

  @Select("SELECT id,product_code,cost_year,amount_yuan,note,revision FROM lp_finance_direct_wage "
      + "WHERE product_code=#{code} AND cost_year=#{year}")
  Wage find(@Param("code") String code, @Param("year") int year);

  @Insert("INSERT INTO lp_finance_direct_wage(product_code,cost_year,amount_yuan,note,updated_by) "
      + "VALUES(#{code},#{year},#{amount},#{note},#{operator})")
  int create(@Param("code") String code, @Param("year") int year, @Param("amount") BigDecimal amount,
      @Param("note") String note, @Param("operator") String operator);

  @Update("UPDATE lp_finance_direct_wage SET amount_yuan=#{amount},note=#{note},updated_by=#{operator},"
      + "revision=revision+1 WHERE product_code=#{code} AND cost_year=#{year} AND revision=#{revision}")
  int change(@Param("code") String code, @Param("year") int year, @Param("amount") BigDecimal amount,
      @Param("note") String note, @Param("operator") String operator, @Param("revision") long revision);
}
