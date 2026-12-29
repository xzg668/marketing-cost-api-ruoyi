package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataManufacturingResponse.CalculationInput;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.MakePartUsage;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Manufacturing;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.RawMaterial;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;

/** 单件输入、来源绑定与本期一件一原料规则；不重新实现成本公式。 */
public final class TechnicalDataManufacturingRules {
  private TechnicalDataManufacturingRules() {}

  /** 旧草稿可以查看。制造件自身的料号、图号和以前的材质快捷填法不能作为新提交的采购原料。 */
  static String rawIdentityIssue(String name, String parent, String drawing, String raw, String basis) {
    String part = Objects.toString(name, "自制件") + "（" + parent + "）";
    String prompt = "请填写实际原材料料号并确认回收废料";
    if (raw != null && raw.trim().equalsIgnoreCase(parent))
      return part + " 不能用自身料号作原料，" + prompt;
    if (raw != null && !blank(drawing) && raw.trim().equalsIgnoreCase(drawing.trim()))
      return part + " 的图号 " + drawing.trim() + " 不能作原料，" + prompt;
    if ("SPEC".equals(basis)) return part + " 尚未指定原材料，" + prompt;
    return null;
  }

  static String drawingRawIssue(RawMaterial row) {
    if (row == null || row.evidence() == null) return null;
    var evidence = row.evidence();
    return rawIdentityIssue(evidence.parentName(), row.parentMaterialNo(), evidence.parentDrawingNo(),
        row.rawMaterialNo(), evidence.materialBasis());
  }

  static List<String> drawingRawIssues(Manufacturing content) {
    if (content == null || content.items() == null) return List.of();
    return content.pricingMaterials().stream().map(TechnicalDataManufacturingRules::drawingRawIssue)
        .filter(Objects::nonNull).distinct().toList();
  }

  public static List<String> validate(Manufacturing content, QuoteTechProduct product) {
    var issues = new ArrayList<String>();
    if (content == null || content.items() == null || content.evidence() == null) {
      return List.of("制造件原材料尚未保存完整的来源检查结果");
    }
    var scope = content.evidence();
    if (!Objects.equals(scope.oaFormItemId(), product.getOaFormItemId())
        || !Objects.equals(scope.accountingMonth(), product.getAccountingMonth())
        || scope.drawingSourceVersionId() == null || scope.checkedAt() == null
        || scope.sourceFingerprint() == null || !scope.sourceFingerprint().matches("[0-9a-f]{64}")) {
      issues.add("制造件来源与本产品或月份不一致，请重新检查");
    }
    var parents = new HashSet<String>();
    var keys = new HashSet<String>();
    var positions = new HashSet<String>();
    for (var use : content.makePartUsages()) {
      var row = use.material();
      if (row == null || blank(use.parentPath()) || blank(use.originalMaterialNo())
          || !use.parentPath().equals(row.parentSourceNodeId())
          || !MakePartUsage.key(use.parentPath(), use.originalMaterialNo()).equals(row.itemKey())
          || !positions.add(MakePartUsage.key(use.parentPath(), row.rawMaterialNo())))
        return List.of("自制件投料位置重复或与原始用料不一致");
    }
    for (var row : content.items()) {
      if (row == null || blank(row.parentSourceNodeId()) || !parents.add(row.parentSourceNodeId())) {
        return List.of("本期一个制造件只能补一种原材料，不能重复或缺少来源节点");
      }
    }
    for (var row : content.pricingMaterials()) {
      if (blank(row.itemKey()) || !keys.add(row.itemKey()) || blank(row.parentMaterialNo()) || blank(row.rawMaterialNo())
          || !Objects.equals(scope.drawingSourceVersionId(), row.sourceVersionId())) {
        issues.add("制造件或原材料的料号、来源版本不完整");
      }
      try {
        var input = calculationInput(row);
        if (input.netWeightG().signum() <= 0 || input.grossWeightG().compareTo(input.netWeightG()) < 0) {
          issues.add("单件净重必须大于 0，毛重不能小于单件净重");
        }
        if (row.netLengthMm() != null && row.netLengthMm().signum() <= 0) issues.add("产品净长必须大于 0 mm");
        if (row.netWeightKg() == null || input.netWeightG().compareTo(row.netWeightKg().movePointRight(3)) != 0
            || row.quantityPerParent() == null || input.purchasingQuantity().compareTo(row.quantityPerParent()) != 0) {
          issues.add("制造件净重或采购用量与来源单位不一致");
        }
      } catch (IllegalArgumentException error) { issues.add(error.getMessage()); }
    }
    return List.copyOf(issues);
  }

  /** 修改原料、毛重或同单其他行时不改写净重经办人。缺重首次手填沿用原来的补缺规则。 */
  static NetWeightChange change(BigDecimal sourceG, BigDecimal enteredG, NetWeightChange previous,
      TechnicalDataActor actor, LocalDateTime now) {
    if (previous != null && (enteredG == null || previous.afterG().compareTo(enteredG) == 0)) return previous;
    BigDecimal beforeG = previous == null ? sourceG : previous.afterG();
    if (enteredG == null || beforeG == null || beforeG.compareTo(enteredG) == 0) return null;
    return new NetWeightChange(beforeG, enteredG, actor.userId(), actor.name(), now);
  }

  /** 本次编辑尚未采用时，本单先按本次填写预检。其他报价只能读到已采用的更正。 */
  static NetWeightChange effectiveChange(NetWeightChange local, NetWeightChange published) {
    if (published == null) return local;
    if (local == null || local.inherited() || published.changedAt().isAfter(local.changedAt())) return published;
    return local;
  }

  /** 只为这次核算组装输入，不修改所引用的技术版本及原始单重。 */
  public static RawMaterial forCalculation(RawMaterial row, NetWeightChange published) {
    if (published == null) return row;
    var local = row.evidence().netWeightChange();
    var change = effectiveChange(local, published);
    return change == local ? row : row.withNetWeightChange(change);
  }

  /** 同一料号在树中出现多次，仅统一单件净重，各位置保留自己的原料、投料量和图库原重。 */
  static List<RawMaterial> samePartWeights(List<RawMaterial> rows) {
    var byPart = new java.util.HashMap<String, NetWeightChange>();
    for (var row : rows) {
      var change = row.evidence().netWeightChange();
      if (change != null && TechnicalNetWeights.materialNumber(row.parentMaterialNo()))
        byPart.merge(row.parentMaterialNo(), change, (a, b) -> a.changedAt().isAfter(b.changedAt()) ? a : b);
    }
    if (byPart.isEmpty()) return rows;
    return rows.stream().map(row -> {
      var change = byPart.get(row.parentMaterialNo());
      return change == null || change.equals(row.evidence().netWeightChange()) ? row : row.withNetWeightChange(change);
    }).toList();
  }

  public static CalculationInput calculationInput(RawMaterial row) {
    if (row.evidence() == null) throw new IllegalArgumentException("制造件缺少原始图库重量证据");
    var evidence = row.evidence();
    BigDecimal net = evidence.netWeightChange() == null
        ? TechnicalDataManufacturingUnits.sourceWeightG(evidence.sourceNetWeight(), evidence.sourceNetWeightUnit())
        : evidence.netWeightChange().afterG();
    return new CalculationInput(row.parentSourceNodeId(), row.rawMaterialNo(),
        TechnicalDataManufacturingUnits.grossWeightG(row.grossWeightKg()), net, row.netLengthMm(),
        TechnicalDataManufacturingUnits.purchasingQuantity(row.grossWeightKg(), row.unit(), row.evidence().processType()), row.unit());
  }

  private static boolean blank(String value) { return value == null || value.isBlank(); }
}
