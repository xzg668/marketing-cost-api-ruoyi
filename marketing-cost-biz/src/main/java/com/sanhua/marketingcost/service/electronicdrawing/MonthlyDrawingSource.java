package com.sanhua.marketingcost.service.electronicdrawing;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.entity.DrawingVerificationResult;
import com.sanhua.marketingcost.entity.DrawingVerificationTask;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationCodec;
import com.sanhua.marketingcost.integration.drawing.DrawingVerificationPayload;
import com.sanhua.marketingcost.mapper.DrawingVerificationResultMapper;
import com.sanhua.marketingcost.mapper.DrawingVerificationTaskMapper;
import org.springframework.stereotype.Service;

/** 同月共享图纸明细。每个报价产品仍独立导入、匹配物料和核对经审批的计价树。 */
@Service
public class MonthlyDrawingSource {
  static final String SOURCE_SYSTEM = "DRAWING_MONTHLY";
  private final DrawingVerificationResultMapper results;
  private final DrawingVerificationTaskMapper tasks;
  private final DrawingVerificationStore store;
  private final DrawingVerificationCodec codec;
  private final ObjectMapper json;

  public MonthlyDrawingSource(DrawingVerificationResultMapper results,
      DrawingVerificationTaskMapper tasks, DrawingVerificationStore store,
      DrawingVerificationCodec codec, ObjectMapper json) {
    this.results = results;
    this.tasks = tasks;
    this.store = store;
    this.codec = codec;
    this.json = json;
  }

  DrawingVerificationResult find(ElectronicDrawingWorkContext scope, String drawing) {
    var source = results.findMonthlySource(DrawingVerificationService.SOURCE_SYSTEM,
        scope.businessUnitType(), scope.materialOrgCode(), scope.priceOrgCode(),
        scope.accountingMonth(), drawing);
    if (source == null) return null;
    // 旧版曾允许单层制造件入库。新单不得拷贝这份错误明细，改从图库重新核验。
    var current = store.readableTask(tasks.selectById(source.getVerificationTaskId()));
    if (!"RECEIVED".equals(current.getTaskState()) || !"COMPLETE".equals(current.getConsumptionState())
        || !java.util.Objects.equals(current.getCurrentResultId(), current.getConsumedResultId())) return null;
    if (current.getCurrentResultId().equals(source.getId())) return source;
    // 复用的是原确认。单独核准的老 BOM 仍须通过新单的层级校验。
    return "RECEIVED".equals(store.readableTask(current).getTaskState())
        ? results.findById(current.getCurrentResultId()) : null;
  }

  /** 与本单任务同时提交。确认回执和首次 PLM 来源的关联始终留在同一个任务内。 */
  DrawingVerificationTask attach(DrawingVerificationTask task, DrawingVerificationResult source) {
    var now = task.getCreatedAt();
    Long plmId = null;
    if (DrawingVerificationStore.MANUAL_CONFIRMATION.equals(source.getEventType())) {
      var initial = results.findById(source.getPlmSourceResultId());
      plmId = store.append(task, DrawingVerificationStore.INITIAL, project(initial, task),
          null, "WAIT_REVIEW", now).getId();
      task = tasks.selectById(task.getId());
    }
    store.append(task, source.getEventType(), project(source, task), plmId, "RECEIVED", now);
    return tasks.selectById(task.getId());
  }

  /** 只带本图号的九字段和版本信息。原单编辑链接、草稿、其他图组和文件签名不跨单。 */
  private DrawingVerificationPayload project(DrawingVerificationResult source, DrawingVerificationTask task) {
    var original = codec.parse(source.getRawSummaryJson()).summary();
    String drawing = task.getDrawingNo();
    String group = DrawingProductGroup.keyFor(original, drawing);
    ObjectNode copy = json.valueToTree(original);
    copy.put("taskId", task.getRequestId());
    copy.put("monthlySourceResultId", source.getId());
    copy.put("monthlyReceivedAt", source.getReceivedAt().toString());
    copy.putNull("editUrl");
    copy.putNull("expiresAt");
    copy.putObject("drafts");
    copy.putArray("reviewReasons");
    var data = copy.putObject("data");
    if (group != null) {
      var product = data.putObject(group);
      product.putNull("company");
      product.set("params", json.valueToTree(original.data().get(group).params()));
    }
    var plm = copy.putArray("plm_data");
    for (var row : original.plmData()) {
      if (drawing.equalsIgnoreCase(row.path("drawingNo").asText().trim())) {
        ObjectNode version = row.deepCopy();
        plm.add(version.retain("drawingNo", "plmVersion", "createTime"));
      }
    }
    return codec.parse(copy.toString());
  }
}
