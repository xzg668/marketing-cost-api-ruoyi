package com.sanhua.marketingcost.service.pricing;

import com.sanhua.marketingcost.entity.SupplierSupplyRatio;
import com.sanhua.marketingcost.util.SupplierSupplyRatioNormalizeUtils;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.HashSet;
import java.util.List;
import java.util.TreeSet;
import org.springframework.util.StringUtils;

/** 报价员只选择主供。展示和写入都从同一组有效报价计算比例。 */
public record SupplierQuickRatios(BigDecimal selected, BigDecimal other,
    @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
    String highestSupplierCode) {
  public static SupplierQuickRatios offer(SupplierPriceReview review) {
    return offer(review, List.of());
  }

  public static SupplierQuickRatios offer(SupplierPriceReview review, List<SupplierSupplyRatio> current) {
    boolean purchase = SupplierPriceSelectionService.SRM_PURCHASE.equals(review.scope().priceType());
    if (purchase && !SupplierPriceSelectionService.WAIT_IMPORT.equals(review.status())) return null;
    if (review.candidates().size() < 2) return null;

    // 未参与本次报价的已知正比率也不能覆盖。已有零比率的供应商不可被快选恢复。
    if (current.stream().anyMatch(row -> row.getSupplyRatio() != null && row.getSupplyRatio().signum() > 0))
      return null;
    var index = SupplierRatioPricePolicy.index(current);
    var matched = new HashSet<Long>();
    var codes = new TreeSet<String>(String.CASE_INSENSITIVE_ORDER);
    for (var row : review.candidates()) {
      var price = row.price();
      var code = SupplierSupplyRatioNormalizeUtils.normalizeToNull(price.supplierCode());
      var previous = SupplierRatioPricePolicy.match(index, price);
      if (previous != null && (previous.getSupplyRatio() != null || previous.getEffectiveFrom() != null
          || previous.getEffectiveTo() != null || !matched.add(previous.getId()))) return null;
      if (row.supplyRatio() != null || code == null || !codes.add(code)
          || !StringUtils.hasText(price.supplierName()) || price.unitPrice() == null || price.unitPrice().signum() < 0)
        return null;
    }
    for (var relation : current) {
      var code = SupplierSupplyRatioNormalizeUtils.normalizeToNull(relation.getSupplierCode());
      if (code != null && codes.contains(code) && !matched.contains(relation.getId())) return null;
    }
    var prices = review.candidates().stream().map(SupplierPriceReview.Candidate::price).toList();
    if (SupplierPriceSelectionService.samePrice(prices)) return null;
    // 普通采购由报价员选主供。最高价审核按服务端原始精度决定主供，前端仅预览。
    String highest = purchase ? null : SupplierRatioPricePolicy.highest(prices).supplierCode();

    int count = codes.size();
    // 两家 51/49。三家起，先均分 99%，剩余 1% 和除不尽的尾差都归主供。
    BigDecimal other = count == 2 ? new BigDecimal("0.49")
        : new BigDecimal("0.99").divide(BigDecimal.valueOf(count), count < 100 ? 4 : 6, RoundingMode.DOWN);
    if (other.signum() == 0) return null;
    return new SupplierQuickRatios(BigDecimal.ONE.subtract(other.multiply(BigDecimal.valueOf(count - 1))), other, highest);
  }
}
