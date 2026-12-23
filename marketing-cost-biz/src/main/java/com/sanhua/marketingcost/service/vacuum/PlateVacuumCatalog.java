package com.sanhua.marketingcost.service.vacuum;

import com.sanhua.marketingcost.entity.OaForm;
import com.sanhua.marketingcost.entity.OaFormItem;
import com.sanhua.marketingcost.service.EffectiveTechnicalDataException;
import com.sanhua.marketingcost.service.costing.PlateVacuumPower;
import com.sanhua.marketingcost.service.ingest.QuoteBomContextResolver;
import com.sanhua.marketingcost.service.ingest.QuoteIngestException;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.List;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class PlateVacuumCatalog implements PlateVacuumPower {
  public record Actor(Long id, String name) {}
  public record Config(int year, String kwh, String unitPrice, int revision, String updatedBy, LocalDateTime updatedAt) {}
  public record Input(int year, String kwh, String unitPrice, int revision) {}
  public record Change(Config before, Config after) {}
  public record Page(int year, boolean configured, long total, List<Row> rows) {}
  public record Row(Long id, String model, boolean required, Integer quantity,
      String kwh, String unitKwh, String unitPrice, String cost, String amount) {}

  private final PlateVacuumStore store;
  private final QuoteBomContextResolver contexts;
  private final ApplicationEventPublisher events;

  public PlateVacuumCatalog(PlateVacuumStore store, ApplicationEventPublisher events, QuoteBomContextResolver contexts) {
    this.contexts = contexts;
    this.events = events;
    this.store = store;
  }

  /** 与技术查缺共用组织解析，兼容 OA 名称缺失、由档案确认板换的产品。 */
  @Override
  public Query forQuote(OaForm form, OaFormItem item, String month) {
    try {
      var organization = contexts.resolveOrganization(form, item);
      return PlateVacuumPower.applies(organization.materialOrganizationCode())
          ? new Query(item.getSunlModel(), YearMonth.parse(month).getYear()) : null;
    } catch (QuoteIngestException invalid) {
      // 整单跳过本款的成本复用，保留逐款查缺说明。
      throw new EffectiveTechnicalDataException("TECH_SOURCE_QUERY_FAILED", item.getId(), month,
          List.of("SOLDER"), invalid.getMessage());
    }
  }

  public PlateVacuumEntry find(String model) {
    if (model == null || model.isBlank()) return null;
    return store.find(model.strip());
  }

  /** 审批只能补缺。并发导入、其他单据审批或重复回执均不能改写已有型号。 */
  @Transactional
  public void approve(String model, boolean required, Integer quantity, Long versionId) {
    if (versionId == null) throw new IllegalArgumentException("请提供审批通过的技术版本");
    var entry = new PlateVacuumEntry(null, model, required, quantity);
    if (store.approve(entry, versionId)) {
      events.publishEvent(new PlateVacuumModelsChanged(java.util.Set.of(entry.model())));
    }
  }

  @Override
  public PlateVacuumCharge charge(String model, int year) {
    var entry = find(model);
    if (entry == null) return null;
    return price(entry, year, entry.required() ? store.config(year, false) : null);
  }

  static PlateVacuumCharge price(PlateVacuumEntry entry, int year, Config config) {
    if (!entry.required()) return PlateVacuumCharge.calculate(entry, year, null, null);
    if (config == null) {
      throw new PlateVacuumPower.MissingConfig("缺少 " + year + " 年板换真空炉用电配置，请在核算基础配置中维护整炉耗电量和电价");
    }
    return PlateVacuumCharge.calculate(entry, year, new BigDecimal(config.kwh()), new BigDecimal(config.unitPrice()));
  }

  public List<Config> configs() {
    return store.configs();
  }

  @Transactional
  public Change save(Integer originalYear, Input input, Actor actor) {
    int year = checkYear(input.year());
    if (originalYear != null && originalYear != year) throw new IllegalArgumentException("修改配置时不能更换年度");
    var kwh = decimal(input.kwh(), "整炉耗电量");
    var unitPrice = decimal(input.unitPrice(), "电费单价");
    var before = store.config(year, true);
    if (originalYear == null) {
      if (before != null) throw new OptimisticLockingFailureException(year + " 年配置已存在，请直接修改");
    } else if (before == null || before.revision() != input.revision()) {
      throw new OptimisticLockingFailureException(year + " 年配置已变更，请刷新后再编辑");
    } else if (before.kwh().equals(kwh) && before.unitPrice().equals(unitPrice)) {
      return new Change(before, before);
    }
    var after = store.saveConfig(before, year, kwh, unitPrice, actor);
    return new Change(before, after);
  }

  private static String decimal(String input, String label) {
    if (input == null || !input.strip().matches("(?:[0-9]{1,6}(?:\\.[0-9]{1,8})?|\\.[0-9]{1,8})")
        || new BigDecimal(input.strip()).signum() <= 0) {
      throw new IllegalArgumentException(label + "应为正数，整数最多 6 位，小数最多 8 位");
    }
    return plain(new BigDecimal(input.strip()));
  }

  static String plain(BigDecimal number) {
    return number.stripTrailingZeros().toPlainString();
  }

  static int checkYear(int year) {
    if (year < 1000 || year > 9999) throw new IllegalArgumentException("年度必须为四位数字");
    return year;
  }

  @Transactional(readOnly = true)
  public Page list(int year, String keyword, int page, int size) {
    if (page < 1 || size < 1 || size > 200) throw new IllegalArgumentException("页码从 1 开始，每页最多 200 条");
    Config config = store.config(checkYear(year), false);
    var records = store.list(keyword, size, (long) (page - 1) * size);
    return new Page(year, config != null, store.count(keyword),
        records.stream().map(record -> row(record.entry(), config)).toList());
  }

  private static Row row(PlateVacuumEntry entry, Config config) {
    if (!entry.required() || config == null) {
      return new Row(entry.id(), entry.model(), entry.required(), entry.quantity(), null, null, null, null, null);
    }
    var charge = price(entry, config.year(), config);
    return new Row(entry.id(), entry.model(), true, entry.quantity(), config.kwh(),
        display(charge.unitKwh()), config.unitPrice(), display(charge.cost()), charge.amount().toPlainString());
  }

  private static String display(BigDecimal number) {
    return number.setScale(3, RoundingMode.HALF_UP).toPlainString();
  }

  @Transactional(readOnly = true)
  public byte[] export(int year, String keyword) throws IOException {
    Config config = store.config(checkYear(year), false);
    return PlateVacuumWorkbook.export(store.list(keyword, null, 0), year, config);
  }
}
