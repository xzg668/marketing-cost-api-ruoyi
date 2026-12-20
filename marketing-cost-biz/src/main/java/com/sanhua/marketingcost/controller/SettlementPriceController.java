package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.annotation.OperationLog;
import com.sanhua.marketingcost.annotation.OperationType;
import com.sanhua.marketingcost.security.BusinessUnitContext;
import com.sanhua.marketingcost.service.pricing.settlement.SettlementPriceType;
import com.sanhua.marketingcost.service.pricing.settlement.SettlementScope;
import com.sanhua.marketingcost.service.settlement.*;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.util.List;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/settlement-prices")
public class SettlementPriceController {
  private final SettlementPriceRepository prices;
  private final SettlementPriceImportService imports;
  private final SettlementPriceQuery query;

  public SettlementPriceController(SettlementPriceRepository prices, SettlementPriceImportService imports,
      SettlementPriceQuery query) {
    this.prices = prices;
    this.imports = imports;
    this.query = query;
  }

  @GetMapping("/pricing")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public CommonResult<List<SettlementPriceQuery.Entry>> pricing(@RequestParam String priceMonth,
      @RequestParam(required = false) String materialCode, @RequestParam(required = false) SettlementPriceType priceType) {
    return CommonResult.success(query.list(new SettlementScope(unit(), priceMonth), materialCode, priceType));
  }

  @GetMapping
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public CommonResult<List<SettlementPriceRecord>> list(@RequestParam String priceMonth,
      @RequestParam(required = false) String materialCode, @RequestParam(required = false) SettlementPriceType priceType) {
    return CommonResult.success(prices.effective(new SettlementScope(unit(), priceMonth), materialCode, priceType));
  }

  @GetMapping("/{id}")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public CommonResult<SettlementPriceRecord> detail(@PathVariable long id) { return CommonResult.success(row(id)); }

  @GetMapping("/{id}/history")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public CommonResult<List<SettlementPriceRecord>> history(@PathVariable long id) {
    var row = row(id);
    return CommonResult.success(prices.history(new SettlementScope(unit(), row.getPriceMonth()), row.getMaterialCode(), row.getPriceType()));
  }

  @GetMapping("/{id}/effective-history")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public CommonResult<List<SettlementPriceQuery.MonthlyRevision>> effectiveHistory(@PathVariable long id,
      @RequestParam String priceMonth) {
    return CommonResult.success(query.history(new SettlementScope(unit(), priceMonth), id));
  }

  @GetMapping("/template")
  @PreAuthorize("@ss.hasPermi('price:settlement:import')")
  public ResponseEntity<byte[]> template() throws IOException {
    return workbook("template", "家用结算价简版模板.xlsx", SettlementSimpleWorkbook.template());
  }

  /** 页面按点击时的归档状态下载。只请求原件的调用方仍能严格校验原始文件。 */
  @GetMapping("/{id}/download")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public ResponseEntity<byte[]> download(@PathVariable long id) throws IOException {
    try {
      return original(id);
    } catch (SettlementWorkbookStore.MissingOriginal missing) {
      return reference(id);
    }
  }

  @GetMapping("/{id}/reference")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public ResponseEntity<byte[]> reference(@PathVariable long id) throws IOException {
    return workbook("reference", "结算价参考稿-" + id + ".xlsx", imports.reference(unit(), id));
  }

  @GetMapping("/{id}/original")
  @PreAuthorize("@ss.hasPermi('price:settlement:list')")
  public ResponseEntity<byte[]> original(@PathVariable long id) {
    var original = imports.original(unit(), id);
    return workbook("original", original.fileName(), original.bytes());
  }

  private ResponseEntity<byte[]> workbook(String kind, String name, byte[] bytes) {
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_OCTET_STREAM)
        .header("X-Settlement-Workbook", kind)
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(name, StandardCharsets.UTF_8).build().toString())
        .body(bytes);
  }

  @GetMapping("/imports")
  @PreAuthorize("@ss.hasPermi('price:settlement:import')")
  public CommonResult<SettlementPriceRepository.ImportPage> imports(@RequestParam(defaultValue="1") int page,
      @RequestParam(defaultValue="20") int size, @RequestParam(defaultValue="") String keyword) {
    return CommonResult.success(imports.imports(unit(), page, size, keyword));
  }

  @PostMapping("/rows/{id}/void")
  @PreAuthorize("@ss.hasPermi('price:settlement:import')")
  @OperationLog(module="结算价格",operationType=OperationType.UPDATE)
  public CommonResult<Void> voidRow(@PathVariable long id,Principal principal) {
    imports.voidRow(unit(),id,actor(principal));
    return CommonResult.success(null);
  }

  @PostMapping("/imports/{id}/void")
  @PreAuthorize("@ss.hasPermi('price:settlement:import')")
  @OperationLog(module="结算价格",operationType=OperationType.UPDATE)
  public CommonResult<Void> voidImport(@PathVariable long id, Principal principal) {
    imports.voidImport(unit(), id, actor(principal));
    return CommonResult.success(null);
  }

  @PostMapping("/import/preview")
  @PreAuthorize("@ss.hasPermi('price:settlement:import')")
  public CommonResult<SettlementPriceImportService.Preview> preview(@RequestPart("file") MultipartFile file,
      @RequestParam String priceMonth) throws IOException {
    return CommonResult.success(imports.preview(file.getBytes(), file.getOriginalFilename(), new SettlementScope(unit(), priceMonth)));
  }

  @PostMapping("/import")
  @PreAuthorize("@ss.hasPermi('price:settlement:import')")
  @OperationLog(module = "结算价格", operationType = OperationType.IMPORT)
  public CommonResult<SettlementPriceImportService.ImportResult> confirm(@RequestPart("file") MultipartFile file,
      @RequestParam String priceMonth, @RequestParam String previewFingerprint, Principal principal) throws IOException {
    return CommonResult.success(imports.confirm(file.getBytes(), file.getOriginalFilename(),
        new SettlementScope(unit(), priceMonth), previewFingerprint, actor(principal)));
  }

  @ExceptionHandler(SettlementWorkbookStore.MissingOriginal.class)
  public ResponseEntity<CommonResult<Void>> missingOriginal(SettlementWorkbookStore.MissingOriginal missing) {
    return ResponseEntity.status(HttpStatus.NOT_FOUND).body(CommonResult.error(404, missing.getMessage()));
  }

  @ExceptionHandler(OptimisticLockingFailureException.class)
  public ResponseEntity<CommonResult<Void>> conflict(OptimisticLockingFailureException conflict) {
    return ResponseEntity.status(HttpStatus.CONFLICT).body(CommonResult.error(409, conflict.getMessage()));
  }

  private SettlementPriceRecord row(long id) {
    return prices.byId(unit(), id).orElseThrow(() -> new IllegalArgumentException("结算价格不存在"));
  }
  private String unit() { return BusinessUnitContext.getCurrentBusinessUnitType(); }
  private String actor(Principal principal) {
    if (principal == null) throw new IllegalArgumentException("请登录后维护结算价格");
    return principal.getName();
  }
}
