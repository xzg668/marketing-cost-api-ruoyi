package com.sanhua.marketingcost.dto.technicaldata;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.List;

/** Existing coded claims stay unchanged; a specification-only claim includes its actual pricing scope. */
public final class TechnicalDataPriceIdentity {
  private TechnicalDataPriceIdentity() {}

  /** Scoped effective pointer; legacy material-only reservations remain readable. */
  public static String personal(long productId,String materialKey,String organization,String businessUnit,String unit,String currency) {
    return "ROW:" + claim("",productId+"|"+materialKey,organization,businessUnit,unit,currency).substring(5);
  }

  public static String effective(String materialKey,String organization,String businessUnit,String unit,String currency) {
    return "EFF:" + claim("",materialKey,organization,businessUnit,unit,currency).substring(5);
  }

  public static String claim(String material, String specification, String organization,
      String businessUnit, String unit, String currency) {
    if (material != null && !material.isBlank()) return material.trim();
    if (specification == null || specification.isBlank()) throw new IllegalArgumentException("无料号价格缺少规格身份");
    var value = new StringBuilder("TECH_SPEC_PRICE_V1");
    for (String field : List.of(specification.trim(), organization, businessUnit, unit, currency))
      value.append('|').append(field.length()).append(':').append(field);
    try {
      // The existing 64-character claim column stores an internal key, never a fabricated material code.
      return "SPEC:" + HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
          .digest(value.toString().getBytes(StandardCharsets.UTF_8))).substring(0, 59);
    } catch (NoSuchAlgorithmException impossible) { throw new IllegalStateException(impossible); }
  }
}
