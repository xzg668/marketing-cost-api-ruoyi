package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataProfileUpdateRequest;
import com.sanhua.marketingcost.entity.QuoteTechProduct;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RequestedFeeOnlyProfileTest {
  private final TechnicalDataSharedModules owners = mock(TechnicalDataSharedModules.class);
  private final TechnicalDataPlateMaterialProfile plates = mock(TechnicalDataPlateMaterialProfile.class);
  private final TechnicalDataProfileApplicationServiceImpl profiles =
      new TechnicalDataProfileApplicationServiceImpl(null,null,null,owners,plates,null);
  private final QuoteTechProduct product = new QuoteTechProduct();
  private final TechnicalDataProfileUpdateRequest request = new TechnicalDataProfileUpdateRequest();
  RequestedFeeOnlyProfileTest() {
    product.setId(7L); product.setOaFormItemId(492L); product.setAccountingMonth("2026-12");
    request.setExpectedVersion(0); request.setUnitMouldFee("0.014567");
  }
  @Test void onlyPersistedRequestForThisProductPermitsAFeeWithoutPropertyOrPlate() {
    when(owners.isRequestedFeeProduct(product)).thenReturn(true);
    request.setProductProperty("非标品");
    var input=profiles.previewInput(product,request);
    assertNull(input.productProperty()); assertNull(input.plateMaterial());
    assertEquals("0.014567",input.fees().unitMouldFee().toPlainString());
    verifyNoInteractions(plates);
  }
  @Test void applyingFeesDoesNotPublishTheSharedPlateMaterial() {
    var codec=mock(TechnicalDataVersionContentCodec.class);
    var mappings=mock(com.sanhua.marketingcost.service.platematerial.PlateMaterialMappingService.class);
    var publisher=new TechnicalDataPlateMaterialPublication(null,codec,mappings,null,null);
    var module=new com.sanhua.marketingcost.entity.QuoteTechModule();
    module.setModuleType("PROFILE"); module.setRequirementReasonCode(TechnicalDataSharedModules.REQUESTED_PRODUCT_FEES);
    product.setContentSchemaVersion(2);
    publisher.publish(product, new com.sanhua.marketingcost.entity.QuoteTechDataVersion(), module);
    verifyNoInteractions(codec,mappings);
  }
  @Test void ordinaryProfileRequiresPropertyAndUntrustedMarkerCannotChangeIt() {
    assertThrows(TechnicalDataTaskException.class,()->profiles.previewInput(product,request));
    request.captureUnknownField("requirementReasonCode","JJB_PRODUCT_FEES_REQUESTED");
    assertThrows(TechnicalDataTaskException.class,()->profiles.previewInput(product,request));
  }
}
