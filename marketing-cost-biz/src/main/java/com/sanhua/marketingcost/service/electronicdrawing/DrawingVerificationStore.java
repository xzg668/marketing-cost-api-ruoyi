package com.sanhua.marketingcost.service.electronicdrawing;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.DrawingVerificationResult;
import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationPayload;
import com.sanhua.marketingcost.mapper.DrawingVerificationResultMapper;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import java.time.LocalDateTime;
import java.util.Objects;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/** 证据追加与任务指针原子提交；外部调用和 BOM 消费不进入此事务。 */
@Repository
public class DrawingVerificationStore {
  public static final String INITIAL = "INITIAL";
  public static final String MANUAL_CONFIRMATION = "MANUAL_CONFIRMATION";
  private final DrawingVerificationTaskMapper tasks;
  private final DrawingVerificationResultMapper results;
  private final ObjectMapper json;

  public DrawingVerificationStore(
      DrawingVerificationTaskMapper tasks, DrawingVerificationResultMapper results, ObjectMapper json) {
    this.tasks = tasks;
    this.results = results;
    this.json = json;
  }

  /** 旧版留下的空结果按现有证据展示，读取不会改写任务或原文。 */
  DrawingVerificationTask readableTask(DrawingVerificationTask task) {
    if (task == null || !"RECEIVED".equals(task.getTaskState()) || task.getCurrentResultId() == null
        || Objects.equals(task.getCurrentResultId(), task.getConsumedResultId())
        || "NOT_READY".equals(task.getConsumptionState())) return task;
    var result = results.findById(task.getCurrentResultId());
    if (result == null) return task;
    try {
      var data = json.readTree(result.getDataJson());
      var group = DrawingProductGroup.keyFor(data, task.getDrawingNo(), json.readTree(result.getPlmDataJson()));
      if (DrawingProductGroup.hasNoRows(data, group)) {
        task.setTaskState("FAILED");
        task.setConsumptionState("NOT_READY");
        task.setDifferenceCount(null);
        task.setErrorCode(DrawingProductGroup.NO_DETAILS);
        task.setErrorMessage(DrawingProductGroup.NO_DETAILS_MESSAGE);
      }
    } catch (JsonProcessingException invalid) {
      throw new IllegalStateException("已保存的图库历史格式异常，请按结果编号排查", invalid);
    }
    return task;
  }

  @Transactional
  public DrawingVerificationResult append(
      DrawingVerificationTask expected,
      String eventType,
      DrawingVerificationPayload payload,
      Long plmSourceResultId,
      String nextState,
      LocalDateTime now) {
    if (expected.getExternalTaskId() != null
        && !expected.getExternalTaskId().equals(payload.summary().taskId())) {
      throw new IllegalArgumentException("解析任务号与已绑定任务不一致");
    }
    if (MANUAL_CONFIRMATION.equals(eventType)) {
      DrawingVerificationResult source = results.findById(plmSourceResultId);
      if (source == null
          || !INITIAL.equals(source.getEventType())
          || !Objects.equals(source.getVerificationTaskId(), expected.getId())) {
        throw new IllegalArgumentException("人工确认必须关联同任务的首次 PLM 来源");
      }
    } else if (!INITIAL.equals(eventType) || plmSourceResultId != null) {
      throw new IllegalArgumentException("核验结果事件和 PLM 来源引用不一致");
    }
    var result = new DrawingVerificationResult();
    result.setVerificationTaskId(expected.getId());
    result.setEventType(eventType);
    result.setUpstreamRevision(payload.summary().revision());
    result.setRawSummaryJson(payload.rawJson());
    result.setDataJson(payload.dataJson());
    result.setPlmDataJson(payload.plmDataJson());
    result.setPlmSourceResultId(plmSourceResultId);
    result.setContentFingerprint(payload.contentFingerprint());
    result.setConfirmedAtMs(payload.summary().confirmedAt());
    result.setReceivedAt(now);
    results.insert(result);
    boolean noDetails = "RECEIVED".equals(nextState)
        && DrawingProductGroup.hasNoRows(payload.summary(), expected.getDrawingNo());
    String state = noDetails ? "FAILED" : nextState;
    String consumption = "RECEIVED".equals(state) ? "PENDING" : "NOT_READY";
    if (tasks.attachResult(
            expected.getId(),
            expected.getRowVersion(),
            payload.summary().taskId(),
            result.getId(),
            payload.summary().editUrl(),
            noDetails ? null : payload.summary().differenceCount(),
            state,
            consumption,
            noDetails ? DrawingProductGroup.NO_DETAILS : null,
            noDetails ? DrawingProductGroup.NO_DETAILS_MESSAGE : null,
            now)
        != 1) {
      throw new OptimisticLockingFailureException("取图任务已变化，请读取已保存结果后继续");
    }
    return result;
  }
}
