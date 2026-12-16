package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.core.toolkit.Constants;
import com.sanhua.marketingcost.annotation.DataScope;
import com.sanhua.marketingcost.entity.PriceLinkedItem;
import com.sanhua.marketingcost.service.pricing.MaterialPriceRuleKey;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface PriceLinkedItemMapper extends BaseMapper<PriceLinkedItem> {

  /** 批量取价按事业部和料号查规则，避免导入后统计信息滞后时扫描全部原稿底稿。 */
  @DataScope
  @Select(
      """
      <script>
      SELECT * FROM lp_price_linked_item FORCE INDEX (idx_linked_import_version_lookup)
      ${ew.customSqlSegment}
      </script>
      """)
  List<PriceLinkedItem> selectPricingCandidates(@Param("ew") Wrapper<PriceLinkedItem> query);

  @Select(
      """
      SELECT * FROM lp_price_linked_item
      WHERE business_unit_type=#{key.businessUnitType} AND rule_identity_key=#{key.identityKey}
        AND pricing_month=#{pricingMonth} AND rule_status='PUBLISHED' AND deleted=0
        AND source_kind='PUBLIC'
      ORDER BY rule_revision DESC LIMIT 1
      """)
  PriceLinkedItem findPublishedVersion(
      @Param("key") MaterialPriceRuleKey key, @Param("pricingMonth") String pricingMonth);

  /** 与列表一致，同一原稿组可以有并行行，只允许更正仍在使用的这一行。 */
  @Select("""
      SELECT p.id,p.net_weight,p.source_upload_batch_id,p.pricing_month,p.org_code,p.material_code,p.supplier_code
      FROM lp_price_linked_item p
      WHERE p.id=#{id} AND p.business_unit_type=#{unit} AND p.source_kind='PUBLIC'
        AND p.expression_version='ORIGINAL_V1' AND p.rule_status='PUBLISHED'
        AND p.deleted=0 AND p.effective_to IS NULL
        AND NOT EXISTS (SELECT 1 FROM lp_price_linked_item n
          WHERE n.business_unit_type=p.business_unit_type AND n.org_code=p.org_code
            AND n.source_kind='PUBLIC' AND n.pricing_month=p.pricing_month
            AND n.rule_identity_key=p.rule_identity_key AND n.rule_revision>p.rule_revision
            AND (n.rule_status='VOIDED' OR (n.deleted=0 AND n.rule_status='PUBLISHED'
              AND COALESCE(n.source_input_snapshot_json->>'$.ruleSetRevision',n.rule_revision)+0
                > COALESCE(p.source_input_snapshot_json->>'$.ruleSetRevision',p.rule_revision)+0)))
      FOR UPDATE
      """)
  PriceLinkedItem lockCurrentOriginal(@Param("unit") String unit, @Param("id") long id);

  @Update("""
      UPDATE lp_price_linked_item SET net_weight=#{grams},updated_at=NOW()
      WHERE id=#{id} AND business_unit_type=#{unit} AND source_kind='PUBLIC'
        AND expression_version='ORIGINAL_V1' AND rule_status='PUBLISHED' AND deleted=0
      """)
  int correctNetWeight(@Param("unit") String unit, @Param("id") long id, @Param("grams") BigDecimal grams);

  /** 只投影确实办理过更正的行，不重新选价或跨供应商、月份找重量。 */
  @Select("""
      <script>
      SELECT p.id,p.net_weight,p.material_code,p.supplier_code,p.org_code,p.pricing_month
      FROM lp_price_linked_item p
      WHERE p.business_unit_type=#{unit} AND p.source_kind='PUBLIC' AND p.expression_version='ORIGINAL_V1'
        AND p.net_weight IS NOT NULL AND p.deleted=0 AND p.rule_status='PUBLISHED'
        AND p.id IN <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
        AND EXISTS (SELECT 1 FROM lp_business_change_log l
          WHERE l.biz_domain='PRICE_LINKED' AND l.biz_type='NET_WEIGHT' AND l.biz_id=p.id)
      </script>
      """)
  List<PriceLinkedItem> correctedWeights(@Param("unit") String unit, @Param("ids") Set<Long> ids);

  /** V21：selectList 走数据隔离 */
  @DataScope
  @Override
  List<PriceLinkedItem> selectList(@Param("ew") Wrapper<PriceLinkedItem> queryWrapper);

  /** V21：分页查询最终走 BaseMapper.selectPage -> selectList(page, wrapper)，这里加数据隔离。 */
  @DataScope
  @Override
  List<PriceLinkedItem> selectList(
      IPage<PriceLinkedItem> page, @Param(Constants.WRAPPER) Wrapper<PriceLinkedItem> queryWrapper);
}
