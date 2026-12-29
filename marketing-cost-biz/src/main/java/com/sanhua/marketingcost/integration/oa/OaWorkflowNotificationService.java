package com.sanhua.marketingcost.integration.oa;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.service.technicaldata.TechnicalScrapPublication;
import com.sanhua.marketingcost.service.technicaldata.TechnicalVacuumPublication;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 通知和可执行的业务修改一并保存；I05 提前通知先接收，等待退回接口的明确成功回执。 */
@Service
public class OaWorkflowNotificationService {
  private final OaMessageRepository messages;
  private final OaWorkflowNotificationRepository repository;
  private final OaWorkflowNotificationHandler handler;
  private final OaMessageCodec codec;
  private final TechnicalScrapPublication scrap;
  private final TechnicalVacuumPublication vacuum;

  public OaWorkflowNotificationService(OaMessageRepository messages, OaWorkflowNotificationRepository repository,
      OaWorkflowNotificationHandler handler, OaMessageCodec codec, TechnicalVacuumPublication vacuum,
      TechnicalScrapPublication scrap) {
    this.scrap = scrap;
    this.vacuum = vacuum;
    this.messages = messages; this.repository = repository; this.handler = handler; this.codec = codec;
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public JsonNode receive(OaPeer peer, String raw) {
    try (var call = OaInterfaceLog.start("I04_I08_WORKFLOW_NOTIFY")) {
      try {
        var event = OaWorkflowNotification.parse(codec.readQuotation(raw));
        call.field("sourceSystem", peer.sourceSystem()).field("environment", peer.environment())
            .field("requestId", event.requestId()).field("eventType", event.eventType())
            .field("employeeCount", event.employeeNos().size());
        var document = repository.document(peer, event.requestId());
        if (document == null) throw conflict("QUOTE_NOT_FOUND", "未找到报价需求，requestId 必须为 I01 推送的原 OA 流程 ID");
        if (!peer.businessUnits().contains(document.businessUnit())) throw conflict("FORBIDDEN_BUSINESS_UNIT", "调用方无权处理该报价单");
        repository.lockForm(document.id());
        var flow = repository.lock(peer, event.requestId());
        boolean withoutEmployees = event.technical() && event.employeeNos().isEmpty();
        var scope = handler.dispatchScope(event, document);
        boolean dispatchNotice = scope != null;
        if (event.technical() && scope == null) {
          var returning = handler.resolveReturn(event, document.id());
          var reply = returning == null && flow.appliedVersion() > 0
              ? repository.dispatchReply(flow, document.id(), codec.canonicalHash(event)) : null;
          if (reply != null) {
            call.result("IDEMPOTENT_REPLAY", null, "0");
            return codec.read(reply);
          }
          event = returning != null ? returning : handler.resolveTechnicians(event, document);
          var initialScope = handler.initialScope(event, document);
          String initialHash = codec.canonicalHash(Map.of("notice", event, "scope", initialScope));
          var initial = messages.find(peer, "NOTIFY:" + initialHash);
          if (initial != null && "PROCESSED".equals(initial.status())
              && !handler.laterReturn(initialScope, initial.id())) {
            call.result("IDEMPOTENT_REPLAY", null, "0");
            return codec.read(initial.resultJson());
          }
        }
        if (scope == null) scope = handler.scope(event, document);
        // 首次多人分派可沿用原名单。提交后的无名单新通知必须有明确的退回范围。
        if (withoutEmployees && event.employeeNos().size() > 1 && !scope.localReturn() && !scope.submissionIds().isEmpty()) {
          throw conflict("TECHNICIAN_AMBIGUOUS", "本单有多位技术员，需指定本次退回的技术员");
        }
        // 原流程 ID 不是通知 ID。按本地本轮提交范围去重，避免 I01/I04/I08 互相占用 requestId。
        String hash = codec.canonicalHash(Map.of("notice", event, "scope", scope));
        var envelope = new OaMessageCodec.Envelope(5, "NOTIFY:" + hash,
            OffsetDateTime.now().toString(), codec.readQuotation(raw), raw, codec.canonicalHash(event));
        var message = messages.receive(peer, OaMessageCodec.InterfaceType.WORKFLOW_EVENT, envelope);
        call.field("messageId", message.id()).field("formId", document.id());
        if ("PROCESSED".equals(message.status())) {
          call.result("IDEMPOTENT_REPLAY", null, "0");
          return codec.read(message.resultJson());
        }
        if (Set.of("COMPLETED", "CANCELLED", "TERMINATED").contains(flow.state())) {
          throw conflict("FLOW_CLOSED", "流程已经结束，不能再次退回或审批");
        }
        boolean applied = handler.apply(message, event, document, flow, scope, dispatchNotice);
        if (applied) {
          repository.associate(flow, message.id(), hash);
        }
        String reply = codec.write(OaWorkflowReply.success());
        if (Set.of("WAITING_HANDLER", "REJECTED").contains(messages.findById(message.id()).status())) {
          repository.acknowledgePendingReturn(message.id(), reply);
        } else {
          repository.complete(message.id(), reply);
          if (applied && "COSTING".equals(event.eventType()) && !scope.submissionIds().isEmpty()) {
            vacuum.approved(document.id());
            scrap.approved(document.id());
          }
        }
        call.result("HANDLED", null, "0");
        return codec.read(reply);
      } catch (RuntimeException exception) {
        call.failure(exception);
        throw exception;
      }
    }
  }

  /** I03 已落定实际 HTTP 回执后，处理同批次提前收到的节点通知。 */
  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public void completeSubmissionNotifications(String batchId, boolean accepted, boolean rejected) {
    if (!accepted && !rejected) return;
    for (long id : repository.pendingSubmissionNotifications(batchId)) {
      var message = messages.findById(id);
      if (rejected) repository.rejectSubmissionNotification(id);
      else {
        var event = OaWorkflowNotification.parse(codec.readQuotation(message.rawPayload()));
        var document = repository.document(message.peer(), event.requestId());
        repository.lockForm(document.id());
        if (repository.lockCurrentSubmission(batchId)) receive(message.peer(), message.rawPayload());
        else repository.rejectSubmissionNotification(id);
      }
    }
  }
  private static OaIntegrationException conflict(String code, String message) {
    return OaIntegrationException.conflict(code, message);
  }
}
