package com.sanhua.marketingcost.service.bomalternative;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectWriter;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeCandidateResponse;
import com.sanhua.marketingcost.dto.quotebom.QuoteBomAlternativeGroupResponse;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyPriceDocumentCodec;
import java.util.List;
import java.util.stream.Collectors;

/** 整单跨页比较用业务内容。批次仍随候选返回，写入时用当前批次做并发校验。 */
public final class OrderBomAlternativeFingerprint {
  private OrderBomAlternativeFingerprint() {}

  @JsonIgnoreProperties({"id", "sourceU9RowId", "sourceImportBatchId", "buildBatchId", "builtAt"})
  private interface HierarchyContent {}

  @JsonIgnoreProperties({"sourceImportBatchId", "sourceBuildBatchId"})
  private interface SelectionContent {}

  private static final ObjectWriter CONTENT = JsonMapper.builder()
      .addModule(new JavaTimeModule())
      .addMixIn(BomRawHierarchy.class, HierarchyContent.class)
      .addMixIn(QuoteBomAlternativeGroupResponse.class, SelectionContent.class)
      .addMixIn(QuoteBomAlternativeCandidateResponse.class, SelectionContent.class)
      .build().writer();

  /** 同时核对未选分支的下级。重排不改变结果，同一位置出现的多行逐条保留。 */
  public static String structure(List<BomRawHierarchy> rows) {
    return MonthlyPriceDocumentCodec.sha256(rows.stream().map(OrderBomAlternativeFingerprint::content)
        .sorted().collect(Collectors.joining("\n")));
  }

  static String order(Object... facts) {
    return MonthlyPriceDocumentCodec.sha256(content(facts));
  }

  private static String content(Object value) {
    try {
      return CONTENT.writeValueAsString(value);
    } catch (JsonProcessingException failure) {
      throw new IllegalStateException("无法核对整单替代料及其 BOM", failure);
    }
  }
}
