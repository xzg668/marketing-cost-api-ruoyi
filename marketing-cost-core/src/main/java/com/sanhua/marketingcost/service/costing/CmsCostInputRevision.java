package com.sanhua.marketingcost.service.costing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.CostAmountComposition.Source;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec;
import java.math.BigDecimal;
import java.util.Comparator;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;

/** 只比较本款采用的 CMS 业务内容。原始行号用于核对明细笔数，不参与跨次重导的比较。 */
public final class CmsCostInputRevision {
  private static final ObjectMapper JSON = new ObjectMapper();

  private CmsCostInputRevision() {}

  private record Adopted(String type, String name, int defaultFlag, Source source) {}
  private record Detail(String path, BigDecimal amount) {}
  private record Basis(String type, String name, int defaultFlag, String table, String product,
      String period, String subject, String amount, String issue, List<Detail> details) {}

  public static String read(JdbcTemplate jdbc, String unit, int year, String month,
      String wageCode, String auxiliaryCode) {
    var adopted = jdbc.query("""
        SELECT source_type,subject_name,default_flag,source_table,source_row_ids,
               parent_code,period,subject_code,amount_yuan
        FROM cms_cost_source_effective
        WHERE business_unit_type=? AND cost_year=? AND
          ((parent_code=? AND source_type IN ('SALARY_DIRECT','SALARY_INDIRECT'))
           OR (parent_code=? AND source_type='AUX_SUBJECT' AND period<=?
               AND (subject_name IS NULL OR TRIM(subject_name)<>'包装辅料')))
        ORDER BY source_type,subject_code
        """, (rs, i) -> new Adopted(rs.getString("source_type"), rs.getString("subject_name"),
        rs.getInt("default_flag"), new Source(rs.getString("source_table"), rs.getString("source_row_ids"),
        rs.getString("parent_code"), rs.getString("period"), rs.getString("subject_code"),
        rs.getString("amount_yuan"))), unit, year, wageCode, auxiliaryCode, month);
    if (adopted.isEmpty()) return "";
    var details = new CmsCostDetails(jdbc, unit, adopted.stream().map(Adopted::source).toList());
    var inputs = adopted.stream().map(row -> basis(row, details)).toList();
    try {
      return MonthlyPriceDocumentCodec.sha256(JSON.writeValueAsString(inputs));
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("无法核对 CMS 工资和辅料来源", failure);
    }
  }

  private static Basis basis(Adopted row, CmsCostDetails details) {
    var source = row.source();
    var match = CmsCostDetails.supports(source)
        ? details.match(source) : new CmsCostDetails.Match(List.of(), null);
    // 同额时，费用分摊到不同路径仍会影响改外购、委外和烧结基座扣减。保留重复行。
    var lines = match.rows().stream()
        .map(r -> new Detail((String) r.get("path"), (BigDecimal) r.get("yuan")))
        .sorted(Comparator.comparing(Detail::path, Comparator.nullsFirst(String::compareTo))
            .thenComparing(Detail::amount))
        .toList();
    return new Basis(row.type(), row.name(), row.defaultFlag(), source.table(), source.parentCode(),
        source.period(), source.subjectCode(), source.amountYuan(), match.issue(), lines);
  }
}
