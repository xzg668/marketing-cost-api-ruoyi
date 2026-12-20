package com.sanhua.marketingcost.service.electronicdrawing;

import com.sanhua.marketingcost.dto.electronicdrawing.DrawingVerificationWorkspace.HierarchyIssue;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationCodec;
import com.sanhua.marketingcost.entity.DrawingVerificationResult;
import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationPayload;
import com.sanhua.marketingcost.mapper.DrawingVerificationResultMapper;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import java.time.LocalDateTime;
import java.util.List;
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
  private final DrawingVerificationCodec codec;
  private final DrawingHierarchy hierarchy;
  private final ConfirmedDrawing confirmations;

  public DrawingVerificationStore(
      DrawingVerificationTaskMapper tasks, DrawingVerificationResultMapper results, DrawingVerificationCodec codec,
      DrawingHierarchy hierarchy, ConfirmedDrawing confirmations) {
    this.confirmations = confirmations;
    this.tasks = tasks;
    this.results = results;
    this.codec = codec;
    this.hierarchy = hierarchy;
  }

  /** 按原 PDF 和现行物料档案检查旧结果。读取不改写历史任务、原文和成本。 */
  DrawingVerificationTask readableTask(DrawingVerificationTask task) {
    if (task == null || task.getCurrentResultId() == null) return task;
    boolean reviewing = "WAIT_REVIEW".equals(task.getTaskState());
    if (!reviewing && (!"RECEIVED".equals(task.getTaskState())
        || "NOT_READY".equals(task.getConsumptionState()))) return task;
    var result = results.findById(task.getCurrentResultId());
    if (result == null) return task;
    var summary = codec.parse(result.getRawSummaryJson()).summary();
    if (reviewing) {
      var prior = confirmations.match(task, summary);
      if (prior != null) {
        // 新旧任务的证据各自留存。本次报价继续使用原确认和已消费的原 BOM，不复制人工回传。
        var adopted = new DrawingVerificationTask();
        org.springframework.beans.BeanUtils.copyProperties(tasks.selectById(prior.getVerificationTaskId()), adopted);
        adopted.setTaskState("RECEIVED");
        adopted.setEditUrl(null);
        if (confirmations.approved(prior)) return adopted;
        var accepted = codec.parse(prior.getRawSummaryJson()).summary();
        String error = hierarchy.problem(task.getMaterialOrgCode(), task.getDrawingNo(), accepted);
        return error == null ? adopted : reject(adopted, false, error);
      }
    }
    boolean empty = !reviewing && !Objects.equals(task.getCurrentResultId(), task.getConsumedResultId())
        && DrawingProductGroup.hasNoRows(summary, task.getDrawingNo());
    String problem = empty ? DrawingProductGroup.NO_DETAILS_MESSAGE
        : hierarchy.problem(task.getMaterialOrgCode(), task.getDrawingNo(), summary);
    if (problem == null) return task;
    return reject(task, empty, problem);
  }

  private DrawingVerificationTask reject(DrawingVerificationTask task, boolean empty, String problem) {
    var rejected = new DrawingVerificationTask();
    org.springframework.beans.BeanUtils.copyProperties(task, rejected);
    rejected.setTaskState("FAILED");
    rejected.setConsumptionState("NOT_READY");
    rejected.setDifferenceCount(null);
    rejected.setErrorCode(empty ? DrawingProductGroup.NO_DETAILS : DrawingHierarchy.ERROR);
    rejected.setErrorMessage(problem);
    return rejected;
  }

  List<HierarchyIssue> hierarchyIssues(DrawingVerificationTask task) {
    if (task == null || !DrawingHierarchy.ERROR.equals(task.getErrorCode())) return List.of();
    var result = results.findById(task.getCurrentResultId());
    return hierarchy.manufacturedRows(task.getMaterialOrgCode(), task.getDrawingNo(),
        codec.parse(result.getRawSummaryJson()).summary());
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
    boolean checkPdf = "RECEIVED".equals(nextState) || "WAIT_REVIEW".equals(nextState)
        && DrawingVerificationService.SOURCE_SYSTEM.equals(expected.getSourceSystem());
    String problem = checkPdf && !noDetails
        ? hierarchy.problem(expected.getMaterialOrgCode(), expected.getDrawingNo(), payload.summary()) : null;
    boolean invalidHierarchy = problem != null;
    String state = noDetails || invalidHierarchy ? "FAILED" : nextState;
    String consumption = "RECEIVED".equals(state) ? "PENDING" : "NOT_READY";
    if (tasks.attachResult(
            expected.getId(),
            expected.getRowVersion(),
            MonthlyDrawingSource.SOURCE_SYSTEM.equals(expected.getSourceSystem())
                ? null : payload.summary().taskId(),
            result.getId(),
            payload.summary().editUrl(),
            noDetails || invalidHierarchy ? null : payload.summary().differenceCount(),
            state,
            consumption,
            invalidHierarchy ? DrawingHierarchy.ERROR : noDetails ? DrawingProductGroup.NO_DETAILS : null,
            invalidHierarchy ? problem : noDetails ? DrawingProductGroup.NO_DETAILS_MESSAGE : null,
            now)
        != 1) {
      throw new OptimisticLockingFailureException("取图任务已变化，请读取已保存结果后继续");
    }
    return result;
  }
}
