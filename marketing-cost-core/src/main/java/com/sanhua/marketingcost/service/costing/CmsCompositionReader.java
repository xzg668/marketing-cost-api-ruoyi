package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.*;
import com.sanhua.marketingcost.dto.CostAmountComposition.Source;
import java.math.*;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 核算按业务条件保存当次分项。复核旧技术凭据时仍须逐一核对原记录。 */
@Service
public class CmsCompositionReader {
  private final JdbcTemplate jdbc;
  public CmsCompositionReader(JdbcTemplate jdbc) { this.jdbc = jdbc; }
  CmsCostDetails current(String unit, Collection<Source> sources) {
    return new CmsCostDetails(jdbc, unit, sources);
  }

  public void completeCurrent(List<CostRunCostItemDto> items, String unit) {
    complete(items, unit, current(unit, sources(items)));
  }

  private static List<Source> sources(List<CostRunCostItemDto> items) {
    return items.stream().map(CostRunCostItemDto::getComposition).filter(Objects::nonNull)
        .flatMap(c -> c.sources().stream()).toList();
  }

  public void complete(List<CostRunCostItemDto> items, String unit) {
    complete(items, unit, null);
  }

  private void complete(List<CostRunCostItemDto> items, String unit, CmsCostDetails current) {
    var raw = current == null ? CmsCostDetails.recorded(jdbc, unit, sources(items)) : Map.<String,Map<Long,Map<String,Object>>>of();
    for (var item : items) {
      var composition = item.getComposition(); if (composition == null) continue;
      var details = new ArrayList<>(composition.rows()); var notes = new ArrayList<String>();
      var captured = new ArrayList<Source>();
      for (var source : composition.sources()) {
        if (current != null && CmsCostDetails.supports(source)) {
          var match = current.match(source);
          captured.add(new Source(source.table(), match.rowIds(), source.parentCode(), source.period(),
              source.subjectCode(), source.amountYuan()));
          if (match.issue() != null) {
            notes.add("产品 " + source.parentCode() + " 的 " + source.period() + " 费用" + match.issue()
                + "，本次保留已采用的汇总金额，暂无法列出分项。");
            continue;
          }
          for (var row : match.rows()) {
            details.add(detail(source, row.get("id").toString(), row));
          }
          continue;
        }
        captured.add(source);
        var sourceIds = CmsCostDetails.recordedIds(source.rowIds());
        var rawTotal = BigDecimal.ZERO; boolean complete = !sourceIds.isEmpty();
        if (sourceIds.isEmpty()) notes.add("来源未记录原始明细ID：" + source.parentCode() + " " + source.subjectCode());
        for (Long id : sourceIds) {
          var row = raw.getOrDefault(source.table(), Map.of()).get(id);
          var detail = detail(source, String.valueOf(id), null);
          if (row == null || !Objects.equals(value(row.get("parent_code")), value(source.parentCode()))
              || !Objects.equals(value(row.get("period")), value(source.period()))
              || ("cms_product_subject_cost_raw".equals(source.table()) && row.get("subject_code") != null
                  && !Objects.equals(row.get("subject_code"), source.subjectCode()))) {
            detail.put("note", "原始来源缺失或归属不匹配，不能作为本金额的完整明细"); notes.add("存在缺失或不匹配的原始来源");
            complete = false;
          } else {
            detail = detail(source, String.valueOf(id), row);
            if (row.get("yuan") instanceof BigDecimal amount) rawTotal = rawTotal.add(amount);
            else complete = false;
          }
          details.add(detail);
        }
        if (complete && source.amountYuan() != null && !source.amountYuan().isBlank()
            && rawTotal.setScale(6,RoundingMode.HALF_UP).compareTo(new BigDecimal(source.amountYuan())) != 0)
          notes.add("原始明细合计 " + rawTotal.toPlainString() + " 元与生效来源 " + source.amountYuan()
              + " 元不同，请核对来源汇总口径；采用金额保持原保存值");
      }
      var result = composition.withRows(details, String.join("；", new LinkedHashSet<>(notes)));
      item.setComposition(new CostAmountComposition(result.origin(), result.formula(), result.sourceAmount(),
          result.excludedAmount(), result.note(), captured, result.rows()));
    }
  }
  private static Map<String,String> detail(Source source, String id, Map<String,Object> row) {
    var detail = new LinkedHashMap<String,String>();
    detail.put("sourceTable", value(source.table())); detail.put("sourceId", id);
    detail.put("parentCode", value(source.parentCode())); detail.put("period", value(source.period()));
    detail.put("subjectCode", value(source.subjectCode()));
    if (row == null) return detail;
    detail.put("parentName", value(row.get("parent_name")));
    detail.put("subjectName", value(row.get("subject_name")));
    if (detail.get("subjectCode").isBlank()) detail.put("subjectCode", value(row.get("subject_code")));
    detail.put("originalCent", value(row.get("cents"))); detail.put("amountYuan", value(row.get("yuan")));
    detail.put("path", value(row.get("path"))); detail.put("workshopCode", value(row.get("workshop_code")));
    detail.put("workshopName", value(row.get("workshop_name"))); detail.put("workingHours", value(row.get("working_hours")));
    detail.put("funding", value(row.get("funding"))); detail.put("sourceBatch", value(row.get("import_batch_id")));
    detail.put("sourceRow", value(row.get("row_no"))); detail.put("cmsRowId", value(row.get("source_row_id")));
    return detail;
  }

  private static String value(Object value) { return value == null ? "" : value instanceof BigDecimal d ? d.toPlainString() : value.toString(); }
}
