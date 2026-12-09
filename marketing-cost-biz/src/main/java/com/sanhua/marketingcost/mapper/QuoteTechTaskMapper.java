package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface QuoteTechTaskMapper extends BaseMapper<QuoteTechTask> {

  // 普通办理投影采用已确认核算期间，原始创建月和历史提交记录保持原值。
  String WORKING_TASK = "SELECT task.*, " + QuoteTechTaskScope.TASK_MONTH
      + " AS working_month FROM lp_quote_tech_task task ";

  @Insert("""
      INSERT INTO lp_quote_tech_task (
        task_no,oa_form_id,oa_form_item_id,oa_no,accounting_month,business_unit_type,applicable_org_code,
        assignee_user_id,assignee_name,task_status,
        task_version,review_round,review_status,source_system,source_request_id,
        external_system,external_task_id,external_task_status,external_last_sync_at,
        external_last_error,due_at,active_flag,active_lock_key,created_by,updated_by)
      VALUES (
        #{task.taskNo},#{task.oaFormId},#{task.oaFormItemId},#{task.oaNo},#{task.accountingMonth},
        #{task.businessUnitType},#{task.applicableOrgCode},#{task.assigneeUserId},
        #{task.assigneeName},#{task.taskStatus},
        #{task.taskVersion},#{task.reviewRound},#{task.reviewStatus},#{task.sourceSystem},
        #{task.sourceRequestId},#{task.externalSystem},#{task.externalTaskId},
        #{task.externalTaskStatus},#{task.externalLastSyncAt},#{task.externalLastError},
        #{task.dueAt},#{task.activeFlag},#{task.activeLockKey},#{task.createdBy},#{task.updatedBy})
      ON DUPLICATE KEY UPDATE id=LAST_INSERT_ID(id)
      """)
  @Options(useGeneratedKeys = true, keyProperty = "task.id")
  int insertOrGetActive(@Param("task") QuoteTechTask task);

  @org.apache.ibatis.annotations.ResultMap("workingTask")
  @Select(WORKING_TASK + "WHERE task.oa_form_item_id=#{oaFormItemId} AND task.active_flag=1 AND "
      + QuoteTechTaskScope.VISIBLE_TASK + " AND (" + QuoteTechTaskScope.TASK_MONTH + ")=#{accountingMonth} LIMIT 1 FOR UPDATE")
  QuoteTechTask selectActiveForUpdate(
      @Param("oaFormItemId") Long oaFormItemId,
      @Param("accountingMonth") String accountingMonth);

  @org.apache.ibatis.annotations.Results(id="workingTask", value={
      @org.apache.ibatis.annotations.Result(column="working_month",property="accountingMonth")})
  @Select(WORKING_TASK + "WHERE task.id=#{id}")
  QuoteTechTask selectWorkingTask(long id);

  @org.apache.ibatis.annotations.ResultMap("workingTask")
  @Select("<script>" + WORKING_TASK + "WHERE task.id IN "
      + "<foreach collection='ids' item='id' open='(' separator=',' close=')'>#{id}</foreach></script>")
  List<QuoteTechTask> selectWorkingTasks(@Param("ids") List<Long> ids);

  @Select("SELECT " + QuoteTechTaskScope.CONFIRMED + "i.business_unit_type) FROM oa_form_item i "
      + "WHERE i.id=#{itemId} AND " + QuoteTechTaskScope.UNCALCULATED_ITEM)
  String confirmedUncostedMonth(long itemId);

  @org.apache.ibatis.annotations.ResultMap("workingTask")
  @Select(WORKING_TASK + "WHERE task.oa_form_item_id=#{itemId} "
      + "AND task.active_flag=1 AND " + QuoteTechTaskScope.VISIBLE_TASK + " AND (task.accounting_month=#{month} OR " + QuoteTechTaskScope.UNCALCULATED_TASK + ") "
      + "ORDER BY (task.assignee_user_id IS NOT NULL) DESC,task.accounting_month DESC,task.id DESC LIMIT 1 FOR UPDATE")
  QuoteTechTask selectForSupplement(@Param("itemId") Long itemId,@Param("month") String month);

  @org.apache.ibatis.annotations.ResultMap("workingTask")
  @Select(WORKING_TASK + "WHERE task.id=#{taskId} FOR UPDATE")
  QuoteTechTask selectByIdForUpdate(@Param("taskId") Long taskId);

  @Select("SELECT t.* FROM lp_quote_tech_task t JOIN lp_quote_tech_product p ON p.task_id=t.id WHERE p.id=#{productId}")
  QuoteTechTask selectByProductId(@Param("productId") Long productId);

  @Update("""
      UPDATE lp_quote_tech_task
         SET assignee_user_id=#{assigneeUserId},assignee_name=#{assigneeName},
             task_status='PENDING',source_request_id=#{sourceRequestId},due_at=#{dueAt},
             task_version=task_version+1,updated_by=#{actorId},updated_at=NOW(3)
       WHERE id=#{taskId} AND task_version=#{expectedVersion} AND active_flag=1
         AND task_status='UNASSIGNED' AND assignee_user_id IS NULL
      """)
  int assignUnassigned(
      @Param("taskId") Long taskId,
      @Param("expectedVersion") Integer expectedVersion,
      @Param("assigneeUserId") Long assigneeUserId,
      @Param("assigneeName") String assigneeName,
      @Param("sourceRequestId") String sourceRequestId,
      @Param("dueAt") LocalDateTime dueAt,
      @Param("actorId") Long actorId);



  @Select("""
      SELECT * FROM lp_quote_tech_task
       WHERE external_system=#{externalSystem} AND external_task_id=#{externalTaskId}
         AND active_flag=1
       LIMIT 1 FOR UPDATE
      """)
  QuoteTechTask selectByExternalIdentityForUpdate(
      @Param("externalSystem") String externalSystem,
      @Param("externalTaskId") String externalTaskId);

  @Update("""
      UPDATE lp_quote_tech_task
         SET task_status='IN_PROGRESS',task_version=task_version+1,
             updated_by=#{actorId},updated_at=#{updatedAt}
       WHERE id=#{taskId} AND active_flag=1 AND task_status='PENDING'
      """)
  int markInProgress(
      @Param("taskId") Long taskId,
      @Param("actorId") Long actorId,
      @Param("updatedAt") LocalDateTime updatedAt);

  @Update("""
      UPDATE lp_quote_tech_task
         SET external_system=#{externalSystem},external_task_id=#{externalTaskId},
             external_task_status=#{externalTaskStatus},external_last_sync_at=#{changedAt},
             external_last_error=NULL,external_next_retry_at=NULL,
             updated_by=#{actorId},task_version=task_version+1,updated_at=#{changedAt}
       WHERE id=#{taskId} AND task_version=#{expectedVersion} AND active_flag=1
      """)
  int markExternalPublished(
      @Param("taskId") Long taskId,
      @Param("expectedVersion") int expectedVersion,
      @Param("externalSystem") String externalSystem,
      @Param("externalTaskId") String externalTaskId,
      @Param("externalTaskStatus") String externalTaskStatus,
      @Param("actorId") Long actorId,
      @Param("changedAt") LocalDateTime changedAt);

  @Update("""
      UPDATE lp_quote_tech_task
         SET external_task_status='SYNC_FAILED',external_last_error=#{error},
             external_retry_count=external_retry_count+1,
             external_next_retry_at=#{nextRetryAt},external_last_sync_at=#{changedAt},
             updated_by=#{actorId},task_version=task_version+1,updated_at=#{changedAt}
       WHERE id=#{taskId} AND task_version=#{expectedVersion} AND active_flag=1
      """)
  int markExternalFailed(
      @Param("taskId") Long taskId,
      @Param("expectedVersion") int expectedVersion,
      @Param("error") String error,
      @Param("nextRetryAt") LocalDateTime nextRetryAt,
      @Param("actorId") Long actorId,
      @Param("changedAt") LocalDateTime changedAt);

  @Update("""
      UPDATE lp_quote_tech_task
         SET external_task_status=#{externalTaskStatus},external_callback_seq=#{callbackSeq},
             external_last_event_id=#{eventId},external_last_sync_at=#{changedAt},
             external_last_error=NULL,updated_at=#{changedAt}
       WHERE id=#{taskId} AND external_system=#{externalSystem}
         AND external_task_id=#{externalTaskId} AND external_callback_seq < #{callbackSeq}
      """)
  int acceptExternalCallback(
      @Param("taskId") Long taskId,
      @Param("externalSystem") String externalSystem,
      @Param("externalTaskId") String externalTaskId,
      @Param("externalTaskStatus") String externalTaskStatus,
      @Param("callbackSeq") long callbackSeq,
      @Param("eventId") String eventId,
      @Param("changedAt") LocalDateTime changedAt);






}
