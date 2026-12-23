package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;
import com.fasterxml.jackson.databind.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.service.pricing.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

@Tag("integration")
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,properties={
    "server.address=127.0.0.1","integration.oa-person-directory.enabled=false",
    "integration.oa-person-directory.run-at-startup=false","cms.sync-publish.enabled=false",
    "srm.fixed-price.enabled=false","quote.drawing-verification.enabled=false","price.material-sources.enabled=false"})
class MaterialShapeSwitchIntegrationTest extends OriginalPricingIntegrationTestBase {
  @org.springframework.test.context.DynamicPropertySource
  static void period(org.springframework.test.context.DynamicPropertyRegistry registry) {
    registry.add("monthly.reprice.go-live-months.COMMERCIAL",
        com.sanhua.marketingcost.util.CostPricingPeriodUtils::currentPricingMonth);
  }
  @Autowired JdbcTemplate jdbc;
  @Autowired BomRawHierarchyMapper hierarchy;
  @Autowired BomSettlementRuleMapper rules;
  @Autowired MaterialPriceSourceService catalog;
  @Autowired TestRestTemplate rest;
  @Autowired com.sanhua.marketingcost.service.QuoteProductBomPreparationService preparations;
  @LocalServerPort int port;
  final ObjectMapper json=new ObjectMapper().findAndRegisterModules();
  String token;
  @BeforeEach void login() throws Exception {
    rest.getRestTemplate().setRequestFactory(new org.springframework.http.client.JdkClientHttpRequestFactory());
    String username="shape_"+UUID.randomUUID().toString().substring(0,8),password=UUID.randomUUID().toString();
    jdbc.update("INSERT INTO sys_user(user_name,nick_name,password,business_unit_type,status,del_flag,create_by,create_time,update_by,update_time) VALUES(?,'形态测试',?,'COMMERCIAL','0','0','TEST',NOW(),'TEST',NOW())",username,new BCryptPasswordEncoder().encode(password));
    long user=jdbc.queryForObject("SELECT user_id FROM sys_user WHERE user_name=?",Long.class,username);
    jdbc.update("INSERT INTO sys_user_role(user_id,role_id) VALUES(?,1)",user);
    token=call(HttpMethod.POST,"/api/v1/auth/login",Map.of("username",username,"password",password,"businessUnitType","COMMERCIAL")).path("token").asText();
  }
  JsonNode call(HttpMethod method,String path,Object body) throws Exception {
    var headers=new HttpHeaders();headers.setContentType(MediaType.APPLICATION_JSON);
    if(token!=null) headers.setBearerAuth(token);
    var response=rest.exchange("http://127.0.0.1:"+port+path,method,new HttpEntity<>(body,headers),String.class);
    var root=json.readTree(response.getBody());
    assertThat(response.getStatusCode().is2xxSuccessful()).as(path+" "+root).isTrue();
    assertThat(root.path("code").asInt()).as(path+" "+root).isZero();return root.path("data");
  }
  String base(MaterialShapeSwitchTestData.Sample s) { return "/api/v1/quote-requests/"+s.oaNo()+"/items/"+s.itemId(); }
  JsonNode bom(MaterialShapeSwitchTestData.Sample s) throws Exception { return call(HttpMethod.GET,base(s)+"/effective-bom",null); }
  JsonNode calculate(MaterialShapeSwitchTestData.Sample s) throws Exception {
    return call(HttpMethod.POST,base(s)+"/cost-runs",Map.of("periodMonth",s.month(),"reason","MATERIAL_SHAPE_TEST"));
  }
  void classify(MaterialShapeSwitchTestData.Sample s) {
    catalog.refresh("COMMERCIAL",s.month(),"shape-test");
    assertThat(catalog.list("COMMERCIAL",new MaterialPriceSourceCatalog.Filter(s.month(),s.parent(),"210","",1,100)).rows())
        .as("source rows: "+jdbc.queryForList("SELECT material_code,pricing_month,org_code,source_kind,rule_status,deleted FROM lp_price_linked_item WHERE material_code=?",s.parent())
            +" fixed: "+jdbc.queryForList("SELECT material_code,source_kind,source_type,pricing_month FROM lp_price_fixed_item WHERE material_code=?",s.parent()))
        .hasSizeGreaterThanOrEqualTo(2);
    catalog.change("COMMERCIAL",new MaterialPriceSourceCatalog.Change(s.month(),"210",s.parent(),"FIXED","PURCHASE",0L),"finance");
    catalog.change("COMMERCIAL",new MaterialPriceSourceCatalog.Change(s.month(),"210",s.parent(),"LINKED","OUTSOURCE",0L),"finance");
  }
  void choose(MaterialShapeSwitchTestData.Sample s,String shape) throws Exception {
    preparations.prepareByOaFormItem(s.itemId(),java.time.LocalDate.now(),s.month());
    var tree=bom(s);JsonNode node=null;for(var n:tree.path("nodes")) if(s.parent().equals(n.path("materialCode").asText()))node=n;
    assertThat(node).as(tree.toString()).isNotNull();
    var change=new LinkedHashMap<String,Object>();change.put("periodMonth",s.month());change.put("materialCode",s.parent());
    change.put("organization","210");change.put("selectedShape",shape);change.put("expectedVersion",node.path("shapeSelectionVersion").asLong());
    change.put("expectedVariantHash",tree.path("effectiveVariantHash").asText());
    call(HttpMethod.PATCH,base(s)+"/effective-bom/material-shape",change);
  }
  long latest(MaterialShapeSwitchTestData.Sample s) {return jdbc.queryForObject("SELECT MAX(id) FROM lp_quote_cost_run_version WHERE oa_form_item_id=? AND status='SUCCESS'",Long.class,s.itemId());}
  BigDecimal part(long version,String code) {return jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,version,code);}
  BigDecimal cost(long version,String code) {return jdbc.queryForObject("SELECT amount FROM lp_cost_run_cost_item WHERE cost_run_version_id=? AND cost_code=?",BigDecimal.class,version,code);}

  @Test void calculatedMakeIsVisibleAndBecomesSecondPublicSourceBeforeShapeSelection() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",s.parent());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long original=latest(s);
    var page=call(HttpMethod.GET,"/api/v1/make-part-price-calc/page?parentMaterialNo="+s.parent()+"&pricingMonth="+s.month(),null);
    assertThat(page.path("total").asLong()).isPositive();
    var publicRows=catalog.list("COMMERCIAL",new MaterialPriceSourceCatalog.Filter(s.month(),s.parent(),"210","",1,100)).rows();
    assertThat(publicRows).extracting(MaterialPriceSourceCatalog.Entry::sourceType).containsExactlyInAnyOrder("MAKE","LINKED");
    var make=publicRows.stream().filter(e -> e.sourceType().equals("MAKE")).findFirst().orElseThrow();
    assertThat(make.prices()).anyMatch(price -> price.value()!=null && new BigDecimal(price.value()).compareTo(new BigDecimal("9"))==0);
    catalog.change("COMMERCIAL",new MaterialPriceSourceCatalog.Change(s.month(),"210",s.parent(),"LINKED","PURCHASE",0L),"quoter");
    choose(s,"PURCHASE");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long purchase=latest(s);
    assertThat(part(purchase,s.parent())).isEqualByComparingTo("7.5");
    assertThat(part(purchase,s.raw())).isNull();
    assertThat(cost(purchase,"DIRECT_LABOR")).isEqualByComparingTo("1");
    assertThat(cost(purchase,"INDIRECT_LABOR")).isEqualByComparingTo("1");
    assertThat(cost(purchase,"AUX_0201")).isEqualByComparingTo("2.1");
    assertThat(part(original,s.parent())).isEqualByComparingTo("22.5");
    for(int i=0;i<3;i++) {assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();assertThat(latest(s)).isEqualTo(purchase);}
  }

  @Test void absentCatalogDiscoversAllSourcesAndKeepsThemAfterUnclassifiedChoiceIsRejected() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);
    preparations.prepareByOaFormItem(s.itemId(),java.time.LocalDate.now(),s.month());
    var tree=bom(s);JsonNode node=null;
    for(var n:tree.path("nodes")) if(s.parent().equals(n.path("materialCode").asText())) node=n;
    var body=Map.of("periodMonth",s.month(),"materialCode",s.parent(),"organization","210",
        "selectedShape","PURCHASE","expectedVersion",node.path("shapeSelectionVersion").asLong(),
        "expectedVariantHash",tree.path("effectiveVariantHash").asText());
    var headers=new HttpHeaders();headers.setContentType(MediaType.APPLICATION_JSON);headers.setBearerAuth(token);
    var response=rest.exchange("http://127.0.0.1:"+port+base(s)+"/effective-bom/material-shape",HttpMethod.PATCH,new HttpEntity<>(body,headers),String.class);
    var rejected=json.readTree(response.getBody());
    assertThat(rejected.path("code").asInt()).isNotZero();
    assertThat(rejected.path("msg").asText()).contains("财务", "形态");
    assertThat(jdbc.queryForList("SELECT price_source_type FROM lp_material_price_source_row WHERE material_code=? AND price_source_type<>'MAKE'",String.class,s.parent()))
        .containsExactlyInAnyOrder("FIXED","LINKED");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_material_shape_selection WHERE oa_form_item_id=?",Integer.class,s.itemId())).isZero();
    classify(s);choose(s,"PURCHASE");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    assertThat(part(latest(s),s.parent())).isEqualByComparingTo("50");
  }

  @Test void realHttpMakePurchaseOutsourceAndRestoreKeepHistoryAndOnlyDeductOwnCmsCosts() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long original=latest(s);assertThat(part(original,s.parent())).isEqualByComparingTo("22.5");
    var originalTree=call(HttpMethod.GET,base(s)+"/effective-bom/material-shape?versionId="+original,null);
    assertThat(originalTree.path("nodes").size()).isGreaterThan(0);
    assertThat(cost(original,"DIRECT_LABOR")).isEqualByComparingTo("3");
    assertThat(cost(original,"INDIRECT_LABOR")).isEqualByComparingTo("2");
    classify(s);
    choose(s,"PURCHASE");assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    var purchasedTree=bom(s);
    var purchasedParent=java.util.stream.StreamSupport.stream(purchasedTree.path("nodes").spliterator(),false)
        .filter(n -> s.parent().equals(n.path("materialCode").asText())).findFirst().orElseThrow();
    assertThat(purchasedParent.path("sourceHasChildren").asBoolean()).isTrue();
    long purchase=latest(s);assertThat(purchase).isNotEqualTo(original);
    assertThat(part(purchase,s.parent())).isEqualByComparingTo("50");assertThat(part(purchase,s.raw())).isNull();
    assertThat(cost(purchase,"DIRECT_LABOR")).isEqualByComparingTo("1");
    assertThat(cost(purchase,"INDIRECT_LABOR")).isEqualByComparingTo("1");
    assertThat(cost(purchase,"AUX_0201")).isEqualByComparingTo("2.1");
    for(int i=0;i<3;i++) { assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();assertThat(latest(s)).isEqualTo(purchase); }
    choose(s,"OUTSOURCE");assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long outsource=latest(s);assertThat(part(outsource,s.parent())).isEqualByComparingTo("7.5");
    assertThat(part(outsource,s.raw())).isEqualByComparingTo("25");assertThat(part(outsource,s.scrap())).isEqualByComparingTo("-2.5");
    var basis=jdbc.queryForList("SELECT evidence_json FROM lp_quote_outsource_scrap_basis WHERE oa_form_item_id=?",String.class,s.itemId());
    assertThat(basis).isNotEmpty();var weights=json.readTree(basis.getLast());
    assertThat(weights.path("grossWeightMaterialCode").asText()).isEqualTo(s.raw());
    assertThat(weights.path("netWeightMaterialCode").asText()).isEqualTo(s.parent());
    assertThat(weights.path("scrapWeightG").decimalValue()).isEqualByComparingTo("50");
    assertThat(call(HttpMethod.GET,base(s)+"/effective-bom/material-shape?versionId="+original,null)).isEqualTo(originalTree);
    var sheet=call(HttpMethod.GET,base(s)+"/cost-run?periodMonth="+s.month()+"&versionId="+outsource,null).path("sheet");
    assertThat(sheet.path("rows").toString()).contains("委外加工费", "委外废料回收",s.raw(),"grossWeightMaterialCode");
    for(int i=0;i<3;i++) { assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();assertThat(latest(s)).isEqualTo(outsource); }
    choose(s,null);assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long restored=latest(s);assertThat(part(restored,s.parent())).isEqualByComparingTo("22.5");
    assertThat(cost(restored,"DIRECT_LABOR")).isEqualByComparingTo("3");
    assertThat(part(original,s.parent())).isEqualByComparingTo("22.5");
    assertThat(cost(original,"DIRECT_LABOR")).isEqualByComparingTo("3");
  }

  @Test void singleInputWithoutByproductOrMappingKeepsMaterialAndProcessingFee() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    classify(s);
    choose(s, "OUTSOURCE");
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=?", s.raw());
    jdbc.update("DELETE FROM lp_u9_bom_byproduct_master WHERE parent_material_no=?", s.parent());
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight=NULL WHERE material_code=?", s.parent());

    var result = calculate(s);
    assertThat(result.path("pipelineStatus").asText()).as(result.path("message").asText()).isEqualTo("SUCCESS");
    long saved = latest(s);
    assertThat(part(saved, s.raw())).isEqualByComparingTo("25");
    assertThat(part(saved, s.parent())).isEqualByComparingTo("7.5");
    assertThat(part(saved, s.scrap())).isNull();
    assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();
    assertThat(latest(s)).isEqualTo(saved);
  }

  @Test void zeroRecoveryIsRecheckedWhenTheParentOutputOrTheChildMappingChanges() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    classify(s);
    choose(s, "OUTSOURCE");
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=?", s.raw());
    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET status='未核准' WHERE parent_material_no=?", s.parent());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long zero = latest(s);
    assertThat(part(zero, s.scrap())).isNull();

    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET status='已核准' WHERE parent_material_no=?", s.parent());
    var missing = calculate(s);
    assertThat(missing.path("pipelineStatus").asText()).isEqualTo("BLOCKED");
    assertThat(missing.path("message").asText()).contains(s.raw(), "回收废料映射");
    assertThat(latest(s)).isEqualTo(zero);

    jdbc.update("DELETE FROM lp_u9_bom_byproduct_master WHERE parent_material_no=?", s.parent());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(material_code,scrap_code,business_unit_type,effective_month,origin) VALUES(?,?,'COMMERCIAL',?,'FINANCE')",
        s.raw(), s.scrap(), s.month());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long recovered = latest(s);
    assertThat(part(recovered, s.scrap())).isEqualByComparingTo("-2.5");
    assertThat(part(zero, s.scrap())).isNull();
    assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();

    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=?", s.raw());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    assertThat(part(latest(s), s.scrap())).isNull();
    assertThat(part(recovered, s.scrap())).isEqualByComparingTo("-2.5");
  }

  @Test void onlyTheActiveByproductOfThisOutsourceLayerPreventsZeroRecovery() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    jdbc.update("UPDATE lp_material_master_raw SET shape_attr='委外加工件' WHERE material_code=?", s.parent());
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET shape_attr='委外加工件' WHERE top_product_code=? AND material_code=?",
        s.product(), s.parent());
    classify(s);
    choose(s, "OUTSOURCE");
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=?", s.raw());
    var date = java.time.YearMonth.parse(s.month()).atDay(1);
    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET effective_from=? WHERE parent_material_no=?",
        date.plusDays(1), s.parent());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long saved = latest(s);
    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET effective_from=?,effective_to=? WHERE parent_material_no=?",
        date.minusDays(5), date.minusDays(1), s.parent());
    assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();
    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET effective_to=?,version_no='OTHER' WHERE parent_material_no=?",
        date.plusMonths(1), s.parent());
    assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();
    jdbc.update("UPDATE lp_u9_bom_byproduct_master SET version_no='MPP12',price_org_code='220' WHERE parent_material_no=?", s.parent());
    assertThat(calculate(s).path("reusedSuccess").asBoolean()).isTrue();
    assertThat(latest(s)).isEqualTo(saved);
    assertThat(part(saved, s.scrap())).isNull();
    assertThat(part(saved, s.raw())).isEqualByComparingTo("25");
    assertThat(part(saved, s.parent())).isEqualByComparingTo("7.5");
  }

  @Test void missingOutsourceMappingKeepsTheBomAndSourcesAndBlocksOnlyPricing() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    classify(s);
    choose(s, "OUTSOURCE");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long saved = latest(s);
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=?", s.raw());

    var workbench = call(HttpMethod.GET, base(s) + "/costing-workbench", null);
    assertThat(workbench.at("/item/materialNo").asText()).isEqualTo(s.product());
    assertThat(workbench.path("periodMonth").asText()).isEqualTo(s.month());
    assertThat(workbench.path("bomRows").findValuesAsText("childCode"))
        .contains(s.parent(), s.raw()).doesNotContain(s.scrap());
    assertThat(workbench.at("/latestPriceTypeRecognition/priceInputIssues/0/materialCode").asText())
        .isEqualTo(s.raw());
    assertThat(workbench.at("/workflowStatus/currentBlockedStep").asText()).isEqualTo("PRICE_PREPARE");
    var sources = call(HttpMethod.GET, base(s) + "/price-type-recognition?periodMonth=" + s.month(), null);
    assertThat(sources.path("rows").findValuesAsText("materialCode")).contains(s.parent(), s.raw());
    var check = call(HttpMethod.GET, base(s) + "/price-prepare/gap-materials?periodMonth=" + s.month(), null);
    assertThat(check.at("/readiness/gapCount").asInt()).isEqualTo(1);
    assertThat(check.at("/readiness/blocking").asBoolean()).isTrue();
    assertThat(check.at("/readiness/allowContinue").asBoolean(true)).isFalse();
    var gap = check.at("/gaps/records/0");
    assertThat(gap.path("materialCode").asText()).isEqualTo(s.parent());
    assertThat(gap.path("gapMaterialCode").asText()).isEqualTo(s.raw());
    assertThat(gap.path("gapType").asText()).isEqualTo("MISSING_SCRAP_MAPPING");
    assertThat(gap.path("canConfirmNoScrap").asBoolean(true)).isFalse();
    assertThat(gap.at("/financeMaterial/reason").asText()).contains("废料", s.raw());
    var repeat = call(HttpMethod.POST, base(s) + "/price-prepare/check",
        Map.of("periodMonth", s.month(), "refreshCandidates", true));
    assertThat(repeat.at("/gaps/records/0/gapMaterialCode").asText()).isEqualTo(s.raw());
    var generated = call(HttpMethod.POST, base(s) + "/price-prepare/generate", Map.of("periodMonth", s.month()));
    assertThat(generated.at("/generatedResult/status").asText()).isEqualTo("PARTIAL");
    assertThat(generated.at("/generatedResult/message").asText()).contains("价格源维护", s.raw());
    assertThat(generated.at("/readiness/allowContinue").asBoolean(true)).isFalse();
    assertThat(generated.at("/gaps/records/0/canConfirmNoScrap").asBoolean(true)).isFalse();
    assertThat(part(saved, s.scrap())).isEqualByComparingTo("-2.5");

    var blocked = calculate(s);
    assertThat(blocked.path("pipelineStatus").asText()).isEqualTo("BLOCKED");
    assertThat(blocked.path("currentStep").asText()).isEqualTo("PRICE_PREPARE");
    assertThat(blocked.path("message").asText()).contains(s.raw(), "废料");
    assertThat(latest(s)).isEqualTo(saved);
    assertThat(part(saved, s.scrap())).isEqualByComparingTo("-2.5");
  }

  @Test void removedNetWeightBlocksReuseAndKeepsTheSavedRecovery() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    classify(s);
    choose(s, "OUTSOURCE");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long saved = latest(s);
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight=NULL WHERE material_code=?", s.parent());
    var gap = call(HttpMethod.GET, base(s) + "/price-prepare/gap-materials?periodMonth=" + s.month(), null)
        .at("/gaps/records/0");
    assertThat(gap.path("gapMaterialCode").asText()).isEqualTo(s.parent());
    assertThat(gap.path("message").asText()).contains("U9理论净重");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("BLOCKED");
    assertThat(part(saved, s.scrap())).isEqualByComparingTo("-2.5");
  }

  @Test void checkingSourcesBeforeBuildingTheBomExplainsTheMissingStep() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    var headers = new HttpHeaders();
    headers.setBearerAuth(token);
    var response = rest.exchange("http://127.0.0.1:" + port + base(s)
        + "/price-prepare/gap-materials?periodMonth=" + s.month(),
        HttpMethod.GET, new HttpEntity<>(headers), String.class);
    assertThat(response.getStatusCode().is5xxServerError()).isFalse();
    var result = json.readTree(response.getBody());
    assertThat(result.path("code").asInt()).isEqualTo(400);
    assertThat(result.path("msg").asText()).contains("生成报价物料");
  }

  @Test void orderCheckAndGapDetailsIdentifyTheInputMaterial() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    classify(s);
    choose(s, "OUTSOURCE");
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=?", s.raw());
    var order = "/api/v1/quote-requests/" + s.oaNo();
    var result = call(HttpMethod.POST, order + "/costing-preparation",
        Map.of("itemId", s.itemId(), "periodMonth", s.month()));
    assertThat(result.at("/preparation/message").asText()).contains(s.raw(), "价格源维护", "废料");
    assertThat(result.at("/checks/0/message").asText()).doesNotContain("补录来源检查未完成");
    var details = call(HttpMethod.GET, order + "/costing-gaps?category=OTHER", null);
    assertThat(details.at("/records/0/materialCode").asText()).isEqualTo(s.raw());
    assertThat(details.at("/records/0/reason").asText()).contains(s.parent(), "回收废料映射");
  }

  @Test void unavailableRecoveryIsReportedEvenOnTheFirstOutsourceBuild() throws Exception {
    var s = MaterialShapeSwitchTestData.create(jdbc, hierarchy, rules);
    classify(s);
    choose(s, "OUTSOURCE");
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(material_code,scrap_code,business_unit_type,effective_month,origin) VALUES(?,?,'COMMERCIAL',?,'FINANCE')",
        s.raw(), s.scrap() + "-OTHER", s.month());
    var blocked = calculate(s);
    assertThat(blocked.path("message").asText()).contains(s.raw(), "多", "废料");
    assertThat(blocked.path("currentStep").asText()).isEqualTo("PRICE_PREPARE");
    var workbench = call(HttpMethod.GET, base(s) + "/costing-workbench", null);
    assertThat(workbench.at("/workflowStatus/quoteBomStatus").asText()).isEqualTo("DONE");
    assertThat(workbench.at("/workflowStatus/priceTypeConfirmationStatus").asText()).isEqualTo("DONE");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?",
        Integer.class, s.itemId())).isZero();
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=? AND scrap_code<>?", s.raw(), s.scrap());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    assertThat(part(latest(s), s.scrap())).isEqualByComparingTo("-2.5");
  }

  @Test void missingU9NetWeightNamesTheActualParentAndDoesNotSaveASuccess() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);classify(s);choose(s,"OUTSOURCE");
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_3_theoretical_net_weight=NULL WHERE material_code=?",s.parent());
    var result=calculate(s);assertThat(result.path("pipelineStatus").asText()).isEqualTo("BLOCKED");
    assertThat(result.path("message").asText()).contains(s.parent(),"U9理论净重");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=? AND status='SUCCESS'",Integer.class,s.itemId())).isZero();
  }

  @Test void missingSrmWeightNamesTheActualRawMaterial() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);classify(s);choose(s,"OUTSOURCE");
    jdbc.update("UPDATE lp_price_linked_item SET net_weight=NULL WHERE material_code=?",s.raw());
    var result=calculate(s);assertThat(result.path("pipelineStatus").asText()).isEqualTo("BLOCKED");
    assertThat(result.path("message").asText()).contains(s.raw(),"SRM","重量");
  }

  @Test void publicPriceLeafCannotSwitchEvenWhenFinanceClassifiedAnotherShape() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);
    preparations.prepareByOaFormItem(s.itemId(),java.time.LocalDate.now(),s.month());bom(s);
    new OrdinaryCostingTestSources(jdbc,hierarchy).comparisonFixedPrice(s.raw(),"10",
        java.time.YearMonth.parse(s.month()).atDay(1).atTime(12,0));
    catalog.refresh("COMMERCIAL",s.month(),"leaf-test");
    catalog.change("COMMERCIAL",new MaterialPriceSourceCatalog.Change(s.month(),"210",s.raw(),"FIXED","OUTSOURCE",0L),"finance");
    var tree=bom(s);
    var node=java.util.stream.StreamSupport.stream(tree.path("nodes").spliterator(),false)
        .filter(n -> s.raw().equals(n.path("materialCode").asText())).findFirst().orElseThrow();
    assertThat(node.path("multiPriceSource").asBoolean()).isTrue();
    assertThat(node.path("sourceHasChildren").asBoolean()).isFalse();
    var headers=new HttpHeaders();headers.setContentType(MediaType.APPLICATION_JSON);headers.setBearerAuth(token);
    var response=rest.exchange("http://127.0.0.1:"+port+base(s)+"/effective-bom/material-shape",HttpMethod.PATCH,
        new HttpEntity<>(Map.of("periodMonth",s.month(),"materialCode",s.raw(),"organization","210",
            "selectedShape","OUTSOURCE","expectedVersion",0,"expectedVariantHash",tree.path("effectiveVariantHash").asText()),headers),String.class);
    var result=json.readTree(response.getBody());
    assertThat(result.path("code").asInt()).isNotZero();
    assertThat(result.path("msg").asText()).contains(s.raw(),"不能切换");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_material_shape_selection WHERE oa_form_item_id=?",Integer.class,s.itemId())).isZero();
  }

  @Test void originallyOutsourcedMaterialRejectsManufactureAndRetainsPurchaseOutsourceCalculations() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);
    jdbc.update("UPDATE lp_material_master_raw SET shape_attr='委外加工件' WHERE material_code=?",s.parent());
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET shape_attr='委外加工件' WHERE top_product_code=? AND material_code=?",s.product(),s.parent());
    preparations.prepareByOaFormItem(s.itemId(),java.time.LocalDate.now(),s.month());
    assertThat(bom(s).path("nodes").toString()).contains("委外加工件");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long defaultCost=latest(s);
    var defaultParts=jdbc.queryForList("SELECT part_code,qty,unit_price,amount FROM lp_cost_run_part_item WHERE cost_run_version_id=? ORDER BY part_code",defaultCost);
    classify(s);
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForList("SELECT part_code,qty,unit_price,amount FROM lp_cost_run_part_item WHERE cost_run_version_id=? ORDER BY part_code",latest(s))).isEqualTo(defaultParts);
    choose(s,"OUTSOURCE");
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long outsourced=latest(s);assertThat(part(outsourced,s.parent())).isEqualByComparingTo("7.5");
    assertThat(part(outsourced,s.raw())).isEqualByComparingTo("25");assertThat(part(outsourced,s.scrap())).isEqualByComparingTo("-2.5");
    assertThatThrownBy(()->choose(s,"MANUFACTURE")).hasMessageContaining("不能改成制造件");
    assertThat(latest(s)).isEqualTo(outsourced);
    choose(s,"PURCHASE");assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long purchased=latest(s);assertThat(part(purchased,s.parent())).isEqualByComparingTo("50");
    assertThat(part(purchased,s.raw())).isNull();
    choose(s,"OUTSOURCE");assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    assertThat(part(latest(s),s.parent())).isEqualByComparingTo("7.5");
    assertThat(part(outsourced,s.parent())).isEqualByComparingTo("7.5");
  }

  @Test void twoPublicMaterialsBatchSaveRecalculateOnceAndRollbackEverySelectionOnConflict() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);String second=MaterialShapeSwitchTestData.secondParent(jdbc,hierarchy,s);
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("SUCCESS");
    long original=latest(s);classify(s);
    catalog.changeBatch("COMMERCIAL",List.of(new MaterialPriceSourceCatalog.Change(s.month(),"210",second,"FIXED","PURCHASE",0L),
        new MaterialPriceSourceCatalog.Change(s.month(),"210",second,"LINKED","OUTSOURCE",0L)),"finance");
    var tree=bom(s);
    var body=Map.of("periodMonth",s.month(),"expectedVariantHash",tree.path("effectiveVariantHash").asText(),"selections",List.of(
        Map.of("materialCode",s.parent(),"organization","210","selectedShape","PURCHASE","expectedVersion",0),
        Map.of("materialCode",second,"organization","210","selectedShape","PURCHASE","expectedVersion",0)));
    call(HttpMethod.PATCH,base(s)+"/effective-bom/material-shape/batch",body);
    assertThat(latest(s)).isEqualTo(original);
    var batchCalculated=calculate(s);
    assertThat(batchCalculated.path("pipelineStatus").asText()).as(batchCalculated.toPrettyString()).isEqualTo("SUCCESS");
    long purchased=latest(s);assertThat(part(purchased,s.parent())).isEqualByComparingTo("50");
    assertThat(part(purchased,second)).isEqualByComparingTo("50");
    assertThat(cost(purchased,"DIRECT_LABOR")).isEqualByComparingTo("1");
    var after=bom(s);
    var bad=Map.of("periodMonth",s.month(),"expectedVariantHash",after.path("effectiveVariantHash").asText(),"selections",List.of(
        Map.of("materialCode",s.parent(),"organization","210","selectedShape","MANUFACTURE","expectedVersion",1),
        Map.of("materialCode",second,"organization","210","selectedShape","MANUFACTURE","expectedVersion",0)));
    assertThatThrownBy(()->call(HttpMethod.PATCH,base(s)+"/effective-bom/material-shape/batch",bad)).hasMessageContaining("更新");
    assertThat(jdbc.queryForList("SELECT selected_shape FROM lp_quote_material_shape_selection WHERE oa_form_item_id=?",String.class,s.itemId())).containsOnly("PURCHASE");
    assertThat(latest(s)).isEqualTo(purchased);
    assertThat(part(original,s.parent())).isEqualByComparingTo("22.5");
  }
  @Test void failedManufacturingPreparationPublishesItsSourceWithoutInventingAPrice() throws Exception {
    var s=MaterialShapeSwitchTestData.create(jdbc,hierarchy,rules);
    jdbc.update("DELETE FROM lp_price_linked_item WHERE material_code=?",s.raw());
    assertThat(calculate(s).path("pipelineStatus").asText()).isEqualTo("BLOCKED");
    var make=catalog.list("COMMERCIAL",new MaterialPriceSourceCatalog.Filter(s.month(),s.parent(),"210","",1,100)).rows().stream()
        .filter(r -> r.sourceType().equals("MAKE")).findFirst().orElseThrow();
    assertThat(make.prices()).allMatch(p -> p.value()==null);
  }

}
