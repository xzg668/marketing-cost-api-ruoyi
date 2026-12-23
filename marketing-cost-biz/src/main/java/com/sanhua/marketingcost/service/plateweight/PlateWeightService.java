package com.sanhua.marketingcost.service.plateweight;

import static com.sanhua.marketingcost.util.CostPricingPeriodUtils.BUSINESS_ZONE;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.service.plateweight.PlateWeightStore.Entry;
import com.sanhua.marketingcost.service.plateweight.PlateWeightStore.Operator;
import com.sanhua.marketingcost.service.plateweight.PlateWeightWorkbook.Problem;
import com.sanhua.marketingcost.service.plateweight.PlateWeightWorkbook.Upload;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.LocalDateTime;
import java.time.temporal.ChronoUnit;
import java.util.*;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PlateWeightService {
  public record Edit(PlateMakeWeight before, PlateMakeWeight after) {}
  public enum Action { INSERT, UPDATE, UNCHANGED }
  public record Row(int row, Action action, Entry previous, PlateMakeWeight next) {}
  public record Preview(List<Row> rows, List<Problem> errors, int inserted, int updated, int unchanged,
      String fingerprint) {}
  public record Imported(String batch, String filename, int inserted, int updated, int unchanged) {}

  private final PlateWeightStore store;
  private final PlateWeightHistory history;
  private final ObjectMapper json;

  public PlateWeightService(PlateWeightStore store, PlateWeightHistory history, ObjectMapper json) {
    this.store = store;
    this.history = history;
    this.json = json;
  }

  @Transactional
  public Edit edit(long id, long revision, PlateMakeWeight.Input input, Operator actor) {
    var next = PlateMakeWeight.calculate(input);
    var previous = store.lock(id, revision);
    if (!previous.weight().equals(next)) save(previous, next, actor, now(), null, "手工修改");
    return new Edit(previous.weight(), next);
  }

  public Preview preview(Upload file) {
    return plan(file, false);
  }

  @Transactional
  public Imported confirm(Upload file, String fingerprint, Operator actor) {
    var plan = plan(file, true);
    if (!plan.errors().isEmpty()) throw new IllegalArgumentException("请修正导入错误后重新预览");
    if (!plan.fingerprint().equals(fingerprint)) {
      throw new OptimisticLockingFailureException("文件或对应的重量数据已变更，请重新预览后导入");
    }
    String batch = "PMW-" + UUID.randomUUID();
    var time = now();
    for (var row : plan.rows()) {
      if (row.action() == Action.UNCHANGED) continue;
      save(row.previous(), row.next(), actor, time, batch, file.filename() + " · 第 " + row.row() + " 行");
    }
    return new Imported(batch, file.filename(), plan.inserted(), plan.updated(), plan.unchanged());
  }

  private Preview plan(Upload file, boolean lock) {
    var keys = new HashSet<String>();
    for (var line : file.lines()) {
      keys.add(line.weight().key());
      if (line.weight().modelKey() != null) keys.add(line.weight().modelKey());
    }
    var existing = store.find(keys, lock);
    var rows = new ArrayList<Row>();
    var errors = new ArrayList<>(file.errors());
    var matched = new HashMap<Long, Integer>();
    int inserted = 0, updated = 0, unchanged = 0;
    for (var line : file.lines()) {
      var next = line.weight();
      Entry previous = existing.get(next.key());
      // 首次补料号时只接续原来没有料号的同型号记录，绝不覆盖另一个料号。
      if (previous == null && next.input().materialNo() != null && next.modelKey() != null) {
        previous = existing.get(next.modelKey());
      }
      if (previous != null) {
        Integer first = matched.putIfAbsent(previous.id(), line.row());
        if (first != null) {
          errors.add(new Problem(line.row(), "与第 " + first + " 行对应同一条原记录，请核对料号和型号"));
          continue;
        }
      }
      Action action = previous == null ? Action.INSERT
          : previous.weight().equals(next) ? Action.UNCHANGED : Action.UPDATE;
      switch (action) {
        case INSERT -> inserted++;
        case UPDATE -> updated++;
        case UNCHANGED -> unchanged++;
      }
      rows.add(new Row(line.row(), action, previous, next));
    }
    return new Preview(rows, errors, inserted, updated, unchanged,
        errors.isEmpty() ? fingerprint(file.filename(), rows) : null);
  }

  private String fingerprint(String filename, List<Row> rows) {
    try {
      var bytes = json.writeValueAsBytes(List.of(filename, rows));
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException | JsonProcessingException ex) {
      throw new IllegalStateException("无法生成导入预览版本", ex);
    }
  }

  private void save(Entry previous, PlateMakeWeight next, Operator actor, LocalDateTime time,
      String batch, String reason) {
    long id = store.save(previous, next, actor, time);
    history.append(id, previous == null ? null : previous.weight(), next, actor, time, batch, reason);
  }

  private static LocalDateTime now() {
    return LocalDateTime.now(BUSINESS_ZONE).truncatedTo(ChronoUnit.MILLIS);
  }
}
