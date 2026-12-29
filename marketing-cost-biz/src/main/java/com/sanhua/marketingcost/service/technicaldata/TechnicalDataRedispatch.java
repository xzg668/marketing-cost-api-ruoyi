package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 只交接原产品的整份开放待办。工作台和锁内分派使用相同的原接收记录。 */
final class TechnicalDataRedispatch {
  private TechnicalDataRedispatch() {}

  static Long openRecipient(QuoteTechTask task, QuoteTechProduct product, List<QuoteTechModule> modules,
      List<Recipient> people) {
    if (!"PUBLISHED".equals(task.getExternalTaskStatus()) || task.getOaFlowId() == null
        || !Set.of("PENDING", "IN_PROGRESS").contains(task.getTaskStatus())
        || "QUOTE_ADMIN_DIRECT".equals(task.getSourceSystem()) || people.size() != 1
        || product.getLatestSubmittedVersionId() != null || product.getEffectiveVersionId() != null) return null;
    var owner = people.getFirst();
    if (!"OPEN".equals(owner.todoStatus()) || !"CONFIRMED".equals(owner.dispatchStatus())
        || owner.latestSubmissionId() != null || owner.revisionModules() != null
        || !Objects.equals(task.getAssigneeUserId(), owner.userId()) || owner.modules().isEmpty()) return null;
    var remaining = new HashSet<>(owner.modules());
    for (var module : modules) {
      if (!Integer.valueOf(1).equals(module.getRequiredFlag())) continue;
      if (!Objects.equals(module.getAssigneeUserId(), owner.userId())
          || !Set.of("PENDING", "EDITING", "READY").contains(module.getModuleStatus())
          || !remaining.remove(module.getModuleType())) return null;
    }
    return remaining.isEmpty() ? owner.id() : null;
  }
}
