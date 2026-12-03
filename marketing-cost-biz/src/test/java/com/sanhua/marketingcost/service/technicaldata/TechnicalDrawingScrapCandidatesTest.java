package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.testcontainers.containers.MySQLContainer;

@Tag("integration")
class TechnicalDrawingScrapCandidatesTest {
  @Test void offersConfirmedChoicesOnlyForTheOrganizationAndMaterialGrade() {
    try (var db = new MySQLContainer<>("mysql:8.0.36")) {
      db.start();
      var jdbc = new JdbcTemplate(new DriverManagerDataSource(db.getJdbcUrl(), db.getUsername(), db.getPassword()));
      jdbc.execute("""
          CREATE TABLE lp_material_scrap_ref(id BIGINT AUTO_INCREMENT PRIMARY KEY, business_unit_type VARCHAR(32),
          material_name VARCHAR(128), material_spec VARCHAR(255), scrap_code VARCHAR(64), scrap_name VARCHAR(128), scrap_unit VARCHAR(64))
          """);
      String insert = "INSERT INTO lp_material_scrap_ref (business_unit_type,material_name,material_spec,scrap_code,scrap_name,scrap_unit) VALUES (?, '不锈钢带', ?, ?, '钢屑','kg')";
      jdbc.update(insert,"COMMERCIAL","SUS301-CSP EH t0.15","S-EXACT");
      jdbc.update(insert,"COMMERCIAL","SUS301,H,t0.15×21","S-SAME");
      jdbc.update(insert,"COMMERCIAL","SUS 301 H t0.1×54","S-SAME");
      jdbc.update(insert,"COMMERCIAL","SUS301L H t0.15","WRONG");
      jdbc.update(insert,"COMMERCIAL","SUS3010 H t0.15","WRONG");
      jdbc.update(insert,"COMMERCIAL","SUS304 H t0.15","WRONG");
      jdbc.update(insert,"COMMERCIAL","SUS304 H t0.15","SUS301");
      jdbc.update(insert,"HOUSEHOLD","SUS301-CSP EH t0.15","WRONG");
      var matching = new TechnicalDrawingScrapCandidates(jdbc);
      var result = matching.find("COMMERCIAL","ＳＵＳ３０１－ＣＳＰ ＥＨ ｔ０．１５");
      assertThat(result).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo)
          .isEqualTo(List.of("S-EXACT","S-SAME"));
      assertThat(result.get(0).exactSpecification()).isTrue();
      assertThat(result.get(1).matchedSpecification()).isEqualTo("SUS301,H,t0.15×21");
      assertThat(matching.find("COMMERCIAL","0.15")).isEmpty();
      assertThat(matching.find("COMMERCIAL","SUS316")).isEmpty();
      assertThat(matching.find("HOUSEHOLD","SUS301")).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo).containsExactly("WRONG");
      assertThat(matching.find(null,"SUS301")).isEmpty();
    }
  }
}
