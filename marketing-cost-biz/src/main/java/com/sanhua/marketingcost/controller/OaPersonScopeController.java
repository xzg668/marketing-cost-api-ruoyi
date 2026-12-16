package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.integration.oa.directory.OaPersonDirectoryService;
import com.sanhua.marketingcost.integration.oa.directory.OaPersonDirectorySyncScheduler;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/system/oa-person-scope")
@PreAuthorize("@ss.hasRole('admin')")
public class OaPersonScopeController {
  private final OaPersonDirectoryService directory;
  private final OaPersonDirectorySyncScheduler scheduler;

  public OaPersonScopeController(OaPersonDirectoryService directory, OaPersonDirectorySyncScheduler scheduler) {
    this.directory = directory;
    this.scheduler = scheduler;
  }

  public record AddDepartments(@NotEmpty(message = "请勾选新增部门")
      List<@NotBlank @Size(max = 100) String> departmentIds) {}

  @GetMapping
  public CommonResult<OaPersonDirectoryService.ScopeView> get() {
    return CommonResult.success(directory.view());
  }

  @GetMapping("/status")
  public CommonResult<OaPersonDirectorySyncScheduler.Status> status() {
    return CommonResult.success(scheduler.status());
  }

  @PostMapping
  @OperationLog(module = "OA 人员同步范围配置", operationType = OperationType.UPDATE)
  public CommonResult<OaPersonDirectorySyncScheduler.Status> add(@Valid @RequestBody AddDepartments request) {
    try {
      return CommonResult.success(scheduler.start(request.departmentIds()));
    } catch (IllegalStateException conflict) {
      return CommonResult.error(409, conflict.getMessage());
    }
  }
}
