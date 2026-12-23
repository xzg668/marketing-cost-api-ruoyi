package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.furnace.FurnaceQuotaStore.Entry;
import com.sanhua.marketingcost.service.furnace.FurnaceQuotaStore.Operator;
import com.sanhua.marketingcost.service.furnace.FurnaceQuotaWorkbook.Upload;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FurnaceQuotaService {
  public static final String MODULE = "炉焊单班能耗定额";
  public enum Action { INSERT, UPDATE, UNCHANGED }
  public record Row(int row, Action action, Entry previous, FurnaceQuota next) {}
  public record Preview(List<Row> rows, String fingerprint) {}
  public record Result(int inserted, int updated, int unchanged) {}

  private final FurnaceQuotaStore store;
  private final ObjectMapper json;

  public FurnaceQuotaService(FurnaceQuotaStore store, ObjectMapper json) {
    this.store = store;
    this.json = json;
  }

  @Transactional
  public FurnaceQuota create(FurnaceQuota.Input input, Operator actor) {
    var quota = FurnaceQuota.calculate(input);
    store.save(null, quota, actor, LocalDateTime.now(BUSINESS_ZONE), null, "手工新增");
    return quota;
  }

  @Transactional
  public Row edit(String year, int revision, FurnaceQuota.Input input, Operator actor) {
    var next = FurnaceQuota.calculate(input);
    if (!year.equals(next.input().year())) throw new IllegalArgumentException("修改时不能更换年度，请新增其他年度");
    var existing = store.find(year, true);
    if (existing == null || existing.revision() != revision) {
      throw new OptimisticLockingFailureException(year + " 年定额已变更，请刷新后再编辑");
    }
    var row = compare(0, existing, next);
    if (row.action() == Action.UPDATE) {
      store.save(existing, next, actor, LocalDateTime.now(BUSINESS_ZONE), null, "手工修改");
    }
    return row;
  }

  public Preview preview(Upload upload) {
    return plan(upload, false);
  }

  @Transactional
  @OperationLog(module = MODULE, operationType = OperationType.IMPORT)
  public Result confirm(Upload upload, String fingerprint, Operator actor) {
    var plan = plan(upload, true);
    if (!plan.fingerprint().equals(fingerprint)) {
      throw new OptimisticLockingFailureException("文件或年度定额已变化，请重新预览");
    }
    String batch = "FQ-" + UUID.randomUUID();
    var time = LocalDateTime.now(BUSINESS_ZONE);
    int inserted = 0, updated = 0;
    for (var row : plan.rows()) {
      if (row.action() == Action.UNCHANGED) continue;
      store.save(row.previous(), row.next(), actor, time, batch, upload.filename() + " · 第 " + row.row() + " 行");
      if (row.action() == Action.INSERT) inserted++;
      else updated++;
    }
    return new Result(inserted, updated, plan.rows().size() - inserted - updated);
  }

  private Preview plan(Upload upload, boolean lock) {
    var rows = new ArrayList<Row>();
    var ordered = upload.lines().stream().sorted(Comparator.comparing(line -> line.quota().input().year(),
        Comparator.reverseOrder())).toList();
    for (var line : ordered) {
      Entry previous = store.find(line.quota().input().year(), lock);
      rows.add(compare(line.row(), previous, line.quota()));
    }
    try {
      byte[] bytes = json.writeValueAsBytes(List.of(upload.filename(), rows));
      return new Preview(rows, HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    } catch (JsonProcessingException | NoSuchAlgorithmException ex) {
      throw new IllegalStateException("无法生成年度定额预览版本", ex);
    }
  }

  private static Row compare(int number, Entry previous, FurnaceQuota next) {
    var action = previous == null ? Action.INSERT : previous.quota().equals(next) ? Action.UNCHANGED : Action.UPDATE;
    return new Row(number, action, previous, next);
  }
}
