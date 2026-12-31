package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.*;
import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.*;
import com.sanhua.marketingcost.service.technicaldata.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.io.*;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

/** Real disposable DB, source readers, technical submission, tree and costing; no mocked application ports. */
@Tag("integration")
@org.springframework.test.context.TestPropertySource(properties="quote.technical-data.attachments-root=${java.io.tmpdir}/technical-bom-cost-${random.uuid}")
abstract class TechnicalCompleteBomFixture extends OriginalPricingIntegrationTestBase {
  @org.springframework.test.context.DynamicPropertySource
  static void pricingMonth(org.springframework.test.context.DynamicPropertyRegistry properties) {
    properties.add("monthly.reprice.go-live-months.COMMERCIAL",CostPricingPeriodUtils::currentPricingMonth);
  }
  @Autowired JdbcTemplate jdbc;
  @Autowired BomRawHierarchyMapper hierarchy;
  @Autowired BomSettlementRuleMapper settlementRules;
  @Autowired QuoteBomPreparationRecordMapper preparations;
  @Autowired TechnicalDataTaskApplicationService tasks;
  @Autowired TechnicalDataQuoteSourceReader entrySources;
  @Autowired QuoteTechnicalDataRepository repository;
  @Autowired TechnicalDataTaskRepository taskRepository;
  @Autowired TechnicalDataProfileApplicationService profiles;
  @Autowired TechnicalDataAuxiliaryApplicationService auxiliaryEntries;
  @Autowired TechnicalDataSolderApplicationService solderEntries;
  @Autowired TechnicalDataPackageApplicationService packages;
  @Autowired TechnicalBomNodeOptions bomOptions;
  @Autowired TechnicalBomApplicationService boms;
  @Autowired TechnicalBomWorkbook workbook;
  @Autowired com.sanhua.marketingcost.service.pricing.inquiry.InquiryPriceRepository inquiries;
  @Autowired TechnicalDataAdminDirectSave submit;
  @Autowired TechnicalDataBomPriceCheck priceCheck;
  @Autowired ProductCostingPipeline pipeline;
  @Autowired QuotePricePrepareWorkbenchService currentPrices;
  @Autowired QuoteEffectiveBomApplicationService trees;
  @Autowired TechnicalDataBomPreviewService temporaryBoms;
  @Autowired TechnicalDataPreviewService currentChecks;
  @Autowired TechnicalDataSubmissionValidationService currentSubmission;
  @Autowired TechnicalDataVersionContentCodec versionContent;
  @Autowired TechnicalDataPricePreviewService temporaryPrices;
  @Autowired TechnicalDataPriceReferences priceReferences;
  @Autowired TechnicalDataPriceApplicationService priceEntries;
  @Autowired TechnicalDataPriceEditor priceEditor;
  @Autowired com.sanhua.marketingcost.controller.TechnicalDataPriceController priceController;
  @Autowired PriceLinkedItemMapper linkedPrices;
  @Autowired com.sanhua.marketingcost.service.financefactor.FinanceFactorPublicationService financeFactors;
  @Autowired QuoteEffectiveBomCostingService formalBoms;
  static final TechnicalDataActor ADMIN=new TechnicalDataActor(1L,"管理员",Set.of("ROLE_admin", "*:*:*"), null, "admin");
  String code, sample, material, month, costingCode; boolean missingCode; long item,form,task,product;

  @BeforeEach void fixture() {
    // V64 隔离库缺少 CMS 同步后来增加的计划月份列。真实库直接使用已有列。
    if (jdbc.queryForObject("SELECT COUNT(*) FROM information_schema.columns WHERE table_schema=database() "
        + "AND table_name='cms_plan_cost_raw' AND column_name='period'",Integer.class)==0)
      jdbc.execute("ALTER TABLE cms_plan_cost_raw ADD period VARCHAR(255) NULL");
    createFixture(false);
  }
  void createFixture(boolean missing) { createFixture(missing, true); }
  void createFixture(boolean missing, boolean directWage) {
    missingCode=missing;
    code=missing?"N"+UUID.randomUUID().toString().substring(0,4):"TCB-"+UUID.randomUUID().toString().substring(0,8);sample=code+"-REF"; material=code+"-MAT";
    costingCode=missing?"MODEL:"+code.toUpperCase(java.util.Locale.ROOT)+"-MODEL":code;
    month=CostPricingPeriodUtils.currentPricingMonth();var date=YearMonth.parse(month).atDay(1).atTime(12,0);
    var auth=new UsernamePasswordAuthenticationToken("admin",null,List.of(new SimpleGrantedAuthority("ROLE_admin"),new SimpleGrantedAuthority("*:*:*")));
    auth.setDetails(Map.of("userId",1L,BusinessUnitContext.KEY_BUSINESS_UNIT_TYPE,"COMMERCIAL"));SecurityContextHolder.getContext().setAuthentication(auth);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price) VALUES(?,'COMMERCIAL',80000)",code);
    form=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,code);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,sunl_model,business_unit_type,shipping_fee) VALUES(?,?,?,?,'COMMERCIAL',0)",form,missing?null:code,code,code+"-MODEL");
    item=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,form);
    var sources=new OrdinaryCostingTestSources(jdbc,hierarchy);
    sources.ordinarySources(costingCode,material,form,date);
    jdbc.update("DELETE FROM lp_bom_raw_hierarchy WHERE top_product_code=?",costingCode);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type) VALUES(?,'COMMERCIAL')",sample);
    long sampleForm=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,sample);
    sources.ordinarySources(sample,material,sampleForm,date);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET child_type='STANDARD' WHERE top_product_code=?",sample);
    sources.comparisonFixedPrice(material,"2",date);
    sources.comparisonFixedPrice(sample+"-ZERO-CHILD","3",date);
    var prep=new QuoteBomPreparationRecord();prep.setOaFormId(form);prep.setOaFormItemId(item);prep.setOaNo(code);prep.setQuoteProductCode(costingCode);
    prep.setProductType("NON_BARE");prep.setCostPeriodMonth(month);prep.setPriceOrgCode("210");prep.setMaterialOrganizationCode("COMMERCIAL");
    prep.setPreparationStatus("NEED_TECH");prep.setActiveFlag(1);prep.setElectronicWorkflowVersion(0);
    prep.setElectronicWorkflowStage(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage.NOT_FOUND);
    preparations.insert(prep);
    jdbc.update("INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,business_unit_type,workspace_status,gap_count,last_checked_at) VALUES(?,?,?,?,'COMMERCIAL','WAIT_TECH_DATA',1,NOW())",code,item,costingCode,month);
    if (missing) {
      jdbc.update("DELETE FROM cms_cost_source_effective WHERE parent_code=?",costingCode);
      cmsCandidate(code+"-SOURCE","COMMERCIAL","10",code+"-MODEL");
      jdbc.update("""
          INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,
              source_table,source_row_ids,amount_yuan,business_unit_type)
          VALUES(?,'SALARY_DIRECT',?,?,'SALARY_DIRECT','controlled','[]',1,'COMMERCIAL')
          """,YearMonth.parse(month).getYear(),code+"-SOURCE",month);
    }
    if (!directWage)
      jdbc.update("DELETE FROM cms_cost_source_effective WHERE source_type='SALARY_DIRECT' AND parent_code=?", costingCode);
    openTask();
  }

  void openTask() {
    entrySources.recheck(item,month);
    var entry=tasks.startAdminEntry(item,month,ADMIN);task=entry.id();product=entry.products().getFirst().id();
    var technicalProduct = entry.products().getFirst();
    if (technicalProduct.modules().stream().anyMatch(module -> "PROFILE".equals(module.moduleType()) && module.required())) {
      var profile = new TechnicalDataProfileUpdateRequest();
      profile.setProductProperty("标准品");
      profile.setExpectedVersion(version());
      profile.setExpectedPlateMaterialRevision(technicalProduct.profile().plateMaterial().revision());
      profiles.save(product, profile, ADMIN);
    }
    var source=packages.references(product,sample,ADMIN).components().getFirst().sources().getFirst();
    var child=source.children().getFirst();var pack=new TechnicalDataPackageSaveRequest();pack.setExpectedVersion(version());pack.setEntryMode("MANUAL");pack.setParentBaseQuantity(BigDecimal.ONE);
    var row=new TechnicalDataPackageItemRequest();row.setSourceParentNodeId(source.evidence().parentNodeId());row.setSourceNodeId(child.sourceNodeId());
    row.setSourceFingerprint(source.evidence().fingerprint());row.setQuantity(BigDecimal.ONE);row.setUnit(child.unit());pack.setItems(List.of(row));packages.save(product,pack,ADMIN);
  }
  int version(){return repository.findProduct(product).orElseThrow().getRowVersion();}
  @AfterEach void clear(){SecurityContextHolder.clearContext();}

  void saveRequiredMaterialFees(boolean noSolder) { saveRequiredMaterialFees(noSolder, ADMIN); }
  void saveRequiredMaterialFees(boolean noSolder, TechnicalDataActor actor) {
    var required = taskRepository.findModules(product).stream()
        .filter(module -> Integer.valueOf(1).equals(module.getRequiredFlag())).map(QuoteTechModule::getModuleType).toList();
    if (required.contains("AUXILIARY")) {
      var item = new TechnicalDataAuxiliaryItemRequest();
      item.setItemKey(TechnicalDataAuxiliaryContent.MANUAL_SOURCE);
      item.setAmount(BigDecimal.ZERO);
      var request = new TechnicalDataAuxiliarySaveRequest();
      request.setEntryMode("MANUAL"); request.setExpectedVersion(version()); request.setItems(List.of(item));
      assertThat(auxiliaryEntries.save(product, request, actor).issues()).isEmpty();
    }
    if (noSolder && required.contains("SOLDER")) {
      var request = new TechnicalDataSolderSaveRequest();
      request.setEntryMode("NONE"); request.setExpectedVersion(version()); request.setItems(List.of());
      assertThat(solderEntries.save(product, request, actor).issues()).isEmpty();
    }
  }

  void cmsCandidate(String materialNo, String org, String category, String model) {
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,material_spec,material_model,unit,organization_code,
            import_batch_id,active_flag,main_category_code,shape_attr,product_attr)
        VALUES(?,?,?,?,'件',?,?,1,?,'制造件','标准品')
        """,materialNo,materialNo+"成品",materialNo+"规格",model,org,code,category);
  }

  TechnicalBomSaveRequest saveKnownRaw(String raw, TechnicalDataActor actor) throws Exception {
    var date=YearMonth.parse(month).atDay(1);
    jdbc.update("UPDATE lp_material_master_raw SET shape_attr='制造件',global_seg_3_theoretical_net_weight='999',global_seg_4_material='紫铜T2' WHERE material_code=?",material);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,main_category_name,shape_attr,global_seg_4_material) VALUES(?,?,'KG','COMMERCIAL',?,1,'15','原材料','采购件','紫铜T2')",raw,raw,code);
    var sources=new OrdinaryCostingTestSources(jdbc,hierarchy);sources.comparisonFixedPrice(raw,"50",date.atTime(12,0));
    jdbc.update("UPDATE lp_price_fixed_item SET unit='KG' WHERE material_code=?",raw);
    byte[] bytes;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("2")));var out=new ByteArrayOutputStream()) {
      var sheet=book.getSheet(TechnicalBomWorkbook.ENTRY);
      sheet.getRow(1).getCell(7).setCellValue("100");
      var row=sheet.createRow(2);var values=List.of("1.1",raw,raw,"1","紫铜T2","","","250","按图");
      for(int col=0;col<values.size();col++)row.createCell(col).setCellValue(values.get(col));book.write(out);bytes=out.toByteArray();
    }
    var preview=boms.preview(product,"制造BOM.xlsx",bytes,actor);assertThat(preview.issues()).isEmpty();
    var save = new TechnicalBomSaveRequest();
    save.setEntryMode("UPLOAD");
    save.setFileSha256(preview.upload().sha256());
    save.setExpectedVersion(version());
    boms.save(product, save, actor);
    return save;
  }

  byte[] upload(String quantity) throws Exception {
    var data=new TechnicalBomRows.Row(2,"1",material,material,"","",new BigDecimal(quantity),"件","采购件","",null,"");
    byte[] template=workbook.template(new TechnicalBomRows.Product(sample,sample,"",""),List.of(data));
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(template));var out=new ByteArrayOutputStream()){
      var row=book.getSheet(TechnicalBomWorkbook.ENTRY).createRow(1);
      var values=List.of("1",material,material,quantity,"铜","","","1","按图");
      for(int i=0;i<values.size();i++)row.createCell(i).setCellValue(values.get(i));book.write(out);return out.toByteArray();
    }
  }

  void modelInquiry(String model, String supplier) throws Exception {
    var parser=new com.sanhua.marketingcost.service.pricing.inquiry.InquiryWorkbookParser();
    byte[] quote;
    try (var book=new XSSFWorkbook();var out=new ByteArrayOutputStream()) {
      var sheet=book.createSheet("供应商询价");
      var header=sheet.createRow(0);
      var labels=List.of("料号","规格型号","供方名称","价格类型","批量价总价（元）","不含税价格");
      for (int i=0;i<labels.size();i++) header.createCell(i).setCellValue(labels.get(i));
      var line=sheet.createRow(1);
      var values=List.of(model,model,supplier,"固定价","3.50","3.50");
      for (int i=0;i<values.size();i++) line.createCell(i).setCellValue(values.get(i));
      book.write(out);
      quote=out.toByteArray();
    }
    inquiries.insertBatch("COMMERCIAL",month,"TEST",code,"型号报价.xlsx",quote,
        com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec.sha256(code),
        parser.parse(quote,"型号报价.xlsx",List.of()).rows());
  }
}

@Tag("integration")
class TechnicalCompleteBomCostingIntegrationTest extends TechnicalCompleteBomFixture {
  @Autowired TechnicalBomPreparationSource completeSources;

  private long anotherQuotation(String other) {
    jdbc.update("""
        INSERT INTO oa_form(oa_no,business_unit_type,copper_price,process_code,accounting_period_month,source_business_division,
          applicant_dept,expense_product_category)
        SELECT ?,business_unit_type,copper_price,process_code,accounting_period_month,source_business_division,
          applicant_dept,expense_product_category FROM oa_form WHERE id=?
        """,other,form);
    Long otherForm=jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?",Long.class,other);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,sunl_model,business_unit_type,shipping_fee) VALUES(?,?,?,?,'COMMERCIAL',0)",otherForm,code,code,code+"-MODEL");
    Long otherItem=jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?",Long.class,otherForm);
    var prep=new QuoteBomPreparationRecord();prep.setOaFormId(otherForm);prep.setOaFormItemId(otherItem);prep.setOaNo(other);prep.setQuoteProductCode(costingCode);
    prep.setProductType("NON_BARE");prep.setCostPeriodMonth(month);prep.setPriceOrgCode("210");prep.setMaterialOrganizationCode("COMMERCIAL");
    prep.setPreparationStatus("NEED_TECH");prep.setActiveFlag(1);prep.setElectronicWorkflowVersion(0);
    prep.setElectronicWorkflowStage(com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage.NOT_FOUND);
    preparations.insert(prep);
    jdbc.update("INSERT INTO lp_quote_costing_workspace(oa_no,oa_form_item_id,product_code,period_month,business_unit_type,workspace_status,gap_count,last_checked_at) VALUES(?,?,?,?,'COMMERCIAL','WAIT_TECH_DATA',1,NOW())",other,otherItem,code,month);
    return otherItem;
  }

  @Test void onlyAnEffectiveCompleteBomCanSupplyTheSameMaterialOnAnotherQuotation() {
    String other=code+"-OTHER";
    long otherItem=anotherQuotation(other);
    saveFullReference();
    assertThat(completeSources.snapshot(otherItem,month,"COMMERCIAL","210","","DEFAULT")).isNull();
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var result=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);
    assertThat(result.validation().issues()).isEmpty();
    var snapshot=completeSources.snapshot(otherItem,month,"COMMERCIAL","210","","DEFAULT");
    assertThat(snapshot).isNotNull();
    assertThat(snapshot.getSourceOaFormItemId()).isEqualTo(otherItem);
    assertThat(snapshot.getSourceOaNo()).isEqualTo(other);
    assertThat(snapshot.getBomSource()).isEqualTo("TECH_REFERENCE");
    assertThat(completeSources.existingSnapshot(otherItem,month,"COMMERCIAL","210","","DEFAULT").getId()).isEqualTo(snapshot.getId());
    assertThat(repository.findActiveProduct(otherItem,month)).isEmpty();
    var cost=pipeline.execute(new ProductCostingRequest(other,otherItem,month,"other-bom",true));
    assertThat(cost.getPipelineStatus()).as(cost.getMessage()).isEqualTo("SUCCESS");
  }

  private void partsDivision() {
    jdbc.update("""
        INSERT INTO lp_material_master(material_code,material_name,item_model,business_unit_type,biz_unit,created_at,updated_at)
        VALUES (?, '成品', ?, 'COMMERCIAL', '商用部品事业部', NOW(), NOW())
        """, code, code + "-MODEL");
  }

  private void submitMixedFurnace() {
    partsDivision();
    int year = YearMonth.parse(month).getYear();
    if (year != 2026) jdbc.update("""
        INSERT IGNORE INTO lp_furnace_shift_quota(quota_year,furnace_type,effective_month,ammonia_shift,electricity_shift,
          uplift_percent,created_by,created_at,updated_by,updated_at,updated_by_name)
        SELECT ?,furnace_type,1,ammonia_shift,electricity_shift,5,1,NOW(),1,NOW(),'跨年测试'
        FROM lp_furnace_shift_quota WHERE quota_year=2026 AND effective_month=1
        """, year);
    saveFullReference();
    saveRequiredMaterialFees(true);
    var parts = List.of(
        new com.sanhua.marketingcost.dto.FurnaceCostSheet.Part("接管","001","炉焊","1",com.sanhua.marketingcost.dto.FurnaceType.PART_BRASS),
        new com.sanhua.marketingcost.dto.FurnaceCostSheet.Part("阀体","002","退火","2",com.sanhua.marketingcost.dto.FurnaceType.PART_STAINLESS));
    var preview = auxiliaryEntries.calculateFurnace(product,
        new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(null,null,parts), ADMIN);
    var entry = new TechnicalDataAuxiliaryItemRequest();
    entry.setItemKey(TechnicalDataAuxiliaryContent.MANUAL_SOURCE);
    entry.setAmount(BigDecimal.ZERO);
    var request = new TechnicalDataAuxiliarySaveRequest();
    request.setEntryMode("MANUAL");
    request.setExpectedVersion(version());
    request.setItems(List.of(entry));
    request.setFurnace(new com.sanhua.marketingcost.service.furnace.FurnaceCosts.Input(preview.year(), preview.versions(), parts));
    assertThat(auxiliaryEntries.save(product, request, ADMIN).issues()).isEmpty();
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
  }

  @Test void 新成品引用清单按料品档案图号再按规格带出且不写入当前草稿() {
    submitMixedFurnace();
    createFixture(true);
    partsDivision();
    saveFullReference();
    int previousVersion = version();
    jdbc.update("""
        UPDATE lp_material_master_raw SET drawing_no='001',material_spec='002',material_model='001'
        WHERE material_code=? AND organization_code='COMMERCIAL'
        """, material);
    var byDrawing = auxiliaryEntries.suggestFurnace(product,ADMIN);
    assertThat(byDrawing).singleElement().satisfies(part -> {
      assertThat(part.name()).isEqualTo("接管");
      assertThat(part.seconds()).isEqualTo("1");
    });
    jdbc.update("UPDATE lp_material_master_raw SET drawing_no=NULL WHERE material_code=?",material);
    assertThat(auxiliaryEntries.suggestFurnace(product,ADMIN)).singleElement()
        .satisfies(part -> assertThat(part.name()).isEqualTo("阀体"));
    jdbc.update("UPDATE lp_material_master_raw SET material_spec='不匹配' WHERE material_code=?",material);
    assertThat(auxiliaryEntries.suggestFurnace(product,ADMIN)).isEmpty();
    assertThat(version()).isEqualTo(previousVersion);
    assertThat(auxiliaryEntries.get(product,null,ADMIN).furnace()).isNull();
  }

  @Test void 成品补过炉焊后新增公共辅料再次报价只收公共辅料() {
    String other = code + "-FURNACE";
    long otherItem = anotherQuotation(other);
    submitMixedFurnace();
    var first = pipeline.execute(new ProductCostingRequest(code,item,month,"technical-furnace",true));
    assertThat(first.getPipelineStatus()).as(first.getMessage()).isEqualTo("SUCCESS");
    fee(first.getCostVersionId(),"AUX_FURNACE_ANNEAL","0.0532");
    auxiliaryFee(code,"3");
    var cost = pipeline.execute(new ProductCostingRequest(other,otherItem,month,"cms-only",true));
    assertThat(cost.getPipelineStatus()).as(cost.getMessage()).isEqualTo("SUCCESS");
    fee(cost.getCostVersionId(),"AUX_0201","3.15");
    assertThat(jdbc.queryForObject("""
        SELECT COUNT(*) FROM lp_cost_run_cost_item WHERE cost_run_version_id=? AND cost_code='AUX_FURNACE_ANNEAL'
        """,Integer.class,cost.getCostVersionId())).isZero();
    fee(first.getCostVersionId(),"AUX_FURNACE_ANNEAL","0.0532");
    assertThat(repository.findActiveProduct(otherItem, month)).isEmpty();
  }

  @Test void referenceBomWithPackagingNeedsNoDuplicatePackageInput() {
    jdbc.update("UPDATE lp_quote_tech_data_version SET packaging_json=NULL WHERE product_id=?",product);
    jdbc.update("DELETE FROM lp_quote_tech_package_item WHERE version_id IN (SELECT id FROM lp_quote_tech_data_version WHERE product_id=?)",product);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,entry_mode='NONE',module_status='PENDING',current_version_id=NULL,reference_source_type=NULL,last_validation_code=NULL WHERE product_id=? AND module_type='PACKAGE'",product);
    saveFullReference();
    var module=taskRepository.findModules(product).stream().filter(m->"PACKAGE".equals(m.getModuleType())).findFirst().orElseThrow();
    assertThat(module.getRequiredFlag()).isZero();
    assertThat(module.getAssigneeUserId()).isNull();
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    assertThat(currentSubmission.validate(task,ADMIN.userId(),ADMIN).issues()).isEmpty();
    var result=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);
    assertThat(result.validation().issues()).isEmpty();
    var cost=pipeline.execute(new ProductCostingRequest(code,item,month,"bom-includes-package",true));
    assertThat(cost.getPipelineStatus()).as(cost.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",Integer.class,cost.getCostVersionId(),sample+"-ZERO-CHILD")).isZero();
    assertThat(jdbc.queryForObject("SELECT amount FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,cost.getCostVersionId(),sample+"-ZERO-PACK")).isEqualByComparingTo("3");
  }

  @ParameterizedTest @ValueSource(booleans={false,true})
  void removingPackagingFromCurrentBomRestoresPackageValidationAndKeepsIndependentInput(boolean assigned) throws Exception {
    var draftId=repository.findProduct(product).orElseThrow().getCurrentEditVersionId();
    var original=repository.findVersion(draftId).orElseThrow().getPackagingJson();
    if(assigned) jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,assignee_user_id=1,assignee_name='管理员' WHERE product_id=? AND module_type='PACKAGE'",product);
    saveFullReference();
    assertThat(TechnicalBomModuleCoverage.covered(taskRepository.findModules(product).stream().filter(m->"PACKAGE".equals(m.getModuleType())).findFirst().orElseThrow())).isEqualTo(assigned);
    var uploaded=boms.preview(product,"移除包装.xlsx",upload("4"),ADMIN);
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(uploaded.upload().sha256());request.setExpectedVersion(version());boms.save(product,request,ADMIN);
    var module=taskRepository.findModules(product).stream().filter(m->"PACKAGE".equals(m.getModuleType())).findFirst().orElseThrow();
    assertThat(TechnicalBomModuleCoverage.covered(module)).isFalse();
    assertThat(module.getModuleStatus()).isEqualTo("EDITING");
    assertThat(repository.findVersion(draftId).orElseThrow().getPackagingJson()).isEqualTo(original);
    assertThat(module.getRequiredFlag()).isEqualTo(1);
    if(assigned) assertThat(module.getLastValidationCode()).isNull();
    else assertThat(packages.get(product,null,ADMIN).editable()).isTrue();
  }

  @Test
  void approvedBomCanBeRecheckedWithRetainedPricesAndAStaleWorkspace() {
    saveFullReference();
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product, ADMIN).issues()).isEmpty();
    var submitted = submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();
    var request = new ProductCostingRequest(code, item, month, "stale-workspace", true);
    var first = pipeline.execute(request);
    assertThat(first.getPipelineStatus()).as(first.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.update("""
        UPDATE lp_quote_costing_workspace SET workspace_status='STALE',stale_reason_code='SOURCE_CHANGED'
        WHERE oa_form_item_id=? AND period_month=? AND current_prepare_no=? AND current_cost_version_id=?
        """, item, month, first.getPricePrepareNo(), first.getCostVersionId())).isOne();
    assertThat(currentPrices.currentForCosting(code, item, month)).isNotNull();

    var check = pipeline.prepare(request);
    assertThat(check.getPipelineStatus()).as(check.getMessage()).isEqualTo("READY");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_cost_run_version WHERE oa_form_item_id=?",
        Integer.class, item)).isOne();
    var second = pipeline.execute(request.afterPreparation(check.getSourceRevision()));
    assertThat(second.getPipelineStatus()).as(second.getMessage()).isEqualTo("SUCCESS");
    assertThat(second.getCostVersionId()).isNotEqualTo(first.getCostVersionId());
    assertThat(second.getPricePrepareNo()).isNotEqualTo(first.getPricePrepareNo());
  }

  @Autowired TechnicalDataSalarySourceQuery wageQuery;
  @Autowired TechnicalDataSalaryApplicationService salaries;

  private void auxiliaryFee(String parent, String amount) {
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,subject_name,
            source_table,source_row_ids,amount_yuan,business_unit_type)
        VALUES(?,'AUX_SUBJECT',?,?,'0201','工具费','controlled','[]',?,'COMMERCIAL')
        """,YearMonth.parse(month).getYear(),parent,month,new BigDecimal(amount));
  }

  private long costWithReference() {
    saveFullReference();
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var submitted=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();
    assertThat(submitted.effectiveVersionId()).isNotNull();
    return runCmsCost();
  }

  private long runCmsCost() {
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"technical-bom-cms",false));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    return result.getCostVersionId();
  }

  private void fee(long version, String key, String expected) {
    var values = jdbc.queryForList("SELECT amount FROM lp_cost_run_cost_item WHERE cost_run_version_id=? AND cost_code=?",
        BigDecimal.class,version,key);
    assertThat(values).as("成本 %s 的 %s",version,key).singleElement()
        .satisfies(amount -> assertThat(amount).isEqualByComparingTo(expected));
  }

  private void cmsCandidate(String materialNo, String wage, String amount) {
    cmsCandidate(materialNo,"COMMERCIAL","10",code+"-MODEL");
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,
            source_table,source_row_ids,amount_yuan,business_unit_type)
        VALUES(?,'SALARY_DIRECT',?,?,'SALARY_DIRECT','controlled','[]',?,'COMMERCIAL')
        """,YearMonth.parse(month).getYear(),materialNo,month,new BigDecimal(wage));
    auxiliaryFee(materialNo,amount);
  }

  @Autowired TechnicalCmsProductSelection choices;

  @ParameterizedTest @ValueSource(booleans = {false, true})
  void changingCmsProductImmediatelyUsesTheNewFeesAndOnlyAssignsRealGaps(boolean assignedBom) {
    createFixture(true);
    saveFullReference();
    cmsCandidate(code + "-OTHER", "9", "20");
    chooseCms("-SOURCE");
    var firstSalary = feeModule("SALARY").getSourceReference();
    assertThat(feeModule("AUXILIARY").getSourceAvailability()).isEqualTo("MISSING");
    if (assignedBom) assignBomToOneTechnician();
    chooseCms("-OTHER");
    var covered = feeModule("AUXILIARY");
    assertThat(covered.getAssigneeUserId()).isNull();
    assertThat(covered.getModuleStatus()).isEqualTo("NOT_REQUIRED");
    assertThat(covered.getSourceReference()).isEqualTo("CMS_AUX:" + code + "-OTHER:" + month);
    assertThat(feeModule("SALARY").getSourceReference()).isNotEqualTo(firstSalary);
    chooseCms("-SOURCE");
    var missing = feeModule("AUXILIARY");
    assertThat(missing.getRequiredFlag()).isEqualTo(1);
    assertThat(missing.getSourceAvailability()).isEqualTo("MISSING");
    assertThat(missing.getAssigneeUserId()).isEqualTo(assignedBom ? 101L : null);
    assertThat(feeModule("SALARY").getSourceReference()).isEqualTo(firstSalary);
  }

  private void chooseCms(String suffix) {
    var options = choices.read(item, month, ADMIN);
    choices.select(item, new TechnicalCmsProductSelection.Request(month, options.revision(), code + suffix), ADMIN);
  }

  private QuoteTechModule feeModule(String type) {
    return taskRepository.findModules(product).stream().filter(m -> type.equals(m.getModuleType())).findFirst().orElseThrow();
  }

  private void assignBomToOneTechnician() {
    jdbc.update("""
        INSERT INTO lp_oa_integration_message(source_system,environment,direction,request_id,interface_type,
            schema_version,occurred_at,raw_payload,payload_hash,allowed_business_units)
        VALUES('TEST','UNIT','OUTBOUND',?,'TASK_DISPATCH',1,NOW(3),'{}',REPEAT('b',64),'COMMERCIAL')
        """, code);
    var messageId = jdbc.queryForObject("SELECT id FROM lp_oa_integration_message WHERE request_id=?", Long.class, code);
    jdbc.update("""
        INSERT INTO lp_quote_tech_oa_recipient(task_id,assignment_version,assignee_user_id,assignee_name,
            external_user_id,module_types_json,outbound_message_id,external_task_id,dispatch_status,todo_status,
            active_flag,leader_external_id)
        VALUES(?,1,101,'王工','oa-tech-1','["DRAWING_BOM"]',?,?,'CONFIRMED','OPEN',1,'oa-leader-1')
        """, task, messageId, "TEST-TODO-" + code);
    jdbc.update("""
        UPDATE lp_quote_tech_task SET assignee_user_id=101,assignee_name='王工',task_status='IN_PROGRESS',
            oa_assignment_version=1,external_task_status='PUBLISHED' WHERE id=?
        """, task);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET assignee_user_id=101,assignee_name='王工',oa_edit_allowed=1
        WHERE product_id=? AND module_type='DRAWING_BOM'
        """, product);
  }

  @Test void drawingAndCmsSelectionsAreIndependentAndRecheckedBeforeUse() {
    createFixture(true);
    cmsCandidate(code+"-OTHER","9","20");
    var options=choices.read(item,month,ADMIN);
    assertThat(options.editable()).isTrue();
    assertThat(options.match().awaitingChoice()).isTrue();
    assertThat(options.match().candidates()).hasSize(2).anySatisfy(row -> {
      assertThat(row.materialCode()).isEqualTo(code+"-OTHER");
      assertThat(row.name()).isEqualTo(code+"-OTHER成品");
      assertThat(row.specification()).isEqualTo(code+"-OTHER规格");
      assertThat(row.model()).isEqualTo(code+"-MODEL");
    });
    var pick=new TechnicalCmsProductSelection.Request(month,options.revision(),code+"-OTHER");
    var other = new TechnicalDataActor(200L,"无关用户",Set.of("technical:data:task:edit"));
    assertThatThrownBy(() -> choices.select(item,pick,other)).isInstanceOf(TechnicalDataTaskException.class);
    assertThatThrownBy(() -> choices.select(item,new TechnicalCmsProductSelection.Request(
        month,options.revision(),material),ADMIN)).isInstanceOf(IllegalArgumentException.class);
    assertThat(choices.select(item,pick,ADMIN).match().selected()).isEqualTo(code+"-OTHER");
    assertThatThrownBy(()->choices.select(item,new TechnicalCmsProductSelection.Request(
        month,options.revision(),code+"-SOURCE"),ADMIN)).isInstanceOf(TechnicalDataTaskException.class);
    assertThat(choices.read(item,month,ADMIN).match().selected()).isEqualTo(code+"-OTHER");
    long result=costWithReference();
    fee(result,"DIRECT_LABOR","9");
    fee(result,"AUX_0201","21");
    assertThat(jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?",String.class,item)).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_model_bom_choice WHERE oa_form_item_id=?",Integer.class,item)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_model_cms_choice WHERE oa_form_item_id=?",Integer.class,item)).isOne();
  }

  @Test void onlyModelUsesSameOrganizationExactFinishedProductForWagesAndAuxiliaryOnly() {
    createFixture(true);
    jdbc.update("UPDATE lp_material_master_raw SET active_flag=0 WHERE material_code=?",code+"-SOURCE");
    cmsCandidate(code+"-FG","7","10");
    cmsCandidate(code+"-PART","COMMERCIAL","15",code+"-MODEL");
    cmsCandidate(code+"-OTHER","HOUSEHOLD","10",code+"-MODEL");
    cmsCandidate(code+"-SIMILAR","COMMERCIAL","10",code+"-MODELZ");
    auxiliaryFee(sample,"15");
    long result=costWithReference();
    fee(result,"DIRECT_LABOR","7");
    fee(result,"AUX_0201","10.50");
    assertThat(jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?",String.class,item)).isNull();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_model_bom_choice WHERE oa_form_item_id=?",Integer.class,item)).isZero();
  }

  @Test void referenceAuxiliaryCostFallsBackToBThenUsesOwnZeroWithoutChangingSavedCost() {
    auxiliaryFee(sample,"3");
    long first=costWithReference();
    fee(first,"AUX_0201","3.15");
    fee(first,"DIRECT_LABOR","1");
    assertThat(runCmsCost()).isEqualTo(first);
    auxiliaryFee(costingCode,"0");
    long second=runCmsCost();
    assertThat(second).isNotEqualTo(first);
    fee(second,"AUX_0201","0");
    fee(first,"AUX_0201","3.15");
  }

  @Test void directAdminCanOnlyCompleteNewGapsWithoutReopeningAcceptedModules() {
    long previousCost = costWithReference();
    var before = repository.findProduct(product).orElseThrow().getEffectiveVersionId();
    var oldBom = repository.findVersion(before).orElseThrow().getTechnicalBomJson();
    var sealed = taskRepository.findModules(product).stream()
        .filter(m -> Integer.valueOf(1).equals(m.getRequiredFlag()))
        .collect(java.util.stream.Collectors.toMap(QuoteTechModule::getModuleType, QuoteTechModule::getCurrentVersionId));
    assertThat(sealed).containsKey("DRAWING_BOM").doesNotContainKey("SALARY");
    assertThat(jdbc.update("DELETE FROM cms_cost_source_effective WHERE source_type='SALARY_DIRECT' AND parent_code=?", costingCode)).isPositive();
    entrySources.recheck(item,month);
    var owner = taskRepository.findTask(task).orElseThrow();
    var pending = taskRepository.findModules(product);
    assertThat(pending.stream().filter(m -> ADMIN.canEditModule(owner,m)).map(QuoteTechModule::getModuleType))
        .containsExactly("SALARY");
    var other = new TechnicalDataActor(17L, "其他管理员", Set.of("ROLE_admin", "*:*:*"), null, "admin");
    assertThat(pending).noneMatch(m -> other.canEditModule(owner,m));
    assertThatThrownBy(() -> submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), other))
        .isInstanceOf(TechnicalDataTaskException.class);
    assertThat(submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN).effectiveVersionId()).isNull();
    var input = new TechnicalDataSalarySaveRequest();
    input.setExpectedVersion(version()); input.setEntryMode("MANUAL"); input.setHasIndirectSalary(false);
    input.setManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("5"), "首轮提交后新增工资缺项"));
    salaries.save(product, input, ADMIN);
    var preview = currentChecks.preview(item, new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,null), ADMIN);
    assertThat(preview.bom().issues()).isEmpty();
    var result = submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN);
    assertThat(result.validation().issues()).isEmpty();
    assertThat(result.effectiveVersionId()).isNotNull().isNotEqualTo(before);
    assertThat(repository.findVersion(before).orElseThrow().getTechnicalBomJson()).isEqualTo(oldBom);
    assertThat(repository.findVersion(result.effectiveVersionId()).orElseThrow().getTechnicalBomJson()).isEqualTo(oldBom);
    for (var m : taskRepository.findModules(product)) {
      if (sealed.containsKey(m.getModuleType()))
        assertThat(m.getCurrentVersionId()).as(m.getModuleType()).isEqualTo(sealed.get(m.getModuleType()));
    }
    assertThat(submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN).effectiveVersionId())
        .isEqualTo(result.effectiveVersionId());
    long next = runCmsCost();
    assertThat(next).isNotEqualTo(previousCost);
    fee(next,"DIRECT_LABOR","5");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_tech_oa_recipient WHERE task_id=?", Integer.class,task)).isZero();
  }

  @Test void overnightCmsReloadReusesSuccessfulCostAndPreparedCheckUntilBusinessInputsChange() {
    jdbc.update("""
        INSERT INTO cms_workshop_labor_raw
          (id,import_batch_id,row_no,period,parent_code,source_row_id,working_cost_cent,path,business_unit_type)
        VALUES (810001,1,1,?,?,'WAGE-A',100,'/PART-A/','COMMERCIAL')
        """, month, costingCode);
    String direct = " WHERE parent_code=? AND source_type='SALARY_DIRECT'";
    jdbc.update("UPDATE cms_cost_source_effective SET source_table='cms_workshop_labor_raw',source_row_ids='810001'"
        + direct, costingCode);
    long original = costWithReference();
    var request = new ProductCostingRequest(code, item, month, "cms-reload", false);
    var checked = pipeline.prepare(request);
    assertThat(checked.getPipelineStatus()).isEqualTo("READY");

    jdbc.update("UPDATE cms_workshop_labor_raw SET id=810002,import_batch_id=2,row_no=8 WHERE id=810001");
    jdbc.update("UPDATE cms_cost_source_effective SET source_row_ids='810002'" + direct, costingCode);
    assertThat(runCmsCost()).isEqualTo(original);
    var result = pipeline.execute(request.afterPreparation(checked.getSourceRevision()));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(result.getCostVersionId()).isEqualTo(original);
    fee(original, "DIRECT_LABOR", "1");

    // 路径参与改外购、委外扣减。合计未变也不能复用已过期的依据。
    jdbc.update("UPDATE cms_workshop_labor_raw SET path='/PART-B/' WHERE id=810002");
    long moved = runCmsCost();
    assertThat(moved).isNotEqualTo(original);
    jdbc.update("UPDATE cms_workshop_labor_raw SET working_cost_cent=400 WHERE id=810002");
    jdbc.update("UPDATE cms_cost_source_effective SET amount_yuan=4" + direct, costingCode);
    long changed = runCmsCost();
    assertThat(changed).isNotEqualTo(moved);
    fee(changed, "DIRECT_LABOR", "4");
    fee(original, "DIRECT_LABOR", "1");
    assertThat(runCmsCost()).isEqualTo(changed);
  }

  @Test void approvedDirectWageKeepsCmsIndirectThenNewCmsDirectWins() {
    createFixture(false,false);
    var request = new TechnicalDataSalarySaveRequest();
    request.setExpectedVersion(version()); request.setEntryMode("MANUAL"); request.setHasIndirectSalary(false);
    request.setManual(new TechnicalDataSalaryContent.Manual(new BigDecimal("5"),"试制工时核对"));
    assertThat(wageQuery.unapprovedHours(costingCode,YearMonth.parse(month).getYear(),"COMMERCIAL")).isEmpty();
    var state=jdbc.queryForMap("SELECT module_status,required_flag,source_availability FROM lp_quote_tech_module WHERE product_id=? AND module_type='SALARY'", product);
    assertThat(state).containsEntry("source_availability","MISSING");
    salaries.save(product,request,ADMIN);
    long first=costWithReference();
    fee(first,"DIRECT_LABOR","5");
    fee(first,"INDIRECT_LABOR","2");
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,
            source_table,source_row_ids,amount_yuan,business_unit_type)
        VALUES(?,'SALARY_DIRECT',?,?,'SALARY_DIRECT','controlled','[]',6,'COMMERCIAL')
        """,YearMonth.parse(month).getYear(),costingCode,month);
    long second=runCmsCost();
    assertThat(second).isNotEqualTo(first);
    fee(second,"DIRECT_LABOR","6");
    fee(second,"INDIRECT_LABOR","2");
    fee(first,"DIRECT_LABOR","5");
  }

  private void saveFullReference() {
    var source=boms.reference(product,sample,ADMIN);assertThat(source.issues()).isEmpty();
    var request=new TechnicalBomSaveRequest();request.setEntryMode("REFERENCE");request.setExpectedVersion(version());request.setReferenceCode(sample);request.setReferenceFingerprint(source.reference().fingerprint());
    var quantities=new LinkedHashMap<String,BigDecimal>();source.rows().forEach(row->quantities.put(row.hierarchy(),row.materialCode().equals(sample+"-ZERO-PACK")?BigDecimal.ONE:row.quantity()));request.setQuantities(quantities);boms.save(product,request,ADMIN);
  }

  @Test void privateCompleteBomStaysBlockedInFinanceUntilEffective() throws Exception {
    var uploaded=boms.preview(product,"未提交.xlsx",upload("4"),ADMIN);
    var input=new TechnicalBomSaveRequest();input.setEntryMode("UPLOAD");input.setExpectedVersion(version());input.setFileSha256(uploaded.upload().sha256());
    boms.save(product,input,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var tree=trees.getEffectiveBom(code,item);
    assertThat(tree.state()).isEqualTo("BLOCKED");assertThat(tree.nodes()).isEmpty();
    assertThat(tree.blockIssues()).anyMatch(issue->"TECHNICAL_BOM_NOT_SUBMITTED".equals(issue.issueCode()));
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_bom_costing_row WHERE oa_form_item_id=?",Integer.class,item)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_quote_bom_monthly_snapshot WHERE source_oa_form_item_id=? AND bom_source IN ('TECH_REFERENCE','TECH_UPLOAD')",Integer.class,item)).isZero();
    assertThat(repository.findProduct(product).orElseThrow().getEffectiveVersionId()).isNull();
  }

  @Test void technicalPriceWaitsForSavedInputsAndDropsThePreviousListAfterAReplacement() throws Exception {
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    var uploaded = boms.preview(product,"A.xlsx",upload("4"),ADMIN);
    var request = new TechnicalBomSaveRequest();
    request.setEntryMode("UPLOAD"); request.setExpectedVersion(version()); request.setFileSha256(uploaded.upload().sha256());
    var first = boms.save(product,request,ADMIN);
    priceCheck.afterSaved(product,ADMIN);
    var price = taskRepository.findModules(product).stream().filter(m -> "PRICE".equals(m.getModuleType())).findFirst().orElseThrow();
    assertThat(price.getSourceAvailability()).isEqualTo("UNCONFIRMED");
    assertThat(price.getRequirementReason()).contains("焊料","辅料");
    var before = currentChecks.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,null),ADMIN);
    assertThat(module(before,"PRICE").state()).isEqualTo(TechnicalDataPreviewResponse.State.WAITING);
    assertThat(before.priceDemands()).isEmpty();
    assertThat(priceEditor.get(product,null,ADMIN).requirements().items()).isEmpty();
    saveRequiredMaterialFees(true);
    priceCheck.afterSaved(product,ADMIN);
    var full = priceEditor.get(product,null,ADMIN).requirements();
    assertThat(full.items()).anyMatch(r -> material.equals(r.materialNo()) && r.requiresEntry());
    assertThat(taskRepository.findModules(product)).filteredOn(m -> "PRICE".equals(m.getModuleType()))
        .singleElement().satisfies(m -> assertThat(m.getRequiredFlag()).isOne());

    byte[] replacement;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("2")));var out=new ByteArrayOutputStream()) {
      book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(1).getCell(1).setCellValue("UNKNOWN-" + code);
      book.write(out);
      replacement = out.toByteArray();
    }
    var second = boms.preview(product,"B.xlsx",replacement,ADMIN);
    request.setExpectedVersion(version()); request.setFileSha256(second.upload().sha256());
    var pending = boms.save(product,request,ADMIN);
    assertThat(pending.versionId()).isEqualTo(first.versionId());
    assertThat(pending.bom().ready()).isFalse();
    priceCheck.afterSaved(product,ADMIN);
    var waiting = priceEditor.get(product,null,ADMIN).requirements();
    assertThat(waiting.items()).isEmpty();
    assertThat(waiting.issues()).anyMatch(message -> message.contains("BOM"));
    var state = currentChecks.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,null),ADMIN);
    assertThat(module(state,"PRICE").state()).isEqualTo(TechnicalDataPreviewResponse.State.WAITING);
    assertThat(state.priceDemands()).isEmpty();
    assertThat(module(state,"DRAWING_BOM").message()).contains("供货方式");
    assertThat(trees.getEffectiveBom(code,item).nodes()).isEmpty();
  }

  @Test void priceEditorIncludesCurrentPurchasedMaterialBeforeFormalBomPreparationAndSavesIt() throws Exception {
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    // A pre-existing authorized PRICE assignment, as in a partially completed technical task.
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,module_status='PENDING',source_availability='MISSING' WHERE product_id=? AND module_type='PRICE'",product);
    var uploaded=boms.preview(product,"当前采购件.xlsx",upload("4"),ADMIN);
    var bom=new TechnicalBomSaveRequest();bom.setEntryMode("UPLOAD");bom.setFileSha256(uploaded.upload().sha256());bom.setExpectedVersion(version());
    boms.save(product,bom,ADMIN);
    saveRequiredMaterialFees(true);
    // A prior transient BOM failure must not survive a later successful price save.
    jdbc.update("UPDATE lp_quote_tech_module SET requirement_reason_code='TECHNICAL_BOM_PRICE_FAILED',requirement_reason='先前来源暂不可用' WHERE product_id=? AND module_type='PRICE'",product);
    // No check-bom/preparation write: the original form must inspect the current saved input itself.
    var tables=List.of("lp_quote_tech_product","lp_quote_tech_data_version","lp_quote_effective_bom_node","lp_bom_costing_row");
    var before=new LinkedHashMap<String,List<Map<String,Object>>>();tables.forEach(t->before.put(t,jdbc.queryForList("SELECT * FROM "+t+" ORDER BY id")));
    var view=priceEditor.get(product,null,ADMIN);
    assertThat(view.requirements().items()).anySatisfy(row->{assertThat(row.materialNo()).isEqualTo(material);assertThat(row.requiresEntry()).isTrue();});
    assertThat(priceEditor.get(product,null,ADMIN).requirements().fingerprint()).isEqualTo(view.requirements().fingerprint());
    tables.forEach(t->assertThat(jdbc.queryForList("SELECT * FROM "+t+" ORDER BY id")).as(t).isEqualTo(before.get(t)));
    var prices=new TechnicalDataPriceSaveRequest();prices.setExpectedVersion(version());prices.setRequirementsFingerprint("obsolete");
    prices.setItems(view.requirements().items().stream().filter(TechnicalDataPriceRequirement::requiresEntry).map(row->{
      var value=new TechnicalDataPriceSaveRequest.Item();value.setItemKey(row.itemKey());value.setEntryMode("FIXED");value.setUnitPrice(new BigDecimal("7.123456789"));return value;
    }).toList());
    assertThatThrownBy(()->priceEditor.save(product,prices,ADMIN)).isInstanceOf(TechnicalDataTaskException.class).hasMessageContaining("价格需求或来源已变化");
    prices.setRequirementsFingerprint(view.requirements().fingerprint());assertThat(priceController.save(product,prices).getCode()).isZero();
    var reopened=priceEditor.get(product,null,ADMIN);
    assertThat(reopened.content().items()).anySatisfy(row->{assertThat(row.materialNo()).isEqualTo(material);assertThat(row.unitPrice()).isEqualByComparingTo("7.123456789");});
    var checked=currentChecks.preview(item,new TechnicalDataPreviewRequest(month,null,null,product,version(),null,null),ADMIN);
    assertThat(checked.priceDemands()).anySatisfy(row->{assertThat(row.input().materialCode()).isEqualTo(material);assertThat(row.status()).isEqualTo("INPUT_COMPLETE");});
    assertThat(currentSubmission.validate(task,ADMIN.userId(),ADMIN).issues()).isEmpty();
  }

  @Test void changedBomExcludesObsoleteDraftPricesFromNewSubmissionAndKeepsTheDraft() throws Exception {
    String retained=sample+"-ZERO-CHILD", obsolete=material;
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code IN (?,?)",retained,obsolete);
    byte[] original;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("1")));var out=new ByteArrayOutputStream()) {
      var sheet=book.getSheet(TechnicalBomWorkbook.ENTRY);var first=sheet.getRow(1);var second=sheet.createRow(2);
      for(int i=0;i<TechnicalBomRows.HEADERS.size();i++) second.createCell(i).setCellValue(first.getCell(i).getStringCellValue());
      second.getCell(0).setCellValue("2");second.getCell(1).setCellValue(retained);second.getCell(2).setCellValue(retained);
      book.write(out);original=out.toByteArray();
    }
    var initial=boms.preview(product,"A和B.xlsx",original,ADMIN);assertThat(initial.issues()).isEmpty();
    var bom=new TechnicalBomSaveRequest();bom.setEntryMode("UPLOAD");bom.setFileSha256(initial.upload().sha256());
    bom.setExpectedVersion(version());boms.save(product,bom,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var check=priceEntries.get(product,null,ADMIN).requirements();
    var prices=new TechnicalDataPriceSaveRequest();prices.setExpectedVersion(version());prices.setRequirementsFingerprint(check.fingerprint());
    prices.setItems(check.items().stream().filter(TechnicalDataPriceRequirement::requiresEntry).map(d->{
      var input=new TechnicalDataPriceSaveRequest.Item();input.setItemKey(d.itemKey());input.setEntryMode("FIXED");input.setUnitPrice(new BigDecimal("2"));return input;
    }).toList());
    assertThat(prices.getItems()).as("current requirements: %s",check).hasSize(2);assertThat(priceEntries.save(product,prices,ADMIN).issues()).isEmpty();
    byte[] bytes;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("1")));var out=new ByteArrayOutputStream()) {
      var row=book.getSheet(TechnicalBomWorkbook.ENTRY).getRow(1);row.getCell(1).setCellValue(retained);row.getCell(2).setCellValue(retained);
      book.write(out);bytes=out.toByteArray();
    }
    var selected=boms.preview(product,"仅保留B.xlsx",bytes,ADMIN);assertThat(selected.issues()).isEmpty();
    var changed=new TechnicalBomSaveRequest();changed.setExpectedVersion(version());changed.setEntryMode("UPLOAD");changed.setFileSha256(selected.upload().sha256());
    boms.save(product,changed,ADMIN);assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    Long draftId=repository.findProduct(product).orElseThrow().getCurrentEditVersionId();
    assertThat(versionContent.prices(repository.findVersion(draftId).orElseThrow()).items()).hasSize(2);
    var result=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);
    assertThat(result.validation().issues()).isEmpty();
    assertThat(versionContent.prices(repository.findVersion(result.effectiveVersionId()).orElseThrow()).items())
        .extracting(TechnicalDataSupplementContent.PriceItem::materialNo).containsExactly(retained);
    assertThat(versionContent.prices(repository.findVersion(draftId).orElseThrow()).items()).hasSize(2);
  }

  @Test void submissionRechecksNewSalaryGapWithoutChangingTheOriginalModuleAssignment() throws Exception {
    var uploaded=boms.preview(product,"提交前BOM.xlsx",upload("4"),ADMIN);
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(uploaded.upload().sha256());request.setExpectedVersion(version());
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var original=jdbc.queryForMap("SELECT * FROM lp_quote_tech_module WHERE product_id=? AND module_type='SALARY'",product);
    assertThat(jdbc.queryForObject("SELECT required_flag FROM lp_quote_tech_module WHERE product_id=? AND module_type='SALARY'",Integer.class,product)).isZero();
    jdbc.update("DELETE FROM cms_cost_source_effective WHERE parent_code=? AND source_type LIKE 'SALARY_%'",costingCode);
    var checked=currentSubmission.validate(task,ADMIN.userId(),ADMIN);
    assertThat(checked.valid()).isFalse();
    assertThat(checked.issues()).anySatisfy(issue->{
      assertThat(issue.moduleType()).isEqualTo("SALARY");assertThat(issue.code()).isEqualTo("CURRENT_CHECK_MISSING");
    });
    assertThat(jdbc.queryForMap("SELECT * FROM lp_quote_tech_module WHERE product_id=? AND module_type='SALARY'",product)).isEqualTo(original);
    assertThat(repository.findProduct(product).orElseThrow().getEffectiveVersionId()).isNull();
  }

  @Test void currentBomFindsAllNineModulesWithoutCreatingDraftsOrCosts() throws Exception {
    jdbc.update("DELETE FROM cms_cost_source_effective WHERE parent_code=?",costingCode);
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    var uploaded=boms.preview(product,"当前BOM.xlsx",upload("4"),ADMIN);
    var request=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,uploaded.rows(),null,null,null,null,null,null,null));
    var tables=List.of("lp_quote_tech_product","lp_quote_tech_module","lp_quote_tech_data_version",
        "lp_quote_bom_monthly_snapshot","lp_quote_bom_monthly_snapshot_detail","lp_quote_effective_bom_node",
        "lp_quote_costing_workspace","lp_bom_costing_row","lp_price_prepare_batch","lp_price_prepare_item",
        "lp_material_monthly_price","lp_quote_cost_run_version");
    var before=new LinkedHashMap<String,List<Map<String,Object>>>();tables.forEach(t->before.put(t,jdbc.queryForList("SELECT * FROM "+t+" ORDER BY id")));
    var result=currentChecks.preview(item,request,ADMIN);
    assertThat(result.modules()).hasSize(9);
    assertThat(module(result,"SALARY").state()).isEqualTo(TechnicalDataPreviewResponse.State.MISSING);
    assertThat(module(result,"PRICE").state()).isEqualTo(TechnicalDataPreviewResponse.State.MISSING);
    assertThat(module(result,"PACKAGE").state()).isEqualTo(TechnicalDataPreviewResponse.State.INPUT_COMPLETE);
    assertThat(module(result,"MANUFACTURING").state()).isEqualTo(TechnicalDataPreviewResponse.State.AVAILABLE);
    assertThat(module(result,"AUXILIARY").state()).isEqualTo(TechnicalDataPreviewResponse.State.MISSING);
    assertThat(module(result,"SOLDER").state()).isEqualTo(TechnicalDataPreviewResponse.State.MISSING);
    assertThat(result.priceDemands()).anyMatch(d->material.equals(d.input().materialCode()) && d.requiresEntry());
    assertThat(currentChecks.preview(item,request,ADMIN).checkRevision()).isEqualTo(result.checkRevision());
    tables.forEach(t->assertThat(jdbc.queryForList("SELECT * FROM "+t+" ORDER BY id")).as(t).isEqualTo(before.get(t)));
  }

  @Test void switchingCurrentBomRetainsIndependentChecksAndDropsObsoletePriceInputs() throws Exception {
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    var uploaded=boms.preview(product,"切换A.xlsx",upload("4"),ADMIN);
    var firstRequest=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,uploaded.rows(),null,null,null,null,null,null,null));
    var first=currentChecks.preview(item,firstRequest,ADMIN);
    var missing=first.priceDemands().stream().filter(d->material.equals(d.input().materialCode())).findFirst().orElseThrow();
    var entry=new TechnicalDataPriceSaveRequest.Item();entry.setItemKey(missing.entryKey());entry.setEntryMode("FIXED");entry.setUnitPrice(new BigDecimal("7"));
    var price=new TechnicalDataPriceSaveRequest();price.setItems(List.of(entry));
    String alternative=sample+"-ZERO-CHILD";
    var row=new TechnicalBomRows.Row(2,"1",alternative,alternative,"","",BigDecimal.ONE,"件","采购件","",null,"");
    var secondRequest=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,List.of(row),null,null,null,null,null,null,price));
    var second=currentChecks.preview(item,secondRequest,ADMIN);
    assertThat(second.priceDemands()).noneMatch(d->material.equals(d.input().materialCode()));
    assertThat(second.priceDemands()).anyMatch(d->alternative.equals(d.input().materialCode()) && "AVAILABLE".equals(d.status()));
    for(String type:List.of("SALARY","NET_LOSS","PROFILE")) assertThat(module(second,type).checkRevision()).as(type)
        .isEqualTo(module(first,type).checkRevision());
    assertThat(module(second,"PRICE").checkRevision()).isNotEqualTo(module(first,"PRICE").checkRevision());
    assertThat(module(second,"SOLDER").state()).isEqualTo(TechnicalDataPreviewResponse.State.MISSING);
    assertThat(second.technicalReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.INCOMPLETE);
  }

  private TechnicalDataPreviewResponse.Module module(TechnicalDataPreviewResponse response,String type) {
    return response.modules().stream().filter(m->type.equals(m.type().name())).findFirst().orElseThrow();
  }

  @Test void uploadedQuantityIsPublishedCostedAndReusedWithoutIndependentMaterialFees() throws Exception {
    var preview=boms.preview(product,"成本BOM.xlsx",upload("4"),ADMIN);assertThat(preview.issues()).isEmpty();
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(preview.upload().sha256());request.setExpectedVersion(version());
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    var checked=priceCheck.check(product,ADMIN);assertThat(checked.issues()).isEmpty();assertThat(checked.missing()).isZero();
    var submitted=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();assertThat(submitted.effectiveVersionId()).isNotNull();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-bom-upload-test",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,result.getCostVersionId(),material)).isEqualByComparingTo("8");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",Integer.class,result.getCostVersionId(),material)).isEqualTo(1);
    assertThat(trees.getEffectiveBom(code,item).nodes().stream().filter(node->material.equals(node.materialCode()))).singleElement().satisfies(node->assertThat(node.qtyPerTop()).isEqualByComparingTo("4"));
    var again=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-bom-upload-repeat",false));
    assertThat(again.getCostVersionId()).isEqualTo(result.getCostVersionId());
  }

  // Freezing changes version/line primary keys only; retain every business path component.
  private static String packagePath(String path) {
    return path.replaceAll("@TECH_PACKAGE_[0-9]+_[0-9]+", "@TECH_PACKAGE_VERSION_LINE");
  }

  @ParameterizedTest
  @ValueSource(strings={"UPLOAD","REFERENCE"})
  void temporarySettlementMatchesTheSavedFormalPathWithoutAnyPreviewWrites(String mode) throws Exception {
    TechnicalBomSaveRequest request=new TechnicalBomSaveRequest();request.setEntryMode(mode);request.setExpectedVersion(version());
    List<TechnicalBomRows.Row> rows=null;
    if("UPLOAD".equals(mode)) {
      var uploaded=boms.preview(product,"临时结算.xlsx",upload("4"),ADMIN);
      assertThat(uploaded.issues()).isEmpty();rows=uploaded.rows();request.setFileSha256(uploaded.upload().sha256());
    } else {
      var referenced=boms.reference(product,sample,ADMIN);assertThat(referenced.issues()).isEmpty();
      request.setReferenceCode(sample);request.setReferenceFingerprint(referenced.reference().fingerprint());
      var quantities=new LinkedHashMap<String,BigDecimal>();
      referenced.rows().forEach(row->quantities.put(row.hierarchy(),material.equals(row.materialCode())?new BigDecimal("4"):row.quantity()));
      request.setQuantities(quantities);
    }
    var input=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,rows,null,null,null,null,null,null,null,"REFERENCE".equals(mode)?request:null));
    var protectedTables=List.of("lp_quote_tech_product","lp_quote_tech_module","lp_quote_tech_data_version",
        "lp_quote_bom_monthly_snapshot","lp_quote_bom_monthly_snapshot_detail","lp_quote_effective_bom_node",
        "lp_quote_costing_workspace","lp_bom_costing_row","lp_bom_costing_row_source_ref","lp_bom_costing_row_sub_ref",
        "lp_price_prepare_batch","lp_price_prepare_item","lp_material_monthly_price","lp_quote_cost_run_version");
    var before=new LinkedHashMap<String,List<Map<String,Object>>>();
    protectedTables.forEach(table->before.put(table,jdbc.queryForList("SELECT * FROM "+table+" ORDER BY id")));
    var first=temporaryBoms.preview(item,input,ADMIN);
    assertThat(first.issues()).isEmpty();assertThat(first.state()).isEqualTo(TechnicalDataPreviewResponse.State.AVAILABLE);
    assertThat(temporaryBoms.preview(item,input,ADMIN).sourceRevision()).isEqualTo(first.sourceRevision());
    protectedTables.forEach(table->assertThat(jdbc.queryForList("SELECT * FROM "+table+" ORDER BY id")).as(table).isEqualTo(before.get(table)));
    var expected=first.settlementRows().stream().map(row->String.join("|",row.getMaterialCode(),row.getQtyPerTop().stripTrailingZeros().toPlainString(),
        Objects.toString(row.getUnit(),""),row.getSettlementRowType(),packagePath(row.getPath()))).sorted().toList();
    assertThat(first.settlementRows()).anySatisfy(row->{assertThat(row.getMaterialCode()).isEqualTo(material);assertThat(row.getQtyPerTop()).isEqualByComparingTo("4");});
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    var formalBefore = new LinkedHashMap<String,List<Map<String,Object>>>();
    protectedTables.stream().filter(table -> !table.startsWith("lp_quote_tech_")).forEach(table ->
        formalBefore.put(table, jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id")));
    assertThat(priceCheck.check(product, ADMIN).issues()).isEmpty();
    formalBefore.forEach((table, values) -> assertThat(jdbc.queryForList("SELECT * FROM " + table + " ORDER BY id")).as(table).isEqualTo(values));
    var published = submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN);
    assertThat(published.validation().issues()).isEmpty();
    assertThat(published.effectiveVersionId()).isNotNull();
    var built=formalBoms.prepareCurrent(code,item);
    var actual=jdbc.queryForList("SELECT material_code,qty_per_top,unit,settlement_row_type,path FROM lp_bom_costing_row WHERE oa_form_item_id=? AND build_batch_id=?",item,built.buildBatchId()).stream()
        .map(row->String.join("|",row.get("material_code").toString(),((BigDecimal)row.get("qty_per_top")).stripTrailingZeros().toPlainString(),
            Objects.toString(row.get("unit"),""),row.get("settlement_row_type").toString(),packagePath(row.get("path").toString()))).sorted().toList();
    assertThat(actual).isEqualTo(expected);
  }
  @ParameterizedTest
  @ValueSource(booleans={true,false})
  void temporaryPriceUsesActualRequirementsWithoutPreparingOrAdopting(boolean hasPrice) throws Exception {
    if(!hasPrice) jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    var uploaded=boms.preview(product,"临时价格.xlsx",upload("4"),ADMIN);
    var input=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,uploaded.rows(),null,null,null,null,null,null,null));
    var tables=List.of("lp_quote_tech_product","lp_quote_tech_module","lp_quote_tech_data_version",
        "lp_quote_bom_monthly_snapshot","lp_quote_bom_monthly_snapshot_detail","lp_quote_effective_bom_node",
        "lp_bom_costing_row","lp_price_prepare_batch","lp_price_prepare_item","lp_price_prepare_gap",
        "lp_material_monthly_price","lp_quote_cost_run_version","lp_package_component_snapshot",
        "lp_package_component_price","lp_make_part_price_calc_row");
    var before=new LinkedHashMap<String,List<Map<String,Object>>>();
    tables.forEach(table->before.put(table,jdbc.queryForList("SELECT * FROM "+table+" ORDER BY id")));
    var checked=temporaryPrices.preview(item,input,ADMIN);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.demands()).filteredOn(row->(sample+"-ZERO-CHILD").equals(row.input().materialCode())).singleElement().satisfies(row->{
      assertThat(row.status()).isEqualTo("AVAILABLE");
      assertThat(row.unitPrice()).isEqualByComparingTo("3");
      assertThat(row.input().basisQuantity()).isEqualByComparingTo("1");
    });
    assertThat(checked.demands()).filteredOn(row->material.equals(row.input().materialCode())).singleElement().satisfies(row->{
      assertThat(row.status()).isEqualTo(hasPrice?"AVAILABLE":"MISSING");
      assertThat(row.requiresEntry()).isEqualTo(!hasPrice);
      if(hasPrice) assertThat(row.unitPrice()).isEqualByComparingTo("2");
      else assertThat(row.unitPrice()).isNull();
    });
    assertThat(checked.technicalReadiness()).isEqualTo(hasPrice?TechnicalDataPreviewResponse.Readiness.READY:TechnicalDataPreviewResponse.Readiness.INCOMPLETE);
    assertThat(temporaryPrices.preview(item,input,ADMIN).sourceRevision()).isEqualTo(checked.sourceRevision());
    var source=boms.reference(product,sample,ADMIN);
    var reference=new TechnicalBomSaveRequest();reference.setEntryMode("REFERENCE");reference.setExpectedVersion(version());
    reference.setReferenceCode(sample);reference.setReferenceFingerprint(source.reference().fingerprint());
    var quantities=new LinkedHashMap<String,BigDecimal>();
    source.rows().forEach(row->quantities.put(row.hierarchy(),(sample+"-ZERO-PACK").equals(row.materialCode())?BigDecimal.ONE:row.quantity()));
    reference.setQuantities(quantities);
    var withPackage=temporaryPrices.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,null,null,null,null,null,null,null,null,reference)),ADMIN);
    assertThat(withPackage.demands()).anySatisfy(row->{
      assertThat(row.input().materialCode()).isEqualTo(sample+"-ZERO-CHILD");
      assertThat(row.status()).isEqualTo("AVAILABLE");assertThat(row.unitPrice()).isEqualByComparingTo("3");
    });
    tables.forEach(table->assertThat(jdbc.queryForList("SELECT * FROM "+table+" ORDER BY id")).as(table).isEqualTo(before.get(table)));
  }

  @ParameterizedTest @ValueSource(strings={"MANUAL","REFERENCE"})
  void temporaryPriceFormulaParametersAreCheckedWithoutPublishing(String mode) throws Exception {
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    jdbc.update("UPDATE lp_quote_tech_module SET required_flag=1,module_status='PENDING',source_availability='MISSING' WHERE product_id=? AND module_type='PRICE'",product);
    var uploaded=boms.preview(product,"临时价格参数.xlsx",upload("4"),ADMIN);
    var initial=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,uploaded.rows(),null,null,null,null,null,null,null));
    var missing=temporaryPrices.preview(item,initial,ADMIN).demands().stream().filter(row->material.equals(row.input().materialCode())).findFirst().orElseThrow();
    var price=new TechnicalDataPriceSaveRequest();price.setExpectedVersion(version());
    var entry=new TechnicalDataPriceSaveRequest.Item();entry.setItemKey(missing.entryKey());entry.setEntryMode(mode);entry.setFormula("[process_fee]");price.setItems(List.of(entry));
    if("REFERENCE".equals(mode)) {
      var original=new PriceLinkedItem();original.setMaterialCode(material+"-REF-FORMULA");original.setBusinessUnitType("COMMERCIAL");
      original.setPricingMonth(month);original.setFormulaExpr("[process_fee]");original.setProcessFee(new BigDecimal("99"));
      original.setEffectiveFrom(YearMonth.parse(month).atDay(1));original.setTaxIncluded(0);original.setUnit("件");original.setOrgCode("210");
      original.setRuleStatus("ACTIVE");original.setDeleted(0);linkedPrices.insert(original);
      var reference=priceReferences.search(repository.findTask(task).orElseThrow(),"CODE",original.getMaterialCode()).getFirst();
      entry.setReferenceId(reference.id());entry.setReferenceFingerprint(reference.fingerprint());
    }
    var input=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,uploaded.rows(),null,null,null,null,null,null,price));
    var incomplete=temporaryPrices.preview(item,input,ADMIN);
    assertThat(incomplete.technicalReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.INCOMPLETE);
    assertThat(incomplete.demands()).anySatisfy(row->assertThat(row.inputIssues()).anyMatch(issue->issue.contains("加工费")));
    entry.setParameters(new TechnicalDataSupplementContent.PriceParameters(null,null,null,new BigDecimal("2"),null,"元/件"));
    var complete=temporaryPrices.preview(item,input,ADMIN);
    assertThat(complete.technicalReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.READY);
    assertThat(complete.financialReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.UNCONFIRMED);
    assertThat(complete.demands()).filteredOn(row->material.equals(row.input().materialCode())).singleElement()
        .satisfies(row->{assertThat(row.status()).isEqualTo("INPUT_COMPLETE");assertThat(row.unitPrice()).isNull();});
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_price_linked_item WHERE material_code=?",Integer.class,material)).isZero();
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isZero();
  }

  @Test void temporaryPriceKeepsAlreadyAdoptedMonthlyFactAndSavedCostWhenOriginalPriceChanges() throws Exception {
    var uploaded=boms.preview(product,"月价优先.xlsx",upload("4"),ADMIN);
    var save=new TechnicalBomSaveRequest();save.setEntryMode("UPLOAD");save.setFileSha256(uploaded.upload().sha256());save.setExpectedVersion(version());
    boms.save(product,save,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var cost=pipeline.execute(new ProductCostingRequest(code,item,month,"temporary-monthly-priority",true));
    assertThat(cost.getPipelineStatus()).as(cost.getMessage()).isEqualTo("SUCCESS");
    jdbc.update("UPDATE lp_price_fixed_item SET fixed_price=9 WHERE material_code=?",material);
    var before=jdbc.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id");
    var input=new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,null);
    var checked=temporaryPrices.preview(item,input,ADMIN);
    assertThat(checked.demands()).filteredOn(row->material.equals(row.input().materialCode())).singleElement().satisfies(row->{
      assertThat(row.status()).isEqualTo("AVAILABLE");assertThat(row.unitPrice()).isEqualByComparingTo("2");assertThat(row.monthlyPriceId()).isPositive();
    });
    assertThat(jdbc.queryForList("SELECT * FROM lp_material_monthly_price ORDER BY id")).isEqualTo(before);
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,cost.getCostVersionId(),material)).isEqualByComparingTo("8");
  }

  @ParameterizedTest @ValueSource(strings={"FIXED","MANUAL","REFERENCE"})
  void temporaryPriceSeparatesCompleteDraftAndEffectiveFixedOrLinkedInput(String mode) throws Exception {
    if("REFERENCE".equals(mode)) try(var file=getClass().getResourceAsStream("/finance-factor/commercial-original.xlsx")) {
      var bytes=java.util.Objects.requireNonNull(file).readAllBytes();
      var context=new com.sanhua.marketingcost.dto.FinanceFactorImportContext("COMMERCIAL","210",month,null,"CU_90000");
      var preview=financeFactors.preview(bytes,"审批参数.xlsx",context);
      financeFactors.publish(bytes,"审批参数.xlsx",context,preview.previewFingerprint(),"temporary-price-test");
    }
    jdbc.update("DELETE FROM lp_price_fixed_item WHERE material_code=?",material);
    var uploaded=boms.preview(product,"审批价格.xlsx",upload("4"),ADMIN);
    var save=new TechnicalBomSaveRequest();save.setEntryMode("UPLOAD");save.setFileSha256(uploaded.upload().sha256());save.setExpectedVersion(version());
    boms.save(product,save,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).missing()).isEqualTo(1);
    var check=priceEntries.get(product,null,ADMIN).requirements();
    var price=new TechnicalDataPriceSaveRequest();price.setExpectedVersion(version());price.setRequirementsFingerprint(check.fingerprint());
    var entry=new TechnicalDataPriceSaveRequest.Item();entry.setItemKey(check.items().stream().filter(row->material.equals(row.materialNo())).findFirst().orElseThrow().itemKey());
    entry.setEntryMode(mode);price.setItems(List.of(entry));
    if("FIXED".equals(mode)) entry.setUnitPrice(new BigDecimal("2"));
    else {
      entry.setFormula("[process_fee]");entry.setParameters(new TechnicalDataSupplementContent.PriceParameters(null,null,null,new BigDecimal("2"),null,"元/件"));
      if("REFERENCE".equals(mode)) {
        var original=new PriceLinkedItem();original.setMaterialCode(material+"-REF");original.setBusinessUnitType("COMMERCIAL");
        original.setPricingMonth(month);original.setFormulaExpr("[process_fee]");original.setProcessFee(new BigDecimal("99"));
        original.setEffectiveFrom(YearMonth.parse(month).atDay(1));original.setTaxIncluded(0);original.setUnit("件");original.setOrgCode("210");
        original.setRuleStatus("ACTIVE");original.setDeleted(0);linkedPrices.insert(original);
        var ref=priceReferences.search(repository.findTask(task).orElseThrow(),"CODE",original.getMaterialCode()).getFirst();
        entry.setReferenceId(ref.id());entry.setReferenceFingerprint(ref.fingerprint());
      }
    }
    assertThat(priceEntries.save(product,price,ADMIN).issues()).isEmpty();
    var pending=temporaryPrices.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,null),ADMIN);
    assertThat(pending.demands()).filteredOn(row->material.equals(row.input().materialCode())).singleElement().satisfies(row->{
      assertThat(row.status()).isEqualTo("INPUT_COMPLETE");assertThat(row.unitPrice()).isNull();
    });
    assertThat(pending.technicalReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.READY);
    assertThat(pending.financialReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.UNCONFIRMED);
    var editing=temporaryPrices.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,null,null,null,null,null,null,null,price)),ADMIN);
    assertThat(editing.technicalReadiness()).as("当前已保存价格草稿仍可继续填写").isEqualTo(TechnicalDataPreviewResponse.Readiness.READY);
    assertThat(editing.demands()).filteredOn(row->material.equals(row.input().materialCode())).singleElement()
        .satisfies(row->assertThat(row.status()).isEqualTo("INPUT_COMPLETE"));
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var effective=temporaryPrices.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,null),ADMIN);
    assertThat(effective.demands()).filteredOn(row->material.equals(row.input().materialCode())).singleElement().satisfies(row->{
      assertThat(row.status()).as(row.message()).isEqualTo("FIXED".equals(mode)?"AVAILABLE":"WAIT_FINANCE_IMPORT");
      if("FIXED".equals(mode)) assertThat(row.unitPrice()).isEqualByComparingTo("2");else assertThat(row.unitPrice()).isNull();
    });
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE material_code=?",Integer.class,material)).isZero();
  }

  @ParameterizedTest
  @ValueSource(ints = {55, 250})
  void multiRowWorkbookPreservesEveryOccurrenceAndReportsCostingStageTimings(int rows) throws Exception {
    boolean distinctMaterials = rows == 55;
    var codes = new ArrayList<String>();
    codes.add(material);
    if (distinctMaterials) {
      var sources = new OrdinaryCostingTestSources(jdbc, hierarchy);
      var date = YearMonth.parse(month).atDay(1).atTime(12, 0);
      for (int index = 2; index <= rows; index++) {
        String child = material + "-" + index;
        jdbc.update("""
            INSERT INTO lp_material_master_raw
              (material_code, material_name, unit, organization_code, import_batch_id, active_flag,
               main_category_code, shape_attr)
            VALUES (?, ?, '件', 'COMMERCIAL', ?, 1, '15', '采购件')
            """, child, child, code);
        sources.comparisonFixedPrice(child, "2", date);
        codes.add(child);
      }
    }
    byte[] bytes;
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(upload("1")));
         var out = new ByteArrayOutputStream()) {
      var sheet = book.getSheet(TechnicalBomWorkbook.ENTRY);
      var first = sheet.getRow(1);
      for (int index = 2; index <= rows; index++) {
        var row = sheet.createRow(index);
        for (int column = 0; column < first.getLastCellNum(); column++) {
          row.createCell(column).setCellValue(first.getCell(column).getStringCellValue());
        }
        row.getCell(0).setCellValue(Integer.toString(index));
        if (distinctMaterials) {
          row.getCell(1).setCellValue(codes.get(index - 1));
          row.getCell(2).setCellValue(codes.get(index - 1));
        }
      }
      book.write(out);
      bytes = out.toByteArray();
    }

    assertThatThrownBy(() -> boms.preview(product, "旧格式.xls", bytes, ADMIN))
        .isInstanceOf(IllegalArgumentException.class)
        .hasMessageContaining(".xlsx");
    long started = System.nanoTime();
    var preview = boms.preview(product, "多行BOM.xlsx", bytes, ADMIN);
    long previewed = System.nanoTime();
    assertThat(preview.issues()).isEmpty();
    assertThat(preview.rows()).hasSize(rows);
    var request = new TechnicalBomSaveRequest();
    request.setEntryMode("UPLOAD");
    request.setFileSha256(preview.upload().sha256());
    request.setExpectedVersion(version());
    boms.save(product, request, ADMIN);
    saveRequiredMaterialFees(true);
    long saved = System.nanoTime();
    var checked = priceCheck.check(product, ADMIN);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.missing()).isZero();
    long checkedAt = System.nanoTime();
    var submitted = submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();
    assertThat(submitted.effectiveVersionId()).isNotNull();
    long submittedAt = System.nanoTime();

    var cost = pipeline.execute(new ProductCostingRequest(code, item, month, "complete-bom-multi-row", true));
    long costed = System.nanoTime();
    assertThat(cost.getPipelineStatus()).as(cost.getMessage()).isEqualTo("SUCCESS");
    var lines = jdbc.queryForList(
        "SELECT part_code, amount FROM lp_cost_run_part_item WHERE cost_run_version_id=?", cost.getCostVersionId());
    var uploadedLines = lines.stream().filter(line -> codes.contains(line.get("part_code"))).toList();
    var expectedLineAmount = BigDecimal.valueOf(2L * rows / codes.size());
    assertThat(uploadedLines).extracting(line -> line.get("part_code"))
        .containsExactlyInAnyOrderElementsOf(codes);
    assertThat(uploadedLines).allSatisfy(line ->
        assertThat((BigDecimal) line.get("amount")).isEqualByComparingTo(expectedLineAmount));
    assertThat(trees.getEffectiveBom(code, item).nodes().stream()
        .filter(node -> codes.contains(node.materialCode()))).hasSize(rows);

    long repeatStarted = System.nanoTime();
    var repeated = pipeline.execute(new ProductCostingRequest(code, item, month, "complete-bom-multi-row-repeat", false));
    long repeatedAt = System.nanoTime();
    assertThat(repeated.getCostVersionId()).isEqualTo(cost.getCostVersionId());
    System.out.printf("BOM regression rows=%d materials=%d bytes=%d previewMs=%d saveMs=%d priceCheckMs=%d submitMs=%d firstCostMs=%d repeatCostMs=%d%n",
        rows, codes.size(), bytes.length, elapsedMillis(started, previewed), elapsedMillis(previewed, saved),
        elapsedMillis(saved, checkedAt), elapsedMillis(checkedAt, submittedAt), elapsedMillis(submittedAt, costed),
        elapsedMillis(repeatStarted, repeatedAt));
  }

  private static long elapsedMillis(long start, long end) {
    return java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(end - start);
  }

  @Test void referencedQuantityChangesOnlyThisQuoteAndPreservesSourceBom() {
    var preview=boms.reference(product,sample,ADMIN);assertThat(preview.issues()).isEmpty();
    var request=new TechnicalBomSaveRequest();request.setEntryMode("REFERENCE");request.setExpectedVersion(version());
    request.setReferenceCode(sample);request.setReferenceFingerprint(preview.reference().fingerprint());
    var quantities=new LinkedHashMap<String,BigDecimal>();
    preview.rows().forEach(row->quantities.put(row.hierarchy(),material.equals(row.materialCode())?new BigDecimal("6"):row.quantity()));
    request.setQuantities(quantities);boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var submitted=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();assertThat(submitted.effectiveVersionId()).isNotNull();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-bom-reference-test",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,result.getCostVersionId(),material)).isEqualByComparingTo("12");
    assertThat(jdbc.queryForObject("SELECT qty_per_parent FROM lp_bom_raw_hierarchy WHERE top_product_code=? AND material_code=?",BigDecimal.class,sample,material)).isEqualByComparingTo("2.5");
    assertThat(pipeline.execute(new ProductCostingRequest(code,item,month,"complete-reference-repeat",false)).getCostVersionId()).isEqualTo(result.getCostVersionId());
  }

  void modelOnlyPurchase(String replacement, String model) throws Exception {
    modelOnlyPurchase(replacement, model, "测试供方");
  }

  void modelOnlyPurchase(String replacement, String model, String supplier) throws Exception {
    jdbc.update("""
        INSERT INTO lp_material_master_raw
          (material_code,material_name,material_model,material_spec,unit,organization_code,
           import_batch_id,active_flag,main_category_code,shape_attr)
        VALUES (?,'替换采购件',?,'同一规格','件','COMMERCIAL',?,1,'15','采购件')
        """,replacement,model,code);
    modelInquiry(model,supplier);
  }

  @Test void unlistedReferencePartUsesModelInquiryWithoutAnotherPriceEntry() throws Exception {
    createFixture(true);
    String model=code+"-A/B";
    modelInquiry(model,"");
    var reference=boms.reference(product,sample,ADMIN);
    var request=new TechnicalBomSaveRequest();
    request.setEntryMode("REFERENCE");
    request.setExpectedVersion(version());
    request.setReferenceCode(sample);
    request.setReferenceFingerprint(reference.reference().fingerprint());
    request.setEdits(Map.of("1",new TechnicalBomReferenceEdit("REPLACE",null,
        new TechnicalBomReferenceEdit.Manual("吸附剂",model,"采购件","件"))));
    var amounts=new LinkedHashMap<String,BigDecimal>();
    reference.rows().forEach(row -> amounts.put(row.hierarchy(),row.quantity()));
    amounts.put("1",new BigDecimal("4"));
    request.setQuantities(amounts);
    var saved=boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    var checked=priceCheck.check(product,ADMIN);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.missing()).isZero();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"manual-model-inquiry",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",
        BigDecimal.class,result.getCostVersionId(),saved.bom().nodes().getFirst().resolvedMaterialCode())).isEqualByComparingTo("14");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_master_raw WHERE material_code=?",Integer.class,model)).isZero();
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings = {"测试供方", ""})
  void replacedPurchaseUsesModelOnlyInquiry(String supplier) throws Exception {
    createFixture(true);
    String replacement=material+"-NEW", model=replacement+"-MODEL";
    modelOnlyPurchase(replacement,model,supplier);
    var reference=boms.reference(product,sample,ADMIN);
    String replaceAt=reference.rows().stream().filter(row -> material.equals(row.materialCode())).findFirst().orElseThrow().hierarchy();
    var request=new TechnicalBomSaveRequest();
    request.setEntryMode("REFERENCE"); request.setExpectedVersion(version());
    request.setReferenceCode(sample); request.setReferenceFingerprint(reference.reference().fingerprint());
    request.setReplacements(Map.of(replaceAt,replacement));
    var quantities=new LinkedHashMap<String,BigDecimal>();
    reference.rows().forEach(row -> quantities.put(row.hierarchy(),row.quantity()));
    quantities.put(replaceAt,new BigDecimal("4"));
    request.setQuantities(quantities);
    var preview=boms.checkReference(product,request,ADMIN);
    assertThat(preview.issues()).isEmpty();
    assertThat(preview.rows().stream().filter(row -> row.hierarchy().equals(replaceAt))).singleElement()
        .satisfies(row -> { assertThat(row.materialCode()).isEqualTo(replacement); assertThat(row.model()).isEqualTo(model); });
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    var checked=priceCheck.check(product,ADMIN);
    assertThat(checked.issues()).isEmpty();
    assertThat(checked.missing()).isZero();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"reference-model-inquiry",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",
        BigDecimal.class,result.getCostVersionId(),replacement)).isEqualByComparingTo("14");
    assertThat(jdbc.queryForObject("SELECT qty_per_parent FROM lp_bom_raw_hierarchy WHERE top_product_code=? AND material_code=?",
        BigDecimal.class,sample,material)).isEqualByComparingTo("2.5");
    assertThat(jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?",String.class,item)).isNull();
  }

  @Test void replacementBranchUsesItsOwnChildrenAndKeepsEditedQuantities() {
    String branch=code+"-BRANCH", child=code+"-NEW-CHILD";
    var date=YearMonth.parse(month).atDay(1).atTime(12,0);
    new OrdinaryCostingTestSources(jdbc,hierarchy).ordinarySources(branch,child,form,date);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET child_type='STANDARD' WHERE top_product_code=?",branch);
    var reference=boms.reference(product,sample,ADMIN);
    String at=reference.rows().stream().filter(row -> material.equals(row.materialCode())).findFirst().orElseThrow().hierarchy();
    var request=new TechnicalBomSaveRequest();
    request.setEntryMode("REFERENCE"); request.setExpectedVersion(version());
    request.setReferenceCode(sample); request.setReferenceFingerprint(reference.reference().fingerprint());
    request.setReplacements(Map.of(at,branch));
    var quantities=new LinkedHashMap<String,BigDecimal>();
    reference.rows().forEach(row -> quantities.put(row.hierarchy(),row.quantity()));
    quantities.put(at,new BigDecimal("2"));
    request.setQuantities(quantities);
    var preview=boms.checkReference(product,request,ADMIN);
    assertThat(preview.issues()).isEmpty();
    var childRow=preview.rows().stream().filter(row -> child.equals(row.materialCode())).findFirst().orElseThrow();
    assertThat(childRow.hierarchy()).startsWith(at+".");
    assertThat(childRow.quantity()).isEqualByComparingTo("2.5");
    preview.rows().forEach(row -> quantities.putIfAbsent(row.hierarchy(),row.quantity()));
    quantities.put(childRow.hierarchy(),new BigDecimal("3"));
    var saved=boms.save(product,request,ADMIN);
    assertThat(saved.bom().nodes().stream().filter(row -> child.equals(row.resolvedMaterialCode()))).singleElement()
        .satisfies(row -> { assertThat(row.quantityPerTop()).isEqualByComparingTo("6"); assertThat(row.reference()).isNotNull(); });
    assertThat(boms.read(product,null,ADMIN).bom().replacements()).containsEntry(at,branch);
  }

  @Test void referencedManufacturedPartCostsOnlyItsSelectedBlankAndBillsTheBallSeparately() {
    String blank = code + "-BLANK", ball = code + "-BALL", scrap = code + "-SCRAP";
    var date = YearMonth.parse(month).atDay(1);
    jdbc.update("""
        UPDATE lp_material_master_raw SET shape_attr='制造件', unit='只', global_seg_3_theoretical_net_weight='2'
        WHERE material_code=?
        """, material);
    jdbc.update("""
        UPDATE lp_bom_raw_hierarchy SET shape_attr='制造件',is_leaf=0,bom_version='F008',qty_per_parent=1,qty_per_top=1
        WHERE top_product_code=? AND material_code=?
        """, sample, material);
    addReferenceChild(blank, "封盖毛坯", "0.13", date, 1);
    addReferenceChild(ball, "钢球", "0.009", date, 2);
    rollUpPurchase(blank);
    jdbc.update("""
        INSERT INTO lp_u9_bom_byproduct_master(price_org_code,parent_material_no,bom_purpose,version_no,
            output_type,byproduct_material_no,output_qty,unit,status,effective_from,effective_to)
        VALUES('210',?,'主制造','F003','副产品',?,0.00003,'千克','已核准',?,'2099-01-01')
        """, material, scrap, date);
    jdbc.update("""
        INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type)
        VALUES(?,'FINANCE',?,?,'KG',1,'COMMERCIAL')
        """, month, blank, scrap);
    jdbc.update("""
        INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,
            factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at)
        VALUES('COMMERCIAL',?,?,'废料','FIXED',7.21238938,'{}','IMPORT',?,?,'TEST',NOW(),'TEST',NOW())
        """, month, scrap, month, "c".repeat(64));
    saveFullReference();
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product, ADMIN).issues()).isEmpty();
    var submitted = submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN);
    assertThat(submitted.validation().issues()).isEmpty();
    var result = pipeline.execute(new ProductCostingRequest(code, item, month, "reference-rollup", true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    var rows = jdbc.queryForList("""
        SELECT child_material_no,gross_weight_g,net_weight_g FROM lp_make_part_price_calc_row
        WHERE parent_material_no=?
        """, material);
    assertThat(rows).isNotEmpty().allSatisfy(row -> {
      assertThat(row.get("child_material_no")).isEqualTo(blank);
      assertThat((BigDecimal) row.get("gross_weight_g")).isEqualByComparingTo("2.03");
      assertThat((BigDecimal) row.get("net_weight_g")).isEqualByComparingTo("2");
    });
    // 毛坯和废料已计在封盖内。钢球另计一次，不能漏掉，也不能重复扣废料。
    var parts = jdbc.queryForList("""
        SELECT part_code,amount FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code IN (?,?,?,?)
        """, result.getCostVersionId(), material, blank, ball, scrap);
    assertThat(parts).extracting(row -> row.get("part_code")).containsExactlyInAnyOrder(material, ball);
    assertThat(parts).allSatisfy(row -> assertThat((BigDecimal) row.get("amount"))
        .isEqualByComparingTo(material.equals(row.get("part_code")) ? "0.129784" : "0.009"));
    var repeated = pipeline.execute(new ProductCostingRequest(code, item, month, "reference-rollup-repeat", false));
    assertThat(repeated.getCostVersionId()).isEqualTo(result.getCostVersionId());
  }

  private void addReferenceChild(String child, String name, String unitPrice, LocalDate date, int order) {
    jdbc.update("""
        INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,
            active_flag,main_category_code,main_category_name,shape_attr)
        VALUES(?,?,'只','COMMERCIAL',?,1,'15','普通物料','采购件')
        """, child, name, code);
    jdbc.update("""
        INSERT INTO lp_bom_raw_hierarchy(top_product_code,parent_code,material_code,material_name,path,level,
            sort_seq,qty_per_parent,qty_per_top,shape_attr,bom_purpose,bom_version,effective_from,effective_to,
            bom_status,is_leaf,u9_is_cost_flag,source_type,source_import_batch_id,build_batch_id,built_at,
            price_org_code,business_unit_type,child_type,source_line_key)
        SELECT top_product_code,material_code,?,?,CONCAT(path,?,'/'),2,?,1,1,'采购件',bom_purpose,'F003',
            effective_from,effective_to,bom_status,1,1,source_type,source_import_batch_id,build_batch_id,built_at,
            price_org_code,business_unit_type,child_type,? FROM lp_bom_raw_hierarchy
        WHERE top_product_code=? AND material_code=?
        """, child, name, child, order, child, sample, material);
    new OrdinaryCostingTestSources(jdbc, hierarchy).comparisonFixedPrice(child, unitPrice, date.atTime(12, 0));
    jdbc.update("UPDATE lp_price_fixed_item SET unit='只' WHERE material_code=?", child);
  }

  private void rollUpPurchase(String raw) {
    var rule=new BomSettlementRule();rule.setRuleCode(code);rule.setRuleName(code);rule.setRuleCategory("SPECIAL_PURCHASE_ROLLUP");
    rule.setSettlementAction("ROLLUP_TO_PARENT");rule.setSettlementRowType("SPECIAL_ROLLUP_PARENT");rule.setSubRefType("SPECIAL_ROLLUP_CHILD");
    rule.setMatchConditionJson("{\"nodeConditions\":[{\"field\":\"material_code\",\"op\":\"EQ\",\"value\":\""+raw+"\"}]}");
    rule.setMarkSubtreeCostRequired(1);rule.setPriority(1);rule.setEnabled(1);rule.setDeleted(0);rule.setBusinessUnitType("COMMERCIAL");
    settlementRules.insert(rule);
  }

  @ParameterizedTest
  @ValueSource(strings = {"100", "", "260"})
  void referenceRecoveryAllowsTechnicalNetWeightEvenWhenMasterIsMissingOrTooHeavy(String original) {
    String raw = material + "-RAW";
    jdbc.update("UPDATE lp_material_master_raw SET shape_attr='制造件',global_seg_3_theoretical_net_weight=? WHERE material_code=?",
        original, material);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET shape_attr='制造件',is_leaf=0 WHERE top_product_code=? AND material_code=?",
        sample, material);
    addReferenceChild(raw, "紫铜板", "50", YearMonth.parse(month).atDay(1), 1);
    jdbc.update("UPDATE lp_material_master_raw SET unit='KG' WHERE material_code=?", raw);
    jdbc.update("UPDATE lp_price_fixed_item SET unit='KG' WHERE material_code=?", raw);
    jdbc.update("UPDATE lp_bom_raw_hierarchy SET qty_per_parent=0.25,qty_per_top=0.625 WHERE top_product_code=? AND material_code=?",
        sample, raw);
    saveFullReference();
    var preview = temporaryBoms.preview(item, new TechnicalDataPreviewRequest(month, null, null, product, version(), null, null), ADMIN);
    assertThat(preview.scrapGaps()).singleElement().satisfies(gap -> {
      assertThat(gap.grossWeightG()).isEqualByComparingTo("250");
      if (original.isEmpty()) assertThat(gap.netWeightG()).isNull();
      else assertThat(gap.netWeightG()).isEqualByComparingTo(original);
    });
    var path = preview.scrapGaps().getFirst().hierarchy();
    if (!"100".equals(original)) {
      int initial = version();
      assertThatThrownBy(() -> bomOptions.selectRecovery(product, new TechnicalBomNodeOptions.RecoveryRequest(
          initial, path, raw, null, "铜废料", false), ADMIN)).hasMessageContaining("净重");
      assertThat(version()).isEqualTo(initial);
    }
    bomOptions.selectRecovery(product, new TechnicalBomNodeOptions.RecoveryRequest(
        version(), path, raw, null, "铜废料", false, new BigDecimal("125.5")), ADMIN);
    var saved = boms.read(product, null, ADMIN);
    var node = saved.bom().nodes().stream().filter(n -> path.equals(n.input().hierarchy())).findFirst().orElseThrow();
    if (original.isEmpty()) {
      assertThat(node.input().netWeight()).isNull();
      assertThat(node.scrapChoice().netWeightG()).isEqualByComparingTo("125.5");
    } else {
      assertThat(node.input().netWeight()).isEqualByComparingTo(original);
      assertThat(saved.adoptedNetWeightsG().get(material)).isEqualByComparingTo("125.5");
    }
    assertThat(temporaryBoms.preview(item, new TechnicalDataPreviewRequest(month, null, null, product, version(), null, null), ADMIN)
        .scrapGaps()).isEmpty();
  }

  @Test void recoveryWeightCanBeCorrectedBeforeAndAfterChoosingScrapWithoutChangingSource() throws Exception {
    String raw = material + "-RAW";
    var request = saveKnownRaw(raw, ADMIN);
    int initial = version();
    for (String weight : List.of("-1", "0", "250.01")) {
      assertThatThrownBy(() -> bomOptions.selectRecovery(product, new TechnicalBomNodeOptions.RecoveryRequest(
          initial, "1", raw, null, "铜废料", false, new BigDecimal(weight)), ADMIN)).hasMessageContaining("净重");
      assertThat(version()).isEqualTo(initial);
    }
    bomOptions.selectRecovery(product, new TechnicalBomNodeOptions.RecoveryRequest(
        initial, "1", raw, null, "铜废料", false, new BigDecimal("121.25")), ADMIN);
    var saved = boms.read(product, null, ADMIN).bom().nodes().getFirst();
    assertThat(saved.input().netWeight()).isEqualByComparingTo("100");
    assertThat(saved.scrapChoice().netWeightChange().beforeG()).isEqualByComparingTo("100");
    assertThat(saved.scrapChoice().netWeightChange().afterG()).isEqualByComparingTo("121.25");
    bomOptions.selectRecovery(product, new TechnicalBomNodeOptions.RecoveryRequest(
        version(), "1", raw, null, "铜废料", false, new BigDecimal("125.50")), ADMIN);
    request.setExpectedVersion(version());
    var reopened = boms.save(product,request,ADMIN).bom().nodes().getFirst();
    assertThat(reopened.input().netWeight()).isEqualByComparingTo("100");
    assertThat(reopened.scrapChoice().netWeightChange().beforeG()).isEqualByComparingTo("121.25");
    assertThat(reopened.scrapChoice().netWeightChange().afterG()).isEqualByComparingTo("125.50");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_business_change_log WHERE biz_type='PART_NET_WEIGHT' AND oa_form_item_id=?",Integer.class,item)).isZero();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void missingRecoveryOnKnownRawRequiresOnlyScrapOnBom(boolean chooseByMaterial) throws Exception {
    String raw = material + "-RAW", scrap = material + "-SCRAP";
    var save = saveKnownRaw(raw, ADMIN);
    saveRequiredMaterialFees(true);
    jdbc.update("""
        UPDATE lp_quote_tech_module SET requirement_reason_code='TECHNICAL_BOM_PRICE_FAILED',
        requirement_reason='旧缺重提示；旧废料提示；旧废料提示', module_status='PENDING'
        WHERE product_id=? AND module_type='PRICE'
        """, product);
    var initialIssues = currentSubmission.validate(task, ADMIN.userId(), ADMIN).issues();
    assertThat(initialIssues).anySatisfy(issue -> {
      assertThat(issue.moduleType()).isEqualTo("DRAWING_BOM");
      assertThat(issue.message()).contains(raw, "是否有回收废料");
    }).allSatisfy(issue -> assertThat(issue.message()).doesNotContain("旧缺重", "旧废料", "@TB_"));
    for (int n = 0; n < 2; n++) {
      var result = priceCheck.check(product, ADMIN);
      assertThat(result.issues()).isEmpty();
      assertThat(result.missing()).isZero();
    }
    var current = currentChecks.preview(item,
        new TechnicalDataPreviewRequest(month, null, null, product, version(), null, null), ADMIN);
    assertThat(current.bom().state()).isEqualTo(TechnicalDataPreviewResponse.State.AVAILABLE);
    assertThat(current.technicalReadiness()).isEqualTo(TechnicalDataPreviewResponse.Readiness.INCOMPLETE);
    assertThat(current.modules()).anySatisfy(module -> {
      assertThat(module.type().name()).isEqualTo("DRAWING_BOM");
      assertThat(module.message()).contains(raw, "回收废料").doesNotContain("@TB_", "旧缺重", "财务");
    }).anySatisfy(module -> {
      assertThat(module.type().name()).isEqualTo("PRICE");
      assertThat(module.state().name()).isIn("AVAILABLE","INPUT_COMPLETE");
      assertThat(module.message()).doesNotContain("废料", "旧缺重");
    });
    assertThat(currentSubmission.validate(task, ADMIN.userId(), ADMIN).issues()).isNotEmpty();
    if (chooseByMaterial) {
      jdbc.update("""
          INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,material_spec,
              scrap_code,scrap_unit,scrap_name,scrap_spec,ratio,business_unit_type)
          VALUES(?,'CMS',?,'316L Φ1.4×0.7',?,'千克','废不锈钢316L','Test-Recovery',1,'COMMERCIAL')
          """, month, raw + "-OTHER", scrap);
      int v = version();
      for (String keyword : List.of("SUS316L", "sus 316l", "不锈钢", "Test-Reco", scrap)) {
        assertThat(bomOptions.recoveryOptions(product, "1", v, keyword, ADMIN))
            .as("回收废料查询 %s", keyword).extracting(TechnicalScrapCatalog.Option::materialNo).containsOnlyOnce(scrap);
      }
      assertThatThrownBy(() -> bomOptions.selectRecovery(product,
          new TechnicalBomNodeOptions.RecoveryRequest(v,"1",raw,"invented", null, false), ADMIN))
          .hasMessageContaining("重新选择");
      assertThatThrownBy(() -> bomOptions.selectRecovery(product,
          new TechnicalBomNodeOptions.RecoveryRequest(v,"1",raw+"-OTHER",scrap, null, false), ADMIN))
          .hasMessageContaining("当前用料");
      var choice = new TechnicalBomNodeOptions.RecoveryRequest(v, "1", raw, scrap, null, false);
      bomOptions.selectRecovery(product, choice, ADMIN);
      assertThatThrownBy(() -> bomOptions.selectRecovery(product,choice,ADMIN)).hasMessageContaining("刷新");
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_scrap_effective_ref WHERE material_code=?",
          Integer.class,raw)).isZero();
      save.setExpectedVersion(version());
      var reopened = boms.save(product, save, ADMIN).bom();
      assertThat(reopened.nodes().getFirst().scrapChoice().scrap().materialNo()).isEqualTo(scrap);
      var missingPrice = currentChecks.preview(item,
          new TechnicalDataPreviewRequest(month,null,null,product,version(),null,null), ADMIN);
      assertThat(missingPrice.bom().scrapGaps()).isEmpty();
      assertThat(missingPrice.priceDemands()).anySatisfy(d ->
          assertThat(d.input().materialCode()).isEqualTo(scrap));
    } else {
      jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type) VALUES(?,'FINANCE',?,?,'KG',1,'COMMERCIAL')",month,raw,scrap);
    }
    jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) VALUES('COMMERCIAL',?,?,'铜废料','FIXED',10,'{}','IMPORT',?,?,'TEST',NOW(),'TEST',NOW())",month,scrap,month,"b".repeat(64));
    assertThat(currentSubmission.validate(task, ADMIN.userId(), ADMIN).issues()).isEmpty();
    assertThat(submit.save(task, new TechnicalDataAdminDirectSave.Request(version()), ADMIN).validation().issues()).isEmpty();
    var done = pipeline.execute(new ProductCostingRequest(code, item, month, "confirmed-recovery", true));
    assertThat(done.getPipelineStatus()).as(done.getMessage()).isEqualTo("SUCCESS");
  }

  @Test void manufacturingUsesUploadedNetWeightAndRawQuantityInsteadOfExistingU9ChildQuantity() throws Exception {
    String raw=material+"-RAW",scrap=material+"-SCRAP";var date=YearMonth.parse(month).atDay(1);
    jdbc.update("UPDATE lp_material_master_raw SET shape_attr='制造件',global_seg_3_theoretical_net_weight='999',global_seg_4_material='紫铜T2' WHERE material_code=?",material);
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,main_category_name,shape_attr,global_seg_4_material) VALUES(?,?,'KG','COMMERCIAL',?,1,'15','原材料','采购件','紫铜T2')",raw,raw,code);
    var sources=new OrdinaryCostingTestSources(jdbc,hierarchy);sources.comparisonFixedPrice(raw,"50",date.atTime(12,0));
    jdbc.update("UPDATE lp_price_fixed_item SET unit='KG' WHERE material_code=?",raw);
    jdbc.update("INSERT INTO lp_material_scrap_effective_ref(effective_month,origin,material_code,scrap_code,scrap_unit,ratio,business_unit_type) VALUES(?,'FINANCE',?,?,'KG',1,'COMMERCIAL')",month,raw,scrap);
    jdbc.update("INSERT INTO lp_scrap_price(business_unit_type,price_month,material_code,material_name,price_type,fixed_price,factor_bindings_json,origin_type,rule_source_month,content_hash,created_by,created_at,updated_by,updated_at) VALUES('COMMERCIAL',?,?,'铜废料','FIXED',10,'{}','IMPORT',?,?,'TEST',NOW(),'TEST',NOW())",month,scrap,month,"b".repeat(64));
    jdbc.update("INSERT INTO lp_bom_u9_source(import_batch_id,source_type,imported_at,price_org_code,parent_material_no,child_material_no,child_material_name,stock_unit,bom_purpose,bom_version,child_seq,qty_per_parent,parent_base_qty,effective_from,effective_to,child_type) VALUES(?,'U9',NOW(),'210',?,?,?,'KG','主制造','F001',1,0.8,1,?,'2099-01-01','NORMAL')",code,material,raw,raw,date);
    rollUpPurchase(raw);
    byte[] bytes;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("2")));var out=new ByteArrayOutputStream()) {
      var sheet=book.getSheet(TechnicalBomWorkbook.ENTRY);
      sheet.getRow(1).getCell(7).setCellValue("100");
      var row=sheet.createRow(2);var values=List.of("1.1",raw,raw,"1","紫铜T2","","","250","按图");
      for(int col=0;col<values.size();col++)row.createCell(col).setCellValue(values.get(col));book.write(out);bytes=out.toByteArray();
    }
    var preview=boms.preview(product,"制造BOM.xlsx",bytes,ADMIN);assertThat(preview.issues()).isEmpty();
    var temporary=temporaryPrices.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,preview.rows(),null,null,null,null,null,null,null)),ADMIN);
    assertThat(temporary.demands()).anySatisfy(row->{assertThat(row.input().materialCode()).isEqualTo(raw);assertThat(row.unitPrice()).isEqualByComparingTo("50");});
    assertThat(temporary.demands()).anySatisfy(row->{assertThat(row.input().materialCode()).isEqualTo(scrap);assertThat(row.unitPrice()).isEqualByComparingTo("10");});
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(preview.upload().sha256());request.setExpectedVersion(version());
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    var submitted=submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN);assertThat(submitted.validation().issues()).isEmpty();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-manufacturing-test",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    var calculated=jdbc.queryForList("SELECT gross_weight_g,net_weight_g,cost_price FROM lp_make_part_price_calc_row WHERE parent_material_no=?",material);
    assertThat(calculated).isNotEmpty().allSatisfy(row->{
      assertThat((BigDecimal)row.get("gross_weight_g")).isEqualByComparingTo("250");
      assertThat((BigDecimal)row.get("net_weight_g")).isEqualByComparingTo("100");
      assertThat((BigDecimal)row.get("cost_price")).isEqualByComparingTo("11");
    });
    assertThat(jdbc.queryForObject("SELECT qty_per_parent FROM lp_bom_u9_source WHERE parent_material_no=? AND child_material_no=?",BigDecimal.class,material,raw)).isEqualByComparingTo("0.8");
  }


  @Test void uploadWithOnlyProductModelCostsWithoutInventingAnOaMaterialNumber() throws Exception {
    createFixture(true);
    var preview=boms.preview(product,"无料号BOM.xlsx",upload("4"),ADMIN);assertThat(preview.issues()).isEmpty();
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(preview.upload().sha256());request.setExpectedVersion(version());
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-model-only",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,result.getCostVersionId(),material)).isEqualByComparingTo("8");
    assertThat(jdbc.queryForObject("SELECT material_no FROM oa_form_item WHERE id=?",String.class,item)).isNull();
  }

  @Test void auxiliaryAndSolderInCompleteBomAreCostedExactlyOnce() throws Exception {
    var sources=new OrdinaryCostingTestSources(jdbc,hierarchy);var date=YearMonth.parse(month).atDay(1).atTime(12,0);
    String auxiliary=code+"-AUX",solder=code+"-SOLDER";
    for(String child:List.of(auxiliary,solder)) {
      jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,main_category_name,shape_attr,cost_element) VALUES(?,?,'KG','COMMERCIAL',?,1,?,?,'采购件',?)",child,child,code,child.equals(solder)?"18181001":"18182001",child.equals(solder)?"焊料":"辅料",child.equals(solder)?"主要材料-焊料":"辅助材料");
      sources.comparisonFixedPrice(child,child.equals(solder)?"10":"5",date);jdbc.update("UPDATE lp_price_fixed_item SET unit='KG' WHERE material_code=?",child);
    }
    byte[] bytes;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("4")));var out=new ByteArrayOutputStream()) {
      var sheet=book.getSheet(TechnicalBomWorkbook.ENTRY);
      for(int n=0;n<2;n++) {
        String child=n==0?auxiliary:solder;var row=sheet.createRow(n+2);
        var values=List.of(String.valueOf(n+2),child,child,"1","焊辅料","","",n==0?"200":"300","按图");
        for(int col=0;col<values.size();col++)row.createCell(col).setCellValue(values.get(col));
      }
      book.write(out);bytes=out.toByteArray();
    }
    var preview=boms.preview(product,"含辅料焊料BOM.xlsx",bytes,ADMIN);assertThat(preview.issues()).isEmpty();
    var temporary=temporaryPrices.preview(item,new TechnicalDataPreviewRequest(month,"COMMERCIAL","210",product,version(),null,
        new TechnicalDataPreviewRequest.Inputs(null,preview.rows(),null,null,null,null,null,null,null)),ADMIN);
    for(String child:List.of(auxiliary,solder)) assertThat(temporary.demands()).anySatisfy(row->{
      assertThat(row.input().materialCode()).isEqualTo(child);assertThat(row.unitPrice()).isEqualByComparingTo(child.equals(solder)?"10":"5");
    });
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(preview.upload().sha256());request.setExpectedVersion(version());
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(false);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-auxiliary-solder",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    for(String child:List.of(auxiliary,solder)) {
      assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",Integer.class,result.getCostVersionId(),child)).isEqualTo(1);
      assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,result.getCostVersionId(),child)).isEqualByComparingTo(child.equals(solder)?"3":"1");
    }
    assertThat(trees.getEffectiveBom(code,item).nodes().stream().filter(node->solder.equals(node.materialCode()))).hasSize(1);
  }

  @Test void outsourceUsesExistingPricingWithoutGalleryManufacturingDetails() throws Exception {
    jdbc.update("UPDATE lp_material_master_raw SET shape_attr='委外加工件' WHERE material_code=?",material);
    String raw=code+"-OUT-RAW";
    jdbc.update("INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,import_batch_id,active_flag,main_category_code,shape_attr) VALUES(?,?,'件','COMMERCIAL',?,1,'15','采购件')",raw,raw,code);
    new OrdinaryCostingTestSources(jdbc,hierarchy).comparisonFixedPrice(raw,"3",YearMonth.parse(month).atDay(1).atTime(12,0));
    byte[] bytes;
    try(var book=new XSSFWorkbook(new ByteArrayInputStream(upload("4")));var out=new ByteArrayOutputStream()) {
      book.write(out);
      var incomplete = boms.preview(product,"不完整委外BOM.xlsx",out.toByteArray(),ADMIN);
      var pending = new TechnicalBomSaveRequest();
      pending.setEntryMode("UPLOAD"); pending.setExpectedVersion(version()); pending.setFileSha256(incomplete.upload().sha256());
      assertThat(boms.save(product,pending,ADMIN).bom().nodes().getFirst().pending().kind()).isEqualTo("RAW");
      out.reset();
      var row=book.getSheet(TechnicalBomWorkbook.ENTRY).createRow(2);
      var values=List.of("1.1",raw,raw,"0.5","铜","","","1","按图");
      for(int col=0;col<values.size();col++)row.createCell(col).setCellValue(values.get(col));
      book.write(out);bytes=out.toByteArray();
    }
    var preview=boms.preview(product,"委外BOM.xlsx",bytes,ADMIN);assertThat(preview.issues()).isEmpty();
    var request=new TechnicalBomSaveRequest();request.setEntryMode("UPLOAD");request.setFileSha256(preview.upload().sha256());request.setExpectedVersion(version());
    boms.save(product,request,ADMIN);
    saveRequiredMaterialFees(true);
    assertThat(priceCheck.check(product,ADMIN).issues()).isEmpty();
    assertThat(submit.save(task,new TechnicalDataAdminDirectSave.Request(version()),ADMIN).validation().issues()).isEmpty();
    var result=pipeline.execute(new ProductCostingRequest(code,item,month,"complete-outsourcing",true));
    assertThat(result.getPipelineStatus()).as(result.getMessage()).isEqualTo("SUCCESS");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,result.getCostVersionId(),material)).isEqualByComparingTo("8");
    assertThat(jdbc.queryForObject("SELECT SUM(amount) FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?",BigDecimal.class,result.getCostVersionId(),raw)).isEqualByComparingTo("6");
  }

}
