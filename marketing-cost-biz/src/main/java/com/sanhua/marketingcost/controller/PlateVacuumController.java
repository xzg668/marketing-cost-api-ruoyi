package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.aspect.OperationLogDiffContext;
import com.sanhua.marketingcost.service.SysUserService;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumCatalog;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumImport;
import com.sanhua.marketingcost.service.vacuum.PlateVacuumWorkbook;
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
@RequestMapping("/api/v1/plate-vacuum")
public class PlateVacuumController {
  private static final String ROLES = "@ss.hasAnyRole('bu_staff','bu_director','admin')";
  private static final String CONFIG = ROLES + " and @ss.hasPermi('base:plate-vacuum:manage')";
  private static final String LIST = ROLES + " and @ss.hasPermi('price:plate-vacuum:manage')";
  private static final String CONFIG_NAME = "板换真空炉用电配置表";
  private static final String LIST_NAME = "板换真空炉用电费用一览表";
  private final PlateVacuumCatalog catalog;
  private final PlateVacuumImport imports;
  private final SysUserService users;

  public PlateVacuumController(PlateVacuumCatalog catalog, PlateVacuumImport imports, SysUserService users) {
    this.catalog = catalog;
    this.imports = imports;
    this.users = users;
  }

  @GetMapping("/configs")
  @PreAuthorize(CONFIG)
  public CommonResult<List<PlateVacuumCatalog.Config>> configs() {
    return CommonResult.success(catalog.configs());
  }

  @PostMapping("/configs")
  @PreAuthorize(CONFIG)
  @OperationLog(module = CONFIG_NAME, operationType = OperationType.INSERT)
  public CommonResult<PlateVacuumCatalog.Config> create(@RequestBody PlateVacuumCatalog.Input input) {
    return CommonResult.success(catalog.save(null, input, actor()).after());
  }

  @PutMapping("/configs/{year}")
  @PreAuthorize(CONFIG)
  @OperationLog(module = CONFIG_NAME, operationType = OperationType.UPDATE, targetIdParam = "year", recordDiff = true)
  public CommonResult<PlateVacuumCatalog.Config> update(@PathVariable int year, @RequestBody PlateVacuumCatalog.Input input) {
    var change = catalog.save(year, input, actor());
    OperationLogDiffContext.record(change.before(), change.after());
    return CommonResult.success(change.after());
  }

  @GetMapping("/entries")
  @PreAuthorize(LIST)
  public CommonResult<PlateVacuumCatalog.Page> entries(@RequestParam int year,
      @RequestParam(defaultValue = "") String keyword, @RequestParam(defaultValue = "1") int page,
      @RequestParam(defaultValue = "20") int size) {
    return CommonResult.success(catalog.list(year, keyword, page, size));
  }

  @GetMapping("/template")
  @PreAuthorize(LIST)
  public ResponseEntity<byte[]> template() throws IOException {
    return download(LIST_NAME + "导入模板.xlsx", PlateVacuumWorkbook.template());
  }

  @GetMapping("/export")
  @PreAuthorize(LIST)
  public ResponseEntity<byte[]> export(@RequestParam int year, @RequestParam(defaultValue = "") String keyword)
      throws IOException {
    return download(year + "年" + LIST_NAME + ".xlsx", catalog.export(year, keyword));
  }

  @PostMapping("/import-preview")
  @PreAuthorize(LIST)
  public CommonResult<PlateVacuumImport.Preview> preview(@RequestParam int year, @RequestParam MultipartFile file)
      throws IOException {
    return CommonResult.success(imports.preview(year, upload(file)));
  }

  @PostMapping("/import-confirm")
  @PreAuthorize(LIST)
  @OperationLog(module = LIST_NAME, operationType = OperationType.IMPORT)
  public CommonResult<PlateVacuumImport.Preview> confirm(@RequestParam int year, @RequestParam MultipartFile file,
      @RequestParam String fingerprint) throws IOException {
    return CommonResult.success(imports.confirm(year, upload(file), fingerprint, actor()));
  }

  private static PlateVacuumWorkbook.Upload upload(MultipartFile file) throws IOException {
    if (file.isEmpty() || file.getSize() > 10 * 1024 * 1024) {
      throw new IllegalArgumentException("请上传非空且不超过 10 MB 的 .xlsx 文件");
    }
    return PlateVacuumWorkbook.parse(file.getOriginalFilename(), file.getBytes());
  }

  private static ResponseEntity<byte[]> download(String name, byte[] bytes) {
    var attachment = ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build();
    return ResponseEntity.ok().header(HttpHeaders.CONTENT_DISPOSITION, attachment.toString())
        .contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .body(bytes);
  }

  private PlateVacuumCatalog.Actor actor() {
    String username = SecurityContextHolder.getContext().getAuthentication().getName();
    var user = users.findByUsername(username);
    if (user == null) throw new AccessDeniedException("找不到当前操作账号");
    var name = user.getNickName();
    return new PlateVacuumCatalog.Actor(user.getUserId(), name == null || name.isBlank() ? username : name);
  }
}
