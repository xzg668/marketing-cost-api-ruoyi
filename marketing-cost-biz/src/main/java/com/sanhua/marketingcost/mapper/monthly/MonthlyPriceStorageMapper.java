package com.sanhua.marketingcost.mapper.monthly;

import com.sanhua.marketingcost.entity.monthly.MonthlyMaterialPriceRow;
import java.util.Collection;
import java.util.List;
import org.apache.ibatis.annotations.*;

/** Single-table storage; range locks also serialize first use when no price exists yet. */
@Mapper
public interface MonthlyPriceStorageMapper {
  @Select("""
      <script>SELECT id FROM lp_supplier_supply_ratio
      WHERE business_unit_type=#{unit} AND is_active=1 AND deleted=0 AND material_code IN
      <foreach collection="codes" item="code" open="(" separator="," close=")">#{code}</foreach>
        AND (effective_from IS NULL OR effective_from&lt;=#{date})
        AND (effective_to IS NULL OR effective_to&gt;=#{date})
      ORDER BY material_code,id FOR SHARE</script>
      """)
  List<Long> lockSupplierRatioVersions(@Param("unit") String unit,
      @Param("date") java.time.LocalDate date,@Param("codes") Collection<String> codes);

  // Higher-priority adopted facts remain stable. Invoice imports invalidate only invoice and later fallbacks.
  String CURRENT = "disabled=0 AND superseded_by_finance_batch_id IS NULL AND (source_type NOT IN ('INVOICE','ODS_ORDER','INQUIRY','TECH_FIXED') OR invoice_revision=COALESCE((SELECT MAX(i.batch_id) FROM lp_invoice_price i WHERE i.business_unit_type=lp_material_monthly_price.business_unit_type AND i.material_code=lp_material_monthly_price.material_code AND (lp_material_monthly_price.organization_mask &amp; IF(i.org_code='210',1,2))!=0),0)) " + """
      AND (source_type != 'HOUSEHOLD_INQUIRY' OR (household_revision>0 AND household_source_id=COALESCE(
        (SELECT CASE WHEN b.status='PUBLISHED' AND h.row_voided=0 THEN h.id END
         FROM lp_household_inquiry_price h JOIN lp_household_inquiry_import_batch b ON b.id=h.import_batch_id
         WHERE h.business_unit_type=lp_material_monthly_price.business_unit_type
           AND h.match_key=CONCAT('C:',lp_material_monthly_price.material_code)
           AND b.status IN ('PUBLISHED','VOIDED') AND b.source_month &lt;= lp_material_monthly_price.pricing_month
         ORDER BY b.source_month DESC,h.revision_no DESC LIMIT 1),
        (SELECT CASE WHEN b.status='PUBLISHED' AND h.row_voided=0 THEN h.id END
         FROM lp_household_inquiry_price h JOIN lp_household_inquiry_import_batch b ON b.id=h.import_batch_id
         WHERE h.business_unit_type=lp_material_monthly_price.business_unit_type
           AND h.match_key=(SELECT original.match_key FROM lp_household_inquiry_price original WHERE original.id=lp_material_monthly_price.household_source_id)
           AND b.status IN ('PUBLISHED','VOIDED') AND b.source_month &lt;= lp_material_monthly_price.pricing_month
         ORDER BY b.source_month DESC,h.revision_no DESC LIMIT 1))))
      """;
  @Select("SELECT id FROM lp_household_inquiry_price FORCE INDEX (uk_household_current_match) WHERE business_unit_type=#{unit} AND current_match=#{matchKey} FOR SHARE")
  List<Long> lockHouseholdCurrent(@Param("unit") String unit,@Param("matchKey") String matchKey);

  @Select("""
      SELECT CASE WHEN b.status='PUBLISHED' AND h.row_voided=0 THEN h.id END
      FROM lp_household_inquiry_price h JOIN lp_household_inquiry_import_batch b ON b.id=h.import_batch_id
      WHERE h.business_unit_type=#{unit} AND h.match_key=#{matchKey}
        AND b.status IN ('PUBLISHED','VOIDED') AND b.source_month<=#{month}
      ORDER BY b.source_month DESC,h.revision_no DESC LIMIT 1 FOR SHARE
      """)
  Long currentHouseholdSource(@Param("unit") String unit,@Param("month") String month,@Param("matchKey") String matchKey);

  record HouseholdBareInquiry(String bareCode, String materialCode, long id, String currency, String taxBasis) {}

  @Select("""
      <script>
      SELECT m.bare_code, h.material_code, h.id, b.currency, b.tax_basis
      FROM lp_material_master_raw m
      JOIN lp_household_inquiry_price h ON h.business_unit_type=#{unit}
        AND h.match_key=CONCAT('C:',m.material_code)
      JOIN lp_household_inquiry_import_batch b ON b.id=h.import_batch_id
      WHERE m.organization_code=#{org} AND m.active_flag=1 AND m.material_code&lt;&gt;m.bare_code
        AND m.bare_code IN
        <foreach collection="codes" item="code" open="(" separator="," close=")">#{code}</foreach>
        AND b.status='PUBLISHED' AND h.row_voided=0 AND b.source_month&lt;=#{month}
        AND NOT EXISTS (
          SELECT 1 FROM lp_household_inquiry_price newer
          JOIN lp_household_inquiry_import_batch nb ON nb.id=newer.import_batch_id
          WHERE newer.business_unit_type=h.business_unit_type AND newer.match_key=h.match_key
            AND nb.status IN ('PUBLISHED','VOIDED') AND nb.source_month&lt;=#{month}
            AND (nb.source_month&gt;b.source_month OR (nb.source_month=b.source_month AND newer.revision_no&gt;h.revision_no))
        )
      ORDER BY m.bare_code,h.material_code
      <if test="lock">FOR SHARE</if>
      </script>
      """)
  List<HouseholdBareInquiry> householdBareInquiries(@Param("unit") String unit, @Param("month") String month,
      @Param("org") String org, @Param("codes") Collection<String> codes, @Param("lock") boolean lock);

  @Select("""
      SELECT material_code FROM lp_material_master_raw FORCE INDEX (idx_raw_org_bare_active)
      WHERE organization_code=#{org} AND bare_code=#{bare} AND active_flag=1
      ORDER BY material_code FOR SHARE
      """)
  List<String> lockHouseholdBareComponents(@Param("org") String org, @Param("bare") String bare);

  @Select("""
      SELECT id FROM lp_settlement_price
      WHERE business_unit_type=#{unit} AND id=#{id} AND voided_at IS NULL FOR SHARE
      """)
  Long lockSettlementSource(@Param("unit") String unit,@Param("id") long id);

  @Select("SELECT business_unit_type FROM lp_settlement_generation_scope WHERE business_unit_type=#{unit} FOR SHARE")
  String lockSettlementPublication(@Param("unit") String unit);

  @Select("""
      SELECT voided_at IS NOT NULL FROM lp_settlement_price
      WHERE business_unit_type=#{unit} AND material_code=#{code} AND price_type=#{type}
        AND price_month<=#{month} AND active=1
      ORDER BY price_month DESC,revision_no DESC LIMIT 1 FOR SHARE
      """)
  Boolean latestSettlementVoided(@Param("unit") String unit,@Param("code") String code,
      @Param("type") String type,@Param("month") String month);

  @Select("SELECT id FROM lp_factor_identity WHERE business_unit_type=#{unit} ORDER BY id FOR SHARE")
  List<Long> lockFinancePublication(String unit);

  @Select("""
      SELECT id FROM lp_factor_upload_batch WHERE business_unit_type=#{unit} AND price_org_code=#{org}
        AND price_month<=#{month} AND import_type='FINANCE_BASE' AND status='PUBLISHED'
        AND published_at IS NOT NULL ORDER BY price_month DESC,publication_revision DESC LIMIT 1
      """)
  Long currentFinanceBatch(@Param("unit") String unit,@Param("org") String org,@Param("month") String month);

  @Select("SELECT id FROM lp_invoice_import_batch WHERE business_unit_type=#{unit} AND id=#{id} AND voided_at IS NULL FOR SHARE")
  Long lockInvoiceImport(@Param("unit") String unit,@Param("id") long id);

  @Select("SELECT id FROM lp_factor_upload_batch WHERE business_unit_type=#{unit} AND id=#{id} AND status='PUBLISHED' FOR SHARE")
  Long lockRangeImport(@Param("unit") String unit,@Param("id") long id);

  @Select("SELECT id FROM lp_factor_upload_batch WHERE business_unit_type=#{unit} AND batch_no=#{batch} AND status='SUCCESS' FOR SHARE")
  Long lockScrapImport(@Param("unit") String unit,@Param("batch") String batch);

  @Select("""
      SELECT r.id FROM lp_inquiry_rule r JOIN lp_inquiry_import_batch b ON b.id=r.batch_id
        WHERE r.business_unit_type=#{unit} AND r.id=#{id} AND r.row_voided=0 AND b.status='PUBLISHED'
          AND NOT EXISTS (
            SELECT 1 FROM lp_inquiry_rule newer
            WHERE newer.business_unit_type=r.business_unit_type AND newer.identity_key=r.identity_key
              AND newer.price_month<=#{month} AND (newer.price_month>r.price_month
                OR (newer.price_month=r.price_month AND newer.batch_id>r.batch_id)) FOR SHARE)
        FOR SHARE
      """)
  Long lockInquiryRow(@Param("unit") String unit, @Param("month") String month, @Param("id") long id);

  @Select("SELECT id FROM lp_invoice_price WHERE business_unit_type=#{unit} AND id=#{id} AND batch_id=#{batch} AND row_voided=0 FOR SHARE")
  Long lockInvoiceRow(@Param("unit") String unit,@Param("id") long id,@Param("batch") long batch);

  @Select("SELECT id FROM lp_scrap_price WHERE business_unit_type=#{unit} AND id=#{id} AND rule_revision=#{revision} AND voided=0 FOR SHARE")
  Long lockScrapRow(@Param("unit") String unit,@Param("id") long id,@Param("revision") int revision);

  @Select("SELECT id FROM lp_price_range_item WHERE business_unit_type=#{unit} AND id=#{id} AND row_voided=0 FOR SHARE")
  Long lockRangeRow(@Param("unit") String unit,@Param("id") long id);

  @Select("SELECT id FROM lp_price_linked_item WHERE business_unit_type=#{unit} AND id=#{id} AND deleted=0 AND rule_status IN ('PUBLISHED','LEGACY') FOR SHARE")
  Long lockLinkedRow(@Param("unit") String unit,@Param("id") long id);

  @Select("SELECT COALESCE(MAX(superseded_by_finance_batch_id),0) FROM lp_material_monthly_price WHERE family_hash=#{hash}")
  long financeRevision(String hash);
  record InvoiceRevision(String materialCode,String orgCode,long revision) {}
  @Select("<script>SELECT material_code,org_code,MAX(batch_id) revision FROM lp_invoice_price WHERE business_unit_type=#{unit} AND material_code IN <foreach collection='codes' item='code' open='(' separator=',' close=')'>#{code}</foreach> GROUP BY material_code,org_code</script>")
  List<InvoiceRevision> invoiceRevisions(@Param("unit") String unit,@Param("codes") Collection<String> codes);

  @Select("<script>SELECT * FROM lp_material_monthly_price FORCE INDEX (uk_monthly_price_identity) WHERE family_hash=#{hash} AND " + CURRENT + " ORDER BY applicability_hash FOR UPDATE</script>")
  List<MonthlyMaterialPriceRow> lockFamily(String hash);

  /** The same indexed next-key locks, acquired in deterministic hash order for a bounded group. */
  @Select("""
      <script>SELECT * FROM lp_material_monthly_price FORCE INDEX (uk_monthly_price_identity)
      WHERE family_hash IN
      <foreach collection="hashes" item="hash" open="(" separator="," close=")">#{hash}</foreach>
      AND
      """ + CURRENT + " ORDER BY family_hash,applicability_hash FOR <choose><when test='reuseOnly'>SHARE</when><otherwise>UPDATE</otherwise></choose></script>")
  List<MonthlyMaterialPriceRow> lockFamilies(@Param("hashes") List<String> hashes, @Param("reuseOnly") boolean reuseOnly);

  @Insert("""
      INSERT INTO lp_material_monthly_price(family_hash,pricing_month,business_unit_type,material_code,
        specification,pricing_unit,currency,tax_basis,requested_supplier_code,
        applicability_hash,applicability_json,organization_mask,pricing_type,unit_price,household_rate,
        source_type,source_record_id,supplier_code,supplier_name,source_evidence_hash,source_evidence_json,
        household_source_id,first_use_json,created_by,invoice_revision,finance_revision,household_revision)
      VALUES(#{familyHash},#{pricingMonth},#{businessUnitType},#{materialCode},#{specification},#{pricingUnit},
        #{currency},#{taxBasis},#{requestedSupplierCode},#{applicabilityHash},#{applicabilityJson},
        #{organizationMask},#{pricingType},#{unitPrice},#{householdRate},#{sourceType},#{sourceRecordId},
        #{supplierCode},#{supplierName},#{sourceEvidenceHash},#{sourceEvidenceJson},#{householdSourceId},
        #{firstUseJson},#{createdBy},#{invoiceRevision},#{financeRevision},#{householdRevision})
      """)
  @Options(useGeneratedKeys=true,keyProperty="id")
  int insertPrice(MonthlyMaterialPriceRow row);

  @Select("""
      <script>SELECT * FROM lp_material_monthly_price WHERE business_unit_type=#{businessUnit} AND id IN
      <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach> ORDER BY id</script>
      """)
  List<MonthlyMaterialPriceRow> pricesByIds(@Param("businessUnit") String businessUnit,@Param("ids") Collection<Long> ids);

  @Select("""
      <script>SELECT * FROM lp_material_monthly_price WHERE business_unit_type=#{unit} AND family_hash IN
      <foreach collection="hashes" item="hash" open="(" separator="," close=")">#{hash}</foreach> AND
      """ + CURRENT + " ORDER BY id</script>")
  List<MonthlyMaterialPriceRow> pricesByFamilies(@Param("unit") String unit,@Param("hashes") Collection<String> hashes);
  /** Only immutable supplemental prices actually consumed by a complete successful historical cost. */
  @Select("""
      <script>SELECT m.* FROM lp_material_monthly_price m
      WHERE m.business_unit_type=#{unit} AND m.pricing_month &lt; #{month}
        AND m.disabled=0 AND m.source_type='TECH_FIXED' AND m.pricing_type='NORMAL'
        AND m.material_code IN
        <foreach collection="codes" item="code" open="(" separator="," close=")">#{code}</foreach>
        AND EXISTS (
          SELECT 1 FROM lp_cost_run_part_item p JOIN lp_quote_cost_run_version v ON v.id=p.cost_run_version_id
          WHERE p.monthly_price_id=m.id AND BINARY p.part_code=BINARY m.material_code
            AND BINARY p.business_unit_type=BINARY m.business_unit_type
            AND BINARY v.business_unit_type=BINARY m.business_unit_type
            AND BINARY p.cost_run_no=BINARY v.cost_run_no
            AND BINARY p.oa_no=BINARY v.oa_no AND p.oa_form_item_id=v.oa_form_item_id
            AND BINARY p.product_code=BINARY v.product_code AND v.pricing_month=m.pricing_month
            AND p.monthly_pricing_type='NORMAL' AND v.status IN ('SUCCESS','CONFIRMED','HISTORY')
            AND v.trial_finished_at IS NOT NULL AND v.total_cost IS NOT NULL
            AND v.part_item_count&gt;0 AND v.cost_item_count&gt;0
            AND v.part_item_count=(SELECT COUNT(*) FROM lp_cost_run_part_item complete_parts WHERE complete_parts.cost_run_version_id=v.id)
            AND v.cost_item_count=(SELECT COUNT(*) FROM lp_cost_run_cost_item complete_costs WHERE complete_costs.cost_run_version_id=v.id))
      ORDER BY m.pricing_month DESC,m.id DESC</script>
      """)
  List<MonthlyMaterialPriceRow> previousSupplemental(@Param("unit") String unit,
      @Param("month") String month,@Param("codes") Collection<String> codes);

}
