package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import cn.iocoder.yudao.framework.common.pojo.PageResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.costing.OemProductDefaults;
import com.sanhua.marketingcost.service.costing.QuoteItemOem;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/oem-product-defaults")
public class OemProductDefaultController {
  private final OemProductDefaults defaults;

  public OemProductDefaultController(OemProductDefaults defaults) {
    this.defaults = defaults;
  }

  @GetMapping
  @PreAuthorize("@ss.hasPermi('base:oem-product:list')")
  public CommonResult<PageResult<OemProductDefaults.Entry>> list(
      @RequestParam(required = false) String keyword, @RequestParam(defaultValue = "1") int pageNo,
      @RequestParam(defaultValue = "20") int pageSize) {
    return CommonResult.success(defaults.page(unit(), keyword, pageNo, pageSize));
  }

  public record Change(@NotNull Boolean oem, @NotNull Boolean auxiliaryRequired,
      @NotNull Boolean toolingOverhaulIncluded, @NotNull @Positive Long expectedRevision) {}

  @PutMapping("/{id}")
  @PreAuthorize("@ss.hasPermi('base:oem-product:list') and @ss.hasPermi('ingest:quote:list')"
      + " and @ss.hasAnyRole('admin','bu_director','bu_staff')")
  @OperationLog(module = "OEM产品默认选择", operationType = OperationType.UPDATE)
  public CommonResult<Boolean> change(@PathVariable long id, @Valid @RequestBody Change request) {
    defaults.update(unit(), id, request.expectedRevision(),
        new QuoteItemOem(request.oem(), request.auxiliaryRequired(), request.toolingOverhaulIncluded()));
    return CommonResult.success(true);
  }

  private String unit() {
    String unit = BusinessUnitContext.getCurrentBusinessUnitType();
    if (!StringUtils.hasText(unit)) throw new AccessDeniedException("请先选择业务单元");
    return unit;
  }
}
