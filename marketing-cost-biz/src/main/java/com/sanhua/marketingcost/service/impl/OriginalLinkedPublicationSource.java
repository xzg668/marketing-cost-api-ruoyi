package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.entity.PriceLinkedItem;
import com.sanhua.marketingcost.mapper.FactorIdentityMapper;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** 基价齐全后绑定财务因素。每次发布、每份文件只解析一次，原稿版本不随基价修订。 */
@Component
public class OriginalLinkedPublicationSource {
  public static final String VERSION = "ORIGINAL_WORKBOOK_V1";
  public static final String QUOTATION_FACTOR_REVISION = "ORIGINAL_WORKBOOK_MARKET_FACTORS_V1";
  private static final Map<String, Pattern> QUOTATION_FACTORS = Map.of(
      "AVG|1#CU", metal("Cu|电解铜"), "AVG|1#ZN", metal("Zn|电解锌"),
      "AVG|1#AG", metal("Ag|白银"), "AVG|1#SN", metal("Sn|锡"),
      "AVG|美国柜装黄铜", Pattern.compile("美国柜装黄铜"), "AVG|H65黄铜边料", Pattern.compile("H65\\s*黄铜边料"));
  private final com.github.benmanes.caffeine.cache.Cache<Long, BindingBatch> quotationSources =
      com.github.benmanes.caffeine.cache.Caffeine.newBuilder().maximumSize(24)
          .expireAfterAccess(java.time.Duration.ofMinutes(10)).build();
  private final com.sanhua.marketingcost.mapper.PriceLinkedItemMapper items;
  private final OriginalLinkedWorkbookParser parser;
  private final OriginalLinkedRuleSnapshot snapshots;
  private final FactorUploadBatchMapper batches;
  private final FactorIdentityMapper identities;

  public OriginalLinkedPublicationSource(
      OriginalLinkedWorkbookParser parser,
      OriginalLinkedRuleSnapshot snapshots,
      FactorUploadBatchMapper batches,
      FactorIdentityMapper identities) {
    this(parser, snapshots, batches, identities, null);
  }

  @org.springframework.beans.factory.annotation.Autowired
  public OriginalLinkedPublicationSource(
      OriginalLinkedWorkbookParser parser,
      OriginalLinkedRuleSnapshot snapshots,
      FactorUploadBatchMapper batches,
      FactorIdentityMapper identities,
      com.sanhua.marketingcost.mapper.PriceLinkedItemMapper items) {
    this.items = items;
    this.parser = parser;
    this.snapshots = snapshots;
    this.batches = batches;
    this.identities = identities;
  }

  /** 重新绑定公共因素时复用导入时保存的单位，不受后来料品档案修改影响。 */
  private OriginalLinkedWorkbookParser.ImportContext savedContext(byte[] bytes, String orgCode, Long batchId) {
    try (var book = org.apache.poi.ss.usermodel.WorkbookFactory.create(new java.io.ByteArrayInputStream(bytes))) {
      boolean approval = com.sanhua.marketingcost.formula.workbook.LinkedApprovalTable.layouts(book)
          .stream().anyMatch(com.sanhua.marketingcost.formula.workbook.LinkedApprovalTable.Layout::approval);
      if (!approval) return new OriginalLinkedWorkbookParser.ImportContext(null, Map.of());
    } catch (java.io.IOException error) {
      throw new IllegalArgumentException("读取已保存原稿失败", error);
    }
    if (items == null) throw new IllegalArgumentException("审批原稿缺少已保存规则读取器");
    Map<String, String> units = new LinkedHashMap<>();
    for (var row : items.selectList(com.baomidou.mybatisplus.core.toolkit.Wrappers.lambdaQuery(PriceLinkedItem.class)
        .eq(PriceLinkedItem::getSourceUploadBatchId, batchId))) {
      var key = snapshots.read(row).identity();
      String previous = units.putIfAbsent(key.materialCode(), key.unit());
      if (previous != null && !previous.equals(key.unit()))
        throw new IllegalArgumentException("已保存审批原稿单位冲突：" + key.materialCode());
    }
    return new OriginalLinkedWorkbookParser.ImportContext(orgCode, units);
  }

  public static final class BindingBatch {
    private final Map<Long, OriginalLinkedWorkbookParser.ParsedWorkbook> rules = new HashMap<>();
    private final Map<Long, OriginalLinkedWorkbookParser.ParsedWorkbook> monthlyPowderRules = new HashMap<>();
    private final Map<String, Set<String>> catalogs = new HashMap<>();
    private final Set<Long> legacySnapshots = new java.util.HashSet<>();
  }

  private static Pattern metal(String aliases) {
    return Pattern.compile("(?<![A-Za-z0-9])(?:" + aliases + ")(?![A-Za-z0-9])", Pattern.CASE_INSENSITIVE);
  }

  public static boolean mayNeedQuotationBinding(String description, Set<String> boundKeys) {
    if (description == null || description.isBlank()) return false;
    return QUOTATION_FACTORS.entrySet().stream().anyMatch(entry -> !boundKeys.contains(entry.getKey())
        && entry.getValue().matcher(description).find());
  }

  /** The description selects old rules to check. Bindings come only from the hashed, selected workbook row. */
  public OriginalLinkedWorkbookParser.Rule restoreQuotationFactors(PriceLinkedItem item,
      OriginalLinkedWorkbookParser.Rule saved) {
    return restoreQuotationFactors(item, saved, null);
  }

  OriginalLinkedWorkbookParser.Rule restoreQuotationFactors(PriceLinkedItem item,
      OriginalLinkedWorkbookParser.Rule saved, String pricingMonth) {
    if (item.getSourceUploadBatchId() == null || !mayNeedQuotationBinding(saved.sourceFormulaText(),
        saved.factors().values().stream().map(OriginalLinkedWorkbookParser.FactorInput::canonicalKey)
            .collect(java.util.stream.Collectors.toSet()))) return saved;
    var batch = quotationSources.get(item.getSourceUploadBatchId(), ignored -> new BindingBatch());
    OriginalLinkedWorkbookParser.Rule restored;
    synchronized (batch) {
      restored = read(item, batch, pricingMonth);
    }
    var originalAddresses = saved.factors().values().stream()
        .map(OriginalLinkedWorkbookParser.FactorInput::address).collect(java.util.stream.Collectors.toSet());
    boolean hasNewFactor = restored.factors().values().stream().anyMatch(factor ->
        QUOTATION_FACTORS.containsKey(factor.canonicalKey()) && !originalAddresses.contains(factor.address()));
    if (!hasNewFactor) return saved;
    boolean sameBindings = saved.factors().values().stream().allMatch(prior -> restored.factors().values().stream()
        .anyMatch(factor -> factor.address().equals(prior.address()) && factor.canonicalKey().equals(prior.canonicalKey())
            && factor.unit() == prior.unit()));
    if (!sameBindings || !saved.sourceFormula().equals(restored.sourceFormula())
        || saved.taxIncluded() != restored.taxIncluded() || saved.originalPrice().compareTo(restored.originalPrice()) != 0)
      throw new IllegalArgumentException("旧联动公式与已保存原稿的计算依据不一致：" + item.getId());
    return restored;
  }

  public OriginalLinkedWorkbookParser.Rule read(PriceLinkedItem item, BindingBatch batch) {
    return read(item, batch, null);
  }

  public OriginalLinkedWorkbookParser.Rule read(PriceLinkedItem item, BindingBatch batch, String pricingMonth) {
    // 先校验已保存来源身份，不能通过重新解析文件掩盖损坏的原稿记录。
    var original = snapshots.read(item);
    if (item.getSourceUploadBatchId() == null) return OriginalLinkedFactorPeriod.forMonth(original, pricingMonth);
    var rules = OriginalLinkedFactorPeriod.applies(item.getBusinessUnitType(), item.getOrgCode(), pricingMonth)
        ? batch.monthlyPowderRules : batch.rules;
    var parsed =
        rules.computeIfAbsent(
            item.getSourceUploadBatchId(),
            id -> {
              var source = batches.findSourceWorkbook(id);
              if (source == null) throw new IllegalArgumentException("原稿来源批次不存在：" + id);
              byte[] bytes = source.getSourceWorkbook();
              // 早期已验收原稿没有整份文件列，其已绑定的公式快照仍为权威来源。
              if (bytes == null) {
                if (VERSION.equals(source.getParserVersion()))
                  throw new IllegalArgumentException("原稿工作簿来源缺失：批次=" + id);
                batch.legacySnapshots.add(id);
                return new OriginalLinkedWorkbookParser.ParsedWorkbook(java.util.List.of(), java.util.List.of());
              }
              if (!PriceLinkedImportFileDigest.sha256(bytes).equals(source.getFileSha256()))
                throw new IllegalArgumentException("原稿工作簿与来源摘要不一致：批次=" + id);
              var workbook =
                  parser.parseWithCatalog(
                      bytes,
                      source.getFileName(),
                      item.getBusinessUnitType(),
                      org ->
                          batch.catalogs.computeIfAbsent(
                              item.getBusinessUnitType() + ":" + org,
                              ignored ->
                                  Set.copyOf(
                                      identities.findFinanceManagedKeys(
                                          item.getBusinessUnitType(), org))),
                      savedContext(bytes, item.getOrgCode(), id), pricingMonth);
              return workbook;
            });
    for (var error : parsed.errors())
      if (error.row() == null || (original.sheet().equals(error.sheet()) && original.row() == error.row()))
        throw new IllegalArgumentException("原稿财务因素绑定失败：批次=" + item.getSourceUploadBatchId()
            + "，" + error.sheet() + "!" + error.row() + "：" + error.message());
    if (batch.legacySnapshots.contains(item.getSourceUploadBatchId()))
      return OriginalLinkedFactorPeriod.forMonth(original, pricingMonth);
    // 同一身份可能有多个待确认的来源行；只能重读实际已选行，不能回到工作簿第一条。
    var resolved = parsed.rules().stream().filter(r -> r.sheet().equals(original.sheet())
        && r.row() == original.row() && r.identity().identityKey().equals(item.getRuleIdentityKey()))
        .findFirst().orElse(null);
    if (resolved == null) throw new IllegalArgumentException("原稿工作簿中找不到已发布规则：" + item.getId());
    return resolved;
  }
}
