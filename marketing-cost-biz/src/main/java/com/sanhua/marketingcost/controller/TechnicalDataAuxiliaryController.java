package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.technicaldata.*;
import com.sanhua.marketingcost.service.technicaldata.*;
import com.sanhua.marketingcost.dto.FurnaceCostSheet;
import com.sanhua.marketingcost.service.furnace.FurnaceCostWorkbook;
import com.sanhua.marketingcost.service.furnace.FurnaceCosts;
import com.sanhua.marketingcost.service.furnace.FurnaceDivision;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.function.Supplier;
import com.sanhua.marketingcost.service.technicaldata.TechnicalWorkbookRequiredHeaders;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v2/technical-data/products/{productId}/auxiliary")
public class TechnicalDataAuxiliaryController {
  private static final String READ_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit',"
          + "'technical:data:admin:operate','ingest:quote:cost-run:execute')";
  private static final String EDIT_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate',"
          + "'ingest:quote:cost-run:execute')";
  private final TechnicalDataAuxiliaryApplicationService applicationService;
  private final TechnicalDataBomPriceCheck prices;
  private final TechnicalDataActorProvider actorProvider;

  public TechnicalDataAuxiliaryController(TechnicalDataAuxiliaryApplicationService applicationService, TechnicalDataActorProvider actorProvider,
      TechnicalDataBomPriceCheck prices) {
    this.prices = prices;
    this.applicationService = applicationService; this.actorProvider = actorProvider;
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping
  public CommonResult<TechnicalDataAuxiliaryResponse> get(@PathVariable Long productId, @RequestParam(required = false) Long versionId) {
    return execute(() -> applicationService.get(productId, versionId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/references")
  public CommonResult<List<TechnicalDataAuxiliaryCmsSource>> references(@PathVariable Long productId, @RequestParam String keyword,
      @RequestParam(defaultValue = "false") boolean preferExact) {
    return execute(() -> applicationService.references(productId, keyword, preferExact, actorProvider.current()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PostMapping(value = "/upload-preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public CommonResult<TechnicalDataAuxiliaryUploadResponse> preview(@PathVariable Long productId, @RequestParam MultipartFile file,
      @RequestParam(defaultValue = "false") boolean trial) {
    return execute(() -> {
      if (file.isEmpty() || file.getSize() > TechnicalDataAuxiliaryUploadParser.MAX_BYTES) throw new IllegalArgumentException("辅料文件不能为空，且不能超过 5 MB");
      try { return trial ? applicationService.trialUpload(productId, file.getOriginalFilename(), file.getBytes(), actorProvider.current())
          : applicationService.preview(productId, file.getOriginalFilename(), file.getBytes(), actorProvider.current()); }
      catch (IOException exception) { throw new IllegalArgumentException("无法读取辅料上传文件", exception); }
    });
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/template")
  public ResponseEntity<?> template(@PathVariable Long productId) {
    return download(() -> {
      applicationService.get(productId, null, actorProvider.current());
      try { return new TechnicalDataAttachmentStore.StoredFile("辅料模板_含二级科目.xlsx", null,
          TechnicalWorkbookRequiredHeaders.auxiliaryTemplate()); }
      catch (IOException exception) { throw new IllegalStateException("辅料模板无法读取", exception); }
    });
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/file")
  public ResponseEntity<?> file(@PathVariable Long productId, @RequestParam(required = false) Long versionId) {
    return download(() -> applicationService.file(productId, versionId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/furnace/template")
  public ResponseEntity<?> furnaceTemplate(@PathVariable Long productId) {
    return download(() -> {
      var division = applicationService.get(productId, null, actorProvider.current()).furnaceDivision();
      boolean parts = division == FurnaceDivision.PARTS;
      return new TechnicalDataAttachmentStore.StoredFile("炉焊退火填写模板.xlsx", null, FurnaceCostWorkbook.template(parts));
    });
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PostMapping(value = "/furnace/upload-preview", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public CommonResult<FurnaceCostSheet> furnaceUpload(@PathVariable Long productId, @RequestParam MultipartFile file) {
    return execute(() -> {
      if (file.isEmpty() || file.getSize() > TechnicalDataAuxiliaryUploadParser.MAX_BYTES
          || file.getOriginalFilename() == null || !file.getOriginalFilename().toLowerCase(java.util.Locale.ROOT).endsWith(".xlsx")) {
        throw new IllegalArgumentException("请上传不超过 5 MB 的炉焊退火 .xlsx 文件");
      }
      try {
        return applicationService.uploadFurnace(productId, file.getBytes(), actorProvider.current());
      } catch (IOException e) {
        throw new IllegalArgumentException("无法读取炉焊退火文件", e);
      }
    });
  }

  @PreAuthorize(EDIT_PERMISSION)
  @GetMapping("/furnace/suggestions")
  public CommonResult<List<FurnaceCostSheet.Part>> furnaceSuggestions(@PathVariable Long productId) {
    return execute(() -> applicationService.suggestFurnace(productId, actorProvider.current()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PostMapping("/furnace/calculate")
  public CommonResult<FurnaceCostSheet> furnaceCalculation(@PathVariable Long productId, @RequestBody FurnaceCosts.Input input) {
    return execute(() -> applicationService.calculateFurnace(productId, input, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/furnace/file")
  public ResponseEntity<?> furnaceFile(@PathVariable Long productId, @RequestParam(required = false) Long versionId) {
    return download(() -> furnaceFile(applicationService.get(productId, versionId, actorProvider.current()).furnace()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PostMapping("/furnace/file")
  public ResponseEntity<?> furnaceDraftFile(@PathVariable Long productId, @RequestBody FurnaceCosts.Input input) {
    return download(() -> {
      var sheet = applicationService.calculateFurnace(productId, input, actorProvider.current());
      if (!input.matchesRate(sheet)) {
        throw new IllegalArgumentException("年度定额已更新，请重新计算后下载");
      }
      return furnaceFile(sheet);
    });
  }

  private TechnicalDataAttachmentStore.StoredFile furnaceFile(FurnaceCostSheet sheet) {
    return new TechnicalDataAttachmentStore.StoredFile("炉焊费用计算表.xlsx", null, FurnaceCostWorkbook.detail(sheet));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PutMapping
  public CommonResult<TechnicalDataAuxiliaryResponse> save(@PathVariable Long productId, @RequestBody TechnicalDataAuxiliarySaveRequest request) {
    return execute(() -> {
      var actor = actorProvider.current();
      var response = applicationService.save(productId, request, actor);
      prices.afterAuxiliarySaved(productId, actor);
      return response;
    });
  }

  private ResponseEntity<?> download(Supplier<TechnicalDataAttachmentStore.StoredFile> supplier) {
    var result = execute(supplier);
    if (result.getCode() != 0) return ResponseEntity.status(result.getCode()).body(result);
    var file = result.getData();
    return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
        .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
        .body(file.bytes());
  }

  private static <T> CommonResult<T> execute(Supplier<T> supplier) {
    try {
      return CommonResult.success(supplier.get());
    } catch (TechnicalDataTaskException exception) {
      int code = switch (exception.code()) {
        case TASK_NOT_FOUND, PRODUCT_NOT_FOUND -> GlobalErrorCodeConstants.NOT_FOUND.getCode();
        case FORBIDDEN -> GlobalErrorCodeConstants.FORBIDDEN.getCode();
        case VERSION_CONFLICT, ACTIVE_PRODUCT_CONFLICT, SHARED_MODULE_CONFLICT,
            PERSISTENCE_CONFLICT -> 409;
        case INVALID_REQUEST -> GlobalErrorCodeConstants.BAD_REQUEST.getCode();
      };
      return CommonResult.error(code, exception.code().name() + ": " + exception.getMessage());
    } catch (IllegalArgumentException | IllegalStateException exception) {
      return CommonResult.error(GlobalErrorCodeConstants.BAD_REQUEST.getCode(), exception.getMessage());
    }
  }
}
