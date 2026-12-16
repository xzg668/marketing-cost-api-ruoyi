package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.costing.OemCompressorRates;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import java.math.BigDecimal;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/three-expense-rates/compressor-oem")
public class OemCompressorRateController {
  private final OemCompressorRates rates;

  public OemCompressorRateController(OemCompressorRates rates) {
    this.rates = rates;
  }

  public record Change(@NotNull(message = "请输入压缩机 OEM 费用率") BigDecimal rate,
      @NotNull(message = "请重新读取当前费率") Long expectedRevision) {}

  @GetMapping
  @PreAuthorize("@ss.hasPermi('base:three-expense:list')")
  public CommonResult<OemCompressorRates.Rate> current() {
    return CommonResult.success(rates.current(BusinessUnitContext.getCurrentBusinessUnitType()));
  }

  @PutMapping
  @PreAuthorize("@ss.hasPermi('base:three-expense:edit')")
  @OperationLog(module = "压缩机 OEM 费用率", operationType = OperationType.UPDATE)
  public CommonResult<OemCompressorRates.Rate> update(@Valid @RequestBody Change change) {
    return CommonResult.success(rates.save(BusinessUnitContext.getCurrentBusinessUnitType(),
        change.rate(), change.expectedRevision()));
  }
}
