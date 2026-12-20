package com.sanhua.marketingcost.mapper;

import com.sanhua.marketingcost.entity.DrawingVerificationResult;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface DrawingVerificationResultMapper {
  /** 只能用本产品当前准备记录已经采用的确认，不按图号倒查其他订单或旧版本。 */
  @Select("""
      SELECT r.* FROM lp_quote_bom_preparation_record p
      JOIN lp_quote_bom_supplement_version v ON v.id=p.electronic_source_version_id AND v.preparation_id=p.id
      JOIN lp_drawing_verification_result r ON r.id=v.drawing_result_id
      JOIN lp_drawing_verification_task t ON t.id=r.verification_task_id
      WHERE p.oa_form_item_id=#{oaFormItemId} AND p.cost_period_month=#{accountingMonth}
        AND p.active_flag=1 AND v.active_flag=1 AND v.version_status IN ('APPROVED','DRAFT')
        AND v.oa_form_item_id=#{oaFormItemId} AND v.period_month=#{accountingMonth}
        AND t.oa_form_item_id=#{oaFormItemId} AND t.oa_no=#{oaNo} AND t.drawing_no=#{drawingNo}
        AND t.accounting_month=#{accountingMonth} AND t.business_unit_type=#{businessUnitType}
        AND t.material_org_code=#{materialOrgCode} AND t.price_org_code=#{priceOrgCode}
        AND BINARY t.input_snapshot_json=BINARY #{inputSnapshotJson} AND t.id < #{id}
        AND t.current_result_id=r.id AND t.consumed_result_id=r.id AND t.consumption_state='COMPLETE'
        AND r.event_type='MANUAL_CONFIRMATION' AND r.confirmed_at_ms>0
      """)
  DrawingVerificationResult currentConfirmation(com.sanhua.marketingcost.entity.DrawingVerificationTask task);

  @Select("""
      SELECT CONCAT_WS('|',v.oa_no,v.oa_form_item_id,v.period_month,v.id,v.composition_fingerprint,r.id,r.content_fingerprint)
      FROM lp_drawing_verification_result r
      JOIN lp_quote_bom_supplement_version v ON v.drawing_result_id=r.id
      JOIN lp_quote_bom_preparation_record p ON p.id=v.preparation_id AND p.electronic_source_version_id=v.id
      WHERE r.id=#{id} AND v.active_flag=1 AND v.version_status='APPROVED'
        AND p.active_flag=1 AND p.electronic_workflow_stage='PUBLISHED'
        AND p.electronic_composition_fingerprint=v.composition_fingerprint
      """)
  String approvedBomKey(@Param("id") Long id);

  /** 只用图库实际返回且本月已成功导入的结果。转存到其他报价的副本不参与选版。 */
  @Select("""
      SELECT r.* FROM lp_drawing_verification_result r
      JOIN lp_drawing_verification_task latest ON latest.current_result_id=r.id
      WHERE latest.id=(
        SELECT t.id FROM lp_drawing_verification_task t
        WHERE t.source_system=#{source} AND t.business_unit_type=#{unit}
          AND t.material_org_code=#{materialOrg} AND t.price_org_code=#{priceOrg}
          AND t.accounting_month=#{month} AND t.drawing_no=#{drawing}
          AND t.active_scope_key IS NOT NULL
        ORDER BY t.id DESC LIMIT 1)
        AND (latest.task_state='WAIT_REVIEW' OR (latest.task_state='RECEIVED'
          AND latest.consumption_state='COMPLETE' AND latest.current_result_id=latest.consumed_result_id))
      """)
  DrawingVerificationResult findMonthlySource(@Param("source") String source,
      @Param("unit") String unit, @Param("materialOrg") String materialOrg,
      @Param("priceOrg") String priceOrg, @Param("month") String month,
      @Param("drawing") String drawing);

  @Select("""
      SELECT r.id,r.verification_task_id,r.event_type,r.upstream_revision,r.confirmed_at_ms,r.received_at
      FROM lp_drawing_verification_result r JOIN lp_drawing_verification_task t ON t.id=r.verification_task_id
      WHERE t.oa_form_item_id=#{itemId} AND t.accounting_month=#{month} AND t.business_unit_type=#{businessUnit}
      ORDER BY r.id DESC
      """)
  List<DrawingVerificationResult> findProductHeaders(@Param("itemId") Long itemId,
      @Param("month") String month, @Param("businessUnit") String businessUnit);

  @Insert("""
      INSERT INTO lp_drawing_verification_result
        (verification_task_id,event_type,upstream_revision,raw_summary_json,data_json,plm_data_json,
         plm_source_result_id,content_fingerprint,confirmed_at_ms,received_at)
      VALUES (#{verificationTaskId},#{eventType},#{upstreamRevision},#{rawSummaryJson},#{dataJson},
         #{plmDataJson},#{plmSourceResultId},#{contentFingerprint},#{confirmedAtMs},#{receivedAt})
      """)
  @Options(useGeneratedKeys = true, keyProperty = "id")
  int insert(DrawingVerificationResult result);

  @Select("SELECT * FROM lp_drawing_verification_result WHERE id=#{id}")
  DrawingVerificationResult findById(@Param("id") Long id);

  @Select("SELECT * FROM lp_drawing_verification_result WHERE verification_task_id=#{taskId} AND event_type=#{eventType}")
  DrawingVerificationResult findEvent(@Param("taskId") Long taskId, @Param("eventType") String eventType);

  @Select("SELECT * FROM lp_drawing_verification_result WHERE verification_task_id=#{taskId} ORDER BY id")
  List<DrawingVerificationResult> findHistory(@Param("taskId") Long taskId);
}
