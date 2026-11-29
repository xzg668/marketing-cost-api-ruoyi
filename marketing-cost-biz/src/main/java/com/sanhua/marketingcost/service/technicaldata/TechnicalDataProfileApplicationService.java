package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileUpdateRequest;

public interface TechnicalDataProfileApplicationService {
  record Prepared(String productProperty,
      com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.ProductFees fees,
      com.sanhua.marketingcost.service.platematerial.PlateMaterialSnapshot plateMaterial) {}

  Prepared previewInput(com.sanhua.marketingcost.entity.QuoteTechProduct product,
      TechnicalDataProfileUpdateRequest request);

  java.util.List<String> validateCurrent(com.sanhua.marketingcost.entity.QuoteTechProduct product,
      com.sanhua.marketingcost.entity.QuoteTechDataVersion version);

  TechnicalDataProfileResponse save(
      Long productId,
      TechnicalDataProfileUpdateRequest request,
      TechnicalDataActor actor);
}
