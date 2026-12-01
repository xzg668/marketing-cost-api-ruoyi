package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.PlanEligibility;
import com.sanhua.marketingcost.entity.CmsPlanCostRaw;
import java.util.Collection;
import java.util.List;
import java.util.Map;

public interface CmsPlanEligibilityService {
  List<CmsPlanCostRaw> confirmedZeroSalaryPlans(
      Collection<String> periods, String businessUnitType, String parentCode);

  Map<String, PlanEligibility> checkEligibility(
      Collection<String> parentCodes, Collection<String> periods, String businessUnitType);

  Map<String, PlanEligibility> checkEligibility(
      Long importBatchId, Collection<String> parentCodes, Collection<String> periods);

  Map<String, PlanEligibility> checkDirectLaborEligibility(
      Long importBatchId, Collection<String> parentCodes);
}
