package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave;
import com.sanhua.marketingcost.service.technicaldata.TechnicalModuleAcceptance;
import com.sanhua.marketingcost.service.technicaldata.TechnicalNetWeights;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/** 核算采用的技术提交版本；本地确认不推动 OA，退回或重提后必须重新采用。 */
@Service
public class QuoteCostingSubmissionService {
  public enum PublicationIssue {
    NOT_SUBMITTED("本产品技术资料尚未全部成功提交，或已退回待修改，暂不能核算本产品"),
    AWAITING_APPROVAL("技术资料待领导审批，审批通过后可核算"),
    RETURN_PENDING("退回结果尚未确认，请核实 OA 退回结果后再提交成本"),
    CHANGED("技术资料已更新，请检查补录内容后点击核算");

    private final String message;

    PublicationIssue(String message) { this.message = message; }
    public String message() { return message; }
  }

  private static final String PENDING_ITEMS = """
        SELECT DISTINCT t.oa_form_item_id FROM lp_quote_tech_task t
          LEFT JOIN lp_oa_quote_document d ON d.oa_form_id=t.oa_form_id
          WHERE t.oa_form_id=? AND (? IS NULL OR t.oa_form_item_id=?)
            AND t.active_flag=1 AND t.task_status<>'UNASSIGNED'
            AND NOT ((%s) AND EXISTS(SELECT 1 FROM lp_quote_tech_product p
              JOIN lp_quote_tech_data_version v ON v.id=p.effective_version_id
              WHERE p.task_id=t.id AND p.active_flag=1 AND p.product_status='SUBMITTED'
                AND v.product_id=p.id AND v.version_status='SUBMITTED' AND v.content_fingerprint IS NOT NULL
                AND NOT EXISTS(SELECT 1 FROM lp_quote_tech_module m WHERE m.product_id=p.id AND m.required_flag=1
                  AND (m.module_status<>'SUBMITTED' OR NOT (m.current_version_id <=> v.id))))) AND (
            t.task_status NOT IN ('SUBMITTED','APPROVED','RETURN_PENDING')
            OR (NOT EXISTS(SELECT 1 FROM lp_quote_tech_oa_recipient r WHERE r.task_id=t.id AND r.active_flag=1)
              AND NOT (COALESCE(t.source_system,'')='QUOTE_ADMIN_DIRECT' AND t.task_status='SUBMITTED'
                AND t.assignee_user_id>0 AND t.oa_flow_id IS NULL AND COALESCE(t.oa_assignment_version,0)=0
                AND t.oa_dispatch_message_id IS NULL AND t.external_task_id IS NULL AND t.external_task_status IS NULL
                AND EXISTS(SELECT 1 FROM lp_quote_tech_product p JOIN lp_quote_tech_data_version v ON v.id=p.effective_version_id
                  WHERE p.task_id=t.id AND p.active_flag=1 AND p.product_status='SUBMITTED'
                    AND v.product_id=p.id AND v.version_status='SUBMITTED' AND v.content_fingerprint IS NOT NULL)))
            OR EXISTS(SELECT 1 FROM lp_quote_tech_oa_recipient r
              LEFT JOIN lp_quote_tech_submission s ON s.id=r.latest_submission_id
              WHERE r.task_id=t.id AND r.active_flag=1
                AND (r.todo_status NOT IN ('SUBMITTED','DONE','RETURN_PENDING') OR s.submission_status IS NULL
                  OR s.submission_status NOT IN ('SENT','APPROVED')
                  OR COALESCE(s.source_form_version,0)<>COALESCE(d.source_version,0)))
            OR EXISTS(SELECT 1 FROM lp_quote_tech_product p JOIN lp_quote_tech_module m ON m.product_id=p.id
              WHERE p.task_id=t.id AND p.active_flag=1 AND m.required_flag=1
                AND (m.module_status NOT IN ('SUBMITTED','APPROVED') OR m.current_version_id IS NULL)))
        """.formatted(TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL);
  private static final String PENDING_RETURNS = """
        SELECT DISTINCT t.oa_form_item_id FROM lp_quote_tech_task t
          JOIN lp_quote_tech_oa_recipient r ON r.task_id=t.id AND r.active_flag=1
          LEFT JOIN lp_oa_integration_message m ON m.id=r.return_message_id
          LEFT JOIN lp_oa_technical_batch b ON b.id=m.technical_batch_id AND b.operation='I05'
          WHERE t.oa_form_id=? AND (? IS NULL OR t.oa_form_item_id=?) AND t.active_flag=1
            AND NOT (%s) AND r.todo_status='RETURN_PENDING' AND (b.status IS NULL OR b.status<>'RETURN_FAILED')
        """.formatted(TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL);

  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.technicaldata.AcceptedBarePackaging acceptedPackages;
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyAcceptance drawingApproval;
  @org.springframework.beans.factory.annotation.Autowired
  private com.sanhua.marketingcost.service.technicaldata.TechnicalDataPricePublication acceptedPrices;
  private final TechnicalModuleAcceptance approval;
  private final TechnicalNetWeights netWeights;
  private final JdbcTemplate jdbc;
  private final TechnicalDataOaWorkflowRepository workflows;
  private final OaMessageCodec codec;
  private final CostingItemConfirmations itemConfirmations;

  public QuoteCostingSubmissionService(JdbcTemplate jdbc, TechnicalDataOaWorkflowRepository workflows,
      OaMessageCodec codec, com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyAcceptance drawingApproval,
      TechnicalModuleAcceptance approval, TechnicalNetWeights netWeights,
      CostingItemConfirmations itemConfirmations) {
    this.netWeights = netWeights;
    this.approval = approval;
    this.jdbc = jdbc;
    this.workflows = workflows;
    this.codec = codec;
    this.itemConfirmations = itemConfirmations;
    this.drawingApproval = drawingApproval;
  }

  public boolean hasPendingSubmissions(long formId) {
    return hasPendingSubmissions(formId, null);
  }

  public boolean hasPendingSubmissions(long formId, Long itemId) {
    // 已分派任务必须全部成功提交；公共来源后来补齐也不能绕过正在办理的任务。
    return jdbc.queryForObject("SELECT EXISTS(" + PENDING_ITEMS + ")", Boolean.class, formId, itemId, itemId);
  }

  public void requireSubmitted(long formId) {
    requireSubmitted(formId, null);
  }

  public void requireSubmitted(long formId, Long itemId) {
    if (hasPendingSubmissions(formId, itemId)) {
      throw new IllegalArgumentException(itemId == null
          ? "本单技术资料尚未全部成功提交，或已退回待修改，暂不能核算或提交成本"
          : PublicationIssue.NOT_SUBMITTED.message());
    }
    if (!approval.awaitingApproval(formId, itemId).isEmpty()) {
      throw new IllegalArgumentException(PublicationIssue.AWAITING_APPROVAL.message());
    }
  }

  /** 报价员开始检查资料后可处理辅料归类、价格调整；此时尚未确认整单可核算。 */
  public void beginReview(long formId, long actorId) {
    beginReview(formId, actorId, null);
  }

  public void beginReview(long formId, long actorId, Long itemId) {
    requireSubmitted(formId, itemId);
    for (long flowId : assignedFlows(formId, itemId).keySet()) {
      workflows.lockFlow(flowId);
      if (workflows.refreshFinance(flowId)) {
        jdbc.update("UPDATE lp_oa_technical_flow SET finance_user_id=?,updated_at=NOW(3) WHERE id=?", actorId, flowId);
      }
    }
  }

  /** 调用方持有报价单锁；所有检查通过后才记录报价员本次采用的提交版本。 */
  public void accept(long formId, long actorId) {
    accept(formId, actorId, null);
  }

  public boolean accept(long formId, long actorId, Long itemId) {
    boolean inputsChanged = false;
    requirePublishable(formId, itemId);
    for (long flowId : assignedFlows(formId, itemId).keySet()) {
      var flow = workflows.lockFlow(flowId);
      var state = workflows.refreshSubmissions(flowId);
      if (!state.ready(itemId)) {
        throw new IllegalArgumentException(itemId == null
            ? "技术资料尚未形成完整的提交版本，请检查补录内容"
            : "本产品技术资料尚未形成完整的提交版本，请检查补录内容");
      }
      var versions = workflows.submittedVersions(flowId);
      String fingerprint = codec.canonicalHash(TechnicalDataOaWorkflowRepository.submissionBasis(versions));
      if (!state.ready(null) || !fingerprint.equals(flow.confirmedFingerprint())) {
        if (itemId != null && state.products().size() > 1) {
          var result = itemConfirmations.confirm(flowId, itemId, actorId, state, versions);
          // 本款采用后须重新检查计价树。整批确认前不发布公共包装或价格。
          inputsChanged |= result.newlyAccepted();
          if (!result.complete()) continue;
        }
        workflows.confirmFinance(flowId, fingerprint, actorId);
        inputsChanged = true;
      }
      if (acceptedPrices != null) inputsChanged |= acceptedPrices.confirmFlow(flowId);
      if (acceptedPackages != null) inputsChanged |= acceptedPackages.confirmFlow(flowId);
    }
    inputsChanged |= netWeights.confirmSubmitted(formId, itemId);
    return inputsChanged;
  }

  /** 同一规则供单产品、整单后台任务及最终成本提交使用。 */
  public void requireAccepted(long formId) {
    requireAccepted(formId, null);
  }

  public void requireAccepted(long formId, Long itemId) {
    requirePublishable(formId, itemId);
    for (long flowId : assignedFlows(formId, itemId).keySet()) {
      if (!acceptedItems(flowId).test(itemId)) throw new IllegalArgumentException(PublicationIssue.CHANGED.message());
    }
  }

  /** 最终送审只检查尚未提交成本的产品。按单读取待办与审批，每个技术流程只核对一次本轮采用记录。 */
  public Map<Long, PublicationIssue> publicationIssues(long formId, Set<Long> openItems) {
    if (openItems.isEmpty()) return Map.of();
    var issues = new HashMap<Long, PublicationIssue>();
    jdbc.queryForList(PENDING_ITEMS, Long.class, formId, null, null)
        .forEach(id -> issues.put(id, PublicationIssue.NOT_SUBMITTED));
    approval.awaitingApproval(formId, null).forEach(id -> issues.putIfAbsent(id, PublicationIssue.AWAITING_APPROVAL));
    jdbc.queryForList(PENDING_RETURNS, Long.class, formId, null, null)
        .forEach(id -> issues.putIfAbsent(id, PublicationIssue.RETURN_PENDING));
    assignedFlows(formId, null).forEach((flowId, items) -> {
      var candidates = items.stream().filter(openItems::contains).filter(id -> !issues.containsKey(id)).toList();
      if (candidates.isEmpty()) return;
      var accepted = acceptedItems(flowId);
      for (long id : candidates) if (!accepted.test(id)) issues.put(id, PublicationIssue.CHANGED);
    });
    issues.keySet().retainAll(openItems);
    return issues;
  }

  private Predicate<Long> acceptedItems(long flowId) {
    var flow = workflows.findFlow(flowId);
    if (flow == null) return id -> false;
    var versions = workflows.submittedVersions(flowId);
    if (flow.financeReady() && codec.canonicalHash(TechnicalDataOaWorkflowRepository.submissionBasis(versions))
        .equals(flow.confirmedFingerprint())) return id -> true;
    var confirmed = itemConfirmations.confirmedItems(flowId, workflows.submissionReadiness(flowId), versions);
    return id -> id != null && confirmed.test(id);
  }

  private void requirePublishable(long formId, Long itemId) {
    drawingApproval.requireForPublication(formId, itemId);
    requireSubmitted(formId, itemId);
    // 明确退回失败仍可使用原结果；发送中/回执未知时不能同时推动成本提交流程。
    if (Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS(" + PENDING_RETURNS + ")", Boolean.class, formId, itemId, itemId))) {
      throw new IllegalArgumentException(PublicationIssue.RETURN_PENDING.message());
    }
  }

  private Map<Long, List<Long>> assignedFlows(long formId, Long itemId) {
    return jdbc.query("""
        SELECT DISTINCT oa_flow_id, oa_form_item_id FROM lp_quote_tech_task t
        WHERE oa_form_id=? AND (? IS NULL OR oa_form_item_id=?)
          AND active_flag=1 AND task_status<>'UNASSIGNED' AND oa_flow_id IS NOT NULL AND NOT (%s)
        ORDER BY oa_flow_id
        """.formatted(TechnicalDataAdminDirectSave.LOCAL_ASSIGNED_PUBLISHED_SQL),
        (rs, n) -> Map.entry(rs.getLong(1), rs.getLong(2)), formId, itemId, itemId)
        .stream().collect(Collectors.groupingBy(Map.Entry::getKey, LinkedHashMap::new,
            Collectors.mapping(Map.Entry::getValue, Collectors.toList())));
  }
}
