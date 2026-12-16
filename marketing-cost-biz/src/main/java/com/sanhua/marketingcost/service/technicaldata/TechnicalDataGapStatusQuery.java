package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 当前补录缺口的只读视图。原核算检查、冻结版本和历史价格结果均不改写。 */
@Service
public class TechnicalDataGapStatusQuery {
  public record Status(long taskId, long oaFormItemId, String accountingMonth, String status,
      List<String> requiredModules, List<String> pendingModules,
      List<String> resolvedPriceGapKeys, Integer remainingPriceGapCount, String pendingAction) {}

  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyAcceptance supplyAcceptance;

  private final TechnicalModuleAcceptance approval;

  public TechnicalDataGapStatusQuery(JdbcTemplate jdbc, ObjectMapper json, TechnicalModuleAcceptance approval) {
    this.approval = approval;
    this.jdbc = jdbc;
    this.json = json;
  }

  @Transactional(readOnly = true)
  public List<Status> forForm(long formId, Long itemId, String month) {
    var rows = jdbc.queryForList("""
        SELECT t.id task_id,t.oa_form_item_id,%1$s AS accounting_month,t.applicable_org_code,
          t.task_status,p.product_status,m.module_type,m.module_status,v.version_status,
          r.todo_status,r.return_reason,s.submission_status,
          COALESCE(s.source_form_version,0)=COALESCE(d.source_version,0) current_form,
          CASE WHEN m.module_type='MANUFACTURING' AND JSON_LENGTH(JSON_EXTRACT(v.manufacturing_json,'$.supplies'))>0
            THEN COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(v.manufacturing_json,'$.evidence.drawingSourceVersionId')) AS UNSIGNED),0) END drawing_supply_id,
          (t.source_system='QUOTE_ADMIN_DIRECT' AND t.task_status IN ('SUBMITTED','IN_PROGRESS','PENDING') AND t.assignee_user_id>0
            AND t.oa_flow_id IS NULL AND t.oa_dispatch_message_id IS NULL AND COALESCE(t.oa_assignment_version,0)=0
            AND t.external_task_id IS NULL AND t.external_task_status IS NULL AND p.effective_version_id IS NOT NULL
            OR (%3$s) AND p.effective_version_id IS NOT NULL) admin_direct,
          CASE WHEN m.module_type='PRICE' THEN v.price_items_json END price_json,
          CASE WHEN m.module_type='PRICE' THEN w.technical_check_json END technical_check_json,
          CASE WHEN m.module_type='PRICE' THEN w.gap_count END saved_gap_count
        FROM lp_quote_tech_task t
        JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
        JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.required_flag=1
        LEFT JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id AND v.product_id=p.id
        LEFT JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.active_flag=1
          AND r.assignee_user_id=m.assignee_user_id
        LEFT JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id
          AND s.task_id=t.id AND s.product_id=p.id AND s.recipient_id=r.id
        LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=t.oa_form_id
        LEFT JOIN lp_quote_costing_workspace w ON w.oa_form_item_id=t.oa_form_item_id
          AND w.period_month=(%1$s) AND w.business_unit_type=t.business_unit_type
        WHERE t.oa_form_id=? AND (? IS NULL OR t.oa_form_item_id=?)
          AND (%1$s)=? AND t.active_flag=1 AND %2$s
        ORDER BY t.id,m.id
        """.formatted(com.sanhua.marketingcost.mapper.QuoteTechTaskScope.TASK_MONTH.replace("task.", "t."),
            com.sanhua.marketingcost.mapper.QuoteTechTaskScope.VISIBLE_TASK.replace("task.", "t."),
            TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL), formId, itemId, itemId, month);
    Map<Long, List<Map<String, Object>>> products = new LinkedHashMap<>();
    for (var row : rows) products.computeIfAbsent(number(row, "task_id"), ignored -> new ArrayList<>()).add(row);
    var waiting = products.isEmpty() ? Set.<Long>of() : approval.awaitingApproval(formId, itemId);
    return products.values().stream().map(group ->
        status(group, waiting.contains(number(group.getFirst(), "oa_form_item_id")))).toList();
  }

  /** 已有有效提交后才可能新增空板块。分派、退回、草稿和未确认的 OA 发送不在自动复查范围内。 */
  public boolean onlyUntouchedAdditions(Status status) {
    if (!"PENDING".equals(status.status()) || status.pendingModules().isEmpty()
        || status.requiredModules().size() == status.pendingModules().size()) return false;
    var empty = jdbc.queryForList("""
        SELECT m.module_type
          FROM lp_quote_tech_task t
          JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
          JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.required_flag=1
         WHERE t.id=? AND t.active_flag=1 AND t.task_status='PENDING'
           AND p.product_status IN ('SUBMITTED','APPROVED') AND p.effective_version_id IS NOT NULL
           AND m.module_status='PENDING' AND m.assignee_user_id IS NULL AND m.current_version_id IS NULL
           AND ((t.external_task_status='PUBLISHED' AND m.oa_edit_allowed=0)
                OR (t.source_system='QUOTE_ADMIN_DIRECT' AND t.oa_flow_id IS NULL AND t.external_task_status IS NULL))
           AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_oa_recipient r
               WHERE r.task_id=t.id AND r.active_flag=1
                 AND (r.todo_status NOT IN ('SUBMITTED','DONE') OR r.latest_submission_id IS NULL))
        """, String.class, status.taskId());
    return empty.containsAll(status.pendingModules());
  }

  private Status status(List<Map<String, Object>> rows, boolean waitingForApproval) {
    var first = rows.getFirst();
    boolean returned = rows.stream().anyMatch(row -> "RETURNED".equals(row.get("module_status"))
        || "RETURNED".equals(row.get("product_status")) || "RETURNED".equals(row.get("submission_status"))
        || Set.of("RETURNED","PARTIALLY_RETURNED").contains(text(row,"task_status"))
        || !adminDirect(row) && "OPEN".equals(row.get("todo_status")) && row.get("return_reason") != null);
    var required = rows.stream().map(row -> text(row, "module_type")).distinct()
        .sorted(Comparator.comparingInt(TechnicalDataModuleType::orderOf)).toList();
    // 一旦产品被退回，整份补录均待重新提交；不会使用同产品其他人的旧提交掩盖退回。
    var declaration = rows.stream().filter(row -> row.get("drawing_supply_id") != null).findFirst();
    String acceptance = declaration.map(row -> supplyAcceptance.status(number(first,"oa_form_item_id"),
        text(first,"accounting_month"), number(row,"drawing_supply_id"))).orElse(null);
    boolean awaiting = waitingForApproval || "WAIT_APPROVAL".equals(acceptance);
    boolean drawingPending = awaiting || declaration.isPresent() && !"ACCEPTED".equals(acceptance);
    var pending = returned || drawingPending ? required : rows.stream().filter(row -> !submitted(row))
        .map(row -> text(row, "module_type")).distinct()
        .sorted(Comparator.comparingInt(TechnicalDataModuleType::orderOf)).toList();
    String status = returned ? "RETURNED" : pending.isEmpty() ? "SUBMITTED" : awaiting ? "WAIT_APPROVAL" : "PENDING";
    var prices = rows.stream().filter(row -> "PRICE".equals(row.get("module_type"))).findFirst().orElse(null);
    List<String> resolved = new ArrayList<>();
    Integer remaining = null;
    if (prices != null) {
      var evidence = read(prices.get("technical_check_json")).path("evidence").path("PRICE").path("gaps");
      if (evidence.isArray()) {
        // 技术缺口清单不包含供应商比率等财务事项，不能随补录一起隐藏这些额外缺口。
        remaining = prices.get("saved_gap_count") instanceof Number count
            ? Math.max(count.intValue(), evidence.size()) : evidence.size();
        Set<String> fixed = new HashSet<>();
        if (!returned && !drawingPending && submitted(prices)) {
          for (var price : read(prices.get("price_json")).path("items")) {
            if ("FIXED".equals(price.path("entryMode").asText()) && price.path("unitPrice").isNumber()
                && price.path("unitPrice").decimalValue().signum() >= 0
                && text(first, "applicable_org_code").equals(price.path("organizationCode").asText())) {
              fixed.add(price.path("materialNo").asText());
            }
          }
        }
        for (var gap : evidence) {
          if (gap.isArray() && gap.size() >= 3 && "MISSING_PRICE".equals(gap.get(1).asText())
              && Set.of("", "MISSING").contains(gap.get(2).asText()) && fixed.contains(gap.get(0).asText())) {
            resolved.add(gapKey(gap.get(0).asText(), gap.get(1).asText(), gap.get(2).asText()));
            remaining--;
          }
        }
      }
    }
    String action = null;
    if (adminDirect(first) && !pending.isEmpty() && Set.of("IN_PROGRESS", "PENDING").contains(text(first,"task_status"))) {
      String labels = pending.stream().map(type -> TechnicalDataModuleType.valueOf(type).displayName())
          .collect(java.util.stream.Collectors.joining("、"));
      action = labels + "待确认，请原管理员进入“技术补录”，点击“补录新增项”";
    }
    return new Status(number(first, "task_id"), number(first, "oa_form_item_id"),
        text(first, "accounting_month"), status, required, pending, List.copyOf(resolved), remaining, action);
  }

  private boolean submitted(Map<String, Object> row) {
    if (adminDirect(row))
      return "SUBMITTED".equals(row.get("module_status")) && "SUBMITTED".equals(row.get("version_status"));
    // 发起退回但 OA 尚未确认时保留已提交结论；真正退回后 OPEN/RETURNED 会恢复缺口。
    return Set.of("SUBMITTED", "APPROVED").contains(text(row, "module_status"))
        && Set.of("SUBMITTED", "APPROVED").contains(text(row, "version_status"))
        && Set.of("SUBMITTED", "DONE", "RETURN_PENDING").contains(text(row, "todo_status"))
        && Set.of("SENT", "APPROVED").contains(text(row, "submission_status"))
        && (Boolean.TRUE.equals(row.get("current_form")) || row.get("current_form") instanceof Number n && n.intValue() == 1);
  }

  private boolean adminDirect(Map<String, Object> row) {
    Object value = row.get("admin_direct");
    return Boolean.TRUE.equals(value) || value instanceof Number n && n.intValue() == 1;
  }

  private JsonNode read(Object value) {
    if (value == null) return json.createObjectNode();
    try { return json.readTree(value.toString()); }
    catch (com.fasterxml.jackson.core.JsonProcessingException error) {
      throw new IllegalStateException("补录缺口记录无法读取，请核实原资料", error);
    }
  }

  private static String gapKey(String material, String type, String reason) {
    return material + "|" + type + "|" + reason;
  }
  private static long number(Map<String, Object> row, String key) { return ((Number) row.get(key)).longValue(); }
  private static String text(Map<String, Object> row, String key) { return Objects.toString(row.get(key), ""); }
}
