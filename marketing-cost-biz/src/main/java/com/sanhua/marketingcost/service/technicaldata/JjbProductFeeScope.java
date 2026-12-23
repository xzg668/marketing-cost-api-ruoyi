package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.mapper.OaFormItemMapper;
import com.sanhua.marketingcost.mapper.QuoteCostingWorkspaceMapper;
import com.sanhua.marketingcost.security.QuoteVisibilityContext;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.jjb.JjbVersionAccess;
import com.sanhua.marketingcost.service.reprice.MonthlyQuotationControl;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

@Service
public class JjbProductFeeScope {
  public record Result(JjbVersionAccess.Owned owned, String reason) {}

  private final JjbVersionAccess versions;
  private final QuoteCostingWorkspaceMapper workspaces;
  private final OaFormItemMapper items;
  private final JdbcTemplate jdbc;
  private final QuotePricingPeriod period;
  private final MonthlyQuotationControl quotation;
  private final OaWorkflowAccessPolicy workflow;

  public JjbProductFeeScope(JjbVersionAccess versions, QuoteCostingWorkspaceMapper workspaces,
      OaFormItemMapper items, JdbcTemplate jdbc, QuotePricingPeriod period,
      MonthlyQuotationControl quotation, OaWorkflowAccessPolicy workflow) {
    this.versions = versions;
    this.workspaces = workspaces;
    this.items = items;
    this.jdbc = jdbc;
    this.period = period;
    this.quotation = quotation;
    this.workflow = workflow;
  }

  public Result read(String oaNo, long itemId, String month, long versionId, boolean lock) {
    var owned = versions.read(oaNo, itemId, versionId);
    if (!QuoteVisibilityContext.canAccessForm(owned.form().getId())) {
      throw new AccessDeniedException("无权办理该报价的新品费用");
    }
    if (lock && items.selectForCostCompletion(itemId, owned.form().getId(), owned.businessUnit()) == null) {
      throw new IllegalArgumentException("报价产品已变化，请重新打开见机表");
    }
    var version = owned.version();
    if (!Objects.equals(month, version.getPricingMonth()) || !Objects.equals(month, period.currentMonth(owned.businessUnit()))) {
      return new Result(owned, "只能为当前生效核算月份补录新品费用");
    }
    if (!"SUCCESS".equals(version.getStatus()) && !"CONFIRMED".equals(version.getStatus())) {
      return new Result(owned, "请从本产品已核算的见机表进入");
    }
    var workspace = workspaces.selectByItemAndMonth(itemId, month);
    Long current = workspace == null ? null : workspace.getCurrentCostVersionId();
    if (current != null) {
      if (!Objects.equals(current, versionId)) return new Result(owned, "请从本产品当前成本版本进入");
    } else {
      // 当月首份见机表可能来自月度调价，此时普通报价尚无工作区。
      if (version.getRepriceNo() == null || version.getRepriceNo().isBlank()) {
        return new Result(owned, "请从本产品当前成本版本进入");
      }
      Long latest = jdbc.queryForObject("""
          SELECT MAX(id) FROM lp_quote_cost_run_version
          WHERE oa_form_item_id=? AND oa_no=? AND business_unit_type=? AND pricing_month=?
            AND status IN ('SUCCESS','CONFIRMED')
          """, Long.class, itemId, oaNo, owned.businessUnit(), month);
      if (!Objects.equals(latest, versionId)) return new Result(owned, "请从本产品当前成本版本进入");
    }
    if (quotation.blocked(owned.businessUnit())) return new Result(owned, "月度调价期间暂停办理新品费用");
    try {
      workflow.requireCosting(owned.form().getId());
      workflow.requireItemOpen(owned.form().getId(), itemId);
    } catch (IllegalArgumentException closed) {
      return new Result(owned, closed.getMessage());
    }
    return new Result(owned, null);
  }
}
