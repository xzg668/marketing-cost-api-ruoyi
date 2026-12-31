package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface QuoteTechModuleMapper extends BaseMapper<QuoteTechModule> {

  /** Explicitly saving a newly confirmed manufacturing gap keeps the current product owner. */
  @Update("""
      UPDATE lp_quote_tech_module SET required_flag=1,module_status='PENDING',
        source_availability='MISSING',requirement_reason_code='MANUFACTURING_RAW_MISSING',
        requirement_reason='当前图库制造件缺原材料关系',source_reference=#{fingerprint},source_checked_at=#{now},
        assignee_user_id=#{userId},assignee_name=#{name},row_version=row_version+1,updated_at=#{now}
      WHERE id=#{id} AND row_version=#{version} AND required_flag=0 AND current_version_id IS NULL
        AND module_type='MANUFACTURING' AND module_status IN ('NOT_REQUIRED','PENDING')
        AND (assignee_user_id IS NULL OR assignee_user_id=#{userId}) AND COALESCE(oa_edit_allowed,1)=1
      """)
  int openDiscoveredManufacturing(@Param("id") Long id, @Param("version") int version,
      @Param("userId") Long userId, @Param("name") String name,
      @Param("fingerprint") String fingerprint, @Param("now") LocalDateTime now);

  @Update("""
      UPDATE lp_quote_tech_module SET entry_mode='REFERENCE',module_status='READY',
        current_version_id=#{module.currentVersionId},reference_source_type=#{module.referenceSourceType},
        reference_source_id=#{module.referenceSourceId},reference_source_version=#{module.referenceSourceVersion},
        reference_fingerprint=#{module.referenceFingerprint},reference_snapshot_json=#{module.referenceSnapshotJson},
        referenced_at=#{now},last_validation_code=#{module.lastValidationCode},
        last_validation_message=#{module.lastValidationMessage},
        requirement_reason_code=#{module.lastValidationCode},requirement_reason=#{module.lastValidationMessage},
        row_version=row_version+1,updated_at=#{now}
      WHERE id=#{module.id} AND row_version=#{module.rowVersion}
      """)
  int coverByMaterialSource(@Param("module") QuoteTechModule module, @Param("now") LocalDateTime now);

  /** BOM 不再提供原材料依据。保留原办理人、草稿和明细，撤销引用与免填原因。 */
  @Update("""
      UPDATE lp_quote_tech_module SET module_status='EDITING',entry_mode='NONE',
        requirement_reason_code=#{requirement.reasonCode},requirement_reason=#{requirement.reason},
        source_availability=#{requirement.availability},source_reference=#{requirement.sourceReference},
        source_checked_at=#{requirement.checkedAt},reference_source_type=NULL,reference_source_id=NULL,
        reference_source_version=NULL,reference_fingerprint=NULL,reference_snapshot_json=NULL,referenced_at=NULL,
        last_validation_code=NULL,last_validation_message=#{requirement.reason},
        row_version=row_version+1,updated_at=#{requirement.checkedAt}
      WHERE id=#{module.id} AND row_version=#{module.rowVersion}
      """)
  int reopenMaterialInput(@Param("module") QuoteTechModule module,
      @Param("requirement") com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleRequirement requirement);

  @Update("""
      UPDATE lp_quote_tech_module SET required_flag=#{required},module_status=#{status},
        requirement_reason_code=#{reasonCode},requirement_reason=#{reason},
        source_availability=CASE WHEN #{required} THEN 'MISSING' ELSE 'AVAILABLE' END,
        source_reference=#{fingerprint},source_checked_at=#{now},
        assignee_user_id=#{userId},assignee_name=#{name},oa_edit_allowed=1,
        last_validation_code='MANUFACTURING_PRICE_CHECKED',last_validation_message=#{reason},
        row_version=row_version+1,updated_at=#{now}
      WHERE id=#{id} AND row_version=#{expectedVersion}
      """)
  int refreshManufacturingPrice(@Param("id") Long id, @Param("expectedVersion") int expectedVersion,
      @Param("required") boolean required, @Param("status") String status,
      @Param("reasonCode") String reasonCode, @Param("reason") String reason,
      @Param("fingerprint") String fingerprint, @Param("now") LocalDateTime now,
      @Param("userId") Long userId, @Param("name") String name);

  @Update("""
      UPDATE lp_quote_tech_module SET required_flag=#{required},module_status=#{status},
        requirement_reason_code=#{reasonCode},requirement_reason=#{reason},
        source_availability=#{availability},
        source_reference=#{fingerprint},source_checked_at=#{now},
        assignee_user_id=#{userId},assignee_name=#{name},oa_edit_allowed=1,
        last_validation_code='TECHNICAL_BOM_PRICE_CHECKED',last_validation_message=#{reason},
        row_version=row_version+1,updated_at=#{now}
      WHERE id=#{id} AND row_version=#{expectedVersion}
      """)
  int refreshBomPrice(@Param("id") Long id, @Param("expectedVersion") int expectedVersion,
      @Param("required") boolean required, @Param("status") String status,
      @Param("reasonCode") String reasonCode, @Param("reason") String reason,
      @Param("availability") String availability, @Param("fingerprint") String fingerprint, @Param("now") LocalDateTime now,
      @Param("userId") Long userId, @Param("name") String name);

  /** 解除旧草稿中过期的图库配方要求或焊料引用，草稿原文和其他模块的版本不变。 */
  @Update("""
      UPDATE lp_quote_tech_module SET required_flag=0,
        module_status=CASE WHEN #{fact.availability}='AVAILABLE' THEN 'NOT_REQUIRED' ELSE 'PENDING' END,entry_mode='NONE',
        requirement_reason_code=#{fact.reasonCode},requirement_reason=#{fact.reason},
        source_availability=#{fact.availability},source_reference=#{fact.sourceReference},source_checked_at=#{fact.checkedAt},
        assignee_user_id=NULL,assignee_name=NULL,current_version_id=NULL,
        reference_source_type=NULL,reference_source_id=NULL,reference_source_version=NULL,
        reference_fingerprint=NULL,reference_snapshot_json=NULL,referenced_at=NULL,
        last_validation_code=#{fact.reasonCode},last_validation_message=#{fact.reason},
        row_version=row_version+1,updated_at=NOW(6)
      WHERE id=#{module.id} AND row_version=#{module.rowVersion} AND module_type=#{module.moduleType}
      """)
  int retireDraftRequirement(@Param("module") QuoteTechModule module,
      @Param("fact") com.sanhua.marketingcost.service.technicaldata.TechnicalDataSourceFact fact);

  // 和模块查询使用同一 Mapper，更新后清掉当前事务的 MyBatis 查询缓存，供 OA 分派读取最新缺口。
  @Update("""
      UPDATE lp_quote_tech_module SET required_flag=#{requirement.required},
        requirement_reason_code=#{requirement.reasonCode},requirement_reason=#{requirement.reason},
        source_availability=#{requirement.availability},source_reference=#{requirement.sourceReference},
        source_checked_at=#{requirement.checkedAt},module_status=#{status},
        last_validation_code='SOURCE_RECHECKED',last_validation_message='来源已复查，已有内容保留；需要补录时请重新确认',
        row_version=row_version+1,updated_at=NOW(6) WHERE id=#{moduleId} AND row_version=#{expectedVersion}
      """)
  int refreshRequirement(@Param("moduleId") Long moduleId, @Param("expectedVersion") Integer expectedVersion,
      @Param("requirement") com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleRequirement requirement,
      @Param("status") String status);

  @Select("""
      SELECT m.* FROM lp_quote_tech_module m JOIN lp_quote_tech_product p ON p.id=m.product_id
      WHERE p.task_id=#{taskId} AND p.active_flag=1 ORDER BY m.product_id,m.id
      """)
  List<QuoteTechModule> selectByTaskId(@Param("taskId") Long taskId);

  @Insert("""
      INSERT INTO lp_quote_tech_module (
        product_id,module_type,required_flag,requirement_reason_code,requirement_reason,
        entry_mode,module_status,row_version,source_availability,source_reference,source_checked_at)
      VALUES (
        #{module.productId},#{module.moduleType},#{module.requiredFlag},
        #{module.requirementReasonCode},#{module.requirementReason},#{module.entryMode},
        #{module.moduleStatus},#{module.rowVersion},#{module.sourceAvailability},
        #{module.sourceReference},#{module.sourceCheckedAt})
      ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)
      """)
  @Options(useGeneratedKeys = true, keyProperty = "module.id")
  int insertOrGet(@Param("module") QuoteTechModule module);

  @Select("""
      SELECT * FROM lp_quote_tech_module
       WHERE product_id=#{productId}
       ORDER BY FIELD(module_type,'PROFILE','DRAWING_BOM','MANUFACTURING','PACKAGE','AUXILIARY','SOLDER','SALARY','NET_LOSS','PRICE'),id
      """)
  List<QuoteTechModule> selectByProductId(@Param("productId") Long productId);

  @Select({
      "<script>",
      "SELECT * FROM lp_quote_tech_module",
      "WHERE product_id IN",
      "<foreach collection='productIds' item='id' open='(' separator=',' close=')'>",
      "#{id}",
      "</foreach>",
      "ORDER BY product_id,FIELD(module_type,'PROFILE','DRAWING_BOM','MANUFACTURING','PACKAGE','AUXILIARY','SOLDER','SALARY','NET_LOSS','PRICE'),id",
      "</script>"
  })
  List<QuoteTechModule> selectByProductIds(@Param("productIds") List<Long> productIds);

  @Select("""
      SELECT * FROM lp_quote_tech_module
       WHERE product_id=#{productId}
       ORDER BY FIELD(module_type,'PROFILE','DRAWING_BOM','MANUFACTURING','PACKAGE','AUXILIARY','SOLDER','SALARY','NET_LOSS','PRICE'),id
       FOR UPDATE
      """)
  List<QuoteTechModule> selectByProductIdForUpdate(@Param("productId") Long productId);

  @Select("""
      SELECT * FROM lp_quote_tech_module
       WHERE product_id=#{productId} AND module_type='PROFILE'
       LIMIT 1 FOR UPDATE
      """)
  QuoteTechModule selectProfileForUpdate(@Param("productId") Long productId);

  @Update("""
      UPDATE lp_quote_tech_module
         SET entry_mode = #{module.entryMode},
             module_status = #{module.moduleStatus},
             current_version_id = #{module.currentVersionId},
             reference_source_type = #{module.referenceSourceType},
             reference_source_id = #{module.referenceSourceId},
             reference_source_version = #{module.referenceSourceVersion},
             reference_fingerprint = #{module.referenceFingerprint},
             reference_snapshot_json = #{module.referenceSnapshotJson},
             referenced_at = #{module.referencedAt},
             last_validation_code = #{module.lastValidationCode},
             last_validation_message = #{module.lastValidationMessage},
             row_version = row_version + 1,
             updated_at = #{updatedAt}
       WHERE id = #{module.id}
         AND row_version = #{expectedVersion}
      """)
  int updateWithVersion(
      @Param("module") QuoteTechModule module,
      @Param("expectedVersion") int expectedVersion,
      @Param("updatedAt") LocalDateTime updatedAt);

  @Update("""
      UPDATE lp_quote_tech_module
         SET entry_mode='MANUAL',
             module_status=CASE WHEN source_availability IN ('UNCONFIRMED','ERROR') THEN 'EDITING'
               WHEN required_flag=1 THEN 'READY' ELSE 'NOT_REQUIRED' END,
             current_version_id=#{versionId},
             last_validation_code='PROFILE_COMPLETE',
             last_validation_message='产品属性已核实，四项可选单件费用已校验',
             row_version=row_version+1,
             updated_at=#{updatedAt}
       WHERE id=#{moduleId} AND row_version=#{expectedVersion}
      """)
  int updateProfileReadyWithVersion(
      @Param("moduleId") Long moduleId,
      @Param("versionId") Long versionId,
      @Param("expectedVersion") int expectedVersion,
      @Param("updatedAt") LocalDateTime updatedAt);
}
