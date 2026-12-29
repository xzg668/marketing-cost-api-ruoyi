package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishRequest;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskPublishResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataTaskValidationResponse;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataWorkbenchPageResponse;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataOaDispatchService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskApplicationService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataTaskException;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataWorkflowService;
import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.util.UriComponentsBuilder;

@RestController
@RequestMapping("/api/v2/technical-data")
public class TechnicalDataTaskController {
  private static final String READ_PERMISSION =
      "@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit',"
          + "'technical:data:admin:operate','ingest:quote:cost-run:execute')";
  private static final String PUBLISH_PERMISSION =
      "@ss.hasAnyPermi('technical:data:admin:operate',"
          + "'ingest:quote:cost-run:execute')";

  private final TechnicalDataTaskApplicationService applicationService;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataSubmissionValidationService validation;
  private final com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService documents;
  private final TechnicalDataActorProvider actorProvider;
  private final TechnicalDataWorkflowService workflowService;
  private final TechnicalDataOaDispatchService dispatch;
  @Autowired private com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave adminDirect;

  @PreAuthorize("@ss.hasRole('admin')")
  @PostMapping("/quote-items/{itemId}/admin-entry")
  public CommonResult<TechnicalDataTaskResponse> startAdminEntry(@PathVariable Long itemId,
      @RequestParam String accountingMonth) {
    return execute(() -> applicationService.startAdminEntry(itemId, accountingMonth, actorProvider.current()));
  }

  @PreAuthorize("@ss.hasRole('admin')")
  @PostMapping("/tasks/{taskId}/admin-direct-save")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave.Result> adminDirectSave(
      @PathVariable long taskId,
      @RequestBody com.sanhua.marketingcost.service.technicaldata.TechnicalDataAdminDirectSave.Request request) {
    return execute(() -> adminDirect.save(taskId, request, actorProvider.current()));
  }

  public TechnicalDataTaskController(TechnicalDataTaskApplicationService applicationService,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataSubmissionValidationService validation,
      com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService documents,
      TechnicalDataActorProvider actorProvider, TechnicalDataWorkflowService workflowService,
      TechnicalDataOaDispatchService dispatch) {
    this.dispatch=dispatch;
    this.applicationService=applicationService; this.validation=validation; this.documents=documents;
    this.actorProvider=actorProvider; this.workflowService=workflowService;
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/forms/{formId}/workbench")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService.Workbench> documentWorkbench(
      @PathVariable long formId) {
    return execute(() -> documents.workbench(formId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/forms/{formId}/submissions/{batchId}")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService.Workbench> submittedDocument(
      @PathVariable long formId, @PathVariable String batchId) {
    return execute(() -> documents.submitted(formId,batchId,actorProvider.current()));
  }

  @PreAuthorize("@ss.hasPermi('technical:data:task:edit')")
  @PostMapping("/forms/{formId}/submit")
  public CommonResult<com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService.Result> submitDocument(
      @PathVariable long formId,
      @RequestBody com.sanhua.marketingcost.service.technicaldata.TechnicalDataDocumentSubmissionService.Request request) {
    return execute(() -> documents.submit(formId, request, actorProvider.current()));
  }

  @PreAuthorize(PUBLISH_PERMISSION)
  @GetMapping("/tasks/publish-from-quote/result")
  public CommonResult<TechnicalDataOaDispatchService.Receipt> dispatchReceipt(@RequestParam String requestId) {
    return execute(() -> dispatch.receipt(requestId, actorProvider.current()));
  }

  @PreAuthorize(PUBLISH_PERMISSION)
  @PostMapping("/tasks/publish-from-quote")
  public CommonResult<TechnicalDataTaskPublishResponse> publishFromQuote(
      @RequestBody TechnicalDataTaskPublishRequest request) {
    return execute(() -> {
      var actor = actorProvider.current();
      TechnicalDataTaskPublishResponse published = applicationService.publish(request, actor);
      return published;
    });
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/products")
  public CommonResult<TechnicalDataWorkbenchPageResponse> workbench(
      @RequestParam(defaultValue = "1") int current,
      @RequestParam(defaultValue = "20") int size,
      @RequestParam(required = false) String taskStatus,
      @RequestParam(required = false) String accountingMonth,
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) String oaNo,
      @RequestParam(required = false) Long oaFormItemId,
      @RequestParam(defaultValue = "false") boolean fromCosting,
      @RequestHeader(value = HttpHeaders.REFERER, required = false) String referer) {
    return execute(() -> {
      var actor = actorProvider.current();
      if (oaFormItemId == null) {
        return applicationService.workbench(current, size, taskStatus, accountingMonth, keyword, oaNo, actor);
      }
      if (actor.canViewSupplementOverview()
          && (fromCosting || legacyCostingEntry(referer, oaNo, accountingMonth, oaFormItemId))) {
        return applicationService.workbenchFromCosting(
            current, size, taskStatus, accountingMonth, keyword, oaNo, oaFormItemId, actor);
      }
      return applicationService.workbench(current, size, taskStatus, accountingMonth, keyword, oaNo, oaFormItemId, actor);
    });
  }

  // 发布前已打开的页面仍会传产品过滤条件。仅识别旧页头的三个参数，来源地址不作为授权依据。
  private static boolean legacyCostingEntry(String referer, String oaNo, String month, long itemId) {
    if (referer == null || oaNo == null || month == null || itemId <= 0) return false;
    try {
      var uri = URI.create(referer);
      if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) return false;
      return uri.getHost() != null && "/collaboration/tasks".equals(uri.getRawPath())
          && UriComponentsBuilder.fromUri(uri).build(true).getQueryParams().equals(Map.of(
              "oaNo", List.of(oaNo), "accountingMonth", List.of(month),
              "oaFormItemId", List.of(Long.toString(itemId))));
    } catch (IllegalArgumentException invalidAddress) {
      return false;
    }
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/tasks/{taskId}")
  public CommonResult<TechnicalDataTaskResponse> detail(@PathVariable Long taskId) {
    return execute(() -> applicationService.detail(taskId, actorProvider.current()));
  }

  @Autowired private com.sanhua.marketingcost.service.technicaldata.TechnicalDataGalleryReturnMaterials materialGaps;

  @PreAuthorize(READ_PERMISSION)
  @PostMapping("/tasks/{taskId}/open-material-gaps")
  public CommonResult<java.util.List<String>> openMaterialGaps(@PathVariable long taskId) {
    return execute(() -> materialGaps.reconcileOpenDraft(taskId, actorProvider.current()));
  }

  @PreAuthorize(READ_PERMISSION)
  @GetMapping("/tasks/{taskId}/workflow")
  public CommonResult<TechnicalDataWorkflowService.Status> workflow(@PathVariable Long taskId) {
    return execute(() -> workflowService.status(taskId, actorProvider.current()));
  }

  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','ingest:quote:cost-run:execute')")
  @PostMapping("/tasks/{taskId}/validate")
  public CommonResult<TechnicalDataTaskValidationResponse> validate(@PathVariable Long taskId) {
    return execute(() -> {
      var actor=actorProvider.current();
      return validation.validate(taskId, actor.userId(), actor);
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
    } catch (com.sanhua.marketingcost.integration.oa.OaIntegrationException exception) {
      return CommonResult.error(exception.httpStatus().value(), exception.code() + ": " + exception.getMessage());
    } catch (IllegalArgumentException | IllegalStateException exception) {
      return CommonResult.error(
          GlobalErrorCodeConstants.BAD_REQUEST.getCode(), exception.getMessage());
    }
  }
}
