package com.sanhua.marketingcost.service.impl;

import com.sanhua.marketingcost.service.impl.OriginalRangeWorkbookParser.Band;
import com.sanhua.marketingcost.service.impl.OriginalRangeWorkbookParser.Bounds;
import com.sanhua.marketingcost.service.impl.OriginalRangeWorkbookParser.Rule;
import com.sanhua.marketingcost.service.pricing.PriceFactorContext;
import java.math.BigDecimal;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.Comparator;
import java.util.List;
import org.springframework.stereotype.Component;

/** P0/P1固定同一规则，以实际边界重新选档。没有可靠档差证据时明确缺档。 */
@Component
public final class OriginalRangeRuleCalculator {
  private static final BigDecimal VAT = new BigDecimal("1.13");
  private static final BigDecimal FLOAT_TOLERANCE = new BigDecimal("0.000000000001");
  private static final BigDecimal NET_DELTA_TOLERANCE = new BigDecimal("0.0001");
  private static final BigDecimal QUOTATION_NET_DELTA_TOLERANCE = new BigDecimal("0.001");
  private static final String NET_DELTA_TOLERANCE_BASIS = "CONTIGUOUS_NET_PRICE_DELTA_TOLERANCE";
  private static final String QUOTATION_NET_DELTA_BASIS = "QUOTATION_CONTIGUOUS_NET_PRICE_DELTA_TOLERANCE";

  public Result calculate(Rule rule, PriceFactorContext context) {
    var key = rule.identity();
    var scope = context.financial().scope();
    if (!key.materialCode().equals(context.materialCode())
        || !key.businessUnitType().equals(scope.businessUnitType())
        || !key.orgCode().equals(scope.priceOrgCode()))
      throw new IllegalArgumentException("区间规则与财务因素的料号/业务单元/组织不一致");
    return select(rule, context.requiredPrice(rule.factorKey(), rule.factorUnit(), true),
        !"FINANCE_FACTOR".equals(context.inputSource(rule.factorKey())));
  }

  public Result select(Rule rule, BigDecimal factorValue) {
    return select(rule, factorValue, false);
  }

  private Result select(Rule rule, BigDecimal factorValue, boolean quotationInput) {
    if (factorValue == null) throw new IllegalArgumentException("区间行情因素缺失");
    List<Band> hits = rule.bands().stream().filter(b -> b.bounds().contains(factorValue)).toList();
    if (hits.size() > 1) throw problem(rule, "命中重叠档：" + factorValue);
    Band band = hits.isEmpty() ? null : hits.getFirst();
    if (band != null && usable(band)) return result(rule, factorValue, band.price(), band.bounds(), band, null);
    if (band != null && (!quotationInput || !unentered(band))) throw unavailable(rule, band);

    Extrapolation proof = band == null ? extrapolation(rule) : null;
    if (quotationInput && (proof == null || factorValue.compareTo(proof.anchor().bounds().high()) < 0))
      proof = quotationExtrapolation(rule, factorValue);
    if (proof == null && band != null) throw unavailable(rule, band);
    if (proof == null || factorValue.compareTo(proof.anchor().bounds().high()) < 0)
      throw problem(rule, "缺少行情档位且无可靠向上推算依据：" + factorValue);
    BigDecimal steps =
        factorValue
            .subtract(proof.anchor().bounds().low())
            .divide(proof.factorStep(), 0, RoundingMode.FLOOR);
    if (steps.signum() <= 0) throw problem(rule, "缺少行情档位：" + factorValue);
    BigDecimal shift = steps.multiply(proof.factorStep());
    var anchor = proof.anchor().bounds();
    var selected =
        new Bounds(
            anchor.low().add(shift),
            anchor.high().add(shift),
            anchor.lowerInclusive(),
            anchor.upperInclusive());
    // 整数闭区间间的小数间隙仍然是缺档，不能因推算而补齐原稿未定义的边界。
    if (!selected.contains(factorValue)) throw problem(rule, "推算档间存在缺档：" + factorValue);
    BigDecimal price =
        proof.rounding() == null
            ? proof.anchor().price().add(proof.priceStep().multiply(steps))
            : proof.rounding().anchorBeforeRounding().add(proof.priceStep().multiply(steps))
                .setScale(proof.rounding().scale(), RoundingMode.HALF_UP);
    return result(rule, factorValue, price, selected, proof.anchor(), proof);
  }

  public Extrapolation extrapolation(Rule rule) {
    var bands = rule.bands().stream().sorted(Comparator.comparing(b -> b.bounds().low())).toList();
    if (bands.size() < 4) return null;
    // 先使用原公式、稳定档差和供应商说明核实续算。
    int start = 0;
    for (int i = 0; i < bands.size(); i++)
      if (bands.get(i).price() == null || bands.get(i).problem() != null) start = i + 1;
    if (bands.size() - start < 4) return null;
    var evidence = bands.subList(start, bands.size());
    // 有显式 ROUND 时，先从原公式还原舍入前的连续档差，再按末档公式舍入。
    // 不能将末档已舍入的价格当作连续累加起点，也不能从显示精度猜 ROUND。
    if (OriginalRangeRoundingProof.hasRounding(evidence.getLast()))
      return roundedBands(rule, evidence);
    Extrapolation full = stableBands(rule, evidence, "CONTIGUOUS_ORIGINAL_BANDS");
    if (full != null) return full;
    // 部分原稿低价表头有错误。仅当高档连续稳定、且原稿文字步长与本材料档差格
    // 同时印证时，允许使用高档段；不能只截取最后几个相似值猜测外推。
    for (int offset = 1; offset <= evidence.size() - 4; offset++) {
      Extrapolation tail =
          stableBands(
              rule, evidence.subList(offset, evidence.size()), "SOURCE_NOTE_AND_STABLE_HIGH_BANDS");
      if (tail != null && sourceConfirms(rule, tail)) return tail;
    }
    return start == 0 ? tolerantNetDeltas(rule, evidence, NET_DELTA_TOLERANCE, NET_DELTA_TOLERANCE_BASIS) : null;
  }

  private Extrapolation quotationExtrapolation(Rule rule, BigDecimal factorValue) {
    var pricedSide = rule.bands().stream().filter(band -> band.bounds().low().compareTo(factorValue) <= 0)
        .sorted(Comparator.comparing(band -> band.bounds().low())).toList();
    int end = pricedSide.size();
    while (end > 0 && unentered(pricedSide.get(end - 1))) end--;
    if (end < 4) return null;
    var anchor = pricedSide.get(end - 1);
    if (!usable(anchor) || OriginalRangeRoundingProof.hasRounding(anchor)) return null;
    var last = anchor.bounds();
    var step = last.low().subtract(pricedSide.get(end - 2).bounds().low());
    if (!adjacentBounds(last, step)) return null;
    var width = last.high().subtract(last.low());
    int start = end - 1;
    while (start > 0) {
      var previous = pricedSide.get(start - 1);
      var bounds = previous.bounds();
      if (!usable(previous)
          || pricedSide.get(start).bounds().low().subtract(bounds.low()).compareTo(step) != 0
          || bounds.high().subtract(bounds.low()).compareTo(width) != 0
          || bounds.lowerInclusive() != last.lowerInclusive()
          || bounds.upperInclusive() != last.upperInclusive()) break;
      start--;
    }
    if (end - start < 4) return null;
    return tolerantNetDeltas(rule, pricedSide.subList(start, end), QUOTATION_NET_DELTA_TOLERANCE,
        QUOTATION_NET_DELTA_BASIS);
  }

  private boolean usable(Band band) {
    return band.price() != null && band.problem() == null;
  }

  private boolean unentered(Band band) {
    if (band.price() != null || band.compiled() != null) return false;
    var source = band.source();
    return source == null || "BLANK".equals(source.cellType())
        || "STRING".equals(source.cellType()) && (source.rawValue() == null || source.rawValue().isBlank());
  }

  private IllegalArgumentException unavailable(Rule rule, Band band) {
    return problem(rule, "选中档价格不可用：" + band.address() + "，" + band.problem());
  }

  private boolean sourceConfirms(Rule rule, Extrapolation proof) {
    return OriginalRangeRoundingProof.sourceConfirms(rule, proof);
  }

  private Extrapolation roundedBands(Rule rule, List<Band> evidence) {
    var values = new java.util.ArrayList<BigDecimal>();
    for (var band : evidence) {
      var value = OriginalRangeRoundingProof.beforeRounding(band);
      if (value == null) return null;
      values.add(value);
    }
    int scale = OriginalRangeRoundingProof.scale(evidence.getLast());
    for (int offset = 0; offset <= evidence.size() - 4; offset++) {
      var tail = evidence.subList(offset, evidence.size());
      var proof = stableBands(rule, tail, values.subList(offset, values.size()),
          offset == 0 ? "ORIGINAL_FORMULAS_BEFORE_ROUNDING" : "SOURCE_STEP_AND_FORMULAS_BEFORE_ROUNDING",
          new Rounding(values.getLast(), scale));
      if (proof == null || OriginalRangeRoundingProof.contradictingNote(rule, proof)) continue;
      if (offset == 0 || sourceConfirms(rule, proof)
          || OriginalRangeRoundingProof.lastFormulaConfirms(rule, proof)) return proof;
    }
    return null;
  }

  private Extrapolation stableBands(Rule rule, List<Band> evidence, String basis) {
    return stableBands(rule, evidence, evidence.stream().map(Band::price).toList(), basis, null);
  }

  private Extrapolation stableBands(
      Rule rule, List<Band> evidence, List<BigDecimal> values, String basis, Rounding rounding) {
    BigDecimal step = consistentFactorStep(evidence);
    if (step == null) return null;
    BigDecimal delta = averageDelta(values.getFirst(), values.getLast(), evidence.size());
    if (delta.signum() < 0) return null;
    for (int i = 1; i < values.size(); i++) {
      var expected = values.getFirst().add(delta.multiply(BigDecimal.valueOf(i)));
      if (values.get(i).subtract(expected).abs().compareTo(FLOAT_TOLERANCE) > 0) return null;
    }
    return proof(rule, evidence, step, delta, basis, rounding);
  }

  private Extrapolation tolerantNetDeltas(Rule rule, List<Band> evidence, BigDecimal netTolerance, String basis) {
    BigDecimal step = consistentFactorStep(evidence);
    if (step == null || !adjacentBounds(evidence.getFirst().bounds(), step)) return null;
    var firstDelta = evidence.get(1).price().subtract(evidence.getFirst().price());
    var smallest = firstDelta;
    var largest = firstDelta;
    for (int i = 2; i < evidence.size(); i++) {
      var delta = evidence.get(i).price().subtract(evidence.get(i - 1).price());
      smallest = smallest.min(delta);
      largest = largest.max(delta);
    }
    // 含税原价按同一税率放大容差，避免转换精度影响边界判断。
    var tolerance = rule.taxIncluded() ? netTolerance.multiply(VAT) : netTolerance;
    if (smallest.signum() < 0 || largest.subtract(smallest).compareTo(tolerance) > 0) return null;
    var delta = averageDelta(evidence.getFirst().price(), evidence.getLast().price(), evidence.size());
    var candidate = proof(rule, evidence, step, delta, basis, null);
    return OriginalRangeRoundingProof.contradictingNote(rule, candidate) ? null : candidate;
  }

  private boolean adjacentBounds(Bounds bounds, BigDecimal step) {
    var gap = step.subtract(bounds.high().subtract(bounds.low()));
    if (gap.signum() == 0) return bounds.lowerInclusive() != bounds.upperInclusive();
    // 供应商原稿也使用整数闭区间，例如 85,001–90,000 后接 90,001–95,000。
    return gap.compareTo(BigDecimal.ONE) == 0 && bounds.lowerInclusive() && bounds.upperInclusive()
        && bounds.low().stripTrailingZeros().scale() <= 0
        && bounds.high().stripTrailingZeros().scale() <= 0;
  }

  private BigDecimal consistentFactorStep(List<Band> evidence) {
    var first = evidence.getFirst().bounds();
    var step = evidence.get(1).bounds().low().subtract(first.low());
    if (step.signum() <= 0) return null;
    var width = first.high().subtract(first.low());
    for (int i = 1; i < evidence.size(); i++) {
      var bounds = evidence.get(i).bounds();
      if (bounds.low().compareTo(first.low().add(step.multiply(BigDecimal.valueOf(i)))) != 0
          || bounds.high().subtract(bounds.low()).compareTo(width) != 0
          || bounds.lowerInclusive() != first.lowerInclusive()
          || bounds.upperInclusive() != first.upperInclusive()) return null;
    }
    if (width.compareTo(step) > 0
        || width.compareTo(step) == 0
            && first.lowerInclusive()
            && first.upperInclusive()) return null;
    return step;
  }

  private BigDecimal averageDelta(BigDecimal first, BigDecimal last, int count) {
    return last.subtract(first).divide(BigDecimal.valueOf(count - 1L), MathContext.DECIMAL128);
  }

  private Extrapolation proof(Rule rule, List<Band> evidence, BigDecimal step, BigDecimal delta,
      String basis, Rounding rounding) {
    return new Extrapolation(
        evidence.getLast(),
        step,
        delta,
        rule.taxIncluded(),
        List.copyOf(evidence),
        basis,
        rule.extrapolationSources() == null ? List.of() : rule.extrapolationSources(),
        rounding);
  }

  private Result result(
      Rule rule,
      BigDecimal factor,
      BigDecimal price,
      Bounds bounds,
      Band band,
      Extrapolation proof) {
    if (price.signum() < 0) throw problem(rule, "推算单价不能为负数");
    var netPrice = rule.taxIncluded() ? price.divide(VAT, MathContext.DECIMAL128) : price;
    if (proof != null && proof.usesNetDeltaTolerance()) {
      netPrice = netPrice.setScale(4, RoundingMode.HALF_UP);
      price = rule.taxIncluded() ? netPrice.multiply(VAT) : netPrice;
    }
    return new Result(factor, price, netPrice, bounds, band, proof);
  }

  private IllegalArgumentException problem(Rule rule, String message) {
    return new IllegalArgumentException(
        "物料="
            + rule.identity().materialCode()
            + "，供应商="
            + rule.identity().supplierName()
            + "，"
            + rule.matrixSheet()
            + "第"
            + rule.matrixRow()
            + "行："
            + message);
  }

  public record Extrapolation(
      Band anchor,
      BigDecimal factorStep,
      BigDecimal priceStep,
      boolean taxIncluded,
      List<Band> evidence,
      String basis,
      List<OriginalRangeWorkbookParser.CellSource> supportingSources,
      Rounding rounding) {
    public boolean usesNetDeltaTolerance() {
      return NET_DELTA_TOLERANCE_BASIS.equals(basis) || QUOTATION_NET_DELTA_BASIS.equals(basis);
    }
  }

  /** 末档原公式的舍入位置；旧证据没有此字段时仍按其已保存的线性档差读取。 */
  public record Rounding(BigDecimal anchorBeforeRounding, int scale) {}

  public record Result(
      BigDecimal factorValue,
      BigDecimal sourcePrice,
      BigDecimal priceExcludingTax,
      Bounds selectedBounds,
      Band sourceBand,
      Extrapolation extrapolation) {}
}
