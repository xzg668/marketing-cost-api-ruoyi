package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/** 仅约束上传、参考草稿。原图库独立补价和财务查看已存版本继续使用原规则。 */
final class TechnicalBomPriceReadiness {
  private TechnicalBomPriceReadiness() {}

  static final String WAITING = "TECHNICAL_BOM_PRICE_WAITING";
  // 退回时原提交已还原到办理人的草稿。查价可读这些输入，提交仍校验当前内容及相互依赖。
  private static final Set<String> DONE = Set.of("READY", "RETURNED", "FROZEN", "SUBMITTED", "APPROVED");
  private static final List<String> INPUTS = List.of("DRAWING_BOM","MANUFACTURING","PACKAGE","AUXILIARY","SOLDER");

  static boolean active(Collection<QuoteTechModule> modules) {
    return modules.stream().anyMatch(m -> "DRAWING_BOM".equals(m.getModuleType())
        && TechnicalBomPreparationSource.isTechnical(m.getReferenceSourceType()));
  }

  static String waiting(Collection<QuoteTechModule> modules) {
    if (!active(modules)) return null;
    var missing = new ArrayList<String>();
    for (String type : INPUTS) {
      var row = modules.stream().filter(m -> type.equals(m.getModuleType())).findFirst().orElse(null);
      if (row != null && TechnicalVacuumPower.onlyPower(row.getRequirementReasonCode())) continue;
      if (row != null && ("AVAILABLE".equals(row.getSourceAvailability()) && !Integer.valueOf(1).equals(row.getRequiredFlag())
          || DONE.contains(Objects.toString(row.getModuleStatus(),"")) && row.getCurrentVersionId() != null)) continue;
      missing.add(switch (type) {
        case "DRAWING_BOM" -> "BOM";
        case "MANUFACTURING" -> "自制件用料";
        case "PACKAGE" -> "包装";
        case "AUXILIARY" -> "辅料";
        case "SOLDER" -> "焊料";
        default -> throw new IllegalStateException("未知用价资料");
      });
    }
    return missing.isEmpty() ? null : "请先补齐并保存" + String.join("、", missing) + "，系统会自动检查价格";
  }
}
