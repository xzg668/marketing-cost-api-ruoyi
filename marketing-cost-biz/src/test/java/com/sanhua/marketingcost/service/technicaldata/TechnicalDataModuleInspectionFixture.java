package com.sanhua.marketingcost.service.technicaldata;

import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.sanhua.marketingcost.dto.technicaldata.*;
import java.util.*;

/** Module persistence fixtures intentionally have no OA/BOM source graph. Their original validators
 * remain real; the separate current-source coordinator is exercised without mocks by
 * TechnicalCompleteBomCostingIntegrationTest and the real HTTP acceptance suite. */
final class TechnicalDataModuleInspectionFixture {
  private TechnicalDataModuleInspectionFixture() {}
  static void sourcesAvailable(TechnicalDataPreviewService preview) {
    when(preview.preview(any(),any(),any())).thenAnswer(call->{
      TechnicalDataPreviewRequest request=call.getArgument(1);
      var modules=Arrays.stream(TechnicalDataModuleType.values()).map(type->new TechnicalDataPreviewResponse.Module(
          type,TechnicalDataPreviewResponse.State.AVAILABLE,"MODULE_TEST_SOURCE","模块持久化测试的外部来源边界",null,false)).toList();
      return new TechnicalDataPreviewResponse(null,"fixture","fixture","fixture","fixture",null,modules,List.of(),
          TechnicalDataPreviewResponse.Readiness.READY,TechnicalDataPreviewResponse.Readiness.READY);
    });
  }
}
