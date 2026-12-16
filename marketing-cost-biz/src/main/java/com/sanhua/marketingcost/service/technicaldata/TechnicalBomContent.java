package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSelection;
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
    @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> replacements) {
  public TechnicalBomContent {
    nodes = List.copyOf(nodes);
    replacements = replacements == null ? Map.of() : Map.copyOf(replacements);
  }
  public TechnicalBomContent(int schemaVersion, String entryMode, Scope scope,
      TechnicalBomRows.Product product, List<Node> nodes, Reference reference, Upload upload,
      String absenceEvidence, LocalDateTime checkedAt) {
    this(schemaVersion, entryMode, scope, product, nodes, reference, upload, absenceEvidence, checkedAt, Map.of());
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
        absenceEvidence, checkedAt, replacements);
  }

  /** 技术补的用料由服务端重新挂接，不是参考成品可改量或换件的来源行。 */
  List<Node> sourceNodes() {
    var added = new java.util.HashSet<String>();
    for (var node : nodes) if (node.rawMaterial() != null) added.add(node.input().hierarchy() + ".1");
    return nodes.stream().filter(node -> !added.contains(node.input().hierarchy())).toList();
  }

  public Map<String, TechnicalBomSelection> selections() {
    var result = new java.util.LinkedHashMap<String, TechnicalBomSelection>();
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

  public record Node(TechnicalBomRows.Row input, String resolvedMaterialCode, String categoryCode,
      String categoryName, String costElementCode, String purchasingUnit, BigDecimal quantityPerParent,
      BigDecimal quantityPerTop, ReferenceLine reference,
      @JsonInclude(JsonInclude.Include.NON_NULL) Pending pending,
      @JsonInclude(JsonInclude.Include.NON_NULL) TechnicalBomSelection selection,
      @JsonInclude(JsonInclude.Include.NON_NULL) RawMaterial rawMaterial) {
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
    public ReferenceLine(Long hierarchyId, Long u9RowId, String sourcePath, String bomVersion,
        BigDecimal sourceChildQuantity, BigDecimal parentBaseQuantity, BigDecimal originalQuantityPerParent) {
      this(hierarchyId, u9RowId, sourcePath, bomVersion, sourceChildQuantity, parentBaseQuantity, originalQuantityPerParent, null, null);
    }
  }
  public record Upload(String fileName, String sha256, long size, String sheetName) {}
}
