package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.reprice.MonthlyRepriceWorkflowService;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/monthly-reprice/1130")
public class MonthlyRepriceWorkflowController {
  private final MonthlyRepriceWorkflowService service;
  public MonthlyRepriceWorkflowController(MonthlyRepriceWorkflowService service) {this.service=service;}
  @GetMapping("/current")
  @PreAuthorize("@ss.hasAnyRole('ADMIN','BU_DIRECTOR') or @ss.hasAnyPermi('price:monthly-reprice:list','ingest:quote:list')")
  public CommonResult<MonthlyRepriceWorkflowService.View> current() {return CommonResult.success(service.current());}
  @PostMapping("/start") @PreAuthorize("@ss.hasAnyRole('ADMIN','BU_DIRECTOR')")
  public CommonResult<MonthlyRepriceWorkflowService.View> start() {return CommonResult.success(service.start());}
  @PostMapping("/{no}/retry") @PreAuthorize("@ss.hasAnyRole('ADMIN','BU_DIRECTOR')")
  public CommonResult<MonthlyRepriceWorkflowService.View> retry(@PathVariable String no,
      @RequestBody com.sanhua.marketingcost.dto.MonthlyRepriceUncalculated.RetrySelection selection) {
    return CommonResult.success(service.retry(no,selection));
  }
  public record Confirmation(Long checkedRevision, Long resultRevision) {
    public Confirmation(long checkedRevision) { this(checkedRevision, null); }

    public Confirmation {
      if ((checkedRevision == null) == (resultRevision == null)
          || (checkedRevision != null && checkedRevision < 0) || (resultRevision != null && resultRevision < 0))
        throw new IllegalArgumentException("请指定一个有效的调价结果版本");
    }
  }
  @PostMapping("/{no}/recheck") @PreAuthorize("@ss.hasAnyRole('ADMIN','BU_DIRECTOR')")
  public CommonResult<MonthlyRepriceWorkflowService.View> recheck(@PathVariable String no) {
    return CommonResult.success(service.recheck(no));
  }
  @PostMapping("/{no}/confirm") @PreAuthorize("@ss.hasAnyRole('ADMIN','BU_DIRECTOR')")
  public CommonResult<MonthlyRepriceWorkflowService.View> confirm(@PathVariable String no,@RequestBody Confirmation request) {
    return CommonResult.success(request.resultRevision() == null
        ? service.confirm(no,request.checkedRevision())
        : service.checkAndConfirm(no,request.resultRevision()));
  }
}
