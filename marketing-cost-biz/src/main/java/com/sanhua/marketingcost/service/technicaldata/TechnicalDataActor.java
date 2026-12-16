package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;
import java.util.Collection;
import java.util.List;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import java.util.stream.Collectors;
import com.sanhua.marketingcost.security.BusinessUnitContext;

public record TechnicalDataActor(
    Long userId,
    String name,
    Set<String> authorities,
    Long scopedFormId,
    String username,
    boolean localAssignedDirectEnabled,
    Set<Long> scopedTaskIds) {
  public TechnicalDataActor(Long userId, String name, Set<String> authorities, Long scopedFormId, String username,
      boolean localAssignedDirectEnabled) {
    this(userId, name, authorities, scopedFormId, username, localAssignedDirectEnabled, Set.of());
  }
  public TechnicalDataActor(Long userId, String name, Set<String> authorities, Long scopedFormId, String username) {
    this(userId, name, authorities, scopedFormId, username, false);
  }
  public TechnicalDataActor(Long userId, String name, Set<String> authorities, Long scopedFormId) {
    this(userId, name, authorities, scopedFormId, null);
  }
  public TechnicalDataActor(Long userId, String name, Set<String> authorities) {
    this(userId, name, authorities, null);
  }

  public TechnicalDataActor {
    authorities = authorities == null ? Set.of() : Set.copyOf(authorities);
    scopedTaskIds = Set.copyOf(scopedTaskIds);
  }

  public boolean has(String authority) {
    if (authority == null) return false;
    String target = authority.toLowerCase(Locale.ROOT);
    return normalizedAuthorities().contains(target) || normalizedAuthorities().contains("*:*:*");
  }

  public boolean hasDirect(String authority) {
    return authority != null
        && normalizedAuthorities().contains(authority.toLowerCase(Locale.ROOT));
  }

  public boolean admin() {
    return !oaSession() && "admin".equalsIgnoreCase(username) && hasDirect("ROLE_admin");
  }

  private boolean quotationRole() {
    return hasDirect("ROLE_bu_staff") || hasDirect("ROLE_bu_director");
  }

  static boolean isQuotationRole(String roleKey) {
    return "bu_staff".equalsIgnoreCase(roleKey) || "bu_director".equalsIgnoreCase(roleKey);
  }

  public boolean technician() {
    return admin() || has("technical:data:task:list");
  }

  public boolean canReadTasks() {
    // 具备补录权限的技术员必须能够读取并校验本人任务；权限组合不应要求额外隐式依赖。
    return admin() || technician() || canEdit() || has("ingest:quote:cost-run:execute");
  }

  public boolean canViewSupplementOverview() {
    return !oaSession() && (admin() || has("ingest:quote:cost-run:execute"));
  }

  /** 报价员只在当前业务单元内查看和分派；管理员可跨业务单元查看。 */
  public boolean canCoordinateTask(QuoteTechTask task) {
    if (task == null || oaSession() || !canAccessTask(task)) return false;
    return admin() || has("ingest:quote:cost-run:execute")
        && task.getBusinessUnitType() != null
        && Objects.equals(task.getBusinessUnitType(), BusinessUnitContext.getCurrentBusinessUnitType());
  }

  public boolean canAccessTask(QuoteTechTask task) {
    return task != null && canAccessForm(task.getOaFormId())
        && (scopedTaskIds.isEmpty() || task.getId() != null && scopedTaskIds.contains(task.getId()));
  }

  public boolean canAccessForm(Long formId) {
    return (scopedFormId == null || scopedFormId.equals(formId))
        && QuoteVisibilityContext.canAccessForm(formId);
  }

  public boolean canViewSubmittedTask(QuoteTechTask task) {
    return canCoordinateTask(task) || oaSession() && canAccessTask(task);
  }

  public boolean canReadTask(QuoteTechTask task) {
    return canReadTask(task, List.of());
  }

  public boolean canReadTask(QuoteTechTask task, Collection<QuoteTechModule> modules) {
    if (task == null || !canAccessTask(task)) return false;
    if (canViewSubmittedTask(task)) return true;
    if (!Objects.equals(task.getActiveFlag(), 1)) return false;
    if (!technician() && !canEdit()) return false;
    boolean usesTaskAssignee = modules.stream().noneMatch(module -> module.getAssigneeUserId() != null);
    return (usesTaskAssignee && Objects.equals(task.getAssigneeUserId(), userId))
        || modules.stream().anyMatch(module -> Integer.valueOf(1).equals(module.getRequiredFlag())
            && Objects.equals(module.getAssigneeUserId(), userId));
  }

  /** 原管理员只办理本人直提后新发现的未分派板块。 */
  public boolean canCompleteAdminSupplement(QuoteTechTask task) {
    return admin() && TechnicalAdminSupplement.open(task)
        && Objects.equals(userId, task.getAssigneeUserId()) && canAccessTask(task);
  }

  public boolean canFillUnassigned(QuoteTechTask task) {
    return admin() && unassignedForLocalEntry(task);
  }

  public boolean canSubmitAssignedDirect(QuoteTechTask task) {
    return localAssignedDirectEnabled && admin() && userId != null && canAccessTask(task)
        && Integer.valueOf(1).equals(task.getActiveFlag()) && task.getAssigneeUserId() != null
        && "PUBLISHED".equals(task.getExternalTaskStatus())
        && Set.of("PENDING", "IN_PROGRESS", "PARTIALLY_RETURNED").contains(task.getTaskStatus());
  }

  public boolean canSubmitAdminDirect(QuoteTechTask task) {
    return canFillUnassigned(task) || canCompleteAdminSupplement(task) || canSubmitAssignedDirect(task);
  }

  public boolean canFillUnassignedProductFee(QuoteTechTask task, QuoteTechModule module) {
    return TechnicalDataSharedModules.isRequestedFeeModule(module) && module.getAssigneeUserId() == null
        && quotationRole() && canCoordinateTask(task) && unassignedForLocalEntry(task);
  }

  public boolean canSubmitUnassignedProductFees(QuoteTechTask task, Collection<QuoteTechModule> modules) {
    var required = modules.stream().filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag())).toList();
    return required.size() == 1 && canFillUnassignedProductFee(task, required.getFirst())
        && canEditModule(task, required.getFirst());
  }

  private boolean unassignedForLocalEntry(QuoteTechTask task) {
    return userId != null && !oaSession() && canAccessTask(task)
        && Integer.valueOf(1).equals(task.getActiveFlag())
        && "UNASSIGNED".equals(task.getTaskStatus()) && task.getAssigneeUserId() == null
        && task.getOaFlowId() == null && task.getOaDispatchMessageId() == null
        && (task.getOaAssignmentVersion() == null || task.getOaAssignmentVersion() == 0)
        && task.getExternalTaskId() == null && task.getExternalTaskStatus() == null;
  }

  /** 管理员保存到原办理人的开放草稿；OA 办理人和已冻结的范围由流程单独控制。 */
  public boolean canEditModule(QuoteTechTask task, QuoteTechModule module) {
    boolean feeEntry = canFillUnassignedProductFee(task, module);
    boolean unassigned = canFillUnassigned(task) || feeEntry;
    boolean adminDraft = admin() && task != null && module != null && module.getAssigneeUserId() != null
        && "PUBLISHED".equals(task.getExternalTaskStatus())
        && Set.of("IN_PROGRESS", "PARTIALLY_RETURNED", "PENDING").contains(task.getTaskStatus());
    boolean addition = canCompleteAdminSupplement(task);
    if (userId == null || canViewSupplementOverview() && !unassigned && !adminDraft && !addition) return false;
    if (task == null || module == null || Integer.valueOf(0).equals(module.getOaEditAllowed())
        || (!canEdit() && !feeEntry) || !canAccessTask(task)
        || !Integer.valueOf(1).equals(task.getActiveFlag())
        || !Integer.valueOf(1).equals(module.getRequiredFlag())
        || "CANCELLED".equals(task.getTaskStatus())
        || !Set.of("PENDING", "EDITING", "READY", "RETURNED").contains(module.getModuleStatus())
        || (task.getOaAssignmentVersion() != null && task.getOaAssignmentVersion() > 0
            && !"PUBLISHED".equals(task.getExternalTaskStatus()))) return false;
    if (TechnicalAdminSupplement.open(task)) {
      return addition && module.getAssigneeUserId() == null && !"RETURNED".equals(module.getModuleStatus());
    }
    Long owner = module.getAssigneeUserId() == null ? task.getAssigneeUserId() : module.getAssigneeUserId();
    return adminDraft || (unassigned ? owner == null : Objects.equals(owner, userId));
  }

  /** 管理员可在办理中的技术任务试填，复用表单的来源检查。 */
  public boolean canTryAssignedModule(QuoteTechTask task, QuoteTechModule module) {
    return admin() && userId != null && canAccessTask(task) && Integer.valueOf(1).equals(task.getActiveFlag())
        && Set.of("IN_PROGRESS", "PARTIALLY_RETURNED", "PENDING").contains(task.getTaskStatus())
        && "PUBLISHED".equals(task.getExternalTaskStatus()) && module != null
        && Set.of("PENDING", "EDITING", "READY", "RETURNED", "NOT_REQUIRED").contains(module.getModuleStatus())
        && Set.of("PROFILE", "AUXILIARY", "SOLDER", "PACKAGE", "NET_LOSS", "PRICE").contains(module.getModuleType());
  }

  /** A newly discovered input keeps this product's original owner and OA authorization. */
  public boolean canPreviewModule(QuoteTechTask task,QuoteTechModule module) {
    if(canEditModule(task,module) || canTryAssignedModule(task,module)) return true;
    if(task==null || module==null || !Integer.valueOf(0).equals(module.getRequiredFlag())
        || !Set.of("NOT_REQUIRED","PENDING").contains(module.getModuleStatus())
        || TechnicalDataSubmissionState.submitted(task.getTaskStatus())) return false;
    var discovered=new QuoteTechModule();
    org.springframework.beans.BeanUtils.copyProperties(module,discovered);
    discovered.setRequiredFlag(1);discovered.setModuleStatus("PENDING");
    return canEditModule(task,discovered);
  }

  public List<String> assignedModules(QuoteTechTask task, Collection<QuoteTechModule> modules) {
    if (userId == null) return List.of();
    if (!admin() && quotationRole()) return modules.stream()
        .filter(module -> canFillUnassignedProductFee(task, module) && canEditModule(task, module))
        .map(QuoteTechModule::getModuleType).toList();
    if (canFillUnassigned(task) || admin() && !oaSession()) return modules.stream().filter(module -> canEditModule(task, module))
        .map(QuoteTechModule::getModuleType).toList();
    return modules.stream().filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag())
        && (module.getAssigneeUserId() != null || task.getOaAssignmentVersion() == null || task.getOaAssignmentVersion() == 0)
        && Objects.equals(module.getAssigneeUserId() == null ? task.getAssigneeUserId() : module.getAssigneeUserId(), userId))
        .map(QuoteTechModule::getModuleType).toList();
  }

  public boolean oaSession() {
    return scopedFormId != null;
  }

  public boolean canPublish() {
    return canViewSupplementOverview();
  }

  public boolean canEdit() {
    return userId != null && (admin() || !quotationRole() && hasDirect("technical:data:task:edit"));
  }

  private Set<String> normalizedAuthorities() {
    return authorities.stream()
        .filter(value -> value != null)
        .map(value -> value.toLowerCase(Locale.ROOT))
        .collect(Collectors.toUnmodifiableSet());
  }
}
