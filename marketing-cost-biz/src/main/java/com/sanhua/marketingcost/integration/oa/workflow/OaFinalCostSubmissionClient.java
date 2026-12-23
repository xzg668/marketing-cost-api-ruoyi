package com.sanhua.marketingcost.integration.oa.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.integration.oa.OaInterfaceLog;
import java.math.BigDecimal;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import com.sanhua.marketingcost.integration.oa.OaCostValidity;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** I07 一次写入所选成本、有效期和下一批人员，同时提交当前核算节点。 */
@Component
public class OaFinalCostSubmissionClient {
  public record Row(Integer sourceRowIndex, String cost, String shippingFee, String businessType) {}
  public record ReviewRemark(String value) {
    public ReviewRemark {
      value = value == null ? "" : value.replaceAll("^[\\s\\p{Z}\\uFEFF]+|[\\s\\p{Z}\\uFEFF]+$", "");
      if (value.isEmpty()) throw new IllegalArgumentException("请填写评审意见。若未显示输入框，请刷新页面");
      if (value.codePointCount(0, value.length()) > OaWorkflowClient.REMARK_MAX_LENGTH) {
        throw new IllegalArgumentException("评审意见最多填写 " + OaWorkflowClient.REMARK_MAX_LENGTH + " 字");
      }
    }
  }

  private final ObjectMapper json;
  private final OaWorkflowClient workflow;
  private final OaWorkflowProperties properties;

  public OaFinalCostSubmissionClient(ObjectMapper json, OaWorkflowClient workflow, OaWorkflowProperties properties) {
    this.json = json;
    this.workflow = workflow;
    this.properties = properties;
  }

  /** 只有新品和标准品/批量品这两张商用流程需要逐个事业部办理。 */
  public static boolean routesByDivision(String processCode) {
    return "FI-SC-005".equals(processCode) || "FI-SC-006".equals(processCode);
  }

  public ObjectNode preview(String requestId, String employeeNo, String processCode, List<Row> rows) {
    return build(requestId, employeeNo, processCode, rows, List.of(), null);
  }

  /** 读取成本时可预检位置和金额，出站时只能使用本次明确选择的月份。 */
  public ObjectNode forSubmission(String requestId, String employeeNo, String processCode, List<Row> rows,
      List<String> nextEmployees, Map<Integer,Integer> monthsByRow, ReviewRemark remark) {
    if (monthsByRow == null) throw new IllegalArgumentException("请为本次提交的产品选择成本有效期");
    return build(requestId, employeeNo, processCode, rows, nextEmployees, monthsByRow)
        .put("remark", remark.value());
  }

  private ObjectNode build(String requestId, String employeeNo, String processCode, List<Row> rows,
      List<String> nextEmployees, Map<Integer,Integer> monthsByRow) {
    if (requestId == null || !requestId.matches("[A-Za-z0-9._:-]{1,100}")) {
      throw new IllegalArgumentException("缺少有效的原 OA requestId");
    }
    if (employeeNo == null || !employeeNo.matches("[A-Za-z0-9._-]{1,64}")) {
      throw new IllegalArgumentException("当前报价员未维护有效工号");
    }
    if (rows == null || rows.isEmpty()) throw new IllegalArgumentException("整单没有可提交的成本结果");
    String businessType = rows.getFirst().businessType();
    String key = costField(processCode, businessType);
    String withShippingKey = costWithShippingField(processCode, businessType);
    if ("FI-SR-005".equals(processCode)
        && rows.stream().anyMatch(row -> !Objects.equals(businessType, row.businessType()))) {
      throw new IllegalArgumentException("FI-SR-005 产品明细的业务类型不一致，请核对原报价需求单");
    }
    long subFormId = properties.requireFinalCostSubFormId(processCode, businessType);
    var body = json.createObjectNode();
    body.put("userid", employeeNo);
    body.put("requestId", requestId);
    body.putObject("otherParams").put("src", "submit");
    var details = body.putObject("formData").put("module", "workflow").putArray("dataDetails");
    if (routesByDivision(processCode) && !nextEmployees.isEmpty()) {
      if (nextEmployees.contains(employeeNo)) throw new IllegalArgumentException("下一批核算员不能包含本人");
      OaPeopleField.append(details, "cbhsy", nextEmployees);
    }
    var validity = OaCostValidity.fieldFor(processCode, businessType);
    var positions = new HashSet<Integer>();
    for (var row : rows) {
      if (row.sourceRowIndex() == null || row.sourceRowIndex() < 1) {
        throw new IllegalArgumentException("产品缺少原 OA 明细行号 rowIndex");
      }
      if (!positions.add(row.sourceRowIndex())) {
        throw new IllegalArgumentException("原 OA 明细行号重复，不能确定成本写入位置");
      }
      BigDecimal cost = amount(row.cost(), "产品核算成本");
      BigDecimal shipping = row.shippingFee() == null ? BigDecimal.ZERO : amount(row.shippingFee(), "产品运费");
      details.addObject().put("dataKey", key).put("content", row.cost())
          .put("subFormId", subFormId).put("dataIndex", row.sourceRowIndex());
      details.addObject().put("dataKey", withShippingKey).put("content", cost.add(shipping).toPlainString())
          .put("subFormId", subFormId).put("dataIndex", row.sourceRowIndex());
      if (validity != null && monthsByRow != null) {
        var content = validity.content(monthsByRow.get(row.sourceRowIndex()), row.sourceRowIndex());
        details.addObject().put("dataKey", validity.field()).put("content", content)
            .put("matchByName", validity.matchByName()).put("subFormId", subFormId).put("dataIndex", row.sourceRowIndex());
      }
    }
    return body;
  }

  private String costWithShippingField(String processCode, String businessType) {
    return switch (processCode) {
      case "FI-SC-005" -> "hyfzcbbhs";
      case "FI-SC-006" -> "zcbbhs";
      case "FI-SC-020" -> "hysfzcbbhs";
      case "FI-SR-005" -> "新品".equals(businessType) ? "hysfzcbbhs" : "zcbbhs";
      default -> throw new IllegalArgumentException("未配置该 OA 流程的含运费成本字段：" + processCode);
    };
  }

  private static BigDecimal amount(String value, String label) {
    if (value == null) throw new IllegalArgumentException(label + "缺失");
    final BigDecimal amount;
    try { amount = new BigDecimal(value); }
    catch (NumberFormatException invalid) { throw new IllegalArgumentException(label + "不是有效金额"); }
    if (amount.signum() < 0) throw new IllegalArgumentException(label + "不能为负数");
    return amount;
  }

  private String costField(String processCode, String businessType) {
    if (processCode == null) throw new IllegalArgumentException("缺少 OA 流程类型");
    return switch (processCode) {
      case "FI-SC-005" -> "zcbbhyf";
      case "FI-SC-006" -> "zcb1bhs";
      case "FI-SC-020" -> "bhysfzcbbhs";
      case "FI-SR-005" -> "新品".equals(businessType) ? "zcbbhs" : "cb1";
      default -> throw new IllegalArgumentException("未配置该 OA 流程的最终成本字段：" + processCode);
    };
  }

  public OaWorkflowResult submit(ObjectNode body) {
    try (var call = OaInterfaceLog.start("I07_FINAL_COST_SUBMISSION")) {
      var positions = new HashSet<Integer>();
      body.at("/formData/dataDetails").forEach(field -> {
        if (field.has("dataIndex")) positions.add(field.get("dataIndex").asInt());
      });
      call.business(body).field("productCount", positions.size());
      try {
        var result = workflow.submit(body);
        call.result(result.status().name(), result.httpStatus(), result.errorCode());
        return result;
      } catch (RuntimeException error) { call.failure(error); throw error; }
    }
  }
}
