package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.integration.oa.OaWorkflowAccessPolicy;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.costing.OemProductDefaults;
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
  private final OemProductDefaults defaults;
  private final OaWorkflowAccessPolicy workflow;

  private final com.sanhua.marketingcost.service.QuotePricingPeriod periods;
  private final com.sanhua.marketingcost.service.QuoteCostingWorkspaceService workspaces;

  public QuoteItemOemController(JdbcTemplate jdbc, QuoteItemOemStore store, OaWorkflowAccessPolicy workflow,
      com.sanhua.marketingcost.service.QuotePricingPeriod periods,
      com.sanhua.marketingcost.service.QuoteCostingWorkspaceService workspaces, OemProductDefaults defaults) {
    this.defaults = defaults;
    this.periods = periods;
    this.workspaces = workspaces;
    this.jdbc = jdbc;
    this.store = store;
    this.workflow = workflow;
  }

  public record Selection(@NotNull Boolean oem, @NotNull Boolean expectedOem,
      Boolean auxiliaryRequired, Boolean expectedAuxiliaryRequired, Boolean toolingOverhaulIncluded,
      Boolean expectedToolingOverhaulIncluded, Long expectedProductRevision) {
    QuoteItemOem requested(QuoteItemOem prior) {
      return new QuoteItemOem(oem, auxiliaryRequired == null ? prior.auxiliaryRequired() : auxiliaryRequired,
          toolingOverhaulIncluded == null ? prior.toolingOverhaulIncluded() : toolingOverhaulIncluded);
    }
  }

  private record Item(long formId, OemProductDefaults.Product product) {}

  @PutMapping
  @PreAuthorize("@ss.hasPermi('ingest:quote:list') and @ss.hasAnyRole('admin','bu_director','bu_staff')")
  @OperationLog(module = "报价产品是否OEM", operationType = OperationType.UPDATE)
  @QuotationWrite(holdUntilCompletion = true)
  @Transactional
  public CommonResult<Boolean> change(@PathVariable String oaNo, @PathVariable long itemId,
      @Valid @RequestBody Selection selection) {
    Item item = jdbc.query("""
        SELECT f.id,COALESCE(NULLIF(TRIM(i.business_unit_type),''),f.business_unit_type) AS unit,
               i.material_no,i.sunl_model,i.spec,i.product_name
        FROM oa_form f JOIN oa_form_item i ON i.oa_form_id=f.id
        WHERE f.oa_no=? AND i.id=? AND f.deleted=0 AND i.deleted=0
        FOR UPDATE
        """, (row, index) -> new Item(row.getLong("id"), new OemProductDefaults.Product(
            row.getString("unit"), row.getString("material_no"), row.getString("sunl_model"),
            row.getString("spec"), row.getString("product_name"))),
        oaNo, itemId).stream().findFirst().orElseThrow(() -> new IllegalArgumentException("报价产品行不存在"));
    var product = item.product();
    if (product.unit() == null || !Objects.equals(product.unit(), BusinessUnitContext.getCurrentBusinessUnitType())) {
      throw new IllegalArgumentException("报价产品行不属于当前业务单元");
    }
    workflow.requireCosting(item.formId());
    workflow.requireItemOpen(item.formId(), itemId);
    var current = store.forItem(itemId);
    var savedDefault = defaults.lock(product);
    // 老窗口只改辅料时保留本行工装选择。未选行第一次开启时才参考产品默认值。
    var requested = selection.requested(current.enabled() || savedDefault == null ? current : savedDefault.choice());
    if (!current.equals(requested)) {
      if (current.enabled() != selection.expectedOem()
          || current.auxiliaryRequired() != Boolean.TRUE.equals(selection.expectedAuxiliaryRequired())
          || (selection.expectedToolingOverhaulIncluded() != null
              && current.toolingOverhaulIncluded() != selection.expectedToolingOverhaulIncluded())) {
        throw new IllegalArgumentException("OEM、辅料或工装大修费选择已变化，请刷新后重试");
      }
      // 本行保留原快照。只改辅料或工装时，不用旧报价中未修改的值覆盖产品的新默认值。
      var nextDefault = requested;
      if (current.enabled() && requested.enabled() && savedDefault != null && savedDefault.oem()) {
        nextDefault = new QuoteItemOem(true,
            current.auxiliaryRequired() == requested.auxiliaryRequired()
                ? savedDefault.auxiliaryRequired() : requested.auxiliaryRequired(),
            current.toolingOverhaulIncluded() == requested.toolingOverhaulIncluded()
                ? savedDefault.toolingOverhaulIncluded() : requested.toolingOverhaulIncluded());
      }
      defaults.remember(product, savedDefault, nextDefault, selection.expectedProductRevision());
      store.save(item.formId(), itemId, requested);
      workspaces.markItemStale(itemId, periods.currentMonth(product.unit()), "OEM_SELECTION_CHANGED");
    }
    return CommonResult.success(selection.oem());
  }
}
