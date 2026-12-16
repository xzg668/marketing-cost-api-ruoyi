package com.sanhua.marketingcost.integration.oa.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.integration.oa.OaInterfaceLog;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleType;
import java.net.URI;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;
import org.springframework.web.util.HtmlUtils;

/** I05 仅负责退回说明和原生报文；负责人、范围及编辑权限由业务服务校验。 */
@Component
public class OaTechnicalReturnClient {
  public record Target(
      String productNo, List<String> modules, String employeeNo, String name, String reason, boolean added) {
    public Target(String productNo, List<String> modules, String employeeNo, String name, String reason) {
      this(productNo, modules, employeeNo, name, reason, false);
    }
  }

  public record Request(
      String requestId,
      String processCode,
      String operatorEmployeeNo,
      List<Target> targets,
      String workbenchUrl) {}

  private final ObjectMapper json;
  private final OaWorkflowClient workflow;
  private final OaWorkflowProperties properties;

  public OaTechnicalReturnClient(ObjectMapper json, OaWorkflowClient workflow, OaWorkflowProperties properties) {
    this.json = json;
    this.workflow = workflow;
    this.properties = properties;
  }

  public ObjectNode preview(Request request) {
    if (request == null || request.targets() == null || request.targets().isEmpty()) {
      throw new IllegalArgumentException("请选择需要退回的产品和板块");
    }
    String url = request.workbenchUrl();
    try {
      var uri = URI.create(url);
      if (!List.of("http", "https").contains(uri.getScheme())
          || uri.getHost() == null
          || uri.getUserInfo() != null
          || uri.getFragment() != null) throw new IllegalArgumentException();
    } catch (RuntimeException invalid) {
      throw new IllegalArgumentException("补录工作台地址无效");
    }
    var employees = new TreeSet<String>();
    boolean withAdditions = request.targets().stream().anyMatch(Target::added);
    String description =
        (withAdditions ? "退回补录：" : "退回修改：")
            + request.targets().stream()
                .map(
                    target -> {
                      if (target.modules() == null
                          || target.modules().isEmpty()
                          || !TechnicalDataModuleType.codes().containsAll(target.modules())) {
                        throw new IllegalArgumentException("退回板块无效");
                      }
                      employees.add(line(target.employeeNo(), "技术员工号"));
                      String modules =
                          target.modules().stream()
                              .distinct()
                              .sorted(
                                  java.util.Comparator.comparingInt(
                                      TechnicalDataModuleType::orderOf))
                              .map(code -> TechnicalDataModuleType.valueOf(code).displayName())
                              .collect(Collectors.joining("、"));
                      return (target.added() ? "新增产品" : "产品")
                          + line(target.productNo(), "产品")
                          + " "
                          + modules
                          + "（"
                          + line(target.name(), "负责人")
                          + "）："
                          + line(target.reason(), "退回原因");
                    })
                .collect(Collectors.joining("；"))
            + "。";
    String link = OaTechnicalPeopleRequest.workbenchLink(url);
    String remark = HtmlUtils.htmlEscape(description, "UTF-8") + "\n" + link;
    // 多产品的完整明细保留在原表单。OA 有 200 字限制，优先保留原因和原链接。
    if (remark.codePointCount(0, remark.length()) > OaWorkflowClient.REMARK_MAX_LENGTH) {
      long added = request.targets().stream().filter(Target::added).count();
      String reasons = request.targets().stream().map(target -> target.reason().trim()).distinct()
          .collect(Collectors.joining("；"));
      String counts = "退回修改 " + (request.targets().size() - added) + " 个产品"
          + (withAdditions ? "，新增补录 " + added + " 个产品" : "");
      remark = counts + "。" + HtmlUtils.htmlEscape(reasons, "UTF-8") + "\n" + link;
    }
    OaWorkflowClient.validateRemark(remark);
    var body = OaTechnicalPeopleRequest.build(
        json,
        properties.requireTechnicalPeopleDataKey(request.processCode()),
        request.requestId(),
        request.operatorEmployeeNo(),
        employees,
        remark);
    return markAsSave(body);
  }

  private static ObjectNode markAsSave(ObjectNode request) {
    request.withObject("/otherParams").put("src", "save");
    return request;
  }

  public ObjectNode previewRejection(String requestId, String employeeNo, String rejectToNodeId) {
    if (rejectToNodeId == null || !rejectToNodeId.matches("[A-Za-z0-9._:-]{1,128}")) {
      throw new IllegalArgumentException("原 OA 报价需求未提供有效的 rejectNodeid，不能退回，请先核实需求推送");
    }
    return json.createObjectNode().put("userid", line(employeeNo, "报价员工号"))
        .put("requestId", line(requestId, "原OA流程ID"))
        .put("RejectToType", "0").put("RejectToNodeid", rejectToNodeId);
  }

  public OaWorkflowResult updateTechnicians(ObjectNode body) {
    try (var call = OaInterfaceLog.start("I05_UPDATE_TECHNICIANS")) {
      // 兼容发布前准备的退回报文，仅在发给 OA 的副本上采用本次办理方式。
      var request = markAsSave(body.deepCopy());
      call.business(request);
      var result = workflow.submit(request);
      call.result(result.status().name(), result.httpStatus(), result.errorCode());
      return result;
    }
  }

  public OaWorkflowResult reject(ObjectNode body) {
    // 已失败批次保存了旧协议字段；仅转换本次发送副本，保留原节点值与历史报文。
    ObjectNode request = body.deepCopy();
    var legacyNode = request.remove("rejectNodeid");
    if (legacyNode != null) {
      if (request.has("RejectToNodeid") && !request.get("RejectToNodeid").equals(legacyNode)) {
        throw new IllegalArgumentException("退回记录的节点字段冲突，请核实原请求");
      }
      request.set("RejectToNodeid", legacyNode);
    }
    try (var call = OaInterfaceLog.start("I05_TECHNICAL_RETURN")) {
      call.business(request);
      var result = workflow.reject(request);
      call.result(result.status().name(), result.httpStatus(), result.errorCode());
      return result;
    }
  }

  private static String line(String value, String label) {
    if (value == null || value.isBlank() || value.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException(label + "不能为空或包含控制字符");
    }
    return value.trim();
  }
}
