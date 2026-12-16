package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 办理人和有权查看本任务的系统管理员可以查看当前草稿。其他查看人沿用送审版本。 */
@Component
public class TechnicalDataReadPolicy {

  private final JdbcTemplate jdbc;
  private final com.sanhua.marketingcost.mapper.QuoteTechTaskMapper tasks;

  private final OaWorkflowAccessPolicy workflow;

  public TechnicalDataReadPolicy(JdbcTemplate jdbc, com.sanhua.marketingcost.mapper.QuoteTechTaskMapper tasks,
      OaWorkflowAccessPolicy workflow) {
    this.jdbc = jdbc; this.tasks = tasks; this.workflow = workflow;
  }

  /** 已指定财务时仅限本人。首次送审前尚无财务记录，沿用本单当前的分派权限。 */
  public boolean canAdjustPackage(TechnicalDataActor actor, QuoteTechModule module) {
    if (actor == null || actor.userId() == null || actor.admin() || !actor.canViewSupplementOverview()
        || module == null || !"PACKAGE".equals(module.getModuleType()) || !"UPLOAD".equals(module.getEntryMode())
        || !Integer.valueOf(1).equals(module.getRequiredFlag()) || module.getCurrentVersionId() == null
        || Integer.valueOf(0).equals(module.getOaEditAllowed()) || module.getAssigneeUserId() == null
        || !java.util.Set.of("EDITING", "READY").contains(module.getModuleStatus())) return false;
    var task = task(module.getProductId());
    if (task == null || !actor.canCoordinateTask(task) || !Integer.valueOf(1).equals(task.getActiveFlag())
        || !"PUBLISHED".equals(task.getExternalTaskStatus()) || task.getOaFlowId() == null
        || !java.util.Set.of("PENDING", "IN_PROGRESS", "PARTIALLY_RETURNED").contains(task.getTaskStatus())) return false;
    var access = workflow.view(task.getOaFormId());
    if (access == null || !access.canCost()) return false;
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS (SELECT 1 FROM lp_oa_technical_flow f
          JOIN lp_quote_tech_product p ON p.task_id=? AND p.id=? AND p.active_flag=1
          JOIN lp_quote_tech_data_version v ON v.product_id=p.id AND v.id=p.current_edit_version_id
          WHERE f.id=? AND f.oa_form_id=? AND (f.finance_user_id=? OR (f.finance_user_id IS NULL AND ?))
            AND v.id=? AND v.version_status='DRAFT')
        """, Boolean.class, task.getId(), module.getProductId(), task.getOaFlowId(), task.getOaFormId(),
        actor.userId(), access.canArrange(), module.getCurrentVersionId()));
  }

  public boolean ownsDraft(QuoteTechModule module, TechnicalDataActor actor) {
    if (canAdjustPackage(actor, module)) return true;
    if (actor != null && actor.admin()) {
      var task = task(module.getProductId());
      return actor.canEditModule(task, module) || "SALARY".equals(module.getModuleType()) && actor.canAccessTask(task);
    }
    if (actor != null && !actor.oaSession() && module.getAssigneeUserId() == null
        && (actor.admin() || TechnicalDataSharedModules.isRequestedFeeModule(module))) {
      var task = task(module.getProductId());
      if (actor.canFillUnassigned(task)
          || actor.canFillUnassignedProductFee(task, module) && actor.canEditModule(task, module)) return true;
    }
    return (
      actor != null && actor.canEdit() &&
      !actor.canViewSupplementOverview() &&
      Objects.equals(module.getAssigneeUserId(), actor.userId())
    );
  }

  public boolean canTryAssigned(QuoteTechModule module, TechnicalDataActor actor) {
    return actor.admin() && actor.canTryAssignedModule(task(module.getProductId()), module);
  }

  private boolean canInspectModuleDraft(QuoteTechModule module, TechnicalDataActor actor) {
    if (actor == null || !actor.admin() || module.getCurrentVersionId() == null
        || !Integer.valueOf(1).equals(module.getRequiredFlag())
        || !java.util.Set.of("PENDING", "EDITING", "READY", "RETURNED").contains(module.getModuleStatus())) return false;
    var task = task(module.getProductId());
    return actor.canAccessTask(task) && Integer.valueOf(1).equals(task.getActiveFlag());
  }

  public Long version(
    QuoteTechProduct product,
    QuoteTechModule module,
    TechnicalDataActor actor,
    Long requested
  ) {
    boolean owner = ownsDraft(module, actor);
    Long selected = owner
      ? module.getCurrentVersionId() != null
        ? module.getCurrentVersionId()
        : product.getCurrentEditVersionId()
      : canInspectModuleDraft(module, actor) || directSubmission(product, module)
          ? module.getCurrentVersionId() : submittedVersion(product.getId(), module.getModuleType(), null);
    if (requested != null && !Objects.equals(requested, selected)) {
      Long submitted = submittedVersion(product.getId(), module.getModuleType(), requested);
      if (submitted == null) throw forbidden();
      selected = submitted;
    }
    return selected;
  }

  private boolean directSubmission(QuoteTechProduct product, QuoteTechModule module) {
    var task = task(product.getId());
    return TechnicalDataAdminDirectSave.isPublished(task)
        || TechnicalAdminSupplement.previouslySubmitted(task, module);
  }

  private com.sanhua.marketingcost.entity.QuoteTechTask task(Long productId) {
    return tasks.selectByProductId(productId);
  }

  /** 只处理查询对象，不写回数据库；隐藏草稿状态、参考内容及校验信息。 */
  public void project(QuoteTechModule module, Long selected, TechnicalDataActor actor) {
    if (ownsDraft(module, actor) || canInspectModuleDraft(module, actor)
        && Objects.equals(selected, module.getCurrentVersionId())) return;
    boolean pendingRevision = selected != null && !Objects.equals(selected, module.getCurrentVersionId())
        && java.util.Set.of("RETURNED", "EDITING", "READY").contains(module.getModuleStatus());
    projectReadOnly(module, selected);
    if (pendingRevision) module.setModuleStatus("RETURNED");
  }

  public void projectReadOnly(QuoteTechModule module, Long selected) {
    module.setCurrentVersionId(selected);
    module.setEntryMode(null);
    module.setReferenceSourceType(null);
    module.setReferenceSourceId(null);
    module.setReferenceSourceVersion(null);
    module.setReferenceFingerprint(null);
    module.setReferenceSnapshotJson(null);
    module.setReferencedAt(null);
    module.setLastValidationCode(null);
    module.setLastValidationMessage(null);
    module.setModuleStatus(
      selected == null
        ? Integer.valueOf(1).equals(module.getRequiredFlag())
          ? "PENDING"
          : "NOT_REQUIRED"
        : jdbc.queryForObject(
            "SELECT version_status FROM lp_quote_tech_data_version WHERE id=?",
            String.class,
            selected
          )
    );
  }

  public Long readVersion(
    QuoteTechProduct product,
    QuoteTechModule module,
    TechnicalDataActor actor,
    Long requested
  ) {
    Long selected = version(product, module, actor, requested);
    project(module, selected, actor);
    return selected;
  }

  public Long submittedVersion(long productId, String type, Long requested) {
    String sql = """
    SELECT s.technical_version_id FROM lp_quote_tech_submission s
    WHERE s.product_id=? AND s.sent_at IS NOT NULL AND s.submission_status IN ('SENT','APPROVED','RETURNED')
      AND JSON_CONTAINS(s.module_types_json,JSON_QUOTE(?))
    """;
    var rows =
      requested == null
        ? jdbc.queryForList(sql + " ORDER BY s.sent_at DESC,s.id DESC LIMIT 1", Long.class, productId, type)
        : jdbc.queryForList(sql + " AND s.technical_version_id=?", Long.class, productId, type, requested);
    return rows.isEmpty() ? null : rows.getFirst();
  }

  private TechnicalDataTaskException forbidden() {
    return new TechnicalDataTaskException(
      TechnicalDataTaskErrorCode.FORBIDDEN,
      "只能查看本人草稿或已提交的模块资料"
    );
  }
}
