package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec;
import com.sanhua.marketingcost.util.QuoteProductIdentityUtils;
import java.util.Locale;

/** Stable quotation identities for drawing parts that have no U9 material. */
public final class ElectronicDrawingSupplyMode {
  private ElectronicDrawingSupplyMode() {}

  public static String costingCode(String mode, String itemNo) {
    if ("MANUFACTURE".equals(mode)) return QuoteProductIdentityUtils.resolveCostingCode(null, null, itemNo);
    String normalized = number(itemNo).toUpperCase(Locale.ROOT);
    String prefix = switch (mode) {
      case "PURCHASE" -> "DRAW-P";
      case "OUTSOURCE" -> "DRAW-F";
      default -> throw new IllegalArgumentException("未知的图库供应方式");
    };
    String code = prefix + ":" + normalized;
    return code.length() <= 64 ? code : prefix + "#" + MonthlyPriceDocumentCodec.sha256(normalized).substring(0, 57);
  }

  public static String priceSpecification(String mode, String itemNo) {
    return switch (mode) {
      case "MANUFACTURE" -> number(itemNo);
      case "PURCHASE" -> "整件采购价 · " + number(itemNo);
      case "OUTSOURCE" -> "委外加工费 · " + number(itemNo);
      default -> throw new IllegalArgumentException("未知的图库供应方式");
    };
  }

  public static String purchaseNumber(String code, String specification) {
    return code != null && code.startsWith("DRAW-P") ? priceNumber(code, specification) : null;
  }

  /** 从保存的计价说明还原手填编号，校验身份后才可用于展示。 */
  public static String priceNumber(String code, String specification) {
    if (!isPriceCode(code) || specification == null) return null;
    boolean purchase = code.startsWith("DRAW-P");
    String prefix = purchase ? "整件采购价 · " : "委外加工费 · ";
    if (!specification.startsWith(prefix)) return null;
    String number = specification.substring(prefix.length());
    return !number.isBlank() && code.equals(costingCode(purchase ? "PURCHASE" : "OUTSOURCE", number)) ? number : null;
  }

  public static String scrapPriceSpecification(String itemNo) {
    return "图库补录废料 · " + number(itemNo);
  }

  public static boolean isPriceCode(String code) {
    return code != null && (code.startsWith("DRAW-P:") || code.startsWith("DRAW-P#")
        || code.startsWith("DRAW-F:") || code.startsWith("DRAW-F#"));
  }

  private static String number(String itemNo) {
    if (itemNo == null || itemNo.isBlank()) throw new IllegalArgumentException("请填写计价编号");
    return itemNo.trim();
  }
}
