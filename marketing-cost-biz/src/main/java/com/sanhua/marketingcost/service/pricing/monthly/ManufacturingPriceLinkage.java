package com.sanhua.marketingcost.service.pricing.monthly;

import com.fasterxml.jackson.databind.JsonNode;
import com.sanhua.marketingcost.entity.MakePartPriceCalcRow;
import com.sanhua.marketingcost.entity.PricePrepareItem;
import com.sanhua.marketingcost.service.MakePartConsumption;
import com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices;
import com.sanhua.marketingcost.service.pricing.FactorPriceUnit;
import com.sanhua.marketingcost.service.pricing.PriceFactorContext;
import java.util.Objects;

/** 同一制造投料行的材料和回收必须成对判断，不能用成品总差额推断哪种材料漏联动。 */
public final class ManufacturingPriceLinkage {
  public static final String REQUIRED = "MATERIAL_LINKED_REQUIRED";
  public static final String INSTRUCTION = "未采用联动价。请财务补录联动价格表后重新核算。";
  static final String REVISION = "MAKE_MATERIAL_LINKAGE_V1";
  private final MonthlyPriceDocumentCodec codec;

  public ManufacturingPriceLinkage(MonthlyPriceDocumentCodec codec) { this.codec = codec; }

  public boolean missing(MakePartPriceCalcRow row, CustomerMaterialPrices customer) {
    if (customer == null || customer.copper() == null || row.getGrossWeightG() == null
        || row.getNetWeightG() == null || row.getGrossWeightG().compareTo(row.getNetWeightG()) <= 0
        || MakePartConsumption.scrapQuantityKg(row).signum() <= 0
        || row.getRawInputSnapshotJson() == null || row.getScrapInputSnapshotJson() == null) return false;
    var quantity = MakePartConsumption.rawQuantity(row);
    if (quantity == null || quantity.signum() <= 0) return false;
    var scrap = codec.decode(row.getScrapInputSnapshotJson(), MonthlyPreparationPrice.class);
    if (scrap.customerPrice().compareTo(scrap.financialPrice()) <= 0) return false;
    var raw = codec.decode(row.getRawInputSnapshotJson(), MonthlyPreparationPrice.class);
    if (raw.customerPrice().compareTo(raw.financialPrice()) != 0 || !unlinked(raw)) return false;

    // 财务底稿可能同时含多个候选和未使用的铜价，只检查实际采用的废料公式。
    var snapshot = codec.decode(codec.wrap(scrap.selection().fact().evidence().json()),
        MonthlyScrapPriceSource.Snapshot.class);
    var source = snapshot.source();
    var input = source.candidates().stream()
        .filter(candidate -> Objects.equals(candidate.original().getId(), source.selected().getId()))
        .findFirst().orElseThrow().input();
    if (input.factors() == null || input.rule() == null) return false;
    var factors = input.factors().financialOnly();
    if (!factors.financial().factors().containsKey(PriceFactorContext.COPPER)
        || customer.copper().compareTo(factors.requiredPrice(
            PriceFactorContext.COPPER, FactorPriceUnit.CNY_TON, true)) <= 0) return false;
    var projected = factors.withCustomerMaterials(customer);
    return input.rule().factorBindings().values().stream().anyMatch(key ->
        PriceFactorContext.COPPER.equals(CustomerMaterialPrices.canonicalKey(key))
            || "FINANCE_CU_BAND".equals(projected.inputSource(key)));
  }

  private boolean unlinked(MonthlyPreparationPrice raw) {
    var fact = raw.selection().fact();
    var evidence = codec.decode(codec.wrap(fact.evidence().json()), JsonNode.class);
    return switch (evidence.path("sourceKind").asText()) {
      case "PURCHASE_FIXED", "TECH_FIXED", "RANGE_QTY", "SETTLE_FIXED", "ODS_ORDER", "ODS_TIER", "INVOICE" -> true;
      case "INQUIRY" -> fact.dependencies().isEmpty()
          && evidence.at("/source/selected/calculation/financeFactors").isEmpty();
      default -> false; // 联动公式或行情区间同价仍然是有效取价。
    };
  }

  /** 旧成功也校验同一份已捕获的成对输入，避免下一次点击直接复用漏联动的结果。 */
  boolean affectsSavedPreparation(PricePrepareItem row, CustomerMaterialPrices customer) {
    if (customer.copper() == null || !"MAKE_PART_PRICE".equals(row.getResultRefType())
        || row.getQuantity() == null || row.getQuantity().signum() <= 0
        || row.getInputSnapshotJson() == null) return false;
    var snapshot = codec.decode(codec.wrap(row.getInputSnapshotJson()), JsonNode.class);
    if (!"MAKE_PART_V1".equals(snapshot.path("calculatorVersion").asText())) return false;
    for (var captured : snapshot.path("rows")) {
      if (captured.hasNonNull("scrapInputSnapshotJson")
          && missing(codec.readTree(captured, MakePartPriceCalcRow.class), customer)) return true;
    }
    return false;
  }
}
