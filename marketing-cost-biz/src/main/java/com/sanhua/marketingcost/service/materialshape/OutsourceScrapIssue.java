package com.sanhua.marketingcost.service.materialshape;

import com.sanhua.marketingcost.entity.PricePrepareGap;
import com.sanhua.marketingcost.service.settlement.BomSettlementNode;

/** 委外材料与本件加工费仍可取价，未确定的回收项单独阻断最终价格。 */
public record OutsourceScrapIssue(
    String parentCode, String materialCode, String materialName, Reason reason, String message) {

  public enum Reason { OUTSOURCE_MAPPING_MISSING, OUTSOURCE_MAPPING_CONFLICT, OUTSOURCE_WEIGHT_INVALID }

  private static final String SOURCE = "OutsourceScrapPreparation";

  static OutsourceScrapIssue mapping(BomSettlementNode parent, BomSettlementNode child, int count) {
    String detail = count == 0 ? "缺少回收废料映射" : "有多条回收废料映射，无法确定回收料号";
    return new OutsourceScrapIssue(parent.materialCode(), child.materialCode(), child.materialName(),
        count == 0 ? Reason.OUTSOURCE_MAPPING_MISSING : Reason.OUTSOURCE_MAPPING_CONFLICT,
        "委外件 " + parent.materialCode() + " 的采购料号 " + child.materialCode()
            + "（" + java.util.Objects.toString(child.materialName(), "采购材料") + "）" + detail);
  }

  static OutsourceScrapIssue weight(
      BomSettlementNode parent, BomSettlementNode child, QuotationMaterialShapeGap gap) {
    var target = parent.materialCode().equals(gap.materialCode()) ? parent : child;
    return new OutsourceScrapIssue(parent.materialCode(), target.materialCode(), target.materialName(),
        Reason.OUTSOURCE_WEIGHT_INVALID, "委外件 " + parent.materialCode() + " 的废料重量无法确定，" + gap.getMessage());
  }

  public static boolean appliesTo(PricePrepareGap gap) {
    return SOURCE.equals(gap.getSourceTable());
  }

  public PricePrepareGap toPriceGap() {
    boolean mapping = reason != Reason.OUTSOURCE_WEIGHT_INVALID;
    var gap = new PricePrepareGap();
    gap.setMaterialCode(parentCode);
    gap.setGapMaterialCode(materialCode);
    gap.setMaterialName(materialName);
    gap.setSourceTable(SOURCE);
    gap.setItemType("NORMAL");
    gap.setGapType(mapping ? "MISSING_SCRAP_MAPPING" : "OUTSOURCE_WEIGHT");
    gap.setReasonCode(reason.name());
    gap.setMessage(message);
    gap.setActionType(mapping ? "SUPPLEMENT_SCRAP_MAPPING" : "CHECK_OUTSOURCE_WEIGHT");
    gap.setActionTarget(materialCode);
    return gap;
  }
}
