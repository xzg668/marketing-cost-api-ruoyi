package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeSelectionHistoryResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeSelectionRequest;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeSelectionResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeSummaryResponse;
import java.util.List;

/** 报价物料明细标准/替代选择 API 的应用层入口。 */
public interface QuoteBomAlternativeApplicationService {

  /** Read current candidates without creating or reconciling saved selections. */
  record Inspection(String periodMonth, String organization,
      List<com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeGroupResponse> groups,
      String bomFingerprint) {}

  Inspection inspectAlternativeGroups(String oaNo, Long oaFormItemId, String periodMonth);

  QuoteBomAlternativeSummaryResponse getAlternativeGroups(
      String oaNo, Long oaFormItemId, String periodMonth);

  QuoteBomAlternativeSelectionResponse saveSelection(
      String oaNo,
      Long oaFormItemId,
      String alternativeGroupKey,
      QuoteBomAlternativeSelectionRequest request,
      String operator);

  List<QuoteBomAlternativeSelectionHistoryResponse> getSelectionHistory(
      String oaNo,
      Long oaFormItemId,
      String alternativeGroupKey,
      String periodMonth);
}
