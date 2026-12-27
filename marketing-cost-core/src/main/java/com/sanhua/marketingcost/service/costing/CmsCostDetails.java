package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.CostAmountComposition.Source;
import java.math.BigDecimal;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;

/** 重导会重新分配主键。当前费用按业务单元、成品、已采用的期间及科目查整组，行号只留作本次凭据。 */
final class CmsCostDetails {
  private static final String SUBJECT = "cms_product_subject_cost_raw";
  private static final String DIRECT = "cms_workshop_labor_raw";
  private static final String PLAN = "cms_plan_cost_raw";
  private static final Map<String, String> SELECT = Map.of(
      PLAN, """
          SELECT id,period,parent_code,parent_name,working_hours,import_batch_id,row_no,
                 '计划工资' AS subject_name,CASE WHEN salary_cost=0 THEN salary_cost END AS yuan
          FROM cms_plan_cost_raw WHERE business_unit_type=? AND
          """,
      SUBJECT, """
          SELECT id,period,parent_code,parent_name,material_price AS cents,material_price_yuan AS yuan,path,
                 second_subject_code AS subject_code,second_subject_name AS subject_name,import_batch_id,row_no,source_row_id
          FROM cms_product_subject_cost_raw WHERE business_unit_type=? AND
          """,
      DIRECT, """
          SELECT id,period,parent_code,parent_name,working_cost_cent AS cents,working_cost_yuan AS yuan,path,
                 last_unit_code AS workshop_code,last_unit_name AS workshop_name,working_hours,funding,
                 import_batch_id,row_no,source_row_id
          FROM cms_workshop_labor_raw WHERE business_unit_type=? AND
          """);

  private record Key(String table, String parent, String period, String subject) {
    static Key of(Source source) {
      return new Key(source.table(), source.parentCode(), source.period(),
          SUBJECT.equals(source.table()) ? source.subjectCode() : null);
    }
  }

  record Match(List<Map<String, Object>> rows, String issue) {
    String rowIds() {
      return String.join(",", rows.stream().map(r -> r.get("id").toString()).toList());
    }
  }

  private final Map<Key, List<Map<String, Object>>> groups = new HashMap<>();

  static boolean supports(Source source) {
    return source.table() != null && SELECT.containsKey(source.table());
  }

  CmsCostDetails(JdbcTemplate jdbc, String unit, Collection<Source> sources) {
    var wanted = new TreeMap<String, Set<Key>>();
    for (var source : sources) {
      if (!supports(source) || source.parentCode() == null || source.period() == null) continue;
      if (SUBJECT.equals(source.table()) && (source.subjectCode() == null || source.subjectCode().isBlank())) continue;
      wanted.computeIfAbsent(source.table(), ignored -> new LinkedHashSet<>()).add(Key.of(source));
    }
    wanted.forEach((table, keys) -> {
      var list = new ArrayList<>(keys);
      for (int i = 0; i < list.size(); i += 128) {
        read(jdbc, unit, table, list.subList(i, Math.min(i + 128, list.size())));
      }
    });
  }

  private void read(JdbcTemplate jdbc, String unit, String table, List<Key> keys) {
    var args = new ArrayList<Object>();
    args.add(unit);
    boolean subject = SUBJECT.equals(table);
    String filter = subject ? "(parent_code=? AND period=? AND second_subject_code=?)" : "(parent_code=? AND period=?)";
    for (var key : keys) {
      args.add(key.parent());
      args.add(key.period());
      if (subject) args.add(key.subject());
    }
    String sql = SELECT.get(table) + "(" + String.join(" OR ", Collections.nCopies(keys.size(), filter))
        + (PLAN.equals(table) ? ") ORDER BY id" : ") ORDER BY source_row_id,id");
    for (var row : jdbc.queryForList(sql, args.toArray())) {
      var key = new Key(table, (String) row.get("parent_code"), (String) row.get("period"),
          subject ? (String) row.get("subject_code") : null);
      var detail = new HashMap<>(row);
      if (!PLAN.equals(table)) {
        detail.put("yuan", row.get("cents") instanceof BigDecimal cents ? CmsCostAmounts.toYuan(cents) : null);
      }
      groups.computeIfAbsent(key, ignored -> new ArrayList<>()).add(detail);
    }
  }

  Match match(Source source) {
    var rows = groups.getOrDefault(Key.of(source), List.of());
    if (rows.isEmpty()) return new Match(List.of(), "明细不全");
    var sum = BigDecimal.ZERO;
    for (var row : rows) {
      if (!(row.get("yuan") instanceof BigDecimal amount)) return new Match(List.of(), "明细缺少金额");
      sum = sum.add(amount);
    }
    if (source.amountYuan() == null || source.amountYuan().isBlank()
        || sum.compareTo(new BigDecimal(source.amountYuan())) != 0) {
      return new Match(List.of(), "明细合计与已采用的金额不符");
    }
    // 计划零工资的生效来源只记录所选月份中最早的一行。选月和审批仍由 CMS 发布流程负责。
    if (PLAN.equals(source.table())) return new Match(List.of(rows.getFirst()), null);
    var recorded = recordedIds(source.rowIds());
    if (!recorded.isEmpty() && recorded.size() != rows.size()) {
      return new Match(List.of(), "明细笔数与已采用的记录不符");
    }
    return new Match(rows, null);
  }

  static Map<String,Map<Long,Map<String,Object>>> recorded(JdbcTemplate jdbc, String unit, List<Source> sources) {
    var wanted = new TreeMap<String,Set<Long>>();
    for (var source : sources) {
      if (supports(source)) wanted.computeIfAbsent(source.table(), ignored -> new TreeSet<>()).addAll(recordedIds(source.rowIds()));
    }
    var raw = new HashMap<String,Map<Long,Map<String,Object>>>();
    wanted.forEach((table, values) -> {
      var byId = new HashMap<Long,Map<String,Object>>(); var all = new ArrayList<>(values);
      for (int start=0; start<all.size(); start+=256) {
        var batch = all.subList(start, Math.min(start+256, all.size()));
        var args = new ArrayList<Object>(); args.add(unit); args.addAll(batch);
        String sql = SELECT.get(table).stripTrailing() + " id IN (" + String.join(",", Collections.nCopies(batch.size(), "?")) + ")";
        for (var row : jdbc.queryForList(sql, args.toArray())) byId.put(((Number)row.get("id")).longValue(), row);
      }
      raw.put(table, byId);
    });
    return raw;
  }

  static List<Long> recordedIds(String value) {
    if (value == null || value.isBlank()) return List.of();
    var result = new LinkedHashSet<Long>();
    for (String entry : value.replace("[", "").replace("]", "").split(",")) {
      String id = entry.trim(); if (id.matches("[0-9]{1,18}")) result.add(Long.parseLong(id));
    }
    return List.copyOf(result);
  }
}
