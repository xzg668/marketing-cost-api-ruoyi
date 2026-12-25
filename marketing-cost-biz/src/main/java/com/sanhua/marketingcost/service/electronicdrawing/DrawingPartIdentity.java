package com.sanhua.marketingcost.service.electronicdrawing;

/** 图纸中的空白和单独的占位符不是料号、图号或计价编号。保留真实编号内部的斜杠和连字符。 */
public final class DrawingPartIdentity {
  private DrawingPartIdentity() {}

  public static String value(String input) {
    if (input == null) return null;
    String text = input.strip();
    return switch (text) {
      case "", "/", "／", "-", "－", "—", "–" -> null;
      default -> text;
    };
  }

  public static String itemNo(String entered, String drawing, String name, String material) {
    String id = value(entered);
    if (id == null) id = value(drawing);
    return id == null ? description(name, material) : id;
  }

  /** 只用于未建档零件的人工确认和计价，不据此自动选用 U9 料号。 */
  public static String description(String name, String material) {
    String part = value(name);
    String spec = value(material);
    if (part == null) return spec;
    if (spec == null || part.equalsIgnoreCase(spec)) return part;
    return part + " · " + spec;
  }
}
