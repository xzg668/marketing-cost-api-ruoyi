package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.regex.Pattern;

/** 型号配方的百分比属于图纸说明。实际采购用量须与各组分的采购单位成对保存。 */
public final class ElectronicDrawingRecipe {
  private static final Pattern PAIR = Pattern.compile("([A-Z0-9]+(?:-[A-Z0-9]+)*):([A-Z0-9]+(?:-[A-Z0-9]+)*)");
  private static final Pattern COMPONENT_SEQUENCE = Pattern.compile("(?:SAVED:)*RECIPE:[0-9]+:[12]");
  private static final java.util.Set<String> RESIN_NAMES = java.util.Set.of("聚氨酯", "聚氨酯树脂", "环氧", "环氧树脂");

  private ElectronicDrawingRecipe() {}

  public record Option(String materialNo, String name, String unit) {}
  public record Component(String model, String materialNo, String name, String unit,
      BigDecimal quantityPerParent, List<Option> candidates, String priceKey) {}
  public record Entry(String model, String materialNo, BigDecimal quantityPerParent, String unit) {
    public Entry(String model, String materialNo, BigDecimal quantityPerParent) { this(model, materialNo, quantityPerParent, null); }
  }

  public static List<String> models(ElectronicDrawingSourceNode row) {
    if (!"/".equals(row.getDrawingCode()) || row.getResolvedMaterialCode() != null || row.supplyMode() != null
        || row.getMaterial() == null || !RESIN_NAMES.contains(compact(row.getSourceName()))) return List.of();
    var text = compact(row.getMaterial()).toUpperCase(Locale.ROOT);
    int suffix = text.indexOf('=');
    var match = PAIR.matcher(suffix < 0 ? text : text.substring(0, suffix));
    if (!match.matches() || match.group(1).equals(match.group(2))
        || match.group(1).length() > 128 || match.group(2).length() > 128) return List.of();
    return List.of(match.group(1), match.group(2));
  }

  private static String compact(String text) {
    return Normalizer.normalize(Objects.toString(text, ""), Normalizer.Form.NFKC)
        .replace("\\r", "").replace("\\n", "").replaceAll("(?U)\\s+", "");
  }

  public static boolean componentRow(ElectronicDrawingSourceNode row) {
    return row.getSourceSequence() != null && COMPONENT_SEQUENCE.matcher(row.getSourceSequence()).matches();
  }

  public static boolean savedGroup(ElectronicDrawingSourceNode row, List<ElectronicDrawingSourceNode> children) {
    var models = models(row);
    return models.size() == 2 && children.size() == 2 && children.stream().allMatch(child -> componentRow(child) && "PURCHASE".equals(child.supplyMode()))
        && models.stream().allMatch(model -> children.stream().anyMatch(child -> model.equals(child.getDrawingCode())));
  }

  public static boolean matches(MaterialMasterRaw row, String model) {
    return same(row.getMaterialCode(), model) || same(row.getMaterialModel(), model) || same(row.getMaterialSpec(), model);
  }

  private static boolean same(String value, String model) {
    return Objects.toString(value, "").trim().equalsIgnoreCase(model);
  }

  public static Component component(String model, List<MaterialMasterRaw> catalog, ElectronicDrawingSourceNode saved) {
    var options = catalog.stream().filter(row -> matches(row, model))
        .map(row -> new Option(row.getMaterialCode(), row.getMaterialName(), row.getUnit())).distinct().toList();
    if (saved != null) return new Component(model, saved.getResolvedMaterialCode(), saved.getSourceName(),
        saved.getQuantityUnit(), saved.getQty(), options, saved.getResolvedMaterialCode() == null
            ? ElectronicDrawingSupplyMode.costingCode("PURCHASE", model) : saved.getResolvedMaterialCode());
    var unique = options.size() == 1 ? options.getFirst() : null;
    return new Component(model, unique == null ? null : unique.materialNo(), unique == null ? null : unique.name(),
        unique == null ? null : unique.unit(), null, options, unique == null ? null : unique.materialNo());
  }
}
