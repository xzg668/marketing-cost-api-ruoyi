package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.aspect.OperationLogDiffContext;
import com.sanhua.marketingcost.service.SysUserService;
import com.sanhua.marketingcost.service.plateweight.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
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
@RequestMapping("/api/v1/plate-make-weights")
@PreAuthorize("@ss.hasAnyRole('bu_staff','bu_director','admin') and @ss.hasPermi('base:plate-make-weight:manage')")
public class PlateMakeWeightController {
  private static final String MODULE = "板换自制件重量数据";
  private final PlateWeightStore store;
  private final PlateWeightHistory history;
  private final PlateWeightService service;
  private final SysUserService users;

  public PlateMakeWeightController(PlateWeightStore store, PlateWeightHistory history,
      PlateWeightService service, SysUserService users) {
    this.store = store;
    this.history = history;
    this.service = service;
    this.users = users;
  }

  @GetMapping
  public CommonResult<PlateWeightStore.Page> list(@RequestParam(defaultValue = "") String keyword,
      @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "20") int size) {
    return CommonResult.success(store.list(keyword, page, size));
  }

  @GetMapping("/{id}/history")
  public CommonResult<List<PlateWeightHistory.Change>> history(@PathVariable long id) {
    return CommonResult.success(history.list(id));
  }

  @GetMapping("/template")
  public ResponseEntity<byte[]> template() throws IOException {
    var download = ContentDisposition.attachment().filename("板换自制件重量数据导入模板.xlsx", StandardCharsets.UTF_8).build();
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, download.toString())
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .body(PlateWeightWorkbook.template());
  }

  @PostMapping("/import-preview")
  public CommonResult<PlateWeightService.Preview> preview(@RequestParam MultipartFile file) throws IOException {
    return CommonResult.success(service.preview(upload(file)));
  }

  @PostMapping("/import-confirm")
  @OperationLog(module = MODULE, operationType = OperationType.IMPORT)
  public CommonResult<PlateWeightService.Imported> confirm(@RequestParam MultipartFile file,
      @RequestParam String fingerprint) throws IOException {
    return CommonResult.success(service.confirm(upload(file), fingerprint, actor()));
  }

  @PostMapping("/calculate")
  public CommonResult<PlateMakeWeight> calculate(@RequestBody PlateMakeWeight.Input input) {
    return CommonResult.success(PlateMakeWeight.calculate(input));
  }

  public record EditRequest(long revision, PlateMakeWeight.Input input) {}

  @PutMapping("/{id}")
  @OperationLog(module = MODULE, operationType = OperationType.UPDATE, targetIdParam = "id", recordDiff = true)
  public CommonResult<PlateMakeWeight> edit(@PathVariable long id, @RequestBody EditRequest edit) {
    var change = service.edit(id, edit.revision(), edit.input(), actor());
    OperationLogDiffContext.record(change.before(), change.after());
    return CommonResult.success(change.after());
  }

  private static PlateWeightWorkbook.Upload upload(MultipartFile file) throws IOException {
    if (file.isEmpty() || file.getSize() > 10 * 1024 * 1024) {
      throw new IllegalArgumentException("请上传非空且不超过 10 MB 的 .xlsx 文件");
    }
    return PlateWeightWorkbook.parse(file.getOriginalFilename(), file.getBytes());
  }

  private PlateWeightStore.Operator actor() {
    String username = SecurityContextHolder.getContext().getAuthentication().getName();
    var user = users.findByUsername(username);
    if (user == null) throw new AccessDeniedException("找不到当前操作账号");
    String name = user.getNickName();
    return new PlateWeightStore.Operator(user.getUserId(), name == null || name.isBlank() ? username : name);
  }
}
