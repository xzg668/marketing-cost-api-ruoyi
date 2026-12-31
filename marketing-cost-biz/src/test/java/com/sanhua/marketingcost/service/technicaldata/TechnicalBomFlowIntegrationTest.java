package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSaveRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSelection;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.QuoteBomPreparationRecordMapper;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;
import com.sanhua.marketingcost.service.quotebom.*;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Entry;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.io.*;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@org.springframework.test.context.TestPropertySource(properties="quote.technical-data.attachments-root=${java.io.tmpdir}/technical-bom-flow-${random.uuid}")
@Tag("integration")
class TechnicalBomFlowIntegrationTest extends BomMapperTestBase {
  private static final TechnicalDataActor ADMIN=new TechnicalDataActor(1L,"管理员",Set.of("ROLE_admin", "*:*:*"), null, "admin");
  @Autowired TechnicalDataManufacturingApplicationService manufacturing;
  @Autowired TechnicalBomNodeOptions nodeOptions;
  @Autowired TechnicalBomApplicationService service;
  @Autowired TechnicalBomOriginals originals;
  @Autowired TechnicalDataAttachmentLifecycle lifecycle;
  @Autowired TechnicalBomWorkbook workbooks;
  @Autowired TechnicalDataAttachmentStore attachments;
  @Autowired QuoteTechnicalDataPersistenceService persistence;
  @Autowired QuoteTechnicalDataRepository repository;
  @Autowired TechnicalDataVersionContentCodec codec;
  @Autowired TechnicalDataParticipantVersions versions;
  @Autowired TechnicalBomPreparationSource preparation;
  @Autowired TechnicalBomCostingInputs costingInputs;
  @Autowired TechnicalDataTaskRepository taskRepository;
  @Autowired TechnicalDataDependencies dependencies;
  @Autowired TechnicalBomModuleCoverage coverage;
  @Autowired MonthlyBomSnapshotDetailService details;
  @Autowired TechnicalDataPublicSourceCheck publicSources;
  @Autowired TechnicalBomContextQuery contexts;
  @Autowired QuoteBomPreparationRecordMapper preparations;
  @Autowired PlatformTransactionManager transactions;
  @Autowired JdbcTemplate jdbc;
  @MockBean LiveU9BomGateway u9;
  @MockBean CurrentU9BomGateway monthlyU9;
  @MockBean TechnicalBomReferenceQuery references;
  Long taskId,productId,itemId; String key,model,raw,make;
  @BeforeEach void fixture() {
    key="TB-"+UUID.randomUUID().toString().substring(0,16); model=key+"-MODEL"; raw=key+"-RAW"; make=key+"-MAKE";
    jdbc.update("INSERT INTO oa_form(oa_no,accounting_period_month,business_unit_type) VALUES(?,'2026-11','COMMERCIAL')",key);
    Long formId=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,key);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,sunl_model,business_unit_type) VALUES(?,'','新产品',?,'COMMERCIAL')",formId,model);
    itemId=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,formId);
    for(String code:List.of(raw,make)) jdbc.update("INSERT INTO lp_material_master_raw(material_code,organization_code,material_name,unit,shape_attr,main_category_code,main_category_name,active_flag,source_type,import_batch_id) VALUES(?,'COMMERCIAL',?,?,?,?,?,1,'U9_API',?)",
        code,code,code.equals(raw)?"kg":"只",code.equals(raw)?"采购件":"制造件",code.equals(raw)?"30101":"20101",code.equals(raw)?"原材料":"制造件",key);
    var p=new QuoteBomPreparationRecord(); p.setOaFormId(formId); p.setOaFormItemId(itemId); p.setOaNo(key);
    p.setQuoteProductCode(QuoteProductIdentityUtils.resolveCostingCode(null,model,null)); p.setProductType("NON_BARE"); p.setCostPeriodMonth("2026-11");
    p.setPriceOrgCode("210"); p.setMaterialOrganizationCode("COMMERCIAL"); p.setPreparationStatus("NEED_TECH"); p.setActiveFlag(1); p.setElectronicWorkflowVersion(0);
    p.setElectronicWorkflowStage(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage.NOT_FOUND);
    preparations.insert(p);
    var task=new QuoteTechTask(); task.setTaskNo(key); task.setOaFormId(formId); task.setOaFormItemId(itemId); task.setOaNo(key);
    task.setAccountingMonth("2026-11"); task.setBusinessUnitType("COMMERCIAL"); task.setApplicableOrgCode("210"); task.setTaskStatus("UNASSIGNED");
    task.setReviewStatus("NOT_STARTED"); task.setTaskVersion(0); task.setReviewRound(0); task.setActiveFlag(1);
    task.setActiveLockKey(QuoteTechnicalDataPersistenceServiceImpl.taskActiveLockKey(itemId,"2026-11")); taskId=repository.insertTask(task).getId();
    var product=new QuoteTechProduct(); product.setTaskId(taskId); product.setOaFormItemId(itemId); product.setQuoteNo(key); product.setAccountingMonth("2026-11");
    product.setContentSchemaVersion(2); product.setMaterialNo(""); product.setProductName("新产品"); product.setSourceFingerprint("a".repeat(64)); product.setSourceSnapshotJson("{\"sourceModel\":\""+model+"\"}"); productId=persistence.createProduct(product).getId();
    for(String type:TechnicalDataModuleType.orderedCodes()) {
      boolean required=type.equals("DRAWING_BOM"); var module=new QuoteTechModule(); module.setProductId(productId); module.setModuleType(type);
      module.setRequiredFlag(required?1:0); module.setModuleStatus(required?"PENDING":"NOT_REQUIRED"); module.setSourceAvailability(required?"MISSING":"AVAILABLE");
      module.setSourceReference("EXPLICIT_ABSENCE"); module.setSourceCheckedAt(LocalDateTime.now()); module.setRequirementReasonCode("TEST_CHECK"); module.setRequirementReason("隔离完整BOM测试"); module.setEntryMode(required?"MANUAL":"NONE"); persistence.createModule(module);
    }
    when(u9.readLive(any())).thenReturn(CurrentU9BomResult.notFound("explicit absence"));
    when(monthlyU9.read(any())).thenReturn(CurrentU9BomResult.notFound("explicit absence"));
  }
  private List<TechnicalBomRows.Row> rows(String quantity) {
    return List.of(new TechnicalBomRows.Row(2,"1",make,"制造件",null,null,new BigDecimal("2"),"只","制造件","铜",new BigDecimal("100"),"g"),
        new TechnicalBomRows.Row(3,"1.10",raw,"原材料",null,null,new BigDecimal(quantity),"g","采购件","铜",null,""),
        new TechnicalBomRows.Row(4,"2",raw,"原材料",null,null,new BigDecimal("3"),"kg","采购件","铜",BigDecimal.ZERO,"g"));
  }
  private byte[] workbook(String grams) throws Exception {
    return drawing(List.of(
        List.of("1", make, "制造件", "2", "铜", "", "", "100", ""),
        List.of("1.10", raw, "原材料", "1", "铜", "", "", grams, ""),
        List.of("2", raw, "原材料", "3", "铜", "", "", "1000", "")));
  }
  private byte[] drawing(List<List<String>> rows) throws Exception {
    byte[] template=workbooks.template(new TechnicalBomRows.Product("SAMPLE","示例","SAMPLE-MODEL",""),rows("250"));
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(template)); var out=new ByteArrayOutputStream()) {
      var sheet=book.getSheet(TechnicalBomWorkbook.ENTRY);
      for(int index=0;index<rows.size();index++) {
        var row=sheet.createRow(index+1);
        var values=rows.get(index);
        for(int col=0;col<values.size();col++) row.createCell(col).setCellValue(values.get(col));
        for (var field : Map.of(1, "/", 4, "铜", 7, "0", 8, "按图").entrySet()) {
          var cell = row.getCell(field.getKey(), org.apache.poi.ss.usermodel.Row.MissingCellPolicy.CREATE_NULL_AS_BLANK);
          if (cell.toString().isBlank()) cell.setCellValue(field.getValue());
        }
      }
      book.write(out); return out.toByteArray();
    }
  }
  private TechnicalBomSaveRequest upload(String hash,int expected) {
    var request=new TechnicalBomSaveRequest(); request.setEntryMode("UPLOAD"); request.setExpectedVersion(expected); request.setFileSha256(hash); return request;
  }
  @Test void templateWithoutAReferenceStillHasTheNineColumnsAndAnEmptyEntrySheet() throws Exception {
    var file = service.template(productId,null,ADMIN);
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(file.bytes()))) {
      var sheet = book.getSheet(TechnicalBomWorkbook.ENTRY);
      assertThat(book.getSheetAt(book.getActiveSheetIndex())).isSameAs(sheet);
      assertThat(sheet.getPhysicalNumberOfRows()).isEqualTo(1);
      assertThat(sheet.getRow(0).getPhysicalNumberOfCells()).isEqualTo(9);
    }
    verifyNoInteractions(references);
    assertThat(repository.findProduct(productId).orElseThrow().getCurrentEditVersionId()).isNull();
  }

  private void setMeasuredMaterial(String unit) {
    jdbc.update("UPDATE lp_material_master_raw SET material_name='键合金丝',material_spec='HD2-30',unit=? WHERE material_code=?",unit,raw);
  }

  private void issue(String unit, String amount, int base) {
    jdbc.update("""
        INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,parent_material_no,
          production_unit,bom_purpose,bom_version,bom_status,child_seq,child_type,child_material_no,
          child_material_name,child_material_spec,qty_per_parent,parent_base_qty,issue_unit,stock_unit,u9_is_cost_flag,effective_from)
        VALUES(?,'U9_API',NOW(),'210',?,'只','主制造','F011','已核准',240,'标准',?,
          '键合金丝','HD2-30',?,?,?,?,1,'2020-01-01')
        """,key,make,raw,amount,base,unit,unit);
  }

  @Test void uploadedPolyurethaneWithLineBreaksIsARecipeWhileSiliconeRemainsASinglePart() throws Exception {
    var formula = "UF-110-1AC:UF-\n \n110BC=50%";
    var file = drawing(List.of(List.of("8", "/", "聚氨酯", "1", formula),
        List.of("9", "/", "硅胶", "1", "HJ 9003")));
    var preview = service.preview(productId, "双组分.xlsx", file, ADMIN);
    var first = service.save(productId, upload(preview.upload().sha256(),0), ADMIN);
    var pair = first.bom().nodes().getFirst();
    assertThat(pair.pending().kind()).isEqualTo("RECIPE");
    assertThat(pair.pending().message()).contains("UF-110-1AC", "UF-110BC");
    assertThat(pair.input().material()).isEqualTo(formula);
    assertThat(pair.quantityPerParent()).isNull();
    assertThat(first.bom().nodes().getLast().pending().kind()).isEqualTo("SUPPLY");
    assertThat(first.bom().ready()).isFalse();
    jdbc.update("""
        UPDATE lp_quote_tech_data_version SET technical_bom_json=JSON_SET(technical_bom_json,'$.nodes[0].pending',
          JSON_OBJECT('kind','MATERIAL','message','查到 2 个料号，请选一个',
            'candidates',JSON_ARRAY(JSON_OBJECT('code','230000016','name','磁环')))) WHERE id=?
        """,first.versionId());
    assertThat(service.read(productId,null,ADMIN).bom().nodes().getFirst().pending().kind()).isEqualTo("RECIPE");
    assertThat(service.read(productId,first.versionId(),ADMIN).bom().nodes().getFirst().pending().kind()).isEqualTo("MATERIAL");
  }

  @Test void uploadedRecipeUsesEachModelAndActualQuantityOnceAndRevalidatesTheOriginalFile() throws Exception {
    String a = key.toUpperCase(Locale.ROOT) + "-AA", b = a + "-B";
    jdbc.update("UPDATE lp_material_master_raw SET material_spec=?,unit='千克' WHERE material_code=?",a,raw);
    var file = drawing(List.of(List.of("2",make,"组件","3"),List.of("2.8","／","环氧树脂","2",a+"："+b+"＝50%"),
        List.of("9", "/", "硅胶", "1", "HJ 9003")));
    var preview = service.preview(productId,"树脂.xlsx",file,ADMIN);
    var hash = preview.upload().sha256();
    var first = service.save(productId,upload(hash,0),ADMIN);
    var options = nodeOptions.recipe(productId,"2.8",first.rowVersion(),ADMIN);
    assertThat(options.recipeComponents()).extracting(ElectronicDrawingRecipe.Component::materialNo).containsExactly(raw,null);
    assertThat(options.recipeComponents()).allMatch(c -> c.quantityPerParent() == null);
    assertThat(options.priceRequirements()).extracting(TechnicalDataMaterialPriceQuery.PriceRequirement::materialNo).containsExactly(raw);
    var target = nodeOptions.recipeTarget(productId, "2.8", first.rowVersion(), ADMIN);
    assertThat(target.components()).isEqualTo(options.recipeComponents());
    assertThat(target.priceOrg()).isEqualTo("210");
    assertThat(target.materialOrg()).isEqualTo("COMMERCIAL");
    assertThatThrownBy(() -> nodeOptions.recipeTarget(productId, "9", first.rowVersion(), ADMIN))
        .hasMessageContaining("配方");
    assertThatThrownBy(() -> nodeOptions.recipe(productId,"9",first.rowVersion(),ADMIN)).hasMessageContaining("配方");
    var known = new Entry(a,raw,new BigDecimal("0.0025"),"支");
    var manual = new Entry(b,null,new BigDecimal("0.00000001"),"千克");
    var request = upload(hash,first.rowVersion());
    request.setSelections(Map.of("2.8",recipe(manual,known)));
    var second = service.save(productId,request,ADMIN);
    assertThatThrownBy(() -> nodeOptions.recipe(productId,"2.8",first.rowVersion(),ADMIN)).hasMessageContaining("刷新");
    assertThatThrownBy(() -> nodeOptions.recipeTarget(productId, "2.8", first.rowVersion(), ADMIN))
        .hasMessageContaining("刷新");
    var saved = nodeOptions.recipe(productId,"2.8",second.rowVersion(),ADMIN).recipeComponents();
    assertThat(saved).extracting(ElectronicDrawingRecipe.Component::unit).containsExactly("千克","千克");
    assertThat(saved.get(1).quantityPerParent()).isEqualByComparingTo("0.00000001");
    var next = upload(hash,second.rowVersion());
    var choices = new HashMap<>(second.bom().selections());
    choices.put("9",new TechnicalBomSelection(null,"PURCHASE",null,"支",null));
    next.setSelections(choices);
    var complete = service.save(productId,next,ADMIN);
    var nodes = complete.bom().nodes();
    assertThat(complete.bom().ready()).isTrue();
    assertThat(nodes).extracting(n -> n.input().hierarchy()).containsExactly("2","2.8","2.8.1","2.8.2","9");
    assertThat(nodes.get(1).input().attribute()).isEqualTo("虚拟件");
    assertThat(nodes.get(1).quantityPerTop()).isEqualByComparingTo("6");
    assertThat(nodes.get(2).resolvedMaterialCode()).isEqualTo(raw);
    assertThat(nodes.get(2).quantityPerParent()).isEqualByComparingTo("0.0025");
    assertThat(nodes.get(2).quantityPerTop()).isEqualByComparingTo("0.015");
    assertThat(nodes.get(3).resolvedMaterialCode()).isEqualTo("DRAW-P:" + b);
    assertThat(nodes.get(3).quantityPerTop()).isEqualByComparingTo("0.00000006");
    assertThat(nodes.get(4).resolvedMaterialCode()).isEqualTo("DRAW-P:硅胶 · HJ 9003");
    assertThat(service.read(productId,null,ADMIN).bom()).isEqualTo(complete.bom());
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(complete.versionId()).orElseThrow())).isEmpty();
    jdbc.update("UPDATE lp_material_master_raw SET active_flag=0 WHERE material_code=?",raw);
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(complete.versionId()).orElseThrow())).isNotEmpty();
  }

  private TechnicalBomSelection recipe(Entry... parts) {
    return new TechnicalBomSelection(null,null,null,null,null,List.of(parts));
  }

  @Test void recipeSelectionCannotBypassModelsOrganisationPurchaseOrUnits() throws Exception {
    String a = key.toUpperCase(Locale.ROOT) + "-A", b = a + "-B";
    jdbc.update("UPDATE lp_material_master_raw SET material_model=? WHERE material_code=?",a,raw);
    var file = drawing(List.of(List.of("8","/","聚氨酯","1",a+":"+b+"=50%"),List.of("9","/","硅胶","1","HJ 9003")));
    var preview = service.preview(productId,"原始配方.xlsx",file,ADMIN);
    var hash = preview.upload().sha256();
    var first = service.save(productId,upload(hash,0),ADMIN);
    var one = new Entry(a, raw, BigDecimal.ONE);
    var two = new Entry(b, null, BigDecimal.TEN, "g");
    var next = upload(hash,first.rowVersion());
    for (var selection : List.of(new TechnicalBomSelection(raw,null,null,null,null),
        new TechnicalBomSelection(null,"PURCHASE","A","件",null), recipe(one),
        recipe(one, one), recipe(new Entry(a,null,BigDecimal.TEN,"件"),two),
        recipe(one,new Entry(b,raw,BigDecimal.TEN)),recipe(one,new Entry(b,make,BigDecimal.TEN)),
        recipe(one,new Entry(b,null,BigDecimal.ZERO,"支")),recipe(one,new Entry(b,null,new BigDecimal("0.000000001"),"g")),
        recipe(one,new Entry(b,null,BigDecimal.ONE,"/")),recipe(one,new Entry(b,"UNKNOWN",BigDecimal.ONE)))) {
      next.setSelections(Map.of("8",selection));
      assertThatThrownBy(() -> service.save(productId,next,ADMIN)).isInstanceOf(IllegalArgumentException.class);
    }
    next.setSelections(Map.of("9",recipe(one,two)));
    assertThatThrownBy(() -> service.save(productId,next,ADMIN)).hasMessageContaining("配方");
    assertThat(service.read(productId,null,ADMIN).rowVersion()).isEqualTo(first.rowVersion());
  }

  @Test void realDrawingNumberOrExistingChildrenTakePriorityOverResinText() throws Exception {
    var file = drawing(List.of(List.of("1",raw,"聚氨酯","1","A:B=50%","","","1"),
        List.of("2","/","环氧","1","A:B=50%"),List.of("2.1",raw,"甲组分","1","","","","3"),
        List.of("3","/","硅胶","1","A:B=50%"),List.of("4","/","环氧","1","A:A=50%")));
    var preview=service.preview(productId,"有明确图号或下级.xlsx",file,ADMIN);
    var nodes=service.save(productId,upload(preview.upload().sha256(),0),ADMIN).bom().nodes();
    assertThat(nodes).hasSize(5).noneMatch(node -> node.pending() != null && "RECIPE".equals(node.pending().kind()));
    assertThat(nodes.get(0).resolvedMaterialCode()).isEqualTo(raw);
    assertThat(nodes.get(1).input().attribute()).isEqualTo("制造件");
    assertThat(nodes.get(2).quantityPerTop()).isEqualByComparingTo("0.003");
  }

  private void excludeLiquidGlue() {
    jdbc.update("""
        INSERT INTO lp_bom_settlement_rule(rule_code,rule_name,rule_category,settlement_action,settlement_row_type,
          match_condition_json,mark_subtree_cost_required,priority,enabled)
        VALUES(?, '财务主分类筛选','AUXILIARY_EXCLUDE','EXCLUDE','EXCLUDED',
          '{"nodeConditions":[{"field":"main_category_code","op":"IN","values":["181841442"]}]}',0,40,1)
        """,key);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181841442',main_category_name='液体胶',unit='支' WHERE material_code=?",raw);
  }

  @Test void manuallyChosenAuxiliaryRemainsExcludedAfterAnotherSaveAndSubmitValidation() throws Exception {
    excludeLiquidGlue();
    var file = drawing(List.of(List.of("1","/","测试件","1","ABC"),List.of("9","/","硅胶","1","HJ 9003")));
    var preview = service.preview(productId,"辅料.xlsx",file,ADMIN);
    var hash = preview.upload().sha256();
    var request = upload(hash,0);
    var item = new TechnicalBomSelection(null,"PURCHASE","ABC","只",null);
    var chosen = new TechnicalBomSelection(raw,null,null,null,null);
    request.setSelections(Map.of("1",item,"9",chosen));
    var saved = service.save(productId,request,ADMIN);
    assertThat(saved.bom().ready()).isTrue();
    assertThat(saved.bom().nodes()).extracting(node -> node.input().hierarchy()).containsExactly("1");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.versionId()).orElseThrow())).isEmpty();
    var reopened = service.read(productId,null,ADMIN);
    assertThat(reopened.bom().selections()).containsEntry("9",chosen);
    assertThat(reopened.bom().upload().excluded()).containsExactly(new TechnicalBomContent.Excluded("9","硅胶",raw,false));
    var again = upload(hash,reopened.rowVersion());
    again.setSelections(reopened.bom().selections());
    var repeated = service.save(productId,again,ADMIN);
    assertThat(repeated.bom().ready()).isTrue();
    assertThat(repeated.bom().nodes()).hasSize(1);
    var reset = upload(hash,repeated.rowVersion());
    reset.setSelections(Map.of("1",item));
    var pending = service.save(productId,reset,ADMIN);
    assertThat(pending.bom().nodes().getLast().pending().kind()).isEqualTo("SUPPLY");
  }

  @Test void recipeRespectsExclusionWithoutDroppingItsOtherComponentOrLosingTheSelection() throws Exception {
    excludeLiquidGlue();
    String a = key.toUpperCase(Locale.ROOT) + "-A", b = a + "-B";
    var file = drawing(List.of(List.of("8","/","环氧","1",a+":"+b+"=50%")));
    var preview = service.preview(productId,"配方辅料.xlsx",file,ADMIN);
    var request = upload(preview.upload().sha256(),0);
    request.setSelections(Map.of("8",recipe(new Entry(a,raw,BigDecimal.ONE),new Entry(b,null,new BigDecimal("0.001"),"千克"))));
    var saved = service.save(productId,request,ADMIN);
    assertThat(saved.bom().ready()).isTrue();
    assertThat(saved.bom().nodes()).extracting(node -> node.input().hierarchy()).containsExactly("8","8.2");
    assertThat(saved.bom().upload().excluded()).containsExactly(new TechnicalBomContent.Excluded("8.1",a,raw,true));
    assertThat(saved.bom().selections()).containsOnlyKeys("8");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.versionId()).orElseThrow())).isEmpty();
  }

  @Test void uploadedGoldUsesDirectParentAndEachCountOnceAfterChoosingTheActualMaterial() throws Exception {
    setMeasuredMaterial("卷");
    issue("卷","0.000074",2);
    issue("卷","0.000074",2); // 同一 U9 版本、行和发料量可能重复导入。
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,organization_code,material_name,drawing_no,material_spec,unit,
          shape_attr,main_category_code,main_category_name,active_flag,source_type,import_batch_id)
        VALUES(?,'COMMERCIAL','磁环','/','/','只','采购件','30101','原材料',1,'U9_API',?)
        """,key+"-MAGNET",key);
    var file = drawing(List.of(List.of("2", make, "芯体部件", "3"), List.of("2.5", "/", "金丝", "2", "HD2-30")));
    var preview = service.preview(productId, "金丝.xlsx", file, ADMIN);
    var first = service.save(productId, upload(preview.upload().sha256(),0), ADMIN);
    var pending = first.bom().nodes().getLast();
    assertThat(pending.resolvedMaterialCode()).isNull();
    assertThat(pending.pending().kind()).isEqualTo("SUPPLY");
    var choice = upload(preview.upload().sha256(),first.rowVersion());
    choice.setSelections(Map.of("2.5", new TechnicalBomSelection(raw,null,null,null,null)));
    var saved = service.save(productId,choice,ADMIN);
    var gold = saved.bom().nodes().getLast();
    assertThat(gold.input().drawing().code()).isEqualTo("/");
    assertThat(gold.input().drawing().count()).isEqualByComparingTo("2");
    assertThat(gold.input().drawing().unitUsage()).isEqualByComparingTo("0.000037");
    assertThat(gold.quantityPerParent()).isEqualByComparingTo("0.000074");
    assertThat(gold.quantityPerTop()).isEqualByComparingTo("0.000222");
    var reopened = service.read(productId,null,ADMIN);
    assertThat(reopened.bom()).isEqualTo(saved.bom());
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.versionId()).orElseThrow())).isEmpty();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"卷","米","升","毫升","平方米","kg"})
  void measuredIssueIsNotCancelledByDividingByTheAlreadyConvertedAmount(String unit) throws Exception {
    setMeasuredMaterial(unit);
    issue(unit,"0.000074",2);
    var file = drawing(List.of(List.of("1",make,"芯体部件","1"),List.of("1.1",raw,"金丝","2","HD2-30","","","4")));
    var preview = service.preview(productId,"测量.xlsx",file,ADMIN);
    var saved = service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    var part = saved.bom().nodes().getLast();
    assertThat(part.input().drawing().unitUsage()).isEqualByComparingTo("0.000037");
    assertThat(part.quantityPerParent()).isEqualByComparingTo("0.000074");
  }

  @Test void reelWithoutMatchingParentWaitsForUnitConsumptionAndPreservesManualConsumption() throws Exception {
    setMeasuredMaterial("卷");
    issue("卷","0.000074",2);
    var file = drawing(List.of(List.of("1",raw,"金丝","2")));
    var preview = service.preview(productId,"无上级.xlsx",file,ADMIN);
    var first = service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    assertThat(first.bom().nodes().getFirst().quantityPerParent()).isNull();
    assertThat(first.bom().nodes().getFirst().pending().kind()).isEqualTo("USAGE");
    var choice = upload(preview.upload().sha256(),first.rowVersion());
    choice.setSelections(Map.of("1",new TechnicalBomSelection(null,null,null,null,new BigDecimal("0.000042"))));
    var saved = service.save(productId,choice,ADMIN);
    assertThat(saved.bom().nodes().getFirst().quantityPerParent()).isEqualByComparingTo("0.000084");
  }

  @Test void suggestionsRequireTaskAccessAndOnlyOfferCurrentOrganizationLiveParts() {
    setMeasuredMaterial("卷");
    String alloy = key + "Au%_";
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_4_material=? WHERE material_code=?", alloy, raw);
    jdbc.update("UPDATE lp_material_master_raw SET global_seg_4_material=? WHERE material_code=?", key+"AuXYZ", make);
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,organization_code,material_name,active_flag,source_type,import_batch_id)
        VALUES(?,'HOUSEHOLD','键合金丝',1,'U9_API',?),(?,'COMMERCIAL','键合金丝',0,'U9_API',?)
        """,key+"-OTHER",key,key+"-OLD",key);
    for (var keyword : List.of("金丝",alloy,"HD2-30",raw)) {
      assertThat(manufacturing.partSuggestions(productId,keyword,ADMIN))
          .filteredOn(o -> o.materialNo().startsWith(key)).singleElement().satisfies(option -> {
            assertThat(option.materialNo()).isEqualTo(raw);
            assertThat(option.unit()).isEqualTo("卷");
            assertThat(option.material()).isEqualTo(alloy);
            assertThat(option.shapeAttr()).isEqualTo("采购件");
          });
    }
    assertThat(manufacturing.partSuggestions(productId,"/",ADMIN)).isEmpty();
    assertThat(manufacturing.options(productId,"金丝",false,ADMIN)).isEmpty();
    var outsider = new TechnicalDataActor(912L,"未分派",Set.of("technical:data:task:edit"));
    assertThatThrownBy(() -> manufacturing.partSuggestions(productId,"金丝",outsider)).hasMessageContaining("无权");
  }

  @Test void reopeningAnOldPlaceholderDraftDropsStaleSuggestionsWithoutWritingTheVersion() throws Exception {
    var preview = service.preview(productId,"旧表.xlsx",drawing(List.of(List.of("1","/","金丝","1"))),ADMIN);
    var saved = service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    jdbc.update("""
        UPDATE lp_quote_tech_data_version SET technical_bom_json=JSON_SET(technical_bom_json,'$.nodes[0].pending',
          JSON_OBJECT('kind','MATERIAL','message','查到 2 个料号，请选一个',
            'candidates',JSON_ARRAY(JSON_OBJECT('code','230000016','name','磁环')))) WHERE id=?
        """,saved.versionId());
    var reopened = service.read(productId,null,ADMIN);
    var pending = reopened.bom().nodes().getFirst().pending();
    assertThat(pending.kind()).isEqualTo("SUPPLY");
    assertThat(pending.candidates()).isEmpty();
    assertThat(reopened.rowVersion()).isEqualTo(saved.rowVersion());
    assertThat(repository.findVersion(saved.versionId()).orElseThrow().getTechnicalBomJson()).contains("磁环");
    assertThat(service.read(productId,saved.versionId(),ADMIN).bom().nodes().getFirst().pending().kind()).isEqualTo("MATERIAL");
  }

  @Test void conflictingReelIssuesRequireAnExplicitUsage() throws Exception {
    setMeasuredMaterial("卷");
    issue("卷","0.000037",1);
    issue("卷","0.000042",1);
    var file = drawing(List.of(List.of("1",make,"芯体","1"), List.of("1.1",raw,"金丝","1")));
    var preview = service.preview(productId, "两条用量.xlsx", file, ADMIN);
    var saved = service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    assertThat(saved.bom().nodes().getLast().pending().kind()).isEqualTo("USAGE");
  }

  @Test void differentMaterialsWithSameNameDoNotShareTheSlashOrEachOthersPriceKey() throws Exception {
    var file = drawing(List.of(List.of("1","/","焊环","1","S1"),List.of("2","／","焊环","1","S2"),
        List.of("3","/","胶水","1","胶水"),List.of("4","-","螺钉","1","/")));
    var preview = service.preview(productId,"无编号.xlsx",file,ADMIN);
    var request = upload(preview.upload().sha256(),0);
    var fallback = new TechnicalBomSelection(null,"PURCHASE","/","件",null);
    request.setSelections(Map.of("1",fallback, "2",fallback, "3",fallback,"4",fallback));
    var saved = service.save(productId,request,ADMIN);
    var actual = service.read(productId,null,ADMIN).bom();
    assertThat(actual.nodes()).extracting(n -> n.selection().itemNo())
        .containsExactly("焊环 · S1","焊环 · S2","胶水","螺钉");
    assertThat(actual.nodes()).extracting(TechnicalBomContent.Node::resolvedMaterialCode).doesNotHaveDuplicates();
    assertThat(actual.ready()).isTrue();
    assertThat(actual).isEqualTo(saved.bom());
  }

  @Test void twoBallsAtHalfAGramCostTenCentsPerHundredYuanKilogram() throws Exception {
    var file = drawing(List.of(List.of("1",raw,"钢球","2","钢","","","0.5","")));
    var preview = service.preview(productId, "steel.xlsx", file, ADMIN);
    assertThat(preview.issues()).isEmpty();
    var saved = service.save(productId, upload(preview.upload().sha256(), 0), ADMIN);
    var ball = saved.bom().nodes().getFirst();
    assertThat(ball.input().drawing().count()).isEqualByComparingTo("2");
    assertThat(ball.input().drawing().unitUsage()).isEqualByComparingTo("0.0005");
    assertThat(ball.quantityPerParent()).isEqualByComparingTo("0.001");
    assertThat(ball.quantityPerTop().multiply(new BigDecimal("100"))).isEqualByComparingTo("0.10");
  }

  @Test void repeatedAmbiguousDrawingIsChosenByHierarchyAndOnlyOneDraftSurvives() throws Exception {
    String drawing = key + "-D";
    jdbc.update("UPDATE lp_material_master_raw SET drawing_no=? WHERE material_code IN (?,?)",drawing,raw,make);
    var file = drawing(List.of(List.of("1",drawing,"阀体","2","","","","0.5",""),
        List.of("2",drawing,"阀体","1","","","","0.5","")));
    var preview = service.preview(productId,"ambiguous.xlsx",file,ADMIN);
    assertThat(preview.issues()).isEmpty();
    var first = service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    assertThat(first.bom().nodes()).hasSize(2).allSatisfy(node -> {
      assertThat(node.pending().kind()).isEqualTo("MATERIAL");
      assertThat(node.pending().candidates()).extracting(TechnicalBomReferenceQuery.Candidate::code)
          .containsExactlyInAnyOrder(raw,make);
      assertThat(node.resolvedMaterialCode()).isNull();
    });
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(first.versionId()).orElseThrow())).hasSize(2);
    assertThat(preparation.snapshot(itemId,"2026-11","COMMERCIAL","210","","DEFAULT")).isNull();
    var next = upload(preview.upload().sha256(),first.rowVersion());
    next.setSelections(Map.of("1",new TechnicalBomSelection("unrelated",null,null,null,null)));
    assertThatThrownBy(() -> service.save(productId,next,ADMIN)).hasMessageContaining("候选料号");
    var picked = new TechnicalBomSelection(raw,null,null,null,null);
    next.setSelections(Map.of("1",picked));
    var second = service.save(productId,next,ADMIN);
    assertThat(second.versionId()).isEqualTo(first.versionId());
    assertThat(nodeOptions.candidates(productId,"1",second.rowVersion(),ADMIN))
        .extracting(TechnicalBomReferenceQuery.Candidate::code).containsExactlyInAnyOrder(raw,make);
    assertThatThrownBy(() -> nodeOptions.candidates(productId,"1",first.rowVersion(),ADMIN)).hasMessageContaining("刷新");
    assertThatThrownBy(() -> nodeOptions.scrap(productId,"1",second.rowVersion(),ADMIN)).hasMessageContaining("自制件");
    assertThat(second.bom().pendingMessages()).hasSize(1);
    next.setExpectedVersion(second.rowVersion());
    next.setSelections(Map.of("1",picked,"2",picked));
    var last = service.save(productId,next,ADMIN);
    assertThat(last.versionId()).isEqualTo(first.versionId());
    assertThat(last.bom().ready()).isTrue();
    assertThat(last.bom().nodes()).extracting(n -> n.input().attribute()).containsExactly("采购件","采购件");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(last.versionId()).orElseThrow())).isEmpty();
    assertThat(service.read(productId,null,ADMIN).bom()).isEqualTo(last.bom());
  }

  @Test void missingWeightOrSupplyCanBeCompletedOnTheSameUploadedTree() throws Exception {
    var file = drawing(List.of(List.of("1",raw,"钢球","2"), List.of("2","D-" + key,"部件","3")));
    var preview = service.preview(productId,"pending.xlsx",file,ADMIN);
    var first = service.save(productId, upload(preview.upload().sha256(),0),ADMIN);
    assertThat(first.bom().nodes()).extracting(n -> n.pending().kind()).containsExactly("USAGE","SUPPLY");
    var choice = upload(preview.upload().sha256(),first.rowVersion());
    choice.setSelections(Map.of("1",new TechnicalBomSelection(null,null,null,null,new BigDecimal("0.0005")),
        "2",new TechnicalBomSelection(null,"PURCHASE",key,"只",null)));
    var last = service.save(productId,choice,ADMIN);
    assertThat(last.bom().ready()).isTrue();
    assertThat(last.bom().nodes().getFirst().quantityPerTop()).isEqualByComparingTo("0.001");
    assertThat(last.bom().nodes().getLast().resolvedMaterialCode()).startsWith("DRAW-P:");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
  void uploadedBomKeepsItsSubmittedBranchAfterSourceRowsAreReimported(boolean hierarchy) throws Exception {
    jdbc.update("""
        INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,
          parent_material_no,child_material_no,child_material_name,bom_purpose,bom_version,bom_status,
          child_type,child_seq,qty_per_parent,parent_base_qty,effective_from,effective_to,shape_attr,issue_unit,stock_unit)
        VALUES(?,'U9_API',NOW(),'210',?,?,?,'主制造','F004','已核准','STANDARD',10,0.01435170,1,
          '2026-01-01','9999-12-31','采购件','kg','kg')
        """, key, make, raw, raw);
    if (hierarchy) {
      for (int level : List.of(0, 1)) {
        String code = level == 0 ? make : raw;
        String shape = level == 0 ? "制造件" : "采购件";
        var quantity = level == 0 ? BigDecimal.ONE : new BigDecimal("0.01435170");
        jdbc.update("""
            INSERT INTO lp_bom_raw_hierarchy(price_org_code,top_product_code,parent_code,material_code,
              level,path,sort_seq,qty_per_parent,qty_per_top,material_name,shape_attr,source_category,
              bom_purpose,bom_version,bom_status,is_leaf,effective_from,effective_to,source_type,
              source_import_batch_id,build_batch_id,built_at,business_unit_type,source_line_key,child_type)
            VALUES('210',?,?,?,?,?,10,?,?,?,?,?,'主制造','F004','已核准',?,'2026-01-01',
              '9999-12-31','U9',?,?,NOW(),'COMMERCIAL',?,'STANDARD')
            """, make, make, code, level, "/" + make + "/" + (level == 0 ? "" : raw + "/"),
            quantity, quantity, code, shape, shape, level, key, key, UUID.randomUUID().toString());
      }
    }
    var file = drawing(List.of(List.of("1", make, "阀体", "2", "黄铜", "", "", "100", "")));
    var preview = service.preview(productId, "退回明细.xlsx", file, ADMIN);
    var saved = service.save(productId, upload(preview.upload().sha256(), 0), ADMIN);
    assertThat(saved.bom().nodes()).hasSize(2);
    var relation = saved.bom().nodes().getLast().reference();
    assertThat(relation.sourcePath()).startsWith(hierarchy ? "RAW:" : "U9SRC:");
    var product = repository.findProduct(productId).orElseThrow();
    var version = repository.findVersion(saved.versionId()).orElseThrow();
    assertThat(service.validateCurrent(product, version)).isEmpty();

    String table = hierarchy ? "lp_bom_raw_hierarchy" : "lp_bom_u9_source";
    long row = hierarchy ? relation.hierarchyId() : relation.u9RowId();
    assertThat(jdbc.update("UPDATE " + table + " SET id = id + 5000000 WHERE id = ?", row)).isOne();
    assertThat(service.validateCurrent(product, version)).isEmpty();
    assertThat(repository.findVersion(saved.versionId()).orElseThrow().getTechnicalBomJson())
        .isEqualTo(version.getTechnicalBomJson());

    assertThat(jdbc.update("UPDATE " + table + " SET qty_per_parent = 0.01758755 WHERE id = ?", row + 5000000)).isOne();
    assertThat(service.validateCurrent(product, version)).isNotEmpty();
  }

  @Test void missingManufacturingMaterialIsDraftableAndBlocksSubmission() throws Exception {
    var file = drawing(List.of(List.of("1",make,"阀体","2","黄铜","","","100","")));
    var preview = service.preview(productId,"pending.xlsx",file,ADMIN);
    assertThat(preview.issues()).isEmpty();
    var saved = service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    assertThat(saved.bom().nodes().getFirst().pending().kind()).isEqualTo("RAW");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.versionId()).orElseThrow())).anyMatch(msg -> msg.contains("阀体") && msg.contains("用料"));
    assertThat(preparation.snapshot(itemId,"2026-11","COMMERCIAL","210","","DEFAULT")).isNull();
  }

  private void scrap(String code) {
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type,created_at,updated_at) VALUES('2026-11','FINANCE',?,?,'kg',1,'COMMERCIAL',NOW(),NOW())",raw,code);
  }
  private void material(TechnicalBomSaveRequest request, String path, String process, String scrapCode) throws Exception {
    var row = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingSaveRequest.Item();
    row.setRawMaterialNo(raw);
    row.setProcessType(process);
    row.setGrossWeightKg(new BigDecimal("0.25"));
    row.setScrapMaterialNo(scrapCode);
    request.setMaterials(Map.of(path, row));
  }

  @Test void oneManufacturingNodeAtATimeRechecksScrapAndKeepsOnlyMatchingBranches() throws Exception {
    var file = drawing(List.of(List.of("1",make,"阀体","2","铜","","","100",""),
        List.of("2",make,"阀体","3","铜","","","150","")));
    var sha = service.preview(productId,"用料.xlsx",file,ADMIN).upload().sha256();
    var original = service.save(productId,upload(sha,0),ADMIN);
    assertThat(nodeOptions.scrap(productId,"1",original.rowVersion(),ADMIN)).isEmpty();
    assertThatThrownBy(() -> nodeOptions.scrap(productId,"9",original.rowVersion(),ADMIN)).hasMessageContaining("零件");
    var request = upload(sha,original.rowVersion());
    material(request,"1","原材料加工",null);
    assertThatThrownBy(() -> service.save(productId,request,ADMIN)).hasMessageContaining("缺少回收废料，请选择或手工填写");
    scrap(key + "-A"); scrap(key + "-B");
    assertThatThrownBy(() -> service.save(productId,request,ADMIN)).hasMessageContaining("请选择");
    material(request,"1","原材料加工",key+"-B");
    var partial = service.save(productId,request,ADMIN);
    assertThat(partial.bom().pendingMessages()).singleElement().asString().startsWith("2 ");
    assertThat(partial.bom().nodes().get(1).quantityPerTop()).isEqualByComparingTo("0.50");
    var second = upload(sha,partial.rowVersion());
    material(second,"2","原材料加工",key+"-A");
    var complete = service.save(productId,second,ADMIN);
    assertThat(complete.bom().ready()).isTrue();
    assertThat(complete.versionId()).isEqualTo(original.versionId());
    assertThat(complete.bom().nodes()).extracting(n -> n.input().hierarchy()).containsExactly("1","1.1","2","2.1");
    assertThat(complete.bom().nodes().getLast().quantityPerTop()).isEqualByComparingTo("0.75");
    var inputs = costingInputs.read(complete.bom(),complete.versionId());
    assertThat(inputs.values()).extracting(i -> i.material().evidence().scrapMappings().getFirst().materialNo())
        .containsExactlyInAnyOrder(key+"-B",key+"-A");
    var product = repository.findProduct(productId).orElseThrow();
    var version = repository.findVersion(complete.versionId()).orElseThrow();
    assertThat(service.validateCurrent(product,version)).isEmpty();
    jdbc.update("DELETE FROM lp_material_scrap_effective_ref WHERE material_code=? AND scrap_code=?",raw,key+"-A");
    assertThat(service.validateCurrent(product,version)).isNotEmpty();
    var other = drawing(List.of(List.of("1",make,"新阀体","1","铜","","","115","")));
    var newHash = service.preview(productId,"另外的表.xlsx",other,ADMIN).upload().sha256();
    var replaced = service.save(productId,upload(newHash,complete.rowVersion()),ADMIN);
    assertThat(replaced.bom().ready()).isFalse();
    assertThat(replaced.bom().nodes()).hasSize(1);
  }

  @Test void referenceManufacturingLeafSupportsBlankAndNeverMutatesReference() throws Exception {
    jdbc.update("UPDATE lp_material_master_raw SET unit='只' WHERE material_code=?",raw);
    scrap(key + "-A");
    var ctx=contexts.read(repository.findTask(taskId).orElseThrow(),repository.findProduct(productId).orElseThrow()).context();
    var evidence=new TechnicalBomContent.Reference("REF","已有成品","MODEL","","COMMERCIAL","210","主制造",List.of("F001"),ctx.bomEffectiveDate(),"f".repeat(64));
    var rows=List.of(rows("250").getFirst());
    when(references.read(any(),eq("REF"))).thenReturn(new TechnicalBomReferenceQuery.Result(
        new TechnicalBomRows.Product("REF","已有成品","MODEL",""),rows,evidence,Map.of(),List.of()));
    var request=new TechnicalBomSaveRequest();
    request.setEntryMode("REFERENCE"); request.setExpectedVersion(0); request.setReferenceCode("REF");
    request.setReferenceFingerprint(evidence.fingerprint()); request.setQuantities(Map.of("1",new BigDecimal("4")));
    var draft=service.save(productId,request,ADMIN);
    assertThat(draft.bom().nodes().getFirst().pending().kind()).isEqualTo("RAW");
    request.setExpectedVersion(draft.rowVersion());
    material(request,"1","毛坯加工",null);
    var ready=service.save(productId,request,ADMIN);
    assertThat(ready.bom().ready()).isTrue();
    assertThat(ready.bom().nodes().getLast().quantityPerTop()).isEqualByComparingTo("4");
    assertThat(rows.getFirst().quantity()).isEqualByComparingTo("2");
    assertThat(costingInputs.read(ready.bom(),ready.versionId()).values()).singleElement().satisfies(input -> {
      assertThat(input.material().evidence().processType()).isEqualTo("毛坯加工");
      assertThat(input.material().grossWeightKg()).isEqualByComparingTo("0.25");
    });
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),repository.findVersion(ready.versionId()).orElseThrow())).isEmpty();
  }

  @Test void modelOnlyUploadRetainsBranchesUnitsAndOriginalFileAndFreezesWithoutGalleryForm() throws Exception {
    finishedProduct();
    aux(key,"0");
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181811432' WHERE material_code=?",raw);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_name='包装组件' WHERE material_code=?",make);
    var preview=service.preview(productId,"自编BOM.xlsx",workbook("250"),ADMIN);
    assertThat(preview.issues()).isEmpty(); assertThat(preview.rows()).hasSize(3);
    var saved=service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    assertThat(saved.bom().product().code()).isEmpty(); assertThat(saved.bom().scope().oaFormItemId()).isEqualTo(itemId);
    assertThat(saved.bom().nodes().get(1).quantityPerParent()).isEqualByComparingTo("0.25");
    assertThat(saved.bom().nodes().get(1).quantityPerTop()).isEqualByComparingTo("0.5");
    assertThat(saved.bom().nodes().get(2).quantityPerTop()).isEqualByComparingTo("3");
    assertThat(codec.drawingBom(repository.findVersion(saved.versionId()).orElseThrow())).isNull();
    assertThat(service.file(productId,null,ADMIN).sha256()).isEqualTo(preview.upload().sha256());
    var snapshot=preparation.snapshot(itemId,"2026-11","COMMERCIAL","210","","DEFAULT");
    assertThat(snapshot).isNull();
    var privateRows=TechnicalBomPreparationSource.rows(saved.bom(),saved.versionId(),"TB:PREVIEW",saved.bom().checkedAt());
    assertThat(privateRows).hasSize(4);
    assertThat(privateRows.get(2).getQtyPerTop()).isEqualByComparingTo("0.5");
    assertThat(preparation.snapshot(itemId,"2026-11","COMMERCIAL","210","","DEFAULT")).isNull();
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),repository.findVersion(saved.versionId()).orElseThrow())).isEmpty();
    var frozen=new TransactionTemplate(transactions).execute(status->versions.freezeAdmin(repository.lockProduct(productId).orElseThrow(),saved.rowVersion(),ADMIN));
    assertThat(codec.technicalBom(frozen).nodes()).hasSize(3);
    assertThat(frozen.getVersionStatus()).isEqualTo("FROZEN");
    assertThatThrownBy(()->service.save(productId,upload(preview.upload().sha256(),saved.rowVersion()),ADMIN)).isInstanceOf(TechnicalDataTaskException.class);
  }
  @Test void numericIdentifiersSurvivePreviewSaveAndRecheckWithoutOverwritingOnConflict() throws Exception {
    String code = "9990000055118";
    jdbc.update("UPDATE lp_material_master_raw SET material_code=? WHERE material_code=?", code, raw);
    byte[] bytes;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(workbook("250"))); var out = new ByteArrayOutputStream()) {
      var sheet = book.getSheet(TechnicalBomWorkbook.ENTRY);
      sheet.getRow(1).getCell(0).setCellValue(1);
      sheet.getRow(2).getCell(0).setCellValue(1.1);
      sheet.getRow(2).getCell(1).setCellValue(Long.parseLong(code));
      sheet.getRow(3).getCell(1).setCellValue(code);
      book.write(out);
      bytes = out.toByteArray();
    }
    var preview = service.preview(productId, "BOM填写模板.xlsx", bytes, ADMIN);
    assertThat(preview.issues()).isEmpty();
    var saved = service.save(productId, upload(preview.upload().sha256(), 0), ADMIN);
    var child = saved.bom().nodes().get(1);
    assertThat(child.input().hierarchy()).isEqualTo("1.1");
    assertThat(child.resolvedMaterialCode()).isEqualTo(code);
    assertThat(child.quantityPerTop()).isEqualByComparingTo("0.5");
    assertThat(service.validateCurrent(repository.findProduct(productId).orElseThrow(),
        repository.findVersion(saved.versionId()).orElseThrow())).isEmpty();
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes)); var out = new ByteArrayOutputStream()) {
      book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(3).getCell(0).setCellValue(1.1);
      book.write(out);
      var invalid = service.preview(productId, "重复序号.xlsx", out.toByteArray(), ADMIN);
      assertThat(invalid.issues()).singleElement().satisfies(issue -> assertThat(issue.message()).contains("重复", "第3行"));
      assertThat(invalid.upload()).isNull();
    }
    assertThat(service.read(productId, null, ADMIN).bom()).isEqualTo(saved.bom());
    assertThat(service.file(productId, null, ADMIN).bytes()).isEqualTo(bytes);
  }
  @Test void totalWeightAppliesOnceAndDirectIssuesNeverComeFromOtherParents() throws Exception {
    var specification = "QA-1/155 Φ0.25 " + key;
    jdbc.update("UPDATE lp_material_master_raw SET material_spec=?,unit='千克' WHERE material_code=?", specification, raw);
    jdbc.update("""
        INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,parent_material_no,
          production_unit,bom_purpose,bom_version,bom_status,child_seq,child_type,child_material_no,
          child_material_name,qty_per_parent,parent_base_qty,issue_unit,stock_unit,u9_is_cost_flag,effective_from)
        VALUES(?,'U9_API',NOW(),'210',?,'只','主制造','F003','已核准',20,'标准',?,
          '漆包线',0.022964,2,'千克','千克',1,'2020-01-01')
        """, key, make, raw);
    var bytes = drawing(List.of(
        List.of("1", make, "定子绕组", "2", "铜", "", "", "100", "按图"),
        List.of("1.1", specification, "漆包线绕组", "6", "铜", "", "", "0", "按直接母件"),
        List.of("1.2", specification, "漆包线绕组", "6", "铜", "", "", "总重 5.8g", "本层六件合计"),
        List.of("2", specification, "漆包线绕组", "6", "铜", "", "", "5.8", "单件"),
        List.of("3", specification, "漆包线绕组", "6", "铜", "", "", "总重 5.8g", "六件合计"),
        List.of("4", specification, "漆包线绕组", "6", "铜", "", "", "0", "无直接父件")));
    var preview = service.preview(productId, "实测.xlsx", bytes, ADMIN);
    assertThat(preview.issues()).isEmpty();
    var saved = service.save(productId, upload(preview.upload().sha256(), 0), ADMIN);
    var nodes = saved.bom().nodes();
    assertThat(nodes.get(1).input().drawing().unitUsage()).isEqualByComparingTo("0.011482");
    assertThat(nodes.get(1).quantityPerParent()).isEqualByComparingTo("0.068892");
    assertThat(nodes.get(2).quantityPerParent()).isEqualByComparingTo("0.0058");
    assertThat(nodes.get(2).quantityPerTop()).isEqualByComparingTo("0.0116");
    assertThat(nodes.get(3).quantityPerTop()).isEqualByComparingTo("0.0348");
    assertThat(nodes.get(4).input().drawing().totalWeightG()).isEqualByComparingTo("5.8");
    assertThat(nodes.get(4).quantityPerTop()).isEqualByComparingTo("0.0058");
    assertThat(nodes.get(5).resolvedMaterialCode()).isEqualTo(raw);
    assertThat(nodes.get(5).quantityPerParent()).isNull();
    assertThat(nodes.get(5).pending().kind()).isEqualTo("USAGE");
    assertThat(service.read(productId, null, ADMIN).bom()).isEqualTo(saved.bom());
  }

  @Test void originalAccessIsScopedAndDoesNotRevealDraftOrUncommittedReplacement() throws Exception {
    var bytes = workbook("250");
    var first = service.preview(productId, "BOM填写模板.xlsx", bytes, ADMIN);
    String hash = first.upload().sha256();
    assertThat(originals.list(List.of(itemId), ADMIN)).isEmpty();
    var saved = service.save(productId, upload(hash, 0), ADMIN);
    var next = service.preview(productId, "BOM填写模板.xlsx", workbook("500"), ADMIN);
    new TransactionTemplate(transactions).executeWithoutResult(transaction -> {
      service.save(productId, upload(next.upload().sha256(), saved.rowVersion()), ADMIN);
      transaction.setRollbackOnly();
    });
    assertThat(attachments.lease(productId, next.upload().sha256())).isNotNull();
    assertThat(originals.list(List.of(itemId), ADMIN)).extracting(TechnicalBomOriginals.Original::sha256).containsExactly(hash);
    var staff = new TechnicalDataActor(102L, "核算员", Set.of("ROLE_bu_staff","ingest:quote:cost-run:execute"));
    var context = org.springframework.security.core.context.SecurityContextHolder.getContext();
    var previous = context.getAuthentication();
    var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("staff", null);
    context.setAuthentication(auth);
    try {
      auth.setDetails(Map.of("businessUnitType", "COMMERCIAL"));
      assertThat(originals.download(itemId, productId, hash, staff).bytes()).isEqualTo(bytes);
      assertThatThrownBy(() -> originals.download(itemId, productId, next.upload().sha256(), staff)).hasMessageContaining("未找到");
      assertThatThrownBy(() -> originals.download(itemId, productId + 1, hash, staff)).hasMessageContaining("未找到");
      assertThatThrownBy(() -> originals.download(itemId + 1, productId, hash, staff)).hasMessageContaining("未找到");
      var oa = new TechnicalDataActor(staff.userId(), "OA", staff.authorities(), repository.findTask(taskId).orElseThrow().getOaFormId());
      assertThatThrownBy(() -> originals.list(List.of(itemId), oa)).hasMessageContaining("无权");
      auth.setDetails(Map.of("businessUnitType", "HOUSEHOLD"));
      assertThat(originals.list(List.of(itemId), staff)).isEmpty();
      assertThatThrownBy(() -> originals.download(itemId, productId, hash, staff)).hasMessageContaining("未找到");
    } finally { context.setAuthentication(previous); }
    assertThat(lifecycle.discard(productId, next.upload().sha256(), ADMIN)).isTrue();
    assertThat(originals.download(itemId, productId, hash, ADMIN).bytes()).isEqualTo(bytes);
  }

  @Test void invalidWorkbookAndStaleVersionCannotReplaceSavedTree() throws Exception {
    var parsed=service.preview(productId,"BOM.xlsx",workbook("250"),ADMIN);
    var first=service.save(productId,upload(parsed.upload().sha256(),0),ADMIN);
    var wrong=service.preview(productId,"wrong.xlsx",workbook("-1"),ADMIN);
    assertThat(wrong.issues()).anyMatch(issue->issue.message().contains("单重")); assertThat(wrong.upload()).isNull();
    var next=service.preview(productId,"next.xlsx",workbook("500"),ADMIN);
    assertThatThrownBy(()->service.save(productId,upload(next.upload().sha256(),0),ADMIN)).hasMessageContaining("其他会话");
    assertThat(service.read(productId,null,ADMIN).bom().nodes().get(1).quantityPerTop()).isEqualByComparingTo("0.5");
    var second=service.save(productId,upload(next.upload().sha256(),first.rowVersion()),ADMIN);
    assertThat(second.bom().nodes().get(1).quantityPerTop()).isEqualByComparingTo("1");
    assertThat(second.versionId()).isEqualTo(first.versionId());
    assertThat(attachments.lease(productId, parsed.upload().sha256())).isNull();
    assertThat(lifecycle.referenced(productId, parsed.upload().sha256())).isTrue();
    assertThat(lifecycle.discard(productId, parsed.upload().sha256(), ADMIN)).isFalse();
    assertThat(originals.list(List.of(itemId), ADMIN)).extracting(TechnicalBomOriginals.Original::fileName)
        .containsExactly("next.xlsx", "BOM.xlsx");
    assertThat(originals.download(itemId, productId, parsed.upload().sha256(), ADMIN).sha256()).isEqualTo(parsed.upload().sha256());
    assertThat(service.file(productId, null, ADMIN).sha256()).isEqualTo(next.upload().sha256());
    var unauthorized=new TechnicalDataActor(102L,"其他技术员",Set.of("technical:data:task:edit"));
    assertThatThrownBy(()->service.read(productId,null,unauthorized)).hasMessageContaining("无权");
  }
  @Test void referenceEditsOnlyQuantitiesAndRejectsChangedSource() {
    var c=contexts.read(repository.findTask(taskId).orElseThrow(),repository.findProduct(productId).orElseThrow()).context();
    var evidence=new TechnicalBomContent.Reference("REAL-FINISHED","已有成品","REF-MODEL","","COMMERCIAL","210","主制造",List.of("F001"),c.bomEffectiveDate(),"f".repeat(64));
    var sourceRows=rows("250"); var lines=new LinkedHashMap<String,TechnicalBomContent.ReferenceLine>();
    sourceRows.forEach(row->lines.put(row.hierarchy(),new TechnicalBomContent.ReferenceLine((long)row.lineNo(),null,"/REAL/"+row.hierarchy()+"/","F001",row.quantity(),BigDecimal.ONE,row.quantity())));
    when(references.read(any(),eq("REAL-FINISHED"))).thenReturn(new TechnicalBomReferenceQuery.Result(new TechnicalBomRows.Product("REAL-FINISHED","已有成品","REF-MODEL",""),sourceRows,evidence,lines,List.of()));
    var preview=service.reference(productId,"REAL-FINISHED",ADMIN); assertThat(preview.product().code()).isEmpty();
    var request=new TechnicalBomSaveRequest(); request.setEntryMode("REFERENCE"); request.setExpectedVersion(0); request.setReferenceCode("REAL-FINISHED"); request.setReferenceFingerprint(evidence.fingerprint());
    request.setQuantities(Map.of("1",new BigDecimal("4"),"1.10",new BigDecimal("250"),"2",new BigDecimal("3")));
    var saved=service.save(productId,request,ADMIN); assertThat(saved.bom().nodes().get(1).quantityPerTop()).isEqualByComparingTo("1");
    assertThat(saved.bom().nodes().get(0).reference().originalQuantityPerParent()).isEqualByComparingTo("2");
    var refreshed = new TechnicalBomContent.Reference(evidence.productCode(), evidence.productName(), evidence.model(),
        evidence.specification(), evidence.materialOrgCode(), evidence.priceOrgCode(), evidence.purpose(), List.of("F002"),
        evidence.effectiveDate(), "e".repeat(64));
    var refreshedLines = new LinkedHashMap<String, TechnicalBomContent.ReferenceLine>();
    lines.forEach((path, row) -> refreshedLines.put(path, new TechnicalBomContent.ReferenceLine(row.hierarchyId() + 100,
        row.u9RowId(), row.sourcePath(), "F002", row.sourceChildQuantity(), row.parentBaseQuantity(), row.originalQuantityPerParent())));
    when(references.read(any(),eq("REAL-FINISHED"))).thenReturn(new TechnicalBomReferenceQuery.Result(
        new TechnicalBomRows.Product("REAL-FINISHED","已有成品","REF-MODEL",""),sourceRows,refreshed,refreshedLines,List.of()));
    var product = repository.findProduct(productId).orElseThrow();
    var version = repository.findVersion(saved.versionId()).orElseThrow();
    assertThat(service.validateCurrent(product, version)).isEmpty();
    assertThat(codec.technicalBom(version)).isEqualTo(saved.bom());
    request.setExpectedVersion(saved.rowVersion()); request.setReferenceFingerprint("changed");
    assertThatThrownBy(()->service.save(productId,request,ADMIN)).hasMessageContaining("参考BOM已变化");
    assertThat(service.read(productId,null,ADMIN).bom().scope().costingProductCode()).isEqualTo(QuoteProductIdentityUtils.resolveCostingCode(null,model,null));
  }
  private void finishedProduct() {
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,material_model,unit,organization_code,
            import_batch_id,active_flag,main_category_code,shape_attr,product_attr)
        VALUES(?, '成品', ?, '件','COMMERCIAL',?,1,'10','制造件','标准品')
        """,key,model,key);
  }

  private void aux(String code, String amount) {
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,subject_name,
          source_table,source_row_ids,amount_yuan,business_unit_type)
        VALUES(2026,'AUX_SUBJECT',?,'2026-01','0201','工艺辅料','cms_product_subject_cost_raw','1',?,'COMMERCIAL')
        """,code,new BigDecimal(amount));
  }
  @Test void quotedAuxiliaryEvenAtZeroTakesPriorityOverReferenceAndRechecksAfterSourceChange() {
    var c=contexts.read(repository.findTask(taskId).orElseThrow(),repository.findProduct(productId).orElseThrow()).context();
    var ref=key+"-REF";
    var evidence=new TechnicalBomContent.Reference(ref,"已有成品","REF-MODEL","","COMMERCIAL","210","主制造",List.of("F001"),c.bomEffectiveDate(),"f".repeat(64));
    when(references.read(any(),eq(ref))).thenReturn(new TechnicalBomReferenceQuery.Result(
        new TechnicalBomRows.Product(ref,"已有成品","REF-MODEL",""),rows("250"),evidence,Map.of(),List.of()));
    var request=new TechnicalBomSaveRequest(); request.setEntryMode("REFERENCE"); request.setExpectedVersion(0);
    request.setReferenceCode(ref); request.setReferenceFingerprint(evidence.fingerprint());
    request.setQuantities(Map.of("1",new BigDecimal("4"),"1.10",new BigDecimal("250"),"2",new BigDecimal("3")));
    service.save(productId,request,ADMIN);
    var types=Set.of(TechnicalDataModuleType.AUXILIARY);
    assertThat(publicSources.checkDataSources(c,types).getFirst().availability()).isEqualTo(TechnicalDataAvailability.MISSING);
    aux(ref,"2");
    assertThat(publicSources.checkDataSources(c,types).getFirst().sourceReference()).isEqualTo("CMS_AUX:"+ref+":2026-11");
    finishedProduct();
    aux(key,"0");
    assertThat(publicSources.checkDataSources(c,types).getFirst().sourceReference()).isEqualTo("CMS_AUX:"+key+":2026-11");
    jdbc.update("UPDATE cms_cost_source_effective SET period='2026-12' WHERE parent_code=?",key);
    assertThat(publicSources.checkDataSources(c,types).getFirst().sourceReference()).isEqualTo("CMS_AUX:"+ref+":2026-11");
  }

  @Test void savedBomCoversOnlyMaterialsAndStableSaveKeepsPrivateInputs() throws Exception {
    var preview=service.preview(productId,"BOM.xlsx",workbook("250"),ADMIN);
    var first=service.save(productId,upload(preview.upload().sha256(),0),ADMIN);
    var before=preparation.snapshot(itemId,"2026-11","COMMERCIAL","210","","DEFAULT");
    var second=service.save(productId,upload(preview.upload().sha256(),first.rowVersion()),ADMIN);
    assertThat(second.bom().checkedAt()).isEqualTo(first.bom().checkedAt());
    assertThat(before).isNull();
    assertThat(second.bom().inputBasis()).isEqualTo(first.bom().inputBasis());
    assertThat(preparation.snapshot(itemId,"2026-11","COMMERCIAL","210","","DEFAULT")).isNull();
    var modules=taskRepository.findModules(productId);
    assertThat(modules).filteredOn(m -> "MANUFACTURING".equals(m.getModuleType())).singleElement()
        .satisfies(m -> assertThat(m.getRequiredFlag()).isZero());
    assertThat(modules).filteredOn(m -> Set.of("AUXILIARY","SOLDER","PACKAGE").contains(m.getModuleType())).hasSize(3)
        .allSatisfy(m -> assertThat(m.getRequiredFlag()).isOne());
    assertThat(modules.stream().filter(module->Set.of("SALARY","NET_LOSS").contains(module.getModuleType())))
        .allSatisfy(module->assertThat(module.getRequirementReasonCode()).isEqualTo("TEST_CHECK"));
    var source=new TechnicalDataCostingSources.Source("DRAWING_BOM",repository.findTask(taskId).orElseThrow(),
        repository.findProduct(productId).orElseThrow(),repository.findVersion(second.versionId()).orElseThrow(),second.versionId());
    var inputs=costingInputs.read(source);
    assertThat(inputs).hasSize(1);
    var input=inputs.values().iterator().next();
    assertThat(input.material().grossWeightKg()).isEqualByComparingTo("0.25");
    assertThat(input.material().netWeightKg()).isEqualByComparingTo("0.1");
    assertThat(costingInputs.children(source,input.parentPath())).singleElement().satisfies(row->{
      assertThat(row.getChildMaterialNo()).isEqualTo(raw);assertThat(row.getQtyPerParent()).isEqualByComparingTo("0.25");
    });
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void bareCompleteBomKeepsMissingMaterialsInTheWorkbench(boolean containsSolder) throws Exception {
    jdbc.update("UPDATE oa_form_item SET material_no=? WHERE id=?",key,itemId);
    jdbc.update("UPDATE lp_quote_tech_product SET material_no=? WHERE id=?",key,productId);
    jdbc.update("UPDATE lp_quote_bom_preparation_record SET quote_product_code=?,product_type='BARE' WHERE oa_form_item_id=?",key,itemId);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,organization_code,main_category_code,unit,active_flag,import_batch_id) VALUES(?,'COMMERCIAL','11101','只',1,?)",key,key);
    if (containsSolder) jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181811432' WHERE material_code=?",raw);
    var parsed = service.preview(productId,"完整BOM.xlsx",workbook("250"),ADMIN);
    assertThat(parsed.issues()).isEmpty();
    service.save(productId,upload(parsed.upload().sha256(),0),ADMIN);
    var modules=taskRepository.findModules(productId);
    assertThat(modules).filteredOn(row->"AUXILIARY".equals(row.getModuleType())).singleElement()
        .satisfies(row->assertThat(row.getRequiredFlag()).isOne());
    assertThat(modules).filteredOn(row->"SOLDER".equals(row.getModuleType())).singleElement()
        .satisfies(row->assertThat(row.getRequiredFlag()).isEqualTo(containsSolder ? 0 : 1));
  }

  @Test void assignedMaterialsReopenWhenTheNewBomNoLongerProvidesThem() throws Exception {
    finishedProduct();
    aux(key, "0");
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181811432' WHERE material_code=?", raw);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_name='包装组件' WHERE material_code=?", make);
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='IN_PROGRESS',assignee_user_id=11,assignee_name='BOM技术员' WHERE id=?", taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=11,assignee_name='BOM技术员',oa_edit_allowed=1 WHERE product_id=? AND module_type='DRAWING_BOM'", productId);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET assignee_user_id=12,assignee_name='材料技术员',oa_edit_allowed=1,required_flag=1,
          source_availability='MISSING',module_status='PENDING'
        WHERE product_id=? AND module_type IN ('AUXILIARY','PACKAGE','SOLDER')
        """, productId);
    var actor = new TechnicalDataActor(11L,"BOM技术员",Set.of("technical:data:task:edit"));
    var first = service.preview(productId, "BOM.xlsx", workbook("250"), actor);
    var saved = service.save(productId, upload(first.upload().sha256(), 0), actor);
    assertThat(taskRepository.findModules(productId)).filteredOn(TechnicalBomModuleCoverage::covered).hasSize(3);

    jdbc.update("DELETE FROM cms_cost_source_effective WHERE parent_code=?", key);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='30101' WHERE material_code=?", raw);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_name='制造件' WHERE material_code=?", make);
    var next = service.preview(productId, "BOM2.xlsx", workbook("500"), actor);
    service.save(productId, upload(next.upload().sha256(), saved.rowVersion()), actor);
    var reopened = taskRepository.findModules(productId);
    assertThat(reopened).filteredOn(row -> Long.valueOf(12).equals(row.getAssigneeUserId()))
        .hasSize(3).allSatisfy(row -> {
          assertThat(row.getRequiredFlag()).isOne();
          assertThat(row.getSourceAvailability()).isEqualTo("MISSING");
          assertThat(row.getModuleStatus()).isEqualTo("EDITING");
          assertThat(row.getCurrentVersionId()).isEqualTo(saved.versionId());
          assertThat(row.getRequirementReasonCode()).isEqualTo("PACKAGE".equals(row.getModuleType())
              ? "PACKAGE_SOURCE_MISSING" : TechnicalDataGalleryReturnMaterials.MISSING);
          assertThat(row.getReferenceSourceType()).isNull();
          assertThat(row.getReferenceSourceId()).isNull();
          assertThat(row.getReferenceSourceVersion()).isNull();
          assertThat(row.getReferenceFingerprint()).isNull();
          assertThat(row.getReferenceSnapshotJson()).isNull();
          assertThat(row.getReferencedAt()).isNull();
        });
    assertThat(TechnicalBomPriceReadiness.waiting(reopened)).contains("包装、辅料、焊料");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(booleans={false,true})
  void assignedMaterialsKeepTheirOwnerAndFreezeOnlyBomReference(boolean packagingInBom) throws Exception {
    finishedProduct();
    aux(key,"0");
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181811432' WHERE material_code=?",raw);
    if(packagingInBom) jdbc.update("UPDATE lp_material_master_raw SET main_category_name='包装组件' WHERE material_code=?",make);
    var materialTypes=new ArrayList<>(List.of("MANUFACTURING","AUXILIARY","SOLDER"));
    if(packagingInBom) materialTypes.add("PACKAGE");
    // Existing recipients keep their original scopes; no OA send or cancellation is involved.
    jdbc.update("UPDATE lp_quote_tech_task SET task_status='IN_PROGRESS',assignee_user_id=11,assignee_name='BOM技术员' WHERE id=?",taskId);
    jdbc.update("UPDATE lp_quote_tech_module SET assignee_user_id=11,assignee_name='BOM技术员',oa_edit_allowed=1 WHERE product_id=? AND module_type='DRAWING_BOM'",productId);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,source_availability='MISSING',module_status='PENDING',assignee_user_id=12,assignee_name='原材料技术员',oa_edit_allowed=1 WHERE product_id=? AND module_type IN ('MANUFACTURING','AUXILIARY','SOLDER')",productId);
    if(packagingInBom) jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,source_availability='MISSING',module_status='PENDING',assignee_user_id=12,assignee_name='原材料技术员',oa_edit_allowed=1 WHERE product_id=? AND module_type='PACKAGE'",productId);
    var actor=new TechnicalDataActor(11L,"BOM技术员",Set.of("technical:data:task:edit"));
    var preview=service.preview(productId,"BOM.xlsx",workbook("250"),actor);
    var saved=service.save(productId,upload(preview.upload().sha256(),0),actor);
    var all=taskRepository.findModules(productId);
    var covered=all.stream().filter(TechnicalBomModuleCoverage::covered).toList();
    assertThat(covered).hasSize(materialTypes.size()).allSatisfy(module->{
      assertThat(module.getAssigneeUserId()).isEqualTo(12L);assertThat(module.getRequiredFlag()).isOne();
      assertThat(module.getModuleStatus()).isEqualTo("READY");assertThat(coverage.issues(module,all)).isEmpty();
    });
    var person=new com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaRecipientRepository.Recipient(
        1,taskId,1,12,"原材料技术员","12","ASSIGN",materialTypes,1,
        "TEST-TODO","CONFIRMED","OPEN",null,null,null,null,null,0,0,null,true,null,null,"TEST-INTEGRATION",null);
    var frozen=new TransactionTemplate(transactions).execute(status->versions.freeze(repository.lockProduct(productId).orElseThrow(),person,saved.rowVersion(),12));
    assertThat(codec.technicalBom(frozen)).isNull();assertThat(codec.manufacturing(frozen)).isNull();assertThat(codec.solder(frozen)).isNull();
    assertThat(repository.findAuxItems(frozen.getId())).isEmpty();
    assertThat(codec.supplementContent(frozen).sources().dependencies()).hasSize(materialTypes.size());
    assertThat(repository.findPackageItems(frozen.getId())).isEmpty();
    var next=service.preview(productId,"new.xlsx",workbook("500"),actor);
    service.save(productId,upload(next.upload().sha256(),repository.findProduct(productId).orElseThrow().getRowVersion()),actor);
    var after=taskRepository.findModules(productId);
    assertThat(after.stream().filter(TechnicalBomModuleCoverage::covered)).allSatisfy(module->{
      assertThat(module.getModuleStatus()).isEqualTo("FROZEN");assertThat(module.getCurrentVersionId()).isEqualTo(frozen.getId());
    });
    assertThat(dependencies.stale(frozen,after)).hasSize(materialTypes.size());
  }

}
