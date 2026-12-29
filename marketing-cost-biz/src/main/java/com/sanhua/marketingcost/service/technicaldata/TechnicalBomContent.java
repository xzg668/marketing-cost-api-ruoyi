package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSelection;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomReferenceEdit;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonInclude;

/** Immutable complete technical BOM; separate from electronic-drawing node/manufacturing content. */
public record TechnicalBomContent(int schemaVersion, String entryMode, Scope scope,
    TechnicalBomRows.Product product, List<Node> nodes, Reference reference, Upload upload,
    String absenceEvidence, LocalDateTime checkedAt,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> replacements,
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, TechnicalBomReferenceEdit> edits) {
  public TechnicalBomContent {
    nodes = List.copyOf(nodes);
    replacements = replacements == null ? Map.of() : Map.copyOf(replacements);
    edits = edits == null ? Map.of() : Map.copyOf(edits);
  }
  public TechnicalBomContent(int schemaVersion, String entryMode, Scope scope,
      TechnicalBomRows.Product product, List<Node> nodes, Reference reference, Upload upload,
      String absenceEvidence, LocalDateTime checkedAt) {
    this(schemaVersion, entryMode, scope, product, nodes, reference, upload, absenceEvidence, checkedAt, Map.of(), Map.of());
  }
  /** Observation time is audit evidence, not a changed costing input. */
  public InputBasis inputBasis() {
    return new InputBasis(schemaVersion, entryMode, scope, product, nodes, reference, upload);
  }
  public record InputBasis(int schemaVersion, String entryMode, Scope scope,
      TechnicalBomRows.Product product, List<Node> nodes, Reference reference, Upload upload) {}
  public record Scope(Long oaFormItemId, String oaNo, String accountingMonth, String businessUnit,
      String priceOrgCode, String materialOrgCode, String costingProductCode) {}
  public boolean ready() {
    return !nodes.isEmpty() && nodes.stream().noneMatch(node -> node.pending() != null);
  }

  boolean classificationsKnown() {
    return nodes.stream().allMatch(node -> node.pending() == null || "RAW".equals(node.pending().kind()));
  }

  TechnicalBomContent withNodes(List<Node> expanded) {
    return new TechnicalBomContent(schemaVersion, entryMode, scope, product, expanded, reference, upload,
        absenceEvidence, checkedAt, replacements, edits);
  }

  /** 技术补的用料由服务端重新挂接，不是参考成品可改量或换件的来源行。 */
  List<Node> sourceNodes() {
    var added = new java.util.HashSet<String>();
    for (var node : nodes) if (node.rawMaterial() != null) added.add(node.input().hierarchy() + ".1");
    return nodes.stream().filter(node -> !added.contains(node.input().hierarchy())).toList();
  }

  public Map<String, TechnicalBomSelection> selections() {
    var result = new java.util.LinkedHashMap<String, TechnicalBomSelection>();
    if (upload != null) for (var excluded : upload.excluded()) {
      if (!excluded.component()) result.put(excluded.hierarchy(),
          new TechnicalBomSelection(excluded.materialCode(), null, null, null, null));
    }
    for (var node : nodes) if (node.selection() != null) result.put(node.input().hierarchy(), node.selection());
    return Map.copyOf(result);
  }

  public List<String> pendingMessages() {
    return nodes.stream().filter(node -> node.pending() != null)
        .map(node -> node.input().hierarchy() + " " + node.input().name() + "，" + node.pending().message()).toList();
  }

  public record Pending(String kind, String message, List<TechnicalBomReferenceQuery.Candidate> candidates) {
    public Pending { candidates = candidates == null ? List.of() : List.copyOf(candidates); }
    public static Pending raw() { return new Pending("RAW", "请补用料和废料", List.of()); }
  }

  /** 技术确认回收料和单件净重。直接投料决定毛重，原始单重保存在 input 中。 */
  public record ScrapChoice(String rawMaterialNo,
      @JsonInclude(JsonInclude.Include.NON_NULL)
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingScrap scrap,
      @JsonInclude(JsonInclude.Include.NON_DEFAULT) boolean noScrap,
      @JsonInclude(JsonInclude.Include.NON_NULL) BigDecimal netWeightG,
      @JsonInclude(JsonInclude.Include.NON_NULL) NetWeightChange netWeightChange) {
    public ScrapChoice {
      if (noScrap != (scrap == null)) throw new IllegalArgumentException("请确认是否有回收废料");
    }
  }

  /** 原来缺下级的自制件和已有投料的自制件共用同一条单件净重更正规则。 */
  Map<String, NetWeightChange> effectiveWeights(Map<String, NetWeightChange> adopted) {
    var result = new java.util.HashMap<>(adopted);
    for (var node : nodes) {
      var local = node.weightChange();
      if (local != null && TechnicalNetWeights.materialNumber(node.resolvedMaterialCode())) {
        result.merge(node.resolvedMaterialCode(), local, (existing, next) ->
            TechnicalDataManufacturingRules.effectiveChange(next, existing));
      }
    }
    return result;
  }

  TechnicalBomContent withScrapChoice(String hierarchy, ScrapChoice choice) {
    return withNodes(nodes.stream().map(node -> hierarchy.equals(node.input().hierarchy())
        ? node.withScrapChoice(choice) : node).toList());
  }

  /** 同一来源的同一位置才可沿用。换父件、换原料或增加其他投入时移除原选择。 */
  TechnicalBomContent retainScrapChoices(TechnicalBomContent previous) {
    if (!TechnicalBomManufacturing.sameSource(this, previous)) return this;
    var selected = new java.util.HashMap<String, Node>();
    for (var node : previous.nodes()) {
      if (node.scrapChoice() != null) selected.put(node.input().hierarchy(), node);
    }
    if (selected.isEmpty()) return this;
    var children = new java.util.HashMap<String, List<Node>>();
    for (var node : nodes) {
      var parent = TechnicalBomRows.parent(node.input().hierarchy());
      if (selected.containsKey(parent))
        children.computeIfAbsent(parent, ignored -> new java.util.ArrayList<>()).add(node);
    }
    return withNodes(nodes.stream().map(node -> {
      var path = node.input().hierarchy();
      var old = selected.get(path);
      if (old == null || node.pending() != null || node.rawMaterial() != null
          || !"制造件".equals(node.input().attribute())
          || !old.resolvedMaterialCode().equals(node.resolvedMaterialCode())) return node;
      var raw = children.getOrDefault(path, List.of());
      if (raw.size() != 1 || !"采购件".equals(raw.getFirst().input().attribute())
          || !old.scrapChoice().rawMaterialNo().equals(raw.getFirst().resolvedMaterialCode())) return node;
      return node.withScrapChoice(old.scrapChoice());
    }).toList());
  }

  public record Node(TechnicalBomRows.Row input, String resolvedMaterialCode, String categoryCode,
      String categoryName, String costElementCode, String purchasingUnit, BigDecimal quantityPerParent,
      BigDecimal quantityPerTop, ReferenceLine reference,
      @JsonInclude(JsonInclude.Include.NON_NULL) Pending pending,
      @JsonInclude(JsonInclude.Include.NON_NULL) TechnicalBomSelection selection,
      @JsonInclude(JsonInclude.Include.NON_NULL) RawMaterial rawMaterial,
      @JsonInclude(JsonInclude.Include.NON_NULL) ScrapChoice scrapChoice) {
    NetWeightChange weightChange() {
      if (scrapChoice != null) return scrapChoice.netWeightChange();
      return rawMaterial == null || rawMaterial.evidence() == null ? null : rawMaterial.evidence().netWeightChange();
    }

    BigDecimal sourceNetG() {
      return input.netWeight() == null ? null
          : TechnicalDataManufacturingUnits.sourceWeightG(input.netWeight(), input.netWeightUnit());
    }
    public Node(TechnicalBomRows.Row input, String resolvedMaterialCode, String categoryCode,
        String categoryName, String costElementCode, String purchasingUnit, BigDecimal quantityPerParent,
        BigDecimal quantityPerTop, ReferenceLine reference, Pending pending, TechnicalBomSelection selection,
        RawMaterial rawMaterial) {
      this(input, resolvedMaterialCode, categoryCode, categoryName, costElementCode, purchasingUnit,
          quantityPerParent, quantityPerTop, reference, pending, selection, rawMaterial, null);
    }

    Node withScrapChoice(ScrapChoice choice) {
      return new Node(input, resolvedMaterialCode, categoryCode, categoryName, costElementCode, purchasingUnit,
          quantityPerParent, quantityPerTop, reference, pending, selection, rawMaterial, choice);
    }

    public Node(TechnicalBomRows.Row input, String resolvedMaterialCode, String categoryCode,
        String categoryName, String costElementCode, String purchasingUnit, BigDecimal quantityPerParent,
        BigDecimal quantityPerTop, ReferenceLine reference, Pending pending, TechnicalBomSelection selection) {
      this(input, resolvedMaterialCode, categoryCode, categoryName, costElementCode, purchasingUnit,
          quantityPerParent, quantityPerTop, reference, pending, selection, null);
    }
    Node withMaterial(RawMaterial material) {
      return new Node(input, resolvedMaterialCode, categoryCode, categoryName, costElementCode, purchasingUnit,
          quantityPerParent, quantityPerTop, reference, null, selection, material);
    }

    public Node(TechnicalBomRows.Row input, String resolvedMaterialCode, String categoryCode,
        String categoryName, String costElementCode, String purchasingUnit, BigDecimal quantityPerParent,
        BigDecimal quantityPerTop, ReferenceLine reference) {
      this(input, resolvedMaterialCode, categoryCode, categoryName, costElementCode, purchasingUnit,
          quantityPerParent, quantityPerTop, reference, null, null);
    }
  }
  public record Reference(String productCode, String productName, String model, String specification,
      String materialOrgCode, String priceOrgCode, String purpose, List<String> versions,
      LocalDate effectiveDate, String fingerprint) {
    public Reference { versions = List.copyOf(versions); }
  }
  public record ReferenceLine(Long hierarchyId, Long u9RowId, String sourcePath, String bomVersion,
      BigDecimal sourceChildQuantity, BigDecimal parentBaseQuantity, BigDecimal originalQuantityPerParent,
      String priceOrgCode, String materialOrgCode) {
    ReferenceLine withoutRowIds() {
      return new ReferenceLine(null, null, sourcePath, bomVersion, sourceChildQuantity, parentBaseQuantity,
          originalQuantityPerParent, priceOrgCode, materialOrgCode);
    }

    public ReferenceLine(Long hierarchyId, Long u9RowId, String sourcePath, String bomVersion,
        BigDecimal sourceChildQuantity, BigDecimal parentBaseQuantity, BigDecimal originalQuantityPerParent) {
      this(hierarchyId, u9RowId, sourcePath, bomVersion, sourceChildQuantity, parentBaseQuantity, originalQuantityPerParent, null, null);
    }
  }
  /** 规则排除不参与计价。重新校验原表时仍需知道技术员确认的料号，组分由原配方提供。 */
  public record Excluded(String hierarchy, String name, String materialCode, boolean component) {}
  public record Upload(String fileName, String sha256, long size, String sheetName,
      @JsonInclude(JsonInclude.Include.NON_EMPTY) List<Excluded> excluded) {
    public Upload {
      excluded = excluded == null ? List.of() : List.copyOf(excluded);
    }
    public Upload(String fileName, String sha256, long size, String sheetName) {
      this(fileName, sha256, size, sheetName, List.of());
    }
  }
}
