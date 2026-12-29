package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.integration.oa.*;
import com.sanhua.marketingcost.integration.oa.directory.OaPersonDirectoryProperties;
import com.sanhua.marketingcost.integration.oa.directory.OaPersonDirectoryRepository;
import com.sanhua.marketingcost.integration.oa.workflow.OaTechnicalBatchRepository;
import com.sanhua.marketingcost.integration.technicaldata.TechnicalDataOaWorkflowRepository.Flow;
import com.sanhua.marketingcost.service.SysUserService;
import java.net.URI;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 原单据、当前人员和固定页面地址的可信来源；客户端不能指定 OA 操作人。 */
@Component
public class TechnicalDataOaContext {

  public record Document(long formId, String requestId, String processCode, OaPeer peer, String rejectToNodeId) {
    boolean matches(Flow flow) {
      return flow != null && flow.oaFormId() == formId && requestId.equals(flow.externalFlowId())
          && requestId.equals(flow.documentId()) && peer.sourceSystem().equals(flow.sourceSystem())
          && peer.environment().equals(flow.environment());
    }
  }

  private final JdbcTemplate jdbc;
  private final SysUserService users;
  private final OaPersonDirectoryRepository directory;
  private final OaPersonDirectoryProperties directoryProperties;
  private final OaIntegrationProperties properties;
  private final OaMessageRepository messages;
  private final OaMessageCodec codec;
  private final OaTechnicalBatchRepository batches;

  public TechnicalDataOaContext(
    JdbcTemplate jdbc,
    SysUserService users,
    OaPersonDirectoryRepository directory,
    OaPersonDirectoryProperties directoryProperties,
    OaIntegrationProperties properties,
    OaMessageRepository messages,
    OaMessageCodec codec,
    OaTechnicalBatchRepository batches
  ) {
    this.jdbc = jdbc;
    this.users = users;
    this.directory = directory;
    this.directoryProperties = directoryProperties;
    this.properties = properties;
    this.messages = messages;
    this.codec = codec;
    this.batches = batches;
  }

  public void lockActor(TechnicalDataActor actor) {
    if (actor == null || actor.userId() == null) throw invalid(
      "当前会话不能办理单据提交"
    );
    jdbc.queryForObject(
      "SELECT user_id FROM sys_user WHERE user_id=? FOR UPDATE",
      Long.class,
      actor.userId()
    );
  }

  public Document document(long formId) {
    var rows = jdbc.queryForList(
      """
      SELECT d.external_document_id,d.source_system,d.environment,d.reject_to_node_id,f.process_code,f.business_unit_type
      FROM oa_form f JOIN lp_oa_quote_document d ON d.oa_form_id=f.id
      WHERE f.id=? AND f.deleted=0 FOR UPDATE
      """,
      formId
    );
    if (rows.size() != 1) throw invalid("此需求未关联 OA 推送的 requestId，不能向 OA 分派或提交");
    var row = rows.getFirst();
    String source = (String) row.get("source_system"),
      environment = (String) row.get("environment");
    if (
      !directoryProperties.getSourceSystem().equals(source) ||
      !directoryProperties.getEnvironment().equals(environment)
    ) {
      throw invalid("原单据的 OA 来源或环境与当前人员目录不一致");
    }
    return new Document(
      formId,
      (String) row.get("external_document_id"),
      (String) row.get("process_code"),
      new OaPeer(source, environment, Set.of((String) row.get("business_unit_type"))),
      (String) row.get("reject_to_node_id")
    );
  }

  public String operatorEmployeeNo(long userId) {
    var user = users.findIdentityById(userId);
    if (user == null || !"0".equals(user.getStatus()) || !"0".equals(user.getDelFlag())) throw invalid(
      "当前账号不存在或已停用"
    );
    String employee = user.getEmployeeNo();
    if (employee == null || employee.isBlank()) throw invalid("当前账号未维护工号，请先完善");
    return employee.trim();
  }

  /** 已收旧单可能只在 I01 原报文中保存了主表节点。按同一已接收需求取最后明确提供的值。 */
  public String rejectionNode(Document document) {
    if (document.rejectToNodeId() != null && !document.rejectToNodeId().isBlank())
      return document.rejectToNodeId();
    var originals = jdbc.queryForList("""
        SELECT m.raw_payload
        FROM lp_oa_quote_document d JOIN oa_form f ON f.id=d.oa_form_id
        JOIN lp_oa_integration_message m ON m.source_system=d.source_system AND m.environment=d.environment
          AND m.direction='INBOUND' AND m.interface_type='QUOTE_REQUEST' AND m.status='PROCESSED'
          AND m.id<=d.latest_message_id
        WHERE d.oa_form_id=? AND d.external_document_id=? AND d.source_system=? AND d.environment=?
          AND m.raw_payload->>'$.requestId'=d.external_document_id AND m.raw_payload->>'$.formNo'=f.oa_no
          AND m.raw_payload->>'$.processCode'=f.process_code
          AND (m.id=d.latest_message_id OR m.result_json->>'$.data.quoteId'=CAST(d.oa_form_id AS CHAR))
          AND (COALESCE(JSON_TYPE(m.raw_payload->'$.rejectNodeid'),'NULL')<>'NULL'
            OR COALESCE(JSON_TYPE(m.raw_payload->'$.mainData.rejectNodeid'),'NULL')<>'NULL')
        ORDER BY m.id DESC LIMIT 1
        """, String.class, document.formId(), document.requestId(),
        document.peer().sourceSystem(), document.peer().environment());
    return originals.isEmpty() ? null : OaQuotationRequestMapper.rejectionNode(codec.readQuotation(originals.getFirst()));
  }

  public String technicianEmployeeNo(long userId) {
    var identity = directory.findActiveBySystemUserId(userId);
    if (identity == null) throw invalid("所选技术员未关联有效 OA 人员工号：" + userId);
    return identity.employeeNo();
  }

  public String workbenchUrl(long formId) {
    String base = properties.getOutbound().getFrontendBaseUrl();
    try {
      URI uri = URI.create(base);
      if (
        !Set.of("http", "https").contains(uri.getScheme()) ||
        uri.getHost() == null ||
        uri.getUserInfo() != null ||
        uri.getQuery() != null ||
        uri.getFragment() != null
      ) throw new IllegalArgumentException();
    } catch (RuntimeException exception) {
      throw invalid("请配置报价系统的访问地址 integration.oa.outbound.frontend-base-url");
    }
    return base.replaceAll("/+$", "") + "/collaboration/technical-data/forms/" + formId;
  }

  /** 原办理记录只存在本地分派消息中，OA 仍接收原格式的人员栏和补录链接。 */
  Long previousRecipient(long messageId) {
    var previous = codec.read(messages.findById(messageId).rawPayload()).path("payload").get("previousRecipientId");
    return previous == null ? null : previous.longValue();
  }

  /** 子消息仅作产品/人员关联，原生报文只保存在批次中且只发送一次。 */
  public long linkMessage(
    Document document,
    String batchId,
    OaMessageCodec.InterfaceType type,
    String childKey,
    Map<String, Object> scope
  ) {
    String raw = codec.write(
      Map.of(
        "schemaVersion",
        1,
        "sourceSystem",
        document.peer().sourceSystem(),
        "environment",
        document.peer().environment(),
        "requestId",
        batchId + ":" + childKey,
        "occurredAt",
        OffsetDateTime.now().toString(),
        "payload",
        scope
      )
    );
    long id = messages.enqueue(document.peer(), type, codec.decode(raw, document.peer(), type)).id();
    batches.linkMessage(batchId, id);
    return id;
  }

  private IllegalArgumentException invalid(String message) {
    return new IllegalArgumentException(message);
  }
}
