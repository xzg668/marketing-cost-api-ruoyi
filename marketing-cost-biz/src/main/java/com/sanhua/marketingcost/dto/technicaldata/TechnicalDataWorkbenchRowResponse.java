package com.sanhua.marketingcost.dto.technicaldata;

import java.time.LocalDateTime;
import java.util.List;

public record TechnicalDataWorkbenchRowResponse(
    Long taskId,
    String taskNo,
    String oaNo,
    String accountingMonth,
    Long assigneeUserId,
    String assigneeName,
    String taskStatus,
    Integer taskVersion,
    Integer reviewRound,
    LocalDateTime dueAt,
    List<String> assignedModules,
    List<String> editableModules,
    TechnicalDataProductResponse product,
    TechnicalDataSourceCheckResponse sourceCheck,
    String sourceSystem,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    Long redispatchRecipientId,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
    boolean canCorrectMakePartUsage) {}
