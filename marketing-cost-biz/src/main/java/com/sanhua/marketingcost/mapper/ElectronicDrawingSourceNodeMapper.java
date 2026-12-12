package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface ElectronicDrawingSourceNodeMapper
    extends BaseMapper<ElectronicDrawingSourceNode> {

  /** 计价路径保留最初的节点编号，使用当前版本明细映射回技术待办的节点。 */
  @Select("WITH RECURSIVE requested AS (SELECT CONCAT('SUPPLEMENT_VERSION:', #{versionId}) AS batch "
      + BusinessChangeLogMapper.DRAWING_REMOVED_PATHS + """
      SELECT DISTINCT d.source_electronic_node_id
      FROM removed_paths r JOIN lp_quote_bom_supplement_detail d ON d.path = r.path
      WHERE d.supplement_version_id = #{versionId} AND d.oa_form_item_id = #{itemId}
        AND d.level = 1 AND d.node_source_type = 'E_DRAWING' AND d.source_electronic_node_id IS NOT NULL
      """)
  java.util.Set<Long> removedPurchaseNodes(@Param("itemId") Long itemId, @Param("oaNo") String oaNo,
      @Param("month") String month, @Param("priceOrg") String priceOrg, @Param("versionId") Long versionId);

  @Insert({
      "<script>",
      "INSERT INTO lp_electronic_drawing_source_node (",
      "supplement_version_id,source_row_no,source_sequence,parent_source_sequence,",
      "drawing_code,source_name,qty,material,importance_class,hsf_risk_class,",
      "reference_weight,reference_weight_unit,source_remark,match_status,technical_item_no,resolved_material_code,resolved_by,resolved_at,quantity_unit,corrected_from_source_node_id",
      ") VALUES",
      "<foreach collection='sourceNodes' item='node' separator=','>",
      "(#{node.supplementVersionId},#{node.sourceRowNo},#{node.sourceSequence},",
      "#{node.parentSourceSequence},#{node.drawingCode},#{node.sourceName},#{node.qty},",
      "#{node.material},#{node.importanceClass},#{node.hsfRiskClass},#{node.referenceWeight},",
      "#{node.referenceWeightUnit},#{node.sourceRemark},#{node.matchStatus},#{node.technicalItemNo},#{node.resolvedMaterialCode},",
      "#{node.resolvedBy},#{node.resolvedAt},#{node.quantityUnit},#{node.correctedFromSourceNodeId})",
      "</foreach>",
      "</script>"
  })
  int insertBatch(@Param("sourceNodes") List<ElectronicDrawingSourceNode> sourceNodes);

  @Update("""
      UPDATE lp_electronic_drawing_source_node n
      JOIN lp_quote_bom_supplement_version v ON v.id=n.supplement_version_id
      SET n.match_status=#{status}, n.technical_item_no=#{itemNo}, n.resolved_material_code=#{code},
          n.resolved_by=IF(#{code} IS NULL,NULL,#{actor}), n.resolved_at=IF(#{code} IS NULL,NULL,#{now}), n.updated_at=#{now}
      WHERE n.id=#{nodeId} AND v.id=#{versionId} AND n.match_status=#{previous} AND v.version_status='DRAFT'
      """)
  int updateSupply(@Param("nodeId") Long nodeId, @Param("versionId") Long versionId, @Param("previous") String previous,
      @Param("status") String status, @Param("itemNo") String itemNo, @Param("code") String code,
      @Param("actor") String actor, @Param("now") LocalDateTime now);

  @Update("""
      UPDATE lp_electronic_drawing_source_node n JOIN lp_quote_bom_supplement_version v ON v.id=n.supplement_version_id
      SET n.source_name=#{name}, n.qty=#{qty}, n.quantity_unit=#{unit}, n.technical_item_no=#{number},
          n.resolved_material_code=#{code}, n.resolved_by=IF(#{code} IS NULL,NULL,#{actor}),
          n.resolved_at=IF(#{code} IS NULL,NULL,#{now}), n.updated_at=#{now}
      WHERE n.id=#{id} AND v.id=#{version} AND v.version_status='DRAFT'
        AND n.match_status='TECH_PURCHASE' AND n.parent_source_sequence=#{parent}
      """)
  int updateRecipeComponent(@Param("id") long id, @Param("version") long version, @Param("parent") String parent,
      @Param("number") String number, @Param("code") String code, @Param("name") String name, @Param("qty") java.math.BigDecimal qty,
      @Param("unit") String unit, @Param("actor") String actor, @Param("now") LocalDateTime now);

  /** 只更新解析字段；来源字段没有出现在 SQL 中，并且仅草稿版本允许更新。 */
  @Update("""
      UPDATE lp_electronic_drawing_source_node source_node
      INNER JOIN lp_quote_bom_supplement_version version
        ON version.id = source_node.supplement_version_id
      SET source_node.match_status = #{targetStatus},
          source_node.technical_item_no = NULL,
          source_node.resolved_material_code = #{resolvedMaterialCode},
          source_node.resolved_by = #{resolvedBy},
          source_node.resolved_at = #{resolvedAt},
          source_node.updated_at = #{updatedAt}
      WHERE source_node.id = #{sourceNodeId}
        AND source_node.match_status = #{expectedStatus}
        AND version.version_status = 'DRAFT'
      """)
  int updateResolutionIfDraft(
      @Param("sourceNodeId") Long sourceNodeId,
      @Param("expectedStatus") String expectedStatus,
      @Param("targetStatus") String targetStatus,
      @Param("resolvedMaterialCode") String resolvedMaterialCode,
      @Param("resolvedBy") String resolvedBy,
      @Param("resolvedAt") LocalDateTime resolvedAt,
      @Param("updatedAt") LocalDateTime updatedAt);
}
