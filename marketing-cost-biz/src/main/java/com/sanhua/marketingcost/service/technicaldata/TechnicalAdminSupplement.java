package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;

/** 原管理员直提后新增的空白板块。历史提交不解冻，不接管 OA 或报价员办理的任务。 */
final class TechnicalAdminSupplement {
  private TechnicalAdminSupplement() {}

  private static boolean local(QuoteTechTask task) {
    return task != null && TechnicalDataAdminDirectSave.SOURCE.equals(task.getSourceSystem())
        && Integer.valueOf(1).equals(task.getActiveFlag()) && task.getAssigneeUserId() != null
        && task.getAssigneeUserId() > 0 && task.getOaFlowId() == null && task.getOaDispatchMessageId() == null
        && (task.getOaAssignmentVersion() == null || task.getOaAssignmentVersion() == 0)
        && task.getExternalTaskId() == null && task.getExternalTaskStatus() == null;
  }

  static boolean open(QuoteTechTask task) {
    return local(task) && ("PENDING".equals(task.getTaskStatus()) || "IN_PROGRESS".equals(task.getTaskStatus()));
  }

  static boolean mayRegister(QuoteTechTask task, JdbcTemplate jdbc) {
    if (!local(task) || !("SUBMITTED".equals(task.getTaskStatus()) || open(task))) return false;
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS (
          SELECT 1 FROM lp_quote_tech_product p JOIN lp_business_change_log h
            ON h.task_id=p.task_id AND h.biz_detail_id=p.effective_version_id
              AND h.biz_domain='QUOTE_TECHNICAL_DATA' AND h.field_name='ADMIN_DIRECT_SAVE'
              AND h.changed_by=? AND h.change_source='ADMIN_PROXY'
          WHERE p.task_id=? AND p.active_flag=1 AND p.content_schema_version=2
            AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_oa_recipient r WHERE r.task_id=p.task_id)
            AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_submission s WHERE s.task_id=p.task_id))
        """, Boolean.class, task.getAssigneeUserId(), task.getId()));
  }

  static boolean previouslySubmitted(QuoteTechTask task, QuoteTechModule module) {
    return open(task) && TechnicalDataSubmissionState.submitted(module.getModuleStatus())
        && module.getCurrentVersionId() != null && Objects.equals(task.getAssigneeUserId(), module.getAssigneeUserId());
  }
}
