package com.sanhua.marketingcost.service.technicaldata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.service.jjb.JjbVersionAccess;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class JjbProductFeeEntryTest {
  private final JjbProductFeeScope scope = mock(JjbProductFeeScope.class);
  private final QuoteTechnicalDataRepository records = mock(QuoteTechnicalDataRepository.class);
  private final TechnicalDataTaskRepository tasks = mock(TechnicalDataTaskRepository.class);
  private final TechnicalDataCostingSources sources = mock(TechnicalDataCostingSources.class);
  private final TechnicalDataTaskApplicationService application = mock(TechnicalDataTaskApplicationService.class);
  private final TechnicalDataAdminDirectSave directSave = mock(TechnicalDataAdminDirectSave.class);
  private final JjbProductFeeEntry entry = new JjbProductFeeEntry(scope, records, tasks, application, sources, directSave);
  private final QuoteTechTask task = new QuoteTechTask();
  private final QuoteTechProduct product = new QuoteTechProduct();
  private final QuoteTechModule profile = new QuoteTechModule();
  private final TechnicalDataActor quoter = new TechnicalDataActor(6L, "报价员",
      Set.of("ROLE_bu_staff", "ingest:quote:cost-run:execute", "technical:data:task:edit"));
  private final TechnicalDataActor technician = new TechnicalDataActor(7L, "技术员", Set.of("technical:data:task:edit"));

  @BeforeEach void setup() {
    var login = new UsernamePasswordAuthenticationToken("staff", null, List.of());
    login.setDetails(Map.of("businessUnitType","COMMERCIAL"));
    SecurityContextHolder.getContext().setAuthentication(login);
    var form = new OaForm(); form.setId(90L);
    var item = new OaFormItem(); item.setId(492L);
    var owned = new JjbVersionAccess.Owned(new QuoteCostRunVersion(), form, item, "COMMERCIAL");
    when(scope.read(eq("OA"), eq(492L), eq("2026-12"), eq(830L), anyBoolean())).thenReturn(new JjbProductFeeScope.Result(owned, null));
    task.setId(2L); task.setOaFormId(90L); task.setOaFormItemId(492L); task.setBusinessUnitType("COMMERCIAL");
    task.setAccountingMonth("2026-12"); task.setTaskStatus("UNASSIGNED"); task.setActiveFlag(1);
    product.setId(3L); product.setTaskId(2L); product.setContentSchemaVersion(2);
    profile.setModuleType("PROFILE"); profile.setRequiredFlag(0); profile.setModuleStatus("NOT_REQUIRED");
    when(records.findActiveProduct(492L, "2026-12")).thenReturn(Optional.of(product));
    when(records.findTask(2L)).thenReturn(Optional.of(task));
    when(tasks.findModules(3L)).thenReturn(List.of(profile));
    fact(TechnicalDataAvailability.AVAILABLE,"U9_ORIGINAL_AVAILABLE");
  }

  @AfterEach void cleanup() { SecurityContextHolder.clearContext(); }

  private void fact(TechnicalDataAvailability availability, String reason) {
    when(sources.previewFeeProfile(492L, "2026-12")).thenReturn(new TechnicalDataSourceFact(
        TechnicalDataModuleType.PROFILE, availability, reason, "资料来源", null, LocalDateTime.now()));
  }

  private JjbProductFeeEntry.Entry read(TechnicalDataActor actor) {
    return entry.read("OA",492L,"2026-12",830L,actor);
  }

  @Test void submittedOrdinaryProfileIsVisibleAndNeverReportedAsEffectiveFees() {
    task.setTaskStatus("SUBMITTED"); product.setEffectiveVersionId(9L);
    product.setProductStatus("SUBMITTED"); profile.setRequiredFlag(1);
    profile.setModuleStatus("SUBMITTED"); profile.setCurrentVersionId(9L);
    var result = read(quoter);
    assertEquals(JjbProductFeeEntry.Action.VIEW,result.action());
    assertTrue(result.reason().contains("原技术任务")); assertEquals(2L,result.taskId());
    assertEquals(result,entry.request("OA",492L,"2026-12",830L,quoter));
    verifyNoInteractions(application);
  }

  @Test void completedDirectTaskCannotBeReopenedForAFormerlyUnusedModule() {
    task.setSourceSystem("QUOTE_ADMIN_DIRECT"); task.setTaskStatus("SUBMITTED");
    var result = read(quoter);
    assertEquals(JjbProductFeeEntry.Action.VIEW,result.action());
    assertTrue(result.reason().contains("不能追加"));
  }

  @Test void unusedModuleCanBeAppendedAfterOtherOaModulesWereSubmitted() {
    task.setTaskStatus("SUBMITTED"); task.setOaAssignmentVersion(2);
    task.setExternalTaskStatus("PUBLISHED");
    assertEquals(JjbProductFeeEntry.Action.REQUEST,read(quoter).action());
    task.setExternalTaskStatus("QUEUED");
    assertEquals(JjbProductFeeEntry.Action.VIEW,read(quoter).action());
  }

  @Test void currentPublicSourceCanReplaceOnlyAnUntouchedOrdinaryRequirement() {
    profile.setModuleStatus("PENDING"); profile.setRequiredFlag(1);
    assertEquals(JjbProductFeeEntry.Action.REQUEST,read(quoter).action());
    fact(TechnicalDataAvailability.MISSING,"U9_ORIGINAL_NOT_FOUND");
    assertEquals(JjbProductFeeEntry.Action.VIEW,read(quoter).action());
    profile.setAssigneeUserId(7L);
    assertEquals(JjbProductFeeEntry.Action.VIEW,read(technician).action());
  }

  @Test void scopedAssignmentAndAggregateSubmissionDetermineEditAndEffective() {
    String marker = TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES;
    profile.setRequirementReasonCode(marker); profile.setRequiredFlag(1); profile.setModuleStatus("PENDING");
    task.setTaskStatus("PENDING"); task.setOaAssignmentVersion(1); task.setExternalTaskStatus("PUBLISHED");
    profile.setAssigneeUserId(7L); profile.setOaEditAllowed(1); fact(TechnicalDataAvailability.MISSING,marker);
    assertEquals(JjbProductFeeEntry.Action.EDIT,read(technician).action());
    assertEquals(JjbProductFeeEntry.Action.VIEW,read(quoter).action());
    fact(TechnicalDataAvailability.AVAILABLE, "U9_ORIGINAL_AVAILABLE");
    assertEquals(JjbProductFeeEntry.Action.EDIT,read(technician).action());
    profile.setModuleStatus("SUBMITTED"); profile.setCurrentVersionId(8L); product.setEffectiveVersionId(9L);
    product.setProductStatus("SUBMITTED");
    assertEquals(JjbProductFeeEntry.Action.VIEW,read(quoter).action());
    task.setTaskStatus("SUBMITTED");
    assertEquals(JjbProductFeeEntry.Action.EFFECTIVE,read(quoter).action());
    fact(TechnicalDataAvailability.MISSING, "U9_ORIGINAL_NOT_FOUND");
    assertEquals(JjbProductFeeEntry.Action.VIEW,read(quoter).action());
  }

  @Test void noTaskRequiresPublicProfileAndCoordinator() {
    when(records.findActiveProduct(492L,"2026-12")).thenReturn(Optional.empty());
    assertEquals(JjbProductFeeEntry.Action.REQUEST,read(quoter).action());
    assertFalse(read(technician).available());
    fact(TechnicalDataAvailability.MISSING,"U9_ORIGINAL_NOT_FOUND");
    assertFalse(read(quoter).available());
  }

  @Test void quoteProcessorCanFillAndSubmitTheUnassignedFeeOnlyTask() {
    profile.setRequirementReasonCode(TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES);
    profile.setRequiredFlag(1);
    profile.setModuleStatus("PENDING");
    var result = read(quoter);
    assertEquals(JjbProductFeeEntry.Action.EDIT, result.action());
    assertTrue(result.adminDirect());
    assertEquals(List.of("PROFILE"), quoter.assignedModules(task, List.of(profile)));
    assertFalse(quoter.canFillUnassigned(task));
    var command = new TechnicalDataAdminDirectSave.Request(4);
    entry.submit("OA", 492L, "2026-12", 830L, command, quoter);
    verify(directSave).saveProductFees(2L, 3L, command, quoter);
    verify(scope).read("OA", 492L, "2026-12", 830L, true);

    var toolingTaskWithOtherWork = new QuoteTechModule();
    toolingTaskWithOtherWork.setModuleType("PACKAGE");
    toolingTaskWithOtherWork.setRequiredFlag(1);
    toolingTaskWithOtherWork.setModuleStatus("PENDING");
    when(tasks.findModules(3L)).thenReturn(List.of(profile, toolingTaskWithOtherWork));
    assertEquals(JjbProductFeeEntry.Action.DISPATCH, read(quoter).action());
    assertThrows(AccessDeniedException.class, () -> entry.submit("OA", 492L, "2026-12", 830L, command, quoter));
    assertThrows(AccessDeniedException.class, () -> entry.submit("OA", 492L, "2026-12", 830L, command, technician));
    verifyNoMoreInteractions(directSave);
  }
}
