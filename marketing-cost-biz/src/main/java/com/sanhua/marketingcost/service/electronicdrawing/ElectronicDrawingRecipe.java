package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.entity.ElectronicDrawingSourceNode;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import java.math.BigDecimal;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 型号配方的百分比属于图纸说明。实际采购用量须与各组分的采购单位成对保存。 */
public final class ElectronicDrawingRecipe {
  private static final Pattern PAIR = Pattern.compile("([A-Z0-9]+(?:-[A-Z0-9]+)*):([A-Z0-9]+(?:-[A-Z0-9]+)*)");
  private static final Pattern COMPONENT_SEQUENCE = Pattern.compile("(?:SAVED:)*RECIPE:[0-9]+:[12]");
  private static final Set<String> RESIN_NAMES = Set.of("聚氨酯", "聚氨酯树脂", "环氧", "环氧树脂");

  private ElectronicDrawingRecipe() {}

  public record Option(String materialNo, String name, String unit) {}
  public record Component(String model, String materialNo, String name, String unit,
      BigDecimal quantityPerParent, List<Option> candidates, String priceKey) {}
  public record Entry(String model, String materialNo, BigDecimal quantityPerParent, String unit) {
    public Entry(String model, String materialNo, BigDecimal quantityPerParent) { this(model, materialNo, quantityPerParent, null); }
  }

  public static List<String> models(ElectronicDrawingSourceNode row) {
    if (row.getResolvedMaterialCode() != null || row.supplyMode() != null) return List.of();
    return models(row.getDrawingCode(), row.getSourceName(), row.getMaterial());
  }

  public static List<String> models(String drawing, String name, String material) {
    if (DrawingPartIdentity.value(drawing) != null || !RESIN_NAMES.contains(compact(name))) return List.of();
    var text = compact(material).toUpperCase(Locale.ROOT);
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
    return models.size() == 2 && children.size() == 2 && children.stream().allMatch(child -> componentRow(child)
            && ("PURCHASE".equals(child.supplyMode()) || ElectronicDrawingSourceNode.MATCH_MANUAL.equals(child.getMatchStatus())))
        && models.stream().allMatch(model -> children.stream().anyMatch(child -> model.equals(child.getDrawingCode())));
  }

  /** 真实的装配下级仍由普通图库逻辑处理。配方行和组分不得绕过成对校验。 */
  static boolean protectedRow(ElectronicDrawingSourceNode row, List<ElectronicDrawingSourceNode> rows) {
    if (componentRow(row)) return true;
    if (models(row).isEmpty()) return false;
    return rows.stream().filter(child -> row.getSourceSequence().equals(child.getParentSourceSequence()))
        .allMatch(ElectronicDrawingRecipe::componentRow);
  }

  /** 图库的未填配方按原图顺序查档案。已保存的组分按本版子行取量，不能借用其他位置的同型号。 */
  public static Map<Long, List<Component>> groups(List<ElectronicDrawingSourceNode> rows, Set<Long> pending,
      Function<List<String>, List<MaterialMasterRaw>> lookup) {
    var children = new LinkedHashMap<String, List<ElectronicDrawingSourceNode>>();
    for (var row : rows) {
      if (row.getParentSourceSequence() != null)
        children.computeIfAbsent(row.getParentSourceSequence(), key -> new ArrayList<>()).add(row);
    }
    var recipes = new LinkedHashMap<Long, ElectronicDrawingSourceNode>();
    for (var row : rows) {
      var parts = children.getOrDefault(row.getSourceSequence(), List.of());
      if (pending.contains(row.getId()) || !parts.isEmpty() && savedGroup(row, parts)) recipes.put(row.getId(), row);
    }
    if (recipes.isEmpty()) return Map.of();
    var identifiers = recipes.values().stream().flatMap(row -> models(row).stream()).distinct().toList();
    var catalog = lookup.apply(identifiers);
    var result = new LinkedHashMap<Long, List<Component>>();
    recipes.forEach((id, row) -> {
      var saved = children.getOrDefault(row.getSourceSequence(), List.of());
      result.put(id, models(row).stream().map(model -> component(model, catalog,
          saved.stream().filter(part -> model.equals(part.getDrawingCode())).findFirst().orElse(null))).toList());
    });
    return result;
  }

  /** 图库写入和上传预览共用原图组分顺序、合法采购件和实际计价用量的校验。 */
  public static List<ElectronicDrawingSourceNode> resolve(ElectronicDrawingSourceNode parent,
      List<Component> components, List<Entry> entries, Function<String, MaterialMasterRaw> purchase) {
    if (entries == null || entries.size() != components.size()
        || entries.stream().anyMatch(Objects::isNull)) throw new IllegalArgumentException("请填写配方每个组分的料号和实际用量");
    var codes = new HashSet<String>();
    var additions = new ArrayList<ElectronicDrawingSourceNode>();
    for (var expected : components) {
      var matched = entries.stream().filter(input -> expected.model().equals(input.model())).toList();
      if (matched.size() != 1) throw new IllegalArgumentException("请分别填写原图的各个组分型号");
      var input = matched.getFirst();
      var qty = input.quantityPerParent();
      if (!validQuantity(qty)) throw new IllegalArgumentException(expected.model() + " 请填写大于零且符合精度的实际采购用量");
      boolean byModel = input.materialNo() == null || input.materialNo().isBlank();
      if (byModel && !expected.candidates().isEmpty()) throw new IllegalArgumentException(expected.model() + " 请选择当前组织的候选料号");
      var raw = byModel ? null : purchase.apply(input.materialNo().trim());
      if (!byModel && (DrawingPartIdentity.value(input.materialNo()) == null || raw == null
          || ElectronicDrawingHybridBomAssembler.Nature.parse(raw.getShapeAttr()) != ElectronicDrawingHybridBomAssembler.Nature.PURCHASE))
        throw new IllegalArgumentException(expected.model() + " 请选择当前组织的采购件料号");
      if (raw != null && !expected.candidates().isEmpty()
          && expected.candidates().stream().noneMatch(candidate -> raw.getMaterialCode().equals(candidate.materialNo()))
          && !Objects.equals(expected.materialNo(), raw.getMaterialCode()))
        throw new IllegalArgumentException(expected.model() + " 请选择对应的本组织采购料号");
      String code = byModel ? null : raw.getMaterialCode();
      String number = byModel ? expected.model() : code;
      String name = byModel ? expected.model() : raw.getMaterialName();
      String unit = byModel ? Objects.toString(input.unit(), "").trim() : raw.getUnit();
      if (!codes.add(number) || DrawingPartIdentity.value(unit) == null || unit.length() > 32
          || unit.chars().anyMatch(Character::isISOControl)) throw new IllegalArgumentException("配方组分的计价编号须各自明确且有实际采购单位");
      var child = new ElectronicDrawingSourceNode();
      child.setSupplementVersionId(parent.getSupplementVersionId());
      child.setSourceRowNo(parent.getSourceRowNo());
      child.setSourceSequence("RECIPE:" + parent.getId() + ":" + (additions.size() + 1));
      child.setParentSourceSequence(parent.getSourceSequence());
      child.setDrawingCode(expected.model());
      child.setMatchStatus("TECH_PURCHASE");
      child.setSourceName(name);
      child.setQty(qty);
      child.setQuantityUnit(unit);
      child.setMaterial(expected.model());
      child.setResolvedMaterialCode(code);
      child.setTechnicalItemNo(number);
      additions.add(child);
    }
    return List.copyOf(additions);
  }

  public static boolean validQuantity(BigDecimal qty) {
    return qty != null && qty.signum() > 0 && qty.stripTrailingZeros().scale() <= 8
        && qty.precision() - qty.scale() <= 12;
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
