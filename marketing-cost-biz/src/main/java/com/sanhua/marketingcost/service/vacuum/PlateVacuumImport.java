package com.sanhua.marketingcost.service.vacuum;

import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog.Actor;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumStore.Stored;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumWorkbook.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PlateVacuumImport {
  public enum Action { ADD, UPDATE, UNCHANGED }
  public record Row(int row, String model, boolean required, Integer quantity, Action action) {}
  public record Preview(String fingerprint, int added, int updated, int unchanged, List<Problem> errors, List<Row> rows) {}
  private record Change(Stored previous, Line line, Action action) {}
  private record Plan(Preview preview, List<Change> changes) {}

  private final PlateVacuumStore store;

  private final ApplicationEventPublisher events;

  public PlateVacuumImport(PlateVacuumStore store, ApplicationEventPublisher events) {
    this.events = events;
    this.store = store;
  }

  public Preview preview(int year, Upload upload) {
    return plan(year, upload, false).preview();
  }

  @Transactional
  public Preview confirm(int year, Upload upload, String fingerprint, Actor actor) {
    var plan = plan(year, upload, true);
    if (!plan.preview().errors().isEmpty()) throw new IllegalArgumentException("请修正导入错误后重新预览");
    if (!plan.preview().fingerprint().equals(fingerprint)) {
      throw new OptimisticLockingFailureException("文件、所选年度或对应型号已更新，请重新预览");
    }
    String batch = "PV-" + UUID.randomUUID();
    var models = new HashSet<String>();
    for (var change : plan.changes()) {
      if (change.action() == Action.UNCHANGED) continue;
      var line = change.line();
      models.add(line.entry().model());
      store.importLine(change.previous(), line.entry(), line.fields(), actor, batch,
          upload.filename() + " · 第 " + line.row() + " 行");
    }
    if (!models.isEmpty()) events.publishEvent(new PlateVacuumModelsChanged(models));
    return plan.preview();
  }

  private Plan plan(int year, Upload upload, boolean lock) {
    PlateVacuumCatalog.checkYear(year);
    var existing = store.lookup(upload.lines().stream().map(line -> line.entry().model()).toList(), lock);
    var rows = new ArrayList<Row>();
    var changes = new ArrayList<Change>();
    int added = 0, updated = 0, unchanged = 0;
    for (var line : upload.lines()) {
      var entry = line.entry();
      var previous = existing.get(entry.model());
      // 只补型号和满炉数的简表不覆盖已经保存的工艺数据。
      if (previous != null && line.fields().stream().noneMatch(field -> field.column() > 0)) {
        line = new Line(line.row(), entry, previous.fields());
      }
      Action action;
      if (previous == null) {
        action = Action.ADD;
        added++;
      } else if (previous.entry().required() == entry.required()
          && Objects.equals(previous.entry().quantity(), entry.quantity()) && previous.fields().equals(line.fields())) {
        action = Action.UNCHANGED;
        unchanged++;
      } else {
        action = Action.UPDATE;
        updated++;
      }
      changes.add(new Change(previous, line, action));
      rows.add(new Row(line.row(), entry.model(), entry.required(), entry.quantity(), action));
    }
    String hash = upload.errors().isEmpty() ? fingerprint(year, upload.filename(), changes) : null;
    return new Plan(new Preview(hash, added, updated, unchanged, upload.errors(), rows), changes);
  }

  private String fingerprint(int year, String filename, List<Change> changes) {
    try {
      var hash = MessageDigest.getInstance("SHA-256");
      hash.update(store.encode(List.of(year, filename)).getBytes(StandardCharsets.UTF_8));
      for (var change : changes) hash.update(store.encode(change).getBytes(StandardCharsets.UTF_8));
      return HexFormat.of().formatHex(hash.digest());
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("无法生成导入预览版本", ex);
    }
  }
}
