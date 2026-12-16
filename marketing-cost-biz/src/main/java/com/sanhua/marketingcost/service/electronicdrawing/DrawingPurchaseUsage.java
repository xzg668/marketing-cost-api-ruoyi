package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.QuoteEffectiveBomNode;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper.DrawingOccurrence;
import java.util.LinkedHashMap;
import java.util.TreeMap;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper;
import com.sanhua.marketingcost.mapper.ElectronicDrawingU9UsageMapper.DirectIssue;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.text.Normalizer;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** 图库给件数和层级，直接母件的有效 U9 发料关系给单件计价用量。 */
public final class DrawingPurchaseUsage {
  private DrawingPurchaseUsage() {}

  public record Basis(String materialNo, String unit, BigDecimal perPiece, BigDecimal actual) {}
  public record Match(DirectIssue issue, BigDecimal perPiece, BigDecimal actual) {
    Basis basis() { return new Basis(issue.materialCode(), issue.unit(), perPiece, actual); }
  }

  public static String unit(String source) {
    if (source == null) return null;
    return switch (source.strip().toLowerCase(Locale.ROOT)) {
      case "千克", "公斤", "kg" -> "千克";
      case "克", "g" -> "克";
      case "米", "m" -> "米";
      case "升", "l" -> "升";
      case "毫升", "ml" -> "毫升";
      case "平方米", "㎡", "m²" -> "平方米";
      default -> null;
    };
  }

  private static Integer shift(String from, String to) {
    if (from == null || to == null) return null;
    if (from.equals(to)) return 0;
    return switch (from + "/" + to) {
      case "毫升/升", "克/千克" -> -3;
      case "升/毫升", "千克/克" -> 3;
      default -> null;
    };
  }

  private static final Pattern VERSION = Pattern.compile("^(?:E_DRAWING[|]|SUPPLEMENT_VERSION:)([0-9]+)(?:[|][0-9]+)?$");

  private static Long sourceVersion(String key) {
    if (key == null) return null;
    var found = VERSION.matcher(key);
    return found.matches() ? Long.valueOf(found.group(1)) : null;
  }

  static Map<Long, Map<String, Long>> currentNodes(ElectronicDrawingU9UsageMapper mapper, List<String> keys) {
    var versions = keys.stream().map(DrawingPurchaseUsage::sourceVersion).filter(Objects::nonNull)
        .collect(Collectors.toSet());
    if (versions.isEmpty()) return Map.of();
    var result = new LinkedHashMap<Long, Map<String, Long>>();
    for (var row : mapper.currentNodes(versions)) {
      var current = result.computeIfAbsent(row.versionId(), unused -> new LinkedHashMap<>());
      if (current.putIfAbsent(row.sourcePath(), row.nodeId()) != null)
        throw new IllegalStateException("同一图库位置存在多个来源节点，请核对用量");
    }
    return result;
  }

  static Long nodeId(Map<Long, Map<String, Long>> current, String key, String path) {
    var version = sourceVersion(key);
    if (version != null && current.containsKey(version) && current.get(version).containsKey(path))
      return current.get(version).get(path);
    // 尚未生成合成明细的草稿及早期来源按其冻结路径定位。

    if (path == null || path.isBlank()) return null;
    int end = path.endsWith("/") ? path.length() - 1 : path.length();
    String node = path.substring(path.lastIndexOf('/', end - 1) + 1, end);
    return node.matches("ED:[0-9]+") ? Long.valueOf(node.substring(3)) : null;
  }

  /** 复用旧成功版本前也检查同一位置的现行 U9 单耗。与本成品无关的 U9 变化不影响复用。 */
  public static String revision(ElectronicDrawingU9UsageMapper mapper, List<QuoteEffectiveBomNode> nodes,
      LocalDate day) {
    var currentNodes = currentNodes(mapper, nodes.stream().filter(row -> "E_DRAWING".equals(row.getSourceBomType()))
        .map(QuoteEffectiveBomNode::getSourceBomBatchId).toList());
    var paths = new LinkedHashMap<String, DrawingOccurrence>();
    var parents = new LinkedHashMap<String, String>();
    for (var node : nodes) parents.put(node.getNodeKey(), node.getMaterialCode());
    for (var node : nodes) {
      if (!"E_DRAWING".equals(node.getSourceBomType()) || !"PURCHASE".equals(node.getEffectiveMaterialShape())
          || node.getPriceOrgCode() == null) continue;
      var id = nodeId(currentNodes, node.getSourceBomBatchId(), node.getSourceNodePath());
      String parent = parents.get(node.getParentNodeKey());
      if (id != null && parent != null)
        paths.put(node.getNodePath(), new DrawingOccurrence(id, parent, node.getMaterialCode(), node.getPriceOrgCode()));
    }
    if (paths.isEmpty()) return null;
    var originals = mapper.drawingRows(paths.values().stream().map(DrawingOccurrence::nodeId).distinct().toList())
        .stream().collect(Collectors.toMap(ElectronicDrawingSourceNode::getId, source -> source));
    var byOrg = paths.values().stream().collect(Collectors.groupingBy(DrawingOccurrence::priceOrg,
        Collectors.mapping(DrawingOccurrence::parentCode, Collectors.toSet())));
    var revisions = new TreeMap<String, String>();
    byOrg.forEach((org, codes) -> {
      var current = issues(mapper, codes, org, MaterialOrganization.fromPriceOrgCode(org).getCode(), day);
      paths.forEach((path, occurrence) -> {
        if (!org.equals(occurrence.priceOrg())) return;
        var node = originals.get(occurrence.nodeId());
        if (node == null) return;
        var selected = node.getResolvedMaterialCode() == null && "TECH_PURCHASE".equals(node.getMatchStatus())
            ? null : occurrence.materialCode();
        var found = match(node, selected, current.get(occurrence.parentCode()));
        if (found != null) revisions.put(path, found.issue().materialCode() + ":" + found.issue().unit()
            + ":" + found.actual().stripTrailingZeros().toPlainString());
      });
    });
    return revisions.isEmpty() ? null : "DRAWING_PURCHASE_U9_V1:" + revisions;
  }


  static Map<String, List<DirectIssue>> issues(ElectronicDrawingU9UsageMapper mapper,
      Collection<String> parents, String priceOrg, String materialOrg, LocalDate day) {
    if (parents.isEmpty()) return Map.of();
    return mapper.directIssues(parents, priceOrg, materialOrg, day).stream()
        .collect(Collectors.groupingBy(DirectIssue::parentCode));
  }

  public static Match match(ElectronicDrawingSourceNode node, String selectedCode, List<DirectIssue> issues) {
    if (node == null || issues == null || issues.isEmpty() || node.getQty() == null
        || node.getQty().signum() <= 0 || hasText(node.getQuantityUnit())) return null;
    var explicit = hasText(selectedCode) && !ElectronicDrawingSupplyMode.isPriceCode(selectedCode);
    if (!explicit && (!Objects.equals(node.getTechnicalItemNo(), node.getDrawingCode())
        && hasText(node.getTechnicalItemNo()) || hasText(node.getResolvedMaterialCode()))) return null;
    var matches = issues.stream().filter(issue -> explicit
        ? selectedCode.equals(issue.materialCode()) : sameDrawing(node, issue)).toList();
    if (matches.isEmpty()) return null;
    // 不同料号、同一生效日多条不同领料关系均不猜测。按查询返回的最新生效日选取。
    var first = matches.getFirst();
    if (matches.stream().anyMatch(i -> !first.materialCode().equals(i.materialCode())
        || Objects.equals(first.effectiveFrom(), i.effectiveFrom()) && !first.sourceId().equals(i.sourceId()))) return null;
    var targetUnit = unit(first.unit());
    Integer digits = shift(unit(first.issueUnit()), targetUnit);
    if (digits == null || hasText(first.stockUnit()) && shift(unit(first.stockUnit()), targetUnit) == null) return null;
    var converted = first.quantity().scaleByPowerOfTen(digits);
    var perPiece = converted.divide(first.base(), 16, RoundingMode.HALF_UP);
    var actual = node.getQty().multiply(converted).divide(first.base(), 16, RoundingMode.HALF_UP);
    return new Match(first, perPiece, actual);
  }

  private static boolean sameDrawing(ElectronicDrawingSourceNode node, DirectIssue issue) {
    String drawing = compact(node.getDrawingCode());
    if (drawing.isEmpty() || drawing.equals("/") || drawing.equals("-")
        || !compact(node.getSourceName()).equals(compact(issue.name()))) return false;
    String catalogDrawing = compact(issue.drawingNo());
    if (!catalogDrawing.isEmpty() && !drawing.equals(catalogDrawing)
        && !catalogDrawing.startsWith(drawing + "-")) return false;
    String spec = compact(issue.specification());
    // 档案规格中可能附带自己的完整图号；只剔除已核对的同图号后缀，保留尺寸、材质和等级。
    if (!catalogDrawing.isEmpty() && spec.endsWith("(" + catalogDrawing + ")"))
      spec = spec.substring(0, spec.length() - catalogDrawing.length() - 2);
    String drawingSpec = STANDARD.matcher(Objects.toString(node.getMaterial(), "")).replaceFirst("");
    return !spec.isEmpty() && spec.equals(compact(drawingSpec));
  }

  private static final Pattern STANDARD = Pattern.compile("(?iu)\\s+Q/ZSH\\s+[A-Z]\\d+\\.\\d+\\s*$");
  private static final Pattern SPACES = Pattern.compile("(?U)\\s+");
  private static final Pattern DECIMAL_ZEROS = Pattern.compile("(?<=\\d)\\.0+(?!\\d)");

  private static String compact(String input) {
    String value = Normalizer.normalize(Objects.toString(input, ""), Normalizer.Form.NFKC).toUpperCase(Locale.ROOT);
    return DECIMAL_ZEROS.matcher(SPACES.matcher(value).replaceAll("")).replaceAll("");
  }

  private static boolean hasText(String value) { return value != null && !value.isBlank(); }
}
