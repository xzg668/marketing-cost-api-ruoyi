package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import com.sanhua.marketingcost.mapper.QuoteTechModuleMapper;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** 图库已取齐时，首次更正才把制造件加入当前产品的办理和送审范围。 */
record TechnicalMakePartCorrection(Long ownerId, String ownerName, Recipient recipient) {
  static final String CORRECTION = "MANUFACTURING_USAGE_CORRECTION";
  static TechnicalMakePartCorrection forTask(QuoteTechTask task, List<QuoteTechModule> modules,
      List<Recipient> people, TechnicalDataActor actor) {
    var make = modules.stream().filter(row -> "MANUFACTURING".equals(row.getModuleType())).findFirst().orElse(null);
    if (make == null || !Integer.valueOf(0).equals(make.getRequiredFlag())
        || !"NOT_REQUIRED".equals(make.getModuleStatus()) || make.getCurrentVersionId() != null
        || !"MANUFACTURING_SOURCE_AVAILABLE".equals(make.getRequirementReasonCode())
        || Integer.valueOf(0).equals(make.getOaEditAllowed()) || !actor.canEdit()
        || modules.stream().noneMatch(row -> actor.canEditModule(task, row))) return null;
    if (actor.canFillUnassigned(task)) return new TechnicalMakePartCorrection(null, null, null);
    if (!Set.of("PENDING", "IN_PROGRESS", "PARTIALLY_RETURNED", "RETURNED").contains(task.getTaskStatus())) return null;
    if (task.getOaAssignmentVersion() == null || task.getOaAssignmentVersion() == 0) {
      var owner = task.getAssigneeUserId();
      return owner != null && (owner.equals(actor.userId()) || actor.admin())
          ? new TechnicalMakePartCorrection(owner, task.getAssigneeName(), null) : null;
    }
    if (!"PUBLISHED".equals(task.getExternalTaskStatus())) return null;
    // 整款由原办理人处理。旧版多人分工只允许已经负责 BOM 的办理人。
    var owners = people.size() == 1 ? people : people.stream()
        .filter(p -> p.processingModules().contains("DRAWING_BOM")).toList();
    if (owners.size() != 1) return null;
    var owner = owners.getFirst();
    if (!"CONFIRMED".equals(owner.dispatchStatus()) || !"OPEN".equals(owner.todoStatus())
        || owner.latestSubmissionId() == null && owner.revisionModules() != null
        || !actor.admin() && !Objects.equals(owner.userId(), actor.userId())
        || make.getAssigneeUserId() != null && !make.getAssigneeUserId().equals(owner.userId())) return null;
    return new TechnicalMakePartCorrection(owner.userId(), owner.name(), owner);
  }

  void include(QuoteTechTask task, QuoteTechModule module, String fingerprint, LocalDateTime now,
      QuoteTechModuleMapper modules, TechnicalDataOaRecipientRepository recipients) {
    var correction = new TechnicalDataModuleRequirement("MANUFACTURING", true, CORRECTION,
        "本产品已更正自制件用料，随本轮技术资料提交", TechnicalDataAvailability.MISSING, fingerprint, now);
    if (modules.refreshRequirement(module.getId(), module.getRowVersion(), correction, "PENDING") != 1)
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "制造件办理范围已变化，请刷新后重试");
    var types = List.of("MANUFACTURING");
    if (recipient != null) {
      if (recipient.latestSubmissionId() == null) recipients.extendOpenScope(task.getId(), ownerId, types);
      else recipients.extendReturnedScope(recipient, recipient.processingModules(), types);
    }
    if (ownerId != null) recipients.assignModules(task.getId(), Map.of(ownerId, types), Map.of(ownerId, ownerName));
  }
}
