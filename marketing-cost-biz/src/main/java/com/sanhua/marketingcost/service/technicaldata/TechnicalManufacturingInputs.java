package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.MakePartUsage;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import com.sanhua.marketingcost.service.settlement.BomScrapMappingGap;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 将技术版本的单件制造输入绑定到真实图库节点路径，供既有结算和制造件计算共同读取。 */
@Service
public class TechnicalManufacturingInputs {
  private final TechnicalBomCostingInputs completeBom;
  private final TechnicalNetWeights netWeights;
  private final TechnicalDataCostingSources sources;
  private final TechnicalDataVersionContentCodec codec;
  private final QuoteBomSupplementDetailMapper details;
  private final ElectronicDrawingManufacturingInputs drawingInputs;
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse;
  public TechnicalManufacturingInputs(TechnicalDataCostingSources sources,
      TechnicalDataVersionContentCodec codec, QuoteBomSupplementDetailMapper details,
      ElectronicDrawingManufacturingInputs drawingInputs,
      com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse,
      TechnicalBomCostingInputs completeBom, TechnicalNetWeights netWeights) {
    this.netWeights = netWeights;
    this.completeBom = completeBom;
    this.drawingReuse = drawingReuse;
    this.sources = sources;
    this.codec = codec;
    this.details = details;
    this.drawingInputs = drawingInputs;
  }

  public Map<String, Input> byParentPath(Long itemId, String month) {
    var selected = sources.preparationSources(itemId, month, Set.of("DRAWING_BOM", "MANUFACTURING"));
    return byParentPath(itemId,month,selected);
  }

  public Map<String,Input> byParentPath(Long itemId,String month,Map<String,TechnicalDataCostingSources.Source> selected) {
    return byParentPath(itemId, month, selected, null);
  }

  /** A partial drawing has request-local details until the complete tree can be composed. */
  public Map<String,Input> byParentPath(Long itemId,String month,Map<String,TechnicalDataCostingSources.Source> selected,
      java.util.List<QuoteBomSupplementDetail> previewDetails) {
    return previewInputs(itemId, month, selected, previewDetails, Set.of());
  }

  Map<String,Input> previewInputs(Long itemId, String month, Map<String,TechnicalDataCostingSources.Source> selected,
      java.util.List<QuoteBomSupplementDetail> previewDetails, Set<Long> deferredRawParents) {
    var full = selected.get("DRAWING_BOM");
    if (full != null && codec.technicalBom(full.version()) != null) return completeBom.read(full);
    var result = new LinkedHashMap<>(drawingInputs.read(selected.get("DRAWING_BOM")));
    result.putAll(drawingReuse.costingInputs(itemId, month));
    var source = selected.get("MANUFACTURING");
    if (source == null) return Map.copyOf(result);
    var content = codec.manufacturing(source.version());
    if (content != null && !content.makePartUsages().isEmpty() && (!Objects.equals(itemId, source.product().getOaFormItemId())
        || !Objects.equals(month, source.product().getAccountingMonth()))) {
      content = new com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing(
          content.items(), content.evidence(), content.supplies());
    }
    if ("DRAFT".equals(source.version().getVersionStatus())) {
      var issues = TechnicalDataManufacturingRules.drawingRawIssues(content);
      if (!issues.isEmpty()) throw new IllegalArgumentException(issues.getFirst());
    }
    var issues = TechnicalDataManufacturingRules.validate(content, source.product());
    if (!issues.isEmpty()) throw new IllegalArgumentException(String.join("；", issues));
    var rows = previewDetails != null ? previewDetails :
        details.selectList(
            Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
                .eq(QuoteBomSupplementDetail::getSupplementVersionId, content.evidence().drawingSourceVersionId()));
    var published = netWeights.findAll(source.task().getBusinessUnitType(), source.task().getApplicableOrgCode(),
        content.items().stream().map(RawMaterial::parentMaterialNo).toList());
    previewInputs(content, source.version().getId(), rows, previewDetails == null ? Set.of() : deferredRawParents)
        .forEach((path, input) -> result.put(path, input.withAdoptedWeight(published)));
    return Map.copyOf(result);
  }

  public Map<String,Input> byParentPath(
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing content,
      Long versionId,java.util.List<QuoteBomSupplementDetail> rows) {
    return previewInputs(content, versionId, rows, Set.of());
  }

  Map<String,Input> previewInputs(
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing content,
      Long versionId, java.util.List<QuoteBomSupplementDetail> rows, Set<Long> deferredRawParents) {
    var result=new LinkedHashMap<String,Input>();
    for (var use : content.makePartUsages()) {
      var material = use.material();
      if (!Objects.equals(material.sourceVersionId(), content.evidence().drawingSourceVersionId())
          || rows.stream().noneMatch(row -> use.parentPath().equals(row.getPath())
              && material.parentMaterialNo().equals(row.getMaterialCode())))
        throw new IllegalArgumentException("自制件位置已变化，请重新核实用料：" + material.parentMaterialNo());
      String key = MakePartUsage.key(use.parentPath(), use.originalMaterialNo());
      if (result.putIfAbsent(key, new Input(versionId, use.parentPath(), material, false, false, use.originalMaterialNo())) != null)
        throw new IllegalArgumentException("同一自制件的投料位置重复");
    }
    var submittedPaths = new java.util.HashSet<String>();
    for (var material : content.items()) {
      var parents =
          rows.stream()
              .filter(
                  row ->
                      Objects.equals(
                              row.getSourceElectronicNodeId(), Long.valueOf(material.parentSourceNodeId()))
                          && Objects.equals(row.getMaterialCode(), material.parentMaterialNo()))
              .toList();
      // 只暂缓本轮预览中被整支移除的原料。已出现的父件仍须唯一，且料号、用量及单位必须一致。
      if (parents.isEmpty() && deferredRawParents.contains(Long.valueOf(material.parentSourceNodeId()))
          && rows.stream().noneMatch(row -> Objects.equals(row.getSourceElectronicNodeId(), Long.valueOf(material.parentSourceNodeId()))))
        continue;
      if (parents.size() != 1)
        throw new IllegalArgumentException("制造件补录找不到唯一图库节点：" + material.parentSourceNodeId());
      var parent = parents.getFirst();
      requireRawRelation(rows, parent, material);
      if (!submittedPaths.add(parent.getPath())) throw new IllegalArgumentException("制造件补录节点重复");
      result.put(parent.getPath(), new Input(versionId, parent.getPath(), material, content.supplies().stream()
          .anyMatch(n -> n.sourceNodeId().toString().equals(material.parentSourceNodeId()))));
    }
    return Map.copyOf(result);
  }

  private void requireRawRelation(
      java.util.List<QuoteBomSupplementDetail> rows,
      QuoteBomSupplementDetail parent,
      RawMaterial material) {
    if (parent.getPath() == null || !parent.getPath().endsWith("/") || parent.getLevel() == null) {
      throw new IllegalArgumentException("制造件图库节点路径不完整，请重新检查 BOM");
    }
    var children =
        rows.stream()
            .filter(
                row ->
                    Objects.equals(row.getParentCode(), parent.getMaterialCode())
                        && row.getPath() != null
                        && row.getPath().startsWith(parent.getPath())
                        && Objects.equals(row.getLevel(), parent.getLevel() + 1))
            .toList();
    // 一个制造节点只接受一条原材料关系；不能用任意一条相同料号掩盖重复或变更的结构。
    if (children.size() != 1
        || !Objects.equals(children.getFirst().getMaterialCode(), material.rawMaterialNo())) {
      throw new IllegalArgumentException("制造件补录原料与当前图库 BOM 不一致，须有唯一原材料节点");
    }
    var raw = children.getFirst();
    if (!Objects.equals(raw.getUnit(), material.unit())
        || !matchesRawQuantity(raw, raw.getQtyPerParent(), material.quantityPerParent())) {
      throw new IllegalArgumentException("制造件原料单位或单件用量与已确认补录不一致，请核实受影响的制造件");
    }
    if (parent.getQtyPerTop() == null
        || !matchesRawQuantity(raw, raw.getQtyPerTop(), parent.getQtyPerTop().multiply(material.quantityPerParent()))) {
      throw new IllegalArgumentException("制造件原料总用量与父件数量不一致，请重新检查 BOM");
    }
  }

  /** 补录保留原值。仅已入库的 TECH_RAW 明细按 DECIMAL(20,8) 分别存放单件和总量。 */
  public static boolean matchesRawQuantity(QuoteBomSupplementDetail raw, BigDecimal actual, BigDecimal confirmed) {
    if (actual == null || confirmed == null || actual.signum() <= 0) return false;
    if (actual.compareTo(confirmed) == 0) return true;
    return raw.getId() != null && "TECH_RAW".equals(raw.getNodeSourceType())
        && actual.compareTo(confirmed.setScale(8, RoundingMode.HALF_UP)) == 0;
  }

  public Input forParent(BomCostingRow parent,TechnicalBomCalculationInput input) {
    if(input==null) return forParent(parent);
    var value=input.manufacturing().get(parent.getPath());
    if(value!=null && !Objects.equals(value.material().parentMaterialNo(),parent.getMaterialCode()))
      throw new IllegalArgumentException("临时制造件身份与结算节点不一致");
    return value;
  }
  public java.util.List<com.sanhua.marketingcost.entity.BomU9Source> completeBomChildren(
      BomCostingRow parent,TechnicalBomCalculationInput input) {
    if(input==null) return completeBomChildren(parent);
    return input.completeBom()==null?null:completeBom.children(input.completeBom(),0L,parent.getPath());
  }

  // 一个备价场景内按产品行和月份复用完整的路径表。图库路径只在对应产品范围内唯一。
  public static final class Read {
    private record ProductPeriod(Long itemId, String month) {}
    private final Map<ProductPeriod, Map<String, Input>> paths = new java.util.HashMap<>();
    private final Map<ProductPeriod, java.util.Optional<TechnicalDataCostingSources.Source>> drawings =
        new java.util.HashMap<>();
  }

  public Input forParent(BomCostingRow parent) {
    return forParentInPlan(parent, new Read());
  }

  /** 在过滤后的自制件明细上按原投料定位，不替换同料号的兄弟件或其他产品。 */
  public Input forUsage(BomCostingRow parent, String originalMaterialNo, TechnicalBomCalculationInput preview, Read read) {
    if (parent == null || parent.getOaFormItemId() == null) return null;
    var inputs = preview == null ? paths(parent, read) : preview.manufacturing();
    var input = inputs.get(MakePartUsage.key(parent.getPath(), originalMaterialNo));
    if (input != null && !Objects.equals(input.material().parentMaterialNo(), parent.getMaterialCode()))
      throw new IllegalArgumentException("自制件用料与当前结算节点不一致");
    return input;
  }

  private Map<String, Input> paths(BomCostingRow parent, Read read) {
    var key = new Read.ProductPeriod(parent.getOaFormItemId(), parent.getPeriodMonth());
    return read.paths.computeIfAbsent(key, k -> byParentPath(k.itemId(), k.month()));
  }

  public Input forParentInPlan(BomCostingRow parent, Read read) {
    if (parent == null || parent.getOaFormItemId() == null) return null;
    var input = paths(parent, read).get(parent.getPath());
    if (input != null
        && !Objects.equals(input.material().parentMaterialNo(), parent.getMaterialCode())) {
      throw new IllegalArgumentException("制造件计价对象与技术节点不一致");
    }
    return input;
  }

  public java.util.List<com.sanhua.marketingcost.entity.BomU9Source> completeBomChildren(BomCostingRow parent) {
    return completeBomChildrenInPlan(parent, new Read());
  }

  public java.util.List<com.sanhua.marketingcost.entity.BomU9Source> completeBomChildrenInPlan(
      BomCostingRow parent, Read read) {
    if (parent == null || parent.getOaFormItemId() == null) return null;
    var key = new Read.ProductPeriod(parent.getOaFormItemId(), parent.getPeriodMonth());
    var source = read.drawings.computeIfAbsent(key, k -> java.util.Optional.ofNullable(
        sources.preparationSources(k.itemId(), k.month(), Set.of("DRAWING_BOM")).get("DRAWING_BOM")));
    return source.isEmpty() ? null : completeBom.children(source.get(), parent.getPath());
  }

  public com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult byproducts(
      Long itemId,
      String month,
      String businessUnit,
      java.util.List<com.sanhua.marketingcost.service.settlement.BomSettlementNode> nodes,
      com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult publicResult) {
    return byproductsFromInputs(month,businessUnit,nodes,publicResult,byParentPath(itemId,month));
  }

  public com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult byproductsFromInputs(
      String month,String businessUnit,java.util.List<com.sanhua.marketingcost.service.settlement.BomSettlementNode> nodes,
      com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult publicResult,Map<String,Input> inputs) {
    return byproductsFromInputs(month,businessUnit,nodes,publicResult,inputs,false);
  }
  public com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult previewByproductsFromInputs(
      String month,String businessUnit,java.util.List<com.sanhua.marketingcost.service.settlement.BomSettlementNode> nodes,
      com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult publicResult,Map<String,Input> inputs) {
    return byproductsFromInputs(month,businessUnit,nodes,publicResult,inputs,true);
  }
  private com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult byproductsFromInputs(
      String month,String businessUnit,java.util.List<com.sanhua.marketingcost.service.settlement.BomSettlementNode> nodes,
      com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult publicResult,Map<String,Input> inputs,boolean partial) {
    var values = new java.util.ArrayList<>(publicResult.byproducts());
    var incompleteInputs=new java.util.ArrayList<>(publicResult.inputIssues());
    var missingMappings = new java.util.ArrayList<>(publicResult.missingScrapMappings());
    for (var input : inputs.values()) {
      // 自制件明细已由制造件价格计算回收，不得再增加一条负用量。
      if (input.originalMaterialNo() != null) continue;
      try {
      var material = input.material();
      if (nodes.stream().noneMatch(node -> input.parentPath().equals(node.path()))) continue;
      // 有实际 U9 副产品仍沿用公共来源。
      if (publicResult.byproducts().stream()
          .anyMatch(row -> material.parentMaterialNo().equals(row.parentMaterialCode()))) continue;
      var evidence = material.evidence();
      if ("NO_SCRAP_CONFIRMED".equals(evidence.scrapStatus())) continue;
      // 完整树已给出唯一投料。缺净重时也要把该位置带给办理人，不能用毛重代替净重。
      if ("MISSING".equals(evidence.scrapStatus()) && !input.completeBomMaterial()
          && ("TECH_BOM:" + material.parentSourceNodeId()).equals(material.itemKey())) {
        missingMappings.add(new BomScrapMappingGap(input.parentPath(), material.parentSourceNodeId(),
            material.parentMaterialNo(), evidence.parentName(), material.rawMaterialNo(), evidence.rawMaterialName(),
            TechnicalDataManufacturingUnits.grossWeightG(material.grossWeightKg()),
            material.netWeightKg() == null ? null : material.netWeightKg().movePointRight(3)));
        continue;
      }
      if (!"MATCHED".equals(evidence.scrapStatus()) || evidence.scrapMappings().size() != 1) {
        throw new IllegalArgumentException("制造件原料废料关系尚未唯一确认");
      }
      var scrap = evidence.scrapMappings().getFirst();
      var weights = TechnicalDataManufacturingRules.calculationInput(material);
      var grams = weights.grossWeightG().subtract(weights.netWeightG());
      if (grams.signum() < 0) throw new IllegalArgumentException("制造件毛重不能小于净重");
      var quantity =
          switch (scrap.unit()) {
            case "kg", "KG", "千克", "公斤" -> grams.movePointLeft(3);
            case "g", "G", "克" -> grams;
            default -> throw new IllegalArgumentException("制造件废料采购单位不能换算重量：" + scrap.unit());
          };
      values.add(
          new com.sanhua.marketingcost.service.settlement.BomSettlementByproduct(
              null,
              material.parentMaterialNo(),
              scrap.materialNo(),
              scrap.name(),
              input.usesDeclaredScrapPrice() ? com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.scrapPriceSpecification(scrap.materialNo()) : null,
              input.drawingSupply() || input.usesDeclaredScrapPrice() ? grams.movePointLeft(3) : quantity,
              input.drawingSupply() || input.usesDeclaredScrapPrice() ? "KG" : scrap.unit(),
              "主制造",
              (input.drawingSupply() || input.usesDeclaredScrapPrice() ? "TECH_SUPPLY:" : "TECH:") + input.versionId(),
              java.time.YearMonth.parse(month).atDay(1),
              null,
              businessUnit,
              input.parentPath()));
      } catch(IllegalArgumentException incomplete) {
        if(!partial) throw incomplete;
        var hierarchy = TechnicalBomPreparationSource.hierarchyFromPath(input.parentPath());
        var material = input.material();
        if (hierarchy == null) incompleteInputs.add(input.parentPath() + "：" + incomplete.getMessage());
        else incompleteInputs.add("BOM " + hierarchy + " " + material.evidence().parentName()
            + "（" + material.parentMaterialNo() + "），原料 " + material.rawMaterialNo() + "，" + incomplete.getMessage());
      }
    }
    return new com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult(
        values, publicResult.scrapRefs(), publicResult.warnings(), incompleteInputs, missingMappings);
  }

  public record Input(Long versionId, String parentPath, RawMaterial material, boolean drawingSupply,
      boolean completeBomMaterial, String originalMaterialNo) {
    public Input(Long versionId, String parentPath, RawMaterial material, boolean drawingSupply, boolean completeBomMaterial) {
      this(versionId, parentPath, material, drawingSupply, completeBomMaterial, null);
    }
    public Input(Long versionId, String parentPath, RawMaterial material, boolean drawingSupply) {
      this(versionId, parentPath, material, drawingSupply, false);
    }
    public Input(Long versionId, String parentPath, RawMaterial material) { this(versionId,parentPath,material,false); }

    public Input withAdoptedWeight(Map<String, NetWeightChange> published) {
      // 多原料时本行净重只属于这一种投料，不能用整件净重覆盖。
      if (originalMaterialNo != null) return this;
      var used = TechnicalDataManufacturingRules.forCalculation(material, published.get(material.parentMaterialNo()));
      return used == material ? this : new Input(versionId, parentPath, used, drawingSupply, completeBomMaterial);
    }

    /** 仅在公共废料价缺失时，用本位置已核实的回收关系匹配技术补价。 */
    public boolean usesDeclaredScrapPrice() {
      return completeBomMaterial || material.evidence().manualScrap()
          || material.evidence().scrapMappings().stream().anyMatch(s -> "APPROVED".equals(s.entryMode()));
    }
  }
}
