package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomNodeResponse;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/** 随原有资料采用事务登记本件净重。只共享已采用的实际料号，不共享原料、用量或价格。 */
@Service
@lombok.RequiredArgsConstructor
public class TechnicalNetWeights {
  private static final String DOMAIN = "QUOTE_TECHNICAL_DATA";
  private static final String TYPE = "PART_NET_WEIGHT";
  private static final String FIELD = "net_weight_g:";
  private final NamedParameterJdbcTemplate jdbc;
  private final BusinessChangeLogMapper changes;
  private final QuoteTechnicalDataRepository repository;
  private final TechnicalDataVersionContentCodec content;
  private final TechnicalModuleAcceptance approvals;

  public boolean confirmSubmitted(long formId, Long itemId) {
    return publish(formId, itemId, null);
  }

  void confirmDirect(long productId) {
    publish(null, null, productId);
  }

  private record Submission(long taskId, long moduleId, long versionId, String type) {}
  private record Correction(String code, String position, NetWeightChange change) {
    static Correction from(RawMaterial row) {
      return new Correction(row.parentMaterialNo(), row.parentSourceNodeId(), row.evidence().netWeightChange());
    }
  }

  // 原流程已锁定任务或流程。复核对应模块本轮审批，不能将仅送达的内容开放给其他报价。
  private boolean publish(Long formId, Long itemId, Long productId) {
    var submissions = jdbc.query("""
        SELECT t.id, m.id, v.id, m.module_type
        FROM lp_quote_tech_task t JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1
        JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.required_flag=1
        JOIN lp_quote_tech_data_version v ON v.id=m.current_version_id AND v.product_id=p.id
        WHERE t.active_flag=1 AND t.task_status IN ('SUBMITTED','APPROVED')
          AND (p.id=:product OR (t.oa_flow_id IS NOT NULL AND t.oa_form_id=:form
            AND (:item IS NULL OR t.oa_form_item_id=:item)))
          AND p.effective_version_id IS NOT NULL AND m.module_status IN ('SUBMITTED','APPROVED')
          AND v.version_status IN ('SUBMITTED','APPROVED')
          AND ((m.module_type='MANUFACTURING' AND JSON_CONTAINS_PATH(v.manufacturing_json,'one',
               '$.items[*].evidence.netWeightChange'))
            OR (m.module_type='DRAWING_BOM' AND JSON_CONTAINS_PATH(v.technical_bom_json,'one',
               '$.nodes[*].rawMaterial.evidence.netWeightChange','$.nodes[*].scrapChoice.netWeightChange')))
          AND NOT EXISTS (SELECT 1 FROM lp_business_change_log l
            WHERE l.biz_domain=:domain AND l.biz_type=:type AND l.biz_id=v.id AND l.biz_detail_id=m.id)
        ORDER BY v.id
        """, new MapSqlParameterSource("product", productId).addValue("form", formId).addValue("item", itemId)
            .addValue("domain", DOMAIN).addValue("type", TYPE),
        (rs, n) -> new Submission(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getString(4)));
    boolean changed = false;
    for (var submission : submissions) {
      var task = repository.findTask(submission.taskId()).orElseThrow();
      if (!approvals.accepted(task, submission.moduleId(), submission.versionId())) continue;
      var version = repository.findVersion(submission.versionId()).orElseThrow();
      var rows = "MANUFACTURING".equals(submission.type())
          ? content.manufacturing(version).items().stream().map(Correction::from).toList()
          : content.technicalBom(version).nodes().stream()
              .map(n -> n.rawMaterial() != null ? Correction.from(n.rawMaterial())
                  : new Correction(n.resolvedMaterialCode(), n.input().hierarchy(), n.weightChange())).toList();
      var latest = new LinkedHashMap<String, Correction>();
      for (var row : rows) {
        var change = row.change();
        if (change == null || change.inherited() || !materialNumber(row.code())) continue;
        latest.merge(row.code(), row, (a, b) -> b.change().changedAt().isAfter(a.change().changedAt()) ? b : a);
      }
      for (var row : latest.values()) {
        record(task, submission, row);
        changed = true;
      }
    }
    return changed;
  }

  static boolean materialNumber(String code) {
    return code != null && !code.isBlank() && !ElectronicDrawingSupplyMode.isPriceCode(code)
        && !code.matches("^(MODEL|SPEC)[:#].*");
  }

  private void record(QuoteTechTask task, Submission submission, Correction row) {
    var change = row.change();
    var log = new BusinessChangeLog();
    log.setBizDomain(DOMAIN);
    log.setBizType(TYPE);
    log.setBizId(submission.versionId());
    log.setBizDetailId(submission.moduleId());
    log.setTaskId(task.getId());
    log.setOaNo(task.getOaNo());
    log.setOaFormItemId(task.getOaFormItemId());
    log.setFieldName(FIELD + row.code());
    log.setFieldLabel("单件净重（g）");
    log.setBeforeValue(change.beforeG().toPlainString());
    log.setAfterValue(change.afterG().toPlainString());
    log.setChangedBy(change.changedBy());
    log.setChangedByName(change.changedByName());
    log.setChangedAt(change.changedAt());
    log.setChangeSource("TECHNICAL_DATA");
    log.setChangeReason("BOM 补录采用 " + row.code() + "，位置 " + row.position());
    log.setIdempotencyKey(TYPE + ":" + submission.versionId() + ":" + submission.moduleId() + ":" + row.position());
    if (changes.insert(log) != 1) throw new IllegalStateException("单件净重更正未能保存");
  }

  public NetWeightChange find(String unit, String priceOrg, String code) {
    return materialNumber(code) ? findAll(unit, priceOrg, List.of(code)).get(code) : null;
  }

  /** 财务提示只按本棵树的料号、组织生成一次，和计价 BOM 一起冻结。 */
  public List<String> notes(String unit, List<QuoteEffectiveBomNodeResponse> nodes) {
    var names = new java.util.TreeMap<String, Map<String, String>>();
    for (var node : nodes) {
      if (!usesPartWeight(node.effectiveMaterialShape()) || node.priceOrgCode() == null
          || !materialNumber(node.materialCode())) continue;
      names.computeIfAbsent(node.priceOrgCode(), ignored -> new LinkedHashMap<>())
          .put(node.materialCode(), java.util.Objects.toString(node.materialName(), ""));
    }
    var notes = new java.util.LinkedHashSet<String>();
    names.forEach((org, parts) -> {
      var published = findAll(unit, org, parts.keySet());
      parts.forEach((code, name) -> {
        var change = published.get(code);
        if (change != null) notes.add(code + " " + name + " 原净重 " + change.beforeG().stripTrailingZeros().toPlainString()
            + " g，技术改为 " + change.afterG().stripTrailingZeros().toPlainString() + " g");
      });
    });
    return List.copyOf(notes);
  }

  public static boolean usesPartWeight(String shape) {
    return "MANUFACTURE".equals(shape) || "OUTSOURCE".equals(shape);
  }

  /** 当前草稿的更正和同组织已采用更正按料号合并，预览与核算共用。 */
  Map<String, NetWeightChange> forBom(TechnicalBomContent bom) {
    var published = findAll(bom.scope().businessUnit(), bom.scope().priceOrgCode(), bom.nodes().stream()
        .filter(n -> "制造件".equals(n.input().attribute()))
        .map(TechnicalBomContent.Node::resolvedMaterialCode).toList());
    return bom.effectiveWeights(published);
  }

  Map<String, BigDecimal> grams(TechnicalBomContent bom, boolean historical) {
    var values = new LinkedHashMap<String, BigDecimal>();
    (historical ? bom.effectiveWeights(Map.of()) : forBom(bom))
        .forEach((code, change) -> values.put(code, change.afterG()));
    return values;
  }

  /** 其他产品编辑页只需要采用的克数，不返回源单号和办理人。 */
  Map<String, BigDecimal> adoptedGrams(QuoteTechTask task, Collection<String> codes) {
    var values = new LinkedHashMap<String, BigDecimal>();
    findAll(task.getBusinessUnitType(), task.getApplicableOrgCode(), codes)
        .forEach((code, change) -> values.put(code, change.afterG()));
    return Map.copyOf(values);
  }

  /** 按录入时间选最新有效更正。晚核算的旧稿、已退回或失效的版本不能覆盖新值。 */
  public Map<String, NetWeightChange> findAll(String unit, String priceOrg, Collection<String> codes) {
    if (unit == null || priceOrg == null) return Map.of();
    var fields = codes.stream().filter(TechnicalNetWeights::materialNumber).distinct().map(FIELD::concat).toList();
    if (fields.isEmpty()) return Map.of();
    var result = new LinkedHashMap<String, NetWeightChange>();
    jdbc.query("""
        SELECT l.field_name,l.before_value,l.after_value,l.changed_by,l.changed_by_name,l.changed_at
        FROM lp_business_change_log l
        JOIN lp_quote_tech_task t ON t.id=l.task_id AND t.active_flag=1
        JOIN lp_quote_tech_product p ON p.task_id=t.id AND p.active_flag=1 AND p.effective_version_id IS NOT NULL
        JOIN lp_quote_tech_module m ON m.product_id=p.id AND m.id=l.biz_detail_id AND m.current_version_id=l.biz_id
        JOIN lp_quote_tech_data_version v ON v.id=l.biz_id AND v.product_id=p.id
        WHERE l.biz_domain=:domain AND l.biz_type=:type AND l.field_name IN (:fields)
          AND t.business_unit_type=:unit AND t.applicable_org_code=:org
          AND t.task_status IN ('SUBMITTED','APPROVED') AND m.module_status IN ('SUBMITTED','APPROVED')
          AND v.version_status IN ('SUBMITTED','APPROVED')
        ORDER BY l.changed_at DESC, l.id DESC
        """, Map.of("domain", DOMAIN, "type", TYPE, "unit", unit, "org", priceOrg, "fields", fields),
        rs -> {
          String code = rs.getString(1).substring(FIELD.length());
          result.putIfAbsent(code, new NetWeightChange(new BigDecimal(rs.getString(2)), new BigDecimal(rs.getString(3)),
              rs.getLong(4), rs.getString(5), rs.getTimestamp(6).toLocalDateTime(), true));
        });
    return Map.copyOf(result);
  }
}
