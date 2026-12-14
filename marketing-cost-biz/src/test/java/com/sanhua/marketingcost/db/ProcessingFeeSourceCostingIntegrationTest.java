package com.sanhua.marketingcost.db;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.service.QuoteCostRunWorkbenchService;
import com.sanhua.marketingcost.service.QuotePriceTypeRecognitionService;
import com.sanhua.marketingcost.service.pricing.MaterialSpecialPriceConfiguration;
import com.sanhua.marketingcost.service.pricing.QuoteProcessingFeeChoice;
import com.sanhua.marketingcost.service.pricing.inquiry.InquiryPriceService;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;

@Tag("integration")
class ProcessingFeeSourceCostingIntegrationTest extends MonthlyRepriceCostingFixture {
  private static final String UPPER = "2012300161201";
  private static final String LOWER = "2012300161081";
  private static final String RAW = "201230009";
  @Autowired MaterialSpecialPriceConfiguration rules;
  @Autowired QuoteCostRunWorkbenchService workbench;
  @Autowired QuotePriceTypeRecognitionService recognition;
  @Autowired QuoteProcessingFeeChoice choices;
  @Autowired InquiryPriceService inquiries;

  @Test void financeConfirmationRecalculatesOnlyUpperProcessingFeeAndPreservesSavedExcel() throws Exception {
    new org.springframework.jdbc.datasource.init.ResourceDatabasePopulator(
        new org.springframework.core.io.ClassPathResource("db/V409__finance_direct_wage.sql"),
        new org.springframework.core.io.ClassPathResource("db/V410__finance_direct_wage_override.sql"),
        new org.springframework.core.io.ClassPathResource("db/V412__finance_direct_wage_successor_period.sql"))
        .execute(jdbc.getDataSource());
    unit = materialOrg = "COMMERCIAL";
    priceOrg = "210";
    String month = CostPricingPeriodUtils.currentPricingMonth();
    var date = YearMonth.parse(month).atDay(1).atTime(12, 0);
    repriceProperties.setGoLiveMonths(Map.of(unit, month));
    String product = "FEE-" + UUID.randomUUID().toString().substring(0, 6);
    jdbc.update("INSERT INTO oa_form(oa_no,business_unit_type,copper_price,customer) VALUES(?,'COMMERCIAL',90000,'费用验收')", product);
    long form = jdbc.queryForObject("SELECT id FROM oa_form WHERE oa_no=?", Long.class, product);
    jdbc.update("INSERT INTO oa_form_item(oa_form_id,material_no,product_name,business_unit_type) VALUES(?,?,'电磁阀阀体','COMMERCIAL')",
        form, product);
    long item = jdbc.queryForObject("SELECT id FROM oa_form_item WHERE oa_form_id=?", Long.class, form);
    jdbc.update("INSERT IGNORE INTO lp_product_property_rule(business_unit_type,property_year,product_attr,uplift_rate) VALUES('COMMERCIAL',?,'标准品',0)", date.getYear());
    ordinarySources(product, RAW, form, date);
    // 新版核算还核对属性、CMS 辅料和焊料。独立焊料行不改变两层委外及其原料用量。
    jdbc.update("""
        INSERT INTO lp_product_property(business_unit_type,property_year,product_code,product_attr,business_division)
        VALUES('COMMERCIAL',?,?,'标准品',?)
        """, date.getYear(), product, "MPP12-" + product);
    jdbc.update("""
        INSERT INTO cms_product_subject_cost_raw(import_batch_id,row_no,period,parent_code,source_row_id,
            second_subject_code,material_price,material_price_yuan,business_unit_type)
        VALUES(1,2,?,?,?,'0201',100,1,'COMMERCIAL')
        """, month, product, product + "-AUX");
    jdbc.update("""
        INSERT INTO cms_cost_source_effective(cost_year,source_type,parent_code,period,subject_code,subject_name,
            source_table,source_row_ids,amount_yuan,business_unit_type)
        SELECT ?,'AUX_SUBJECT',?,?,'0201','工艺辅料','cms_product_subject_cost_raw',id,1,'COMMERCIAL'
        FROM cms_product_subject_cost_raw WHERE source_row_id=?
        """, date.getYear(), product, month, product + "-AUX");
    String solder = product + "-SOLDER";
    comparisonAdditionalPart(product, RAW, solder, "0.01", date);
    comparisonFixedPrice(solder, "2", date);
    jdbc.update("UPDATE lp_material_master_raw SET main_category_code='181811432',unit='千克' WHERE material_code=?", solder);
    jdbc.update("UPDATE lp_price_fixed_item SET unit='千克' WHERE material_code=?", solder);
    comparisonFixedPrice(RAW, "5.6735", date);
    comparisonFixedPrice(LOWER, "2.5", date);
    comparisonFixedPrice(UPPER, "2.1681", date);
    jdbc.update("UPDATE lp_price_fixed_item SET pricing_month='',spec_model='阀座电镀',remark=? WHERE material_code=?",
        "固定价GDJGCG05" + date.minusMonths(8).format(DateTimeFormatter.BASIC_ISO_DATE) + "0006", UPPER);
    jdbc.execute("""
        CREATE TABLE IF NOT EXISTS ods_sy_v_mm_material_order_price_cg05_df(
          id BIGINT AUTO_INCREMENT PRIMARY KEY, company_name VARCHAR(128), material_code VARCHAR(64),
          spec VARCHAR(128), supply_code VARCHAR(32), supply_name VARCHAR(128), unit VARCHAR(32),
          price DECIMAL(24,8), eff_date VARCHAR(16), exp_date VARCHAR(16), source VARCHAR(128), dt VARCHAR(16))
        """);
    jdbc.update("""
        INSERT INTO ods_sy_v_mm_material_order_price_cg05_df
          (company_name,material_code,spec,supply_code,supply_name,unit,price,source,dt)
        VALUES('浙江三花商用制冷有限公司',?,'阀座电镀','MRP11-S1','电镀厂','件',13.2743,?,?)
        """, UPPER, "订单价格审批单-DDJGCG05" + date.minusMonths(2).format(DateTimeFormatter.BASIC_ISO_DATE) + "0006",
        date.toLocalDate().toString());
    nestFees(product);
    var auth = new UsernamePasswordAuthenticationToken("finance", null, List.of(new SimpleGrantedAuthority("ROLE_ADMIN")));
    auth.setDetails(Map.of("businessUnitType",unit,"userId",1L));
    SecurityContextHolder.getContext().setAuthentication(auth);
    try {
      buildOriginalFixture(form, item, product, month, date, RAW, Map.of(solder, "千克"));
      var request = new ProductCostingRequest(product,item,null,"processing-fee-acceptance",false);
      jdbc.update("UPDATE lp_price_fixed_item SET effective_to=? WHERE material_code=?",
          date.toLocalDate().minusDays(1), UPPER);
      var first = pipeline.execute(request);
      assertThat(first.getPipelineStatus()).as(first.getMessage()).isEqualTo("SUCCESS");
      long before = first.getCostVersionId();
      assertFees(before, "13.2743");
      jdbc.update("UPDATE lp_price_fixed_item SET effective_to=? WHERE material_code=?",
          date.toLocalDate().plusMonths(3), UPPER);

      var blocked = pipeline.execute(request);
      assertThat(blocked.getPipelineStatus()).as(blocked.getMessage()).isEqualTo("BLOCKED");
      assertThat(blocked.getErrorCode()).isEqualTo("OUTSOURCE_FEE_CONFIRMATION_REQUIRED");
      assertThat(blocked.getCostVersionId()).isNull();
      assertThat(pipeline.prepare(request).getPipelineStatus()).isNotEqualTo("READY");
      assertFees(before, "13.2743");

      var current = recognition.getRecognition(product, item, month).getRows().stream()
          .filter(row -> UPPER.equals(row.getMaterialCode())).findFirst().orElseThrow();
      assertThat(current.getProcessingFeeReview()).isNull();
      var preview = recognition.getRecognitionWithProcessingFeeReview(product, item, month).getRows().stream()
          .filter(row -> UPPER.equals(row.getMaterialCode())).findFirst().orElseThrow();
      assertThat(preview.getNestedOutsourceProcessingFee()).isTrue();
      assertThat(preview.getProcessingFeeReview().options()).hasSize(2);
      assertThat(preview.getProcessingFeeReview().confirmedType()).isNull();
      assertThat(preview.getProcessingFeeReview().requiresConfirmation()).isTrue();
      assertThat(preview.getProcessingFeeUnitPrice()).isNull();
      var browser = System.getProperty("processing.fee.browser");
      if (browser == null) {
        rules.save(null, new MaterialSpecialPriceConfiguration.Input(UPPER,"阀座","阀座电镀","",priceOrg,
            "FIXED","LATEST_VALID",true,null,null,"OUTSOURCE_PROCESS_FEE"),"finance");
      } else {
        verifyBrowser(browser,product,item,month);
      }
      var second = pipeline.execute(request);
      assertThat(second.getPipelineStatus()).as(second.getMessage()).isEqualTo("SUCCESS");
      assertThat(second.getCostVersionId()).isNotEqualTo(before);
      long after = second.getCostVersionId();
      assertFees(after, "2.1681");
      assertFees(before, "13.2743");
      assertThat(pipeline.execute(request).getCostVersionId()).isEqualTo(after);
      verifyExcel(product,item,before,"13.2743");
      verifyExcel(product,item,after,"2.1681");

      // 原询价单位与 BOM 不同，按料号直接取价；下层工序和原料保持各自来源。
      inquiries.publish(unit, month, "tester", UUID.randomUUID().toString(), "询价.xlsx", fixedInquiry());
      var screen = recognition.getRecognitionWithProcessingFeeReview(product, item, month);
      var review = screen.getRows().stream().filter(row -> UPPER.equals(row.getMaterialCode()))
          .findFirst().orElseThrow().getProcessingFeeReview();
      assertThat(review.options()).extracting("type").containsExactlyInAnyOrder("FIXED", "ORDER", "INQUIRY_FIXED");
      var option = review.options().stream().filter(o -> "INQUIRY_FIXED".equals(o.type())).findFirst().orElseThrow();
      assertThat(option.inquiryRuleId()).isPositive();
      assertThat(option.unitPrice()).isEqualByComparingTo("2.23");
      var selection = new QuoteProcessingFeeChoice.Selection(month, screen.getBomBuildBatchId(),
          UPPER, priceOrg, review.policyVersion(), option.inquiryRuleId());
      assertThatThrownBy(() -> choices.select(product, item, new QuoteProcessingFeeChoice.Selection(month,
          screen.getBomBuildBatchId(), LOWER, priceOrg, review.policyVersion(), option.inquiryRuleId()), "sales"))
          .hasMessageContaining("固定询价");
      assertThatThrownBy(() -> choices.select(product, item, new QuoteProcessingFeeChoice.Selection(month,
          "OLD", UPPER, priceOrg, review.policyVersion(), option.inquiryRuleId()), "sales"))
          .hasMessageContaining("报价物料已变化");
      choices.select(product, item, selection, "sales");
      assertThatThrownBy(() -> choices.select(product, item, selection, "sales")).hasMessageContaining("来源已变化");
      var third = pipeline.execute(request);
      assertThat(third.getPipelineStatus()).as(third.getMessage()).isEqualTo("SUCCESS");
      long chosen = third.getCostVersionId();
      assertThat(chosen).isNotIn(after, before);
      assertFees(chosen, "2.23");
      assertThat(pipeline.execute(request).getCostVersionId()).isEqualTo(chosen);
      verifyExcel(product, item, chosen, "2.23");
      verifyExcel(product, item, after, "2.1681");
      verifyExcel(product, item, before, "13.2743");
    } finally {
      SecurityContextHolder.clearContext();
    }
  }

  private byte[] fixedInquiry() throws Exception {
    try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
      var sheet = book.createSheet("询价");
      for (var values : List.of(
          List.of("料号","规格型号","供方名称","价格类型","批量价总价（元）","不含税价格","计量单位"),
          List.of(UPPER,"55CrSi","","固定价","2.23","2.23","千克"))) {
        var row = sheet.createRow(sheet.getPhysicalNumberOfRows());
        for (int i = 0; i < values.size(); i++) row.createCell(i).setCellValue(values.get(i));
      }
      book.write(bytes);
      return bytes.toByteArray();
    }
  }

  private void verifyBrowser(String script,String product,long item,String month) throws Exception {
    String user = "fee_" + UUID.randomUUID().toString().substring(0,8);
    String password = UUID.randomUUID().toString();
    String encoded = new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode(password);
    jdbc.update("""
        INSERT INTO sys_user(user_name,nick_name,password,business_unit_type,status,del_flag,
          create_by,create_time,update_by,update_time) VALUES(?,'委外核算测试',?,'COMMERCIAL','0','0','TEST',NOW(),'TEST',NOW())
        """,user,encoded);
    jdbc.update("INSERT INTO sys_user_role(user_id,role_id) SELECT user_id,1 FROM sys_user WHERE user_name=?",user);
    var fixture = Map.of("database",MYSQL.getJdbcUrl(),"databaseUser",MYSQL.getUsername(),
        "databasePassword",MYSQL.getPassword(),"product",product,"item",item,"month",month,
        "user",user,"password",password);
    var process = new ProcessBuilder(System.getProperty("processing.fee.python","python3"),script)
        .redirectErrorStream(true).redirectOutput(java.io.File.createTempFile("fee-browser-", ".log"))
        .start();
    try (var stdin = process.getOutputStream()) {
      new com.fasterxml.jackson.databind.ObjectMapper().writeValue(stdin,fixture);
    }
    try {
      assertThat(process.waitFor(95,java.util.concurrent.TimeUnit.SECONDS)).as("隔离浏览器超时").isTrue();
      assertThat(process.exitValue()).as("隔离浏览器失败，详情见验证目录").isZero();
    } finally {
      if (process.isAlive()) process.destroy();
    }
  }

  private void nestFees(String product) {
    var leaf = rawHierarchy.selectOne(Wrappers.<BomRawHierarchy>lambdaQuery()
        .eq(BomRawHierarchy::getBuildBatchId,product).eq(BomRawHierarchy::getMaterialCode,RAW));
    String parent = product;
    String path = "/" + product + "/";
    int level = 0;
    for (String code : List.of(UPPER, "FEE-WRAPPER", LOWER)) {
      String shape = "FEE-WRAPPER".equals(code) ? "制造件" : "委外加工件";
      jdbc.update("""
          INSERT INTO lp_material_master_raw(material_code,material_name,unit,organization_code,
            import_batch_id,active_flag,main_category_code,shape_attr)
          VALUES(?,?,'件','COMMERCIAL',?,1,'15',?)
          """,code,code,product,shape);
      var node = new BomRawHierarchy();
      org.springframework.beans.BeanUtils.copyProperties(leaf,node);
      node.setId(null);
      node.setMaterialCode(code);
      node.setMaterialName(code);
      node.setShapeAttr(shape);
      node.setParentCode(parent);
      node.setPath(path + code + "/");
      node.setLevel(++level);
      node.setIsLeaf(0);
      node.setQtyPerParent(BigDecimal.ONE);
      node.setQtyPerTop(BigDecimal.ONE);
      node.setSourceLineKey("FEE-" + code);
      rawHierarchy.insert(node);
      parent = code;
      path = node.getPath();
    }
    leaf.setParentCode(parent);
    leaf.setPath(path + RAW + "/");
    leaf.setLevel(++level);
    leaf.setQtyPerParent(BigDecimal.ONE);
    leaf.setQtyPerTop(BigDecimal.ONE);
    rawHierarchy.updateById(leaf);
  }

  private void assertFees(long version, String expectedUpper) {
    for (var entry : Map.of(UPPER, expectedUpper, LOWER, "2.5", RAW, "5.6735").entrySet()) {
      var amounts = jdbc.queryForList("""
          SELECT amount FROM lp_cost_run_part_item WHERE cost_run_version_id=? AND part_code=?
          """,BigDecimal.class,version,entry.getKey());
      assertThat(amounts).hasSize(1);
      assertThat(amounts.getFirst()).isEqualByComparingTo(entry.getValue());
    }
  }

  private void verifyExcel(String product,long item,long version,String expected) throws Exception {
    var bytes = new ByteArrayOutputStream();
    workbench.exportVersion(product,item,version,bytes);
    try (var book = new XSSFWorkbook(new ByteArrayInputStream(bytes.toByteArray()))) {
      for (var sheet : book) for (var row : sheet) {
        if (row.getCell(0) == null || !UPPER.equals(row.getCell(0).toString())) continue;
        for (var cell : row) if (cell.getCellType() == org.apache.poi.ss.usermodel.CellType.NUMERIC
            && BigDecimal.valueOf(cell.getNumericCellValue()).compareTo(new BigDecimal(expected)) == 0) return;
      }
      throw new AssertionError("Excel 没有保存预计的委外加工费 " + expected);
    }
  }
}
