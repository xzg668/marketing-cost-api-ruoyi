package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.dto.AuxCostItemDto;
import com.sanhua.marketingcost.dto.CostRunContext;
import com.sanhua.marketingcost.mapper.AuxCostItemMapper;
import java.math.BigDecimal;
import java.util.*;
import java.util.regex.Pattern;

/** 只扣本次 BOM 中烧结基座及其下级已计入的表面处理费，在辅料上浮前扣除。 */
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

  private static Set<String> masterBases(Set<String> codes, String unit, AuxCostItemMapper mapper) {
    var result = new HashSet<String>();
    var list = new ArrayList<>(codes);
    for (int i = 0; i < list.size(); i += 256) {
      result.addAll(mapper.sinteredBaseCodes(unit, list.subList(i, Math.min(i + 256, list.size()))));
    }
    return result;
  }

  private static void deduct(AuxCostItemDto row, List<Map<String, Object>> paths, Set<String> bases) {
    var excluded = BigDecimal.ZERO;
    var evidence = new ArrayList<String>();
    var surfacePaths = new HashSet<String>();
    String product = row.getMaterialCode();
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
    if (excluded.signum() != 0 && (row.getUnitPrice() == null || excluded.compareTo(row.getUnitPrice()) > 0))
      throw CmsCostIssue.surface(product, "应扣金额超过该项费用总额");
    if (!surfacePaths.isEmpty()) row.setExcludedSurfacePaths(Set.copyOf(surfacePaths));
    if (excluded.signum() == 0) return;
    row.setUnitPrice(row.getUnitPrice().subtract(excluded));
    row.setExcludedSurfaceAmount(excluded);
    row.setExclusionEvidence("已剔除烧结基座子树表面处理 " + excluded.toPlainString()
        + " 元（上浮前）；" + String.join("；", evidence));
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
