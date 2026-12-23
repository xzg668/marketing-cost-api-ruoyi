package com.sanhua.marketingcost.service.vacuum;

/** 一台板换以报价需求单中的完整型号取满炉数。免收与尚未维护分别表示。 */
public record PlateVacuumEntry(Long id, String model, boolean required, Integer quantity) {
  public PlateVacuumEntry {
    if (model == null || model.isBlank()) throw new IllegalArgumentException("请填写产品型号");
    model = model.strip();
    if (model.length() > 255) throw new IllegalArgumentException("产品型号不能超过 255 个字符");
    if (required && (quantity == null || quantity <= 0)) {
      throw new IllegalArgumentException("满炉摆放总数量 N 必须为正整数");
    }
    if (!required) quantity = null;
  }
}
