package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.FactorUploadBatch;
import com.sanhua.marketingcost.service.pricing.FactorPriceScope.Condition;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface FactorUploadBatchMapper extends BaseMapper<FactorUploadBatch> {
  @Select(
      "SELECT id,file_sha256,parser_version,file_name,source_workbook FROM lp_factor_upload_batch"
          + " WHERE id=#{id}")
  FactorUploadBatch findSourceWorkbook(@Param("id") Long id);

  record BoardFactor(String canonicalKey, BigDecimal price, String unit) {}

  /** 同一份归档的含税行情。无联动公式的成本可能没有批次引用，只允许按原核算时点定位当月修订。 */
  @Select("""
      <script>
      SELECT i.canonical_factor_key AS canonicalKey, r.price, r.unit
      FROM lp_factor_row_ref r
      JOIN lp_factor_identity i ON i.id=r.factor_identity_id AND i.business_unit_type='COMMERCIAL'
      WHERE r.factor_upload_batch_id=(
        SELECT b.id FROM lp_factor_upload_batch b
        WHERE b.import_type='FINANCE_BASE' AND b.business_unit_type='COMMERCIAL'
          AND b.price_org_code='220' AND b.price_month=#{month}
          AND b.published_at IS NOT NULL AND b.publication_revision IS NOT NULL
        <choose>
          <when test="batchId != null">AND b.id=#{batchId}</when>
          <otherwise>
            AND b.published_at &lt;= #{costedAt} AND (b.voided_at IS NULL OR b.voided_at &gt; #{costedAt})
            ORDER BY b.published_at DESC, b.id DESC LIMIT 1
          </otherwise>
        </choose>
      )
        AND r.scheme_code='BOARD' AND r.condition_code=#{condition} AND r.price IS NOT NULL
      </script>
      """)
  List<BoardFactor> archivedBoardFactors(@Param("month") String month, @Param("condition") Condition condition,
      @Param("batchId") Long batchId, @Param("costedAt") LocalDateTime costedAt);
}
