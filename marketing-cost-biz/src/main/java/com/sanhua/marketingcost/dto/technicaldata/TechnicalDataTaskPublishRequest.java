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
  private Map<Long, String> checkFingerprints;
  private LocalDateTime dueAt;
  @Setter(lombok.AccessLevel.NONE)
  private final Map<String, Object> unknownFields = new LinkedHashMap<>();

  @JsonAnySetter
  public void captureUnknownField(String name, Object value) {
    unknownFields.put(name, value);
  }
}
