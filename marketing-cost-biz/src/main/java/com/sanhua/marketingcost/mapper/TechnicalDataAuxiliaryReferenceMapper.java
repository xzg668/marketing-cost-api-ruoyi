package com.sanhua.marketingcost.mapper;

import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface TechnicalDataAuxiliaryReferenceMapper {

  String SCOPE = """
       WHERE e.source_type='AUX_SUBJECT' AND e.cost_year=#{costYear}
         AND e.business_unit_type=#{businessUnit} AND e.period<=#{month}
         AND (e.subject_name IS NULL OR TRIM(e.subject_name)<>'包装辅料')
      """;

  @Select(TechnicalReferenceProductSql.EXACT + SCOPE + TechnicalReferenceProductSql.LIMIT)
  List<String> exactProducts(@Param("keyword") String keyword, @Param("materialOrg") String materialOrg,
      @Param("businessUnit") String businessUnit, @Param("costYear") int costYear, @Param("month") String month);

  @Select(TechnicalReferenceProductSql.TEXT + SCOPE + TechnicalReferenceProductSql.MATCH)
  List<String> searchProducts(@Param("keyword") String keyword, @Param("materialOrg") String materialOrg,
      @Param("businessUnit") String businessUnit, @Param("costYear") int costYear, @Param("month") String month);
}
