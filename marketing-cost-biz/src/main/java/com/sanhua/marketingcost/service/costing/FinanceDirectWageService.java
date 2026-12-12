package com.sanhua.marketingcost.service.costing;

import com.sanhua.marketingcost.mapper.*;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPendingState;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class FinanceDirectWageService {
  public record State(BigDecimal cmsAmount, FinanceDirectWageMapper.Wage entry,
      FinanceDirectWageMapper.Correction correction, long cmsChangeId, String cmsPeriod) {
    // Preserve the original numeric display field; compare the exact decimal value the editor opened.
    @com.fasterxml.jackson.annotation.JsonProperty
    public String cmsAmountText() { return cmsAmount == null ? null : cmsAmount.toPlainString(); }
  }
  public record Input(BigDecimal amount, String note, Long expectedRevision,
      BigDecimal expectedCmsAmount, Long expectedCmsChangeId) {}
  private final OaFormItemMapper items;
  private final CmsCostSourceEffectiveMapper cms;
  private final FinanceDirectWageMapper wages;
  private final TechnicalDataPendingState pending;

  public FinanceDirectWageService(OaFormItemMapper items, CmsCostSourceEffectiveMapper cms,
      FinanceDirectWageMapper wages, TechnicalDataPendingState pending) {
    this.items = items;
    this.cms = cms;
    this.wages = wages;
    this.pending = pending;
  }

  @Transactional(readOnly = true)
  public State read(long itemId, String code, int year) {
    String unit = BusinessUnitContext.getCurrentBusinessUnitType();
    var item = items.selectById(itemId);
    if (item == null || unit == null || !unit.equals(item.getBusinessUnitType()))
      throw new AccessDeniedException("无权查看该报价产品");
    if (code == null || code.isBlank() || !code.equals(item.getMaterialNo() == null ? null : item.getMaterialNo().trim())
        || year < 1000 || year > 9999) throw new IllegalArgumentException("请核对成品料号和工资年度");
    var current = cms.selectSalarySources(year, unit, List.of(code)).stream()
        .filter(row -> "SALARY_DIRECT".equals(row.getSourceType())).toList();
    if (current.size() > 1 || !current.isEmpty() && (current.getFirst().getAmountYuan() == null
        || current.getFirst().getAmountYuan().signum() < 0)) throw new IllegalArgumentException("CMS 直接人工来源异常，请核实");
    BigDecimal cmsAmount = current.isEmpty() ? null : current.getFirst().getAmountYuan();
    return new State(cmsAmount, wages.find(code, year),
        wages.latestCorrection(code, year, unit), wages.lastCmsChange(code, year, unit, cmsAmount),
        current.isEmpty() ? null : current.getFirst().getPeriod());
  }

  @Transactional(isolation = org.springframework.transaction.annotation.Isolation.READ_COMMITTED)
  public State save(long itemId, String code, int year, Input input, String operator) {
    String unit = BusinessUnitContext.getCurrentBusinessUnitType();
    cms.lockCurrentCorrection(year, unit, code);
    var state = read(itemId, code, year);
    if (input == null || input.amount() == null || input.amount().signum() < 0
        || input.amount().scale() > 6 || input.amount().compareTo(new BigDecimal("1000000000000")) >= 0)
      throw new IllegalArgumentException("请输入非负的元/件金额，最多六位小数");
    if (input.note() == null || input.note().isBlank() || input.note().strip().length() > 500)
      throw new IllegalArgumentException("请填写 1 至 500 字的补录说明");
    String note = input.note().strip();
    boolean correcting = state.cmsAmount() != null || state.correction() != null && state.correction().active();
    if (correcting || input.expectedCmsChangeId() != null) {
      if (!correcting || input.expectedCmsChangeId() == null || input.expectedCmsChangeId() != state.cmsChangeId()
          || !sameAmount(input.expectedCmsAmount(), state.cmsAmount())) throw conflict();
      long revision = state.correction() == null ? 0 : state.correction().revision();
      if (input.expectedRevision() == null || input.expectedRevision() != revision) throw conflict();
      BigDecimal baseline = state.cmsAmount() == null ? state.correction().cmsAmount() : state.cmsAmount();
      try {
        wages.addCorrection(code, year, unit, input.amount(), note, revision + 1, baseline, state.cmsChangeId(), operator,
            state.cmsAmount() == null ? state.correction().cmsPeriod() : state.cmsPeriod());
      } catch (DuplicateKeyException ex) { throw conflict(); }
    } else {
      saveMissing(code, year, input, operator, state.entry(), note);
    }
    pending.changed(new TechnicalDataPendingState.Change(Set.of("SALARY"), null, Set.of(code), Set.of()));
    return read(itemId, code, year);
  }

  private boolean sameAmount(BigDecimal a, BigDecimal b) {
    return a == null ? b == null : b != null && a.compareTo(b) == 0;
  }

  private void saveMissing(String code, int year, Input input, String operator, FinanceDirectWageMapper.Wage entry, String note) {
    var expected = entry == null ? 0L : entry.revision();
    if (input.expectedRevision() == null || input.expectedRevision() != expected) throw conflict();
    try {
      if (entry == null) wages.create(code, year, input.amount(), note, operator);
      else if (wages.change(code, year, input.amount(), note, operator, expected) != 1) throw conflict();
    } catch (DuplicateKeyException ex) {
      throw conflict();
    }
  }

  private static IllegalArgumentException conflict() {
    return new IllegalArgumentException("工资来源或补录记录已更新，请重新打开后核对");
  }
}
