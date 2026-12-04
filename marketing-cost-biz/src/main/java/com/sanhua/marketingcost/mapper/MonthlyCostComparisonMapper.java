package com.sanhua.marketingcost.mapper;

import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import java.util.List;
import org.apache.ibatis.annotations.*;

/** Includes unfinished customer and OA-line objects while preserving saved cost ownership. */
@Mapper
public interface MonthlyCostComparisonMapper {
  record Scope(String unit,String baseline,String comparison,String oa,Long item,String product,
      boolean review,int offset,int size) {}
  record Coverage(String month,long objects) {}
  record SavedSnapshot(long id,String json) {}
  record TaskInput(long versionId,String inputJson) {}
  // Current contract queues share the repricing number and have a unique batch/object key.
  // Legacy task ownership can differ; aggregate its original successful evidence once.
  // Normalize unmatched keys before UNION: connection and JSON-cast collations can differ.
  // A scoped OA-line pair uses the exact closed source version in either comparison direction.
  String RANKED="""
      WITH result_views AS (
        <choose><when test="s.review">SELECT * FROM lp_monthly_reprice_result</when><otherwise>
      """+MonthlyRepricePublishedSql.RESULTS+"""
        </otherwise></choose>
      ), complete_versions AS (
        SELECT v.id,v.oa_no,v.oa_form_item_id,v.product_code,v.business_unit_type,v.pricing_month,
          v.trial_finished_at,v.cost_run_no,v.algorithm_version,v.fee_policy_version,v.part_item_count,v.cost_item_count,
          v.finance_material_cost,v.total_cost,v.cu_material_adjustment,v.final_quote_amount,v.finance_cu_price,
          NULLIF(v.reprice_no,'') reprice_no,CASE WHEN closed_item.cost_version_id=v.id THEN 1 ELSE 0 END closed_version
        FROM lp_quote_cost_run_version v
        JOIN oa_form_item i ON i.id=v.oa_form_item_id AND BINARY i.business_unit_type=BINARY v.business_unit_type
        JOIN oa_form f ON f.id=i.oa_form_id AND BINARY f.oa_no=BINARY v.oa_no
          AND BINARY f.business_unit_type=BINARY v.business_unit_type
        LEFT JOIN lp_quote_month_close month_close ON BINARY v.business_unit_type=BINARY 'COMMERCIAL'
          AND BINARY month_close.active_period_month=BINARY v.pricing_month
        LEFT JOIN lp_quote_month_close_item closed_item ON closed_item.close_id=month_close.id
          AND closed_item.oa_form_item_id=v.oa_form_item_id AND BINARY closed_item.oa_no=BINARY v.oa_no
        WHERE BINARY v.business_unit_type=BINARY #{s.unit}
          AND v.pricing_month IN (#{s.baseline},#{s.comparison})
          AND (v.pricing_month!=#{s.baseline} OR closed_item.cost_version_id IS NULL OR v.id=closed_item.cost_version_id)
          AND v.status IN ('SUCCESS','CONFIRMED','HISTORY','VOIDED','STALE')
          AND v.trial_finished_at IS NOT NULL AND v.total_cost IS NOT NULL
          AND v.part_item_count&gt;0 AND v.cost_item_count&gt;0
          AND v.part_item_count=(SELECT COUNT(*) FROM lp_cost_run_part_item p WHERE p.cost_run_version_id=v.id)
          AND v.cost_item_count=(SELECT COUNT(*) FROM lp_cost_run_cost_item c WHERE c.cost_run_version_id=v.id)
      ), legacy_task_ids AS (
        SELECT old.cost_run_version_id version_id,MAX(old.id) task_id
        FROM lp_monthly_reprice_batch historical
        JOIN lp_cost_run_task old ON old.scene='MONTHLY_REPRICE' AND old.source_no=historical.reprice_no
          AND BINARY old.source_no=BINARY historical.reprice_no
        JOIN complete_versions v ON v.id=old.cost_run_version_id
          AND BINARY old.business_unit_type=BINARY v.business_unit_type AND old.pricing_month=v.pricing_month
          AND BINARY old.oa_no=BINARY v.oa_no AND old.oa_form_item_id=v.oa_form_item_id
          AND BINARY old.product_code=BINARY v.product_code AND BINARY old.source_no=BINARY v.reprice_no
        WHERE historical.scope_version IS NULL AND old.status='SUCCESS'
        GROUP BY old.cost_run_version_id
      ), legacy_source_claims AS (
        SELECT original.id version_id,
          COALESCE(JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.customerIdentity.customerSource')),
            JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.bomInput.context.customer.source'))) customer_source,
          COALESCE(JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.customerIdentity.customerValue')),
            JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.bomInput.context.customer.value'))) customer_value
        FROM complete_versions original
        JOIN lp_cost_run_task t ON t.scene='MONTHLY_REPRICE' AND t.status='SUCCESS'
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.sourceCostVersionId'))=BINARY CAST(original.id AS CHAR)
          AND BINARY t.business_unit_type=BINARY original.business_unit_type
          AND BINARY t.oa_no=BINARY original.oa_no AND t.oa_form_item_id=original.oa_form_item_id
          AND BINARY t.product_code=BINARY original.product_code
        JOIN lp_monthly_reprice_batch batch ON BINARY batch.reprice_no=BINARY t.source_no
          AND batch.scope_version IS NULL AND batch.status='CONFIRMED'
          AND BINARY batch.business_unit_type=BINARY original.business_unit_type AND batch.pricing_month=t.pricing_month
        JOIN lp_quote_cost_run_version adopted ON adopted.id=t.cost_run_version_id
          AND BINARY adopted.reprice_no=BINARY t.source_no AND adopted.pricing_month=t.pricing_month
          AND BINARY adopted.business_unit_type=BINARY t.business_unit_type AND BINARY adopted.oa_no=BINARY t.oa_no
          AND adopted.oa_form_item_id=t.oa_form_item_id AND BINARY adopted.product_code=BINARY t.product_code
          AND adopted.status IN ('SUCCESS','CONFIRMED','HISTORY','VOIDED','STALE')
          AND adopted.trial_finished_at IS NOT NULL AND adopted.total_cost IS NOT NULL
          AND adopted.part_item_count&gt;0 AND adopted.cost_item_count&gt;0
          AND adopted.part_item_count=(SELECT COUNT(*) FROM lp_cost_run_part_item p WHERE p.cost_run_version_id=adopted.id)
          AND adopted.cost_item_count=(SELECT COUNT(*) FROM lp_cost_run_cost_item c WHERE c.cost_run_version_id=adopted.id)
      ), captured_source_claims AS (
        SELECT original.id version_id,r.customer_identity_source customer_source,r.customer_identity_value customer_value
        FROM complete_versions original
        JOIN lp_monthly_reprice_source source ON source.source_cost_version_id=original.id
          AND BINARY source.oa_no=BINARY original.oa_no AND source.oa_form_item_id=original.oa_form_item_id
        JOIN lp_monthly_reprice_batch batch ON batch.id=source.batch_id AND batch.scope_version=1
          AND BINARY batch.business_unit_type=BINARY original.business_unit_type
        JOIN lp_monthly_reprice_result r ON r.id=source.object_id AND r.reuse_batch_id=batch.id
          AND BINARY r.business_unit_type=BINARY original.business_unit_type AND BINARY r.product_code=BINARY original.product_code
        WHERE r.customer_identity_source='OA_HEADER_CUSTOMER'
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(source.source_snapshot_json,'$.version.id'))=BINARY CAST(original.id AS CHAR)
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(source.source_snapshot_json,'$.version.oaNo'))=BINARY original.oa_no
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(source.source_snapshot_json,'$.version.oaFormItemId'))=BINARY CAST(original.oa_form_item_id AS CHAR)
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(source.source_snapshot_json,'$.version.productCode'))=BINARY original.product_code
          AND BINARY JSON_UNQUOTE(JSON_EXTRACT(source.source_snapshot_json,'$.version.businessUnitType'))=BINARY original.business_unit_type
          AND BINARY TRIM(JSON_UNQUOTE(JSON_EXTRACT(source.source_snapshot_json,'$.form.customer')))=BINARY r.customer_identity_value
      ), source_claims AS (
        SELECT version_id,CAST(customer_source AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin customer_source,
          CAST(customer_value AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin customer_value FROM legacy_source_claims
        UNION ALL
        SELECT version_id,CAST(customer_source AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin,
          CAST(customer_value AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin FROM captured_source_claims
      ), saved_source_customers AS (
        SELECT version_id,MIN(customer_source) customer_source,MIN(customer_value) customer_value
        FROM source_claims
        WHERE customer_source IN ('VERIFIED_CUSTOMER_CODE','OA_HEADER_CUSTOMER')
          AND customer_value IS NOT NULL AND TRIM(customer_value) NOT IN ('','null')
        GROUP BY version_id HAVING COUNT(DISTINCT CONCAT(customer_source,CHAR(0),customer_value))=1
      ), oa_line_pairs AS (
        SELECT r.id result_id,original.id version_id
        FROM result_views r
        JOIN lp_monthly_reprice_batch b ON b.id=r.reuse_batch_id AND b.contract_version=1 AND b.scope_version=1
          AND BINARY b.business_unit_type=BINARY r.business_unit_type AND b.pricing_month=r.pricing_month
        JOIN lp_monthly_reprice_source member ON member.batch_id=b.id AND member.object_id=r.id
          AND member.source_cost_version_id=r.source_cost_version_id
          AND BINARY member.oa_no=BINARY r.oa_no AND member.oa_form_item_id=r.oa_form_item_id
        JOIN complete_versions original ON original.id=member.source_cost_version_id AND original.closed_version=1
          AND BINARY original.oa_no=BINARY member.oa_no AND original.oa_form_item_id=member.oa_form_item_id
          AND BINARY original.business_unit_type=BINARY r.business_unit_type AND BINARY original.product_code=BINARY r.product_code
        WHERE r.contract_version=1 AND BINARY r.customer_identity_source=BINARY 'OA_NUMBER_FALLBACK'
          AND BINARY r.customer_identity_value=BINARY CONCAT(original.oa_no,'/',original.oa_form_item_id)
          AND r.merged_source_count=1 AND original.reprice_no IS NULL
          AND r.pricing_month IN (#{s.baseline},#{s.comparison}) AND (#{s.review} OR b.confirmed_at IS NOT NULL)
          AND original.pricing_month=DATE_FORMAT(DATE_SUB(CONCAT(r.pricing_month,'-01'),INTERVAL 1 MONTH),'%Y-%m')
          AND NOT EXISTS (SELECT 1 FROM lp_monthly_reprice_source other
            WHERE other.batch_id=b.id AND other.object_id=r.id AND other.id!=member.id)
      ), legacy_ranked AS (
        SELECT v.*,ROW_NUMBER() OVER(PARTITION BY BINARY v.oa_no,v.oa_form_item_id,v.pricing_month
          ORDER BY pair.version_id IS NOT NULL DESC,v.trial_finished_at DESC,v.id DESC) oa_rank,
          pair.version_id oa_line_version_id,
          COALESCE(JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.customerIdentity.customerSource')),
            JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.bomInput.context.customer.source')),captured.customer_source) saved_customer_source,
          COALESCE(JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.customerIdentity.customerValue')),
            JSON_UNQUOTE(JSON_EXTRACT(t.request_snapshot_json,'$.bomInput.context.customer.value')),captured.customer_value) saved_customer_value
        FROM complete_versions v LEFT JOIN lp_monthly_reprice_batch b ON BINARY b.reprice_no=BINARY v.reprice_no
        LEFT JOIN legacy_task_ids saved_task ON saved_task.version_id=v.id
        LEFT JOIN lp_cost_run_task t ON t.id=saved_task.task_id
        LEFT JOIN saved_source_customers captured ON captured.version_id=v.id
        LEFT JOIN (SELECT DISTINCT version_id FROM oa_line_pairs) pair ON pair.version_id=v.id
        WHERE (v.reprice_no IS NULL OR (b.id IS NOT NULL AND b.scope_version IS NULL))
          AND (#{s.review} OR v.reprice_no IS NULL OR (b.contract_version IS NULL AND b.status='CONFIRMED')
            OR EXISTS(SELECT 1 FROM result_views published WHERE published.cost_run_version_id=v.id AND published.reprice_no=v.reprice_no))
      ), legacy AS (
        SELECT v.*,
          CASE WHEN saved_customer_source IN ('VERIFIED_CUSTOMER_CODE','OA_HEADER_CUSTOMER')
            AND saved_customer_value IS NOT NULL AND TRIM(saved_customer_value) NOT IN ('','null')
            THEN saved_customer_source END customer_source,
          CASE WHEN saved_customer_source IN ('VERIFIED_CUSTOMER_CODE','OA_HEADER_CUSTOMER')
            AND saved_customer_value IS NOT NULL AND TRIM(saved_customer_value) NOT IN ('','null')
            THEN saved_customer_value END customer_value
        FROM legacy_ranked v WHERE oa_rank=1
      ), candidates AS (
        SELECT b.business_unit_type,r.product_code,r.customer_identity_source customer_source,
          CASE WHEN r.customer_identity_source!='OA_NUMBER_FALLBACK' THEN r.customer_identity_value END customer_value,
          CAST(CASE WHEN r.customer_identity_source='OA_NUMBER_FALLBACK' THEN
            CASE WHEN pair.version_id IS NOT NULL THEN CONCAT('OA_LINE_VERSION:',pair.version_id)
                 ELSE CONCAT('OA_LINE_RESULT:',r.id) END
          END AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin unmatched_key,
          b.pricing_month,r.oa_no,r.oa_form_item_id,v.id version_id,
          b.reprice_no,r.id result_id,CAST(NULL AS SIGNED) source_id,r.source_cost_version_id,
          r.merged_source_count source_count,
          CASE WHEN NOT #{s.review} THEN CASE WHEN r.calc_status='SUCCESS' AND v.id IS NULL THEN 'DATA_ISSUE' ELSE r.calc_status END
            WHEN t.status='SUCCESS' AND v.id IS NOT NULL THEN 'SUCCESS'
            WHEN t.id IS NULL OR t.status='SUCCESS' THEN 'DATA_ISSUE' ELSE t.status END status,
          CASE WHEN NOT #{s.review} THEN CASE WHEN r.calc_status='SUCCESS' AND v.id IS NULL THEN '已确认成本不完整' ELSE COALESCE(r.calc_message,t.error_message) END
            WHEN t.id IS NULL THEN CASE WHEN r.customer_identity_source='OA_NUMBER_FALLBACK' THEN '月度核算任务缺失' ELSE '客户核算任务缺失' END
            WHEN t.status='SUCCESS' AND v.id IS NULL THEN '保存成本不完整或归属不一致' ELSE t.error_message END reason,
          v.trial_finished_at completed_at,2 priority,0 closed_version
        FROM lp_monthly_reprice_batch b JOIN result_views r ON r.reuse_batch_id=b.id
          AND r.contract_version=1 AND r.customer_identity_source IS NOT NULL AND r.finance_first_version_id=0
        LEFT JOIN oa_line_pairs pair ON pair.result_id=r.id
        LEFT JOIN lp_cost_run_task t ON t.batch_no=b.reprice_no AND t.calc_object_key=r.calc_object_key
          AND BINARY t.batch_no=BINARY b.reprice_no AND BINARY t.source_no=BINARY b.reprice_no AND t.scene='MONTHLY_REPRICE'
          AND BINARY t.business_unit_type=BINARY b.business_unit_type AND t.pricing_month=b.pricing_month
          AND BINARY t.oa_no=BINARY r.oa_no AND t.oa_form_item_id=r.oa_form_item_id AND BINARY t.product_code=BINARY r.product_code
        LEFT JOIN complete_versions v ON v.id=r.cost_run_version_id AND r.calc_status='SUCCESS'
          AND (NOT #{s.review} OR (t.cost_run_version_id=v.id AND t.status='SUCCESS'))
          AND BINARY v.oa_no=BINARY r.oa_no AND v.oa_form_item_id=r.oa_form_item_id
          AND BINARY v.product_code=BINARY r.product_code AND BINARY v.business_unit_type=BINARY b.business_unit_type
          AND v.pricing_month=b.pricing_month AND BINARY v.reprice_no=BINARY b.reprice_no
        WHERE b.contract_version=1 AND b.scope_version=1 AND BINARY b.business_unit_type=BINARY #{s.unit}
          AND b.pricing_month IN (#{s.baseline},#{s.comparison}) AND (#{s.review} OR b.confirmed_at IS NOT NULL)
        UNION ALL
        SELECT b.business_unit_type,v.product_code,NULL,NULL,CONCAT('SOURCE:',b.id,':',s.id) COLLATE utf8mb4_bin,b.pricing_month,s.oa_no,s.oa_form_item_id,
          NULL,b.reprice_no,NULL,s.id,s.source_cost_version_id,1,
          CASE WHEN s.issue_code='MISSING_CUSTOMER' THEN 'PENDING_ADMISSION' ELSE 'DATA_ISSUE' END,
          CASE WHEN s.issue_code='MISSING_CUSTOMER' THEN '原报价待补入调价' ELSE '原报价来源待核对' END,NULL,2,0
        FROM lp_monthly_reprice_batch b JOIN lp_monthly_reprice_source s ON s.batch_id=b.id AND s.object_id IS NULL
        JOIN lp_quote_cost_run_version v ON v.id=s.source_cost_version_id
        WHERE b.contract_version=1 AND b.scope_version=1 AND BINARY b.business_unit_type=BINARY #{s.unit}
          AND b.pricing_month IN (#{s.baseline},#{s.comparison}) AND (#{s.review} OR b.confirmed_at IS NOT NULL)
        UNION ALL
        SELECT v.business_unit_type,v.product_code,
          CASE WHEN v.oa_line_version_id IS NOT NULL THEN 'OA_NUMBER_FALLBACK' ELSE v.customer_source END,
          CASE WHEN v.oa_line_version_id IS NULL THEN v.customer_value END,
          CAST(CASE WHEN v.oa_line_version_id IS NOT NULL THEN CONCAT('OA_LINE_VERSION:',v.oa_line_version_id)
            WHEN v.customer_source IS NULL THEN JSON_ARRAY('LEGACY',v.pricing_month,v.oa_no,v.oa_form_item_id) END
            AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin,
          v.pricing_month,v.oa_no,v.oa_form_item_id,v.id,v.reprice_no,NULL,NULL,v.id,1,'SUCCESS',
          CASE WHEN v.oa_line_version_id IS NULL AND v.customer_source IS NULL THEN '旧版本未保存可靠客户身份，无法按客户跨月匹配' END,v.trial_finished_at,1,v.closed_version
        FROM legacy v
      ), identities AS (
        SELECT c.*,CAST(JSON_ARRAY(business_unit_type,product_code,customer_source,customer_value,unmatched_key)
          AS CHAR CHARACTER SET utf8mb4) COLLATE utf8mb4_bin identity_key FROM candidates c
      ), ranked AS (
        SELECT i.*,ROW_NUMBER() OVER(PARTITION BY BINARY identity_key,pricing_month
          ORDER BY closed_version DESC,priority DESC,completed_at DESC,version_id DESC) successful_rank,
          COUNT(*) OVER(PARTITION BY BINARY identity_key,pricing_month) legacy_source_count
        FROM identities i
      )
      <if test="s.oa != null or s.item != null">
      , matched_object_keys AS (
        SELECT CAST(member.identity_key AS BINARY) identity_key FROM identities member WHERE 1=1
          <if test="s.oa != null">AND member.oa_no=#{s.oa} AND BINARY member.oa_no=BINARY #{s.oa}</if>
          <if test="s.item != null">AND member.oa_form_item_id=#{s.item}</if>
        UNION
        SELECT CAST(matched.identity_key AS BINARY) identity_key
        FROM lp_monthly_reprice_source member JOIN lp_monthly_reprice_result owner ON owner.id=member.object_id
        JOIN identities matched ON BINARY matched.business_unit_type=BINARY owner.business_unit_type
          AND BINARY matched.product_code=BINARY owner.product_code
          AND BINARY matched.customer_source=BINARY owner.customer_identity_source
          AND BINARY matched.customer_value=BINARY owner.customer_identity_value
        WHERE BINARY owner.business_unit_type=BINARY #{s.unit}
          AND owner.pricing_month IN (#{s.baseline},#{s.comparison})
          <if test="s.oa != null">AND member.oa_no=#{s.oa} AND BINARY member.oa_no=BINARY #{s.oa}</if>
          <if test="s.item != null">AND member.oa_form_item_id=#{s.item}</if>
      )
      </if>
      , object_keys AS (
        SELECT DISTINCT CAST(r.identity_key AS BINARY) identity_key FROM ranked r
          <if test="s.oa != null or s.item != null">
          JOIN matched_object_keys selected ON BINARY r.identity_key=selected.identity_key
          </if>
        WHERE r.successful_rank=1
          <if test="s.product != null">AND BINARY r.product_code=BINARY #{s.product}</if>
      )
      """;

  @Select("<script>"+RANKED+" SELECT pricing_month month,COUNT(*) objects FROM ranked WHERE successful_rank=1 GROUP BY pricing_month ORDER BY pricing_month</script>")
  List<Coverage> coverage(@Param("s") Scope scope);

  @Select("<script>"+RANKED+" SELECT COUNT(*) FROM object_keys</script>")
  long countObjects(@Param("s") Scope scope);

  String SELECTIONS="""
      SELECT r.business_unit_type,r.product_code,r.customer_source,r.customer_value,r.unmatched_key,r.pricing_month,
        r.oa_no,r.oa_form_item_id,r.version_id,r.reprice_no,r.result_id,r.source_id,r.source_cost_version_id,
        CASE WHEN r.priority=1 THEN r.legacy_source_count ELSE r.source_count END source_count,r.status,r.reason
      FROM ranked r
      """;
  @Select("<script>"+RANKED+"""
      , object_page AS (
        SELECT identity_key FROM object_keys ORDER BY identity_key LIMIT #{s.offset},#{s.size})
      """+SELECTIONS+"""
      JOIN object_page p ON BINARY r.identity_key=p.identity_key
      WHERE r.successful_rank=1 ORDER BY BINARY r.identity_key,r.pricing_month</script>
      """)
  List<com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonScope.Selected> pageSelections(@Param("s") Scope scope);

  @Select("<script>"+RANKED+SELECTIONS+"""
      JOIN object_keys p ON BINARY r.identity_key=p.identity_key
      WHERE r.successful_rank=1 ORDER BY BINARY r.identity_key,r.pricing_month</script>
      """)
  @ResultType(com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonScope.Selected.class)
  @Options(fetchSize=Integer.MIN_VALUE,useCache=false,resultSetType=org.apache.ibatis.mapping.ResultSetType.FORWARD_ONLY)
  void exportSelections(@Param("s") Scope scope,
      org.apache.ibatis.session.ResultHandler<com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonScope.Selected> rows);

  @Select("""
      <script>SELECT id,oa_no,oa_form_item_id,product_code,business_unit_type,pricing_month,trial_finished_at,cost_run_no,
        algorithm_version,fee_policy_version,part_item_count,cost_item_count,finance_material_cost,total_cost,
        cu_material_adjustment,final_quote_amount,finance_cu_price,reprice_no,
        status,version_no,data_quality_status,confirmed_by,oa_cu_price,oa_material_cost
      FROM lp_quote_cost_run_version WHERE id IN
        <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
      ORDER BY pricing_month,id</script>
      """)
  List<QuoteCostRunVersion> versions(@Param("ids") List<Long> ids);

  String HISTORICAL_MEMBERS="""
      FROM identities member JOIN ranked selected ON selected.version_id=#{versionId} AND selected.successful_rank=1
        AND selected.priority=1 AND member.priority=1 AND BINARY member.identity_key=BINARY selected.identity_key
        AND member.pricing_month=selected.pricing_month
      """;
  @Select("<script>"+RANKED+" SELECT COUNT(*) "+HISTORICAL_MEMBERS+"</script>")
  long countHistoricalSources(@Param("s") Scope scope,@Param("versionId") long versionId);
  @Select("<script>"+RANKED+"""
      SELECT member.version_id id,member.oa_no,member.oa_form_item_id,member.source_cost_version_id,
        member.version_id=selected.version_id selected
      """+HISTORICAL_MEMBERS+" ORDER BY BINARY member.oa_no,member.oa_form_item_id LIMIT #{s.offset},#{s.size}</script>")
  List<com.sanhua.marketingcost.dto.MonthlyRepriceSourceDto> historicalSources(@Param("s") Scope scope,@Param("versionId") long versionId);

  @Select("""
      <script>SELECT id,jianji_snapshot_json json FROM lp_quote_cost_run_version WHERE id IN
      <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach></script>
      """)
  List<SavedSnapshot> snapshots(@Param("ids") List<Long> ids);

  @Select("""
      <script>SELECT cost_run_version_id version_id,request_snapshot_json input_json
      FROM lp_cost_run_task WHERE scene='MONTHLY_REPRICE' AND status='SUCCESS' AND cost_run_version_id IN
      <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach></script>
      """)
  List<TaskInput> taskInputs(@Param("ids") List<Long> ids);
}
