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
  @Autowired TechnicalBomNodeOptions nodeOptions;
  @Autowired TechnicalBomApplicationService service;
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
    key="TB-"+UUID.randomUUID(); model=key+"-MODEL"; raw=key+"-RAW"; make=key+"-MAKE";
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
    assertThatThrownBy(() -> service.save(productId,request,ADMIN)).hasMessageContaining("废料映射");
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
        new TechnicalBomRows.Product("REF","已有成品","MODEL",""),rows,evidence,Map.of()));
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
    assertThat(service.file(productId, null, ADMIN).sha256()).isEqualTo(next.upload().sha256());
    var unauthorized=new TechnicalDataActor(102L,"其他技术员",Set.of("technical:data:task:edit"));
    assertThatThrownBy(()->service.read(productId,null,unauthorized)).hasMessageContaining("无权");
  }
  @Test void referenceEditsOnlyQuantitiesAndRejectsChangedSource() {
    var c=contexts.read(repository.findTask(taskId).orElseThrow(),repository.findProduct(productId).orElseThrow()).context();
    var evidence=new TechnicalBomContent.Reference("REAL-FINISHED","已有成品","REF-MODEL","","COMMERCIAL","210","主制造",List.of("F001"),c.bomEffectiveDate(),"f".repeat(64));
    var sourceRows=rows("250"); var lines=new LinkedHashMap<String,TechnicalBomContent.ReferenceLine>();
    sourceRows.forEach(row->lines.put(row.hierarchy(),new TechnicalBomContent.ReferenceLine((long)row.lineNo(),null,"/REAL/"+row.hierarchy()+"/","F001",row.quantity(),BigDecimal.ONE,row.quantity())));
    when(references.read(any(),eq("REAL-FINISHED"))).thenReturn(new TechnicalBomReferenceQuery.Result(new TechnicalBomRows.Product("REAL-FINISHED","已有成品","REF-MODEL",""),sourceRows,evidence,lines));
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
        new TechnicalBomRows.Product("REAL-FINISHED","已有成品","REF-MODEL",""),sourceRows,refreshed,refreshedLines));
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
        new TechnicalBomRows.Product(ref,"已有成品","REF-MODEL",""),rows("250"),evidence,Map.of()));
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
