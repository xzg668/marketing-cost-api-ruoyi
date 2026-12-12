package com.sanhua.marketingcost.service.electronicdrawing;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationSummary;
import java.util.LinkedHashSet;
import java.util.Set;

/** 请求及 PLM 来源核实单个未知分组的归属；只返回原始键，不改写来源证据。 */
public final class DrawingProductGroup {
  static final String NO_DETAILS = "NO_DETAILS";
  static final String NO_DETAILS_MESSAGE = "电子图库接口未返回本产品明细数据";

  private DrawingProductGroup() {}

  public static String keyFor(DrawingVerificationSummary summary, String drawingNo) {
    return keyFor(summary.data().keySet(), drawingNo, summary.plmData());
  }

  public static String keyFor(JsonNode data, String drawingNo, JsonNode plmData) {
    var keys = new LinkedHashSet<String>();
    if (data != null && data.isObject()) data.fieldNames().forEachRemaining(keys::add);
    return keyFor(keys, drawingNo, plmData);
  }

  static boolean hasNoRows(DrawingVerificationSummary summary, String drawingNo) {
    String key = keyFor(summary, drawingNo);
    if (key != null) return summary.data().get(key).params().items().isEmpty();
    return summary.data().values().stream().allMatch(group -> group.params().items().isEmpty());
  }

  static boolean hasNoRows(JsonNode data, String groupKey) {
    if (groupKey != null) return data.path(groupKey).path("params").path("items").isEmpty();
    for (JsonNode group : data) {
      if (!group.path("params").path("items").isEmpty()) return false;
    }
    return true;
  }

  private static String keyFor(Set<String> keys, String drawingNo, JsonNode plmData) {
    if (drawingNo == null || drawingNo.isBlank()) return null;
    if (keys.contains(drawingNo)) return drawingNo;
    if (keys.size() != 1) return null;
    String only = keys.iterator().next();
    if (!only.matches("_unknown_[1-9][0-9]*")
        || plmData == null || !plmData.isArray() || plmData.isEmpty()) return null;
    // 同图号的多个 PLM 历史版本仍是同一来源；空图号或另一张图不能确认归属。
    for (JsonNode source : plmData) {
      JsonNode number = source.get("drawingNo");
      if (number == null || !number.isTextual()
          || !drawingNo.trim().equalsIgnoreCase(number.textValue().trim())) return null;
    }
    return only;
  }
}
