package com.sanhua.marketingcost.integration.oa.workflow;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataModuleType;
import jakarta.validation.Validator;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/** 调试及正式分派共用的 I02 报文构造；调用方负责提供已核实的产品缺口和实际操作人。 */
@Component
public class OaTechnicalDispatchRequestBuilder {
  private final ObjectMapper json;
  private final Validator validator;
  private final OaWorkflowProperties properties;

  public OaTechnicalDispatchRequestBuilder(ObjectMapper json, Validator validator, OaWorkflowProperties properties) {
    this.json = json;
    this.validator = validator;
    this.properties = properties;
  }

  public ObjectNode build(OaTechnicalDispatchRequest command, String operatorEmployeeNo) {
    return build(command, operatorEmployeeNo, List.of());
  }

  public ObjectNode build(OaTechnicalDispatchRequest command, String operatorEmployeeNo,
      List<String> previousEmployees) {
    if (command == null) throw new IllegalArgumentException("技术分派请求不能为空");
    var violations = validator.validate(command);
    if (!violations.isEmpty()) {
      throw new IllegalArgumentException(violations.stream()
          .map(item -> item.getPropertyPath() + ": " + item.getMessage()).sorted()
          .collect(Collectors.joining("；")));
    }
    String peopleDataKey = properties.requireTechnicalPeopleDataKey(command.processCode());
    String operator = employeeNo(operatorEmployeeNo, "报价员工号");
    String requestId = command.requestId().trim();
    if (!requestId.matches("[A-Za-z0-9._:-]{1,128}")) {
      throw new IllegalArgumentException("原 OA 流程 requestId 格式不正确");
    }

    var rowIds = new HashSet<String>();
    var people = new TreeMap<String, String>();
    Map<String, List<String>> groupedProducts = new LinkedHashMap<>();
    Map<String, Long> productCounts = command.products().stream().collect(Collectors.groupingBy(
        OaTechnicalDispatchRequestBuilder::productLabel, Collectors.counting()));
    for (var product : command.products()) {
      String rowId = singleLine(product.rowId(), "产品行编号");
      String productLabel = productLabel(product);
      if (!rowIds.add(rowId)) throw new IllegalArgumentException("同一产品行不能重复分派：" + rowId);
      Map<TechnicalDataModuleType, String> owners = new HashMap<>();
      Map<String, EnumSet<TechnicalDataModuleType>> groups = new TreeMap<>();
      for (var assignment : product.assignments()) {
        String employee = employeeNo(assignment.technicianEmployeeNo(), "技术员工号");
        String name = singleLine(assignment.technicianName(), "技术员姓名");
        String oldName = people.putIfAbsent(employee, name);
        if (oldName != null && !oldName.equals(name)) {
          throw new IllegalArgumentException("同一技术员工号对应的姓名不一致：" + employee);
        }
        var modules = groups.computeIfAbsent(employee, ignored -> EnumSet.noneOf(TechnicalDataModuleType.class));
        for (String code : assignment.moduleTypes()) {
          if (!TechnicalDataModuleType.codes().contains(code)) {
            throw new IllegalArgumentException("不支持的补录模块：" + code);
          }
          var type = TechnicalDataModuleType.valueOf(code);
          String oldOwner = owners.putIfAbsent(type, employee);
          if (oldOwner != null && !oldOwner.equals(employee)) {
            throw new IllegalArgumentException("产品行 " + rowId + " 的" + type.displayName() + "分派给了不同人员");
          }
          modules.add(type);
        }
      }
      List<String> assignments = new ArrayList<>();
      for (var group : groups.entrySet()) {
        String scope = group.getValue().stream().map(TechnicalDataModuleType::displayName)
            .collect(Collectors.joining("、"));
        assignments.add(people.get(group.getKey()) + "（" + group.getKey() + "）补" + scope);
      }
      String rowLabel = productCounts.get(productLabel) > 1 ? "（明细行" + rowId + "）" : "";
      groupedProducts.computeIfAbsent(String.join("；", assignments), ignored -> new ArrayList<>())
          .add(productLabel + rowLabel);
    }

    String remark = "技术补录：" + groupedProducts.entrySet().stream()
        .map(group -> String.join("、", group.getValue()) + "：" + group.getKey() + "。")
        .collect(Collectors.joining("\n"));
    // 只合并主表人员。产品、办理人和备注只描述核算员这次选中的明细。
    var employees = new ArrayList<>(previousEmployees);
    employees.addAll(people.keySet());
    return OaTechnicalPeopleRequest.build(json, peopleDataKey, requestId, operator, employees, remark);
  }

  private static String productLabel(OaTechnicalDispatchRequest.Product product) {
    if (product.productNo() != null && !product.productNo().isBlank()) {
      return "产品" + singleLine(product.productNo(), "产品编号");
    }
    List<String> identity = new ArrayList<>();
    if (product.productModel() != null && !product.productModel().isBlank()) {
      identity.add("型号：" + description(product.productModel(), "产品型号"));
    }
    if (product.specification() != null && !product.specification().isBlank()) {
      identity.add("规格：" + description(product.specification(), "产品规格"));
    }
    if (identity.isEmpty()) {
      throw new IllegalArgumentException("产品行 " + product.rowId() + " 的料号、型号、规格至少填写一项");
    }
    return "产品（" + String.join("；", identity) + "）";
  }

  private static String description(String value, String label) {
    return singleLine(value.strip().replaceAll("\\s+", " "), label);
  }

  private static String employeeNo(String value, String label) {
    if (value == null || !value.trim().matches("[A-Za-z0-9._-]{1,64}")) {
      throw new IllegalArgumentException(label + "不能为空，须为最多64位的字母、数字、点、下划线或短横线");
    }
    return value.trim();
  }

  private static String singleLine(String value, String label) {
    String result = value.trim();
    if (result.codePoints().anyMatch(Character::isISOControl)) {
      throw new IllegalArgumentException(label + "不能包含换行或控制字符");
    }
    return result;
  }
}
