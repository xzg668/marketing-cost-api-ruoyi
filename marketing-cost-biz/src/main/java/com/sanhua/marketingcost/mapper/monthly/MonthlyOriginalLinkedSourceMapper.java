package com.sanhua.marketingcost.mapper.monthly;

import com.sanhua.marketingcost.entity.PriceLinkedItem;
import java.time.LocalDate;
import java.util.*;
import org.apache.ibatis.annotations.*;

/** Existing linked table, including finance-imported technical corrections. */
@Mapper
public interface MonthlyOriginalLinkedSourceMapper {
  String AVAILABLE_RULES = """
    SELECT p.* FROM lp_price_linked_item p
      WHERE p.business_unit_type=#{unit} AND p.org_code=#{org} AND p.deleted=0
      AND p.rule_status IN ('LEGACY','PUBLISHED')
      AND NOT EXISTS (SELECT 1 FROM lp_price_linked_item n WHERE n.business_unit_type=p.business_unit_type
        AND n.org_code=p.org_code AND n.source_kind=p.source_kind AND n.pricing_month=p.pricing_month
        AND n.rule_identity_key=p.rule_identity_key AND n.rule_revision&gt;p.rule_revision AND n.rule_status='VOIDED')
      AND ((p.source_kind='PUBLIC' AND p.pricing_month=#{month})
        OR (p.source_kind='TECH_SUPPLEMENTAL' AND p.technical_publication_status='AVAILABLE'
          AND p.pricing_month &lt;= #{requestedMonth}
          AND (p.effective_from IS NULL OR p.effective_from &lt;= #{date})
          AND (p.effective_to IS NULL OR p.effective_to &gt; #{date})
          AND EXISTS (SELECT 1 FROM lp_factor_upload_batch b WHERE b.id=p.source_upload_batch_id
            AND b.business_unit_type=p.business_unit_type AND b.import_purpose='TECH_PRICE_CORRECTION'
            AND b.status IN ('SUCCESS','PARTIAL'))))
    """;
  @Select("SELECT EXISTS(SELECT 1 FROM lp_price_linked_item WHERE business_unit_type=#{unit} AND org_code=#{org} AND pricing_month=#{month} AND source_kind='TECH_SUPPLEMENTAL' AND technical_publication_status='QUOTE_ONLY' AND deleted=0)")
  boolean hasLocalCorrections(@Param("unit") String unit,@Param("org") String org,@Param("month") String month);
  String OWN_RULES = """
    SELECT p.* FROM lp_price_linked_item p
      JOIN lp_quote_tech_module m ON m.current_version_id=p.technical_version_id AND m.module_type='PRICE'
      JOIN lp_quote_tech_product product ON product.id=m.product_id
      JOIN lp_factor_upload_batch b ON b.id=p.source_upload_batch_id AND b.import_purpose='TECH_PRICE_CORRECTION'
      WHERE product.oa_form_item_id=#{item} AND product.accounting_month=#{month} AND product.active_flag=1
        AND product.effective_version_id IS NOT NULL AND m.module_status IN ('SUBMITTED','APPROVED')
        AND b.status IN ('SUCCESS','PARTIAL') AND p.business_unit_type=#{unit} AND p.org_code=#{org}
        AND p.source_kind='TECH_SUPPLEMENTAL' AND p.deleted=0 AND p.technical_publication_status='QUOTE_ONLY'
        AND p.pricing_month &lt;= #{month} AND (p.effective_from IS NULL OR p.effective_from &lt;= #{date})
        AND (p.effective_to IS NULL OR p.effective_to &gt;= #{date}) AND p.rule_status IN ('LEGACY','PUBLISHED')
        AND NOT EXISTS (SELECT 1 FROM lp_price_fixed_item f WHERE f.technical_publication_status='AVAILABLE'
          AND f.source_kind='TECH_SUPPLEMENTAL' AND f.business_unit_type=p.business_unit_type AND f.org_code=p.org_code
          AND f.unit=p.unit AND f.material_code=p.material_code AND (p.material_code&lt;>'' OR f.spec_model=p.spec_model)
          AND EXISTS(SELECT 1 FROM lp_quote_tech_module fm JOIN lp_quote_tech_product fp ON fp.id=fm.product_id
            WHERE fm.current_version_id=f.technical_version_id AND fp.effective_version_id IS NOT NULL AND fp.active_flag=1))
    """;
  @Select("<script>"+OWN_RULES+" AND p.material_code IN <foreach collection='keys' item='v' open='(' separator=',' close=')'>#{v}</foreach></script>")
  List<PriceLinkedItem> ownRules(@Param("item") long item,@Param("month") String month,@Param("unit") String unit,
      @Param("org") String org,@Param("date") LocalDate date,@Param("keys") Collection<String> keys);
  @Select("<script>"+OWN_RULES+" AND p.material_code='' AND p.spec_model IN <foreach collection='keys' item='v' open='(' separator=',' close=')'>#{v}</foreach></script>")
  List<PriceLinkedItem> ownSpecs(@Param("item") long item,@Param("month") String month,@Param("unit") String unit,
      @Param("org") String org,@Param("date") LocalDate date,@Param("keys") Collection<String> keys);
  String ORDER = " ORDER BY p.rule_revision DESC,p.created_at DESC,p.id DESC</script>";
  @Select("<script>" + AVAILABLE_RULES + """
      AND p.material_code IN <foreach collection="codes" item="code" open="(" separator="," close=")">#{code}</foreach>
    """ + ORDER)
  List<PriceLinkedItem> rules(@Param("unit") String unit,@Param("org") String org,@Param("month") String month,
      @Param("requestedMonth") String requestedMonth,@Param("date") LocalDate date,@Param("codes") Collection<String> codes);
  @Select("<script>" + AVAILABLE_RULES + """
      AND (p.material_code='' OR p.material_code IS NULL)
      AND p.spec_model IN <foreach collection="specifications" item="spec" open="(" separator="," close=")">#{spec}</foreach>
    """ + ORDER)
  List<PriceLinkedItem> specifications(@Param("unit") String unit,@Param("org") String org,@Param("month") String month,
      @Param("requestedMonth") String requestedMonth,@Param("date") LocalDate date,@Param("specifications") Collection<String> specifications);
}
