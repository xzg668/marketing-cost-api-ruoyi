package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageReferenceResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageReferenceResponse.*;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomSourceLineDto;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.integration.oa.OaMessageCodec;
import com.sanhua.marketingcost.mapper.BomRawHierarchyMapper;
import com.sanhua.marketingcost.mapper.BomU9SourceMapper;
import com.sanhua.marketingcost.bom.U9BomBaseQuantity;
import com.sanhua.marketingcost.mapper.TechnicalDataPackageReferenceMapper;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.FormalBomReadService;
import com.sanhua.marketingcost.service.PackageMaterialMasterQuery;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Predicate;
import org.springframework.stereotype.Service;
import java.util.stream.Collectors;

/** 整套参考读取正式有效 BOM，自行录入取料品档案。 */
@Service
public class TechnicalDataPackageSourceQuery {
  private static final int MATERIAL_SEARCH_LIMIT = 50;
  private final TechnicalDataPackageReferenceMapper search;
  private final MaterialMasterRawMapper materials;
  private final FormalBomReadService formalBom;
  private final BomRawHierarchyMapper hierarchy;
  private final OaMessageCodec json;
  private final BomU9SourceMapper u9Sources;

  public TechnicalDataPackageSourceQuery(TechnicalDataPackageReferenceMapper search,
      FormalBomReadService formalBom, BomRawHierarchyMapper hierarchy, OaMessageCodec json,
      BomU9SourceMapper u9Sources, MaterialMasterRawMapper materials) {
    this.search = search; this.formalBom = formalBom; this.hierarchy = hierarchy; this.json = json;
    this.u9Sources = u9Sources;
    this.materials = materials;
  }

  public List<MaterialOption> materials(QuoteTechTask task, String keyword) {
    String query = keyword(keyword);
    var organization = MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode());
    var matches = PackageMaterialMasterQuery.findExact(materials, query, organization);
    if (matches.isEmpty()) {
      matches = materials.selectOptionsByLatestBatchKeyword(query, null, organization.getCode(), MATERIAL_SEARCH_LIMIT + 1);
      if (matches.isEmpty()) {
        var fallback = PackageMaterialMasterQuery.otherOrganization(organization);
        matches = materials.selectOptionsByLatestBatchKeyword(query, null, fallback.getCode(), MATERIAL_SEARCH_LIMIT + 1);
      }
      if (matches.size() > MATERIAL_SEARCH_LIMIT) {
        throw new IllegalArgumentException("料品档案匹配结果较多，请输入完整子件料号");
      }
    }
    return matches.stream().map(row -> new MaterialOption(row.getMaterialCode(), row.getMaterialName(),
        first(row.getMaterialModel(), row.getDrawingNo()), row.getMaterialSpec(), row.getUnit())).toList();
  }

  MaterialMasterRaw requireMaterial(QuoteTechTask task, String materialNo) {
    var organization = MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode());
    var matches = PackageMaterialMasterQuery.findExact(materials, materialNo, organization);
    if (matches.size() != 1) {
      throw new IllegalArgumentException("未找到唯一有效的包装子件料号 " + materialNo + "，请重新查询料品档案");
    }
    return matches.getFirst();
  }

  public record MaterialOption(String materialNo, String name, String model, String specification, String unit) {}

  public TechnicalDataPackageReferenceResponse references(QuoteTechTask task, QuoteTechProduct product, String keyword) {
    var selected = referenceSources(task, product, keyword(keyword));
    if (selected.isEmpty()) return new TechnicalDataPackageReferenceResponse(List.of());
    var childIds = selected.stream().flatMap(source -> source.children().stream())
        .map(Child::sourceNodeId).distinct().toList();
    var childNodes = hierarchy.selectBatchIds(childIds).stream()
        .collect(Collectors.toMap(BomRawHierarchy::getId, node -> node));
    var grouped = new LinkedHashMap<String, List<Source>>();
    for (Source source : selected) {
      grouped.computeIfAbsent(componentKey(source, childNodes), ignored -> new ArrayList<>()).add(source);
    }
    return new TechnicalDataPackageReferenceResponse(grouped.entrySet().stream().map(entry -> {
      var first = entry.getValue().getFirst(); var e = first.evidence();
      return new Component(entry.getKey(), e.parentMaterialNo(), e.parentName(), e.parentModel(),
          e.parentSpecification(), first.children().size(), List.copyOf(entry.getValue()));
    }).toList());
  }

  private List<Source> referenceSources(QuoteTechTask task, QuoteTechProduct product, String query) {
    var organization = MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode());
    var date = YearMonth.parse(product.getAccountingMonth()).atDay(1);
    var componentProducts = search.exactComponentProducts(query, organization.getPriceOrgCode(), organization.getCode(),
        task.getBusinessUnitType(), date);
    if (!componentProducts.isEmpty()) {
      return firstReference(task, product, componentProducts, e -> query.equalsIgnoreCase(e.parentMaterialNo()));
    }
    var finishedProducts = search.exactFinishedProducts(query, organization.getPriceOrgCode(), organization.getCode(),
        task.getBusinessUnitType(), date);
    if (!finishedProducts.isEmpty()) {
      String first = finishedProducts.getFirst();
      if (query.equalsIgnoreCase(first)) {
        return forProduct(task, product, first).stream().limit(1).toList();
      }
      return firstReference(task, product, finishedProducts, e -> query.equalsIgnoreCase(e.topProductModel()));
    }
    var selected = new ArrayList<Source>();
    for (String code : productCodes(task, product, query)) {
      for (Source source : forProduct(task, product, code)) {
        var e = source.evidence();
        if (!matches(query, e.topProductCode(), e.topProductName(), e.topProductModel(), e.topProductSpecification(),
            e.parentMaterialNo(), e.parentName(), e.parentModel(), e.parentSpecification())) continue;
        selected.add(source);
      }
    }
    return selected;
  }

  private List<Source> firstReference(QuoteTechTask task, QuoteTechProduct product, List<String> codes,
      Predicate<Evidence> matches) {
    return codes.stream().flatMap(code -> forProduct(task, product, code).stream())
        .filter(source -> matches.test(source.evidence())).findFirst().stream().toList();
  }

  /** 展示按组件自身的有效 BOM 归组；每个成品的保存来源证据仍独立保留。 */
  private String componentKey(Source source, Map<Long, BomRawHierarchy> childNodes) {
    var evidence = source.evidence();
    var structure = source.children().stream().map(child -> {
      var node = childNodes.get(child.sourceNodeId());
      if (node == null) throw new IllegalStateException("包装子件来源已变化，请重新查询");
      // 包装节点自身的 bomVersion 属于上层成品，组件版本应取直接子件行。
      return List.of(Objects.toString(node.getBomVersion(), ""), Objects.toString(node.getBomPurpose(), ""),
          Objects.toString(child.materialNo(), ""), Objects.toString(child.model(), ""),
          Objects.toString(child.name(), ""), Objects.toString(child.specification(), ""),
          Objects.toString(child.quantity(), ""), Objects.toString(child.unit(), ""));
    }).toList();
    return json.canonicalHash(List.of(evidence.priceOrgCode(), evidence.materialOrganizationCode(),
        evidence.parentMaterialNo(), structure));
  }

  public List<ChildOption> children(QuoteTechTask task, QuoteTechProduct product, String keyword) {
    String query = keyword(keyword);
    var result = new ArrayList<ChildOption>();
    for (String code : productCodes(task, product, query)) {
      for (Source source : forProduct(task, product, code)) {
        for (Child child : source.children()) {
          if (matches(query, child.materialNo(), child.name(), child.model(), child.specification())) {
            result.add(new ChildOption(source.evidence(), child));
          }
        }
      }
    }
    if (result.size() > 300) throw new IllegalArgumentException("包装子件结果较多，请输入更具体的料号、型号或规格");
    return List.copyOf(result);
  }

  public Source require(QuoteTechTask task, QuoteTechProduct product, Long parentId, String fingerprint) {
    if (parentId == null || parentId <= 0 || fingerprint == null) throw new IllegalArgumentException("请选择明确的包装来源");
    var parent = hierarchy.selectById(parentId);
    if (parent == null || !Objects.equals(parent.getPriceOrgCode(), task.getApplicableOrgCode())
        || parent.getBusinessUnitType() != null && !Objects.equals(parent.getBusinessUnitType(), task.getBusinessUnitType())) {
      throw new IllegalArgumentException("包装来源不存在或不属于本次组织");
    }
    var source = forProduct(task, product, parent.getTopProductCode()).stream()
        .filter(row -> Objects.equals(row.evidence().parentNodeId(), parentId)).findFirst()
        .orElseThrow(() -> new IllegalArgumentException("包装来源已失效或不再是当前 BOM 的包装节点，请重新选择"));
    if (!Objects.equals(source.evidence().fingerprint(), fingerprint)) {
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "来源 BOM 或料品资料已变化，请重新查询；本次输入仍保留");
    }
    return source;
  }

  /** 已保存的来源按业务身份核对；U9 重建可更换行号和批次，但不能改变包装内容。 */
  public Source requireSaved(QuoteTechTask task, QuoteTechProduct product, Evidence saved) {
    if (saved == null || saved.topProductCode() == null || saved.parentPath() == null
        || saved.structureFingerprint() == null || !Objects.equals(saved.priceOrgCode(), task.getApplicableOrgCode())) {
      throw new IllegalArgumentException("已保存的包装来源不完整或不属于本次组织");
    }
    var candidates = forProduct(task, product, saved.topProductCode()).stream()
        .filter(row -> Objects.equals(row.evidence().parentPath(), saved.parentPath())
            && Objects.equals(row.evidence().parentMaterialNo(), saved.parentMaterialNo())).toList();
    if (candidates.size() != 1) throw new IllegalArgumentException("包装来源已失效或无法唯一确认，请重新选择");
    var current = candidates.getFirst();
    if (!businessEvidence(saved).equals(businessEvidence(current.evidence()))) {
      throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.VERSION_CONFLICT, "来源 BOM 或料品资料已变化，请重新查询；本次输入仍保留");
    }
    return current;
  }

  private Evidence businessEvidence(Evidence e) {
    return new Evidence(null, e.topProductCode(), e.topProductName(), e.topProductModel(), e.topProductSpecification(),
        e.parentMaterialNo(), e.parentName(), e.parentModel(), e.parentSpecification(),
        e.parentQuantity() == null ? null : e.parentQuantity().stripTrailingZeros(), e.priceOrgCode(),
        e.materialOrganizationCode(), e.bomVersion(), e.bomPurpose(), null, e.parentPath(), e.structureFingerprint(), null,
        e.parentBaseQuantity() == null ? null : e.parentBaseQuantity().stripTrailingZeros());
  }

  public List<Source> forProduct(QuoteTechTask task, QuoteTechProduct product, String code) {
    return forProduct(code, product.getAccountingMonth(), task.getBusinessUnitType(), task.getApplicableOrgCode());
  }

  public List<Source> forProduct(String code, String month, String businessUnit, String priceOrg) {
    return inspectProduct(code, month, businessUnit, priceOrg).sources();
  }

  public record ProductPackaging(List<Source> sources, List<String> missingParents) {}

  public ProductPackaging inspectProduct(String code, String month, String businessUnit, String priceOrg) {
    var organization = MaterialOrganization.fromPriceOrgCode(priceOrg).toQuoteDataOrganization();
    var bom = formalBom.read(code, month, null, YearMonth.parse(month).atDay(1), organization);
    if (bom == null) throw new IllegalStateException("正式 BOM 查询未返回结果");
    if (!bom.found()) {
      if (bom.gapMessage() != null && bom.gapMessage().contains("未在 lp_bom_raw_hierarchy 找到正式 BOM")) return new ProductPackaging(List.of(), List.of());
      throw new IllegalStateException("正式 BOM 来源尚未核实：" + bom.gapMessage());
    }
    var lines = bom.lines();
    var roots = lines.stream().filter(row -> Objects.equals(row.level(), 0) && Objects.equals(code, row.materialCode())).toList();
    if (roots.size() != 1) throw new IllegalStateException("包装参考成品缺少唯一 BOM 根节点");
    var root = roots.getFirst();
    var result = new ArrayList<Source>();
    var missingParents = new ArrayList<String>();
    for (var parent : lines) {
      if (!"包装组件".equals(parent.mainCategoryName())
          || !Objects.equals(parent.priceOrgCode(), organization.priceOrgCode())
          || !Objects.equals(parent.materialOrganizationCode(), organization.materialOrganizationCode())) continue;
      var raw = hierarchy.selectById(parent.sourceRawHierarchyId());
      // 早期 U9 数据只存价格组织；已有组织映射仍能明确其业务单元。
      if (raw == null || raw.getBusinessUnitType() != null && !Objects.equals(raw.getBusinessUnitType(), businessUnit)) continue;
      var children = lines.stream().filter(child -> immediateChild(parent, child))
          .map(child -> new Child(child.sourceRawHierarchyId(), child.materialCode(), child.materialName(),
              first(child.materialModel(), child.drawingNo()), child.materialSpec(), child.qtyPerParent(), child.unit(), child.path()))
          .sorted(Comparator.comparing(Child::path)).toList();
      if (children.isEmpty()) {
        missingParents.add(parent.materialCode());
        continue;
      }
      String structure = json.canonicalHash(List.of(organization, parent.materialCode(),
          Objects.toString(parent.bomVersion(), ""), Objects.toString(parent.bomPurpose(), ""),
          children.stream().map(child -> List.of(Objects.toString(child.materialNo(), ""), Objects.toString(child.model(), ""),
              Objects.toString(child.name(), ""), Objects.toString(child.specification(), ""),
              Objects.toString(child.quantity(), ""), Objects.toString(child.unit(), ""))).toList()));
      var unsigned = new Evidence(parent.sourceRawHierarchyId(), code, root.materialName(), first(root.materialModel(), root.drawingNo()), root.materialSpec(),
          parent.materialCode(), parent.materialName(), first(parent.materialModel(), parent.drawingNo()), parent.materialSpec(),
          parent.qtyPerTop(), organization.priceOrgCode(), organization.materialOrganizationCode(), parent.bomVersion(), parent.bomPurpose(),
          raw.getBuildBatchId(), parent.path(), structure, null, U9BomBaseQuantity.read(u9Sources, raw));
      String fingerprint = json.canonicalHash(List.of(unsigned, children));
      var evidence = new Evidence(unsigned.parentNodeId(), code, unsigned.topProductName(), unsigned.topProductModel(), unsigned.topProductSpecification(),
          unsigned.parentMaterialNo(), unsigned.parentName(), unsigned.parentModel(), unsigned.parentSpecification(),
          unsigned.parentQuantity(), unsigned.priceOrgCode(), unsigned.materialOrganizationCode(), unsigned.bomVersion(),
          unsigned.bomPurpose(), unsigned.buildBatchId(), unsigned.parentPath(), structure, fingerprint, unsigned.parentBaseQuantity());
      result.add(new Source(evidence, children));
    }
    return new ProductPackaging(List.copyOf(result), List.copyOf(missingParents));
  }

  private List<String> productCodes(QuoteTechTask task, QuoteTechProduct product, String query) {
    var organization = MaterialOrganization.fromPriceOrgCode(task.getApplicableOrgCode());
    var codes = search.searchProducts(query, organization.getPriceOrgCode(), organization.getCode(),
        task.getBusinessUnitType(), YearMonth.parse(product.getAccountingMonth()).atDay(1));
    if (codes.size() > 100) throw new IllegalArgumentException("结果较多，请输入更具体的成品、组件料号或型号");
    return codes;
  }

  private boolean immediateChild(QuoteBomSourceLineDto parent, QuoteBomSourceLineDto child) {
    return TechnicalDataPackageStructure.immediateChild(
        new TechnicalDataPackageStructure.Node(parent.materialCode(), parent.parentCode(), parent.path(), parent.level(), parent.priceOrgCode()),
        new TechnicalDataPackageStructure.Node(child.materialCode(), child.parentCode(), child.path(), child.level(), child.priceOrgCode()));
  }

  private String keyword(String value) {
    if (value == null || value.isBlank() || value.trim().length() > 100) throw new IllegalArgumentException("请输入 1—100 字的查询条件");
    return value.trim();
  }
  private boolean matches(String query, String... values) {
    for (String value : values) if (value != null && value.toLowerCase(Locale.ROOT).contains(query.toLowerCase(Locale.ROOT))) return true;
    return false;
  }
  private String first(String first, String second) { return first == null || first.isBlank() ? second : first; }
}
