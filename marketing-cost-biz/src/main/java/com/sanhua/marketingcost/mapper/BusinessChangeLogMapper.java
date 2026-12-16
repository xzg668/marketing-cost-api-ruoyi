package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface BusinessChangeLogMapper extends BaseMapper<BusinessChangeLog> {
  // 补录试算用 ED_PREVIEW 标识当前图库版本。与计价、技术待办共用沿用链，只认同组成的草稿和正式版。
  String DRAWING_REMOVED_PATHS = """
      ), matching_versions AS (
        SELECT id, reused_from_version_id, preparation_id, composition_fingerprint
        FROM lp_quote_bom_supplement_version
        WHERE oa_form_item_id = #{itemId} AND oa_no = #{oaNo}
          AND (CONCAT('SUPPLEMENT_VERSION:', id) = (SELECT batch FROM requested)
            OR (composition_fingerprint <> '' AND CONCAT('ED_PREVIEW:', id) = (SELECT batch FROM requested)))
        UNION ALL
        SELECT p.id, p.reused_from_version_id, p.preparation_id, p.composition_fingerprint
        FROM matching_versions v JOIN lp_quote_bom_supplement_version p
          ON p.id = v.reused_from_version_id AND p.id < v.id AND p.preparation_id = v.preparation_id
          AND p.oa_form_item_id = #{itemId} AND p.oa_no = #{oaNo}
          AND p.composition_fingerprint = v.composition_fingerprint AND v.composition_fingerprint <> ''
      ), scopes AS (
        SELECT batch FROM requested
        UNION
        SELECT CONCAT('SUPPLEMENT_VERSION:', id) FROM matching_versions
        UNION
        SELECT CONCAT('ED_DRAFT:', id, ':', LEFT(composition_fingerprint, 32))
        FROM matching_versions WHERE composition_fingerprint <> ''
      ), removed_paths AS (
        SELECT DISTINCT c.after_value AS path
        FROM scopes s JOIN lp_business_change_log c
          ON c.before_value = CONCAT(#{month}, '|', #{priceOrg}, '|', s.batch)
        WHERE c.biz_domain = 'QUOTE_BOM' AND c.biz_type = 'DRAWING_PURCHASE_REMOVAL'
          AND c.biz_id = #{itemId} AND c.oa_no = #{oaNo}
      )
      """;

  @Select("WITH RECURSIVE requested AS (SELECT #{batch} AS batch " + DRAWING_REMOVED_PATHS
      + "SELECT path FROM removed_paths")
  java.util.Set<String> removedDrawingPurchasePaths(@Param("itemId") Long itemId, @Param("oaNo") String oaNo,
      @Param("month") String month, @Param("priceOrg") String priceOrg, @Param("batch") String batch);

  @org.apache.ibatis.annotations.Select("""
      SELECT l.* FROM lp_business_change_log l
      JOIN (SELECT COALESCE(MAX(CASE WHEN biz_type='DRAWING_SCRAP_NOTICE' THEN id END), MAX(id)) id
            FROM lp_business_change_log
            WHERE biz_domain='TECHNICAL_DATA' AND biz_type IN ('DRAWING_SCRAP_GAP','DRAWING_SCRAP_NOTICE')
              AND biz_id=#{productId} GROUP BY biz_detail_id) current_log ON current_log.id=l.id
      WHERE l.after_value IS NOT NULL ORDER BY l.biz_detail_id
      """)
  java.util.List<BusinessChangeLog> currentDrawingScrapGaps(Long productId);

  @org.apache.ibatis.annotations.Select("""
      SELECT * FROM lp_business_change_log WHERE biz_domain='TECHNICAL_DATA'
         AND biz_type IN ('DRAWING_SCRAP_GAP','DRAWING_SCRAP_NOTICE') AND biz_id=#{productId}
       ORDER BY (biz_type='DRAWING_SCRAP_NOTICE') DESC, id DESC FOR UPDATE
      """)
  java.util.List<BusinessChangeLog> lockDrawingScrapLogs(Long productId);

  @org.apache.ibatis.annotations.Select("""
      SELECT * FROM lp_business_change_log
       WHERE biz_domain='TECHNICAL_DATA' AND biz_type IN ('DRAWING_SCRAP_GAP','DRAWING_SCRAP_NOTICE')
         AND biz_id=#{productId} AND biz_detail_id=#{nodeId}
       ORDER BY (biz_type='DRAWING_SCRAP_NOTICE') DESC, id DESC LIMIT 1 FOR UPDATE
      """)
  BusinessChangeLog lockLatestScrapGap(@org.apache.ibatis.annotations.Param("productId") Long productId,
      @org.apache.ibatis.annotations.Param("nodeId") Long nodeId);
}
