package com.sanhua.marketingcost.dto;

/** 两个事业部的不锈钢炉采用不同的单班定额，不能只用材质区分。 */
public enum FurnaceType {
  PART_BRASS("部品黄铜炉"), PART_STAINLESS("部品不锈钢炉"), VALVE_STAINLESS("四通阀不锈钢炉");

  private final String label;

  FurnaceType(String label) { this.label = label; }

  public String label() { return label; }
}
