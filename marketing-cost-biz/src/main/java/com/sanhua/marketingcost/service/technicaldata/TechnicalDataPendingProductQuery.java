package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataModuleResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProductResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataWorkbenchRowResponse;
import com.sanhua.marketingcost.mapper.QuoteTechTaskScope;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/** 核算已确认但尚未分派的缺口直接进入工作台；读取列表不创建任务或 OA 待办。 */
@Repository
@lombok.extern.slf4j.Slf4j
public class TechnicalDataPendingProductQuery {
  // 已保存的待办投影直接参与计数和分页；来源变化时更新投影，列表不触发业务检查。
  // 本产品已有实际图库的，旧记录里另一张单据的办理状态不再遮挡它。
  private static final String CURRENT_DRAWING_SOURCE = """
      SELECT v.id FROM lp_quote_bom_preparation_record p
      JOIN lp_quote_bom_supplement_version v ON v.id=p.electronic_source_version_id
        AND v.preparation_id=p.id AND v.oa_form_item_id=i.id AND v.active_flag=1
        AND BINARY v.period_month=BINARY w.period_month
        AND BINARY v.material_org_code=BINARY p.material_organization_code
        AND v.bom_source IN ('ELECTRONIC_DRAWING_PDF','ELECTRONIC_DRAWING_EXCEL')
      WHERE p.oa_form_item_id=i.id AND p.active_flag=1
        AND BINARY p.cost_period_month=BINARY w.period_month
        AND EXISTS (SELECT 1 FROM lp_electronic_drawing_source_node n WHERE n.supplement_version_id=v.id)
        AND NOT EXISTS (
          SELECT 1 FROM JSON_TABLE(COALESCE(JSON_EXTRACT(w.technical_check_json,'$.pending.check'),JSON_EXTRACT(w.technical_check_json,'$.check')), '$.sharedModules[*]' COLUMNS (
            module_type VARCHAR(40) PATH '$.moduleType')) s WHERE s.module_type='DRAWING_BOM')
      ORDER BY p.id DESC LIMIT 1
      """;
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  @org.springframework.beans.factory.annotation.Autowired
  private TechnicalDataSharedModuleQuery sharedSources;

  public TechnicalDataPendingProductQuery(JdbcTemplate jdbc, ObjectMapper json) {
    this.jdbc = jdbc;
    this.json = json;
  }

  /** 旧空任务沿用已接收的本产品、本月份图库。只投影未办理模块，不改任务或历史快照。 */
  public java.util.Map<Long, Long> currentDrawingSources(List<Long> productIds) {
    if (productIds.isEmpty()) return java.util.Map.of();
    String placeholders = String.join(",", java.util.Collections.nCopies(productIds.size(), "?"));
    var result = new java.util.LinkedHashMap<Long, Long>();
    jdbc.query("""
        SELECT x.id product_id,v.id source_id FROM lp_quote_tech_product x
        JOIN lp_quote_tech_task t ON t.id=x.task_id AND t.active_flag=1
          AND t.task_status='UNASSIGNED' AND t.assignee_user_id IS NULL
          AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_oa_recipient r WHERE r.task_id=t.id
            AND (r.active_flag=1 OR r.dispatch_status<>'REJECTED' OR r.latest_submission_id IS NOT NULL))
        JOIN lp_quote_tech_module m ON m.product_id=x.id AND m.module_type='DRAWING_BOM'
          AND m.required_flag=1 AND m.module_status='PENDING' AND m.current_version_id IS NULL
          AND m.assignee_user_id IS NULL AND m.entry_mode='NONE'
          AND m.requirement_reason_code IN ('DRAWING_SOURCE_PENDING','U9_ORIGINAL_NOT_FOUND')
        JOIN lp_quote_bom_preparation_record p ON p.oa_form_item_id=x.oa_form_item_id
          AND p.active_flag=1 AND BINARY p.cost_period_month=BINARY (%2$s)
          AND BINARY p.price_org_code=BINARY t.applicable_org_code
        JOIN lp_quote_bom_supplement_version v ON v.id=p.electronic_source_version_id
          AND v.preparation_id=p.id AND v.oa_form_item_id=x.oa_form_item_id AND v.active_flag=1
          AND BINARY v.period_month=BINARY (%2$s)
          AND BINARY v.material_org_code=BINARY p.material_organization_code
          AND v.bom_source IN ('ELECTRONIC_DRAWING_PDF','ELECTRONIC_DRAWING_EXCEL')
        WHERE x.active_flag=1 AND x.id IN (%1$s)
          AND EXISTS (SELECT 1 FROM lp_electronic_drawing_source_node n WHERE n.supplement_version_id=v.id)
        ORDER BY p.id
        """.formatted(placeholders, QuoteTechTaskScope.TASK_MONTH.replace("task.", "t.")), row -> {
      result.put(row.getLong("product_id"), row.getLong("source_id"));
    }, productIds.toArray());
    return result;
  }

  public TechnicalDataModuleResponse displayCurrentDrawing(TechnicalDataModuleResponse module, Long sourceId) {
    if (sourceId == null || !"DRAWING_BOM".equals(module.moduleType())) return module;
    return new TechnicalDataModuleResponse(module.id(), module.moduleType(), false, "DRAWING_SOURCE_AVAILABLE",
        "已有电子图库明细表，制造件原材料等核算资料单独检查", module.entryMode(), "NOT_REQUIRED", null, 0,
        module.rowVersion(), "AVAILABLE", "{\"sourceVersionId\":" + sourceId + "}", LocalDateTime.now(),
        module.assigneeUserId(), module.assigneeName());
  }

  private record Candidate(long id,int seq,String code,String name,String model,String spec,java.math.BigDecimal volume,
      String oaNo,String month,Long drawing,TechnicalDataSourceCheckResponse check) {}

  private record Query(String sql, List<Object> args) {}

  private Query scope(String accessMode, String businessUnit, String month, String keyword, String oaNo) {
    return scope(accessMode, businessUnit, month, keyword, oaNo, null);
  }

  private Query scope(String accessMode, String businessUnit, String month, String keyword, String oaNo,
      Long itemId) {
    StringBuilder sql = new StringBuilder("""
        FROM lp_quote_costing_workspace w
        JOIN oa_form_item i ON i.id=w.oa_form_item_id
        JOIN oa_form f ON f.id=i.oa_form_id AND BINARY f.business_unit_type=BINARY w.business_unit_type
        WHERE i.deleted=0 AND f.deleted=0
          AND w.last_checked_at IS NOT NULL AND w.technical_check_json IS NOT NULL
          AND EXISTS (
            SELECT 1 FROM JSON_TABLE(COALESCE(JSON_EXTRACT(w.technical_check_json,'$.pending.check'),JSON_EXTRACT(w.technical_check_json,'$.check')), '$.modules[*]' COLUMNS (
              module_type VARCHAR(40) PATH '$.moduleType', required_flag INT PATH '$.required',
              reason_code VARCHAR(80) PATH '$.reasonCode',
              availability VARCHAR(40) PATH '$.availability', checked_at VARCHAR(64) PATH '$.checkedAt')) m
            WHERE (m.required_flag=1 OR m.reason_code IN ('SHARED_MODULE_SAVED','SHARED_MODULE_IN_PROGRESS',
                'SHARED_MODULE_CONDITION_MISMATCH','SHARED_MODULE_SUBMITTED','PRICE_SHARED_SAVED','PRICE_WAIT_ORIGINAL_OWNER')
              OR (m.module_type='SALARY' AND m.reason_code='SALARY_SOURCE_UNCONFIRMED'
              AND m.availability='UNCONFIRMED' AND m.checked_at IS NOT NULL))
              AND (m.module_type<>'DRAWING_BOM' OR (%s) IS NULL)
              AND NOT EXISTS (
              SELECT 1 FROM JSON_TABLE(COALESCE(JSON_EXTRACT(w.technical_check_json,'$.pending.check'),JSON_EXTRACT(w.technical_check_json,'$.check')), '$.sharedModules[*]' COLUMNS (
                module_type VARCHAR(40) PATH '$.moduleType', source_status VARCHAR(40) PATH '$.status',
                task_id BIGINT PATH '$.sourceTaskId', version_id BIGINT PATH '$.sourceVersionId')) s
              JOIN lp_quote_tech_task t ON t.id=s.task_id AND t.active_flag=1
              JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
              JOIN lp_quote_tech_module sm ON sm.product_id=p.id AND BINARY sm.module_type=BINARY s.module_type
                AND sm.current_version_id=s.version_id AND sm.module_status IN ('SUBMITTED','APPROVED')
              LEFT JOIN lp_oa_technical_flow flow ON flow.id=t.oa_flow_id AND flow.oa_form_id=t.oa_form_id
              WHERE s.module_type=m.module_type AND s.source_status IN ('SUBMITTED','APPROVED')
                AND s.module_type<>'PRICE' AND p.effective_version_id IS NOT NULL
                AND BINARY TRIM(p.material_no)=BINARY TRIM(i.material_no) AND TRIM(i.material_no)<>''
                AND BINARY t.business_unit_type=BINARY w.business_unit_type
                AND (s.module_type NOT IN ('SALARY','NET_LOSS') OR BINARY LEFT(p.accounting_month,4)=BINARY LEFT(w.period_month,4))
                AND t.task_status IN ('SUBMITTED','APPROVED') AND p.product_status IN ('SUBMITTED','APPROVED')
                AND (t.source_system IN ('QUOTE_ADMIN_DIRECT','QUOTE_LOCAL_ADMIN_DIRECT')
                  OR flow.finance_ready=1 AND flow.finance_confirmed_fingerprint IS NOT NULL)))
          AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_task t
            WHERE t.oa_form_item_id=i.id AND t.active_flag=1
              AND (BINARY t.accounting_month=BINARY w.period_month OR %s))
        """.formatted(CURRENT_DRAWING_SOURCE, QuoteTechTaskScope.UNCALCULATED_ITEM));
    sql.append(" AND (NOT ").append(QuoteTechTaskScope.UNCALCULATED_ITEM)
        .append(" OR w.period_month=COALESCE(").append(QuoteTechTaskScope.CONFIRMED)
        .append("f.business_unit_type),w.period_month))");
    sql.append(" AND ").append(QuoteVisibilityContext.formCondition("f"));
    List<Object> args = new ArrayList<>();
    if (!"ALL".equals(accessMode)) { sql.append(" AND f.business_unit_type=?"); args.add(businessUnit); }
    if (oaNo != null) { sql.append(" AND f.oa_no=?"); args.add(oaNo); }
    if (itemId != null) { sql.append(" AND i.id=?"); args.add(itemId); }
    if (month != null) {
      sql.append(" AND w.period_month=?");
      args.add(month);
    } else {
      // 全月份入口仅展示未核算产品最新一个已检查月份的缺口。
      sql.append(" AND NOT (").append(QuoteTechTaskScope.UNCALCULATED_ITEM).append("""
           AND (""").append(QuoteTechTaskScope.CONFIRMED).append("f.business_unit_type)) IS NULL").append("""
           AND EXISTS (SELECT 1 FROM lp_quote_costing_workspace newer
             WHERE newer.oa_form_item_id=w.oa_form_item_id AND newer.business_unit_type=w.business_unit_type
               AND newer.period_month>w.period_month AND newer.last_checked_at IS NOT NULL
               AND newer.technical_check_json IS NOT NULL))
          """);
    }
    if (keyword != null) {
      sql.append(" AND (f.oa_no LIKE ? OR i.material_no LIKE ? OR i.product_name LIKE ? OR i.sunl_model LIKE ?)");
      for (int index = 0; index < 4; index++) args.add("%" + keyword + "%");
    }
    return new Query(sql.toString(), args);
  }

  public long count(String accessMode, String businessUnit, String month, String keyword, String oaNo) {
    return readPage(accessMode, businessUnit, month, keyword, oaNo, 0, 0).total();
  }

  /** 旧地址中的返回产品必须属于当前报价单和核算月，不能拿其他产品的编号取消筛选。 */
  public boolean matchesCostingItem(String oaNo, long itemId, String month) {
    return Boolean.TRUE.equals(jdbc.queryForObject("""
        SELECT EXISTS (SELECT 1 FROM lp_quote_costing_workspace w
          JOIN oa_form_item i ON i.id=w.oa_form_item_id AND i.deleted=0
          JOIN oa_form f ON f.id=i.oa_form_id AND f.deleted=0
          WHERE i.id=? AND f.oa_no=? AND BINARY w.oa_no=BINARY f.oa_no
            AND BINARY w.business_unit_type=BINARY f.business_unit_type AND w.period_month=?
            AND %s)
        """.formatted(QuoteVisibilityContext.formCondition("f")), Boolean.class, itemId, oaNo, month));
  }

  public boolean hasPendingItem(String oaNo, long itemId) {
    return hasPendingItem(oaNo, itemId, null);
  }

  public boolean hasPendingItem(String oaNo, long itemId, String month) {
    Query query = scope("ALL", null, month, null, oaNo, itemId);
    return readPage(query, 0, 1, true).total() > 0;
  }

  public List<TechnicalDataWorkbenchRowResponse> page(String accessMode, String businessUnit,
      String month, String keyword, String oaNo, int offset, int size) {
    return readPage(accessMode, businessUnit, month, keyword, oaNo, offset, size).records();
  }

  public record Page(long total, List<TechnicalDataWorkbenchRowResponse> records) {}

  /** 使用同一份保存状态在数据库中计数、分页，不扫描或检查其他页产品。 */
  public Page readPage(String accessMode, String businessUnit, String month, String keyword,
      String oaNo, int offset, int size) {
    if ("ASSIGNEE".equals(accessMode)) return new Page(0, List.of());
    return readPage(scope(accessMode, businessUnit, month, keyword, oaNo), offset, size, false);
  }
  public Page readPage(String accessMode,String businessUnit,String month,String keyword,String oaNo,int offset,int size,Long itemId) {
    if(itemId==null) return readPage(accessMode,businessUnit,month,keyword,oaNo,offset,size);
    if("ASSIGNEE".equals(accessMode)) return new Page(0,List.of());
    return readPage(scope(accessMode,businessUnit,month,keyword,oaNo,itemId),offset,size,false);
  }

  private Page readPage(Query query, int offset, int size, boolean firstOnly) {
    Long count=jdbc.queryForObject("SELECT COUNT(*) " + query.sql(),Long.class,query.args().toArray());
    long total=count==null?0:count;
    if(total==0 || size==0 || offset>=total) return new Page(total,List.of());
    return new Page(total,candidates(query,offset,firstOnly?1:size));
  }

  private List<TechnicalDataWorkbenchRowResponse> candidates(Query query, int offset, int size) {
    List<Object> args = new ArrayList<>(query.args());
    args.add(offset); args.add(size);
    var stored = jdbc.query("""
        SELECT i.id,i.seq,i.material_no,i.product_name,i.sunl_model,i.spec,i.annual_volume,
          f.oa_no,w.period_month,w.technical_check_json AS original_technical_check_json,JSON_OBJECT('check',COALESCE(JSON_EXTRACT(w.technical_check_json,'$.pending.check'),JSON_EXTRACT(w.technical_check_json,'$.check'))) AS technical_check_json,(%s) AS current_drawing_source_id
        """.formatted(CURRENT_DRAWING_SOURCE) + query.sql() + " ORDER BY w.updated_at DESC,w.id DESC LIMIT ?,?", (row, index) -> {
      TechnicalDataSourceCheckResponse check;
      try {
        String originalJson=row.getString("original_technical_check_json");
        if(originalJson!=null) {
          var original=json.readTree(originalJson).path("check");
          if(original.path("oaFormItemId").asLong()!=row.getLong("id")
              || !java.util.Objects.equals(original.path("accountingMonth").asText(),row.getString("period_month")))
            throw new IllegalStateException("补录检查与当前产品、月份不一致，请重新检查资料");
        }
        check = json.treeToValue(json.readTree(row.getString("technical_check_json")).get("check"),
            TechnicalDataSourceCheckResponse.class);
      } catch (JsonProcessingException exception) {
        throw new IllegalStateException("产品 " + row.getLong("id") + " 的补录检查记录无法读取，请重新核算", exception);
      }
      if (!java.util.Objects.equals(check.oaFormItemId(), row.getLong("id"))
          || !java.util.Objects.equals(check.accountingMonth(), row.getString("period_month"))) {
        throw new IllegalStateException("补录检查与当前产品、月份不一致，请重新检查资料");
      }
      return new Candidate(row.getLong("id"),row.getInt("seq"),row.getString("material_no"),row.getString("product_name"),
          row.getString("sunl_model"),row.getString("spec"),row.getBigDecimal("annual_volume"),row.getString("oa_no"),
          row.getString("period_month"),row.getObject("current_drawing_source_id",Long.class),check);
    },args.toArray());
    java.util.function.Function<Candidate,TechnicalDataWorkbenchRowResponse> project=row -> {
      var check=TechnicalDataSalarySupplement.apply(row.check());Long drawingSourceId=row.drawing();
      if (!check.sharedModules().isEmpty() || check.modules().stream()
          .anyMatch(m -> TechnicalDataSharedModuleQuery.legacyReference(m.reasonCode()))) {
        var verified=sharedSources.current(row.id(),row.month(),check.modules());
        check=new TechnicalDataSourceCheckResponse(row.id(),row.month(),check.fingerprint(),check.checkedAt(),
            TechnicalDataSharedModuleQuery.applySharedSources(check.modules(),verified),check.taskUpdateMessage(),verified);
      }
      var modules=check.modules().stream().map(module ->
          "DRAWING_BOM".equals(module.moduleType()) && drawingSourceId!=null
              ? new TechnicalDataModuleResponse(null,module.moduleType(),false,"DRAWING_SOURCE_AVAILABLE",
                  "已有电子图库明细表，制造件原材料等核算资料单独检查",null,"NOT_REQUIRED",null,0,null,
                  "AVAILABLE","{\"sourceVersionId\":"+drawingSourceId+"}",LocalDateTime.now(),null,null)
              :new TechnicalDataModuleResponse(null,module.moduleType(),module.required(),module.reasonCode(),module.reason(),null,
                  module.required()?"PENDING":"NOT_REQUIRED",null,0,null,module.availability().name(),module.sourceReference(),module.checkedAt(),null,null)).toList();
      var product=new TechnicalDataProductResponse(null,row.id(),row.seq(),row.code(),row.name(),row.model(),row.spec(),row.volume(),null,row.oaNo(),
          row.month(),null,check.fingerprint(),"UNASSIGNED",null,null,null,null,null,modules,null,null);
      return new TechnicalDataWorkbenchRowResponse(null,null,row.oaNo(),row.month(),null,null,"UNASSIGNED",null,null,null,List.of(),List.of(),product,check,null,null,false);
    };
    return stored.stream().map(project).toList();
  }

}
