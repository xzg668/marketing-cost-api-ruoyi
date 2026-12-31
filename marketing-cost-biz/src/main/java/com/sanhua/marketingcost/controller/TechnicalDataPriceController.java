package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceReferenceView;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceSaveRequest;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceApplicationService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import com.sanhua.marketingcost.service.technicaldata.TechnicalPdf;
import com.sanhua.marketingcost.service.technicaldata.TechnicalPriceSlips;
import com.sanhua.marketingcost.service.technicaldata.TechnicalPriceSlipStore;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.function.Supplier;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v2/technical-data/products/{productId}/price")
public class TechnicalDataPriceController {
  private static final String READ_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit',"
          + "'technical:data:admin:operate','ingest:quote:cost-run:execute')";
  private static final String EDIT_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate',"
          + "'ingest:quote:cost-run:execute')";

  private final TechnicalDataPriceApplicationService applicationService;
  private final TechnicalDataActorProvider actorProvider;
  private final TechnicalPriceSlips slips;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceEditor editor;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck bomCheck;

  public TechnicalDataPriceController(
      TechnicalDataPriceApplicationService applicationService,
      TechnicalDataActorProvider actorProvider, com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck bomCheck,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataPriceEditor editor, TechnicalPriceSlips slips) {
    this.slips = slips;
    this.editor = editor;
    this.bomCheck = bomCheck;
    this.applicationService = applicationService;
    this.actorProvider = actorProvider;
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PostMapping("/check-bom")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck.Result> checkBom(@PathVariable Long productId) {
    return execute(() -> bomCheck.check(productId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping
  public CommonResult<TechnicalDataPriceResponse> get(@PathVariable Long productId,
      @RequestParam(required = false) Long versionId) {
    return execute(() -> editor.get(productId, versionId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/slips")
  public CommonResult<TechnicalPriceSlips.Listing> slips(@PathVariable Long productId,
      @RequestParam(required = false) Long versionId) {
    return execute(() -> slips.list(productId, versionId, actorProvider.current()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PostMapping(value = "/slips", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
  public CommonResult<TechnicalPriceSlipStore.Document> uploadSlip(@PathVariable Long productId,
      @RequestParam MultipartFile file, @RequestParam Integer expectedVersion) {
    return execute(() -> {
      TechnicalPdf.checkSize(file.getSize(), "价格批单");
      try {
        return slips.upload(productId, expectedVersion, file.getOriginalFilename(), file.getBytes(), actorProvider.current());
      } catch (IOException error) {
        throw new IllegalArgumentException("无法读取价格批单", error);
      }
    });
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/slips/{sha256}")
  public ResponseEntity<?> downloadSlip(@PathVariable Long productId, @PathVariable String sha256,
      @RequestParam(required = false) Long versionId) {
    var result = execute(() -> slips.download(productId, versionId, sha256, actorProvider.current()));
    if (result.getCode() != 0) return ResponseEntity.status(result.getCode()).body(result);
    var file = result.getData();
    return ResponseEntity.ok().contentType(MediaType.APPLICATION_PDF)
        .header(HttpHeaders.CONTENT_DISPOSITION,
            ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build().toString())
        .body(file.bytes());
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/references")
  public CommonResult<java.util.List<TechnicalDataPriceReferenceView>> references(
      @PathVariable Long productId,
      @RequestParam String searchBy, @RequestParam String keyword) {
    return execute(() -> applicationService.references(
        productId, searchBy, keyword, actorProvider.current()).stream()
        .map(TechnicalDataPriceReferenceView::from).toList());
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PutMapping
  public CommonResult<TechnicalDataPriceResponse> save(
      @PathVariable Long productId,
      @RequestBody TechnicalDataPriceSaveRequest request) {
    return execute(() -> {
      var actor=actorProvider.current();
      editor.save(productId,request,actor);
      bomCheck.afterSaved(productId,actor);
      return editor.get(productId,null,actor);
    });
  }

  @PreAuthorize(READ_PERMISSION)
  @PostMapping("/recheck")
  public CommonResult<TechnicalDataPriceResponse> recheck(@PathVariable Long productId) {
    return execute(() -> {
      var actor=actorProvider.current();
      applicationService.recheckPublication(productId,actor);
      return editor.get(productId,null,actor);
    });
  }

  private static <T> CommonResult<T> execute(Supplier<T> supplier) {
    try {
      return CommonResult.success(supplier.get());
    } catch (TechnicalDataTaskException exception) {
      int code = switch (exception.code()) {
        case TASK_NOT_FOUND, PRODUCT_NOT_FOUND -> GlobalErrorCodeConstants.NOT_FOUND.getCode();
        case FORBIDDEN -> GlobalErrorCodeConstants.FORBIDDEN.getCode();
        case VERSION_CONFLICT,
            ACTIVE_PRODUCT_CONFLICT, SHARED_MODULE_CONFLICT,
            PERSISTENCE_CONFLICT -> 409;
        case INVALID_REQUEST -> GlobalErrorCodeConstants.BAD_REQUEST.getCode();
      };
      return CommonResult.error(code, exception.code().name() + ": " + exception.getMessage());
    } catch (IllegalArgumentException | IllegalStateException exception) {
      return CommonResult.error(
          GlobalErrorCodeConstants.BAD_REQUEST.getCode(), exception.getMessage());
    }
  }
}
