package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** 用同一批路径和用量系数生成及复核新树。技术用料所在分支必须保持原值。 */
final class DrawingQuantityChange {
  private DrawingQuantityChange() {}

  static BigDecimal factor(BigDecimal previous, BigDecimal current) {
    return current.divide(previous, 16, RoundingMode.HALF_UP);
  }

  static String fingerprint(String original, Map<String, BigDecimal> factors) {
    try {
      return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
          .digest((original + ":" + factors).getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException exception) {
      throw new IllegalStateException(exception);
    }
  }

  record Line(String path, String match, BigDecimal previous, BigDecimal current, boolean sameUsage) {}

  /** 只传用量有变的来源行及全部技术供货行。路径包含首尾分隔符。 */
  static boolean keepsSupplies(String original, String revised, List<Line> rows) {
    var factors = new TreeMap<String, BigDecimal>();
    var supplies = new ArrayList<String>();
    for (Line row : rows) {
      if (row.path() == null || row.previous() == null || row.current() == null) return false;
      if (row.previous().compareTo(row.current()) == 0) {
        if (!row.sameUsage()) return false;
        supplies.add(row.path());
        continue;
      }
      if (!ElectronicDrawingSourceNode.MATCH_AUTO.equals(row.match())
          || row.previous().signum() <= 0 || row.current().signum() <= 0) return false;
      if (factors.put(row.path(), factor(row.previous(), row.current())) != null) return false;
    }
    if (factors.isEmpty() || supplies.isEmpty() || !fingerprint(original, factors).equals(revised)) return false;
    return factors.keySet().stream().noneMatch(changed ->
        supplies.stream().anyMatch(path -> path.startsWith(changed) || changed.startsWith(path)));
  }
}
