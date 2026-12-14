package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.MaterialLine;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;

/** 将批准的包装、焊料数量接入现有组树；不写 U9 原始资料，也不在这里计算价格。 */
@Service
public class TechnicalBomContributions {
  private final EffectiveTechnicalDataQueryServiceImpl inputs;
  private final MaterialMasterRawMapper materials;
  public TechnicalBomContributions(EffectiveTechnicalDataQueryServiceImpl inputs, MaterialMasterRawMapper materials) {
    this.inputs = inputs;
    this.materials = materials;
  }

  /** 单件总额可为零。与按用量计价的包装子件互斥，不能用空明细判断是否已经填过包装。 */
  public record Inputs(List<MaterialLine> items, BigDecimal directPackageAmount) {
    public Inputs {
      items = List.copyOf(items);
      if (directPackageAmount != null && items.stream().anyMatch(line -> "PACKAGE".equals(line.moduleType()))) {
        throw new IllegalArgumentException("包装总额与包装子件不能同时参与核算");
      }
    }
  }

  public List<BomRawHierarchy> merge(Long itemId, String month, List<BomRawHierarchy> original) {
    return merge(original, inputs.preparationInputs(itemId, month));
  }

  public List<BomRawHierarchy> merge(List<BomRawHierarchy> original, Inputs input) {
    var materialItems = input.items();
    boolean direct = input.directPackageAmount() != null;
    if (!direct && materialItems.isEmpty()) return original;
    var roots = original.stream().filter(row -> Integer.valueOf(0).equals(row.getLevel())).toList();
    if (roots.size() != 1) throw new IllegalArgumentException("补录材料缺少唯一的本产品 BOM 根节点");
    var root = roots.getFirst();
    var codes = new java.util.LinkedHashSet<String>();
    original.forEach(row -> codes.add(row.getMaterialCode()));
    materialItems.forEach(row -> codes.add(row.materialNo()));
    var organization = MaterialOrganization.fromPriceOrgCode(root.getPriceOrgCode()).toQuoteDataOrganization();
    Map<String, MaterialMasterRaw> masters = materials.selectByLatestBatchAndCodes(
        List.copyOf(codes), null, organization.materialOrganizationCode()).stream()
        .collect(Collectors.toMap(MaterialMasterRaw::getMaterialCode, Function.identity(), (first, second) -> {
          throw new IllegalArgumentException("当前组织存在重复料品档案：" + first.getMaterialCode());
        }));
    boolean replaceSolder = materialItems.stream().anyMatch(row -> "SOLDER".equals(row.moduleType()));
    // 无 U9 原始 BOM 时，技术确认的焊料清单代表本次全部焊料；不能再叠加图库原用量。
    var removedPaths = new ArrayList<>(original.stream().filter(row -> replaceSolder && isSolder(masters.get(row.getMaterialCode())))
        .map(BomRawHierarchy::getPath).toList());
    if (direct || materialItems.stream().anyMatch(row -> "PACKAGE".equals(row.moduleType()))) {
      var packageCodes = masters.values().stream().filter(row -> "包装组件".equals(row.getMainCategoryName()))
          .map(MaterialMasterRaw::getMaterialCode).collect(Collectors.toSet());
      var nodes = original.stream().map(row -> new TechnicalDataPackageStructure.Node(row.getMaterialCode(),
          row.getParentCode(), row.getPath(), row.getLevel(), row.getPriceOrgCode())).toList();
      // 直接填的是整件产品的包装总额。按子件补录只替换缺失的部分，保留其他完整包装。
      var replaced = direct ? nodes.stream().filter(node -> node.level() != null && node.level() > 0
          && packageCodes.contains(node.code())).toList() : TechnicalDataPackageStructure.missingParents(nodes, packageCodes);
      removedPaths.addAll(replaced.stream().map(TechnicalDataPackageStructure.Node::path).toList());
    }
    List<BomRawHierarchy> result = new ArrayList<>(original.stream().filter(row ->
        removedPaths.stream().noneMatch(path -> row.getPath().startsWith(path))).toList());
    int sequence = original.stream().map(BomRawHierarchy::getSortSeq).filter(Objects::nonNull)
        .max(Integer::compareTo).orElse(0) + 1;
    for (var line : materialItems) {
      var master = masters.get(line.materialNo());
      BigDecimal quantity = line.quantityPerProduct();
      if (quantity == null || quantity.signum() <= 0) throw new IllegalArgumentException("补录材料用量必须大于零：" + line.materialNo());
      if ("SOLDER".equals(line.moduleType())) {
        if (!isSolder(master)) throw new IllegalArgumentException("焊料档案或适用分类已变化：" + line.materialNo());
        quantity = TechnicalDataSolderRules.toKg(quantity, line.unit())
            .divide(TechnicalDataSolderRules.toKg(BigDecimal.ONE, master.getUnit()), 16, RoundingMode.UNNECESSARY)
            .stripTrailingZeros();
      } else if (master != null && !unit(line.unit()).equals(unit(master.getUnit()))) {
        throw new IllegalArgumentException("包装用量单位与采购单位不一致：" + line.materialNo());
      }
      var row = new BomRawHierarchy();
      row.setTopProductCode(root.getTopProductCode()); row.setParentCode(root.getMaterialCode());
      // A manually entered model is not a U9 material code. Existing real codes keep
      // their original path; code-less packaging uses the original specification lookup.
      var identity="PACKAGE".equals(line.moduleType()) && line.manualIdentity()
          ? packagePricingIdentity(line.materialNo(),line.specification(),line.unit(),master)
          : new PackagePricingIdentity(line.materialNo(),line.specification(),line.unit(),false);
      row.setMaterialCode(identity.materialCode()); row.setMaterialName(line.name());
      row.setMaterialSpec(identity.specification());
      if ("PACKAGE".equals(line.moduleType()) && master == null) {
        row.setFrozenPricingUnit(identity.unit());
      }
      row.setPriceOrgCode(root.getPriceOrgCode()); row.setBusinessUnitType(root.getBusinessUnitType());
      row.setLevel(1); row.setSortSeq(sequence++); row.setQtyPerParent(quantity); row.setQtyPerTop(quantity);
      row.setSourceLineKey("TECH:" + line.itemKey());
      row.setPath(root.getPath() + line.materialNo() + "@TECH_" + line.itemKey().replace(':','_') + "/");
      row.setShapeAttr("采购件"); row.setSourceCategory("采购件"); row.setIsLeaf(1); row.setChildType("标准");
      row.setSourceType("TECH_" + line.moduleType()); row.setBuildBatchId("TECH:" + line.versionId());
      row.setBomVersion(line.versionId().toString()); row.setBomPurpose(root.getBomPurpose());
      row.setCostElementCode("PACKAGE".equals(line.moduleType()) ? "主要材料-包装材料" : "主要材料-焊料");
      result.add(row);
    }
    return List.copyOf(result);
  }

  record PackagePricingIdentity(String materialCode,String specification,String unit,boolean specificationOnly) {}

  static PackagePricingIdentity packagePricingIdentity(String model,String specification,String unit,MaterialMasterRaw master) {
    if(master!=null) return new PackagePricingIdentity(model,specification,master.getUnit(),false);
    return new PackagePricingIdentity("",specification==null || specification.isBlank()?model:specification,unit,true);
  }

  private boolean isSolder(MaterialMasterRaw material) {
    return material != null && TechnicalDataSolderRules.eligible(material.getMainCategoryCode());
  }
  private String unit(String value) {
    String normalized = Objects.toString(value, "").trim().toLowerCase(Locale.ROOT);
    return switch(normalized) {
      case "kg", "千克", "公斤" -> "kg";
      case "g", "克" -> "g";
      case "pc", "pcs", "件", "只", "个" -> "piece";
      default -> normalized;
    };
  }
}
