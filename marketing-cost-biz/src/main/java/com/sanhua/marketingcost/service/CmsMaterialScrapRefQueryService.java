package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.CmsMaterialScrapRefPageResponse;
import com.sanhua.marketingcost.entity.MaterialScrapRef;

public interface CmsMaterialScrapRefQueryService {
  default CmsMaterialScrapRefPageResponse<MaterialScrapRef> pageCurrent(
      String materialCode,
      String scrapCode,
      String keyword,
      int current,
      int size,
      String businessUnitType) {
    return pageAtMonth(materialCode, scrapCode, keyword, current, size, businessUnitType, null);
  }
  CmsMaterialScrapRefPageResponse<MaterialScrapRef> pageAtMonth(String materialCode, String scrapCode,
      String keyword, int current, int size, String businessUnitType, String month);
}
