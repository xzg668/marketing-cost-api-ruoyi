package com.sanhua.marketingcost.integration.oa.workflow;

import com.fasterxml.jackson.databind.node.ArrayNode;
import java.util.Collection;
import java.util.TreeSet;

/** OA 主表用户选择，工号按字符串传递，保留前导零。 */
final class OaPeopleField {
  private OaPeopleField() {}

  static void append(ArrayNode details, String key, Collection<String> employees) {
    var options = details.addObject().put("dataKey", key).putArray("dataOptions");
    for (String number : new TreeSet<>(employees)) {
      options.addObject().put("optionId", employeeNo(number)).put("type", "resource");
    }
  }

  static String employeeNo(String value) {
    if (value == null || !value.matches("[A-Za-z0-9._-]{1,64}")) {
      throw new IllegalArgumentException("OA 工号不能为空且必须为有效的文本编号");
    }
    return value;
  }
}
