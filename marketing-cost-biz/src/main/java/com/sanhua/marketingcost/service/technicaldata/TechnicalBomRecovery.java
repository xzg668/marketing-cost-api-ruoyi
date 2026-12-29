package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ManufacturingScrap;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.NetWeightChange;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.Map;

/** 完整技术 BOM 中，按重量投料的制造件只在对应位置确认回收和单件净重。 */
final class TechnicalBomRecovery {
  private TechnicalBomRecovery() {}

  static TechnicalBomContent choose(TechnicalBomContent bom, TechnicalBomNodeOptions.RecoveryRequest request,
      ManufacturingScrap scrap, Map<String, NetWeightChange> weights, TechnicalDataActor actor, LocalDateTime now) {
    String path = request.hierarchy();
    var parent = bom.nodes().stream().filter(n -> path.equals(n.input().hierarchy())).findFirst().orElseThrow();
    var children = bom.nodes().stream().filter(n -> path.equals(TechnicalBomRows.parent(n.input().hierarchy()))).toList();
    if (children.size() != 1 || !request.rawMaterialNo().equals(children.getFirst().resolvedMaterialCode()))
      throw new IllegalArgumentException("原料已变化，请刷新 BOM");
    var raw = children.getFirst();
    var gross = TechnicalBomValidation.convert(raw.quantityPerParent(), TechnicalBomValidation.unit(raw.purchasingUnit()), "g");
    var previous = weights.getOrDefault(parent.resolvedMaterialCode(), parent.weightChange());
    var source = parent.sourceNetG();
    var change = TechnicalDataManufacturingRules.change(source, request.netWeightG(), previous, actor, now);
    var net = change != null ? change.afterG() : request.netWeightG();
    if (net == null) net = netWeightG(parent, null);
    if (net == null ? !request.noScrap() : net.signum() <= 0)
      throw new IllegalArgumentException("请填写大于 0 的单件净重（g）");
    if (net != null && net.compareTo(gross) > 0)
      throw new IllegalArgumentException("单件净重不能大于单件毛重，请核对重量和单位");
    var choice = new TechnicalBomContent.ScrapChoice(request.rawMaterialNo(), scrap, request.noScrap(),
        source == null && change == null ? net : null, change);
    return bom.withScrapChoice(path, choice);
  }

  static BigDecimal netWeightG(TechnicalBomContent.Node parent, NetWeightChange change) {
    if (change != null) return change.afterG();
    var choice = parent.scrapChoice();
    if (choice != null && choice.netWeightG() != null) return choice.netWeightG();
    return parent.sourceNetG();
  }
}
