package com.sanhua.marketingcost.mapper.monthly;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceCandidateResolver.FormulaSource;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.*;

@Mapper
public interface FormulaPriceSourceMapper {
  // Existence only. The source adapters decide month, specification, supplier, approval and bands.
  String MATERIALS = " AND material_code IN <foreach collection='codes' item='code' open='(' separator=',' close=')'>#{code}</foreach>";
  String FORMULA_KEYS = "SELECT DISTINCT CONVERT(material_code USING utf8mb4) COLLATE utf8mb4_bin AS material_code,"
      + "CONVERT(org_code USING utf8mb4) COLLATE utf8mb4_bin AS org_code,";
  @Select("<script>" + FORMULA_KEYS + "'LINKED' price_type FROM lp_price_linked_item"
      + " WHERE business_unit_type=#{unit} AND deleted=0 AND rule_status IN ('LEGACY','PUBLISHED')" + MATERIALS
      + " UNION ALL " + FORMULA_KEYS + "'RANGE' FROM lp_price_range_factor_rule"
      + " WHERE business_unit_type=#{unit} AND rule_status IN ('LEGACY','PUBLISHED')" + MATERIALS
      + " UNION ALL " + FORMULA_KEYS + "'RANGE' FROM lp_price_range_item"
      + " WHERE business_unit_type=#{unit} AND row_voided=0 AND (range_basis='QTY' OR range_basis IS NULL)"
      + MATERIALS + "</script>")
  List<FormulaSource> formulaSources(@Param("unit") String unit, @Param("codes") Collection<String> codes);
}
