package com.sanhua.marketingcost.integration.oa;

import static org.assertj.core.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationTest.*;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumEntry;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Solder;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@Tag("integration") @AutoConfigureMockMvc
@TestPropertySource(properties={"integration.oa.mode=MOCK","integration.oa.environment=I01_TEST", "integration.oa.clients.test.source-system=WEAVER","integration.oa.clients.test.environment=I01_TEST","integration.oa.clients.test.mode=MOCK",
 "integration.oa.clients.test.business-units=COMMERCIAL","integration.oa.clients.test.secret=i01-test-only-token-at-least-32-characters"})
class OaWorkflowNotificationIntegrationTest extends BomMapperTestBase {
 static final OaPeer PEER=new OaPeer("WEAVER","I01_TEST",Set.of("COMMERCIAL"));
 static final String URL="/integration/v1/workflow-events", TOKEN="Bearer i01-test-only-token-at-least-32-characters";
 @Autowired OaWorkflowNotificationService service;
 @Autowired OaQuotationService quotes;
 @Autowired JdbcTemplate jdbc;
 @Autowired com.sanhua.marketingcost.service.QuotePricingPeriod pricingPeriods;
 @Autowired MockMvc http;
 String flow(){return "WF-N-"+UUID.randomUUID();}
 void quote(String flow)throws Exception {
   var r=OaQuotationRequestMapperTest.sample(1).put("requestId",flow).put("formNo",flow);
   quotes.receive(PEER,r.toString());
 }
 String receive(ObjectNode e){return service.receive(PEER,e.toString()).path("data").path("status").asText();}
 @Autowired com.sanhua.marketingcost.service.technicaldata.QuoteTechnicalDataPersistenceService persistence;
 @Autowired com.sanhua.marketingcost.service.technicaldata.TechnicalDataParticipantVersions versions;
 @Autowired com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository people;
 @Autowired com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository technicalFlows;
 @Autowired org.springframework.transaction.PlatformTransactionManager transactionManager;
 @Autowired com.sanhua.marketingcost.mapper.QuoteTechTaskMapper taskMapper;
 @Autowired com.sanhua.marketingcost.mapper.QuoteTechProductMapper productMapper;
 @Autowired OaMessageRepository messages;
 @Autowired OaMessageCodec codec;
 @Autowired com.sanhua.marketingcost.service.technicaldata.TechnicalDataPlateMaterialProfile plateMaterials;
 @Autowired com.sanhua.marketingcost.service.technicaldata.TechnicalDataVersionContentCodec technicalCodec;
 @Autowired com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaSubmissionLifecycle submissionLifecycle;
 @org.springframework.boot.test.mock.mockito.MockBean
 com.sanhua.marketingcost.service.technicaldata.TechnicalDataAssigneeResolver assigneeResolver;
 record TechnicalFixture(String flow,String key,long taskId,long productId,long personId,long submissionId,String requestId,long frozenId,long draftId) {}
 private long outgoing(String requestId,String type) { return outgoing(requestId,type,"{}"); }
 private long outgoing(String requestId,String type,String raw) {
   jdbc.update("INSERT INTO lp_oa_integration_message(source_system,environment,direction,request_id,interface_type,schema_version,occurred_at,raw_payload,payload_hash,allowed_business_units) VALUES('WEAVER','I01_TEST','OUTBOUND',?,?,1,NOW(3),?,?,'COMMERCIAL')",requestId,type,raw,"a".repeat(64));
   return jdbc.queryForObject("SELECT id FROM lp_oa_integration_message WHERE request_id=?",Long.class,requestId);
 }
 private TechnicalFixture technical() throws Exception { return technical(null,1,"001001"); }
 private TechnicalFixture technical(String existing, long userId, String employee) throws Exception { return technical(existing,userId,employee,true); }
 private TechnicalFixture technical(String existing, long userId, String employee, boolean send) throws Exception {
   return technical(existing,userId,employee,send,true);
 }
 private TechnicalFixture technical(String existing, long userId, String employee, boolean send, boolean prepare) throws Exception {
   return technical(existing,userId,employee,send,prepare,null);
 }
 private TechnicalFixture technical(String existing, long userId, String employee, boolean send, boolean prepare, PlateVacuumEntry power) throws Exception {
   return technical(existing,userId,employee,send,prepare,power,"2026-09");
 }
 private TechnicalFixture technical(String existing, long userId, String employee, boolean send, boolean prepare,
     PlateVacuumEntry power, String month) throws Exception {
   String scope=power==null?"[\"PROFILE\"]":"[\"SOLDER\"]";
   String f=existing==null?flow():existing;
   if(existing==null) quote(f);
   jdbc.update("INSERT IGNORE INTO sys_user(user_id,user_name,nick_name,employee_no,status,del_flag) VALUES(?,?,'回调验收技术员',?,'0','0')",userId,"callback-user-"+userId,employee);
   jdbc.update("UPDATE sys_user SET employee_no=? WHERE user_id=?",employee,userId);
   return new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(tx->{
     long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_oa_quote_document WHERE external_document_id=?",Long.class,f);
     jdbc.update("INSERT INTO oa_form_item(oa_form_id,seq,material_no,product_name,business_unit_type,deleted) VALUES(?,99,?,'回调产品','COMMERCIAL',0)",form,"P-"+UUID.randomUUID());
     long item=jdbc.queryForObject("SELECT MAX(id) FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
     jdbc.update("INSERT INTO lp_oa_technical_batch(id,operation,oa_form_id,actor_user_id,request_key,input_fingerprint,status,request_json) VALUES(?,'I02',?,1,?,?,'SUCCESS','{}')",UUID.randomUUID().toString(),form,UUID.randomUUID().toString(),"a".repeat(64));
     if (power!=null) jdbc.update("UPDATE oa_form_item SET sunl_model=? WHERE id=?",power.model(),item);
     var task=new com.sanhua.marketingcost.entity.QuoteTechTask();task.setTaskNo("T-"+UUID.randomUUID());task.setOaFormId(form);task.setOaFormItemId(item);task.setOaNo(f);task.setAccountingMonth(month);task.setBusinessUnitType("COMMERCIAL");task.setApplicableOrgCode("210");task.setAssigneeUserId(userId);task.setAssigneeName("测试技术员");task=persistence.createTask(task);
     var flow=technicalFlows.bindFlow(task,PEER);
     jdbc.update("UPDATE lp_oa_technical_flow SET external_flow_id=? WHERE id=?",f,flow.id());
     jdbc.update("UPDATE lp_quote_tech_task SET oa_flow_id=?,external_task_status='PUBLISHED',oa_assignment_version=1 WHERE id=?",flow.id(),task.getId());
     var product=new com.sanhua.marketingcost.entity.QuoteTechProduct();product.setTaskId(task.getId());product.setOaFormItemId(item);product.setQuoteNo(f);product.setAccountingMonth(month);product.setContentSchemaVersion(2);product.setSourceModel(power==null?"TEST":power.model());product.setSourceSnapshotJson("{\"businessUnitType\":\"COMMERCIAL\",\"materialOrganizationCode\":\"COMMERCIAL\"}");product.setSourceFingerprint("b".repeat(64));product=persistence.createProduct(product);
     var draft=new com.sanhua.marketingcost.entity.QuoteTechDataVersion();draft.setProductId(product.getId());draft.setVersionNo(1);draft.setContentSchemaVersion(2);draft.setProductModel(product.getSourceModel());draft.setProductProperty("标准品");draft.setNewProductFlag(0);
     draft.setProductFeesJson("{\"includesNewToolingMouldCertificationFee\":false,\"unitToolingFee\":0,\"unitMouldFee\":0,\"unitCertificationFee\":0,\"currency\":\"CNY\"}");var plateDecision=plateMaterials.current(List.of(product)).get(product.getId());
     if (power!=null) draft.setSolderItemsJson(technicalCodec.solderJson(new Solder(List.of(),"PLATE_VACUUM_ONLY",null,power)));
     draft.setPlateMaterialJson(technicalCodec.plateMaterialJson(plateMaterials.save(product,null,plateDecision.revision())));draft=persistence.createVersion(draft);
     jdbc.update("UPDATE lp_quote_tech_product SET current_edit_version_id=? WHERE id=?",draft.getId(),product.getId());product.setCurrentEditVersionId(draft.getId());
     var module=new com.sanhua.marketingcost.entity.QuoteTechModule();module.setProductId(product.getId());module.setModuleType(power==null?"PROFILE":"SOLDER");module.setRequiredFlag(1);module.setRequirementReasonCode(power==null?"TEST":"PLATE_VACUUM_ONLY");module.setRequirementReason("测试补录");module.setSourceAvailability("MISSING");module.setSourceCheckedAt(java.time.LocalDateTime.now());module=persistence.createModule(module);
     jdbc.update("UPDATE lp_quote_tech_module SET current_version_id=?,module_status='READY',entry_mode='MANUAL',last_validation_code='VALID',assignee_user_id=?,assignee_name='测试技术员' WHERE id=?",draft.getId(),userId,module.getId());
     long dispatch=outgoing("DISPATCH-"+UUID.randomUUID(),"TASK_DISPATCH");String key="T-PERSON-"+UUID.randomUUID();
     jdbc.update("INSERT INTO lp_quote_tech_oa_recipient(task_id,assignment_version,assignee_user_id,assignee_name,external_user_id,module_types_json,outbound_message_id,external_task_id,dispatch_status,todo_status,active_flag,integration_task_id) VALUES(?,1,?,'测试技术员',?,?,?,'WI-OLD','CONFIRMED','OPEN',1,?)",task.getId(),userId,employee,scope,dispatch,key);
     long person=jdbc.queryForObject("SELECT id FROM lp_quote_tech_oa_recipient WHERE integration_task_id=?",Long.class,key);
     if (!prepare) return new TechnicalFixture(f,key,task.getId(),product.getId(),person,0,null,0,draft.getId());
     var frozen=versions.freeze(product,people.findById(person),product.getRowVersion(),1L);
     String requestId="TS-"+UUID.randomUUID();long sent=outgoing(requestId,"TECH_SUBMIT");
     jdbc.update("INSERT INTO lp_quote_tech_submission(task_id,product_id,technical_version_id,submission_round,request_id,expected_task_version,expected_product_version,content_schema_version,content_fingerprint,content_snapshot_json,summary_json,assignee_user_id,submitted_by,prepared_at,recipient_id,module_types_json,outbound_message_id) VALUES(?,?,?,1,?,0,0,2,?,'{}','{}',?,?,NOW(6),?,?,?)",task.getId(),product.getId(),frozen.getId(),requestId,frozen.getContentFingerprint(),userId,userId,person,scope,sent);
     long submission=jdbc.queryForObject("SELECT id FROM lp_quote_tech_submission WHERE outbound_message_id=?",Long.class,sent);
     jdbc.update("UPDATE lp_quote_tech_submission SET source_form_version=(SELECT source_version FROM lp_oa_quote_document WHERE oa_form_id=?) WHERE id=?",form,submission);
     people.prepared(person,submission,1);
     if(send) technicalFlows.markSending(submission);
     return new TechnicalFixture(f,key,task.getId(),product.getId(),person,submission,requestId,frozen.getId(),draft.getId());
   });
 }
 @org.springframework.boot.test.mock.mockito.MockBean com.sanhua.marketingcost.service.ProductCostingPipeline costing;
 @org.springframework.boot.test.mock.mockito.MockBean com.sanhua.marketingcost.service.costing.ProductCostingContextResolver costingContexts;
 @org.springframework.boot.test.mock.mockito.MockBean com.sanhua.marketingcost.service.QuoteBatchCostRunService costingBatches;
 @org.springframework.boot.test.mock.mockito.MockBean com.sanhua.marketingcost.service.BusinessUnitRepriceLockGuard repriceLock;
 @org.springframework.boot.test.mock.mockito.MockBean com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowClient nativeWorkflow;
 @Autowired com.sanhua.marketingcost.service.costing.QuoteCostingPreparationService materials;
 @Test void ordinarySupplementWaitsForTheCostingNoticeBeforeReviewOrPublication() throws Exception {
   var f=technical(null,1,"001001",true,true,null,pricingPeriods.currentMonth("COMMERCIAL"));
   accepted(f);
   jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
   var authentication=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("admin",null,List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ingest:quote:cost-run:execute")));
   authentication.setDetails(Map.of("businessUnitType","COMMERCIAL"));
   org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
   try {
     var form=jdbc.queryForMap("SELECT f.id,f.oa_no FROM oa_form f JOIN lp_quote_tech_task t ON t.oa_form_id=f.id WHERE t.id=?",f.taskId());
     long formId=((Number)form.get("id")).longValue();String oaNo=form.get("oa_no").toString();
     org.mockito.Mockito.when(costing.prepare(org.mockito.ArgumentMatchers.any())).thenAnswer(call->{
       com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest req=call.getArgument(0);
       var checked=new com.sanhua.marketingcost.dto.quotecosting.ProductCostingResult();checked.setOaNo(oaNo);
       checked.setOaFormItemId(req.oaFormItemId());checked.setPipelineStatus("READY");checked.setSourceRevision("current-submitted");return checked;
     });
     org.mockito.Mockito.when(costingContexts.resolve(org.mockito.ArgumentMatchers.any())).thenAnswer(call->{
       com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest req=call.getArgument(0);
       var parent=new com.sanhua.marketingcost.entity.OaForm();parent.setId(formId);parent.setOaNo(oaNo);
       var item=new com.sanhua.marketingcost.entity.OaFormItem();item.setId(req.oaFormItemId());
       return new com.sanhua.marketingcost.service.costing.ProductCostingContext(parent,item,"P",req.periodMonth(),"admin","current-submitted");
     });
     org.mockito.Mockito.when(costingContexts.resolveRevisions(org.mockito.ArgumentMatchers.any())).thenAnswer(call ->
         ((List<com.sanhua.marketingcost.service.costing.ProductCostingContext>) call.getArgument(0)).stream()
             .collect(java.util.stream.Collectors.toMap(
                 com.sanhua.marketingcost.service.costing.ProductCostingContext::itemId,
                 com.sanhua.marketingcost.service.costing.ProductCostingContext::sourceRevision)));
     org.mockito.Mockito.when(nativeWorkflow.submit(org.mockito.ArgumentMatchers.any())).thenReturn(new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult(
         "call",com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.SUCCESS,200,"0","success",f.flow(),null,1));
     org.mockito.Mockito.when(costingBatches.submit(org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.any(),org.mockito.ArgumentMatchers.anyString())).thenReturn(new com.sanhua.marketingcost.dto.quotecosting.QuoteBatchCostRunResponse());
     assertThat(materials.state(oaNo).canCost()).isTrue();
     long item=jdbc.queryForObject("SELECT oa_form_item_id FROM lp_quote_tech_task WHERE id=?",Long.class,f.taskId());
     var pending = materials.state(oaNo,item);
     assertThat(pending.canCost()).isFalse();
     assertThat(pending.supplements()).extracting(row -> row.status()).containsExactly("WAIT_APPROVAL");
     for (boolean force : List.of(false,true)) {
       var request = new com.sanhua.marketingcost.service.costing.QuoteCostingPreparationService.Request(item,null,force);
       assertThatThrownBy(() -> materials.prepareAndCost(oaNo,request,"admin")).hasMessageContaining("待领导审批");
     }
     var queued = materials.prepareQueuedProduct(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(
         oaNo,item,null,"admin",false));
     assertThat(queued.getPipelineStatus()).isEqualTo("BLOCKED");
     assertThat(queued.getMessage()).contains("待领导审批");
     assertThatThrownBy(()->access.requireCostPublication(formId)).hasMessageContaining("待领导审批");
     org.mockito.Mockito.verifyNoInteractions(costing, nativeWorkflow);
     receive(event(f.flow(),"COSTING"));
     assertThat(materials.state(oaNo,item).canCost()).isTrue();
     assertThatThrownBy(()->access.requireCostPublication(formId)).hasMessageContaining("技术资料已更新");
     org.mockito.Mockito.when(costingContexts.resolveRevision(org.mockito.ArgumentMatchers.any())).thenAnswer(call->call.getArgument(0));
     var outcome=materials.prepareAndCost(oaNo,new com.sanhua.marketingcost.service.costing.QuoteCostingPreparationService.Request(item,null,false),"admin");
     assertThat(outcome.preparation().status()).isEqualTo("AVAILABLE");
     org.mockito.Mockito.verifyNoInteractions(nativeWorkflow);
     assertThat(jdbc.queryForObject("SELECT finance_confirmed_fingerprint FROM lp_oa_technical_flow WHERE oa_form_id=?",String.class,formId)).isNotBlank();
   } finally { org.springframework.security.core.context.SecurityContextHolder.clearContext(); }
 }
 record FinalFixture(String flow,long formId,String requestId,long submissionId,String snapshot) {}
 private FinalFixture finalSubmission() throws Exception {
   String f=flow();quote(f);
   return finalSubmission(f);
 }
 private FinalFixture finalSubmission(String f) {
   return finalSubmission(f, "{}");
 }
 private FinalFixture finalSubmission(String f,String payload) {
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_oa_quote_document WHERE external_document_id=?",Long.class,f);
   String request="RS-"+f;long message=outgoing(request,"QUOTE_COST_SUBMIT",payload);
   String snapshot="[{\"costVersionId\":123}]";
   jdbc.update("INSERT INTO lp_quote_final_submission(oa_form_id,oa_no,accounting_month,submission_round,source_system,environment,external_document_id,business_unit_type,status,outbound_message_id,content_fingerprint,cost_snapshot_json,operator_user_id,operator_external_id) VALUES(?,?,'2026-09',1,'WEAVER','I01_TEST',?,'COMMERCIAL','PENDING',?,?,?,1,'001001')",form,f,f,message,"a".repeat(64),snapshot);
   long id=jdbc.queryForObject("SELECT id FROM lp_quote_final_submission WHERE outbound_message_id=?",Long.class,message);
   String storedSnapshot=jdbc.queryForObject("SELECT cost_snapshot_json FROM lp_quote_final_submission WHERE id=?",String.class,id);
   return new FinalFixture(f,form,request,id,storedSnapshot);
 }


 @Test void authenticationAndUnknownFlowFailWithoutCreatingBusinessData() throws Exception {
   var notice=event(flow(),"TECHNICAL","001001");
   http.perform(post(URL).contentType("application/json").content(notice.toString())).andExpect(status().isUnauthorized());
   http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(notice.toString()))
     .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("QUOTE_NOT_FOUND"));
   http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content("{"))
     .andExpect(status().isBadRequest());
 }
 private ObjectNode emptyReason(ObjectNode notice, String representation) {
   switch (representation) {
     case "missing" -> notice.remove("reason");
     case "null" -> notice.putNull("reason");
     case "empty" -> notice.put("reason", "");
     case "blank" -> notice.put("reason", " \t\n");
     default -> throw new IllegalArgumentException(representation);
   }
   return notice;
 }
 private void receiveEmptyReasonAndCheckReplay(ObjectNode notice) throws Exception {
   http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(notice.toString()))
     .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
     .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
   String flow=notice.path("requestId").asText();
   long version=flowVersion(flow);
   assertThat(jdbc.queryForObject("SELECT reason FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,flow)).isNull();
   var stored=jdbc.queryForMap("SELECT raw_payload,status FROM lp_oa_integration_message WHERE interface_type='WORKFLOW_EVENT' AND JSON_UNQUOTE(JSON_EXTRACT(raw_payload,'$.requestId'))=?",flow);
   assertThat(codec.read(stored.get("raw_payload").toString())).isEqualTo(notice);
   assertThat(stored.get("status")).isEqualTo("PROCESSED");
   for (String representation:List.of("missing","null","empty","blank")) {
     assertThat(receive(emptyReason(notice.deepCopy(),representation))).isEqualTo("SUCCEEDED");
     assertThat(flowVersion(flow)).isEqualTo(version);
   }
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_integration_message WHERE interface_type='WORKFLOW_EVENT' AND JSON_UNQUOTE(JSON_EXTRACT(raw_payload,'$.requestId'))=?",Long.class,flow)).isEqualTo(1);
 }
 @ParameterizedTest @ValueSource(strings={"missing","null","empty","blank"})
 void initialTechnicalNotificationAcceptsAnEmptyReason(String representation) throws Exception {
   var f=technical(null,1,"001001",false,false);
   jdbc.update("UPDATE lp_quote_tech_module SET oa_edit_allowed=0 WHERE product_id=?",f.productId());
   receiveEmptyReasonAndCheckReplay(emptyReason(event(f.flow(),"TECHNICAL"),representation));
   assertThat(flowState(f.flow())).isEqualTo("TECHNICAL");
   assertThat(people.findById(f.personId()).todoStatus()).isEqualTo("OPEN");
   assertThat(jdbc.queryForObject("SELECT oa_edit_allowed FROM lp_quote_tech_module WHERE product_id=?",Integer.class,f.productId())).isEqualTo(1);
 }
 @ParameterizedTest @ValueSource(strings={"missing","null","empty","blank"})
 void technicalReturnAcceptsAnEmptyReasonForSubmittedAndLegacyApprovedVersions(String representation) throws Exception {
   for (boolean legacyApproved:List.of(false,true)) {
     var f=technical();
     if (legacyApproved) {
       accepted(f);
       jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='APPROVED' WHERE id=?",f.submissionId());
       jdbc.update("UPDATE lp_quote_tech_oa_recipient SET todo_status='DONE' WHERE id=?",f.personId());
     }
     receiveEmptyReasonAndCheckReplay(emptyReason(event(f.flow(),"TECHNICAL"),representation));
     var person=people.findById(f.personId());
     assertThat(person.todoStatus()).isEqualTo("OPEN");
     assertThat(person.returnReason()).isNull();
     assertThat(jdbc.queryForObject("SELECT current_edit_version_id FROM lp_quote_tech_product WHERE id=?",Long.class,f.productId())).isEqualTo(f.draftId());
     assertThat(jdbc.queryForObject("SELECT oa_edit_allowed FROM lp_quote_tech_module WHERE product_id=?",Integer.class,f.productId())).isEqualTo(1);
     assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_data_version WHERE id=?",Long.class,f.frozenId())).isEqualTo(1);
   }
 }
 @ParameterizedTest @ValueSource(strings={"missing","null","empty","blank"})
 void costReturnAcceptsAnEmptyReasonAndKeepsTheFrozenCost(String representation) throws Exception {
   var f=finalSubmission();
   jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
   receiveEmptyReasonAndCheckReplay(emptyReason(event(f.flow(),"COSTING"),representation));
   assertThat(flowState(f.flow())).isEqualTo("RECOSTING");
   assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo("RETURNED");
   assertThat(jdbc.queryForObject("SELECT return_reason FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isNull();
   assertThat(jdbc.queryForObject("SELECT cost_snapshot_json FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo(f.snapshot());
 }
 @ParameterizedTest @ValueSource(strings={"missing","null","empty","blank"})
 void completionAcceptsAnEmptyReason(String representation) throws Exception {
   var f=finalSubmission();
   receiveEmptyReasonAndCheckReplay(emptyReason(event(f.flow(),"COMPLETED"),representation));
   assertThat(flowState(f.flow())).isEqualTo("COMPLETED");
   assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo("COMPLETED");
   assertThat(jdbc.queryForObject("SELECT cost_snapshot_json FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo(f.snapshot());
 }
 @Test void itemCostingAcceptsOnlyTheSelectedItemWhileAnotherIsInProgress() throws Exception {
   var a=technical();var b=technical(a.flow(),9900002,"002002");
   accepted(a);
   receive(event(a.flow(),"COSTING"));
   var first=taskMapper.selectById(a.taskId());
   var other=taskMapper.selectById(b.taskId());
   long form=first.getOaFormId(),item=first.getOaFormItemId(),pending=other.getOaFormItemId();
   assertThat(costingSubmissions.hasPendingSubmissions(form,item)).isFalse();
   assertThat(costingSubmissions.hasPendingSubmissions(form,pending)).isTrue();
   confirmItem(form,item);
   costingSubmissions.requireAccepted(form,item);
   assertThat(technicalFlows.findFlow(first.getOaFlowId()).financeReady()).isFalse();
   assertThat(technicalFlows.findFlow(first.getOaFlowId()).confirmedFingerprint()).isNull();
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form,pending)).hasMessageContaining("本产品技术资料尚未全部成功提交");
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form)).hasMessageContaining("本单技术资料尚未全部成功提交");
   assertThat(confirmItem(form,item)).isFalse();
   accepted(b);
   // 第二款在第一份通知到达时仍在发送，不能借用第一款的通知。新通知的正文可以完全相同。
   costingSubmissions.requireAccepted(form,item);
   assertThatThrownBy(()->costingSubmissions.requireSubmitted(form,pending)).hasMessageContaining("待领导审批");
   receive(event(a.flow(),"COSTING"));
   costingSubmissions.requireAccepted(form,item);
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form,pending)).hasMessageContaining("点击核算");
   confirmItem(form,pending);
   costingSubmissions.requireAccepted(form);
 }
 @Test void acceptingFirstProductSignalsTheSecondPreparationOnlyOnce() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");
   accepted(a);accepted(b);
   receive(event(a.flow(),"COSTING"));
   var first=taskMapper.selectById(a.taskId());
   long form=first.getOaFormId(),item=first.getOaFormItemId();
   assertThat(confirmItem(form,item)).isTrue();
   assertThat(confirmItem(form,item)).isFalse();
   assertThat(technicalFlows.findFlow(first.getOaFlowId()).confirmedFingerprint()).isNull();
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form,taskMapper.selectById(b.taskId()).getOaFormItemId())).hasMessageContaining("点击核算");
 }
 @Test void itemCostingDoesNotAcceptOtherSubmittedProducts() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");
   accepted(a);accepted(b);
   receive(event(a.flow(),"COSTING"));
   var first=taskMapper.selectById(a.taskId());
   long form=first.getOaFormId(),item=first.getOaFormItemId(),other=taskMapper.selectById(b.taskId()).getOaFormItemId();
   confirmItem(form,item);
   costingSubmissions.requireAccepted(form,item);
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form,other)).hasMessageContaining("点击核算");
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form)).hasMessageContaining("点击核算");
   assertThat(technicalFlows.findFlow(first.getOaFlowId()).confirmedFingerprint()).isNull();
   confirmItem(form,other);
   costingSubmissions.requireAccepted(form);
   assertThat(confirmItem(form,item)).isFalse();
 }
 @Test void itemCostingRequiresNewConfirmationOnlyForTheChangedAssignment() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");
   accepted(a);accepted(b);
   receive(event(a.flow(),"COSTING"));
   var first=taskMapper.selectById(a.taskId());
   long form=first.getOaFormId(),item=first.getOaFormItemId(),other=taskMapper.selectById(b.taskId()).getOaFormItemId();
   confirmItem(form,item);
   confirmItem(form,item);
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE task_id=? AND biz_type='COSTING_ITEM_ACCEPTANCE'",Integer.class,a.taskId())).isOne();
   jdbc.update("UPDATE lp_quote_tech_task SET oa_assignment_version=oa_assignment_version+1 WHERE id=?",a.taskId());
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form,item)).hasMessageContaining("点击核算");
   confirmItem(form,other);
   costingSubmissions.requireAccepted(form,other);
   assertThatThrownBy(()->costingSubmissions.requireAccepted(form)).hasMessageContaining("点击核算");
   confirmItem(form,item);
   costingSubmissions.requireAccepted(form);
 }
 @Test void itemCostingRejectsUnpublishedSelectedTaskEvenWhenAnotherIsSubmitted() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");
   accepted(a);accepted(b);
   receive(event(a.flow(),"COSTING"));
   var first=taskMapper.selectById(a.taskId());
   jdbc.update("UPDATE lp_quote_tech_task SET external_task_status='UNKNOWN' WHERE id=?",a.taskId());
   assertThatThrownBy(()->confirmItem(first.getOaFormId(),first.getOaFormItemId())).hasMessageContaining("完整的提交版本");
   assertThat(technicalFlows.findFlow(first.getOaFlowId()).confirmedFingerprint()).isNull();
 }
 private boolean confirmItem(long form,long item) {
   return new org.springframework.transaction.support.TransactionTemplate(transactionManager).execute(tx->{
     costingSubmissions.beginReview(form,1L,item);
     return costingSubmissions.accept(form,1L,item);
   });
 }
 @Test void rejectedDispatchDoesNotBlockSubmittedSiblingOrChangeItsConfirmation() throws Exception {
   var submitted=technical();
   var rejected=technical(submitted.flow(),1,"001001",false,false);
   accepted(submitted);
   var task=taskMapper.selectById(submitted.taskId());
   long form=task.getOaFormId(),item=task.getOaFormItemId(),flowId=task.getOaFlowId();
   assertThat(technicalFlows.refreshFinance(flowId)).isFalse();
   long message=queuedDispatch(rejected);
   people.unconfirmed(message,false,"回执未知");
   technicalFlows.dispatchUnconfirmed(rejected.taskId(),false,"回执未知");
   assertThat(technicalFlows.refreshFinance(flowId)).isFalse();
   rejectDispatch(rejected,message);
   receive(event(submitted.flow(),"COSTING"));
   assertThat(costingSubmissions.hasPendingSubmissions(form,item)).isFalse();
   new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->{
     costingSubmissions.beginReview(form,1L,item);
     assertThat(costingSubmissions.accept(form,1L,item)).isTrue();
     costingSubmissions.requireAccepted(form,item);
     assertThat(costingSubmissions.accept(form,1L,null)).isFalse();
     costingSubmissions.requireAccepted(form);
   });
   assertThat(taskMapper.selectById(rejected.taskId()).getTaskStatus()).isEqualTo("UNASSIGNED");
   assertThat(submissionState(submitted)).isEqualTo("SENT");
 }
 @Test void rejectedDispatchAloneCannotMakeFlowReady() throws Exception {
   var failed=technical(null,1,"001001",false,false);
   rejectDispatch(failed,queuedDispatch(failed));
   assertThat(technicalFlows.refreshFinance(taskMapper.selectById(failed.taskId()).getOaFlowId())).isFalse();
 }
 private long queuedDispatch(TechnicalFixture f) {
   jdbc.update("UPDATE lp_quote_tech_oa_recipient SET dispatch_status='QUEUED',todo_status='WAITING',active_flag=0 WHERE id=?",f.personId());
   return jdbc.queryForObject("SELECT outbound_message_id FROM lp_quote_tech_oa_recipient WHERE id=?",Long.class,f.personId());
 }
 private void rejectDispatch(TechnicalFixture f,long message) {
   people.unconfirmed(message,true,"明确拒收");
   technicalFlows.dispatchUnconfirmed(f.taskId(),true,"明确拒收");
 }
 @Test void allSubmissionsArrivingDoesNotReplaceApprovalOrWaitForFewerTechnicians() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");var other=technical(a.flow(),9900002,"002002");
   accepted(a);accepted(b);
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_quote_tech_task WHERE id=?",Long.class,a.taskId());
   assertThat(costingSubmissions.hasPendingSubmissions(form)).isTrue();
   accepted(other);
   assertThat(costingSubmissions.hasPendingSubmissions(form)).isFalse();
   assertThatThrownBy(() -> costingSubmissions.requireSubmitted(form)).hasMessageContaining("待领导审批");
   assertThat(submissionState(a)).isEqualTo("SENT");
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_workflow_state WHERE workflow_request_id=?",Long.class,a.flow())).isZero();
 }
 @Autowired com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService costingSubmissions;
 @Test void costingNodeAfterTechnicalAgreementDoesNotRequireAPreviousCostSubmission() throws Exception {
   var f=technical();accepted(f);
   var notice=event(f.flow(),"COSTING").put("reason","同意");
   http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(notice.toString()))
     .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
   assertThat(flowState(f.flow())).isEqualTo("COSTING");
   assertThat(submissionState(f)).isEqualTo("SENT");
   assertThat(people.findById(f.personId()).todoStatus()).isEqualTo("SUBMITTED");
   assertThat(jdbc.queryForObject("SELECT JSON_UNQUOTE(JSON_EXTRACT(active_work_items_json,'$[0].employeeNo')) FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,f.flow())).isEqualTo("001001");
   long version=flowVersion(f.flow());
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(flowVersion(f.flow())).isEqualTo(version);
 }
 @ParameterizedTest @ValueSource(strings={"PENDING","UNKNOWN","PARTIAL"})
 void nextCostingNodeKeepsPreviousDivisionsFrozenAndCannotFinishWholeOrder(String state) throws Exception {
   String id=flow();quote(id);
   String payload="""
       {"payload":{"request":{"formData":{"module":"workflow","dataDetails":[
         {"dataKey":"cbhsy","dataOptions":[{"optionId":"001002","type":"resource"}]}]}}}}
       """;
   var f=finalSubmission(id,payload);
   jdbc.update("UPDATE lp_quote_final_submission SET status=? WHERE id=?",state,f.submissionId());
   var original=jdbc.queryForMap("SELECT * FROM lp_quote_final_submission WHERE id=?",f.submissionId());
   receive(event(f.flow(),"COSTING"));
   receive(event(f.flow(),"COSTING").put("reason","同意"));
   assertThatThrownBy(() -> receive(event(f.flow(),"COMPLETED"))).hasMessageContaining("未提交成本");
   assertThat(jdbc.queryForMap("SELECT * FROM lp_quote_final_submission WHERE id=?",f.submissionId())).isEqualTo(original);
 }

 @ParameterizedTest @ValueSource(strings={"PENDING","UNKNOWN","PARTIAL"})
 void householdPartialWithoutNextEmployeesCannotBeReturnedOrClosedByAnEarlyNotice(String state) throws Exception {
   String id=flow();quote(id);
   var f=finalSubmission(id,"""
       {"payload":{"remainingProducts":6,"request":{"formData":{"dataDetails":[{"dataKey":"cbyxq","content":"3","dataIndex":7}]}}}}
       """);
   jdbc.update("UPDATE lp_quote_final_submission SET status=? WHERE id=?",state,f.submissionId());
   receive(event(id,"COSTING").put("reason","同意"));
   assertThatThrownBy(() -> receive(event(id,"COMPLETED"))).hasMessageContaining("未提交");
   assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo(state);
 }

 @Test void sameCostingEventReturnsTheCostOnlyAfterACostWasSubmitted() throws Exception {
   var technical=technical();accepted(technical);
   var notice=event(technical.flow(),"COSTING").put("reason","同意");
   receive(notice);
   var cost=finalSubmission(technical.flow());
   long version=flowVersion(cost.flow());
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(flowState(cost.flow())).isEqualTo("RECOSTING");
   assertThat(flowVersion(cost.flow())).isEqualTo(version+1);
   assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_final_submission WHERE id=?",String.class,cost.submissionId())).isEqualTo("RETURNED");
   assertThat(jdbc.queryForObject("SELECT cost_snapshot_json FROM lp_quote_final_submission WHERE id=?",String.class,cost.submissionId())).isEqualTo(cost.snapshot());
   receive(notice);assertThat(flowVersion(cost.flow())).isEqualTo(version+1);
 }
 @Test void anotherTechnicalRoundReentersCostingWithoutRewritingThePreviousCostReturn() throws Exception {
   var a=technical();accepted(a);
   var cost=finalSubmission(a.flow());
   var notice=event(a.flow(),"COSTING").put("reason","同意");
   receive(notice);
   var original=jdbc.queryForMap("SELECT * FROM lp_quote_final_submission WHERE id=?",cost.submissionId());
   receive(event(a.flow(),"TECHNICAL","001001"));
   assertThat(flowState(a.flow())).isEqualTo("TECHNICAL");
   var next=technical(a.flow(),1,"001001");accepted(next);
   long sequence=flowVersion(a.flow());
   receive(notice);
   assertThat(flowState(a.flow())).isEqualTo("RECOSTING");
   assertThat(flowVersion(a.flow())).isEqualTo(sequence+1);
   assertThat(jdbc.queryForMap("SELECT * FROM lp_quote_final_submission WHERE id=?",cost.submissionId())).isEqualTo(original);
   receive(notice);assertThat(flowVersion(a.flow())).isEqualTo(sequence+1);
 }
 @Test void rejectedAdditionalDispatchKeepsSubmittedOwnerAndRepairsLegacyReturn() throws Exception {
   var f=technical(null,1,"001001");
   long task=f.taskId();
   technicalFlows.acceptSubmission(f.submissionId(),f.flow());
   people.state(f.personId(),f.submissionId(),"PREPARED","SUBMITTED",null);
   var prior=people.current(task).getFirst();
   int next=prior.assignmentVersion()+1;
   long message=outgoing(UUID.randomUUID().toString(),"TASK_DISPATCH");
   people.insert(task,next,prior.userId(),prior.name(),prior.externalUserId(),"ASSIGN",List.of("PROFILE"),message,"T-"+UUID.randomUUID());
   people.unconfirmed(message,true,"追加分派未通过");
   jdbc.update("UPDATE lp_quote_tech_task SET oa_assignment_version=?,external_task_status='SYNC_PENDING' WHERE id=?",next,task);
   assertThat(technicalFlows.dispatchUnconfirmed(task,true,"追加分派未通过")).isTrue();
   people.refreshTask(task);
   assertThat(taskMapper.selectById(task).getAssigneeUserId()).isEqualTo(prior.userId());
   assertThat(taskMapper.selectById(task).getTaskStatus()).isEqualTo("SUBMITTED");
   assertThat(taskMapper.selectById(task).getExternalTaskStatus()).isEqualTo("PUBLISHED");
   jdbc.update("UPDATE lp_quote_tech_task SET task_status='UNASSIGNED',assignee_user_id=NULL,assignee_name=NULL,external_task_status='SYNC_FAILED' WHERE id=?",task);
   long returned=outgoing(UUID.randomUUID().toString(),"TECH_RETURN");
   people.requestReturn(prior.id(),f.submissionId(),returned,1,"重新填写");
   people.refreshTask(task);
   var repaired=taskMapper.selectById(task);
   assertThat(repaired.getTaskStatus()).isEqualTo("RETURN_PENDING");
   assertThat(repaired.getAssigneeUserId()).isEqualTo(prior.userId());
   assertThat(repaired.getAssigneeName()).isEqualTo(prior.name());
   assertThat(repaired.getExternalTaskStatus()).isEqualTo("PUBLISHED");
   assertThat(people.current(task)).extracting(row->row.latestSubmissionId()).containsExactly(f.submissionId());
   assertThat(people.find(task,next).getFirst().dispatchStatus()).isEqualTo("REJECTED");
 }

 @ParameterizedTest @ValueSource(strings={"REJECTED","NOT_SENT"})
 void costingNodeDoesNotInventAReturnForUnsuccessfulCostDelivery(String status) throws Exception {
   var f=finalSubmission();
   jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
   jdbc.update("UPDATE lp_quote_final_submission SET status=? WHERE id=?",status,f.submissionId());
   var before=jdbc.queryForMap("SELECT * FROM lp_quote_final_submission WHERE id=?",f.submissionId());
   receive(event(f.flow(),"COSTING"));
   assertThat(flowState(f.flow())).isEqualTo("COSTING");
   assertThat(jdbc.queryForMap("SELECT * FROM lp_quote_final_submission WHERE id=?",f.submissionId())).isEqualTo(before);
 }
 @Test void costingNodeDoesNotApproveUnsubmittedTechnicalData() throws Exception {
   var f=technical(null,1,"001001",false);
   receive(event(f.flow(),"COSTING"));
   assertThat(flowState(f.flow())).isEqualTo("COSTING");
   assertThat(submissionState(f)).isEqualTo("PREPARED");
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_quote_tech_task WHERE id=?",Long.class,f.taskId());
   assertThat(costingSubmissions.hasPendingSubmissions(form)).isTrue();
   assertThatThrownBy(()->costingSubmissions.requireSubmitted(form)).hasMessageContaining("尚未全部成功提交");
 }
 @Test void salesQuoteFirstCostingNotificationIsRecordedWithoutAnAssignee() throws Exception {
   String f=flow();quote(f);
   var event=event(f,"COSTING");
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_oa_quote_document WHERE external_document_id=?",Long.class,f);
   long lines=jdbc.queryForObject("SELECT COUNT(*) FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
   for(int i=0;i<2;i++) {
     http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(event.toString()))
         .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
     assertThat(flowState(f)).isEqualTo("COSTING");
     assertThat(flowVersion(f)).isZero();
   }
   assertThat(jdbc.queryForObject("SELECT JSON_LENGTH(active_work_items_json) FROM lp_oa_workflow_state WHERE workflow_request_id=?",Integer.class,f)).isZero();
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_integration_message WHERE interface_type='WORKFLOW_EVENT' AND status='PROCESSED' AND JSON_UNQUOTE(JSON_EXTRACT(raw_payload,'$.requestId'))=?",Integer.class,f)).isOne();
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_technical_batch WHERE oa_form_id=?",Integer.class,form)).isZero();
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_final_submission WHERE oa_form_id=?",Integer.class,form)).isZero();
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form_item WHERE oa_form_id=?",Long.class,form)).isEqualTo(lines);
   assertThat(access.view(form).canArrange()).isFalse();
   assertThatThrownBy(()->access.quoterNode(form)).isInstanceOf(IllegalArgumentException.class);
 }
 @Autowired PlateVacuumCatalog vacuumCatalog;
 @ParameterizedTest @ValueSource(booleans={true,false})
 void vacuumApprovalPublishesBothDecisionsOnceAfterCostingNotice(boolean required) throws Exception {
   var power=new PlateVacuumEntry(null,"S11AH-"+UUID.randomUUID(),required,required?240:null);
   var f=technical(null,1,"001001",true,true,power);
   accepted(f);
   assertThat(vacuumCatalog.find(power.model())).isNull();
   var notice=event(f.flow(),"COSTING");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   var entry=vacuumCatalog.find(power.model());
   assertThat(entry).isNotNull();
   assertThat(entry.required()).isEqualTo(required);
   assertThat(entry.quantity()).isEqualTo(power.quantity());
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(vacuumCatalog.find(power.model())).isEqualTo(entry);
 }
 @Test void vacuumTechnicalReturnNeverPublishesSubmittedQuantity() throws Exception {
   var power=new PlateVacuumEntry(null,"S11AH-"+UUID.randomUUID(),true,240);
   var f=technical(null,1,"001001",true,true,power);
   accepted(f);
   assertThat(receive(event(f.flow(),"TECHNICAL","001001"))).isEqualTo("SUCCEEDED");
   assertThat(vacuumCatalog.find(power.model())).isNull();
 }
 @Test void concurrentCostingNodeNotificationsApplyOnce() throws Exception {
   var f=technical();accepted(f);var notice=event(f.flow(),"COSTING");
   try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
     var jobs=executor.invokeAll(List.of((java.util.concurrent.Callable<String>)()->receive(notice),()->receive(notice)));
     for(var job:jobs) assertThat(job.get()).isEqualTo("SUCCEEDED");
   }
   assertThat(flowVersion(f.flow())).isEqualTo(1);
 }
 private void accepted(TechnicalFixture f) {
   new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->{
     var task=taskMapper.selectByIdForUpdate(f.taskId());
     var person=people.findById(f.personId());
     var product=productMapper.selectById(f.productId());
     var version=versions.verified(f.frozenId(),f.productId());
     versions.transition(version,"SUBMITTED",person.userId());
     versions.state(product,person,version.getId(),"SUBMITTED");
     technicalFlows.acceptSubmission(f.submissionId(),f.flow());
     people.state(person.id(),f.submissionId(),"PREPARED","SUBMITTED",null);
     submissionLifecycle.publishSubmitted(task,submissions.selectById(f.submissionId()),person.userId());
   });
 }
 @Test void invalidPersonRollsBackTheEntireNotification() throws Exception {
   var a=technical();
   assertThatThrownBy(()->receive(event(a.flow(),"TECHNICAL","001001","MISSING"))).hasMessageContaining("不属于本单");
   assertThat(submissionState(a)).isEqualTo("SENDING");
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_workflow_state WHERE workflow_request_id=?",Long.class,a.flow())).isZero();
 }
 @Test void returnedTechnicalDataRestoresOneDraftWithoutTouchingOthers() throws Exception {
   var a=technical();var other=technical(a.flow(),9900002,"002002");
   var notice=event(a.flow(),"TECHNICAL","001001");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");assertThat(submissionState(a)).isEqualTo("RETURNED");
   assertThat(submissionState(other)).isEqualTo("SENDING");
   assertThat(jdbc.queryForObject("SELECT current_edit_version_id FROM lp_quote_tech_product WHERE id=?",Long.class,a.productId())).isEqualTo(a.draftId());
   assertThat(jdbc.queryForObject("SELECT version_status FROM lp_quote_tech_data_version WHERE id=?",String.class,a.frozenId())).isEqualTo("RETURNED");
   assertThat(jdbc.queryForObject("SELECT oa_edit_allowed FROM lp_quote_tech_module WHERE product_id=?",Integer.class,a.productId())).isEqualTo(1);
   long version=flowVersion(a.flow());receive(notice);assertThat(flowVersion(a.flow())).isEqualTo(version);
   assertThatThrownBy(()->receive(event(a.flow(),"TECH_APPROVED","001001"))).hasMessageContaining("未知 eventType");
 }
 @Test void unknownDeliveryCanBeConfirmedAndReturnedByTechnicalNotification() throws Exception {
   var a=technical();jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='UNKNOWN' WHERE id=?",a.submissionId());
   receive(event(a.flow(),"TECHNICAL","001001"));assertThat(submissionState(a)).isEqualTo("RETURNED");
 }
 @Test void unsentDraftCannotBeReturned() throws Exception {
   var a=technical(null,1,"001001",false);
   assertThatThrownBy(()->receive(event(a.flow(),"TECHNICAL","001001"))).hasMessageContaining("不是已发送");
   assertThat(submissionState(a)).isEqualTo("PREPARED");
 }
 @Test void resultReturnKeepsFrozenCostsAndCompletionNeedsAResubmission() throws Exception {
   var f=finalSubmission();jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
   long formId = f.formId();
   jdbc.update("UPDATE oa_form SET calc_status='已核算' WHERE id=?", formId);
   jdbc.update("UPDATE oa_form_item SET calc_status='已核算',confirmed_cost_version_id=123 WHERE oa_form_id=?", formId);
   jdbc.update("INSERT INTO oa_form_item(oa_form_id,seq,material_no,product_name,business_unit_type,calc_status,deleted) VALUES(?,99,'PART-B','产品B','COMMERCIAL','未核算',0)", formId);
   String rows = "SELECT id,calc_status,calc_at,confirmed_cost_version_id FROM oa_form_item WHERE oa_form_id=? AND deleted=0 ORDER BY id";
   var before = jdbc.queryForList(rows, formId);
   assertThat(before).hasSizeGreaterThanOrEqualTo(2);
   var returned = event(f.flow(),"COSTING").put("reason","请调整产品B");
   assertThat(receive(returned)).isEqualTo("SUCCEEDED");
   assertThat(flowState(f.flow())).isEqualTo("RECOSTING");
   long version=flowVersion(f.flow());receive(returned);assertThat(flowVersion(f.flow())).isEqualTo(version);
   assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo("RETURNED");
   assertThat(jdbc.queryForObject("SELECT return_reason FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo("请调整产品B");
   assertThat(jdbc.queryForObject("SELECT cost_snapshot_json FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo(f.snapshot());
   assertThat(jdbc.queryForList(rows, formId)).isEqualTo(before);
   assertThat(jdbc.queryForObject("SELECT calc_status FROM oa_form WHERE id=?",String.class,formId)).isEqualTo("已核算");
   assertThatThrownBy(()->receive(event(f.flow(),"COMPLETED"))).hasMessageContaining("须重新提交");
 }
 @Test void completionIsFinalAndDoesNotDeleteCostHistory() throws Exception {
   var f=finalSubmission();var notice=event(f.flow(),"COMPLETED");
   http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(notice.toString()))
     .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0")).andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
   assertThat(flowState(f.flow())).isEqualTo("COMPLETED");
   assertThat(jdbc.queryForObject("SELECT status FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo("COMPLETED");
   assertThat(jdbc.queryForObject("SELECT cost_snapshot_json FROM lp_quote_final_submission WHERE id=?",String.class,f.submissionId())).isEqualTo(f.snapshot());
   receive(notice);
   assertThatThrownBy(()->receive(event(f.flow(),"COSTING"))).hasMessageContaining("已经结束");
 }

 @Autowired com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalBatchRepository nativeBatches;
 @Test void technicalNoticeWaitsForActualSubmissionReceiptWhenDeliveryIsUnknown() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_quote_tech_task WHERE id=?",Long.class,a.taskId());
   String batch=UUID.randomUUID().toString();
   jdbc.update("INSERT INTO lp_oa_technical_batch(id,operation,oa_form_id,actor_user_id,request_key,input_fingerprint,status,request_json) VALUES(?,'I03',?,1,?,?,'UNKNOWN',?)",batch,form,batch,"a".repeat(64),codec.write(Map.of("requestId",a.flow())));
   for(var f:List.of(a,b)) {
     jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='UNKNOWN' WHERE id=?",f.submissionId());
     jdbc.update("UPDATE lp_oa_integration_message SET technical_batch_id=? WHERE id=(SELECT outbound_message_id FROM lp_quote_tech_submission WHERE id=?)",batch,f.submissionId());
   }
   var notice=event(a.flow(),"TECHNICAL","001001");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(nativeBatches.find(batch,false).status()).isEqualTo("UNKNOWN");
   assertThat(submissionState(a)).isEqualTo("UNKNOWN");
   assertThat(submissionState(b)).isEqualTo("UNKNOWN");
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_integration_message WHERE technical_batch_id=? AND direction='INBOUND' AND status='WAITING_HANDLER'",Integer.class,batch)).isOne();
 }
 @Test void personnelNoticeCannotExpandAnAlreadyConfirmedI05ProductScope() throws Exception {
   var a=technical();var b=technical(a.flow(),1,"001001");accepted(a);accepted(b);
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_quote_tech_task WHERE id=?",Long.class,a.taskId());
   String batch=UUID.randomUUID().toString();long message=outgoing("RETURN-"+batch,"TECH_RETURN",codec.write(Map.of("payload",Map.of("submissionId",a.submissionId()))));
   jdbc.update("INSERT INTO lp_oa_technical_batch(id,operation,oa_form_id,actor_user_id,request_key,input_fingerprint,status,request_json) VALUES(?,'I05',?,1,?,?,'SUCCESS','{}')",batch,form,batch,"a".repeat(64));
   jdbc.update("UPDATE lp_oa_integration_message SET technical_batch_id=? WHERE id=?",batch,message);
   new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->{
     people.revisionScope(a.personId(),List.of("PROFILE"));people.requestReturn(a.personId(),a.submissionId(),message,1,"只退第一个产品");
     submissionLifecycle.financeReturned(taskMapper.selectByIdForUpdate(a.taskId()),submissions.selectById(a.submissionId()),1,"只退第一个产品");
   });
   receive(event(a.flow(),"TECHNICAL","001001"));
   assertThat(people.findById(a.personId()).todoStatus()).isEqualTo("OPEN");
   assertThat(people.findById(b.personId()).todoStatus()).isEqualTo("SUBMITTED");
   assertThat(submissionState(b)).isEqualTo("SENT");
   assertThat(flowState(a.flow())).isEqualTo("TECHNICAL");
 }
 @Autowired com.sanhua.marketingcost.mapper.QuoteTechSubmissionMapper submissions;
 @Test void simultaneousDuplicateNotificationsApplyOnlyOnce() throws Exception {
   var a=technical();var notice=event(a.flow(),"TECHNICAL","001001");
   try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
     var jobs=executor.invokeAll(List.of((java.util.concurrent.Callable<String>)()->receive(notice),()->receive(notice)));
     for(var job:jobs) assertThat(job.get()).isEqualTo("SUCCEEDED");
   }
   assertThat(flowVersion(a.flow())).isEqualTo(1);
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_workflow_notification WHERE flow_id=(SELECT id FROM lp_oa_workflow_state WHERE workflow_request_id=?)",Long.class,a.flow())).isEqualTo(1L);
 }

 @Autowired OaWorkflowAccessPolicy access;
 @Test void firstCostingDoesNotRequireAnExtraOaNotification() throws Exception {
   String f=flow();quote(f);
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_oa_quote_document WHERE external_document_id=?",Long.class,f);
   jdbc.update("UPDATE sys_user SET employee_no='001001' WHERE user_id=1");
   var authentication=new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("admin",null,
     List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ingest:quote:cost-run:execute")));
   org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(authentication);
   try {
     assertThat(access.view(form).state()).isEqualTo("COSTING");
     assertThat(access.quoterNode(form).workItemId()).startsWith("LOCAL-INITIAL:");
     access.requireCostPublication(form);
     assertThat(receive(event(f,"COSTING"))).isEqualTo("SUCCEEDED");
     assertThat(access.view(form).canArrange()).isTrue();
     assertThat(access.quoterNode(form).workItemId()).startsWith("LOCAL-INITIAL:");
     access.requireCostPublication(form);
   } finally {org.springframework.security.core.context.SecurityContextHolder.clearContext();}
 }
 private String submissionState(TechnicalFixture f){return jdbc.queryForObject("SELECT submission_status FROM lp_quote_tech_submission WHERE id=?",String.class,f.submissionId());}
 private String flowState(String f){return jdbc.queryForObject("SELECT state FROM lp_oa_workflow_state WHERE workflow_request_id=?",String.class,f);}
 private long flowVersion(String f){return jdbc.queryForObject("SELECT applied_version FROM lp_oa_workflow_state WHERE workflow_request_id=?",Long.class,f);}

 @Test void initialTechnicalCallbackWithoutEmployeesOpensExistingAssignmentAndReplaysOnce() throws Exception {
   var a=technical(null,1,"001001",false,false);
   jdbc.update("UPDATE lp_quote_tech_module SET oa_edit_allowed=0 WHERE product_id=?",a.productId());
   var notice=event(a.flow(),"TECHNICAL");
   http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(notice.toString()))
       .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
   assertThat(people.findById(a.personId()).todoStatus()).isEqualTo("OPEN");
   assertThat(people.findById(a.personId()).latestSubmissionId()).isNull();
   assertThat(jdbc.queryForObject("SELECT oa_edit_allowed FROM lp_quote_tech_module WHERE product_id=?",Integer.class,a.productId())).isEqualTo(1);
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_submission WHERE task_id=?",Long.class,a.taskId())).isZero();
   assertThat(flowState(a.flow())).isEqualTo("TECHNICAL");
   assertThat(flowVersion(a.flow())).isEqualTo(1);
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(flowVersion(a.flow())).isEqualTo(1);
 }

 @Test void oneTechnicianAcrossProductsNeedsNoEmployeeArray() throws Exception {
   var a=technical(null,1,"001001",false,false);
   var b=technical(a.flow(),1,"001001",false,false);
   assertThat(receive(event(a.flow(),"TECHNICAL"))).isEqualTo("SUCCEEDED");
   assertThat(people.findById(a.personId()).callbackSequence()).isEqualTo(1);
   assertThat(people.findById(b.personId()).callbackSequence()).isEqualTo(1);
 }

 @Test void omittedEmployeesNeverSelectAnArbitraryPersonOrOtherQuotation() throws Exception {
   var a=technical(null,1,"001001",false,false);
   technical(a.flow(),9900002,"002002",false,false);
   assertThatThrownBy(()->receive(event(a.flow(),"TECHNICAL"))).hasMessageContaining("多位技术员");
   assertThat(people.findById(a.personId()).callbackSequence()).isZero();
   assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_workflow_state WHERE workflow_request_id=?",Long.class,a.flow())).isZero();
 }

 @Test void technicalStatusWithoutADispatchIsRecordedOnceWithoutCreatingTasksOrTakingOverCosting() throws Exception {
   String requestId = flow();
   quote(requestId);
   assertThat(receive(event(requestId, "COSTING"))).isEqualTo("SUCCEEDED");
   var notice = event(requestId, "TECHNICAL");
   for (int i = 0; i < 2; i++) {
     http.perform(post(URL).header("Authorization",TOKEN).contentType("application/json").content(notice.toString()))
         .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
         .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
   }
   assertThat(flowState(requestId)).isEqualTo("COSTING");
   assertThat(flowVersion(requestId)).isZero();
   assertThat(jdbc.queryForObject("""
       SELECT COUNT(*) FROM lp_oa_integration_message WHERE direction='INBOUND' AND interface_type='WORKFLOW_EVENT'
       AND raw_payload->>'$.requestId'=? AND raw_payload->>'$.eventType'='TECHNICAL' AND status='PROCESSED'
       """, Long.class, requestId)).isEqualTo(1);
   assertThat(jdbc.queryForObject("""
       SELECT COUNT(*) FROM lp_quote_tech_task t JOIN lp_oa_quote_document d ON d.oa_form_id=t.oa_form_id
       WHERE d.external_document_id=?
       """, Long.class, requestId)).isZero();
   var assignment = technical(requestId, 1, "001001", false, false);
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(people.findById(assignment.personId()).callbackSequence()).isEqualTo(1);
 }

 @Test void initialNotificationRequiresConfirmedDispatch() throws Exception {
   var a=technical(null,1,"001001",false,false);
   jdbc.update("UPDATE lp_quote_tech_oa_recipient SET dispatch_status='UNKNOWN' WHERE id=?",a.personId());
   assertThatThrownBy(()->receive(event(a.flow(),"TECHNICAL"))).hasMessageContaining("分派尚未确认");
   assertThat(people.findById(a.personId()).callbackSequence()).isZero();
 }

 @Test void returnWithoutEmployeesStillReturnsOnlyTheAssignedTechnician() throws Exception {
   var a=technical();
   assertThat(receive(event(a.flow(),"TECHNICAL"))).isEqualTo("SUCCEEDED");
   assertThat(submissionState(a)).isEqualTo("RETURNED");
 }

 @Test void mixedInitialAndSubmittedProductsAreNotImplicitlyReturned() throws Exception {
   var a=technical();technical(a.flow(),1,"001001",false,false);
   assertThatThrownBy(()->receive(event(a.flow(),"TECHNICAL"))).hasMessageContaining("办理阶段不一致");
   assertThat(submissionState(a)).isEqualTo("SENDING");
 }

 @Test void delayedInitialReplayCannotReturnASubsequentlyPreparedSubmission() throws Exception {
   var a=technical(null,1,"001001",false);
   jdbc.update("UPDATE lp_quote_tech_oa_recipient SET latest_submission_id=NULL,todo_status='OPEN' WHERE id=?",a.personId());
   var notice=event(a.flow(),"TECHNICAL");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   jdbc.update("UPDATE lp_quote_tech_oa_recipient SET latest_submission_id=?,todo_status='PREPARED' WHERE id=?",a.submissionId(),a.personId());
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(submissionState(a)).isEqualTo("PREPARED");
   assertThat(people.findById(a.personId()).todoStatus()).isEqualTo("PREPARED");
   assertThat(flowVersion(a.flow())).isEqualTo(1);
 }

 @Test void concurrentInitialCallbacksWithoutEmployeesApplyOnlyOnce() throws Exception {
   var a=technical(null,1,"001001",false,false);var notice=event(a.flow(),"TECHNICAL");
   try(var executor=java.util.concurrent.Executors.newFixedThreadPool(2)) {
     var jobs=executor.invokeAll(List.of((java.util.concurrent.Callable<String>)()->receive(notice),()->receive(notice)));
     for(var job:jobs) assertThat(job.get()).isEqualTo("SUCCEEDED");
   }
   assertThat(flowVersion(a.flow())).isEqualTo(1);
 }

 private String pendingDispatch(TechnicalFixture a,String state) {
   long form=jdbc.queryForObject("SELECT oa_form_id FROM lp_quote_tech_task WHERE id=?",Long.class,a.taskId());
   String batch=UUID.randomUUID().toString();
   jdbc.update("INSERT INTO lp_oa_technical_batch(id,operation,oa_form_id,actor_user_id,request_key,input_fingerprint,status,request_json) VALUES(?,'I02',?,1,?,?,?,?)",
       batch,form,batch,"a".repeat(64),state,codec.write(Map.of("requestId",a.flow())));
   jdbc.update("UPDATE lp_oa_integration_message SET technical_batch_id=? WHERE id=(SELECT outbound_message_id FROM lp_quote_tech_oa_recipient WHERE id=?)",batch,a.personId());
   jdbc.update("UPDATE lp_quote_tech_oa_recipient SET active_flag=0,todo_status='WAITING',dispatch_status='QUEUED' WHERE id=?",a.personId());
   return batch;
 }

 @Test void callbackBeforeDispatchHttpResponseActivatesTheSavedAssignment() throws Exception {
   var a=technical(null,1,"001001",false,false);
   String batch=pendingDispatch(a,"SENDING");
   var notice=event(a.flow(),"TECHNICAL");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(nativeBatches.find(batch,false).status()).isEqualTo("SUCCESS");
   assertThat(people.findById(a.personId()).active()).isTrue();
   assertThat(people.findById(a.personId()).dispatchStatus()).isEqualTo("CONFIRMED");
   assertThat(people.findById(a.personId()).todoStatus()).isEqualTo("OPEN");
   new org.springframework.transaction.support.TransactionTemplate(transactionManager).executeWithoutResult(tx->nativeBatches.received(batch,
       new com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult("late",com.sanhua.marketingcost.integration.oa.workflow.OaWorkflowResult.Status.UNKNOWN,null,"TIMEOUT","迟到超时",a.flow(),null,1)));
   assertThat(nativeBatches.find(batch,false).status()).isEqualTo("SUCCESS");
   assertThat(receive(notice)).isEqualTo("SUCCEEDED");
   assertThat(flowVersion(a.flow())).isEqualTo(1);
 }

 @Test void callbackCannotActivateAnUnsentOrRejectedDispatch() throws Exception {
   for(String state:List.of("PREPARED","REJECTED","NOT_SENT")) {
     var a=technical(null,1,"001001",false,false);String batch=pendingDispatch(a,state);
     assertThatThrownBy(()->receive(event(a.flow(),"TECHNICAL"))).hasMessageContaining("没有已生效的技术员分派");
     assertThat(nativeBatches.find(batch,false).status()).isEqualTo(state);
     assertThat(people.findById(a.personId()).active()).isFalse();
   }
 }

 @Test void technicalNoticeForConcurrentDispatchesIsReceivedWithoutConfirmingAnArbitraryBatch() throws Exception {
   var a=technical(null,1,"001001",false,false);
   var b=technical(a.flow(),9900002,"002002",false,false);
   String first=pendingDispatch(a,"SENDING");
   String second=pendingDispatch(b,"SENDING");
   assertThat(receive(event(a.flow(),"TECHNICAL"))).isEqualTo("SUCCEEDED");
   assertThat(nativeBatches.find(first,false).status()).isEqualTo("SENDING");
   assertThat(nativeBatches.find(second,false).status()).isEqualTo("SENDING");
   assertThat(people.findById(a.personId()).active()).isFalse();
   assertThat(people.findById(b.personId()).active()).isFalse();
 }

 @Test void dispatchRosterKeepsOriginalEmployeeNumbersOnlyFromSuccessfulBatches() throws Exception {
   var first=technical(null,1,"001001",false,false);
   String batch=pendingDispatch(first,"SENDING");
   long form=nativeBatches.find(batch,false).formId();
   var other=technical(first.flow(),9900002,"002002",false,false);
   String another=pendingDispatch(other,"UNKNOWN");
   assertThat(receive(event(first.flow(),"TECHNICAL"))).isEqualTo("SUCCEEDED");
   assertThat(people.successfulDispatchEmployeeNos(form)).isEmpty();
   jdbc.update("UPDATE lp_oa_technical_batch SET status='SUCCESS' WHERE id=?",batch);
   for(String status:List.of("PREPARED","REJECTED","NOT_SENT","SENDING","UNKNOWN","OA_ACCEPTED")) {
     jdbc.update("UPDATE lp_oa_technical_batch SET status=? WHERE id=?",status,another);
     assertThat(people.successfulDispatchEmployeeNos(form)).containsExactly("001001");
   }
 }
}
