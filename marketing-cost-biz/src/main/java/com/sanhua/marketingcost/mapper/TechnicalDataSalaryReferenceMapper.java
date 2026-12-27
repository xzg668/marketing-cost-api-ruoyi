package com.sanhua.marketingcost.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TechnicalDataSalaryReferenceMapper {
  String SCOPE = """
       WHERE e.source_type IN ('SALARY_DIRECT','SALARY_INDIRECT') AND e.cost_year=#{costYear}
         AND e.business_unit_type=#{businessUnit}
      """;

  @Select(TechnicalReferenceProductSql.EXACT + SCOPE + TechnicalReferenceProductSql.LIMIT)
  List<String> exactProducts(@Param("keyword") String keyword, @Param("materialOrg") String materialOrg,
      @Param("businessUnit") String businessUnit, @Param("costYear") int costYear);

  @Select(TechnicalReferenceProductSql.TEXT + " USE INDEX (uk_cms_effective_source) " + SCOPE + TechnicalReferenceProductSql.MATCH)
  List<String> searchProducts(@Param("keyword") String keyword, @Param("materialOrg") String materialOrg,
      @Param("businessUnit") String businessUnit, @Param("costYear") int costYear);
}
