package com.sanhua.marketingcost.service.pricing.inquiry;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static com.sanhua.marketingcost.service.pricing.inquiry.MonthlyInquiryPriceIntegrationTest.*;

import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.Item;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyQuotationPrices.Purpose;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;

@Tag("integration")
class DrawingPurchaseInquiryIntegrationTest {
  static MonthlyQuotationPrices reader;
  @BeforeAll static void startDrawing() throws Exception {
    MonthlyInquiryPriceIntegrationTest.start();
    db.jdbc.execute("ALTER TABLE lp_settlement_price ADD voided_at DATETIME NULL");
    db.jdbc.execute("ALTER TABLE lp_invoice_import_batch ADD voided_at DATETIME NULL");
    for (var table: List.of("ods_sy_v_mm_material_jt_price_cg05_df","ods_sy_v_mm_material_order_price_cg05_df"))
      db.jdbc.execute("CREATE TABLE IF NOT EXISTS " + table + "(material_code VARCHAR(64),spec VARCHAR(128),unit VARCHAR(32),company_name VARCHAR(128),dt DATE)");
    db.jdbc.execute("CREATE TABLE IF NOT EXISTS lp_price_range_item(material_code VARCHAR(64),spec_model VARCHAR(128),unit VARCHAR(32),business_unit_type VARCHAR(32),org_code VARCHAR(32),range_basis VARCHAR(32))");
    reader = new MonthlyQuotationPrices(prices,new HouseholdMonthlyPriceSource(mock(HouseholdInquiryStorage.class),codec,
        mock(com.sanhua.marketingcost.service.MaterialPricePriorityService.class),mock(com.sanhua.marketingcost.service.financefactor.FinanceFactorPriceReader.class)),new BomSpecificationPriceIdentity(db.jdbc));
  }
  @AfterAll static void stopDrawing() { MonthlyInquiryPriceIntegrationTest.stop(); }
  Item item(String number, String mode) {
    return new Item(ElectronicDrawingSupplyMode.costingCode(mode,number),"210","件",
        ElectronicDrawingSupplyMode.priceSpecification(mode,number),TaxBasis.EXCLUDED,null,NonCuConditions.empty(),
        BigDecimal.ONE,mode.equals("PURCHASE")?Purpose.MATERIAL:Purpose.OUTSOURCE_PROCESS_FEE);
  }
  @Test void oldPriceForRawKilogramsCannotBeUsedAsWholePieces() throws Exception {
    String no=code();
    byte[] rows=fixedRows(fixed(no,"","", "75"));
    try (var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(rows));
        var out=new java.io.ByteArrayOutputStream()) {
      book.getSheetAt(0).getRow(0).createCell(6).setCellValue("计量单位");
      book.getSheetAt(0).getRow(1).createCell(6).setCellValue("千克");
      book.write(out); db.importFile("2026-10",out.toByteArray());
    }
    var part=item(no,"PURCHASE");
    assertThat(reader.read(context(),List.of(part)).values()).doesNotContainKey(part);
  }

  @Test void originalCodeAndRatiosSurviveAdoptionAndModelCannotOverrideThem() throws Exception {
    String no=code();
    ratio(no,"A","甲有限公司","0.8"); ratio(no,"B","乙有限公司","0.2");
    db.importFile("2026-10",fixedRows(fixed(no,"OLD","甲","18"),fixed(no,"OLD","乙","11"),fixed("",no,"","6")));
    var part=item(no,"PURCHASE");
    var batch=reader.read(context(),List.of(part));
    assertThat(batch.problems()).isEmpty();
    var chosen=batch.values().get(part);
    assertThat(reader.probeHousehold(context(),List.of(part)).values().get(part)).isEqualTo(chosen);
    assertThat(chosen.request().materialCode()).isEqualTo(no);
    assertThat(chosen.request().matchesBomMaterialCode(part.materialCode())).isTrue();
    assertThat(chosen.request().matchesBomMaterialCode(item(no,"OUTSOURCE").materialCode())).isFalse();
    assertThat(chosen.candidate().selection().fact().price()).isEqualByComparingTo("18");
    var plan=new MonthlyAdoptionPlan(Map.of(chosen.request(),chosen.candidate().selection()),
        List.of(new MonthlyAdoptionPlan.Use("ROOT/P",chosen.request(),BigDecimal.ONE)),Set.of());
    var saved=prices.adopt(context(),plan).plan().selections().get(chosen.request());
    assertThat(reader.read(context(),List.of(part)).values().get(part).candidate().selection()).isEqualTo(saved);
  }
  @Test void exactLegacyModelRemainsASeparateAdoptablePriceFromProcessingFeeAndOtherModel() throws Exception {
    String no=code();
    db.importFile("2026-10",fixedRows(fixed("",no,"","16"),fixed("",no+"-B","","80")));
    var part=item(no,"PURCHASE"); var fee=item(no,"OUTSOURCE");
    var batch=reader.read(context(),List.of(part,fee));
    assertThat(batch.values()).containsKey(part).doesNotContainKey(fee);
    var chosen=batch.values().get(part);
    assertThat(chosen.request().family().specificationOnly()).isTrue();
    assertThat(chosen.request().family().specification()).isEqualTo(no);
    assertThat(chosen.request().matchesBomMaterialCode(part.materialCode())).isTrue();
    assertThat(chosen.request().matchesBomMaterialCode(item(no+"-B","PURCHASE").materialCode())).isFalse();
    assertThat(chosen.request().matchesBomMaterialCode(fee.materialCode())).isFalse();
    assertThat(chosen.candidate().selection().fact().price()).isEqualByComparingTo("16");
    var plan=new MonthlyAdoptionPlan(Map.of(chosen.request(),chosen.candidate().selection()),
        List.of(new MonthlyAdoptionPlan.Use("ROOT/P",chosen.request(),BigDecimal.ONE)),Set.of());
    assertThat(prices.adopt(context(),plan).plan().selections().get(chosen.request()).monthlyPriceId()).isPositive();
  }
}
