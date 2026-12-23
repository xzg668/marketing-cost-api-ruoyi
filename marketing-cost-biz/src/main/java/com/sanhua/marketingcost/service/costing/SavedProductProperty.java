package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.CostRunCostItem;
import java.util.regex.Pattern;

/** 从本版调整后制造成本读取实际采用的属性，忽略“原属性”等说明。 */
public final class SavedProductProperty {
  private static final Pattern ATTRIBUTE = Pattern.compile("(?:^|[；;])\\s*属性=([^；;]+)");

  private SavedProductProperty() {}

  public static String fromAdjustment(CostRunCostItem adjustment) {
    if (adjustment.getRemark() == null) return null;
    var matcher = ATTRIBUTE.matcher(adjustment.getRemark());
    String attribute = null;
    while (matcher.find()) {
      String value = matcher.group(1).trim();
      if (!value.isEmpty()) attribute = value;
    }
    return attribute;
  }
}
