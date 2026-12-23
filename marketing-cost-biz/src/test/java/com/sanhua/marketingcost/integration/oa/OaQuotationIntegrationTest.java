package com.sanhua.marketingcost.integration.oa;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.pricing.SupplierPriceReviewContext;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.Set;
import java.util.ArrayList;
import java.sql.SQLException;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.mock.mockito.SpyBean;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

@Tag("integration")
@AutoConfigureMockMvc
@TestPropertySource(
    properties = {
      "monthly.reprice.go-live-months.COMMERCIAL=2026-10",
      "integration.oa.mode=MOCK",
      "integration.oa.environment=I01_TEST",
          "integration.oa.clients.test.source-system=WEAVER",
      "integration.oa.clients.test.environment=I01_TEST",
      "integration.oa.clients.test.mode=MOCK",
      "integration.oa.clients.test.business-units=COMMERCIAL",
      "integration.oa.clients.test.secret=i01-test-only-token-at-least-32-characters"
    })
class OaQuotationIntegrationTest extends BomMapperTestBase {
  static final String URL = "/open-api/v1/oa/quotation-requests";
  static final String TOKEN = "Bearer i01-test-only-token-at-least-32-characters";
  static final OaPeer PEER = new OaPeer("WEAVER", "I01_TEST", Set.of("COMMERCIAL"));
  @Autowired OaQuotationService service;
  @Autowired JdbcTemplate jdbc;
  @Autowired MockMvc http;
  @Autowired ObjectMapper json;
  @Autowired com.sanhua.marketingcost.service.quotefinal.QuoteFinalSubmissionService finalSubmission;
  @Autowired com.sanhua.marketingcost.service.costing.ProductCostingContextResolver costingContexts;
  @Autowired QuotationPriceSessions priceSessions;
  @Autowired MonthlyOdsPriceSource odsPrices;
  @SpyBean OaMessageRepository repository;
  @Autowired com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalReturnClient returnClient;

  @Test void mainDataNodePersistsOnReceiveAndChangesOnRevisionOfTheSameFlow() throws Exception {
    var source = request(1);
    var main = source.withObject("/mainData");
    main.put("rejectNodeid", "1313853632869564681");
    var receipt = service.receive(PEER, source.toString());
    long formId = receipt.at("/data/quoteId").asLong();
    String query = "SELECT reject_to_node_id FROM lp_oa_quote_document WHERE oa_form_id=?";
    assertThat(jdbc.queryForObject(query, String.class, formId)).isEqualTo("1313853632869564681");
    main.put("rejectNodeid", "000024");
    service.receive(PEER, source.toString());
    assertThat(jdbc.queryForObject(query, String.class, formId)).isEqualTo("000024");
    main.remove("rejectNodeid");
    service.receive(PEER, source.toString());
    assertThat(jdbc.queryForObject(query, String.class, formId)).isEqualTo("000024");
  }

  @Test void rejectionNodeCanBeAddedAndUpdatedOnTheSameWorkflow() throws Exception {
    var source = request(1);
    var response = http.perform(post(URL).header("Authorization", TOKEN)
        .contentType("application/json").content(source.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
        .andReturn();
    var received = json.readTree(response.getResponse().getContentAsByteArray());
    long formId = received.at("/data/quoteId").asLong();
    assertThat(jdbc.queryForObject("SELECT reject_to_node_id FROM lp_oa_quote_document WHERE oa_form_id=?",
        String.class, formId)).isNull();
    var corrected = source.deepCopy().put("rejectNodeid", "001327000000123456789");
    var revised = service.receive(PEER, corrected.toString());
    assertThat(revised).isEqualTo(received);
    String savedNode = jdbc.queryForObject("SELECT reject_to_node_id FROM lp_oa_quote_document WHERE oa_form_id=?",
        String.class, formId);
    assertThat(savedNode).isEqualTo("001327000000123456789");
    var rejection = returnClient.previewRejection(source.path("requestId").asText(), "001001", savedNode);
    assertThat(rejection.path("RejectToNodeid").asText()).isEqualTo("001327000000123456789");
    assertThat(rejection.has("rejectNodeid")).isFalse();
    assertThat(service.receive(PEER, corrected.toString())).isEqualTo(revised);
    service.receive(PEER, corrected.put("rejectNodeid", "OTHER").toString());
    service.receive(PEER, source.toString());
    assertThat(jdbc.queryForObject("SELECT reject_to_node_id FROM lp_oa_quote_document WHERE oa_form_id=?",
        String.class, formId)).isEqualTo("OTHER");
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, source.path("requestId").asText())).isEqualTo(source.toString());
  }

  @AfterEach
  void resetSpy() {
    reset(repository);
  }

  ObjectNode request(int n) throws Exception {
    var r = OaQuotationRequestMapperTest.sample(n);
    String id = UUID.randomUUID().toString();
    return r.put("requestId", "REQ-" + id)
        .put("formNo", "I01-" + id);
  }

  @Test
  void srNewDetailRevisionChangesOnlyRealInputsAndKeepsTheSameProductAcrossAliases()
      throws Exception {
    var source = OaQuotationRequestMapperTest.srNewDetailPush(6);
    String id = "SR-NEW-" + UUID.randomUUID();
    source.put("requestId", id).put("formNo", id);
    source.withObject("/mainData").remove("sftghwshxs");
    String raw = source.toString();
    var response = http.perform(post(URL).header("Authorization", TOKEN)
            .contentType("application/json").content(raw))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
        .andExpect(jsonPath("$.data.inputStatus").value("BLOCKED"))
        .andExpect(jsonPath("$.data.itemMappings[0].tableKey").value("新品明细表"))
        .andExpect(jsonPath("$.data.itemMappings[0].rowId").value("000000000000000017"))
        .andReturn();
    var receipt = json.readTree(response.getResponse().getContentAsByteArray());
    long formId = receipt.at("/data/quoteId").asLong();
    long itemId = receipt.at("/data/itemMappings/0/quoteItemId").asLong();
    assertThat(service.receive(PEER, raw)).isEqualTo(receipt);
    assertThat(jdbc.queryForObject("SELECT source_field_path FROM lp_oa_form_item_extra_field "
        + "WHERE oa_form_item_id=? AND field_code='yjnylwz'", String.class, itemId))
        .isEqualTo("detailData[0].xpmxb.yjnylwz");
    jdbc.update("""
        INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,
          business_unit_type,workspace_status,current_step,lock_version)
        VALUES (?,?,?,'2026-10','COMMERCIAL','SUCCESS','DONE',1)
        """, id, itemId, "SR-MODEL");

    var row = (ObjectNode) source.at("/detailData/0");
    row.withObject("/xpmxb").put("yjnylwz", "3.500");
    assertThat(service.receive(PEER, source.toString())).isEqualTo(receipt);
    assertThat(jdbc.queryForObject("SELECT annual_volume FROM oa_form_item WHERE id=?",
        BigDecimal.class, itemId)).isEqualByComparingTo("3.5");
    String state = "SELECT workspace_status,lock_version FROM lp_quote_costing_workspace WHERE oa_form_item_id=?";
    assertThat(jdbc.queryForMap(state, itemId)).containsEntry("workspace_status", "STALE")
        .containsEntry("lock_version", 2);

    row.put("tableKey", "明细表2").set("fields", row.remove("xpmxb"));
    var canonical = service.receive(PEER, source.toString());
    assertThat(canonical.at("/data/quoteId").asLong()).isEqualTo(formId);
    assertThat(canonical.at("/data/itemMappings/0/quoteItemId").asLong()).isEqualTo(itemId);
    assertThat(canonical.at("/data/itemMappings/0/tableKey").asText()).isEqualTo("明细表2");
    assertThat(jdbc.queryForMap(state, itemId)).containsEntry("lock_version", 2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form_item WHERE oa_form_id=?",
        Integer.class, formId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, id)).isEqualTo(raw);
  }

  @Test
  void sc006FirstSelectedDivisionCanBeRevisedWithoutLosingAnyHandoffOrProduct() throws Exception {
    var source = request(2);
    var main = source.withObject("/mainData");
    main.remove("syb");
    main.putArray("sybdx").add("商用四通阀事业部").add("电子产品事业部").add("商用部品事业部");
    var original = source.toString();
    var receipt = service.receive(PEER, original);
    assertThat(receipt.at("/data/inputStatus").asText()).isEqualTo("PENDING");
    assertThat(service.receive(PEER, original)).isEqualTo(receipt);
    long formId = receipt.at("/data/quoteId").asLong();
    String division = "SELECT source_business_division FROM oa_form WHERE id=?";
    assertThat(jdbc.queryForObject(division, String.class, formId)).isEqualTo("商用四通阀事业部");
    var routing = new com.sanhua.marketingcost.service.quotefinal.QuoteFinalSubmissionRepository(jdbc);
    assertThat(routing.selectedDivisions(formId))
        .containsExactly("商用四通阀事业部", "电子产品事业部", "商用部品事业部");
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, source.path("requestId").asText())).isEqualTo(original);

    main.putArray("sybdx").add("电子产品事业部").add("商用四通阀事业部");
    var updated = service.receive(PEER, source.toString());
    assertThat(updated.at("/data/itemMappings")).isEqualTo(receipt.at("/data/itemMappings"));
    assertThat(jdbc.queryForObject(division, String.class, formId)).isEqualTo("电子产品事业部");
    assertThat(routing.selectedDivisions(formId)).containsExactly("电子产品事业部", "商用四通阀事业部");
  }

  @Test
  void sc006AlreadyReceivedWithoutSybCanCostFromLatestOriginalWithoutReingestion() throws Exception {
    var source = request(2);
    var main = source.withObject("/mainData");
    main.remove("syb");
    main.putArray("sybdx").add("电子产品事业部").add("商用部品事业部");
    var receipt = service.receive(PEER, source.toString());
    long formId = receipt.at("/data/quoteId").asLong();
    long itemId = receipt.at("/data/itemMappings/0/quoteItemId").asLong();
    // 上一版保存了原文和产品行，单头事业部留空。重试核算不能要求营业重新发起。
    jdbc.update("UPDATE oa_form SET source_business_division=NULL WHERE id=?", formId);
    var request = new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(
        source.path("formNo").asText(), itemId, "2026-10", "admin", false);
    assertThat(costingContexts.resolve(request).item().getId()).isEqualTo(itemId);
    assertThat(jdbc.queryForObject("SELECT source_business_division FROM oa_form WHERE id=?",
        String.class, formId)).isNull();

    main.putArray("sybdx");
    var removed = service.receive(PEER, source.toString());
    assertThat(removed.at("/data/inputStatus").asText()).isEqualTo("PENDING");
    assertThat(costingContexts.resolve(request).item().getId()).isEqualTo(itemId);
    assertThat(jdbc.queryForObject("SELECT source_business_division FROM oa_form WHERE id=?",
        String.class, formId)).isNull();
  }

  @Test
  void sc006WithoutEitherDivisionFieldCanEnterCostingAndRetainsItsOriginalHeader() throws Exception {
    var source = request(2);
    var main = source.withObject("/mainData");
    main.remove("syb");
    main.remove("sybdx");
    main.put("sqbm", "亚太营销本部").put("sqcs", "华南业务部");
    var original = source.toString();
    var receipt = service.receive(PEER, original);
    assertThat(receipt.at("/data/inputStatus").asText()).isEqualTo("PENDING");
    long itemId = receipt.at("/data/itemMappings/0/quoteItemId").asLong();
    var request = new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(
        source.path("formNo").asText(), itemId, "2026-10", "admin", false);
    assertThat(costingContexts.resolve(request).item().getId()).isEqualTo(itemId);
    assertThat(jdbc.queryForObject("SELECT source_business_division FROM oa_form WHERE id=?",
        String.class, receipt.at("/data/quoteId").asLong())).isNull();
    assertThat(service.receive(PEER, original)).isEqualTo(receipt);
  }

  @Test
  void srDivisionFormatChangesKeepTheSavedWorkspaceAndRealChangesInvalidateIt() throws Exception {
    var source = OaQuotationRequestMapperTest.srBatchPush();
    String id = "SR-DIV-" + UUID.randomUUID();
    source.put("requestId", id).put("formNo", id);
    var main = source.withObject("/mainData");
    main.put("sftghwshxs", "否").putArray("sssybdx")
        .add("电子产品事业部").add("商用部品事业部").add("商用四通阀事业部");
    String raw = source.toString();
    var response = http.perform(post(URL).header("Authorization", TOKEN)
            .contentType("application/json").content(raw))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
        .andExpect(jsonPath("$.data.status").value("SUCCEEDED")).andReturn();
    var receipt = json.readTree(response.getResponse().getContentAsByteArray());
    var rows = receipt.at("/data/itemMappings");
    assertThat(rows).hasSize(3);
    assertThat(service.receive(PEER, raw)).isEqualTo(receipt);
    long formId = receipt.at("/data/quoteId").asLong();
    long itemId = rows.get(0).path("quoteItemId").asLong();
    String divisions = "SELECT source_business_division FROM oa_form WHERE id=?";
    assertThat(jdbc.queryForObject(divisions, String.class, formId))
        .isEqualTo("电子产品事业部、商用部品事业部、商用四通阀事业部");
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, id)).isEqualTo(raw);
    jdbc.update("""
        INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,
          business_unit_type,workspace_status,current_step,lock_version)
        VALUES (?,?,?,'2026-10','COMMERCIAL','SUCCESS','DONE',1)
        """, id, itemId, "SR-MATERIAL-1");
    String state = "SELECT workspace_status,lock_version FROM lp_quote_costing_workspace WHERE oa_form_item_id=?";

    main.put("sssybdx", "电子产品事业部、商用部品事业部、商用四通阀事业部");
    assertThat(service.receive(PEER, source.toString()).at("/data/itemMappings")).isEqualTo(rows);
    assertThat(jdbc.queryForMap(state, itemId)).containsEntry("workspace_status", "SUCCESS")
        .containsEntry("lock_version", 1);

    main.putArray("sssybdx").add("商用四通阀事业部").add(123);
    http.perform(post(URL).header("Authorization", TOKEN).contentType("application/json").content(source.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("REJECTED"))
        .andExpect(jsonPath("$.data.errors[0].field").value("mainData.sssybdx[1]"));
    assertThat(jdbc.queryForObject(divisions, String.class, formId))
        .isEqualTo("电子产品事业部、商用部品事业部、商用四通阀事业部");

    main.putArray("sssybdx").add("商用四通阀事业部");
    var revised = service.receive(PEER, source.toString());
    assertThat(revised.at("/data/quoteId").asLong()).isEqualTo(formId);
    assertThat(revised.at("/data/itemMappings")).isEqualTo(rows);
    assertThat(jdbc.queryForObject(divisions, String.class, formId)).isEqualTo("商用四通阀事业部");
    assertThat(jdbc.queryForMap(state, itemId)).containsEntry("workspace_status", "STALE")
        .containsEntry("lock_version", 2);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class, id)).isOne();
  }

  @Test
  void srBatchOaPushPersistsThreeProductsOriginalFieldsAndOneStableReceipt() throws Exception {
    var source = OaQuotationRequestMapperTest.srBatchPush();
    String identity = UUID.randomUUID().toString();
    source.put("requestId", "SR-COMPAT-" + identity).put("formNo", "SR-COMPAT-" + identity);
    ((ObjectNode) source.path("mainData")).putObject("oaAdditionalField").put("value", "保留原值");
    String raw = source.toString();
    var response = http.perform(post(URL).header("Authorization", TOKEN)
        .contentType("application/json").content(raw))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
        .andReturn();
    var result = json.readTree(response.getResponse().getContentAsByteArray());
    long formId = result.at("/data/quoteId").asLong();
    assertThat(jdbc.queryForObject("SELECT copper_price FROM oa_form WHERE id=?",
        java.math.BigDecimal.class, formId)).isEqualByComparingTo("107215.00");
    assertThat(result.at("/data/itemMappings")).hasSize(3);
    for (var mapping : result.at("/data/itemMappings")) {
      assertThat(mapping.path("tableKey").asText()).isEqualTo("批量品明细表");
      long itemId = mapping.path("quoteItemId").asLong();
      String number = mapping.path("rowId").asText().substring("SR-BATCH-".length());
      assertThat(jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?",
          String.class, itemId)).isEqualTo("SR-MATERIAL-" + number);
      assertThat(jdbc.queryForObject("SELECT shipping_fee FROM oa_form_item WHERE id=?",
          java.math.BigDecimal.class, itemId)).isEqualByComparingTo("0.3738");
      assertThat(jdbc.queryForObject("SELECT source_field_path FROM lp_oa_form_item_extra_field "
          + "WHERE oa_form_item_id=? AND field_code='lh'", String.class, itemId))
          .endsWith(".plpmxb.lh");
    }
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, source.path("requestId").asText())).isEqualTo(raw);
    var login = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
        "admin", null, java.util.List.of());
    login.setDetails(java.util.Map.of("businessUnitType", "COMMERCIAL"));
    var context = org.springframework.security.core.context.SecurityContextHolder.createEmptyContext();
    context.setAuthentication(login);
    org.springframework.security.core.context.SecurityContextHolder.setContext(context);
    try {
      var submission = finalSubmission.status(source.path("formNo").asText(), "2026-10",
          new com.sanhua.marketingcost.service.technicaldata.TechnicalDataActor(1L, "admin", Set.of("*:*:*")));
      assertThat(submission.canConfirm()).isFalse();
      assertThat(submission.costs()).hasSize(3).allSatisfy(cost -> {
        assertThat(cost.status()).isEqualTo("NOT_READY");
        assertThat(cost.message()).contains("海外销售标识");
      });
    } finally {
      org.springframework.security.core.context.SecurityContextHolder.clearContext();
    }
    assertThat(service.receive(PEER, raw)).isEqualTo(result);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?",
        Integer.class, source.path("formNo").asText())).isEqualTo(1);
  }

  @Test
  @org.springframework.test.context.jdbc.Sql("/fixtures/oa-annual-usage-supplier-schema.sql")
  void srBatchAnnualUsagePersistsAndFeedsTheRealTierPriceSession() throws Exception {
    var source = OaQuotationRequestMapperTest.srBatchPush();
    String identity = "SR-ANNUAL-" + UUID.randomUUID();
    source.put("requestId", identity).put("formNo", identity);
    ((ObjectNode) source.path("mainData")).put("sftghwshxs", "是");
    String material = "ANNUAL-" + UUID.randomUUID();
    // Monthly bands: 1,070/year matches [0,100); 1,890/year matches [100,200).
    for (var band : new String[][] {{"0", "100", "20"}, {"100", "200", "10"}, {"200", null, "5"}}) {
      jdbc.update("INSERT INTO ods_sy_v_mm_material_jt_price_cg05_df "
          + "(company_name,material_code,material_name,spec,supply_code,supply_name,unit,price,eff_date,exp_date,source,jieti_down,jieti_up,dt) "
          + "VALUES('浙江三花商用制冷有限公司',?,'annual fixture','SPEC','ANNUAL-S1','annual fixture','只',?,'2026-01-01','2026-12-31','SR-ANNUAL',?,?,'2026-10-24')",
          material, new BigDecimal(band[2]), new BigDecimal(band[0]), band[1] == null ? null : new BigDecimal(band[1]));
    }
    long monthlyBefore = jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price", Long.class);
    var response = http.perform(post(URL).header("Authorization", TOKEN)
        .contentType("application/json").content(source.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED")).andReturn();
    var receipt = json.readTree(response.getResponse().getContentAsByteArray());
    for (var mapping : receipt.at("/data/itemMappings")) {
      long itemId = mapping.path("quoteItemId").asLong();
      boolean third = mapping.path("rowId").asText().endsWith("3");
      String annual = third ? "0.1890" : "0.1070";
      assertThat(jdbc.queryForObject("SELECT annual_volume FROM oa_form_item WHERE id=?", BigDecimal.class, itemId))
          .isEqualByComparingTo(annual);
      assertThat(jdbc.queryForObject("SELECT support_qty FROM oa_form_item WHERE id=?", BigDecimal.class, itemId))
          .isEqualByComparingTo(annual);
      String product = jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?", String.class, itemId);
      var session = priceSessions.open(new QuotationPriceSessions.Request(identity, "COMMERCIAL", product,
          "2026-10", LocalDateTime.of(2026, 10, 25, 0, 0),
          new SupplierPriceReviewContext(itemId).forOrganization("210"), new QuotationPriceSession.Scope()));
      assertThat(session.context().annualUsage().unit()).isEqualTo("TEN_THOUSAND_PIECES");
      var pieces = session.context().annualUsage().piecesIfKnown();
      assertThat(pieces).isEqualByComparingTo(third ? "1890" : "1070");
      var request = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.of(2026, 10),
          "COMMERCIAL", material, "SPEC", "只", "CNY", TaxBasis.EXCLUDED, null), "210",
          NonCuConditions.empty(), new BigDecimal("999"), pieces);
      var candidates = odsPrices.tiers(session.context(), Set.of(request));
      assertThat(candidates.problems()).isEmpty();
      assertThat(candidates.values().get(request).selection().fact().price()).isEqualByComparingTo(third ? "10" : "20");
    }
    assertThat(service.receive(PEER, source.toString())).isEqualTo(receipt);
    long formId = receipt.at("/data/quoteId").asLong();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_form_item_extra_field WHERE oa_form_id=? AND field_code='ANNUAL_VOLUME_UNIT'",
        Integer.class, formId)).isEqualTo(3);
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, identity)).isEqualTo(source.toString());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price", Long.class)).isEqualTo(monthlyBefore);

    var corrected = source.deepCopy();
    ((ObjectNode) corrected.at("/detailData/0/plpmxb")).put("yjnylwz", "0.1890");
    assertThat(service.receive(PEER, corrected.toString())).isEqualTo(receipt);
    long correctedItem = receipt.at("/data/itemMappings/0/quoteItemId").asLong();
    assertThat(jdbc.queryForObject("SELECT support_qty FROM oa_form_item WHERE id=?", BigDecimal.class, correctedItem))
        .isEqualByComparingTo("0.1890");
    var correctedSession = priceSessions.open(new QuotationPriceSessions.Request(identity, "COMMERCIAL", "SR-MATERIAL-1",
        "2026-10", LocalDateTime.of(2026, 10, 25, 0, 0),
        new SupplierPriceReviewContext(correctedItem).forOrganization("210"), new QuotationPriceSession.Scope()));
    assertThat(correctedSession.context().annualUsage().piecesIfKnown()).isEqualByComparingTo("1890");
  }

  @Test
  void srIntermediateSalesFieldIsSavedAndUsedByTheRealCostingContext() throws Exception {
    for (String flag : new String[] {"是", "否"}) {
      var source = OaQuotationRequestMapperTest.srBatchPush();
      String identity = "SR-SALES-" + UUID.randomUUID();
      source.put("requestId", identity).put("formNo", identity);
      ((ObjectNode) source.path("mainData")).put("sftghwshxszjzd", flag);
      var response = http.perform(post(URL).header("Authorization", TOKEN)
          .contentType("application/json").content(source.toString()))
          .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
          .andExpect(jsonPath("$.data.inputStatus").value("PENDING")).andReturn();
      var result = json.readTree(response.getResponse().getContentAsByteArray());
      long formId = result.at("/data/quoteId").asLong();
      long itemId = result.at("/data/itemMappings/0/quoteItemId").asLong();
      assertThat(jdbc.queryForObject("SELECT overseas_sales_mode FROM oa_form WHERE id=?",
          String.class, formId)).isEqualTo(flag);
      assertThat(jdbc.queryForObject("SELECT field_value FROM lp_oa_form_header_extra_field "
          + "WHERE oa_form_id=? AND field_code='sftghwshxszjzd'", String.class, formId)).isEqualTo(flag);
      var context = costingContexts.resolve(new com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest(
          identity, itemId, "2026-10", "admin", false));
      assertThat(context.form().getOverseasSalesMode()).isEqualTo(flag);
      String raw = jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
          String.class, identity);
      assertThat(json.readTree(raw)).isEqualTo(source);
    }
  }

  @Test
  void sixFormsPersistAllSourceFieldsAndReturnMappings() throws Exception {
    for (int n = 1; n <= 6; n++) {
      var r = request(n);
      JsonNode result = service.receive(PEER, r.toString());
      var d = result.path("data");
      assertThat(result.path("code").asText()).isEqualTo("0");
      assertThat(d.path("status").asText()).isEqualTo("SUCCEEDED");
      long id = d.path("quoteId").asLong(),
          item = d.path("itemMappings").get(0).path("quoteItemId").asLong();
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM lp_oa_form_header_extra_field WHERE oa_form_id=?",
                  Integer.class,
                  id))
          .isEqualTo(r.path("mainData").size());
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM lp_oa_form_item_extra_field WHERE oa_form_item_id=? AND"
                      + " source_field_path LIKE 'detailData[0].fields.%'",
                  Integer.class, item))
          .isEqualTo(r.path("detailData").get(0).path("fields").size());
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM lp_quote_bom_status WHERE oa_form_item_id=?",
                  Integer.class,
                  item))
          .isEqualTo(1);
      assertThat(
              jdbc.queryForObject(
                  "SELECT business_unit_type FROM oa_form WHERE id=?", String.class, id))
          .isEqualTo("COMMERCIAL");
      assertThat(d.path("itemMappings").get(0).path("rowId"))
          .isEqualTo(r.path("detailData").get(0).path("rowId"));
      assertThat(service.receive(PEER, r.toString())).isEqualTo(result);
    }
  }

  @Test
  void sc006ReceivesOptionalPreliminaryBoardTenderFieldAndKeepsItsSourceValue()
      throws Exception {
    for (String preliminary : new String[] {null, "是", "否"}) {
      var source = request(2);
      var main = (ObjectNode) source.path("mainData");
      main.remove("sfzbxqjzdbhcp");
      if (preliminary == null) main.remove("ywycbqrsfzbxqjzdbhc");
      else main.put("ywycbqrsfzbxqjzdbhc", preliminary);

      var response =
          http.perform(
                  post(URL)
                      .header("Authorization", TOKEN)
                      .contentType("application/json")
                      .content(source.toString()))
              .andExpect(status().isOk())
              .andExpect(jsonPath("$.code").value("0"))
              .andReturn();
      var result = json.readTree(response.getResponse().getContentAsByteArray());
      long formId = result.at("/data/quoteId").asLong();
      assertThat(jdbc.queryForObject("SELECT board_tender FROM oa_form WHERE id=?", Object.class, formId))
          .isNull();
      var savedValues =
          jdbc.queryForList(
              "SELECT field_value FROM lp_oa_form_header_extra_field WHERE oa_form_id=? AND field_code=?",
              String.class,
              formId,
              "ywycbqrsfzbxqjzdbhc");
      if (preliminary == null) assertThat(savedValues).isEmpty();
      else assertThat(savedValues).containsExactly(preliminary);
      assertThat(service.receive(PEER, source.toString())).isEqualTo(result);
      assertThat(
              jdbc.queryForObject(
                  "SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class, source.path("formNo").asText()))
          .isEqualTo(1);
    }
  }

  @Test
  void numericStringsAreSavedExactlyAndTheOriginalJsonRemainsTextual() throws Exception {
    var source = request(2);
    ((ObjectNode) source.path("mainData")).put("hl", "6.8000").put("hsstjjhs", "120000.00");
    ((ObjectNode) source.path("detailData").get(0)).put("rowIndex", "1");
    ((ObjectNode) source.path("detailData").get(0).path("fields"))
        .put("ysfyz", "0.7534").put("yjnylwz", "0.766");
    var response = http.perform(post(URL).header("Authorization", TOKEN)
            .contentType("application/json").content(source.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
        .andReturn();
    var result = json.readTree(response.getResponse().getContentAsByteArray());
    long formId = result.at("/data/quoteId").asLong();
    long itemId = result.at("/data/itemMappings/0/quoteItemId").asLong();
    assertThat(jdbc.queryForObject("SELECT exchange_rate FROM oa_form WHERE id=?", java.math.BigDecimal.class, formId))
        .isEqualByComparingTo("6.8000");
    assertThat(jdbc.queryForObject("SELECT shipping_fee FROM oa_form_item WHERE id=?", java.math.BigDecimal.class, itemId))
        .isEqualByComparingTo("0.7534");
    var raw = jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, source.path("requestId").asText());
    assertThat(json.readTree(raw).at("/mainData/hl").isTextual()).isTrue();
    assertThat(json.readTree(raw).at("/mainData/hl").textValue()).isEqualTo("6.8000");
    assertThat(service.receive(PEER, source.toString())).isEqualTo(result);
  }

  @Test
  void missingOaPackagingDoesNotRejectOrChangeTheFinishedProductIdentity() throws Exception {
    var source = request(2);
    var fields = (ObjectNode) source.path("detailData").get(0).path("fields");
    fields.put("lh", "1145100050625");
    fields.remove("bzfs");
    fields.remove("bzfsx");
    var response = http.perform(post(URL).header("Authorization", TOKEN)
            .contentType("application/json").content(source.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
        .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
        .andReturn();
    var result = json.readTree(response.getResponse().getContentAsByteArray());
    long itemId = result.at("/data/itemMappings/0/quoteItemId").asLong();
    assertThat(jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?", String.class, itemId))
        .isEqualTo("1145100050625");
    assertThat(jdbc.queryForObject("SELECT package_method FROM oa_form_item WHERE id=?", Object.class, itemId))
        .isNull();
    assertThat(jdbc.queryForObject("SELECT product_code FROM lp_quote_bom_status WHERE oa_form_item_id=?",
        String.class, itemId)).isEqualTo("1145100050625");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_form_item_extra_field WHERE oa_form_item_id=? "
        + "AND field_code IN ('bzfs','bzfsx')", Integer.class, itemId)).isZero();
    assertThat(service.receive(PEER, source.toString())).isEqualTo(result);
  }

  @Test
  void sparseOaProductFieldsAreAcceptedAndMissingCostsStayNull() throws Exception {
    var source = request(2);
    ((ObjectNode) source.path("detailData").get(0).path("fields"))
        .retain("cpmc", "khbm", "lh", "shxh", "ysfyz", "yjnylwz", "cyl");
    var response = http.perform(post(URL).header("Authorization", TOKEN)
            .contentType("application/json").content(source.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
        .andExpect(jsonPath("$.data.status").value("SUCCEEDED"))
        .andReturn();
    var result = json.readTree(response.getResponse().getContentAsByteArray());
    long itemId = result.at("/data/itemMappings/0/quoteItemId").asLong();
    var stored = jdbc.queryForMap("SELECT total_with_ship,total_no_ship,material_cost,labor_cost "
        + "FROM oa_form_item WHERE id=?", itemId);
    assertThat(stored.values()).containsOnlyNulls();
    var raw = jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, source.path("requestId").asText());
    assertThat(json.readTree(raw)).isEqualTo(source);
    assertThat(service.receive(PEER, source.toString())).isEqualTo(result);
  }

  @Test
  void businessRejectionReturnsHttp200AndDoesNotCreateAQuotation() throws Exception {
    var source = request(2);
    ((ObjectNode) source.path("mainData")).put("hl", "无法解析的汇率");
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
        com.sanhua.marketingcost.integration.logging.ExternalInterfaceLog.class);
    var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      http.perform(post(URL).header("Authorization", TOKEN)
              .contentType("application/json").content(source.toString()))
          .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("VALIDATION_FAILED"))
          .andExpect(jsonPath("$.data.status").value("REJECTED"))
          .andExpect(jsonPath("$.data.errors[0].field").value("mainData.hl"));
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class,
          source.path("formNo").asText())).isZero();
      var logged = json.readTree(events.list.getLast().getFormattedMessage());
      assertThat(logged.path("httpStatus").asInt()).isEqualTo(200);
      assertThat(logged.path("businessOutcome").asText()).isEqualTo("REJECTED");
      assertThat(logged.path("businessCode").asText()).isEqualTo("VALIDATION_FAILED");
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @Test
  void correctedAnnualVolumeUpdatesTheSameProductAndCanBeRetried() throws Exception {
    var original = request(2);
    ((ObjectNode) original.path("detailData").get(0).path("fields")).put("yjnylwz", "1");
    var first = service.receive(PEER, original.toString());
    long formId = first.at("/data/quoteId").asLong();
    long itemId = first.at("/data/itemMappings/0/quoteItemId").asLong();
    jdbc.update("""
        INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,
          business_unit_type,workspace_status,current_step,lock_version)
        VALUES (?,?,?,'2026-10','COMMERCIAL','SUCCESS','DONE',1)
        """, original.path("formNo").asText(), itemId, "I01-TEST-PRODUCT");
    var corrected = original.deepCopy();
    ((ObjectNode) corrected.path("detailData").get(0).path("fields")).put("yjnylwz", "2");

    var response = http.perform(post(URL).header("Authorization", TOKEN)
        .contentType("application/json").content(corrected.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0")).andReturn();
    var second = json.readTree(response.getResponse().getContentAsByteArray());
    assertThat(second.at("/data/quoteId").asLong()).isEqualTo(formId);
    assertThat(second.at("/data/itemMappings/0/quoteItemId").asLong()).isEqualTo(itemId);
    assertThat(jdbc.queryForObject("SELECT annual_volume FROM oa_form_item WHERE id=?",
        BigDecimal.class, itemId)).isEqualByComparingTo("2");
    assertThat(service.receive(PEER, corrected.toString())).isEqualTo(second);
    assertThat(jdbc.queryForMap("""
        SELECT workspace_status,stale_reason_code,lock_version FROM lp_quote_costing_workspace
        WHERE oa_form_item_id=?
        """, itemId)).containsEntry("workspace_status", "STALE")
        .containsEntry("stale_reason_code", "OA_REQUIREMENT_UPDATED").containsEntry("lock_version", 2);
    assertThat(jdbc.queryForObject("""
        SELECT m.raw_payload FROM lp_oa_quote_document d JOIN lp_oa_integration_message m ON m.id=d.latest_message_id
        WHERE d.oa_form_id=?
        """, String.class, formId)).isEqualTo(corrected.toString());
    assertThat(jdbc.queryForObject("SELECT raw_payload FROM lp_oa_integration_message WHERE request_id=?",
        String.class, original.path("requestId").asText())).isEqualTo(original.toString());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class,
        original.path("formNo").asText())).isEqualTo(1);
  }

  @Test
  void sameDocumentCanOverwriteHeaderAndReplaceProductRowsWhileRetainingPreviousIdentity() throws Exception {
    var r = request(2);
    var first = service.receive(PEER, r.toString());
    long form = first.path("data").path("quoteId").asLong();
    long item = first.path("data").path("itemMappings").get(0).path("quoteItemId").asLong();
    jdbc.update("""
        INSERT INTO lp_quote_tech_task(task_no,oa_form_id,oa_form_item_id,oa_no,accounting_month,
          business_unit_type,applicable_org_code,task_status,active_lock_key)
        VALUES(?,?,?,?,'2026-10','COMMERCIAL','210','UNASSIGNED',?)
        """, "I01-TASK-" + item, form, item, r.path("formNo").asText(), "ITEM:" + item + ":MONTH:2026-10");
    var changed = r.deepCopy();
    ((ObjectNode) changed.path("mainData")).put("khmc", "修改后的客户");
    ((ObjectNode) changed.path("detailData").get(0)).put("rowId", "RECREATED-ROW");
    var next = service.receive(PEER, changed.toString());
    long newItem = next.at("/data/itemMappings/0/quoteItemId").asLong();
    assertThat(next.at("/data/quoteId").asLong()).isEqualTo(form);
    assertThat(newItem).isPositive().isNotEqualTo(item);
    assertThat(jdbc.queryForObject("SELECT customer FROM oa_form WHERE id=?", String.class, form)).isEqualTo("修改后的客户");
    assertThat(jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? AND deleted=0", Long.class, form)).containsExactly(newItem);
    assertThat(jdbc.queryForObject("SELECT deleted FROM oa_form_item WHERE id=?", Integer.class, item)).isEqualTo(1);
    assertThat(jdbc.queryForObject("""
        SELECT COUNT(*) FROM lp_quote_tech_task WHERE oa_form_item_id=? AND active_flag=0 AND task_status='CANCELLED'
        """, Integer.class, item)).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT external_document_id FROM lp_oa_quote_document WHERE oa_form_id=?", String.class, form)).isEqualTo(r.path("requestId").asText());
    assertThat(jdbc.queryForObject("SELECT source_version FROM lp_oa_quote_document WHERE oa_form_id=?", Long.class, form)).isEqualTo(1L);
    assertThat(service.receive(PEER, r.toString())).isEqualTo(first);
    assertThat(jdbc.queryForList("SELECT id FROM oa_form_item WHERE oa_form_id=? AND deleted=0", Long.class, form)).containsExactly(item);
  }

  @Test
  void correctedOptionalValuesClearAndFailedRevisionDoesNotPartiallyOverwrite() throws Exception {
    var source = request(2);
    ((ObjectNode) source.path("mainData")).put("khmc", "修订前的客户");
    ((ObjectNode) source.at("/detailData/0/fields")).put("yjnylwz", "1");
    var first = service.receive(PEER, source.toString());
    long formId = first.at("/data/quoteId").asLong();
    long itemId = first.at("/data/itemMappings/0/quoteItemId").asLong();
    var changed = source.deepCopy();
    ((ObjectNode) changed.path("mainData")).putNull("khmc");
    ((ObjectNode) changed.at("/detailData/0/fields")).putNull("yjnylwz");
    doThrow(new DataIntegrityViolationException("injected update failure"))
        .when(repository).completeQuotation(anyLong(), anyString());
    assertThatThrownBy(() -> service.receive(PEER, changed.toString()))
        .isInstanceOf(DataIntegrityViolationException.class);
    assertThat(service.receive(PEER, source.toString())).isEqualTo(first);
    assertThat(jdbc.queryForObject("SELECT annual_volume FROM oa_form_item WHERE id=?",
        BigDecimal.class, itemId)).isEqualByComparingTo("1");
    assertThat(jdbc.queryForObject("SELECT customer FROM oa_form WHERE id=?", String.class, formId))
        .isEqualTo("修订前的客户");

    reset(repository);
    assertThat(service.receive(PEER, changed.toString()).at("/data/quoteId").asLong()).isEqualTo(formId);
    assertThat(jdbc.queryForObject("SELECT annual_volume FROM oa_form_item WHERE id=?",
        BigDecimal.class, itemId)).isNull();
    assertThat(jdbc.queryForObject("SELECT customer FROM oa_form WHERE id=?", String.class, formId)).isNull();
    assertThat(jdbc.queryForObject("""
        SELECT COUNT(*) FROM lp_oa_form_item_extra_field WHERE oa_form_item_id=? AND field_code='ANNUAL_VOLUME_UNIT'
        """, Integer.class, itemId)).isZero();
  }

  @Test
  void sameFormNumberWithAnotherOaIdCannotCreateOrOverwriteQuote() throws Exception {
    var r = request(2);
    var first = service.receive(PEER, r.toString());
    var another = r.deepCopy().put("requestId", "ANOTHER-" + UUID.randomUUID());
    http.perform(post(URL).header("Authorization", TOKEN).contentType("application/json").content(another.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("QUOTE_NUMBER_OWNED"));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class, r.path("formNo").asText())).isEqualTo(1);
    assertThat(service.receive(PEER, r.toString())).isEqualTo(first);
  }

  @Test
  void rejectedFirstAttemptCanBeCorrectedAndSubmittedWithSameOaId() throws Exception {
    var r = request(2);
    var invalid = r.deepCopy();
    ((ObjectNode) invalid.path("mainData")).putArray("sqdw").add("invalid");
    http.perform(post(URL).header("Authorization", TOKEN).contentType("application/json").content(invalid.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("REJECTED"));
    assertThat(service.receive(PEER, r.toString()).path("data").path("status").asText()).isEqualTo("SUCCEEDED");
  }

  @Test
  void incompleteSourceIsSavedButBlockedAndNoFakeBomIdentity() throws Exception {
    var r = request(1);
    ((ObjectNode) r.path("mainData")).putNull("cpsyb").putNull("sqsj");
    ((ObjectNode) r.path("detailData").get(0).path("fields")).putNull("lh").putNull("shxh");
    var result = service.receive(PEER, r.toString());
    long id = result.path("data").path("quoteId").asLong();
    assertThat(result.path("data").path("inputStatus").asText()).isEqualTo("BLOCKED");
    assertThat(jdbc.queryForObject("SELECT apply_date FROM oa_form WHERE id=?", Object.class, id))
        .isNull();
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM lp_quote_bom_status WHERE oa_form_id=?", Integer.class, id))
        .isZero();
  }

  @Test
  void concurrentSameRequestCreatesOnlyOneQuote() throws Exception {
    String raw = request(2).toString();
    try (var pool = Executors.newFixedThreadPool(4)) {
      var results =
          java.util.stream.IntStream.range(0, 4)
              .mapToObj(i -> pool.submit(() -> service.receive(PEER, raw)))
              .toList();
      JsonNode first = results.getFirst().get(30, TimeUnit.SECONDS);
      for (var result : results) assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo(first);
    }
  }

  @Test
  void concurrentSameCorrectionWritesOneRevision() throws Exception {
    var original = request(2);
    var first = service.receive(PEER, original.toString());
    var corrected = original.deepCopy();
    ((ObjectNode) corrected.at("/detailData/0/fields")).put("yjnylwz", "2");
    String raw = corrected.toString();
    try (var pool = Executors.newFixedThreadPool(4)) {
      var results = java.util.stream.IntStream.range(0, 4)
          .mapToObj(i -> pool.submit(() -> service.receive(PEER, raw))).toList();
      for (var result : results) assertThat(result.get(30, TimeUnit.SECONDS)).isEqualTo(first);
    }
    assertThat(jdbc.queryForObject("""
        SELECT COUNT(*) FROM lp_oa_integration_message
        WHERE interface_type='QUOTE_REQUEST' AND JSON_UNQUOTE(JSON_EXTRACT(raw_payload,'$.requestId'))=?
        """, Integer.class, original.path("requestId").asText())).isEqualTo(2);
  }

  @Test
  void failedReceiptRollsBackAllBusinessWrites() throws Exception {
    var r = request(2);
    doThrow(new DataIntegrityViolationException("injected"))
        .when(repository)
        .completeQuotation(anyLong(), anyString());
    assertThatThrownBy(() -> service.receive(PEER, r.toString()))
        .isInstanceOf(DataIntegrityViolationException.class);
    verify(repository, times(1)).completeQuotation(anyLong(), anyString());
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM oa_form WHERE oa_no=?",
                Integer.class,
                r.path("formNo").asText()))
        .isZero();
    assertThat(
            jdbc.queryForObject(
                "SELECT COUNT(*) FROM lp_oa_quote_document WHERE external_document_id=?",
                Integer.class,
                r.path("requestId").asText()))
        .isZero();
  }

  @Test
  void concurrentDifferentQuotationsAndReplaysKeepEveryDocumentComplete() throws Exception {
    var requests = new ArrayList<ObjectNode>();
    for (int i = 0; i < 8; i++) requests.add(request(i % 6 + 1));
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(8)) {
      var futures = requests.stream().map(r -> pool.submit(() -> {
        start.await();
        return service.receive(PEER, r.toString());
      })).toList();
      start.countDown();
      for (int i = 0; i < requests.size(); i++) {
        var result = futures.get(i).get(30, TimeUnit.SECONDS);
        assertCompleteSingleReceipt(requests.get(i), result);
        assertThat(service.receive(PEER, requests.get(i).toString())).isEqualTo(result);
      }
    }
  }

  @Test
  void failedDatabaseTransactionStillLeavesRequestAndResponseInDedicatedFileLog() throws Exception {
    var logger = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(
        com.sanhua.marketingcost.integration.logging.ExternalInterfaceLog.class);
    var events = new ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>();
    events.start();
    logger.addAppender(events);
    try {
      assertThat(logger.isAdditive()).isFalse();
      assertThat(logger.getAppender("EXTERNAL_INTERFACE"))
          .isInstanceOf(ch.qos.logback.core.rolling.RollingFileAppender.class);
      var r = request(2);
      doThrow(new DataIntegrityViolationException("test storage failure"))
          .when(repository).completeQuotation(anyLong(), anyString());
      var response = http.perform(post(URL).header("Authorization", TOKEN).contentType("application/json")
              .content(r.toString()))
          .andExpect(status().isServiceUnavailable())
          .andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"))
          .andExpect(header().exists("X-Interface-Call-Id")).andReturn();
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class,
          r.path("formNo").asText())).isZero();
      var logged = json.readTree(events.list.getLast().getFormattedMessage());
      assertThat(logged.at("/request/json/requestId").asText()).isEqualTo(r.path("requestId").asText());
      assertThat(logged.at("/response/json/code").asText()).isEqualTo("STORAGE_UNAVAILABLE");
      assertThat(logged.path("callId").asText()).isEqualTo(response.getResponse().getHeader("X-Interface-Call-Id"));
      assertThat(logged.toString()).doesNotContain(TOKEN.substring(7));
    } finally {
      logger.detachAppender(events);
      events.stop();
    }
  }

  @Test
  void concurrentDifferentDocumentsCannotClaimTheSameQuotationNumber() throws Exception {
    var first = request(1);
    var second = request(1).put("formNo", first.path("formNo").asText());
    var start = new CountDownLatch(1);
    try (var pool = Executors.newFixedThreadPool(2)) {
      var futures = java.util.List.of(first, second).stream().map(r -> pool.submit(() -> {
        start.await();
        return http.perform(post(URL).header("Authorization", TOKEN)
            .contentType("application/json").content(r.toString())).andReturn().getResponse();
      })).toList();
      start.countDown();
      var a = futures.get(0).get(30, TimeUnit.SECONDS);
      var b = futures.get(1).get(30, TimeUnit.SECONDS);
      assertThat(java.util.List.of(a.getStatus(), b.getStatus())).containsExactly(200, 200);
      var results = java.util.List.of(json.readTree(a.getContentAsByteArray()),
          json.readTree(b.getContentAsByteArray()));
      assertThat(results).extracting(result -> result.path("code").asText())
          .containsExactlyInAnyOrder("0", "QUOTE_NUMBER_OWNED");
      for (var result : results) {
        assertThat(result.at("/data/status").asText())
            .isEqualTo("0".equals(result.path("code").asText()) ? "SUCCEEDED" : "REJECTED");
      }
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class,
          first.path("formNo").asText())).isEqualTo(1);
    }
  }

  @Test
  void deadlockAfterBusinessWritesAutomaticallyRetriesTheEntireTransaction() throws Exception {
    var r = request(2);
    doThrow(lockFailure(1213)).doCallRealMethod().when(repository).completeQuotation(anyLong(), anyString());
    var response = http.perform(post(URL).header("Authorization", TOKEN)
        .contentType("application/json").content(r.toString()))
        .andExpect(status().isOk()).andExpect(jsonPath("$.code").value("0"))
        .andReturn().getResponse().getContentAsString();
    assertCompleteSingleReceipt(r, json.readTree(response));
    verify(repository, times(2)).completeQuotation(anyLong(), anyString());
  }

  @Test
  void actualMysqlDeadlockRecoversWithoutCallerResendingEitherQuotation() throws Exception {
    long anchorA = service.receive(PEER, request(1).toString()).at("/data/quoteId").asLong();
    long anchorB = service.receive(PEER, request(1).toString()).at("/data/quoteId").asLong();
    var first = request(2);
    var second = request(3);
    var attempts = new ConcurrentHashMap<String, AtomicInteger>();
    var bothLocked = new CountDownLatch(2);
    doAnswer(invocation -> {
      long messageId = invocation.getArgument(0);
      String requestId = jdbc.queryForObject("SELECT request_id FROM lp_oa_integration_message WHERE id=?",
          String.class, messageId);
      int attempt = attempts.computeIfAbsent(requestId, ignored -> new AtomicInteger()).incrementAndGet();
      if (attempt == 1) {
        boolean isFirst = requestId.equals(first.path("requestId").asText());
        jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, isFirst ? anchorA : anchorB);
        bothLocked.countDown();
        assertThat(bothLocked.await(10, TimeUnit.SECONDS)).isTrue();
        // 两个真实 MySQL 事务以相反顺序锁定既有行，确定触发一次 1213。
        jdbc.queryForObject("SELECT id FROM oa_form WHERE id=? FOR UPDATE", Long.class, isFirst ? anchorB : anchorA);
      }
      return invocation.callRealMethod();
    }).when(repository).completeQuotation(anyLong(), anyString());
    try (var pool = Executors.newFixedThreadPool(2)) {
      var a = pool.submit(() -> service.receive(PEER, first.toString()));
      var b = pool.submit(() -> service.receive(PEER, second.toString()));
      assertCompleteSingleReceipt(first, a.get(30, TimeUnit.SECONDS));
      assertCompleteSingleReceipt(second, b.get(30, TimeUnit.SECONDS));
    }
    assertThat(attempts.values().stream().mapToInt(AtomicInteger::get).sum()).isEqualTo(3);
    verify(repository, times(5)).completeQuotation(anyLong(), anyString()); // 两张预置单 + 两张新单的三次尝试
  }

  @Test
  void lockWaitTimeoutAlsoRetriesAfterRollback() throws Exception {
    var r = request(2);
    doThrow(lockFailure(1205)).doCallRealMethod().when(repository).completeQuotation(anyLong(), anyString());
    assertCompleteSingleReceipt(r, service.receive(PEER, r.toString()));
    verify(repository, times(2)).completeQuotation(anyLong(), anyString());
  }

  @Test
  void persistentDeadlockStopsAfterThreeAttemptsAndLeavesNoPartialDocument() throws Exception {
    var r = request(2);
    doThrow(lockFailure(1213)).when(repository).completeQuotation(anyLong(), anyString());
    http.perform(post(URL).header("Authorization", TOKEN).contentType("application/json").content(r.toString()))
        .andExpect(status().isServiceUnavailable()).andExpect(jsonPath("$.code").value("STORAGE_UNAVAILABLE"));
    verify(repository, times(3)).completeQuotation(anyLong(), anyString());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class,
        r.path("formNo").asText())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_quote_document WHERE external_document_id=?",
        Integer.class, r.path("requestId").asText())).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_integration_message WHERE request_id=?",
        Integer.class, r.path("requestId").asText())).isZero();
  }

  private CannotAcquireLockException lockFailure(int code) {
    return new CannotAcquireLockException("injected rollback", new SQLException("injected", "40001", code));
  }

  private void assertCompleteSingleReceipt(ObjectNode r, JsonNode result) {
    assertThat(result.path("code").asText()).isEqualTo("0");
    long formId = result.at("/data/quoteId").asLong();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form WHERE oa_no=?", Integer.class,
        r.path("formNo").asText())).isEqualTo(1);
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM oa_form_item WHERE oa_form_id=?", Integer.class,
        formId)).isEqualTo(r.path("detailData").size());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_bom_status WHERE oa_form_id=?", Integer.class,
        formId)).isEqualTo(r.path("detailData").size());
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_oa_quote_document WHERE external_document_id=? AND oa_form_id=?",
        Integer.class, r.path("requestId").asText(), formId)).isEqualTo(1);
    assertThat(jdbc.queryForObject("""
        SELECT COUNT(*) FROM lp_oa_integration_message m JOIN lp_oa_integration_attempt a ON a.message_id=m.id
        WHERE m.request_id=? AND m.status='PROCESSED'
        """, Integer.class, r.path("requestId").asText())).isEqualTo(1);
  }

  @Test
  void bearerAndJsonErrorsHaveContractShapeAndNeverLeakCredentials() throws Exception {
    var r = request(2);
    http.perform(post(URL).contentType("application/json").content(r.toString()))
        .andExpect(status().isUnauthorized())
        .andExpect(jsonPath("$.data.status").value("REJECTED"));
    http.perform(
            post(URL).header("Authorization", TOKEN).contentType("application/json").content("{"))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.status").value("REJECTED"));
    ((ObjectNode) r.path("mainData")).putArray("syb").add("非法数组");
    http.perform(
            post(URL)
                .header("Authorization", TOKEN)
                .contentType("application/json")
                .content(r.toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.data.errors[0].field").value("mainData.syb"));
    http.perform(
            post(URL)
                .header("Authorization", TOKEN)
                .contentType("application/json")
                .content(request(2).toString()))
        .andExpect(status().isOk())
        .andExpect(jsonPath("$.code").value("0"))
        .andExpect(jsonPath("$.data.status").value("SUCCEEDED"));
  }
}
