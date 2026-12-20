package com.sanhua.marketingcost.service.pricing;

import com.sanhua.marketingcost.entity.SupplierPriceDecision;
import com.sanhua.marketingcost.entity.SupplierSupplyRatio;
import com.sanhua.marketingcost.mapper.SupplierPriceDecisionMapper;
import com.sanhua.marketingcost.mapper.SupplierSupplyRatioMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.stereotype.Service;

@Service
public class SupplierPriceSelectionService {
  public static final String SRM_PURCHASE = "SRM_PURCHASE";

  public static SupplierPriceReview requireRatio(
      SupplierPriceScope scope, List<SupplierPriceCandidate> candidates, List<SupplierSupplyRatio> ratios) {
    var bySupplier = SupplierRatioPricePolicy.index(ratios);
    var views = candidateViews(candidates, bySupplier);
    // 确认时必须仍是页面看到的供应商和单据，即使新单价格恰好相同。
    var displayed = candidates.stream().sorted(Comparator.comparing(SupplierPriceSelectionService::candidateIdentity))
        .map(candidate -> digest(List.of(text(candidate.supplierName()), text(candidate.sourceType()),
            text(candidate.source()), text(candidate.approvalDate())))).toList();
    var snapshot = digest(List.of(fingerprint(candidates, ratios), digest(displayed)));
    return new SupplierPriceReview(scopeKey(scope), snapshot, scope, views,
        WAIT_IMPORT, null, null, "固定采购价、阶梯价和订单价存在多家供应商，请补齐供货比率");
  }

  public static final String REVIEW_REQUIRED = "SUPPLIER_RATIO_REVIEW_REQUIRED";
  public static final String WAIT_IMPORT = "WAIT_IMPORT";
  public static final String FALLBACK_HIGH = "FALLBACK_HIGH";
  public static final String REPRICE_FALLBACK_HIGH = "REPRICE_FALLBACK_HIGH";
  public static final String NO_PRIMARY_SUPPLIER_PRICE = "NO_PRIMARY_SUPPLIER_PRICE";

  public record Selection(
      SupplierPriceCandidate candidate,
      SupplierSupplyRatio ratio,
      String rule,
      String message,
      SupplierPriceReview review) {}

  private final SupplierSupplyRatioMapper ratios;
  private final SupplierPriceDecisionMapper decisions;

  public SupplierPriceSelectionService(
      SupplierSupplyRatioMapper ratios, SupplierPriceDecisionMapper decisions) {
    this.ratios = ratios;
    this.decisions = decisions;
  }

  public Selection select(SupplierPriceScope scope, List<SupplierPriceCandidate> candidates) {
    boolean supplierFree=candidates.stream().allMatch(c->(c.supplierCode()==null || c.supplierCode().isBlank())
        && (c.supplierName()==null || c.supplierName().isBlank()));
    return select(scope, candidates, supplierFree?List.of():activeRatios(scope));
  }

  public Selection select(
      SupplierPriceScope scope,
      List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active) {
    return selectPolicy(scope,candidates,active,()->scope.oaFormItemId()==null?null:decisions.latest(scopeKey(scope)));
  }

  /** Same selection policy with batch-loaded review input; this operation performs no SQL. */
  public Selection selectPrepared(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,SupplierPriceDecision decision){
    return selectPrepared(scope,candidates,active,decision,false);
  }

  /** Supplemental packaging may automatically use the highest available price when ratios cannot decide. */
  public Selection selectPrepared(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,SupplierPriceDecision decision,boolean packagingHighestFallback){
    return selectPrepared(scope,candidates,active,decision,packagingHighestFallback,false);
  }

  public Selection selectPrepared(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,SupplierPriceDecision decision,SupplierPriceReviewContext reviews) {
    return selectPrepared(scope,candidates,active,decision,reviews,true);
  }

  public Selection selectPrepared(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,SupplierPriceDecision decision,SupplierPriceReviewContext reviews,
      boolean allowPackagingHighestFallback) {
    return selectPrepared(scope,candidates,active,decision,allowPackagingHighestFallback && reviews.packagingHighestFallback(),
        reviews.repriceHighestFallback(scope));
  }

  private Selection selectPrepared(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,SupplierPriceDecision decision,boolean packagingHighestFallback,
      boolean repriceHighestFallback) {
    if(decision!=null && !Objects.equals(scopeKey(scope),decision.getScopeKey()))throw new IllegalArgumentException("Prepared supplier decision belongs to another consumer scope");
    return selectPolicy(scope,candidates,active,()->scope.oaFormItemId()==null?null:decision,
        packagingHighestFallback,repriceHighestFallback);
  }

  private Selection selectPolicy(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,java.util.function.Supplier<SupplierPriceDecision> readDecision){
    return selectPolicy(scope,candidates,active,readDecision,false,false);
  }

  private Selection selectPolicy(SupplierPriceScope scope,List<SupplierPriceCandidate> candidates,
      List<SupplierSupplyRatio> active,java.util.function.Supplier<SupplierPriceDecision> readDecision,
      boolean packagingHighestFallback,boolean repriceHighestFallback){
    int originalCount = candidates.size();
    var perSupplier = highestPerSupplier(candidates);
    // Count quoted suppliers before consulting ratios or excluding a configured supplier.
    if (perSupplier.size() == 1) return new Selection(perSupplier.getFirst(), null,
        originalCount > 1 ? "SAME_SUPPLIER_HIGH" : "SINGLE",
        originalCount > 1 ? "同一供应商存在多条有效价格，取最高价" : "单一供应商，直接取价",
        highestReceipt(scope, perSupplier, perSupplier.getFirst(), active, readDecision));
    var primary=SupplierRatioPricePolicy.primarySuppliers(active);
    if(!primary.isEmpty()) {
      candidates=SupplierRatioPricePolicy.forPrimarySupplier(candidates,active,
          SupplierPriceCandidate::supplierCode,SupplierPriceCandidate::supplierName);
      if(candidates.isEmpty())return new Selection(null,null,NO_PRIMARY_SUPPLIER_PRICE,
          "本价格来源没有供货比率主供方的价格，继续查找后续来源",null);
      var chosen=SupplierRatioPricePolicy.highest(highestPerSupplier(candidates));
      return new Selection(chosen, SupplierRatioPricePolicy.match(SupplierRatioPricePolicy.index(active), chosen),
          "RATIO_MAX", "先按供货比率确定主供方，再采用该方价格；比率并列时取最高价",
          highestReceipt(scope, perSupplier, chosen, active, readDecision));
    }
    candidates = perSupplier;
    if (samePrice(candidates)) {
      // 同一有效取价范围内价格一致，不需要供货比率或人工确认；沿用稳定的供应商并列顺序。
      var same = SupplierRatioPricePolicy.highest(candidates);
      return new Selection(same, null,
          "SAME_PRICE", "各供应商有效单价相同，直接取价", null);
    }
    boolean hadPrices = !candidates.isEmpty();
    candidates = SupplierRatioPricePolicy.eligible(candidates, active);
    var bySupplier = SupplierRatioPricePolicy.index(active);
    if (candidates.isEmpty()) return new Selection(null, null, "NO_PRICE",
        hadPrices ? "有效报价对应供应商已明确退出供货，请补充其他供货价格" : "没有有效价格", null);
    if (candidates.size() == 1) {
      return new Selection(candidates.get(0), SupplierRatioPricePolicy.match(bySupplier, candidates.get(0)), "SINGLE", "单一供应商，直接取价", null);
    }
    SupplierPriceCandidate chosen = SupplierRatioPricePolicy.choose(candidates, active);
    if (chosen != null) {
      return new Selection(
          chosen, SupplierRatioPricePolicy.match(bySupplier, chosen), "RATIO_MAX", "按最大供货比率取价，比率并列时取最高价", null);
    }
    if (active.stream().anyMatch(r -> com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils.isHighestPriceRule(r.getSelectionRule()))) {
      chosen = SupplierRatioPricePolicy.highest(candidates);
      return new Selection(chosen, SupplierRatioPricePolicy.match(bySupplier, chosen),
          "CONFIGURED_HIGH", "供货比率无法确定供应商，按供货比率表配置取最高有效单价", null);
    }
    if (packagingHighestFallback) {
      chosen = SupplierRatioPricePolicy.highest(candidates);
      return new Selection(chosen, SupplierRatioPricePolicy.match(bySupplier, chosen),
          "PACKAGE_AUTO_HIGH", "补录包装无可用供货比率，自动按最高有效单价取价", null);
    }
    String scopeKey = scopeKey(scope);
    String fingerprint = fingerprint(candidates, active);
    SupplierPriceDecision decision = readDecision.get();
    boolean fallback =
        decision != null
            && FALLBACK_HIGH.equals(decision.getDecision())
            && fingerprint.equals(decision.getFingerprint());
    boolean waiting = decision != null && WAIT_IMPORT.equals(decision.getDecision());
    if (repriceHighestFallback && !fallback && !waiting) {
      chosen = candidates.stream().max(Comparator.comparing(SupplierPriceCandidate::unitPrice)
          .thenComparing(SupplierPriceSelectionService::candidateIdentity)
          .thenComparing(SupplierPriceCandidate::key)).orElseThrow();
      return new Selection(chosen, SupplierRatioPricePolicy.match(bySupplier, chosen), REPRICE_FALLBACK_HIGH,
          "沿用原成本已确认的最高价策略，采用本月最高有效单价", null);
    }
    String status = fallback ? FALLBACK_HIGH : waiting ? WAIT_IMPORT : "PENDING";
    String message =
        fallback ? "供货比率不足，已确认无新增审核，按最高价取价" : waiting ? "等待导入供货比率，导入后自动取价" : "供货比率不足，请确认是否有新增审核";
    var views = candidateViews(candidates, bySupplier);
    SupplierPriceReview review =
        new SupplierPriceReview(
            scopeKey,
            fingerprint,
            scope,
            views,
            status,
            fallback || waiting ? decision.getConfirmedBy() : null,
            fallback || waiting ? decision.getConfirmedAt() : null,
            message);
    chosen = fallback ? SupplierRatioPricePolicy.highest(candidates) : null;
    return new Selection(
        chosen,
        chosen == null ? null : SupplierRatioPricePolicy.match(bySupplier, chosen),
        status,
        message,
        review);
  }

  /** 联动价等来源会先筛出主供，只剩一家也需保留原产品的确认依据。其他产品只读取公共比率。 */
  private static SupplierPriceReview highestReceipt(SupplierPriceScope scope, List<SupplierPriceCandidate> prices,
      SupplierPriceCandidate chosen, List<SupplierSupplyRatio> active,
      java.util.function.Supplier<SupplierPriceDecision> readDecision) {
    if (active.stream().noneMatch(row -> "QUOTE_SELECT".equals(row.getSourceType())
        && Objects.equals(row.getSupplierCode(), chosen.supplierCode()))) return null;
    var decision = readDecision.get();
    if (decision == null || !FALLBACK_HIGH.equals(decision.getDecision())
        || active.stream().noneMatch(row -> decision.highestPriceBatchNo().equals(row.getSourceBatchNo())
            && Objects.equals(row.getSupplierCode(), chosen.supplierCode()))) return null;
    return new SupplierPriceReview(scopeKey(scope), decision.getFingerprint(), scope,
        candidateViews(prices, SupplierRatioPricePolicy.index(active)), FALLBACK_HIGH,
        decision.getConfirmedBy(), decision.getConfirmedAt(), "已按确认时最高价设置主供：" + chosen.supplierName());
  }

  private static List<SupplierPriceReview.Candidate> candidateViews(
      List<SupplierPriceCandidate> candidates, Map<String, SupplierSupplyRatio> bySupplier) {
    return candidates.stream().map(candidate -> {
      var ratio = SupplierRatioPricePolicy.match(bySupplier, candidate);
      return new SupplierPriceReview.Candidate(candidate, ratio == null ? null : ratio.getSupplyRatio());
    }).toList();
  }

  /** 写入前用锁定的整组比率复核，包含当次未报价的供应商。 */
  public static boolean matchesReview(SupplierPriceReview review, List<SupplierSupplyRatio> current) {
    var date = review.scope().pricingDate();
    var active = current.stream()
        .filter(row -> row.getEffectiveFrom() == null || !row.getEffectiveFrom().isAfter(date))
        .filter(row -> row.getEffectiveTo() == null || !row.getEffectiveTo().isBefore(date)).toList();
    var prices = review.candidates().stream().map(SupplierPriceReview.Candidate::price).toList();
    return review.fingerprint().equals(fingerprint(prices, active));
  }

  private static List<SupplierPriceCandidate> highestPerSupplier(List<SupplierPriceCandidate> candidates) {
    var groups = new java.util.LinkedHashMap<String, List<SupplierPriceCandidate>>();
    for (var candidate : candidates) {
      String code = com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils.normalizeToNull(candidate.supplierCode());
      String name = com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils.normalizeToNull(candidate.supplierName());
      String supplier = code == null && name == null ? "NO_SUPPLIER:" + candidate.key()
          : com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils.supplierIdentity(code, name);
      groups.computeIfAbsent(supplier, ignored -> new java.util.ArrayList<>()).add(candidate);
    }
    return groups.values().stream().map(group -> group.stream().max(
        java.util.Comparator.comparing(SupplierPriceCandidate::unitPrice)
            .thenComparing(SupplierPriceCandidate::key, java.util.Comparator.nullsFirst(String::compareTo)))
        .orElseThrow()).toList();
  }

  public static boolean samePrice(List<SupplierPriceCandidate> candidates) {
    if (candidates.size() < 2 || candidates.get(0).unitPrice() == null) return false;
    BigDecimal price = candidates.get(0).unitPrice();
    return price.signum() >= 0 && candidates.stream()
        .allMatch(candidate -> candidate.unitPrice() != null && price.compareTo(candidate.unitPrice()) == 0);
  }

  public List<SupplierSupplyRatio> activeRatios(SupplierPriceScope scope) {
    return ratios.selectList(SupplierSupplyRatioMapper.currentQuery(
        scope.businessUnitType(), List.of(scope.materialCode()), scope.pricingDate()));
  }

  /** Bounded batch read of all current relations, independent of supplier/price counts. */
  public java.util.Map<String, List<SupplierSupplyRatio>> prepareRatios(
      String businessUnit, java.util.Set<String> materials, java.time.LocalDate pricingDate) {
    if (materials.isEmpty()) return java.util.Map.of();
    var rows = new ArrayList<com.sanhua.marketingcost.entity.monthly.MonthlySupplierRatioInput>();
    var codes = new ArrayList<>(materials);
    for (int start = 0; start < codes.size(); start += 256)
      rows.addAll(ratios.currentRelations(
          businessUnit, pricingDate, codes.subList(start, Math.min(start + 256, codes.size()))));
    var result = new java.util.LinkedHashMap<String,List<SupplierSupplyRatio>>();
    rows.forEach(row -> result.computeIfAbsent(row.getRequestedMaterialCode(), ignored -> new ArrayList<>()).add(row));
    return result;
  }

  public static String scopeKey(SupplierPriceScope s) {
    return digest(
        List.of(
            text(s.businessUnitType()),
            text(s.oaNo()),
            text(s.oaFormItemId()),
            text(s.periodMonth()),
            text(s.pricingDate()),
            text(s.orgCode()),
            text(s.materialCode()),
            text(s.priceType())));
  }

  private static String fingerprint(
      List<SupplierPriceCandidate> candidates, List<SupplierSupplyRatio> ratios) {
    List<String> values = new ArrayList<>();
    candidates.stream()
        .sorted(Comparator.comparing(SupplierPriceSelectionService::candidateIdentity).thenComparing(SupplierPriceCandidate::key))
        .forEach(
            c ->
                values.add(
                    digest(
                        List.of(
                            c.key(),
                            candidateIdentity(c),
                            number(c.unitPrice()),
                            text(c.effectiveFrom()),
                            text(c.effectiveTo())))));
    values.add("RATIOS");
    ratios.stream()
        .sorted(Comparator.comparing(SupplierPriceSelectionService::ratioIdentity))
        .forEach(r -> values.add(digest(List.of(ratioIdentity(r), number(r.getSupplyRatio())))));
    return digest(values);
  }

  private static String ratioIdentity(SupplierSupplyRatio ratio) {
    return org.springframework.util.StringUtils.hasText(ratio.getSupplierCode()) ? ratio.getSupplierCode()
        : com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils.supplierIdentity(null, ratio.getSupplierName());
  }

  private static String candidateIdentity(SupplierPriceCandidate candidate) {
    return org.springframework.util.StringUtils.hasText(candidate.supplierCode()) ? candidate.supplierCode()
        : text(com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils.supplierIdentity(null, candidate.supplierName()));
  }

  private static String digest(List<String> parts) {
    StringBuilder value = new StringBuilder();
    parts.forEach(p -> value.append(p.length()).append(':').append(p));
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(value.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256不可用", e);
    }
  }

  private static String number(BigDecimal value) {
    return value == null ? "NULL" : value.stripTrailingZeros().toPlainString();
  }

  private static String text(Object value) {
    return Objects.toString(value, "");
  }
}
