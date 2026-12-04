package com.sanhua.marketingcost.service.reprice.report;

import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.QuoteCostRunVersion;
import com.sanhua.marketingcost.entity.QuoteEffectiveBomNode;
import com.sanhua.marketingcost.service.costing.MonthlyCostVersionService.Stored;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonInputs.Loaded;
import java.time.LocalDateTime;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.*;

@Testcontainers
class FinanceBaseArchiveIntegrationTest {
  @Container static final MySQLContainer<?> mysql=new MySQLContainer<>(System.getProperty("mpp.mysql.image","mysql:8.0.36"));
  @Test void firstSchemeCanBeMoreExpensiveThanTheDefaultAndMissingFirstCopperStaysBlank() {
    var db=new JdbcTemplate(new DriverManagerDataSource(mysql.getJdbcUrl(),mysql.getUsername(),mysql.getPassword()));
    db.execute("CREATE TABLE lp_factor_upload_batch(id BIGINT,import_type VARCHAR(32),business_unit_type VARCHAR(32),price_org_code VARCHAR(12),price_month VARCHAR(7),published_at DATETIME,voided_at DATETIME,default_scheme_code VARCHAR(32))");
    db.execute("CREATE TABLE lp_factor_row_ref(factor_upload_batch_id BIGINT,factor_identity_id BIGINT,source_column_number INT,source_cell_ref VARCHAR(12),scheme_code VARCHAR(32),condition_code VARCHAR(32),price DECIMAL(20,8),unit VARCHAR(20))");
    db.execute("CREATE TABLE lp_factor_identity(id BIGINT,canonical_factor_key VARCHAR(64))");
    db.update("INSERT INTO lp_factor_identity VALUES(1,'AVG|1#CU'),(2,'AVG|1#ZN')");
    db.update("INSERT INTO lp_factor_upload_batch VALUES(101,'FINANCE_BASE','COMMERCIAL','210','2026-11','2026-11-01',NULL,'CHEAP')");
    db.update("INSERT INTO lp_factor_row_ref VALUES(101,2,6,'F5','FIRST','GENERAL',20,'CNY/KG'),(101,1,6,'F4','FIRST','GENERAL',105000,'CNY/TON'),(101,1,7,'G4','CHEAP','GENERAL',70,'CNY/KG')");
    var v=new QuoteCostRunVersion();v.setId(1L);v.setBusinessUnitType("COMMERCIAL");v.setPricingMonth("2026-11");
    v.setTrialFinishedAt(LocalDateTime.parse("2026-11-05T09:00:00"));v.setFinanceCuPrice(new java.math.BigDecimal("999"));
    var root=new QuoteEffectiveBomNode();root.setPriceOrgCode("210");
    var loaded=new Loaded(new Stored(v,null,List.of(),List.of()),null,Map.of(),List.of(root),List.of(),Map.of());
    var query=new FinanceBaseArchive(db,new ObjectMapper());
    var price=query.read(List.of(loaded)).get(1L);
    assertThat(price.cell()).isEqualTo("F4");assertThat(price.pricePerKg()).isEqualByComparingTo("105");
    db.update("DELETE FROM lp_factor_row_ref WHERE source_cell_ref='F4'");
    assertThat(query.read(List.of(loaded))).isEmpty();
  }
}
