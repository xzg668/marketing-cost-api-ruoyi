package com.sanhua.marketingcost.service.electronicdrawing;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.entity.DrawingVerificationResult;
import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationCodec;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationSummary;
import com.sanhua.marketingcost.mapper.DrawingVerificationResultMapper;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** 只复核本产品当前 BOM 对应的那次确认。空的待核对回包要比首次 PLM 来源，不能与确认明细比空值。 */
@Component
public class ConfirmedDrawing {
  private final DrawingVerificationResultMapper results;
  private final DrawingVerificationCodec codec;
  private final Set<String> approvedBomKeys;

  public ConfirmedDrawing(DrawingVerificationResultMapper results, DrawingVerificationCodec codec,
      @Value("${quote.drawing-verification.approved-bom-keys:}") Set<String> approvedBomKeys) {
    this.results = results;
    this.codec = codec;
    this.approvedBomKeys = approvedBomKeys;
  }

  DrawingVerificationResult match(DrawingVerificationTask task, DrawingVerificationSummary current) {
    if (!"complete".equals(current.verificationStatus()) || current.differenceCount() == 0
        || !current.reviewReasons().equals(List.of("differences"))) return null;
    var previous = results.currentConfirmation(task);
    if (previous == null) return null;
    var initial = results.findById(previous.getPlmSourceResultId());
    var before = codec.parse(initial.getRawSummaryJson()).summary();
    return sameSource(task.getDrawingNo(), before, current) ? previous : null;
  }

  /** 特批只适用核过用量的那一份本单已批准 BOM，不放宽同图号或其他报价。 */
  boolean approved(DrawingVerificationResult result) {
    if (approvedBomKeys.isEmpty() || !DrawingVerificationStore.MANUAL_CONFIRMATION.equals(result.getEventType()))
      return false;
    var key = results.approvedBomKey(result.getId());
    return key != null && approvedBomKeys.contains(DrawingVerificationCodec.sha256(key));
  }

  static boolean sameSource(String drawing, DrawingVerificationSummary before, DrawingVerificationSummary current) {
    if (!before.data().equals(current.data()) || !before.drafts().equals(current.drafts())
        || before.differenceCount() != current.differenceCount()
        || !before.reviewReasons().equals(current.reviewReasons())
        || !current.verificationStatus().equals(before.verificationStatus())) return false;
    var a = before.plmData();
    var b = current.plmData();
    if (a.isEmpty() || a.size() != b.size()) return false;
    for (int i = 0; i < a.size(); i++) {
      if (!(a.get(i) instanceof ObjectNode old) || !(b.get(i) instanceof ObjectNode next)
          || !drawing.equalsIgnoreCase(old.path("drawingNo").asText())
          || old.path("plmVersion").asText("").isBlank() || old.path("createTime").asLong() <= 0
          || !sameFile(old, next)) return false;
    }
    return true;
  }

  private static boolean sameFile(ObjectNode prior, ObjectNode next) {
    for (var source : List.of(prior, next)) {
      String url = source.path("fileUrl").asText("");
      if (url.isBlank()) return false;
      int query = url.indexOf('?');
      if (query < 0) continue;
      // 保留文件标识和版本参数，仅忽略每次下载重新签发的凭据。
      String params = Arrays.stream(url.substring(query + 1).split("&"))
          .filter(p -> !p.matches("(?i)(X-Amz-(Algorithm|Credential|Date|Expires|SignedHeaders|Signature|Security-Token)|signature)=.*"))
          .sorted().collect(Collectors.joining("&"));
      source.put("fileUrl", url.substring(0, query) + (params.isEmpty() ? "" : "?" + params));
    }
    return prior.equals(next);
  }
}
