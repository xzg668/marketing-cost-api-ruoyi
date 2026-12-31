package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.dto.MakePartMaterialPriceResolveResult;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.enums.QuotePriceScenarioType;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.MakePartMaterialPriceResolveService;
import com.sanhua.marketingcost.service.PackageMaterialMasterQuery;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.pricing.PriceResolveEvidence;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** Shared read-only base-price input for the existing manufacturing calculator and technical checks. */
@Service
public class MakePartMaterialPriceResolveServiceImpl implements MakePartMaterialPriceResolveService {
  private final MonthlyQuotationSessions sessions;
  private final MaterialMasterRawMapper materials;
  private final MonthlyPriceDocumentCodec codec;

  public MakePartMaterialPriceResolveServiceImpl(MonthlyQuotationSessions sessions,
      MaterialMasterRawMapper materials, MonthlyPriceDocumentCodec codec) {
    this.sessions = sessions; this.materials = materials; this.codec = codec;
  }

  @Override public MakePartMaterialPriceResolveResult calculateMaterialUnitPrice(String materialCode,
      String period, LocalDate quoteDate, LocalDateTime asOf, String oaNo, String businessUnit,
      PricePrepareScenarioContext scenario, Purpose purpose) {
    String code = materialCode == null ? null : materialCode.trim();
    if (code == null || code.isBlank()) return MakePartMaterialPriceResolveResult.miss(
        code, "INVALID_INPUT", "materialCode 为空", null);
    Objects.requireNonNull(scenario, "制造件材料取价缺少报价产品上下文");
    String organization = scenario.supplierReviews().priceOrgCode();
    var materialOrganization = MaterialOrganization.fromPriceOrgCode(organization);
    var masters = purpose == Purpose.PACKAGE
        ? PackageMaterialMasterQuery.findExact(materials, code, materialOrganization)
        : materials.selectByLatestBatchAndCodes(List.of(code), null, materialOrganization.getCode());
    if (masters.size() > 1 || (purpose != Purpose.SCRAP && (masters.isEmpty()
        || masters.getFirst().getUnit() == null || masters.getFirst().getUnit().isBlank())))
      return MakePartMaterialPriceResolveResult.miss(code, "INVALID_INPUT", "原料采购单位或料品组织尚未核实", null);
    var master = masters.isEmpty() ? null : masters.getFirst();
    // 技术补录焊料在计价树中按料号和采购单位结算，没有另填规格。追加档案规格会查到另一组月价。
    if (purpose == Purpose.SUPPLEMENTAL_SOLDER) {
      return calculateDrawingUnitPrice(code, master.getUnit(), null, period, asOf, oaNo, businessUnit, scenario, Purpose.MATERIAL);
    }
    return calculateDrawingUnitPrice(code, purpose == Purpose.SCRAP ? "KG" : master.getUnit(),
        master == null ? null : master.getMaterialSpec(), period, asOf, oaNo, businessUnit, scenario, purpose);
  }

  @Override public MakePartMaterialPriceResolveResult calculateDrawingUnitPrice(String code, String unit,
      String specification, String period, LocalDateTime asOf, String oaNo, String businessUnit,
      PricePrepareScenarioContext scenario, Purpose purpose) {
    String organization = scenario.supplierReviews().priceOrgCode();
    var session = sessions.open(oaNo, businessUnit, period,
        asOf == null ? LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE) : asOf, scenario);
    var input = new QuotationPriceSession.Input(code, organization,
        unit, specification,
        purpose == Purpose.SCRAP ? TaxBasis.EXCLUDED : null, null, session.conditions(organization),
        BigDecimal.ONE, QuotationPriceSession.Purpose.valueOf(purpose.name()));
    var read = session.read(List.of(input));
    var value = read.values().get(input);
    if (value == null) {
      var problem = read.problems().get(input);
      var missing = MakePartMaterialPriceResolveResult.miss(code,
          problem.reason() == MonthlyAdoptionRetryPolicy.Failure.MISSING ? "MISSING_PRICE" : "ERROR",
          problem.message(), MonthlyPreparationPrice.KIND);
      missing.setFailureReason(problem.reason().name());
      return missing;
    }
    var result = MakePartMaterialPriceResolveResult.ok(code, value.selection().fact().type().name(),
        scenario.scenarioType() == QuotePriceScenarioType.FINANCE_QUOTE_BASE
            ? value.financialPrice() : value.customerPrice(),
        "按当月适用基础物料单价计算", MonthlyPreparationPrice.KIND);
    result.setEvidence(new PriceResolveEvidence(value.selection().monthlyPriceId(), null, null, null,
        null, null, null, null, false, null, codec.encode(MonthlyPreparationPrice.read(value))));
    return result;
  }
}
