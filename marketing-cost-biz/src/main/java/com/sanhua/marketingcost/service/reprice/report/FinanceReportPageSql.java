package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.Category;

/** Unfiltered finance reads use prepared per-material indexes. Filtered parts rank only eligible owning forms. */
final class FinanceReportPageSql {
  private FinanceReportPageSql() {}
  private static String eligibleForm(String owner) {
    return """
        EXISTS(SELECT 1 FROM oa_form_item i JOIN oa_form f ON f.id=i.oa_form_id
         WHERE i.id=%1$s.item_id AND BINARY f.oa_no=BINARY %1$s.oa_no AND i.business_unit_type=:unit
           AND f.business_unit_type=:unit AND (%2$s))
        """.formatted(owner,QuoteVisibilityContext.formCondition("f"));
  }
  private static String side(String gen,String side,boolean partsFiltered,boolean exactCode) {
    if(!partsFiltered) return """
        SELECT w.material_code code,m.* FROM lp_fin_report_winner w JOIN lp_fin_report_member m ON m.generation=w.generation
          AND m.role_code=w.role_code AND m.source_id=w.source_id WHERE w.generation=:%s AND w.month_side='%s'
          AND w.category=:category %s
        """.formatted(gen,side,exactCode?"AND w.material_code=:code":"");
    return """
        SELECT ranked.* FROM (
          SELECT f.material_code code,m.*,ROW_NUMBER() OVER(PARTITION BY f.material_code
             ORDER BY m.first_at,m.oa_no,m.item_id,m.version_id,f.part_id,m.source_id) pos
          FROM lp_fin_report_member m JOIN lp_fin_report_fact f ON f.version_id=m.version_id AND f.format_revision=:format
          WHERE m.generation=:%s AND f.category=:category %s %s
            AND (:oa IS NULL OR m.oa_no=:oa) AND (:item IS NULL OR m.item_id=:item) AND %s
        ) ranked WHERE ranked.pos=1
        """.formatted(gen,"B".equals(side)?"AND m.role_code='C'":"",exactCode?"AND f.material_code=:code":"",eligibleForm("m"));
  }

  static String select(Scope s,Category category,boolean count,boolean cursor) {
    boolean filtered=s.oa()!=null || s.item()!=null || QuoteVisibilityContext.restricted();
    boolean partsFiltered=category!=Category.FINISHED && filtered;
    String ctes="WITH b AS ("+side("bg","B",partsFiltered,s.product()!=null)+"), a AS ("
        +side("ag","A",partsFiltered,s.product()!=null)+"), codes AS (SELECT code FROM b UNION SELECT code FROM a) ";
    if(count && (category!=Category.FINISHED || !filtered)) return ctes+"SELECT COUNT(*) FROM codes";
    String where="";
    if(category==Category.FINISHED && filtered) {
      where="""
          AND (:oa IS NULL OR COALESCE(b.oa_no,a.oa_no)=:oa) AND (:item IS NULL OR COALESCE(b.item_id,a.item_id)=:item)
          AND EXISTS(SELECT 1 FROM oa_form_item i JOIN oa_form f ON f.id=i.oa_form_id
            WHERE i.id=COALESCE(b.item_id,a.item_id) AND BINARY f.oa_no=BINARY COALESCE(b.oa_no,a.oa_no)
            AND i.business_unit_type=:unit AND f.business_unit_type=:unit AND (%s))
          """.formatted(QuoteVisibilityContext.formCondition("f"));
    }
    String body=" FROM codes c LEFT JOIN b ON b.code=c.code LEFT JOIN a ON a.code=c.code ";
    if(count) return ctes+"SELECT COUNT(*)"+body+" WHERE 1=1 "+where;
    return ctes+"SELECT c.code,"+columns("b")+","+columns("a")+","+columns("t")+body+"""
        LEFT JOIN lp_fin_report_member t ON t.generation=:ag AND t.role_code='R' AND t.source_id=b.source_id
        WHERE 1=1
        """+where+(cursor?" AND c.code>:cursor":"")+" ORDER BY c.code LIMIT :size"+(cursor?"":" OFFSET :offset");
  }
  private static String columns(String alias) {
    return java.util.stream.Stream.of("source_id","version_id","product_code","oa_no","item_id","first_at","source_state")
        .map(k->alias+"."+k+" "+alias+"_"+k).collect(java.util.stream.Collectors.joining(","));
  }
}
