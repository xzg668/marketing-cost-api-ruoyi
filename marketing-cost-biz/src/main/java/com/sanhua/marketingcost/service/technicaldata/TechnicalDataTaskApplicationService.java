package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.service.jjb.JjbVersionAccess;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataWorkbenchPageResponse;
import com.sanhua.marketingcost.entity.QuoteTechTask;
import java.util.List;
import java.util.Map;

public interface TechnicalDataTaskApplicationService {
  void requestProductFees(JjbVersionAccess.Owned owned, String month, TechnicalDataActor actor);

  TechnicalDataTaskResponse startAdminEntry(Long itemId, String accountingMonth, TechnicalDataActor actor);

  TechnicalDataTaskPublishResponse publish(
      TechnicalDataTaskPublishRequest request, TechnicalDataActor actor);

  List<QuoteTechTask> prepareReturnProducts(
      long formId, String month, long assigneeId, String requestId,
      Map<Long, String> checks, TechnicalDataActor actor);

  TechnicalDataWorkbenchPageResponse workbench(
      int current,
      int size,
      String taskStatus,
      String accountingMonth,
      String keyword,
      String oaNo,
      TechnicalDataActor actor);

  TechnicalDataWorkbenchPageResponse workbench(int current,int size,String taskStatus,String accountingMonth,
      String keyword,String oaNo,Long itemId,TechnicalDataActor actor);

  TechnicalDataWorkbenchPageResponse workbenchFromCosting(int current, int size, String taskStatus,
      String accountingMonth, String keyword, String oaNo, long returnItemId, TechnicalDataActor actor);

  TechnicalDataTaskResponse detail(Long taskId, TechnicalDataActor actor);
  TechnicalDataTaskResponse submittedDetail(com.sanhua.marketingcost.entity.QuoteTechSubmission submission,
      TechnicalDataActor actor);
}
