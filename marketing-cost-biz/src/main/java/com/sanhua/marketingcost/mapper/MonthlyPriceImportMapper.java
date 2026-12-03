package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.MonthlyPriceImport;
import org.apache.ibatis.annotations.*;
import java.util.List;

@Mapper
public interface MonthlyPriceImportMapper extends BaseMapper<MonthlyPriceImport> {
  @Select("SELECT * FROM lp_monthly_price_import WHERE id=#{id} FOR UPDATE")
  MonthlyPriceImport lock(@Param("id") long id);

  @Select("SELECT COUNT(*) FROM lp_monthly_price_import WHERE business_unit_type=#{unit}"
      + " AND pricing_month=#{month} AND status<>'COMPLETE'")
  long unfinished(@Param("unit") String unit, @Param("month") String month);

  @Select("""
      SELECT DISTINCT price_org_code FROM lp_factor_upload_batch
      WHERE business_unit_type=#{unit} AND price_month=#{month} AND import_type='FINANCE_BASE'
        AND status='PUBLISHED' AND publication_revision IS NOT NULL AND published_at IS NOT NULL
        AND price_org_code IN ('210','220')
      ORDER BY price_org_code
      """)
  List<String> publishedBaseOrgs(@Param("unit") String unit, @Param("month") String month);

  record FinanceBase(String month, boolean commercialPublished, boolean platePublished) {
    public boolean isReady() { return commercialPublished; }

    public void requireReady() {
      if (!isReady()) throw new IllegalArgumentException("请先维护并发布 " + month + " 商用财务基价，再继续月度调价");
    }
  }

  default FinanceBase financeBase(String unit, String month) {
    var orgs = publishedBaseOrgs(unit, month);
    return new FinanceBase(month, orgs.contains("210"), orgs.contains("220"));
  }
}
