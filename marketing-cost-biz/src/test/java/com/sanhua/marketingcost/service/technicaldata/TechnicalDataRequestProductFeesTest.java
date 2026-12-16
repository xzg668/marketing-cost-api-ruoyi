package com.sanhua.marketingcost.service.technicaldata;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import java.util.List;
import java.util.Optional;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.service.jjb.JjbVersionAccess;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

class TechnicalDataRequestProductFeesTest {
  final TechnicalDataTaskRepository repository = mock(TechnicalDataTaskRepository.class);
  final TechnicalDataQuoteSourceReader reader = mock(TechnicalDataQuoteSourceReader.class);
  final TechnicalDataSourceSnapshotFactory snapshots = mock(TechnicalDataSourceSnapshotFactory.class);
  final TechnicalDataRequirementRefreshService refresh = mock(TechnicalDataRequirementRefreshService.class);
  final TechnicalDataTaskApplicationServiceImpl service = new TechnicalDataTaskApplicationServiceImpl(
      repository, null, snapshots, mock(PlatformTransactionManager.class), reader, null, null, null, null,
      refresh, null, null, null, null, null);
  final String month = "2026-12";
  final TechnicalDataActor actor = new TechnicalDataActor(9L,"报价员",java.util.Set.of("ROLE_bu_staff","ingest:quote:cost-run:execute"));
  final OaForm form = new OaForm();
  final OaFormItem item = new OaFormItem();
  final QuoteCostRunVersion version = new QuoteCostRunVersion();
  final JjbVersionAccess.Owned owned = new JjbVersionAccess.Owned(version, form, item, "COMMERCIAL");
  final TechnicalDataProductSource product = new TechnicalDataProductSource(16L,"OA",492L,null,1,"P","产品",null,null,null,false,null,null,null,"COMMERCIAL",null,null);
  final QuoteTechTask task = new QuoteTechTask();
  TechnicalDataRequestProductFeesTest() {
    form.setId(16L);form.setOaNo("OA");item.setId(492L);item.setOaFormId(16L);version.setPricingMonth(month);
    var modules=TechnicalDataModuleType.orderedCodes().stream().map(code->new TechnicalDataModuleRequirement(code,false,
        "U9_ORIGINAL_AVAILABLE","U9",TechnicalDataAvailability.AVAILABLE,null,null)).toList();
    var checked = new TechnicalDataSourceCheckResponse(492L,month,"before",null,modules,null,List.of());
    var workspaces=mock(com.sanhua.marketingcost.service.QuoteCostingWorkspaceService.class);
    org.springframework.test.util.ReflectionTestUtils.setField(service,"workspaces",workspaces);
    var workspace=new QuoteCostingWorkspace();workspace.setOaNo("OA");workspace.setBusinessUnitType("COMMERCIAL");workspace.setLockVersion(0);
    when(workspaces.lockOrCreate("OA",492L,null,month,"COMMERCIAL")).thenReturn(workspace);
    when(reader.check(form,item,month,workspace)).thenReturn(new TechnicalDataQuoteSourceReader.Source(product,List.of(),checked));
    when(reader.recheck(492L,month)).thenReturn(new TechnicalDataSourceCheckResponse(492L,month,"after",null,List.of(new TechnicalDataModuleRequirement("PROFILE",true,
        "JJB_PRODUCT_FEES_REQUESTED","费用",TechnicalDataAvailability.MISSING,"JJB_PRODUCT_FEES:492:2026-12",null)), null,List.of()));
    when(snapshots.create(product)).thenReturn(new TechnicalDataSourceSnapshotFactory.Snapshot("{}","fixture"));
    when(repository.upsertActiveTask(any())).thenAnswer(i->{QuoteTechTask x=i.getArgument(0);x.setId(3L);return x;});
    when(repository.upsertActiveProduct(any())).thenAnswer(i->{QuoteTechProduct x=i.getArgument(0);x.setId(4L);return x;});
  }
  @Test void createsNineModulesAndRequestsOnlyProfile() {
    service.requestProductFees(owned,month,actor);
    verify(repository,times(9)).upsertModule(any());
    verify(repository).upsertModule(argThat(m->"PROFILE".equals(m.getModuleType()) &&
        "JJB_PRODUCT_FEES:492:2026-12".equals(m.getSourceReference()) && m.getRequiredFlag()==1));
  }
  @Test void wrongScopeCannotInitializeWorkspace() {
    var outside = new TechnicalDataActor(9L,"报价员",java.util.Set.of("ingest:quote:cost-run:execute"),99L);
    assertThrows(TechnicalDataTaskException.class,()->service.requestProductFees(owned,month,outside));
    verifyNoInteractions(reader,repository);
  }
  @Test void differentVersionMonthCannotCreateATask() {
    assertThrows(TechnicalDataTaskException.class, () -> service.requestProductFees(owned,"2026-11",actor));
    verifyNoInteractions(reader,repository);
  }
  @Test void sharedEffectiveSourceCannotCreateASecondSharedOrLocalProfile() {
    var shared = new TechnicalDataModuleRequirement("PROFILE", false, "SHARED_MODULE_SUBMITTED", "原单已提交",
        TechnicalDataAvailability.AVAILABLE, "TECH_SHARED:9", null);
    when(reader.check(eq(form),eq(item),eq(month),any())).thenReturn(new TechnicalDataQuoteSourceReader.Source(
        product,List.of(),new TechnicalDataSourceCheckResponse(492L,month,"shared",null,List.of(shared),null,List.of())));
    assertThrows(TechnicalDataTaskException.class, () -> service.requestProductFees(owned,month,actor));
    verifyNoInteractions(repository,refresh);
  }

  @Test void alreadySubmittedOrdinaryProfileCannotBeConvertedViaWriteEndpoint() {
    task.setId(3L); task.setOaFormId(16L); task.setOaFormItemId(492L); task.setBusinessUnitType("COMMERCIAL");
    task.setTaskStatus("SUBMITTED");
    when(repository.lockActiveTask(492L,month)).thenReturn(Optional.of(task));
    var row = new QuoteTechProduct(); row.setId(4L); row.setOaFormItemId(492L); row.setAccountingMonth(month);
    var profile = new QuoteTechModule(); profile.setModuleType("PROFILE"); profile.setRequiredFlag(1);
    profile.setCurrentVersionId(90L); profile.setModuleStatus("SUBMITTED");
    when(repository.findProducts(3L)).thenReturn(List.of(row)); when(repository.findModules(4L)).thenReturn(List.of(profile));
    assertThrows(TechnicalDataTaskException.class, () -> service.requestProductFees(owned,month,actor));
    verifyNoInteractions(refresh);
    verify(reader,never()).recheck(anyLong(),anyString());
  }

  @Test void retryReusesActiveProfile() {
    task.setId(3L);task.setOaFormId(16L);task.setOaFormItemId(492L);task.setBusinessUnitType("COMMERCIAL");
    when(repository.lockActiveTask(492L,month)).thenReturn(Optional.of(task));
    var row=new QuoteTechProduct();row.setId(4L);row.setOaFormItemId(492L);row.setAccountingMonth(month);
    var profile=new QuoteTechModule();profile.setModuleType("PROFILE");profile.setRequiredFlag(1);profile.setRequirementReasonCode(TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES);
    when(repository.findProducts(3L)).thenReturn(List.of(row));when(repository.findModules(4L)).thenReturn(List.of(profile));
    service.requestProductFees(owned,month,actor);
    verify(repository,never()).upsertActiveTask(any()); verifyNoInteractions(refresh);
  }
}
