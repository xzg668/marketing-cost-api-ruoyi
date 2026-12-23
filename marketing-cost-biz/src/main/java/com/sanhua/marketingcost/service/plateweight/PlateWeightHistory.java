package com.sanhua.marketingcost.service.plateweight;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.entity.BusinessChangeLog;
import com.sanhua.marketingcost.mapper.BusinessChangeLogMapper;
import com.sanhua.marketingcost.service.plateweight.PlateWeightStore.Operator;
import java.time.LocalDateTime;
import java.util.List;
import org.springframework.stereotype.Repository;

/** 每次实际变更一条完整快照。保持自己的业务域，不能被技术补录的净重采用逻辑读取。 */
@Repository
public class PlateWeightHistory {
  private static final String DOMAIN = "PLATE_MAKE_WEIGHT";
  private static final String TYPE = "WEIGHT";
  private final BusinessChangeLogMapper logs;
  private final ObjectMapper json;

  public PlateWeightHistory(BusinessChangeLogMapper logs, ObjectMapper json) {
    this.logs = logs;
    this.json = json;
  }

  public record Change(String source, String reason, String batch, String name, LocalDateTime at,
      PlateMakeWeight before, PlateMakeWeight after) {}

  void append(long id, PlateMakeWeight previous, PlateMakeWeight next, Operator actor,
      LocalDateTime time, String batch, String reason) {
    var log = new BusinessChangeLog();
    log.setBizDomain(DOMAIN);
    log.setBizType(TYPE);
    log.setBizId(id);
    log.setFieldName("weight");
    log.setFieldLabel("板换自制件重量数据");
    try {
      if (previous != null) log.setBeforeValue(json.writeValueAsString(previous));
      log.setAfterValue(json.writeValueAsString(next));
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法保存自制件重量变更内容", ex);
    }
    log.setChangeSource(batch == null ? "MANUAL" : "EXCEL");
    log.setChangeReason(reason);
    log.setSubmitBatchNo(batch);
    log.setChangedBy(actor.id());
    log.setChangedByName(actor.name());
    log.setChangedAt(time);
    if (logs.insert(log) != 1) throw new IllegalStateException("自制件重量变更记录未保存");
  }

  public List<Change> list(long id) {
    return logs.selectList(Wrappers.lambdaQuery(BusinessChangeLog.class)
        .eq(BusinessChangeLog::getBizDomain, DOMAIN).eq(BusinessChangeLog::getBizType, TYPE)
        .eq(BusinessChangeLog::getBizId, id).orderByDesc(BusinessChangeLog::getId))
        .stream().map(log -> new Change(log.getChangeSource(), log.getChangeReason(), log.getSubmitBatchNo(),
            log.getChangedByName(), log.getChangedAt(), read(log.getBeforeValue()), read(log.getAfterValue()))).toList();
  }

  private PlateMakeWeight read(String data) {
    try {
      return data == null ? null : json.readValue(data, PlateMakeWeight.class);
    } catch (JsonProcessingException ex) {
      throw new IllegalStateException("无法读取自制件重量变更记录", ex);
    }
  }
}
