package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.mapper.OaFormMapper;
import org.springframework.util.StringUtils;

/** 商用新品和标准品／批量品优先取原单选，缺失时才使用多选首项。 */
public final class OaCostingDivision {
  private OaCostingDivision() {}

  /** 商用 006 允许缺少事业部，仅三费按国内产线处理，不补写事业部。 */
  public static boolean domesticWhenMissing(String process) {
    return "FI-SC-006".equals(process);
  }

  public static boolean usesFirstSelection(String process, String primary) {
    return !StringUtils.hasText(primary)
        && ("FI-SC-005".equals(process) || "FI-SC-006".equals(process));
  }

  public static String selectedName(String name) {
    if (name == null) return null;
    String value = name.strip();
    return value.isEmpty() || value.length() > 128 ? null : value;
  }

  /** 老版本可能只留存了原文。只读当前绑定，不回写原单、回执或已保存的成本。 */
  public static String resolve(OaForm form, OaFormMapper forms) {
    String primary = form.getSourceBusinessDivision();
    if (!"WEAVER_OA".equals(form.getSourceType()) || !usesFirstSelection(form.getProcessCode(), primary)) {
      return primary;
    }
    return selectedName(forms.firstSelectedDivision(form.getId()));
  }
}
