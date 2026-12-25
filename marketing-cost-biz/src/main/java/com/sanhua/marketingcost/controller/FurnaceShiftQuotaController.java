package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.aspect.OperationLogDiffContext;
import com.sanhua.marketingcost.service.SysUserService;
import com.sanhua.marketingcost.service.furnace.*;
import com.sanhua.marketingcost.dto.FurnaceType;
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
  private final FurnaceProcessSheet processes;

  public FurnaceShiftQuotaController(FurnaceQuotaStore store, FurnaceQuotaService service, SysUserService users,
      FurnaceProcessSheet processes) {
    this.processes = processes;
    this.store = store;
    this.service = service;
    this.users = users;
  }

  @GetMapping
  public CommonResult<List<FurnaceQuotaStore.Entry>> list(@RequestParam FurnaceType type) {
    return CommonResult.success(store.list(type));
  }

  @GetMapping("/processes")
  public CommonResult<FurnaceProcessSheet.Page> processes(@RequestParam FurnaceType type,
      @RequestParam(required = false) String month, @RequestParam(defaultValue = "") String keyword,
      @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "10") int size) {
    return CommonResult.success(processes.page(type, month, keyword, page, size));
  }

  @GetMapping("/processes/export")
  public ResponseEntity<byte[]> export(@RequestParam FurnaceType type, @RequestParam String month,
      @RequestParam(defaultValue = "") String keyword) {
    byte[] content = processes.export(type, month, keyword);
    var download = ContentDisposition.attachment().filename(type.label() + "-" + month + "-炉焊费用计算表.xlsx",
        StandardCharsets.UTF_8).build();
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, download.toString())
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .body(content);
  }

  @GetMapping("/{year}/history")
  public CommonResult<List<FurnaceQuotaStore.Change>> history(@PathVariable int year, @RequestParam FurnaceType type) {
    return CommonResult.success(store.history(type, year));
  }

  @PostMapping
  @OperationLog(module = FurnaceQuotaService.MODULE, operationType = OperationType.INSERT)
  public CommonResult<FurnaceQuota> create(@RequestBody FurnaceQuota input) {
    return CommonResult.success(service.create(input, actor()));
  }

  public record Edit(int revision, FurnaceQuota input) {}

  @PutMapping("/{type}/{year}/{month}")
  @OperationLog(module = FurnaceQuotaService.MODULE, operationType = OperationType.UPDATE,
      targetIdParam = "year", recordDiff = true)
  public CommonResult<FurnaceQuota> edit(@PathVariable FurnaceType type, @PathVariable String year,
      @PathVariable int month, @RequestBody Edit request) {
    var next = FurnaceQuota.validate(request.input());
    if (!year.equals(next.year()) || type != next.furnaceType() || month != next.effectiveMonth()) {
      throw new IllegalArgumentException("修改不能覆盖其他炉型和生效年月，请新增生效月份");
    }
    var change = service.edit(request.revision(), next, actor());
    OperationLogDiffContext.record(change.previous().quota(), change.next());
    return CommonResult.success(change.next());
  }

  @GetMapping("/template")
  public ResponseEntity<byte[]> template(@RequestParam FurnaceType type) throws IOException {
    var download = ContentDisposition.attachment().filename("炉焊单班能耗定额导入模板.xlsx", StandardCharsets.UTF_8).build();
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, download.toString())
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .body(FurnaceQuotaWorkbook.template(type));
  }

  @PostMapping("/import-preview")
  public CommonResult<FurnaceQuotaService.Preview> preview(@RequestParam FurnaceType type, @RequestParam MultipartFile file) throws IOException {
    return CommonResult.success(service.preview(upload(file, type)));
  }

  @PostMapping("/import-confirm")
  public CommonResult<FurnaceQuotaService.Result> confirm(@RequestParam FurnaceType type, @RequestParam MultipartFile file,
      @RequestParam String fingerprint) throws IOException {
    return CommonResult.success(service.confirm(upload(file, type), fingerprint, actor()));
  }

  private static FurnaceQuotaWorkbook.Upload upload(MultipartFile file, FurnaceType type) throws IOException {
    String name = file.getOriginalFilename();
    if (file.getSize() > 5 * 1024 * 1024) throw new IllegalArgumentException("定额文件不能超过 5 MB");
    if (file.isEmpty() || name == null || !name.toLowerCase(Locale.ROOT).endsWith(".xlsx")) {
      throw new IllegalArgumentException("请上传非空的 .xlsx 工作簿");
    }
    var temp = Files.createTempFile("furnace-quota-", ".xlsx");
    try {
      file.transferTo(temp);
      return FurnaceQuotaWorkbook.parse(temp, name, type);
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
