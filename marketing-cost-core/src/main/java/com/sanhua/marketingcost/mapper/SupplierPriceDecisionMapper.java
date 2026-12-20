package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.SupplierPriceDecision;
import java.util.List;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

public interface SupplierPriceDecisionMapper extends BaseMapper<SupplierPriceDecision> {
  /** 仅恢复待重取的旧确认。后续改选、导入、编辑或失效的关系都不能被旧确认恢复。 */
  @Select("""
      <script>
      SELECT d.id FROM lp_supplier_price_decision d
      WHERE d.oa_no=#{oaNo} AND d.oa_form_item_id=#{itemId}
        AND d.id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        AND d.decision='FALLBACK_HIGH' AND d.retry_status='REPRICE_PENDING'
        AND NOT EXISTS (SELECT 1 FROM lp_supplier_price_decision n
             WHERE n.oa_form_item_id=d.oa_form_item_id AND n.material_code=d.material_code AND n.id&gt;d.id)
        AND NOT EXISTS (SELECT 1 FROM lp_supplier_supply_ratio r
             WHERE r.business_unit_type=CONVERT(d.business_unit_type USING utf8mb4) COLLATE utf8mb4_unicode_ci
               AND r.material_code=CONVERT(d.material_code USING utf8mb4) COLLATE utf8mb4_unicode_ci
               AND r.updated_at&gt;=d.confirmed_at)
      </script>
      """)
  List<Long> unassignedHighest(@Param("oaNo") String oaNo, @Param("itemId") Long itemId,
      @Param("ids") List<Long> ids);

  @Select("SELECT * FROM lp_supplier_price_decision WHERE scope_key=#{scopeKey} ORDER BY id DESC LIMIT 1")
  SupplierPriceDecision latest(@Param("scopeKey") String scopeKey);

  @Select("""
      SELECT d.* FROM lp_supplier_price_decision d
      WHERE d.oa_no=#{oaNo} AND d.oa_form_item_id=#{itemId} AND d.period_month=#{month}
        AND d.retry_status='REPRICE_PENDING'
        AND NOT EXISTS (SELECT 1 FROM lp_supplier_price_decision n
                        WHERE n.scope_key=d.scope_key AND n.id>d.id)
      ORDER BY d.id DESC
      """)
  List<SupplierPriceDecision> pendingReprice(@Param("oaNo") String oaNo,
      @Param("itemId") Long itemId, @Param("month") String month);

  @Select("""
      SELECT d.* FROM lp_supplier_price_decision d
      WHERE d.business_unit_type=#{businessUnit} AND d.decision='WAIT_IMPORT'
        AND d.period_month=#{month} AND d.retry_status IN ('WAITING','FAILED')
        AND NOT EXISTS (SELECT 1 FROM lp_supplier_price_decision n
                        WHERE n.scope_key=d.scope_key AND n.id>d.id)
      ORDER BY d.id
      """)
  List<SupplierPriceDecision> waiting(@Param("businessUnit") String businessUnit,
      @Param("month") String month);

  @Select("""
      SELECT d.* FROM lp_supplier_price_decision d
      WHERE d.business_unit_type=#{businessUnit} AND d.period_month=#{month}
        AND (d.decision='FALLBACK_HIGH'
          OR (d.decision='WAIT_IMPORT' AND d.retry_status IN ('WAITING','FAILED','REPRICE_PENDING')))
        AND NOT EXISTS (SELECT 1 FROM lp_supplier_price_decision n
                        WHERE n.scope_key=d.scope_key AND n.id>d.id)
      ORDER BY d.id
      """)
  List<SupplierPriceDecision> afterRatioImport(@Param("businessUnit") String businessUnit,
      @Param("month") String month);
}
