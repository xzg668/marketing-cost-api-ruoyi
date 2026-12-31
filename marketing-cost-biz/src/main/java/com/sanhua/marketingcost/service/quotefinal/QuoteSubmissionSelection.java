package com.sanhua.marketingcost.service.quotefinal;

import com.sanhua.marketingcost.service.quotefinal.QuoteFinalSubmissionService.CostLine;
import com.sanhua.marketingcost.service.quotefinal.QuoteFinalSubmissionService.Selection;
import java.util.*;

/** 只向 OA 写本次明细。本地快照同时保留前面各事业部已成功提交的原始行。 */
record QuoteSubmissionSelection(List<CostLine> sending, List<CostLine> snapshot, Map<Integer,Integer> monthsByRow,
    List<Long> newItems) {
  static QuoteSubmissionSelection choose(List<CostLine> costs, List<Selection> products,
      DivisionHandoff handoff, boolean needsValidity, Set<Long> resubmittable, List<Long> previousItems) {
    boolean resubmitting = !resubmittable.isEmpty();
    var picks = new HashMap<Long,Selection>();
    if (products != null) for (var product : products) {
      if (product == null || product.itemId() == null || picks.put(product.itemId(), product) != null) {
        throw new IllegalArgumentException("提交的产品明细缺失或重复，请重新勾选");
      }
    }
    boolean wholeWithoutValidity = !resubmitting && !needsValidity && !handoff.requiresSelection() && picks.isEmpty();
    if (picks.isEmpty() && (resubmitting || handoff.requiresSelection())) throw new IllegalArgumentException("请勾选本次负责的产品");
    var sending = new ArrayList<CostLine>();
    var newItems = new ArrayList<Long>();
    var snapshot = new ArrayList<CostLine>();
    var months = new LinkedHashMap<Integer,Integer>();
    int remaining = 0;
    for (var line : costs) {
      if (line.submitted() && !(resubmittable.contains(line.itemId()) && picks.containsKey(line.itemId()))) {
        snapshot.add(line);
        continue;
      }
      var product = picks.remove(line.itemId());
      if (product == null && !wholeWithoutValidity) {
        if (handoff.requiresAllRemaining()) throw new IllegalArgumentException("第 " + line.sourceRowIndex()
            + " 行尚未提交，请选齐剩余产品" + (needsValidity ? "并选择成本有效期" : ""));
        remaining++;
        continue;
      }
      if (previousItems.contains(line.itemId()) && !resubmittable.contains(line.itemId())) {
        throw new IllegalArgumentException("上期已交的产品只能由原报价员按本月成本再次提交");
      }
      if (!"READY".equals(line.status())) {
        if (line.message() != null && !line.message().isBlank()) {
          throw new IllegalArgumentException("第 " + line.sourceRowIndex() + " 行" + line.message());
        }
        throw new IllegalArgumentException("第 " + line.sourceRowIndex() + " 行尚未完成有效核算，请处理后重新确认");
      }
      Integer month = null;
      if (needsValidity) {
        month = product.month(line.sourceRowIndex());
        months.put(line.sourceRowIndex(), month);
      }
      var selected = line.confirmed(month, line.submitted() ? line.submittedDivisions() : handoff.mine());
      if (!line.submitted()) newItems.add(line.itemId());
      sending.add(selected);
      snapshot.add(selected);
    }
    if (!picks.isEmpty()) throw new IllegalArgumentException("所选产品不属于本单或已提交，请刷新后重新勾选");
    if (sending.isEmpty()) throw new IllegalArgumentException("请选择本次负责的产品");
    if (remaining < handoff.next().size()) throw new IllegalArgumentException("剩余产品不足以分给其他报价员，请核对本次勾选范围");
    return new QuoteSubmissionSelection(sending, snapshot, months, newItems);
  }
}
