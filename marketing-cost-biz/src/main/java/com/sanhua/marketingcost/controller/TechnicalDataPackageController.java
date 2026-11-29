package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageReferenceResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPackageSaveRequest;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPackageApplicationService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataPackageSourceQuery.MaterialOption;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import java.util.function.Supplier;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v2/technical-data/products/{productId}/package")
public class TechnicalDataPackageController {
  private static final String READ_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit',"
          + "'technical:data:admin:operate','ingest:quote:cost-run:execute')";
  private static final String EDIT_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate',"
          + "'ingest:quote:cost-run:execute')";

  private final TechnicalDataPackageApplicationService applicationService;
  private final TechnicalDataActorProvider actorProvider;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck bomCheck;

  public TechnicalDataPackageController(
      TechnicalDataPackageApplicationService applicationService,
      TechnicalDataActorProvider actorProvider, com.sanhua.marketingcost.service.technicaldata.TechnicalDataBomPriceCheck bomCheck) {
    this.bomCheck = bomCheck;
    this.applicationService = applicationService;
    this.actorProvider = actorProvider;
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping
  public CommonResult<TechnicalDataPackageResponse> get(@PathVariable Long productId,
      @RequestParam(required = false) Long versionId) {
    return execute(() -> applicationService.get(productId, versionId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/references")
  public CommonResult<TechnicalDataPackageReferenceResponse> references(
      @PathVariable Long productId,
      @RequestParam(required = false) String keyword) {
    return execute(() -> applicationService.references(
        productId, keyword, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/children")
  public CommonResult<java.util.List<TechnicalDataPackageReferenceResponse.ChildOption>> children(
      @PathVariable Long productId,
      @RequestParam String keyword) {
    return execute(() -> applicationService.children(productId, keyword, actorProvider.current()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @GetMapping("/materials")
  public CommonResult<java.util.List<MaterialOption>> materials(
      @PathVariable Long productId, @RequestParam String keyword) {
    return execute(() -> applicationService.materials(productId, keyword, actorProvider.current()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @org.springframework.web.bind.annotation.PostMapping("/price-preview")
  public CommonResult<com.sanhua.marketingcost.dto.technicaldata.TechnicalDataPriceRequirementsResponse> previewPrices(
      @PathVariable Long productId, @RequestBody java.util.List<String> codes) {
    return execute(() -> applicationService.previewPrices(productId, codes, actorProvider.current()));
  }

  @PreAuthorize(EDIT_PERMISSION)
  @PutMapping
  public CommonResult<TechnicalDataPackageResponse> save(
      @PathVariable Long productId,
      @RequestBody TechnicalDataPackageSaveRequest request) {
    return execute(() -> {
      var actor = actorProvider.current();
      applicationService.save(productId, request, actor);
      bomCheck.afterSaved(productId, actor);
      return applicationService.get(productId, null, actor);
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
