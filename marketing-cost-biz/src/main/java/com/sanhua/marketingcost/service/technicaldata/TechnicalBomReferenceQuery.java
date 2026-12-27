package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.bom.U9BomBaseQuantity;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomSourceLineDto;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.BomU9SourceMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.FormalBomReadService;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Component;

/** Exact selected finished product -> existing standard-branch reader -> parent-relative input. */
@Component
public class TechnicalBomReferenceQuery {
  private final FormalBomReadService formal;
  private final MaterialMasterRawMapper materials;
  private final BomRawHierarchyMapper hierarchy;
  private final BomU9SourceMapper u9;
  private final TechnicalBomSubtree subtrees;
  private final OaMessageCodec json;
  public TechnicalBomReferenceQuery(FormalBomReadService formal, MaterialMasterRawMapper materials,
      BomRawHierarchyMapper hierarchy, BomU9SourceMapper u9, OaMessageCodec json, TechnicalBomSubtree subtrees) {
    this.subtrees = subtrees;
    this.formal = formal; this.materials = materials; this.hierarchy = hierarchy; this.u9 = u9; this.json = json;
  }
  public record Candidate(String code, String name, String model, String specification,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String unit,
      @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL) String attribute) {
    public Candidate(String code, String name, String model, String specification) {
      this(code, name, model, specification, null, null);
    }
  }
  public record Result(TechnicalBomRows.Product product, List<TechnicalBomRows.Row> rows,
      TechnicalBomContent.Reference evidence, Map<String, TechnicalBomContent.ReferenceLine> sourceLines,
      List<QuoteBomSourceLineDto> formalLines) {
    public Result {
      rows = List.copyOf(rows);
      sourceLines = Map.copyOf(sourceLines);
      formalLines = List.copyOf(formalLines);
    }
  }
  public List<Candidate> search(QuoteBomReadContext context, String keyword) {
    String query = text(keyword);
    if (query == null || query.length() > 128) throw new IllegalArgumentException("请输入1至128字的名称、型号或料号");
    return materials.selectTechnicalBomOptions(query, context.materialOrganizationCode()).stream()
        .map(row -> new Candidate(row.getMaterialCode(), row.getMaterialName(), row.getMaterialModel(),
            row.getMaterialSpec(), row.getUnit(), attribute(row.getShapeAttr())))
        .distinct().toList();
  }
  public Result read(QuoteBomReadContext context, String code) {
    return read(context, code, false);
  }

  private Result read(QuoteBomReadContext context, String code, boolean replacement) {
    code = text(code);
    if (code == null) throw new IllegalArgumentException("请选择明确的成品料号");
    var master = uniqueMaterial(code, context.materialOrganizationCode());
    var result = formal.readReference(code, context.accountingMonth(), "主制造", context.bomEffectiveDate(), context.organization());
    if (result == null) throw new IllegalStateException("成品BOM读取未返回结论");
    if (replacement && !result.found() && "未在 lp_bom_raw_hierarchy 找到正式 BOM".equals(result.gapMessage()))
      return null;
    if (!result.found()) throw new IllegalArgumentException("该成品没有可参考的适用BOM：" + Objects.toString(result.gapMessage(), "请核实月份、组织和用途"));
    var lines = result.lines();
    if (lines == null || lines.size() < 2 || lines.size() > TechnicalBomRows.MAX_ROWS + 1) throw new IllegalArgumentException("成品BOM为空或超过5000条子件");
    final String selectedCode = code;
    var roots = lines.stream().filter(line -> Objects.equals(line.level(), 0) && Objects.equals(line.materialCode(), selectedCode)).toList();
    if (roots.size() != 1) throw new IllegalArgumentException("参考成品BOM须有唯一根节点");
    var root = roots.getFirst();
    Map<String, QuoteBomSourceLineDto> paths = new LinkedHashMap<>();
    for (var line : lines) {
      if (line.path() == null || line.level() == null || paths.putIfAbsent(path(line.path()), line) != null)
        throw new IllegalArgumentException("参考BOM路径缺失或重复，请核实来源");
      var organization = com.sanhua.marketingcost.enums.MaterialOrganization.fromPriceOrgCode(line.priceOrgCode());
      if (!Objects.equals(organization.getCode(), line.materialOrganizationCode()))
        throw new IllegalArgumentException("参考BOM的价格组织与物料组织不一致");
    }
    Map<String, List<QuoteBomSourceLineDto>> children = new HashMap<>();
    for (var line : lines) {
      if (line == root) continue;
      String parentPath = parentPath(line.path());
      var parent = paths.get(parentPath);
      if (parent == null || parent.level() + 1 != line.level() || !Objects.equals(parent.materialCode(), line.parentCode()))
        throw new IllegalArgumentException("参考BOM父子关系不完整：" + line.path());
      children.computeIfAbsent(parentPath, ignored -> new ArrayList<>()).add(line);
    }
    children.values().forEach(values -> values.sort(Comparator.comparing(QuoteBomSourceLineDto::sortSeq, Comparator.nullsLast(Integer::compareTo))
        .thenComparing(QuoteBomSourceLineDto::path)));
    var output = new ArrayList<TechnicalBomRows.Row>();
    Map<String, TechnicalBomContent.ReferenceLine> evidence = new LinkedHashMap<>();
    var sources = loadSources(lines.stream().filter(line -> line != root).toList());
    append(root, "", children, output, evidence, sources, 0);
    if (output.size() != lines.size() - 1) throw new IllegalArgumentException("参考BOM存在不连通节点");
    output = expandLeaves(context, output, evidence);
    var product = new TechnicalBomRows.Product(code, master.getMaterialName(), master.getMaterialModel(), master.getMaterialSpec());
    // 按生效日选版本。重导生成的主键和展示行号只作追溯，业务路径、顺序、版本和用量均参与比较。
    var facts = lines.stream().sorted(Comparator.comparing(QuoteBomSourceLineDto::path))
        .map(TechnicalBomReferenceQuery::businessLine).toList();
    var quantities = new LinkedHashMap<String, TechnicalBomContent.ReferenceLine>();
    evidence.forEach((key, line) -> quantities.put(key, line.withoutRowIds()));
    String fingerprint = json.dataFingerprint(List.of(context.organization(), facts, output, quantities));
    var source = new TechnicalBomContent.Reference(code, master.getMaterialName(), master.getMaterialModel(), master.getMaterialSpec(),
        context.materialOrganizationCode(), context.priceOrgCode(), "主制造", lines.stream().map(QuoteBomSourceLineDto::bomVersion).filter(Objects::nonNull).distinct().sorted().toList(), context.bomEffectiveDate(), fingerprint);
    return new Result(product, output, source, evidence, lines);
  }

  private static QuoteBomSourceLineDto businessLine(QuoteBomSourceLineDto line) {
    return new QuoteBomSourceLineDto(null, null, line.level(), line.topProductCode(), line.parentCode(),
        line.materialCode(), line.materialName(), line.materialSpec(), line.materialModel(), line.drawingNo(),
        line.shapeAttr(), line.mainCategoryCode(), line.mainCategoryName(), line.unit(), line.sourceCategory(),
        line.costElementCode(), line.bomPurpose(), line.bomVersion(), line.qtyPerParent(), line.qtyPerTop(),
        line.parentBaseQty(), line.path(), line.sortSeq(), null, null, line.manualFlag(), line.priceOrgCode(),
        line.materialOrganizationCode(), line.childType(), line.alternativeGroupKey());
  }

  /** 旧网页首次选用时，仍需核实当前明细。 */
  boolean matchesPreviousReference(QuoteBomReadContext context, Result current, String expected) {
    return json.dataFingerprint(List.of(context.organization(),
        current.formalLines(), current.rows(), current.sourceLines())).equals(expected);
  }

  boolean purchased(String code, String materialOrganization) {
    return "采购件".equals(attribute(uniqueMaterial(code, materialOrganization).getShapeAttr()));
  }

  private record Sources(TechnicalBomMaterials materials, Map<Long, BomRawHierarchy> hierarchy,
      Map<Long, BomU9Source> u9, Map<Long, BigDecimal> bases) {}

  private Sources loadSources(List<QuoteBomSourceLineDto> lines) {
    var catalog = new TechnicalBomMaterials();
    for (var line : lines) catalog.add(line.materialOrganizationCode(), line.materialCode());
    catalog.load(materials);
    var rawIds = lines.stream().map(QuoteBomSourceLineDto::sourceRawHierarchyId).filter(Objects::nonNull).distinct().toList();
    var raw = new HashMap<Long, BomRawHierarchy>();
    if (!rawIds.isEmpty()) for (var row : hierarchy.selectBatchIds(rawIds)) raw.put(row.getId(), row);
    var u9Ids = lines.stream().map(QuoteBomSourceLineDto::sourceU9BomId).filter(Objects::nonNull).distinct().toList();
    var originals = new HashMap<Long, BomU9Source>();
    if (!u9Ids.isEmpty()) for (var row : u9.selectBatchIds(u9Ids)) originals.put(row.getId(), row);
    return new Sources(catalog, raw, originals, U9BomBaseQuantity.readAll(u9, raw.values()));
  }

  private void append(QuoteBomSourceLineDto parent, String parentHierarchy, Map<String, List<QuoteBomSourceLineDto>> children,
      List<TechnicalBomRows.Row> output, Map<String, TechnicalBomContent.ReferenceLine> evidence, Sources sources, int depth) {
    if (depth >= TechnicalBomRows.MAX_DEPTH) throw new IllegalArgumentException("参考BOM层级超过限制");
    var values = children.getOrDefault(path(parent.path()), List.of());
    for (int index = 0; index < values.size(); index++) {
      var line = values.get(index);
      String key = parentHierarchy.isEmpty() ? String.valueOf(index + 1) : parentHierarchy + "." + (index + 1);
      var master = uniqueMaterial(line.materialCode(), sources.materials().candidates(line.materialOrganizationCode(), line.materialCode()));
      var raw = sources.hierarchy().get(line.sourceRawHierarchyId());
      if (raw == null || !Objects.equals(raw.getMaterialCode(), line.materialCode())
          || !Objects.equals(raw.getBomVersion(), line.bomVersion()))
        throw new IllegalArgumentException("参考BOM原始行已变化：" + line.materialCode());
      var source = sources.u9().get(line.sourceU9BomId());
      if (line.sourceU9BomId() != null && source == null) throw new IllegalArgumentException("参考BOM原始用量行已不存在：" + line.materialCode());
      BigDecimal original = line.qtyPerParent(), base = sources.bases().get(raw.getId());
      if (source != null) {
        if (!Objects.equals(source.getPriceOrgCode(), raw.getPriceOrgCode())
            || !Objects.equals(source.getParentMaterialNo(), parent.materialCode())
            || !Objects.equals(source.getChildMaterialNo(), line.materialCode())
            || !Objects.equals(source.getBomVersion(), line.bomVersion())
            || !Objects.equals(source.getImportBatchId(), raw.getSourceImportBatchId()))
          throw new IllegalArgumentException("参考BOM原始用量依据归属不一致：" + line.materialCode());
        original = source.getQtyPerParent(); base = source.getParentBaseQty();
      }
      BigDecimal relative = relative(original, base);
      String attribute = attribute(line.shapeAttr());
      BigDecimal net = netWeight(master);
      output.add(new TechnicalBomRows.Row(output.size() + 2, key, line.materialCode(), line.materialName(), line.materialModel(), line.materialSpec(),
          relative, line.unit(), attribute, master.getGlobalSeg4Material(), net, net == null ? "" : "g"));
      evidence.put(key, new TechnicalBomContent.ReferenceLine(line.sourceRawHierarchyId(), line.sourceU9BomId(), line.path(), line.bomVersion(), original, base, relative,
          line.priceOrgCode(), line.materialOrganizationCode()));
      append(line, key, children, output, evidence, sources, depth + 1);
    }
  }
  record Replacement(TechnicalBomRows.Row row, List<TechnicalBomRows.Row> children,
      Map<String, TechnicalBomContent.ReferenceLine> lines) {}

  Replacement catalogBranch(QuoteBomReadContext context, String path, BigDecimal quantity, String code) {
    if (text(code) == null) throw new IllegalArgumentException("请选择明确的料号");
    var master = uniqueMaterial(code.trim(), context.materialOrganizationCode());
    String shape = attribute(master.getShapeAttr());
    if (!List.of("采购件", "制造件", "委外加工件").contains(Objects.toString(shape, "")))
      throw new IllegalArgumentException("所选料号没有明确的采购、制造或委外属性：" + master.getMaterialCode());
    BigDecimal net = netWeight(master);
    var row = new TechnicalBomRows.Row(0, path, master.getMaterialCode(),
        master.getMaterialName(), master.getMaterialModel(), master.getMaterialSpec(), quantity,
        master.getUnit(), shape, master.getGlobalSeg4Material(), net, net == null ? "" : "g");
    if ("采购件".equals(shape)) return new Replacement(row, List.of(), Map.of());
    var branch = read(context, master.getMaterialCode(), true);
    if (branch == null) {
      var lines = new LinkedHashMap<String,TechnicalBomContent.ReferenceLine>();
      var children = extraChildren(context, row, "", lines);
      return new Replacement(row, children, lines);
    }
    return new Replacement(row, branch.rows(), branch.sourceLines());
  }
  /** 参考成品有完整下级时原样保留，只有叶子制造件再查本组织的当前子 BOM。 */
  private ArrayList<TechnicalBomRows.Row> expandLeaves(QuoteBomReadContext context,
      List<TechnicalBomRows.Row> rows, Map<String,TechnicalBomContent.ReferenceLine> evidence) {
    var parents = new java.util.HashSet<String>();
    for (var row : rows) parents.add(TechnicalBomRows.parent(row.hierarchy()));
    var expanded = new ArrayList<TechnicalBomRows.Row>();
    for (var row : rows) {
      expanded.add(row);
      if (parents.contains(row.hierarchy()) || row.quantity().signum() == 0
          || !TechnicalBomSubtree.needsMaterial(row.attribute(), null)) continue;
      var line = evidence.get(row.hierarchy());
      var org = Objects.equals(line.priceOrgCode(), context.priceOrgCode()) ? context
          : new QuoteBomReadContext(context.oaFormId(),context.oaFormItemId(),context.oaNo(),context.accountingMonth(),
              context.businessUnitType(),context.productCode(),context.productName(),context.productSpec(),context.productModel(),
              line.priceOrgCode(),line.materialOrgCode(),context.bomEffectiveDate(),context.scanAt());
      expanded.addAll(extraChildren(org, row, row.hierarchy(), evidence));
      if (expanded.size() > TechnicalBomRows.MAX_ROWS) throw new IllegalArgumentException("参考 BOM 展开后超过 5000 个节点");
    }
    return expanded;
  }

  private List<TechnicalBomRows.Row> extraChildren(QuoteBomReadContext context, TechnicalBomRows.Row row, String prefix,
      Map<String, TechnicalBomContent.ReferenceLine> evidence) {
    var source = subtrees.lookup(context, row.materialCode());
    if (source == null) throw new IllegalArgumentException(row.name() + " 未能核实 U9 下级，请重新检查");
    var catalog = subtrees.catalog(context, source.nodes().stream().map(node -> node.materialCode()).distinct().toList());
    var parent = new TechnicalBomContent.Node(row, row.materialCode(), null, null, null, row.unit(),
        row.quantity(), row.quantity(), null);
    var result = new ArrayList<TechnicalBomRows.Row>();
    for (var node : subtrees.children(context, parent, source, catalog)) {
      var input = node.input();
      String suffix = input.hierarchy().substring(row.hierarchy().length() + 1);
      String path = prefix.isEmpty() ? suffix : prefix + "." + suffix;
      result.add(new TechnicalBomRows.Row(row.lineNo(),path,input.materialCode(),input.name(),input.model(),
          input.specification(),input.quantity(),input.unit(),input.attribute(),input.material(),input.netWeight(),input.netWeightUnit()));
      var line = node.reference();
      evidence.put(path, new TechnicalBomContent.ReferenceLine(line.hierarchyId(), line.u9RowId(), line.sourcePath(),
          line.bomVersion(),line.sourceChildQuantity(),line.parentBaseQuantity(),line.originalQuantityPerParent(),
          context.priceOrgCode(),context.materialOrganizationCode()));
    }
    return result;
  }

  static String attribute(String shape) {
    return switch (Objects.toString(shape, "")) {
      case "委外件", "委外", "委外加工", "OUTSOURCE" -> "委外加工件";
      case "制造", "自制件", "MANUFACTURE" -> "制造件";
      case "采购", "外购件", "PURCHASE" -> "采购件";
      case "虚拟", "VIRTUAL" -> "虚拟件";
      default -> shape;
    };
  }
  static BigDecimal netWeight(MaterialMasterRaw master) {
    String value = text(master.getGlobalSeg3TheoreticalNetWeight());
    if (value == null) return null;
    try { return new BigDecimal(value); }
    catch (NumberFormatException ignored) { return null; }
  }

  static BigDecimal relative(BigDecimal child, BigDecimal base) {
    if (child == null || child.signum() < 0 || base != null && base.signum() <= 0) throw new IllegalArgumentException("参考BOM用量不能为负数，母件底数须大于零");
    // With an ODS line use its original quantity/base. Without one, DWD quantity already means per direct parent.
    return base == null ? child : child.divide(base, 12, RoundingMode.HALF_UP).stripTrailingZeros();
  }
  private MaterialMasterRaw uniqueMaterial(String code, String organization) {
    return uniqueMaterial(code, materials.selectByLatestBatchAndCodes(List.of(code), null, organization));
  }
  private static MaterialMasterRaw uniqueMaterial(String code, List<MaterialMasterRaw> found) {
    if (found.size() != 1) throw new IllegalArgumentException("料号在当前组织没有唯一有效档案：" + code);
    return found.getFirst();
  }
  private static String text(String value) { return value == null || value.isBlank() ? null : value.trim(); }
  private static String path(String value) { return value == null ? null : value.replaceAll("/+$", ""); }
  private static String parentPath(String value) { value = path(value); int last = value.lastIndexOf('/'); return last < 0 ? null : value.substring(0, last); }
}
