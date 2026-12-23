package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.aspect.OperationLogDiffContext;
import com.sanhua.marketingcost.service.SysUserService;
import com.sanhua.marketingcost.service.furnace.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/furnace-shift-quotas")
@PreAuthorize("@ss.hasAnyRole('bu_staff','bu_director','admin') and @ss.hasPermi('base:furnace-shift-quota:manage')"
    + " and T(com.sanhua.marketingcost.security.BusinessUnitContext).getCurrentBusinessUnitType() == 'COMMERCIAL'")
public class FurnaceShiftQuotaController {
  private final FurnaceQuotaStore store;
  private final FurnaceQuotaService service;
  private final SysUserService users;

  public FurnaceShiftQuotaController(FurnaceQuotaStore store, FurnaceQuotaService service, SysUserService users) {
    this.store = store;
    this.service = service;
    this.users = users;
  }

  @GetMapping
  public CommonResult<List<FurnaceQuotaStore.Entry>> list() {
    return CommonResult.success(store.list());
  }

  @GetMapping("/{year}/history")
  public CommonResult<List<FurnaceQuotaStore.Change>> history(@PathVariable int year) {
    return CommonResult.success(store.history(year));
  }

  @PostMapping("/calculate")
  public CommonResult<FurnaceQuota> calculate(@RequestBody FurnaceQuota.Input input) {
    return CommonResult.success(FurnaceQuota.calculate(input));
  }

  @PostMapping
  @OperationLog(module = FurnaceQuotaService.MODULE, operationType = OperationType.INSERT)
  public CommonResult<FurnaceQuota> create(@RequestBody FurnaceQuota.Input input) {
    return CommonResult.success(service.create(input, actor()));
  }

  public record Edit(int revision, FurnaceQuota.Input input) {}

  @PutMapping("/{year}")
  @OperationLog(module = FurnaceQuotaService.MODULE, operationType = OperationType.UPDATE,
      targetIdParam = "year", recordDiff = true)
  public CommonResult<FurnaceQuota> edit(@PathVariable String year, @RequestBody Edit request) {
    var change = service.edit(year, request.revision(), request.input(), actor());
    OperationLogDiffContext.record(change.previous().quota(), change.next());
    return CommonResult.success(change.next());
  }

  @GetMapping("/template")
  public ResponseEntity<byte[]> template() throws IOException {
    var download = ContentDisposition.attachment().filename("炉焊单班能耗定额导入模板.xlsx", StandardCharsets.UTF_8).build();
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, download.toString())
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .body(FurnaceQuotaWorkbook.template());
  }

  @PostMapping("/import-preview")
  public CommonResult<FurnaceQuotaService.Preview> preview(@RequestParam MultipartFile file) throws IOException {
    return CommonResult.success(service.preview(upload(file)));
  }

  @PostMapping("/import-confirm")
  public CommonResult<FurnaceQuotaService.Result> confirm(@RequestParam MultipartFile file,
      @RequestParam String fingerprint) throws IOException {
    return CommonResult.success(service.confirm(upload(file), fingerprint, actor()));
  }

  private static FurnaceQuotaWorkbook.Upload upload(MultipartFile file) throws IOException {
    String name = file.getOriginalFilename();
    if (file.isEmpty() || name == null || !name.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
      throw new IllegalArgumentException("请上传非空的 .xlsx 工作簿");
    }
    var temp = Files.createTempFile("furnace-quota-", ".xlsx");
    try {
      file.transferTo(temp);
      return FurnaceQuotaWorkbook.parse(temp, name);
    } finally {
      Files.deleteIfExists(temp);
    }
  }

  private FurnaceQuotaStore.Operator actor() {
    String login = SecurityContextHolder.getContext().getAuthentication().getName();
    var user = users.findByUsername(login);
    if (user == null) throw new AccessDeniedException("找不到当前操作账号");
    String name = user.getNickName();
    return new FurnaceQuotaStore.Operator(user.getUserId(), name == null || name.isBlank() ? login : name);
  }
}
