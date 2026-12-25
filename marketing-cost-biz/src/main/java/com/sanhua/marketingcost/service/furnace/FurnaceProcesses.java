package com.sanhua.marketingcost.service.furnace;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.dto.FurnaceType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/** 财务工艺表和辅料带出共用同一套零件工序标识。成品、节拍、清单用量均不参与去重。 */
public final class FurnaceProcesses {
  private FurnaceProcesses() {}

  public record Component(String drawing, String masterDrawing, String specification) {}
  private record Key(FurnaceType type, String name, String specification, String process) {
    static Key of(Part part) {
      return new Key(part.furnaceType(), normalized(part.name()), normalized(part.specification()), part.process());
    }
  }

  /** 来源按确认时间从新到旧排列。保留各报价原记录，只合并供查询和选用的行。 */
  public static List<Part> distinct(List<Part> parts) {
    var result = new LinkedHashMap<Key, Part>();
    for (var part : parts) result.putIfAbsent(Key.of(part), part);
    return List.copyOf(result.values());
  }

  public static List<Part> match(FurnaceDivision division, List<Component> components, List<Part> history) {
    var bySpec = new HashMap<String, List<Part>>();
    for (var part : history) {
      if (division.accepts(part.furnaceType())) {
        bySpec.computeIfAbsent(normalized(part.specification()), ignored -> new ArrayList<>()).add(part);
      }
    }
    var result = new LinkedHashMap<Key, Part>();
    for (var component : components) {
      // 图号命中后不再用可能被其他零件共用的规格扩充结果。
      for (var value : new String[]{component.drawing(), component.masterDrawing(), component.specification()}) {
        if (value == null || value.isBlank()) continue;
        var rows = bySpec.get(normalized(value));
        if (rows == null) continue;
        for (var part : rows) result.putIfAbsent(Key.of(part), part);
        break;
      }
    }
    return List.copyOf(result.values());
  }

  public static String normalized(String value) {
    return Objects.toString(value, "").strip().toUpperCase(Locale.ROOT);
  }
}
