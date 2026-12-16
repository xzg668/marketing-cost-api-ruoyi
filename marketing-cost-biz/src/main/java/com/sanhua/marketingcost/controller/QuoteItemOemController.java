package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import com.sanhua.marketingcost.service.costing.QuoteItemOemStore;
import com.sanhua.marketingcost.service.reprice.QuotationWrite;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/quote-requests/{oaNo}/items/{itemId}/oem")
public class QuoteItemOemController {
  private final JdbcTemplate jdbc;
  private final QuoteItemOemStore store;
  private final OaWorkflowAccessPolicy workflow;

  private final com.sanhua.marketingcost.service.QuotePricingPeriod periods;
  private final com.sanhua.marketingcost.service.QuoteCostingWorkspaceService workspaces;

  public QuoteItemOemController(JdbcTemplate jdbc, QuoteItemOemStore store, OaWorkflowAccessPolicy workflow,
      com.sanhua.marketingcost.service.QuotePricingPeriod periods,
      com.sanhua.marketingcost.service.QuoteCostingWorkspaceService workspaces) {
    this.periods = periods;
    this.workspaces = workspaces;
    this.jdbc = jdbc;
    this.store = store;
    this.workflow = workflow;
  }

  public record Selection(@NotNull Boolean oem, @NotNull Boolean expectedOem,
      Boolean auxiliaryRequired, Boolean expectedAuxiliaryRequired) {}
  private record Item(long formId, String unit) {}

  @PutMapping
  @PreAuthorize("@ss.hasPermi('ingest:quote:list') and @ss.hasAnyRole('admin','bu_director','bu_staff')")
  @OperationLog(module = "报价产品是否OEM", operationType = OperationType.UPDATE)
  @QuotationWrite(holdUntilCompletion = true)
  @Transactional
  public CommonResult<Boolean> change(@PathVariable String oaNo, @PathVariable long itemId,
      @Valid @RequestBody Selection selection) {
    Item item = jdbc.query("""
        SELECT f.id,COALESCE(NULLIF(TRIM(i.business_unit_type),''),f.business_unit_type)
        FROM oa_form f JOIN oa_form_item i ON i.oa_form_id=f.id
        WHERE f.oa_no=? AND i.id=? AND f.deleted=0 AND i.deleted=0
        FOR UPDATE
        """, (row, index) -> new Item(row.getLong(1), row.getString(2)),
        oaNo, itemId).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("报价产品行不存在"));
    if (item.unit() == null || !Objects.equals(item.unit(), BusinessUnitContext.getCurrentBusinessUnitType())) {
      throw new IllegalArgumentException("报价产品行不属于当前业务单元");
    }
    workflow.requireCosting(item.formId());
    var current = store.forItem(itemId);
    boolean auxiliary = selection.oem() && (selection.auxiliaryRequired() == null
        ? current.auxiliaryRequired() : selection.auxiliaryRequired());
    var requested = new QuoteItemOem(selection.oem(), auxiliary);
    if (!current.equals(requested)) {
      if (current.enabled() != selection.expectedOem()
          || current.auxiliaryRequired() != Boolean.TRUE.equals(selection.expectedAuxiliaryRequired())) {
        throw new IllegalArgumentException("OEM 或辅料选择已变化，请刷新后重试");
      }
      store.save(item.formId(), itemId, requested);
      workspaces.markItemStale(itemId, periods.currentMonth(item.unit()), "OEM_SELECTION_CHANGED");
    }
    return CommonResult.success(selection.oem());
  }
}
