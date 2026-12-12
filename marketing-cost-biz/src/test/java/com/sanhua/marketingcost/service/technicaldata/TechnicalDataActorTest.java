package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Set;
import java.util.List;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.entity.QuoteTechModule;
import org.junit.jupiter.api.Test;

class TechnicalDataActorTest {
  @Test void quotationRolesMayCoordinateButCannotFillEvenWithWildcardOrAnEditPermission() {
    var task = new QuoteTechTask();
    task.setActiveFlag(1);
    task.setTaskStatus("UNASSIGNED");
    var salary = new QuoteTechModule();
    salary.setModuleType("SALARY");
    salary.setRequiredFlag(1);
    salary.setModuleStatus("PENDING");
    for (var role : List.of("ROLE_bu_staff", "ROLE_bu_director")) {
      var actor = new TechnicalDataActor(85L, "报价用户", Set.of(role, "*:*:*",
          "technical:data:admin:operate", "technical:data:task:edit"));
      assertThat(actor.canPublish()).isTrue();
      assertThat(actor.admin()).isFalse();
      assertThat(actor.canFillUnassigned(task)).isFalse();
      assertThat(actor.canEditModule(task, salary)).isFalse();
      assertThat(actor.canEdit()).isFalse();
    }
  }

  @Test void adminCanMaintainAssignedModulesButCannotEditFrozenData() {
    var admin = admin();
    var task = new QuoteTechTask(); task.setTaskStatus("PENDING"); task.setActiveFlag(1); task.setAssigneeUserId(101L);
    task.setOaAssignmentVersion(1); task.setExternalTaskStatus("PUBLISHED");
    var salary = new QuoteTechModule(); salary.setModuleType("SALARY"); salary.setRequiredFlag(1);
    salary.setModuleStatus("PENDING"); salary.setAssigneeUserId(101L); salary.setOaEditAllowed(1);
    assertThat(admin.canEditModule(task, salary)).isTrue();
    assertThat(admin.assignedModules(task, List.of(salary))).containsExactly("SALARY");
    assertThat(actor("ingest:quote:cost-run:execute").canEditModule(task, salary)).isFalse();
    salary.setModuleStatus("FROZEN"); assertThat(admin.canEditModule(task, salary)).isFalse();
    salary.setModuleStatus("SUBMITTED"); assertThat(admin.canEditModule(task, salary)).isFalse();
    salary.setModuleStatus("RETURNED"); assertThat(admin.canEditModule(task, salary)).isTrue();
    salary.setModuleType("MANUFACTURING"); assertThat(admin.canEditModule(task, salary)).isTrue();
  }
  @Test void adminAndTechnicianEditTheSameOpenModules() {
    var task = new QuoteTechTask();
    task.setActiveFlag(1); task.setTaskStatus("IN_PROGRESS"); task.setExternalTaskStatus("PUBLISHED");
    task.setAssigneeUserId(101L); task.setOaAssignmentVersion(1);
    var module = new QuoteTechModule();
    module.setModuleStatus("RETURNED"); module.setRequiredFlag(1); module.setAssigneeUserId(101L);
    for (String type : List.of("PROFILE", "PACKAGE", "AUXILIARY", "SOLDER", "NET_LOSS", "PRICE")) {
      module.setModuleType(type);
      assertThat(admin().canTryAssignedModule(task, module)).isTrue();
      assertThat(admin().canEditModule(task, module)).isTrue();
      assertThat(actor("ingest:quote:cost-run:execute").canTryAssignedModule(task, module)).isFalse();
    }
    module.setModuleStatus("FROZEN");
    assertThat(admin().canTryAssignedModule(task, module)).isFalse();
    module.setModuleStatus("NOT_REQUIRED"); task.setExternalTaskStatus("SYNC_FAILED");
    assertThat(admin().canTryAssignedModule(task, module)).isFalse();
  }

  @Test void adminUsesTheSameAssignmentAndStateGuardsAsTheTechnician() {
    var admin = admin();
    var technician = new TechnicalDataActor(101L, "技术员", Set.of("technical:data:task:edit"));
    var task = new QuoteTechTask();
    task.setActiveFlag(1); task.setTaskStatus("IN_PROGRESS"); task.setExternalTaskStatus("PUBLISHED");
    task.setAssigneeUserId(101L); task.setOaAssignmentVersion(1);
    var auxiliary = new QuoteTechModule();
    auxiliary.setModuleType("AUXILIARY"); auxiliary.setModuleStatus("PENDING");
    auxiliary.setRequiredFlag(1); auxiliary.setOaEditAllowed(1); auxiliary.setAssigneeUserId(101L);
    auxiliary.setSourceAvailability("MISSING");
    assertThat(admin.canEditModule(task, auxiliary)).isTrue();
    assertThat(technician.canEditModule(task, auxiliary)).isTrue();
    assertThat(admin.canFillUnassigned(task)).isFalse();
    assertThat(actor("ingest:quote:cost-run:execute").canEditModule(task, auxiliary)).isFalse();
    auxiliary.setSourceAvailability("AVAILABLE");
    assertThat(admin.canEditModule(task, auxiliary)).isEqualTo(technician.canEditModule(task, auxiliary));
    auxiliary.setSourceAvailability("MISSING"); auxiliary.setModuleStatus("FROZEN");
    assertThat(admin.canEditModule(task, auxiliary)).isFalse();
    auxiliary.setModuleStatus("PENDING"); auxiliary.setOaEditAllowed(0);
    assertThat(admin.canEditModule(task, auxiliary)).isFalse();
    auxiliary.setOaEditAllowed(1); auxiliary.setAssigneeUserId(null);
    assertThat(admin.canEditModule(task, auxiliary)).isFalse();
  }

  @Test void adminCanOnlyEditUnassignedProductsWithoutAnyOaDispatch() {
    var admin = admin();
    var task = new QuoteTechTask(); task.setTaskStatus("UNASSIGNED"); task.setActiveFlag(1);
    var module = new QuoteTechModule(); module.setModuleType("MANUFACTURING");
    module.setRequiredFlag(1); module.setModuleStatus("PENDING");
    assertThat(admin.canEditModule(task, module)).isTrue();
    assertThat(actor("ingest:quote:cost-run:execute").canEditModule(task, module)).isFalse();
    assertThat(new TechnicalDataActor(1L, "OA", Set.of("*:*:*"), 1L).canEditModule(task, module)).isFalse();
    task.setAssigneeUserId(101L);
    assertThat(admin.canEditModule(task, module)).isFalse();
    task.setAssigneeUserId(null); task.setOaAssignmentVersion(1);
    assertThat(admin.canEditModule(task, module)).isFalse();
    task.setOaAssignmentVersion(0); task.setExternalTaskStatus("SYNC_FAILED");
    assertThat(admin.canEditModule(task, module)).isFalse();
    task.setExternalTaskStatus(null); module.setModuleStatus("SUBMITTED");
    assertThat(admin.canEditModule(task, module)).isFalse();
  }
  @Test void newGapIsNotImplicitlyAssignedToPreviousTechnicianBeforeOaAcceptsDispatch() {
    var tech=new TechnicalDataActor(101L,"技术员",Set.of("technical:data:task:edit"));
    var task=new QuoteTechTask(); task.setAssigneeUserId(101L); task.setOaAssignmentVersion(1);
    task.setExternalTaskStatus("PUBLISHED"); task.setActiveFlag(1); task.setTaskStatus("PENDING");
    var salary=new QuoteTechModule(); salary.setModuleType("SALARY"); salary.setRequiredFlag(1);
    salary.setAssigneeUserId(101L); salary.setModuleStatus("SUBMITTED");
    var price=new QuoteTechModule(); price.setModuleType("PRICE"); price.setRequiredFlag(1);
    price.setOaEditAllowed(0); price.setModuleStatus("PENDING");
    assertThat(tech.assignedModules(task,List.of(salary,price))).containsExactly("SALARY");
    assertThat(tech.canEditModule(task,price)).isFalse();
    price.setAssigneeUserId(101L); price.setOaEditAllowed(1);
    assertThat(tech.assignedModules(task,List.of(salary,price))).containsExactly("SALARY","PRICE");
    assertThat(tech.canEditModule(task,price)).isTrue();
    assertThat(tech.canEditModule(task,salary)).isFalse();
  }
  @Test
  void oaApprovalPermissionDoesNotGrantLocalTaskAccess() {
    TechnicalDataActor technician = actor("technical:data:task:list");
    TechnicalDataActor approver = actor("technical:data:oa:approve");
    TechnicalDataActor publisher = actor("ingest:quote:cost-run:execute");
    TechnicalDataActor admin = admin();

    assertThat(technician.canReadTasks()).isTrue();
    assertThat(technician.technician()).isTrue();
    assertThat(approver.canReadTasks()).isFalse();
    assertThat(approver.technician()).isFalse();
    assertThat(approver.has("technical:data:oa:approve")).isTrue();
    assertThat(publisher.canPublish()).isTrue();
    assertThat(admin.admin()).isTrue();
    assertThat(admin.canReadTasks()).isTrue();
    assertThat(admin.hasDirect("technical:data:oa:approve")).isFalse();
  }

  @Test void emergencyEntryUsesTheAuthenticatedAccountAndRole() {
    assertThat(admin().admin()).isTrue();
    assertThat(new TechnicalDataActor(85L, "admin", Set.of("ROLE_admin"), null, "other").admin()).isFalse();
    assertThat(new TechnicalDataActor(1L, "管理员", Set.of("*:*:*"), null, "admin").admin()).isFalse();
    assertThat(new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin"), 41L, "admin").admin()).isFalse();
    assertThat(actor("technical:data:admin:operate").admin()).isFalse();
  }

  @Test void assignedDirectSubmissionRequiresLocalModeAndTheAdminAccount() {
    var task = new QuoteTechTask();
    task.setActiveFlag(1);
    task.setTaskStatus("IN_PROGRESS");
    task.setExternalTaskStatus("PUBLISHED");
    task.setAssigneeUserId(101L);
    var localAdmin = new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin"), null, "admin", true);
    var localTechnician = new TechnicalDataActor(101L, "技术员", Set.of("technical:data:task:edit"), null, "tech", true);
    assertThat(localAdmin.canSubmitAssignedDirect(task)).isTrue();
    assertThat(admin().canSubmitAssignedDirect(task)).isFalse();
    assertThat(localTechnician.canSubmitAssignedDirect(task)).isFalse();
    task.setTaskStatus("SUBMITTED");
    assertThat(localAdmin.canSubmitAssignedDirect(task)).isFalse();
  }

  private TechnicalDataActor admin() {
    return new TechnicalDataActor(1L, "管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
  }

  private TechnicalDataActor actor(String authority) {
    return new TechnicalDataActor(1L, "用户", Set.of(authority));
  }
}
