package com.sanhua.marketingcost.service.technicaldata;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.BomCostingRow;
import com.sanhua.marketingcost.entity.QuoteBomSupplementDetail;
import com.sanhua.marketingcost.mapper.QuoteBomSupplementDetailMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.springframework.stereotype.Service;

/** 将技术版本的单件制造输入绑定到真实图库节点路径，供既有结算和制造件计算共同读取。 */
@Service
public class TechnicalManufacturingInputs {
  private final TechnicalBomCostingInputs completeBom;
  private final TechnicalDataCostingSources sources;
  private final TechnicalDataVersionContentCodec codec;
  private final QuoteBomSupplementDetailMapper details;
  private final ElectronicDrawingManufacturingInputs drawingInputs;
  private final com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse;
  public TechnicalManufacturingInputs(TechnicalDataCostingSources sources,
      TechnicalDataVersionContentCodec codec, QuoteBomSupplementDetailMapper details,
      ElectronicDrawingManufacturingInputs drawingInputs,
      com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingReusedManufacturing drawingReuse, TechnicalBomCostingInputs completeBom) {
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
    var full = selected.get("DRAWING_BOM");
    if (full != null && codec.technicalBom(full.version()) != null) return completeBom.read(full);
    var result = new LinkedHashMap<>(drawingInputs.read(selected.get("DRAWING_BOM")));
    result.putAll(drawingReuse.costingInputs(itemId, month));
    var source = selected.get("MANUFACTURING");
    if (source == null) return Map.copyOf(result);
    var content = codec.manufacturing(source.version());
    var issues = TechnicalDataManufacturingRules.validate(content, source.product());
    if (!issues.isEmpty()) throw new IllegalArgumentException(String.join("；", issues));
    var rows = previewDetails != null ? previewDetails :
        details.selectList(
            Wrappers.<QuoteBomSupplementDetail>lambdaQuery()
                .eq(QuoteBomSupplementDetail::getSupplementVersionId, content.evidence().drawingSourceVersionId()));
    result.putAll(byParentPath(content,source.version().getId(),rows));
    return Map.copyOf(result);
  }

  public Map<String,Input> byParentPath(
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing content,
      Long versionId,java.util.List<QuoteBomSupplementDetail> rows) {
    var result=new LinkedHashMap<String,Input>();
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
        || raw.getQtyPerParent() == null
        || raw.getQtyPerParent().compareTo(material.quantityPerParent()) != 0) {
      throw new IllegalArgumentException("制造件原料单位或单件用量与已确认补录不一致，请核实受影响的制造件");
    }
    if (parent.getQtyPerTop() == null
        || raw.getQtyPerTop() == null
        || raw.getQtyPerTop().compareTo(parent.getQtyPerTop().multiply(raw.getQtyPerParent()))
            != 0) {
      throw new IllegalArgumentException("制造件原料总用量与父件数量不一致，请重新检查 BOM");
    }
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

  public Input forParentInPlan(BomCostingRow parent, Read read) {
    if (parent == null || parent.getOaFormItemId() == null) return null;
    var key = new Read.ProductPeriod(parent.getOaFormItemId(), parent.getPeriodMonth());
    var paths = read.paths.computeIfAbsent(key, k -> byParentPath(k.itemId(), k.month()));
    var input = paths.get(parent.getPath());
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
    for (var input : inputs.values()) {
      try {
      var material = input.material();
      if (nodes.stream().noneMatch(node -> input.parentPath().equals(node.path()))) continue;
      // 有实际 U9 副产品仍沿用公共来源。
      if (publicResult.byproducts().stream()
          .anyMatch(row -> material.parentMaterialNo().equals(row.parentMaterialCode()))) continue;
      var evidence = material.evidence();
      if ("NO_SCRAP_CONFIRMED".equals(evidence.scrapStatus())) continue;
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
              evidence.manualScrap() ? com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingSupplyMode.scrapPriceSpecification(scrap.materialNo()) : null,
              input.drawingSupply() || evidence.manualScrap() ? grams.movePointLeft(3) : quantity,
              input.drawingSupply() || evidence.manualScrap() ? "KG" : scrap.unit(),
              "主制造",
              (input.drawingSupply() || evidence.manualScrap() ? "TECH_SUPPLY:" : "TECH:") + input.versionId(),
              java.time.YearMonth.parse(month).atDay(1),
              null,
              businessUnit,
              input.parentPath()));
      } catch(IllegalArgumentException incomplete) {
        if(!partial) throw incomplete;
        incompleteInputs.add(input.parentPath()+"："+incomplete.getMessage());
      }
    }
    return new com.sanhua.marketingcost.service.settlement.BomByproductSettlementReadResult(
        java.util.List.copyOf(values), publicResult.scrapRefs(), publicResult.warnings(),incompleteInputs);
  }

  public record Input(Long versionId, String parentPath, RawMaterial material, boolean drawingSupply) {
    public Input(Long versionId, String parentPath, RawMaterial material) { this(versionId,parentPath,material,false); }
  }
}
