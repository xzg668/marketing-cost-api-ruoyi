package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository.SubmissionReadiness;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository.SubmittedVersion;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongPredicate;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;

/** 同一技术流程可以分次核算。按本款本轮提交记录报价员的采用结果，不替其他款确认。 */
@org.springframework.stereotype.Component
public final class CostingItemConfirmations {
  record Confirmation(boolean newlyAccepted, boolean complete) {}

  private final JdbcTemplate jdbc;
  private final OaMessageCodec codec;

  public CostingItemConfirmations(JdbcTemplate jdbc, OaMessageCodec codec) {
    this.jdbc = jdbc;
    this.codec = codec;
  }

  /** 调用方持有原单和技术流程锁。全部产品各自确认后才允许沿用整单发布流程。 */
  Confirmation confirm(long flowId, long itemId, long actorId, SubmissionReadiness state, List<SubmittedVersion> versions) {
    var byItem = versions.stream().collect(Collectors.groupingBy(SubmittedVersion::itemId));
    var current = byItem.getOrDefault(itemId, List.of());
    String key = key(flowId, current);
    if (key == null) throw new IllegalArgumentException("本产品技术资料尚未形成完整的提交版本，请检查补录内容");
    var confirmed = confirmedKeys(flowId);
    boolean added = confirmed.add(key);
    if (added) {
      jdbc.update("""
          INSERT INTO lp_business_change_log
            (biz_domain,biz_type,biz_id,oa_form_item_id,task_id,field_name,field_label,after_value,
             changed_by,change_source,idempotency_key)
          VALUES ('QUOTE_TECHNICAL_DATA','COSTING_ITEM_ACCEPTANCE',?,?,?,'submission_fingerprint',
                  '核算采用本产品技术提交版本',?,?,'FINANCE_REVIEW',?)
          """, flowId, itemId, current.getFirst().taskId(), key, actorId, key);
    }
    boolean complete = state.ready(null) && state.products().keySet().stream()
        .allMatch(item -> confirmed.contains(key(flowId, byItem.getOrDefault(item, List.of()))));
    return new Confirmation(added, complete);
  }

  public LongPredicate confirmedItems(long flowId, SubmissionReadiness state, List<SubmittedVersion> versions) {
    var byItem = versions.stream().collect(Collectors.groupingBy(SubmittedVersion::itemId));
    var confirmed = confirmedKeys(flowId);
    return itemId -> {
      String key = key(flowId, byItem.getOrDefault(itemId, List.of()));
      return key != null && state.ready(itemId) && confirmed.contains(key);
    };
  }

  private String key(long flowId, List<SubmittedVersion> versions) {
    if (versions.isEmpty() || versions.stream().anyMatch(v -> v.effectiveVersion() == null)) return null;
    return "TD-ITEM-COST:" + codec.canonicalHash(Map.of("flow", flowId, "versions", versions));
  }

  private Set<String> confirmedKeys(long flowId) {
    return new HashSet<>(jdbc.queryForList("""
        SELECT idempotency_key FROM lp_business_change_log
        WHERE biz_domain='QUOTE_TECHNICAL_DATA' AND biz_type='COSTING_ITEM_ACCEPTANCE' AND biz_id=?
        """, String.class, flowId));
  }
}
