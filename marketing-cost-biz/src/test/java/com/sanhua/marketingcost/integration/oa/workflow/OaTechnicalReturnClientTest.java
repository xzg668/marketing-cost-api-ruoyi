package com.sanhua.marketingcost.integration.oa.workflow;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class OaTechnicalReturnClientTest {
  final OaWorkflowClient workflow = mock(OaWorkflowClient.class);
  final OaWorkflowProperties properties = new OaWorkflowProperties();
  final OaTechnicalReturnClient client = new OaTechnicalReturnClient(new ObjectMapper(), workflow, properties);

  @Test
  void rejectionUsesExactOaFieldAndPreservesLeadingZeros() {
    when(workflow.reject(any())).thenReturn(new OaWorkflowResult("test", OaWorkflowResult.Status.SUCCESS,
        200, "0", "成功", "00123", null, 1));
    var body = client.previewRejection("00123", "0001", "000987654321");
    assertThat(body.path("RejectToNodeid").asText()).isEqualTo("000987654321");
    assertThat(body.has("rejectNodeid")).isFalse();
    client.reject(body);
    verify(workflow).reject(eq(body));
  }

  @Test
  void savedLegacyBatchIsConvertedOnlyForDelivery() {
    when(workflow.reject(any())).thenReturn(new OaWorkflowResult("test", OaWorkflowResult.Status.SUCCESS,
        200, "0", "成功", "00123", null, 1));
    var saved = new ObjectMapper().createObjectNode().put("userid", "0001")
        .put("requestId", "00123").put("RejectToType", "0").put("rejectNodeid", "000987654321");
    var original = saved.deepCopy();
    client.reject(saved);
    verify(workflow).reject(argThat(body -> body.path("RejectToNodeid").asText().equals("000987654321")
        && !body.has("rejectNodeid") && body.path("requestId").asText().equals("00123")));
    assertThat(saved).isEqualTo(original);
  }

  @Test
  void conflictingSavedNodesCannotChooseAnotherReturnTarget() {
    var body = client.previewRejection("00123", "0001", "NODE1").put("rejectNodeid", "NODE2");
    assertThatThrownBy(() -> client.reject(body)).hasMessageContaining("节点字段冲突");
    verifyNoInteractions(workflow);
  }

  OaTechnicalReturnClient.Request request(List<OaTechnicalReturnClient.Target> targets) {
    return new OaTechnicalReturnClient.Request(
        "1137224760702033922",
        "FI-SC-005",
        "00101516",
        targets,
        "https://quote.test/technical-data/workbench?formId=1");
  }

  @ParameterizedTest
  @ValueSource(strings = {"FI-SC-005", "FI-SC-006", "FI-SC-020", "FI-SR-005"})
  void returningSavesTechniciansWithJsyWithoutConfiguration(String process) {
    var original = request(List.of(new OaTechnicalReturnClient.Target(
        "P1", List.of("NET_LOSS"), "001234", "张三", "调整净损失率")));
    var command = new OaTechnicalReturnClient.Request(original.requestId(), process,
        original.operatorEmployeeNo(), original.targets(), original.workbenchUrl());
    var body = client.preview(command);
    assertThat(body.at("/formData/dataDetails/0/dataKey").asText())
        .isEqualTo("jsy");
    assertThat(body.at("/formData/dataDetails/0/dataOptions/0/optionId").asText()).isEqualTo("001234");
    assertThat(body.path("remark").asText()).contains("退回修改", "净损失率", "调整净损失率");
    verifyNoInteractions(workflow);
  }

  @Test
  void sameTechnicianIsDeduplicatedAndRemarkContainsSelectedContentAndUrl() {
    var body =
        client.preview(
            request(
                List.of(
                    new OaTechnicalReturnClient.Target(
                        "P1", List.of("SALARY"), "001234", "张三", "工资改为2元"),
                    new OaTechnicalReturnClient.Target(
                        "P2", List.of("PACKAGE"), "001234", "张三", "核实包装用量"))));
    assertThat(body.path("userid").asText()).isEqualTo("00101516");
    assertThat(body.at("/otherParams/src").asText()).isEqualTo("save");
    assertThat(body.at("/formData/dataDetails/0/dataKey").asText()).isEqualTo("jsy");
    assertThat(body.at("/formData/dataDetails/0/dataOptions")).hasSize(1);
    assertThat(body.at("/formData/dataDetails/0/dataOptions/0/optionId").asText())
        .isEqualTo("001234");
    assertThat(body.path("remark").asText())
        .contains("产品P1", "工资改为2元", "产品P2", "核实包装用量", "https://quote.test")
        .doesNotContain("净损失率");
    verifyNoInteractions(workflow);
  }

  @ParameterizedTest
  @ValueSource(strings = {"FI-SC-005", "FI-SC-006", "FI-SC-020", "FI-SR-005"})
  void bothBusinessUnitsSaveReturnPeopleBeforeRejecting(String process) {
    var command = new OaTechnicalReturnClient.Request("FLOW-1", process, "00101516",
        List.of(new OaTechnicalReturnClient.Target("P1", List.of("PROFILE"), "001234", "张三", "修改")),
        "https://quote.test/technical-data/workbench?formId=1");
    when(workflow.submit(any())).thenReturn(new OaWorkflowResult("test", OaWorkflowResult.Status.SUCCESS,
        200, "0", "成功", "FLOW-1", null, 1));
    var body = client.preview(command);
    assertThat(body.at("/otherParams/src").asText()).isEqualTo("save");
    body.withObject("/otherParams").put("src", "submit");
    var historical = body.deepCopy();
    client.updateTechnicians(body);
    var expected = historical.deepCopy();
    expected.withObject("/otherParams").put("src", "save");
    verify(workflow).submit(expected);
    assertThat(body).isEqualTo(historical);
    assertThat(OaTechnicalPeopleRequest.build(new ObjectMapper(), "jsy", "FLOW-1", "00101516",
        List.of("001234"), "分派技术员").at("/otherParams/src").asText()).isEqualTo("submit");
  }

  @Test
  void sameLinkAndOnlyOneEmployeeForReturnedAndAdditionalProducts() {
    var request = request(List.of(
        new OaTechnicalReturnClient.Target("A", List.of("PACKAGE"), "001234", "小王", "核实包装"),
        new OaTechnicalReturnClient.Target("C", List.of("NET_LOSS"), "001234", "小王", "漏选补录", true)));
    var body = client.preview(request);
    assertThat(body.path("requestId").asText()).isEqualTo(request.requestId());
    assertThat(body.at("/otherParams/src").asText()).isEqualTo("save");
    assertThat(body.at("/formData/dataDetails/0/dataOptions")).hasSize(1);
    assertThat(body.at("/formData/dataDetails/0/dataOptions/0/optionId").asText()).isEqualTo("001234");
    assertThat(body.path("remark").asText())
        .startsWith("<a href=\"" + request.workbenchUrl() + "\">补录链接</a>\n退回补录：")
        .containsOnlyOnce("<a ").contains("产品A", "核实包装", "新增产品C", "漏选补录");
  }

  @Test
  void longAdditionListKeepsDistinctReasonsCountsAndUrlWithinOaLimit() {
    var products = new java.util.ArrayList<OaTechnicalReturnClient.Target>();
    products.add(new OaTechnicalReturnClient.Target("A", List.of("PRICE"), "001234", "小王", "核实价格"));
    for (int i = 0; i < 12; i++)
      products.add(new OaTechnicalReturnClient.Target("B-" + i, List.of("PACKAGE"), "001234", "小王", "补齐包装", true));
    var request = request(products);
    var remark = client.preview(request).path("remark").asText();
    assertThat(remark).isEqualTo("<a href=\"" + request.workbenchUrl() + "\">补录链接</a>\n"
        + "退回修改 1 个产品，新增补录 12 个产品。核实价格；补齐包装")
        .hasSizeLessThanOrEqualTo(OaWorkflowClient.REMARK_MAX_LENGTH);
    assertThatThrownBy(() -> client.preview(request(List.of(new OaTechnicalReturnClient.Target(
        "C", List.of("PACKAGE"), "001234", "小王", "补".repeat(200), true))))).hasMessageContaining("200");
    verifyNoInteractions(workflow);
  }

  @Test
  void originalReturnReasonAndLabelsCannotInjectAnotherLink() {
    var request = request(List.of(new OaTechnicalReturnClient.Target(
        "A<B", List.of("PRICE"), "001234", "小王", "核对 <a>金额 & 数量")));
    assertThat(client.preview(request).path("remark").asText())
        .startsWith("<a href=\"" + request.workbenchUrl() + "\">补录链接</a>\n退回修改：")
        .contains("A&lt;B", "&lt;a&gt;金额 &amp; 数量").containsOnlyOnce("<a ");
  }

  @Test
  void validationCannotSilentlyTruncateRequiredReturnDetails() {
    assertThatThrownBy(
            () ->
                client.preview(
                    request(
                        List.of(
                            new OaTechnicalReturnClient.Target(
                                "P1", List.of("SALARY"), "001234", "张三", "修".repeat(201))))))
        .hasMessageContaining("200");
    assertThatThrownBy(
            () ->
                client.preview(
                    request(
                        List.of(
                            new OaTechnicalReturnClient.Target(
                                "P1", List.of("INVALID"), "001234", "张三", "调整")))))
        .hasMessageContaining("板块");
    verifyNoInteractions(workflow);
  }
}
