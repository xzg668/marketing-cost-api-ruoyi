package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.dto.CostAmountComposition.Source;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** 直接取价按本次 BOM 限定范围。技术参考按参考成品自身的 CMS 路径核对，两者共用逐行扣除规则。 */
public final class SinteredBaseSurfaceCosts {
  private static final Pattern NODE = Pattern.compile("(?:^|→)([^()→;]+)\\(×[^()]+\\)");
  private static final Pattern AMOUNT = Pattern.compile("\\((-?\\d+(?:\\.\\d+)?)\\)$");

  private SinteredBaseSurfaceCosts() {}

  public record BomScope(Long itemId, String month, String repricePrepareNo) {
    public static BomScope from(CostRunContext context) {
      if (context == null || context.getOaFormItemId() == null) return null;
      boolean reprice = CostRunContext.SCENE_MONTHLY_REPRICE.equals(context.getScene());
      if (reprice && context.getPricePrepareNo() == null) return null;
      return new BomScope(context.getOaFormItemId(), context.getPricingMonth(),
          reprice ? context.getPricePrepareNo() : null);
    }
  }

  public static void apply(List<? extends AuxCostItemDto> rows, String unit, AuxCostItemMapper mapper,
      CmsCompositionReader reader, BomScope scope) {
    var surfaces = rows.stream().filter(r -> "CMS_EFFECTIVE".equals(r.getSource())
        && "cms_product_subject_cost_raw".equals(r.getSourceTable())
        && "0202".equals(r.getAuxSubjectCode()) && r.getExcludedSurfaceAmount() == null).toList();
    if (surfaces.isEmpty()) return;

    var bom = scope == null || scope.itemId() == null ? List.<AuxCostItemMapper.BomMaterial>of()
        : mapper.surfaceBom(unit, scope.itemId(), scope.month(), scope.repricePrepareNo());
    var bases = new HashSet<String>();
    var unnamed = new TreeSet<String>();
    for (var material : bom) {
      String name = material.name();
      if (name == null || name.isBlank()) unnamed.add(material.code());
      else if (name.contains("烧结基座") && !name.contains("毛坯")) bases.add(material.code());
    }
    bases.addAll(masterBases(unnamed, unit, mapper));
    if (!bom.isEmpty() && bases.isEmpty()) return;

    var sources = surfaces.stream().map(r -> CmsCostCompositions.auxiliary(r).sources().getFirst()).toList();
    var current = reader.current(unit, sources);
    for (int i = 0; i < surfaces.size(); i++) {
      var row = surfaces.get(i);
      var match = current.match(sources.get(i));
      if (match.issue() != null) throw CmsCostIssue.surface(row.getMaterialCode(), match.issue());
      // 没有保存生效树的旧版本仍按各自明细和物料档案核对。
      if (bom.isEmpty()) {
        var codes = new TreeSet<String>();
        for (var raw : match.rows()) segments((String) raw.get("path")).forEach(s -> codes.addAll(nodes(s)));
        var legacyBases = masterBases(codes, unit, mapper);
        if (!legacyBases.isEmpty()) deduct(row, match.rows(), legacyBases);
      } else {
        deduct(row, match.rows(), bases);
      }
    }
  }

  /** 参考成品和报价产品可以使用不同的烧结基座。原额留作凭据，不套用公共辅料上浮。 */
  public record Reference(BigDecimal excludedAmount, BigDecimal remainingAmount, String issue) {}

  public static Map<Source, Reference> references(String unit, Collection<Source> sources,
      AuxCostItemMapper mapper, CmsCompositionReader reader) {
    if (sources.isEmpty()) return Map.of();
    var current = reader.current(unit, sources);
    var codes = new TreeSet<String>();
    var matches = new LinkedHashMap<Source, CmsCostDetails.Match>();
    for (var source : sources) {
      var match = current.match(source);
      matches.put(source, match);
      for (var row : match.rows()) segments((String) row.get("path")).forEach(s -> codes.addAll(nodes(s)));
    }
    var bases = masterBases(codes, unit, mapper);
    var results = new HashMap<Source, Reference>();
    for (var entry : matches.entrySet()) {
      var source = entry.getKey();
      var match = entry.getValue();
      try {
        if (match.issue() != null) throw CmsCostIssue.surface(source.parentCode(), match.issue());
        var gross = new BigDecimal(source.amountYuan());
        var deduction = calculate(source.parentCode(), gross, match.rows(), bases);
        results.put(source, new Reference(deduction.amount(), gross.subtract(deduction.amount()), null));
      } catch (IllegalStateException error) {
        // 搜索可以返回多款成品，只阻断无法核实的那一款。
        results.put(source, new Reference(null, null, error.getMessage()));
      }
    }
    return results;
  }

  private static Set<String> masterBases(Set<String> codes, String unit, AuxCostItemMapper mapper) {
    var result = new HashSet<String>();
    var list = new ArrayList<>(codes);
    for (int i = 0; i < list.size(); i += 256) {
      result.addAll(mapper.sinteredBaseCodes(unit, list.subList(i, Math.min(i + 256, list.size()))));
    }
    return result;
  }

  private static void deduct(AuxCostItemDto row, List<Map<String, Object>> paths, Set<String> bases) {
    var deduction = calculate(row.getMaterialCode(), row.getUnitPrice(), paths, bases);
    if (!deduction.paths().isEmpty()) row.setExcludedSurfacePaths(deduction.paths());
    if (deduction.amount().signum() == 0) return;
    row.setUnitPrice(row.getUnitPrice().subtract(deduction.amount()));
    row.setExcludedSurfaceAmount(deduction.amount());
    row.setExclusionEvidence("已剔除烧结基座子树表面处理 " + deduction.amount().toPlainString()
        + " 元（上浮前）；" + String.join("；", deduction.evidence()));
  }

  private record Deduction(BigDecimal amount, Set<String> paths, List<String> evidence) {}

  private static Deduction calculate(String product, BigDecimal gross, List<Map<String, Object>> paths, Set<String> bases) {
    var excluded = BigDecimal.ZERO;
    var evidence = new ArrayList<String>();
    var surfacePaths = new HashSet<String>();
    for (var source : paths) {
      var segments = segments((String) source.get("path"));
      if (segments.isEmpty()) throw CmsCostIssue.surface(product, "明细未列出对应零件");
      var cents = BigDecimal.ZERO;
      for (var segment : segments) {
        if (nodes(segment).stream().noneMatch(bases::contains)) continue;
        var match = AMOUNT.matcher(segment);
        if (!match.find()) throw CmsCostIssue.surface(product, "明细缺少金额");
        cents = cents.add(new BigDecimal(match.group(1)));
        surfacePaths.add(segment);
        evidence.add("CMS #" + source.get("id") + "：" + segment);
      }
      // 原始金额为分，已含路径用量，分行转元，不能再次乘 BOM 数量。
      excluded = excluded.add(CmsCostAmounts.toYuan(cents));
    }
    if (excluded.signum() != 0 && (gross == null || excluded.compareTo(gross) > 0))
      throw CmsCostIssue.surface(product, "应扣金额超过该项费用总额");
    return new Deduction(excluded, Set.copyOf(surfacePaths), evidence);
  }

  private static List<String> segments(String path) {
    return path == null ? List.of() : Arrays.stream(path.split("[;；]")).map(String::trim)
        .filter(s -> !s.isEmpty()).toList();
  }

  private static List<String> nodes(String path) {
    var result = new ArrayList<String>();
    var matcher = NODE.matcher(path);
    while (matcher.find()) result.add(matcher.group(1).trim());
    return result;
  }
}
