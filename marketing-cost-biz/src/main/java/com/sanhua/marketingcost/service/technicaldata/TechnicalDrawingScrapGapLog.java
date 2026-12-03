package com.sanhua.marketingcost.service.technicaldata;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkContext;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 已确认的缺口单独记在业务日志中，不产生任何可用于核算的原料或废料关系。 */
@Service
public class TechnicalDrawingScrapGapLog {
  public record Notice(String materialNo, String materialBasis, String drawingNo, String parentMaterialNo,
      List<String> rejectedCandidates) {}
  public record Registered(long id, Notice notice) {}
  private final BusinessChangeLogMapper logs;
  private final ObjectMapper json;
  public TechnicalDrawingScrapGapLog(BusinessChangeLogMapper logs, ObjectMapper json) {
    this.logs = logs;
    this.json = json;
  }

  public Map<Long, Registered> current(Long productId) {
    Map<Long, Registered> result = new LinkedHashMap<>();
    for (var log : logs.currentDrawingScrapGaps(productId)) {
      var entry = registered(log);
      if (entry != null) result.put(log.getBizDetailId(), entry);
    }
    return result;
  }

  public Map<Long, Registered> lockCurrentProduct(Long productId) {
    Map<Long, Registered> result = new LinkedHashMap<>();
    var seen = new java.util.HashSet<Long>();
    for (var log : logs.lockDrawingScrapLogs(productId)) {
      if (!seen.add(log.getBizDetailId())) continue;
      var entry = registered(log);
      if (entry != null) result.put(log.getBizDetailId(), entry);
    }
    return result;
  }

  private Registered registered(BusinessChangeLog log) {
    if (log == null || log.getAfterValue() == null) return null;
    var notice = parse(log.getAfterValue());
    // 旧表单只有主动点「无合适废料」才会登记非空候选集。失焦和空候选自动登记仅保留审计记录。
    if ("DRAWING_SCRAP_GAP".equals(log.getBizType()) && !("SPEC".equals(notice.materialBasis())
        && notice.rejectedCandidates() != null && !notice.rejectedCandidates().isEmpty())) return null;
    return new Registered(log.getId(), notice);
  }

  public Registered lockCurrent(Long productId, Long nodeId) {
    return registered(logs.lockLatestScrapGap(productId, nodeId));
  }

  /** 调用方持有该产品行锁，相同报告不重复写，撤回保留操作痕迹。 */
  public Registered change(Long productId, Long taskId, ElectronicDrawingWorkContext context, Long nodeId,
      Notice after, TechnicalDataActor actor) {
    var prior = lockCurrent(productId, nodeId);
    Notice before = prior == null ? null : prior.notice();
    if (Objects.equals(before, after)) return prior;
    var log = new BusinessChangeLog();
    log.setBizDomain("TECHNICAL_DATA"); log.setBizType("DRAWING_SCRAP_NOTICE");
    log.setBizId(productId); log.setBizDetailId(nodeId); log.setOaNo(context.oaNo());
    log.setOaFormItemId(context.oaFormItemId()); log.setTaskId(taskId); log.setFieldName("scrapMappingGap");
    log.setFieldLabel("回收废料映射缺口"); log.setBeforeValue(serialize(before)); log.setAfterValue(serialize(after));
    log.setChangedBy(actor.userId()); log.setChangedByName(actor.name()); log.setChangedAt(LocalDateTime.now());
    log.setChangeSource("TECHNICAL_DATA");
    logs.insert(log);
    return after == null ? null : new Registered(log.getId(), after);
  }
  private Notice parse(String value) {
    if (value == null) return null;
    try { return json.readValue(value, Notice.class); }
    catch (JsonProcessingException ex) { throw new IllegalStateException("无法读取已登记的废料映射缺口", ex); }
  }
  private String serialize(Notice value) {
    if (value == null) return null;
    try { return json.writeValueAsString(value); }
    catch (JsonProcessingException ex) { throw new IllegalStateException("无法登记废料映射缺口", ex); }
  }
}
