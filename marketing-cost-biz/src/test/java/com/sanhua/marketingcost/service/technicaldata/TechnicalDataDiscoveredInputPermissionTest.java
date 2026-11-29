package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import com.sanhua.marketingcost.entity.*;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TechnicalDataDiscoveredInputPermissionTest {
  QuoteTechTask task() {
    var task=new QuoteTechTask();task.setOaFormId(1L);task.setActiveFlag(1);task.setTaskStatus("EDITING");task.setAssigneeUserId(10L);
    return task;
  }
  QuoteTechModule module() {
    var module=new QuoteTechModule();module.setModuleType("PRICE");module.setRequiredFlag(0);module.setModuleStatus("NOT_REQUIRED");
    return module;
  }
  final TechnicalDataActor actor=new TechnicalDataActor(10L,"技术",Set.of("technical:data:task:edit"));
  @Test void discoversOnlyAnEditableUnassignedModuleWithinOriginalProductOwnership() {
    var task=task();var module=module();
    assertThat(actor.canPreviewModule(task,module)).isTrue();
    assertThat(module.getRequiredFlag()).isZero();assertThat(module.getModuleStatus()).isEqualTo("NOT_REQUIRED");
    module.setModuleStatus("PENDING");assertThat(actor.canPreviewModule(task,module)).isTrue();
    module.setAssigneeUserId(11L);assertThat(actor.canPreviewModule(task,module)).isFalse();
    module.setAssigneeUserId(null);module.setOaEditAllowed(0);assertThat(actor.canPreviewModule(task,module)).isFalse();
  }
  @Test void submittedScopeInactiveProductsAndReadOnlyActorsRemainProtected() {
    var task=task();var module=module();
    task.setTaskStatus("SUBMITTED");assertThat(actor.canPreviewModule(task,module)).isFalse();
    task.setTaskStatus("EDITING");module.setModuleStatus("FROZEN");assertThat(actor.canPreviewModule(task,module)).isFalse();
    module.setModuleStatus("NOT_REQUIRED");task.setActiveFlag(0);assertThat(actor.canPreviewModule(task,module)).isFalse();
    task.setActiveFlag(1);
    var finance=new TechnicalDataActor(10L,"财务",Set.of("ingest:quote:cost-run:execute"));
    assertThat(finance.canPreviewModule(task,module)).isFalse();
  }
}
