package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.quotefinal.DivisionQuoters;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/division-quoters")
@PreAuthorize("@ss.hasRole('admin') and @ss.hasPermi('base:division-quoter:manage')")
public class DivisionQuoterController {
  private final DivisionQuoters quoters;

  public DivisionQuoterController(DivisionQuoters quoters) {
    this.quoters = quoters;
  }

  @GetMapping
  public CommonResult<DivisionQuoters.Directory> list() {
    return CommonResult.success(quoters.directory(BusinessUnitContext.getCurrentBusinessUnitType()));
  }

  @PostMapping
  @OperationLog(module="事业部报价员配置",operationType=OperationType.INSERT)
  public CommonResult<Boolean> create(@RequestBody DivisionQuoters.Edit edit, Authentication actor) {
    quoters.save(BusinessUnitContext.getCurrentBusinessUnitType(),null,edit,actor.getName());
    return CommonResult.success(true);
  }

  @PutMapping("/{id}")
  @OperationLog(module="事业部报价员配置",operationType=OperationType.UPDATE,targetIdParam="id")
  public CommonResult<Boolean> update(@PathVariable long id, @RequestBody DivisionQuoters.Edit edit,
      Authentication actor) {
    quoters.save(BusinessUnitContext.getCurrentBusinessUnitType(),id,edit,actor.getName());
    return CommonResult.success(true);
  }
}
