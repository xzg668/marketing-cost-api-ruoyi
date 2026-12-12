package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import com.sanhua.marketingcost.mapper.bom.BomMapperTestBase;

@Tag("integration")
class TechnicalDrawingScrapCandidatesTest extends BomMapperTestBase {
  private final JdbcTemplate jdbc = new JdbcTemplate(
      new DriverManagerDataSource(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword()));
  private final TechnicalDrawingScrapCandidates matching = new TechnicalDrawingScrapCandidates(jdbc);

  private void add(String unit, String raw, String month, String origin, String spec, String scrap) {
    jdbc.update("""
        INSERT INTO lp_material_scrap_effective_ref
          (business_unit_type,material_code,effective_month,origin,material_spec,scrap_code,scrap_name,scrap_unit)
        VALUES (?,?,?,?,?,?,'钢屑','kg')
        """, unit, raw, month, origin, spec, scrap);
  }

  @org.junit.jupiter.api.AfterEach void clearOwnMappings() {
    jdbc.update("""
        DELETE FROM lp_material_scrap_effective_ref WHERE effective_month IN ('2001-12','2002-02')
          AND material_code IN ('GRADE-1','GRADE-2','GRADE-3','GRADE-4','GRADE-5','GRADE-6','GRADE-7')
        """);
  }

  @Test void offersConfirmedChoicesOnlyForTheOrganizationAndMaterialGrade() {
    add("COMMERCIAL","GRADE-1","2001-12","FINANCE","SUS301-CSP EH t0.15","S-EXACT");
    add("COMMERCIAL","GRADE-2","2001-12","FINANCE","SUS301,H,t0.15×21","S-SAME");
    add("COMMERCIAL","GRADE-3","2001-12","FINANCE","SUS 301 H t0.1×54","S-SAME");
    add("COMMERCIAL","GRADE-4","2001-12","FINANCE","SUS301L H t0.15","WRONG");
    add("COMMERCIAL","GRADE-5","2001-12","FINANCE","SUS3010 H t0.15","WRONG");
    add("COMMERCIAL","GRADE-6","2001-12","FINANCE","SUS304 H t0.15","SUS301");
    add("HOUSEHOLD","GRADE-1","2001-12","FINANCE","SUS301-CSP EH t0.15","HOUSE");
    var result = matching.find("COMMERCIAL","2001-12","ＳＵＳ３０１－ＣＳＰ ＥＨ ｔ０．１５");
    assertThat(result).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo).containsExactly("S-EXACT","S-SAME");
    assertThat(result.getFirst().exactSpecification()).isTrue();
    assertThat(result.get(1).matchedSpecification()).isEqualTo("SUS301,H,t0.15×21");
    assertThat(matching.find("COMMERCIAL","2001-12","0.15")).isEmpty();
    assertThat(matching.find("COMMERCIAL","2001-12","SUS316")).isEmpty();
    assertThat(matching.find("HOUSEHOLD","2001-12","SUS301")).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo).containsExactly("HOUSE");
    assertThat(matching.find(null,"2001-12","SUS301")).isEmpty();
  }

  @Test void reopenedTaskKeepsItsPeriodThenUsesCmsFromTheSuccessorMonth() {
    add("COMMERCIAL","GRADE-7","2001-12","FINANCE","HQA1988 t0.1","DEC");
    add("COMMERCIAL","GRADE-7","2002-02","CMS","HQA1988 t0.1","FEB");
    assertThat(matching.find("COMMERCIAL","2001-12","HQA1988")).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo).containsExactly("DEC");
    assertThat(matching.find("COMMERCIAL","2002-01","HQA1988")).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo).containsExactly("DEC");
    assertThat(matching.find("COMMERCIAL","2002-02","HQA1988")).extracting(TechnicalDrawingScrapCandidates.Candidate::materialNo).containsExactly("FEB");
    assertThat(matching.find("COMMERCIAL","2001-11","HQA1988")).isEmpty();
  }
}
