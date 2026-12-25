package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSourceCheckResponse;
import com.sanhua.marketingcost.service.costing.ProductPropertyCoefficients;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.sql.Statement;
import java.time.Year;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** Durable display projection; the costing check and assigned/submitted work stay intact. */
@Repository
@lombok.extern.slf4j.Slf4j
public class TechnicalDataPendingState {
  private final JdbcTemplate jdbc;
  private final ObjectMapper json;
  /** Retained workspaces must not revive deleted products or an obsolete quotation identity. */
  private static final String ACTIVE_PRODUCT="""
      EXISTS (SELECT 1 FROM oa_form_item pi JOIN oa_form pf ON pf.id=pi.oa_form_id
        WHERE pi.id=w.oa_form_item_id AND pi.deleted=0 AND pf.deleted=0
          AND BINARY pf.business_unit_type=BINARY w.business_unit_type
          AND BINARY pf.oa_no=BINARY w.oa_no)
      """;
  // 旧检查中直接人工缺失、仅辅助工资生效的产品也需要重新核实工时审批。
  // MySQL 8.0.36 can materialize a correlated JSON_TABLE EXISTS once for the entire batch.
  // The scalar aggregate evaluates the salary rows for each workspace.
  private static final String INDIRECT_ONLY = """
      (SELECT COUNT(*) FROM JSON_TABLE(w.technical_check_json,'$.check.modules[*]' COLUMNS (
        kind VARCHAR(40) PATH '$.moduleType', why VARCHAR(80) PATH '$.reasonCode',
        label_text VARCHAR(255) PATH '$.reason', ref_text TEXT PATH '$.sourceReference')) wage
        WHERE wage.kind='SALARY' AND wage.why='SALARY_SOURCE_AVAILABLE'
          AND wage.label_text='沿用本产品已有单项生效工资' AND LOCATE('SALARY_INDIRECT',wage.ref_text)>0) > 0
      """;
  private static final String ELIGIBLE="""
      w.last_checked_at IS NOT NULL AND w.technical_check_json IS NOT NULL
      AND w.technical_check_fingerprint IS NOT NULL
      AND (JSON_CONTAINS(JSON_EXTRACT(w.technical_check_json,'$.check.modules[*].required'),'true')
        OR JSON_SEARCH(w.technical_check_json,'one','SHARED!_MODULE!_%','!','$.check.modules[*].reasonCode') IS NOT NULL
        OR JSON_CONTAINS(JSON_EXTRACT(w.technical_check_json,'$.check.modules[*].reasonCode'),'"PRICE_BASIS_UNCONFIRMED"')
        OR JSON_CONTAINS(w.technical_check_json,JSON_OBJECT('moduleType','SALARY','availability','UNCONFIRMED',
          'reasonCode','SALARY_SOURCE_UNCONFIRMED'),'$.check.modules') OR
      """+INDIRECT_ONLY+"""
      ) AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_task t WHERE t.oa_form_item_id=w.oa_form_item_id
        AND BINARY t.accounting_month=BINARY w.period_month AND t.active_flag=1)
      """+" AND "+ACTIVE_PRODUCT;

  public TechnicalDataPendingState(JdbcTemplate jdbc,ObjectMapper json) {this.jdbc=jdbc;this.json=json;}

  public record Change(Set<String> modules,String unit,Set<String> materials,Set<Long> items) {
    public Change {
      modules=Set.copyOf(modules);materials=Set.copyOf(materials);items=Set.copyOf(items);
      if(modules.isEmpty()) throw new IllegalArgumentException("变更模块不能为空");
    }
  }
  public record Work(long workspaceId,long itemId,String month,String unit,String fingerprint,
      String token,TechnicalDataSourceCheckResponse original) {}

  /** Called by the source-writing transaction, not by the list request. */
  @Transactional
  public int changed(Change change) {
    // 价格提交时已经持有本单技术任务锁。UPDATE JOIN 会在排除已分派任务时再锁住
    // 其他单据的任务，两个提交会互相等待。用普通查询找待刷新项，写时只锁工作区。
    var args=new ArrayList<Object>();
    var sql=new StringBuilder("""
        SELECT w.id,w.technical_check_fingerprint
        FROM lp_quote_costing_workspace w JOIN oa_form_item i ON i.id=w.oa_form_item_id WHERE
        """).append(ELIGIBLE);
    sql.append(" AND (");
    boolean first=true;
    for(String module:change.modules()) {
      if(!first) sql.append(" OR ");first=false;
      sql.append("JSON_CONTAINS(w.technical_check_json,JSON_OBJECT('moduleType',?,'required',CAST('true' AS JSON)),'$.check.modules')");
      args.add(module);
      sql.append(" OR EXISTS (SELECT 1 FROM JSON_TABLE(w.technical_check_json,'$.check.modules[*]' COLUMNS (")
          .append("kind VARCHAR(40) PATH '$.moduleType', why VARCHAR(80) PATH '$.reasonCode')) x ")
          .append("WHERE x.kind=? AND LEFT(x.why,14)='SHARED_MODULE_')");
      args.add(module);
      if("SALARY".equals(module)) {
        sql.append(" OR ").append(INDIRECT_ONLY);
        sql.append(" OR JSON_CONTAINS(w.technical_check_json,JSON_OBJECT('moduleType','SALARY','availability','UNCONFIRMED','reasonCode','SALARY_SOURCE_UNCONFIRMED'),'$.check.modules')");
      }
      if("PRICE".equals(module)) {
        sql.append(" OR JSON_CONTAINS(w.technical_check_json,JSON_OBJECT('moduleType','PRICE','reasonCode','PRICE_BASIS_UNCONFIRMED'),'$.check.modules')");
      }
    }
    sql.append(")");
    if(change.unit()!=null) {sql.append(" AND w.business_unit_type=?");args.add(change.unit());}
    if(!change.items().isEmpty()) {
      sql.append(" AND w.oa_form_item_id IN (").append(placeholders(change.items().size())).append(")");args.addAll(change.items());
    }
    if(!change.materials().isEmpty()) {
      String values=placeholders(change.materials().size());
      sql.append(" AND (i.material_no IN (").append(values).append(")");args.addAll(change.materials());
      if(change.modules().contains("PRICE") || change.modules().contains("MANUFACTURING")) {
        sql.append(" OR EXISTS (SELECT 1 FROM lp_quote_effective_bom_node n WHERE n.build_batch_id=w.current_bom_build_batch_id AND n.material_code IN (")
            .append(values).append("))");args.addAll(change.materials());
        for(String path:List.of("$.evidence.PRICE.items[*]","$.evidence.PRICE.gaps[*]")) {
          sql.append(" OR EXISTS (SELECT 1 FROM JSON_TABLE(w.technical_check_json,'").append(path)
              .append("' COLUMNS (material_code VARCHAR(128) PATH '")
              .append(path.contains("items")?"$[1]":"$[0]").append("')) e WHERE e.material_code IN (").append(values).append("))");
          args.addAll(change.materials());
        }
      }
      sql.append(")");
    }
    var targets = jdbc.query(sql.append(" ORDER BY w.id").toString(),
        (row, index) -> new Target(row.getLong(1), row.getString(2)), args.toArray());
    return markChanged(targets);
  }

  private record Target(long id, String fingerprint) {}

  /** 与来源变更同事务提交。检查已换版时不标记旧结果，消费时还会复查任务和产品身份。 */
  private int markChanged(List<Target> targets) {
    if (targets.isEmpty()) return 0;
    String token = UUID.randomUUID().toString();
    // 按查询返回的主键顺序逐行定位，避免大批量 IN 被优化为扫描整张工作区表。
    int[][] batches = jdbc.batchUpdate("""
        UPDATE lp_quote_costing_workspace
        SET technical_check_json=JSON_SET(technical_check_json,
          '$.pending',JSON_SET(COALESCE(JSON_EXTRACT(technical_check_json,'$.pending'),JSON_OBJECT()),
            '$.dirty',?,'$.nextAttemptEpoch',0)),updated_at=updated_at
        WHERE id=? AND technical_check_fingerprint=? AND technical_check_json IS NOT NULL
        """, targets, 256, (statement, target) -> {
          statement.setString(1, token);
          statement.setLong(2, target.id());
          statement.setString(3, target.fingerprint());
        });
    int affected = 0;
    for (int[] batch : batches) {
      for (int count : batch) {
        if (count > 0 || count == Statement.SUCCESS_NO_INFO) affected++;
      }
    }
    return affected;
  }

  /** One-time conversion of old records; new costing writes already contain their projection. */
  @Transactional
  public int initializeLegacy() {
    int initialized = jdbc.update("UPDATE lp_quote_costing_workspace w SET technical_check_json=JSON_SET(technical_check_json,'$.pending',JSON_OBJECT('dirty',?,'nextAttemptEpoch',0)),updated_at=updated_at WHERE "
        +ELIGIBLE+" AND JSON_EXTRACT(w.technical_check_json,'$.pending') IS NULL",UUID.randomUUID().toString());
    initialized += jdbc.update("""
        UPDATE lp_quote_costing_workspace w SET technical_check_json=JSON_SET(technical_check_json,
          '$.pending.hoursRechecked',true,'$.pending.dirty',?,'$.pending.nextAttemptEpoch',0),updated_at=updated_at
        WHERE JSON_EXTRACT(technical_check_json,'$.pending.hoursRechecked') IS NULL AND
        """ + INDIRECT_ONLY + " AND " + ELIGIBLE, UUID.randomUUID().toString());
    // 取价受阻时也可能留下未分派的定制品缺项。候选只触发原行、原月的复核，不代替分类判断。
    var profiles = jdbc.query("""
        SELECT w.id,w.technical_check_fingerprint
        FROM lp_quote_costing_workspace w
        JOIN oa_form_item i ON i.id=w.oa_form_item_id
        LEFT JOIN lp_quote_item_oem o ON o.oa_form_item_id=i.id AND o.oa_form_id=i.oa_form_id
        LEFT JOIN lp_material_master_raw m ON m.organization_code='COMMERCIAL'
          AND m.material_code=BINARY TRIM(i.material_no) AND m.active_flag=1
        WHERE JSON_EXTRACT(w.technical_check_json,'$.pending.dirty') IS NULL
          AND JSON_CONTAINS(w.technical_check_json,JSON_OBJECT('moduleType','PROFILE',
            'reasonCode','PRODUCT_PROPERTY_MISSING','required',CAST('true' AS JSON)),'$.pending.check.modules')
          AND ((o.oa_form_item_id IS NOT NULL AND w.workspace_status='WAIT_TECH_DATA'
            AND w.last_error_code='TECH_DATA_EFFECTIVE_VERSION_MISSING') OR EXISTS (
            SELECT 1 FROM lp_product_property p
            WHERE p.business_unit_type=BINARY w.business_unit_type AND p.property_year=? AND p.product_attr=?
              AND (p.product_code=BINARY TRIM(i.material_no) OR p.product_code=BINARY TRIM(m.bare_code)
                OR UPPER(p.product_model)=BINARY UPPER(NULLIF(TRIM(i.sunl_model),'')))))
          AND
        """ + ELIGIBLE + " ORDER BY w.id", (row, index) -> new Target(row.getLong(1), row.getString(2)),
        Year.now(CostPricingPeriodUtils.BUSINESS_ZONE).getValue(), ProductPropertyCoefficients.CUSTOM_PRODUCT);
    return initialized + markChanged(profiles);
  }

  public List<Work> waiting(int limit) {
    return jdbc.query("""
        SELECT w.id,w.oa_form_item_id,w.period_month,w.business_unit_type,w.technical_check_fingerprint,
          w.technical_check_json,JSON_UNQUOTE(JSON_EXTRACT(w.technical_check_json,'$.pending.dirty')) token
        FROM lp_quote_costing_workspace w WHERE
        """+ACTIVE_PRODUCT+"""
         AND w.last_checked_at IS NOT NULL AND w.technical_check_fingerprint IS NOT NULL
         AND NOT EXISTS (SELECT 1 FROM lp_quote_tech_task t WHERE t.oa_form_item_id=w.oa_form_item_id
           AND BINARY t.accounting_month=BINARY w.period_month AND t.active_flag=1)
         AND JSON_EXTRACT(w.technical_check_json,'$.pending.dirty') IS NOT NULL
         AND COALESCE(CAST(JSON_UNQUOTE(JSON_EXTRACT(w.technical_check_json,'$.pending.nextAttemptEpoch')) AS UNSIGNED),0)<=UNIX_TIMESTAMP()
         ORDER BY w.id LIMIT ?
        """,(row,index)-> {
      try {
        var check=json.treeToValue(json.readTree(row.getString("technical_check_json")).path("check"),TechnicalDataSourceCheckResponse.class);
        if(!java.util.Objects.equals(check.oaFormItemId(),row.getLong("oa_form_item_id"))
            || !java.util.Objects.equals(check.accountingMonth(),row.getString("period_month"))
            || !java.util.Objects.equals(check.fingerprint(),row.getString("technical_check_fingerprint")))
          throw new IllegalStateException("待办检查身份或版本不一致");
        return new Work(row.getLong("id"),row.getLong("oa_form_item_id"),row.getString("period_month"),
            row.getString("business_unit_type"),row.getString("technical_check_fingerprint"),row.getString("token"),TechnicalDataSalarySupplement.apply(check));
      } catch(com.fasterxml.jackson.core.JsonProcessingException | RuntimeException ex) {
        retry(new Work(row.getLong("id"),row.getLong("oa_form_item_id"),row.getString("period_month"),
            row.getString("business_unit_type"),row.getString("technical_check_fingerprint"),row.getString("token"),null));
        log.warn("待办保存记录不完整，保留原状态：workspace={}",row.getLong("id"),ex);
        return null;
      }
    },limit).stream().filter(java.util.Objects::nonNull).toList();
  }

  @Transactional
  public boolean complete(Work work,TechnicalDataSourceCheckResponse check) {
    try {
      return jdbc.update("""
          UPDATE lp_quote_costing_workspace SET technical_check_json=JSON_SET(
            JSON_REMOVE(technical_check_json,'$.pending.dirty','$.pending.nextAttemptEpoch'),
            '$.pending.check',CAST(? AS JSON)),updated_at=updated_at
          WHERE id=? AND technical_check_fingerprint=?
            AND JSON_UNQUOTE(JSON_EXTRACT(technical_check_json,'$.pending.dirty'))=?
          """,json.writeValueAsString(check),work.workspaceId(),work.fingerprint(),work.token())==1;
    } catch(com.fasterxml.jackson.core.JsonProcessingException ex) {throw new IllegalStateException(ex);}
  }

  @Transactional
  public void retry(Work work) {
    jdbc.update("""
        UPDATE lp_quote_costing_workspace SET technical_check_json=JSON_SET(technical_check_json,
          '$.pending.nextAttemptEpoch',UNIX_TIMESTAMP()+30),updated_at=updated_at WHERE id=?
          AND technical_check_fingerprint=? AND JSON_UNQUOTE(JSON_EXTRACT(technical_check_json,'$.pending.dirty'))=?
        """,work.workspaceId(),work.fingerprint(),work.token());
  }

  private static String placeholders(int size) {return String.join(",",java.util.Collections.nCopies(size,"?"));}
}
