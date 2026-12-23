package com.sanhua.marketingcost.integration.oa;

import java.util.List;

/** 仅 FI-SR-005 按选项编码提交。页面、来单和本地成本快照仍使用实际月份。 */
public record OaCostValidity(String field, boolean matchByName) {
  // FI-SR-005 按 OA 固定的选项顺序编码，1、3、6 个月分别对应 0、1、2。
  public static final List<Integer> MONTHS = List.of(1, 3, 6);

  public static OaCostValidity fieldFor(String process, String businessType) {
    if (process == null) return null;
    return switch (process) {
      case "FI-SC-006" -> new OaCostValidity("cbyxqy1", true);
      case "FI-SC-020" -> new OaCostValidity("cbyxq1", true);
      case "FI-SR-005" -> new OaCostValidity("批量品".equals(businessType) ? "cbyxq" : "xpjgyxq", false);
      default -> null;
    };
  }

  public static int requireMonth(Integer month, Integer row) {
    if (month == null || !MONTHS.contains(month)) {
      throw new IllegalArgumentException("第 " + row + " 行请选择成本有效期（1、3、6 个月）");
    }
    return month;
  }

  public String content(Integer month, int row) {
    int months = requireMonth(month, row);
    return Integer.toString(matchByName ? months : MONTHS.indexOf(months));
  }
}
