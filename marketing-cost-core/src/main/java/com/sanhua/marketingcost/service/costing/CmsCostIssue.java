package com.sanhua.marketingcost.service.costing;

import java.util.regex.Pattern;

/** 核算提示仅说明受影响的费用和处理办法。历史任务沿用原始记录，读取时转换旧提示。 */
public final class CmsCostIssue {
  private static final Pattern OLD_SURFACE =
      Pattern.compile("表面处理来源路径缺失或不匹配：(.+?) #\\d+");
  private static final Pattern OLD_SHAPE = Pattern.compile("料号(.+?)的CMS来源明细归属不一致");
  private static final String ACTION = "请联系系统管理员核对并同步成本明细，再重新核算。";

  private CmsCostIssue() {}

  public static IllegalStateException surface(String product, String reason) {
    return new IllegalStateException("产品 " + product + " 的表面处理费（辅料）" + reason
        + "，无法确定烧结基座应扣除的金额。" + ACTION);
  }

  public static IllegalStateException shape(String product, String fee, String reason) {
    return new IllegalStateException("产品 " + product + " 的" + fee + reason
        + "。零件改为外购或委外后，无法确定应扣除的自制费用。" + ACTION);
  }

  public static String display(String message) {
    if (message == null) return null;
    var surface = OLD_SURFACE.matcher(message);
    if (surface.matches()) {
      return "产品 " + surface.group(1) + " 上次未能核对表面处理费（辅料）。请重新核算。"
          + "若仍提示明细有误，请联系系统管理员核对成本数据。";
    }
    var shape = OLD_SHAPE.matcher(message);
    if (shape.matches()) {
      return "产品 " + shape.group(1) + " 的工资或辅料明细与产品或月份不符，无法确定改为外购或委外后应扣的费用。"
          + ACTION;
    }
    return message;
  }
}
