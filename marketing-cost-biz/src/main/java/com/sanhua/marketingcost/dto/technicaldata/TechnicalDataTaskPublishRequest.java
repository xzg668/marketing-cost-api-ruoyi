package com.sanhua.marketingcost.dto.technicaldata;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.Setter;

/** 一次分派按报价明细行指定负责人，技术员分别提交本人产品。原按模块分工入口保留。 */
@Getter
@Setter
public final class TechnicalDataTaskPublishRequest {
  private String requestId;
  private List<Long> oaFormItemIds;
  private String accountingMonth;
  private Long assigneeUserId;
  private Map<String, Long> moduleAssignees;
  // 空字段不参与旧单人请求的指纹。以免升级前已发送的请求重试时被当成换人。
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private List<Long> assigneeUserIds;
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private Map<Long, Long> productAssignees;
  // 仅明确选中的在办产品携带「报价明细 ID → 原接收记录 ID」。旧请求不能隐式改派。
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private Map<Long, Long> redispatchRecipients;
  // 同单跨月时按明细提供完整月份表。单月仍只用 accountingMonth，旧请求的指纹保持不变。
  @JsonInclude(JsonInclude.Include.NON_NULL)
  private Map<Long, String> productAccountingMonths;
  private Map<Long, String> checkFingerprints;
  private LocalDateTime dueAt;
  @Setter(lombok.AccessLevel.NONE)
  private final Map<String, Object> unknownFields = new LinkedHashMap<>();

  @JsonAnySetter
  public void captureUnknownField(String name, Object value) {
    unknownFields.put(name, value);
  }
}
