package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.QuoteTechProduct;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import com.sanhua.marketingcost.service.PricePrepareScenarioContext;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.util.CostPricingPeriodUtils;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.*;
import org.springframework.stereotype.Service;

/** Original quotation price inspection for explicit specification-only technical materials. */
@Service
@lombok.RequiredArgsConstructor
public class TechnicalDataSpecificationPrices {
  public record Input(String specification,String unit,BigDecimal quantity) {}
  private final QuotationPriceSessions sessions;

  public QuotationPriceSession.Read read(QuoteTechTask task,QuoteTechProduct product,List<Input> specifications) {
    var scenario=PricePrepareScenarioContext.oaLocked(product.getOaFormItemId(),task.getApplicableOrgCode());
    scenario.monthlyPrices().enableInspection();
    var session=sessions.open(new QuotationPriceSessions.Request(task.getOaNo(),task.getBusinessUnitType(),null,
        product.getAccountingMonth(),LocalDateTime.now(CostPricingPeriodUtils.BUSINESS_ZONE),scenario.supplierReviews(),scenario.monthlyPrices()));
    var inputs=specifications.stream().map(row->new QuotationPriceSession.Input("",task.getApplicableOrgCode(),row.unit(),
        row.specification(),null,null,session.conditions(task.getApplicableOrgCode()),row.quantity(),QuotationPriceSession.Purpose.PACKAGE)).toList();
    return session.read(inputs);
  }
}
