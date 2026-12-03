package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface BusinessChangeLogMapper extends BaseMapper<BusinessChangeLog> {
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
