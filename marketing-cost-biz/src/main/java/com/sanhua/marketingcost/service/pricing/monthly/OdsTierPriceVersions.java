package com.sanhua.marketingcost.service.pricing.monthly;

import com.sanhua.marketingcost.entity.monthly.OdsMaterialPriceRow;
import com.sanhua.marketingcost.service.pricing.SupplyPriceDatePolicy;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.*;

/** 保留选定阶梯单的整套数量档位。 */
final class OdsTierPriceVersions {
  private record Period(LocalDate from,LocalDate to) {}
  private record Version(Period period, PurchasePriceApproval approval) {}
  private static final Comparator<Period> VERSION=Comparator.comparing(Period::from).thenComparing(Period::to);
  private OdsTierPriceVersions() {}

  /** 每家只比较最新审批日。并列单据各自选档，不能把两张单的档位拼成一套。 */
  static List<List<OdsMaterialPriceRow>> purchaseDocuments(List<OdsMaterialPriceRow> rows, LocalDate asOf) {
    var latest = new TreeMap<String, LocalDate>();
    var documents = new TreeMap<String, Map<PurchasePriceApproval, List<OdsMaterialPriceRow>>>();
    var legacy = new ArrayList<OdsMaterialPriceRow>();
    for (var row : rows) {
      if (row.getSupplierCode() == null || row.getSupplierCode().isBlank())
        throw new IllegalArgumentException("阶梯价格缺少供应商代码");
      String supplier = row.getSupplierCode().strip();
      var approval = PurchasePriceApproval.parse(row.getSource());
      if (approval == null) {
        legacy.add(row);
        continue;
      }
      var previous = latest.get(supplier);
      if (previous != null && approval.documentDate().isBefore(previous)) continue;
      if (previous == null || approval.documentDate().isAfter(previous)) {
        latest.put(supplier, approval.documentDate());
        documents.put(supplier, new LinkedHashMap<>());
      }
      documents.get(supplier).computeIfAbsent(approval, unused -> new ArrayList<>()).add(row);
    }
    var result = new ArrayList<List<OdsMaterialPriceRow>>();
    documents.values().forEach(byApproval -> result.addAll(byApproval.values()));
    // 早期没有审批单号的数据维持原来的版本识别方式。
    legacy.removeIf(row -> latest.containsKey(row.getSupplierCode().strip()));
    if (!legacy.isEmpty()) result.addAll(latestPerSupplier(legacy, asOf).values());
    return result;
  }

  /** Caller provides one applicable company/material/specification/unit from the latest dt. */
  static Map<String, List<OdsMaterialPriceRow>> latestPerSupplier(Collection<OdsMaterialPriceRow> rows, LocalDate pricingDate) {
    var periods = new IdentityHashMap<OdsMaterialPriceRow, Period>();
    var latestVersions = new HashMap<String, Version>();
    var selected = new TreeMap<String, List<OdsMaterialPriceRow>>();
    for (var row : rows) {
      if (row.getSupplierCode() == null || row.getSupplierCode().isBlank())
        throw new IllegalArgumentException("阶梯价格缺少供应商代码");
      var date = effectiveDate(row);
      LocalDate expiry;
      if (row.getExpDate() == null || row.getExpDate().isBlank()) throw new IllegalArgumentException("阶梯价格缺少失效日期");
      try { expiry = LocalDate.parse(row.getExpDate().strip()); }
      catch (DateTimeParseException invalid) {
        throw new IllegalArgumentException("阶梯价格失效日期无效：" + row.getExpDate(), invalid);
      }
      if (expiry.isBefore(date)) throw new IllegalArgumentException("阶梯价格失效日期早于生效日期");
      periods.put(row,new Period(date,expiry));
    }
    var preferred=SupplyPriceDatePolicy.preferCurrent(rows,pricingDate,
        row->periods.get(row).from(),row->periods.get(row).to());
    for(var row:preferred) {
      String supplier=row.getSupplierCode().strip();
      var version = new Version(periods.get(row),PurchasePriceApproval.parse(row.getSource()));
      var previous = latestVersions.get(supplier);
      int comparison = previous==null ? 1 : compare(version,previous);
      if (comparison>0) {
        latestVersions.put(supplier,version);
        selected.put(supplier,new ArrayList<>(List.of(row)));
      } else if (version.equals(previous)) selected.get(supplier).add(row);
    }
    var result = new TreeMap<String, List<OdsMaterialPriceRow>>();
    selected.forEach((supplier, tiers) -> result.put(supplier, List.copyOf(tiers)));
    return Collections.unmodifiableMap(result);
  }

  private static int compare(Version first,Version second) {
    int approval = Comparator.nullsFirst(Comparator.comparing(PurchasePriceApproval::documentDate))
        .compare(first.approval(),second.approval());
    return approval==0 ? VERSION.compare(first.period(),second.period()) : approval;
  }

  private static LocalDate effectiveDate(OdsMaterialPriceRow row) {
    if (row.getEffDate() == null || row.getEffDate().isBlank())
      throw new IllegalArgumentException("阶梯价格缺少生效日期，无法判断最新一套阶梯");
    try { return LocalDate.parse(row.getEffDate().strip()); }
    catch (DateTimeParseException invalid) {
      throw new IllegalArgumentException("阶梯价格生效日期无效：" + row.getEffDate(), invalid);
    }
  }
}
