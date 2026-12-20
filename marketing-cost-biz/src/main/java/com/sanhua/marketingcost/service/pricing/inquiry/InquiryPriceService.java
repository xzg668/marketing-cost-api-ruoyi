package com.sanhua.marketingcost.service.pricing.inquiry;

import com.sanhua.marketingcost.service.pricing.PriceModelSearch;
import com.sanhua.marketingcost.service.pricing.monthly.InquiryReimportPrices;

import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/** Import orchestration; parsing has no writes and confirmation retains the complete original. */
@Service
public final class InquiryPriceService {
  public record Published(long batchId, int rows, InquiryPriceRefreshService.Result refresh) {}

  public record Current(
      InquiryPriceRepository.Source source,
      String priceMonth,
      String status,
      @com.fasterxml.jackson.annotation.JsonFormat(
              shape = com.fasterxml.jackson.annotation.JsonFormat.Shape.STRING)
          BigDecimal price,
      String message,
      Map<String, Object> calculation) {}

  public record Page<T>(List<T> records, long total) {}

  private final InquiryPriceRepository repository;
  private final InquiryWorkbookParser parser;
  private final InquiryPriceRefreshService refresh;
  private final InquiryReimportPrices monthlyPrices;
  private final TransactionTemplate transaction;

  public InquiryPriceService(
      InquiryPriceRepository repository,
      InquiryWorkbookParser parser,
      InquiryPriceRefreshService refresh,
      InquiryReimportPrices monthlyPrices,
      PlatformTransactionManager manager) {
    this.repository = repository;
    this.parser = parser;
    this.refresh = refresh;
    this.monthlyPrices = monthlyPrices;
    transaction = new TransactionTemplate(manager);
    transaction.setIsolationLevelName("ISOLATION_REPEATABLE_READ");
    transaction.setTimeout(90);
  }

  public InquiryWorkbookParser.Parsed preview(
      String unit, String month, String name, byte[] bytes) {
    scope(unit, month);
    return parser.parse(bytes, name, repository.catalog(unit));
  }

  public Published publish(
      String unit, String month, String actor, String requestId, String name, byte[] bytes) {
    scope(unit, month);
    if (actor == null || actor.isBlank() || actor.length() > 64)
      throw new IllegalArgumentException("缺少有效导入人");
    if (requestId == null || !UUID.fromString(requestId).toString().equalsIgnoreCase(requestId))
      throw new IllegalArgumentException("无效导入请求编号");
    String file = Objects.toString(name, "询价.xlsx").replace('\\', '/');
    file = file.substring(file.lastIndexOf('/') + 1);
    if (file.isBlank() || file.length() > 255) throw new IllegalArgumentException("文件名无效或过长");
    // 已成功的原请求只取回执，避免升级后的模板校验拦住历史重试。
    var accepted = repository.replay(unit, requestId);
    if (accepted != null) return receipt(accepted, month, hash(bytes), actor);
    var parsed = preview(unit, month, file, bytes);
    String filename = file, hash = hash(bytes);
    for (int attempt = 0; ; attempt++) {
      try {
        return Objects.requireNonNull(
            transaction.execute(
                tx -> {
                  repository.lock(unit);
                  // 解析文件期间，同一请求可能已由另一事务提交。
                  var previous = repository.replay(unit, requestId);
                  if (previous != null) return receipt(previous, month, hash, actor);
                  long batch =
                      repository.insertBatch(
                          unit, month, actor, requestId, filename, bytes, hash, parsed.rows());
                  var refreshed = refresh.refreshInTransaction(unit, month, "IMPORT", actor);
                  monthlyPrices.apply(unit, month, batch, actor);
                  return new Published(batch, parsed.rows().size(), refreshed);
                }));
      } catch (org.springframework.dao.TransientDataAccessException conflict) {
        if (attempt >= 2) throw conflict;
      }
    }
  }

  private static Published receipt(Map<String, Object> batch, String month, String hash, String actor) {
    if ("VOIDED".equals(batch.get("status")))
      throw new IllegalArgumentException("该次导入已失效，请重新上传文件");
    if (!month.equals(batch.get("price_month"))
        || !hash.equals(batch.get("file_hash"))
        || !actor.equals(batch.get("created_by")))
      throw new IllegalArgumentException("导入请求已用于不同月份、文件或账号");
    return new Published(
        ((Number) batch.get("id")).longValue(), ((Number) batch.get("row_count")).intValue(), null);
  }

  public Page<Current> current(String unit, String month, String search, int page, int size) {
    return current(unit, month, search, page, size, null);
  }

  public Page<Current> current(String unit, String month, String search, int page, int size, String model) {
    scope(unit, month);
    pagination(page, size);
    String key = InquiryNames.normalize(search);
    var sources =
        repository.current(unit, month, false).stream()
            .filter(source -> PriceModelSearch.matches(model, source.rule().specification()))
            .filter(
                source ->
                    key.isBlank()
                        || InquiryNames.normalize(source.rule().materialCode()).contains(key)
                        || InquiryNames.normalize(source.rule().specification()).contains(key)
                        || InquiryNames.normalize(source.rule().materialName()).contains(key))
            .toList();
    int from = Math.min(sources.size(), (page - 1) * size);
    var selected = sources.subList(from, Math.min(sources.size(), from + size));
    var results =
        repository.effective(
            unit, month, selected.stream().map(InquiryPriceRepository.Source::id).toList());
    var current = new ArrayList<Current>();
    for (var source : selected) {
      var result = results.get(source.id());
      if (result == null && source.rule().priceType().equals("固定价"))
        current.add(
            new Current(source, month, "READY", source.rule().originalPrice(), null, Map.of()));
      else if (result == null)
        current.add(new Current(source, month, "WAITING_BASE", null, "等待发布该月商用基价后刷新", Map.of()));
      else
        current.add(
            new Current(
                source,
                month,
                result.get("status").toString(),
                (BigDecimal) result.get("unit_price"),
                (String) result.get("message"),
                repository.calculation(result)));
    }
    return new Page<>(List.copyOf(current), sources.size());
  }

  public record ExportRow(InquiryPriceRepository.Source source, List<InquiryWorkbookParser.Weight> rangeWeights) {}

  public Page<ExportRow> exportRows(String unit, String month, String search, int page, int size, String model) {
    var current = current(unit, month, search, page, size, model);
    var batches = new HashMap<Long, Map<InquiryWorkbookParser.RangeRow, InquiryWorkbookParser.Weight>>();
    var rows = new ArrayList<ExportRow>();
    for (var entry : current.records()) {
      var source = entry.source();
      var rule = source.rule();
      var weights = new ArrayList<InquiryWorkbookParser.Weight>();
      if (rule.range() != null && rule.range().bands().size() > 1) {
        var original = batches.computeIfAbsent(source.batchId(), id ->
            InquiryWorkbookParser.originalRangeWeights(repository.original(unit, id).bytes()));
        // 对应原稿行时用文件里的料号值，兼容旧空料号和新填入的型号。
        var material = rule.originalFields().getOrDefault("料号", rule.materialCode());
        var key = InquiryWorkbookParser.identity(material, rule.specification(), rule.supplierCode(), rule.supplierName());
        for (var band : rule.range().bands()) {
          var weight = original.get(new InquiryWorkbookParser.RangeRow(key, band.lower(), band.sourceRow()));
          if (weight == null) throw new IllegalArgumentException("无法对应询价原稿区间行，请下载原件核对");
          weights.add(weight);
        }
      }
      rows.add(new ExportRow(source, weights));
    }
    return new Page<>(rows, current.total());
  }

  public Page<Map<String, Object>> history(String unit, int page, int size) {
    unit(unit);
    pagination(page, size);
    return new Page<>(repository.history(unit, page, size), repository.historyCount(unit));
  }

  public List<InquiryPriceRepository.Source> batch(String unit, long id) {
    unit(unit);
    return repository.batch(unit, id);
  }

  public InquiryPriceRepository.Original original(String unit, long id) {
    unit(unit);
    return repository.original(unit, id);
  }

  static void scope(String unit, String month) {
    unit(unit);
    if (month == null
        || !month.matches("[0-9]{4}-[0-9]{2}")
        || !YearMonth.parse(month).toString().equals(month))
      throw new IllegalArgumentException("请选择有效价格月份");
  }

  static void unit(String unit) {
    if (!Set.of("COMMERCIAL", "HOUSEHOLD").contains(Objects.toString(unit, "")))
      throw new IllegalArgumentException("缺少有效业务单元");
  }

  private static void pagination(int page, int size) {
    if (page < 1 || page > 1_000_000 || size < 1 || size > 100)
      throw new IllegalArgumentException("分页参数无效");
  }

  private static String hash(byte[] bytes) {
    try {
      return HexFormat.of()
          .formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (java.security.NoSuchAlgorithmException impossible) {
      throw new IllegalStateException(impossible);
    }
  }
}
