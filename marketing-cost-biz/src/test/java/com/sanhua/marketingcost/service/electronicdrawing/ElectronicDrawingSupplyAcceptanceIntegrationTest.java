package com.sanhua.marketingcost.service.electronicdrawing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.integration.oa.OaCostingNotice;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotification;
import com.sanhua.marketingcost.integration.oa.OaWorkflowNotificationHandler.Scope;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.service.costing.QuoteCostingSubmissionService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalModuleAcceptance;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataGapStatusQuery;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.testcontainers.containers.MySQLContainer;

@Tag("integration")
class ElectronicDrawingSupplyAcceptanceIntegrationTest {
  static final MySQLContainer<?> db = new MySQLContainer<>(System.getProperty("mpp.mysql.image","mysql:8.0.36"));
  static JdbcTemplate jdbc;
  static final ObjectMapper json = new ObjectMapper();
  static final OaMessageCodec codec = new OaMessageCodec(json);
  static ElectronicDrawingSupplyAcceptance approval;
  static TechnicalDataGapStatusQuery gaps;
  static QuoteCostingSubmissionService costing;
  static final String MONTH="2026-12";
  static final List<String> schema = List.of(
      "lp_electronic_drawing_source_node(id BIGINT,supplement_version_id BIGINT,match_status VARCHAR(40),technical_item_no VARCHAR(128),drawing_code VARCHAR(128),resolved_material_code VARCHAR(64),corrected_from_source_node_id BIGINT,"
          + "source_row_no INT,source_sequence VARCHAR(32),parent_source_sequence VARCHAR(32),source_name VARCHAR(100),qty DECIMAL(15,8),quantity_unit VARCHAR(16),material VARCHAR(100),"
          + "importance_class VARCHAR(16),hsf_risk_class VARCHAR(16),reference_weight DECIMAL(15,8),reference_weight_unit VARCHAR(16),source_remark VARCHAR(100))",
      "lp_quote_bom_supplement_version(id BIGINT PRIMARY KEY,reused_from_version_id BIGINT,oa_form_item_id BIGINT,period_month CHAR(7),preparation_id BIGINT,"
          + "material_org_code VARCHAR(30),quote_product_code VARCHAR(64),electronic_drawing_no VARCHAR(64),version_status VARCHAR(16),active_flag INT,drawing_result_id BIGINT,composition_fingerprint VARCHAR(64))",
      "lp_quote_bom_supplement_detail(supplement_version_id BIGINT,source_electronic_node_id BIGINT,node_source_type VARCHAR(20),path VARCHAR(150),qty_per_top DECIMAL(18,8),qty_per_parent DECIMAL(18,8))",
      "oa_form(id BIGINT,business_unit_type VARCHAR(32))",
      "lp_quote_bom_preparation_record(oa_form_id BIGINT,oa_form_item_id BIGINT,cost_period_month CHAR(7),electronic_source_version_id BIGINT,active_flag INT)",
      "lp_quote_tech_task(id BIGINT,oa_form_id BIGINT,oa_form_item_id BIGINT,accounting_month CHAR(7),active_flag INT,task_status VARCHAR(32),source_system VARCHAR(40),assignee_user_id BIGINT,oa_flow_id BIGINT,oa_dispatch_message_id BIGINT,oa_assignment_version INT,external_task_id VARCHAR(30),external_task_status VARCHAR(20),created_at DATETIME,applicable_org_code VARCHAR(12), business_unit_type VARCHAR(32))",
      "lp_quote_tech_product(id BIGINT,task_id BIGINT,oa_form_item_id BIGINT,accounting_month CHAR(7),active_flag INT,product_status VARCHAR(32),effective_version_id BIGINT)",
      "lp_quote_tech_module(id BIGINT,product_id BIGINT,module_type VARCHAR(40),required_flag INT,assignee_user_id BIGINT,current_version_id BIGINT,module_status VARCHAR(40))",
      "lp_quote_tech_data_version(id BIGINT,product_id BIGINT,content_fingerprint CHAR(64),version_status VARCHAR(32),manufacturing_json JSON,price_items_json JSON)",
      "lp_quote_tech_oa_recipient(id BIGINT,task_id BIGINT,assignee_user_id BIGINT,active_flag INT,latest_submission_id BIGINT,submission_round INT,todo_status VARCHAR(32),return_reason VARCHAR(120),return_message_id BIGINT)",
      "lp_quote_tech_submission(id BIGINT,task_id BIGINT,product_id BIGINT,recipient_id BIGINT,submission_status VARCHAR(32),sent_at DATETIME(3),technical_version_id BIGINT,content_fingerprint CHAR(64),submission_round INT,assignee_user_id BIGINT,module_types_json JSON,source_form_version BIGINT)",
      "lp_oa_technical_flow(id BIGINT,oa_form_id BIGINT,accounting_month CHAR(7),source_system VARCHAR(32),environment VARCHAR(32),external_document_id VARCHAR(128))",
      "lp_oa_quote_document(oa_form_id BIGINT,source_system VARCHAR(32),environment VARCHAR(32),external_document_id VARCHAR(128),source_version BIGINT)",
      "lp_oa_workflow_state(id BIGINT,source_system VARCHAR(32),environment VARCHAR(32),workflow_request_id VARCHAR(128),applied_version BIGINT,form_version BIGINT,state VARCHAR(32),sync_error VARCHAR(255))",
      "lp_oa_workflow_notification(flow_id BIGINT,sequence_no BIGINT,message_id BIGINT,semantic_hash CHAR(64))",
      "lp_oa_integration_message(id BIGINT,direction VARCHAR(32),interface_type VARCHAR(32),status VARCHAR(32),raw_payload LONGTEXT,technical_batch_id VARCHAR(32),processed_at DATETIME(3))",
      "lp_oa_technical_batch(id VARCHAR(32),operation VARCHAR(16),status VARCHAR(32))",
      "lp_quote_final_submission(id BIGINT,oa_form_id BIGINT)",
      "lp_quote_tech_shared_module(owner_module_id BIGINT)",
      "lp_quote_tech_price_claim(owner_module_id BIGINT)",
      "lp_quote_cost_run_version(oa_form_item_id BIGINT,reprice_no VARCHAR(64),status VARCHAR(32),created_at DATETIME,trial_finished_at DATETIME,total_cost DECIMAL(18,6))",
      "lp_monthly_reprice_batch(pricing_month CHAR(7),business_unit_type VARCHAR(32),contract_version INT,confirmed_at DATETIME)",
      "lp_quote_costing_workspace(oa_form_item_id BIGINT,period_month CHAR(7),business_unit_type VARCHAR(32),technical_check_json JSON,gap_count INT)");
  @BeforeAll static void start() {
    db.start();
    jdbc = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(),db.getUsername(),db.getPassword()));
    schema.forEach(table -> jdbc.execute("CREATE TABLE " + table));
    approval = new ElectronicDrawingSupplyAcceptance(jdbc,codec, unit -> MONTH);
    var modules = mock(TechnicalModuleAcceptance.class);
    gaps = new TechnicalDataGapStatusQuery(jdbc,json,modules);
    ReflectionTestUtils.setField(gaps,"supplyAcceptance",approval);
    costing = new QuoteCostingSubmissionService(jdbc,mock(TechnicalDataOaWorkflowRepository.class),codec,approval,modules,
        mock(com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights.class),
        new com.sanhua.marketingcost.service.costing.CostingItemConfirmations(jdbc,codec));
  }
  @AfterAll static void stop() { db.stop(); }
  @BeforeEach void fixture() {
    for (String table : schema) jdbc.update("DELETE FROM " + table.substring(0,table.indexOf('(')));
    jdbc.update("INSERT INTO oa_form VALUES(1,'COMMERCIAL')");
    jdbc.update("INSERT INTO lp_electronic_drawing_source_node(id,supplement_version_id,match_status,technical_item_no,drawing_code,resolved_material_code) VALUES(81,80,'TECH_OUTSOURCE','OLD-P','PRINT',NULL)");
    jdbc.update("INSERT INTO lp_quote_bom_preparation_record VALUES(1,2,?,80,1)",MONTH);
    jdbc.update("INSERT INTO lp_quote_tech_task VALUES(3,1,2,?,1,'SUBMITTED','OA',9,10,11,1,'T-7','ACTIVE',NOW(),'210','COMMERCIAL')",MONTH);
    jdbc.update("INSERT INTO lp_quote_tech_product VALUES(4,3,2,?,1,'SUBMITTED',6)",MONTH);
    jdbc.update("INSERT INTO lp_quote_tech_module VALUES(5,4,'MANUFACTURING',1,9,6,'SUBMITTED'),(15,4,'PRICE',1,9,6,'SUBMITTED')");
    jdbc.update("""
        INSERT INTO lp_quote_tech_data_version VALUES(6,4,'f','SUBMITTED',
          '{"supplies":[{"sourceNodeId":81,"mode":"OUTSOURCE","drawingNo":"PRINT","itemNo":"OLD-P"}],"evidence":{"drawingSourceVersionId":80}}',
          '{"items":[{"entryMode":"FIXED","unitPrice":12,"organizationCode":"210","materialNo":"OLD-P"}]}')
        """);
    jdbc.update("INSERT INTO lp_quote_tech_oa_recipient VALUES(7,3,9,1,8,1,'SUBMITTED',NULL,NULL)");
    jdbc.update("INSERT INTO lp_quote_tech_submission VALUES(8,3,4,7,'SENT','2026-12-01 10:00',6,'f',1,9,JSON_ARRAY('MANUFACTURING','PRICE'),2)");
    jdbc.update("INSERT INTO lp_oa_technical_flow VALUES(10,1,?,'OA','QA','R1')",MONTH);
    jdbc.update("INSERT INTO lp_oa_quote_document VALUES(1,'OA','QA','R1',2)");
    jdbc.update("INSERT INTO lp_oa_workflow_state VALUES(12,'OA','QA','R1',2,2,'TECHNICAL',NULL)");
    jdbc.update("""
        INSERT INTO lp_quote_costing_workspace VALUES(2,?,'COMMERCIAL',
          '{"evidence":{"PRICE":{"gaps":[["OLD-P","MISSING_PRICE","MISSING"]]}}}',1)
        """,MONTH);
  }
  void notice(String document,long submission,String event,long sequence,Long result) {
    String raw=codec.write(Map.of("eventType",event,"requestId",document));
    var payload=OaWorkflowNotification.parse(codec.readQuotation(raw));
    var hash=codec.canonicalHash(Map.of("notice",payload,"scope", new Scope(List.of(7L),List.of(submission),result,false)));
    jdbc.update("INSERT INTO lp_oa_integration_message VALUES(?,'INBOUND','WORKFLOW_EVENT','PROCESSED',?,NULL,'2026-12-01 11:00')",100+sequence,raw);
    jdbc.update("INSERT INTO lp_oa_workflow_notification VALUES(12,?,?,?)",sequence,100+sequence,hash);
  }
  void state(String value){ jdbc.update("UPDATE lp_oa_workflow_state SET state=?",value); }
  String status(){return approval.status(2L,MONTH,80L);}
  TechnicalDataGapStatusQuery.Status top(){return gaps.forForm(1L,2L,MONTH).getFirst();}
  @Test void sentButNoCurrentCostingNoticeKeepsTreeAndPriceGapPending() {
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    assertThat(top().status()).isEqualTo("WAIT_APPROVAL");
    assertThat(top().pendingModules()).containsExactlyInAnyOrder("PRICE","MANUFACTURING");
    assertThat(top().remainingPriceGapCount()).isEqualTo(1);
    assertThatThrownBy(()->costing.requireAccepted(1L,2L)).hasMessageContaining("待领导审批");
    state("COSTING");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
  }
  @Test void matchingScopeApprovesIncludingAfterCompletion() {
    state("COSTING"); notice("R1",8,"COSTING",1,null);
    assertThat(status()).isEqualTo("ACCEPTED");
    assertThat(top().status()).isEqualTo("SUBMITTED");
    assertThat(top().resolvedPriceGapKeys()).containsExactly("OLD-P|MISSING_PRICE|MISSING");
    jdbc.update("INSERT INTO lp_quote_final_submission VALUES(25,1)");
    state("COMPLETED"); notice("R1",8,"COMPLETED",2,25L);
    assertThat(status()).isEqualTo("ACCEPTED");
    assertThatCode(()->approval.requireForPublication(1L,null)).doesNotThrowAnyException();
  }
  @Test void legacyNoticeIncludingAnInFlightSubmissionCannotApproveItRetroactively() {
    state("COSTING"); notice("R1",8,"COSTING",1,null);
    jdbc.update("UPDATE lp_oa_integration_message SET processed_at='2026-12-01 09:59' WHERE id=101");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    assertThat(OaCostingNotice.approvedSubmissions(jdbc,codec,1,12,1,"R1")).isEmpty();
    notice("R1",8,"COSTING",2,null);
    assertThat(status()).isEqualTo("ACCEPTED");
    assertThat(OaCostingNotice.approvedSubmissions(jdbc,codec,1,12,2,"R1")).containsExactly(8L);
  }
  @Test void previousSubmissionAndOtherDocumentCannotApproveCurrentRound() {
    state("RECOSTING"); notice("R1",17,"COSTING",1,null);
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    notice("R2",8,"COSTING",2,null);
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    jdbc.update("DELETE FROM lp_oa_workflow_notification");
    jdbc.update("DELETE FROM lp_oa_integration_message");
    notice("R1",8,"COSTING",1,null);
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_round=2");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_round=1,source_form_version=1");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    jdbc.update("UPDATE lp_quote_tech_submission SET source_form_version=2,content_fingerprint='older'");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
  }
  @Test void returnAndReopenedDraftWithdrawCurrentTreeAndPriceCompletion() {
    state("COSTING"); notice("R1",8,"COSTING",1,null);
    jdbc.update("UPDATE lp_quote_tech_product SET product_status='RETURNED',effective_version_id=NULL");
    jdbc.update("UPDATE lp_quote_tech_oa_recipient SET todo_status='OPEN',return_reason='修改'");
    jdbc.update("UPDATE lp_quote_tech_submission SET submission_status='RETURNED'");
    assertThat(status()).isEqualTo("EDITING");
    assertThat(top().status()).isEqualTo("RETURNED");
    assertThat(top().remainingPriceGapCount()).isEqualTo(1);
    assertThatThrownBy(()->costing.requireAccepted(1L,null)).hasMessageContaining("尚未提交生效");
  }
  @Test void genuineAdminDirectPublishesWithoutAnOaNoticeAndSpoofedMarkerDoesNot() {
    jdbc.update("UPDATE lp_quote_tech_task SET source_system='QUOTE_ADMIN_DIRECT',oa_flow_id=NULL,oa_dispatch_message_id=NULL,oa_assignment_version=0,external_task_id=NULL,external_task_status=NULL");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
    jdbc.update("DELETE FROM lp_quote_tech_oa_recipient");
    assertThat(status()).isEqualTo("ACCEPTED");
    assertThat(top().status()).isEqualTo("SUBMITTED");
    assertThatCode(()->costing.requireAccepted(1L,2L)).doesNotThrowAnyException();
    jdbc.update("UPDATE lp_quote_tech_task SET external_task_id='still-assigned'");
    assertThat(status()).isEqualTo("WAIT_APPROVAL");
  }
  @Test void aChangedNodeInTheSameSourceCannotReuseTheEarlierApproval() {
    state("COSTING"); notice("R1",8,"COSTING",1,null);
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET technical_item_no='NEW-P'");
    assertThat(status()).isEqualTo("EDITING");
    assertThat(top().status()).isEqualTo("PENDING");
    assertThatThrownBy(()->approval.requireForPublication(1L,2L)).hasMessageContaining("尚未提交生效");
  }
  private void acceptedCopies() {
    jdbc.update("UPDATE lp_quote_tech_task SET source_system='QUOTE_ADMIN_DIRECT',oa_flow_id=NULL,oa_dispatch_message_id=NULL,"
        + "oa_assignment_version=0,external_task_id=NULL,external_task_status=NULL");
    jdbc.update("DELETE FROM lp_quote_tech_oa_recipient");
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=1,source_sequence='S1' WHERE id=81");
    jdbc.update("""
        INSERT INTO lp_quote_bom_supplement_version VALUES
        (80,NULL,2,?,7,'COMMERCIAL','PART','PRINT','APPROVED',1,1,'composition'),
        (90,80,2,?,7,'COMMERCIAL','PART','PRINT','APPROVED',1,2,'composition'),
        (100,90,2,?,7,'COMMERCIAL','PART','PRINT','APPROVED',1,3,'composition')
        """,MONTH,MONTH,MONTH);
    jdbc.update("""
        INSERT INTO lp_electronic_drawing_source_node
        (id,supplement_version_id,match_status,technical_item_no,drawing_code,qty,source_sequence,corrected_from_source_node_id)
        VALUES(91,90,'TECH_OUTSOURCE','OLD-P','PRINT',1,'S1',81),(101,100,'TECH_OUTSOURCE','OLD-P','PRINT',1,'S1',91)
        """);
  }

  @Test void unrelatedAutomaticQuantityDoesNotInvalidateApprovedSupplies() {
    acceptedCopies();
    jdbc.update("""
        INSERT INTO lp_electronic_drawing_source_node
        (id,supplement_version_id,match_status,drawing_code,qty,source_sequence,corrected_from_source_node_id)
        VALUES(82,80,'AUTO_MATCHED','PART2',1,'S2',NULL),(92,90,'AUTO_MATCHED','PART2',3,'S2',82),
              (102,100,'AUTO_MATCHED','PART2',3,'S2',92)
        """);
    jdbc.update("""
        INSERT INTO lp_quote_bom_supplement_detail VALUES
        (80,81,'E_DRAWING','/root/tech/',1,1),(90,91,'E_DRAWING','/root/tech/',1,1),
        (80,82,'E_DRAWING','/root/auto/',1,1),(90,92,'E_DRAWING','/root/auto/',3,3)
        """);
    // 未按用量变更生成完整树，不能只看技术行相同就复用。
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("EDITING");
    jdbc.update("""
        UPDATE lp_quote_bom_supplement_version
        SET composition_fingerprint=SHA2('composition:{/root/auto/=3.0000000000000000}',256)
        WHERE id IN (90,100)
        """);
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("ACCEPTED");
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=4 WHERE id IN (92,102)");
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("EDITING");
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=3 WHERE id IN (92,102)");
    jdbc.update("UPDATE lp_quote_bom_supplement_detail SET path='/root/auto/tech/' WHERE source_electronic_node_id IN (81,91)");
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("EDITING");
    jdbc.update("UPDATE lp_quote_bom_supplement_detail SET path='/root/tech/' WHERE source_electronic_node_id IN (81,91)");
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=2 WHERE id IN (91,101)");
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("EDITING");
  }

  @Test void identicalRechecksKeepTheSubmittedSourceOnlyAcrossCompleteCopiesOfThisProduct() {
    acceptedCopies();
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("ACCEPTED");
    for (String change : List.of("qty=2","technical_item_no='CHANGED'","match_status='TECH_PURCHASE'",
        "corrected_from_source_node_id=NULL")) {
      jdbc.update("UPDATE lp_electronic_drawing_source_node SET " + change + " WHERE id=91");
      assertThat(approval.status(2L, MONTH, 100L)).as(change).isEqualTo("EDITING");
      jdbc.update("UPDATE lp_electronic_drawing_source_node SET qty=1,technical_item_no='OLD-P',"
          + "match_status='TECH_OUTSOURCE',corrected_from_source_node_id=81 WHERE id=91");
    }
    jdbc.update("UPDATE lp_quote_bom_supplement_version SET oa_form_item_id=99 WHERE id=90");
    assertThat(approval.status(2L, MONTH, 100L)).isEqualTo("EDITING");
  }

  @Test void historicalMonthUnmarkedSourcesAndOtherProductsKeepOriginalScope() {
    assertThatCode(()->approval.requireForPublication(1L,99L)).doesNotThrowAnyException();
    jdbc.update("UPDATE lp_quote_bom_preparation_record SET cost_period_month='2026-11'");
    assertThatCode(()->approval.requireForPublication(1L,null)).doesNotThrowAnyException();
    jdbc.update("UPDATE lp_electronic_drawing_source_node SET match_status='MATCHED'");
    assertThat(status()).isNull();
    assertThat(top().pendingModules()).contains("MANUFACTURING");
  }
}
