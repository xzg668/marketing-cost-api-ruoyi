package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.exception.enums.GlobalErrorCodeConstants;
import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingBomCorrectionRequest;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionRequest;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialResolutionResponse;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingMaterialSearchResponse;
import com.sanhua.marketingcost.dto.electronicdrawing.ElectronicDrawingRecipeUsageRequest;
import com.sanhua.marketingcost.dto.quotecosting.ProductCostingRequest;
import com.sanhua.marketingcost.service.ProductCostingPipeline;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingBomCorrectionService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionException;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingMaterialResolutionService;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowContextPort;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowOrchestrator;
import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingWorkflowStage;
import com.sanhua.marketingcost.service.technicaldata.TechnicalRecipeHistory;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 报价核算流程内的电子图库待确认物料接口；不创建独立菜单或上传入口。 */
@RestController
@RequestMapping("/api/v1/quote-requests/electronic-drawing/tasks")
public class ElectronicDrawingMaterialResolutionController {
  private final ElectronicDrawingMaterialResolutionService service;
  private final ElectronicDrawingWorkflowOrchestrator workflowOrchestrator;
  private final ElectronicDrawingBomCorrectionService corrections;
  private final ProductCostingPipeline pipeline;
  private final ElectronicDrawingWorkflowContextPort contexts;
  private final TechnicalRecipeHistory history;

  public ElectronicDrawingMaterialResolutionController(
      ElectronicDrawingMaterialResolutionService service,
      ElectronicDrawingWorkflowOrchestrator workflowOrchestrator,
      ElectronicDrawingBomCorrectionService corrections,
      ProductCostingPipeline pipeline,
      ElectronicDrawingWorkflowContextPort contexts,
      TechnicalRecipeHistory history) {
    this.service = service;
    this.workflowOrchestrator = workflowOrchestrator;
    this.corrections = corrections;
    this.pipeline = pipeline;
    this.contexts = contexts;
    this.history = history;
  }

  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:list','ingest:quote:cost-run:execute')")
  @GetMapping("/{taskId}/material-resolution")
  public CommonResult<ElectronicDrawingMaterialResolutionResponse> state(
      @PathVariable Long taskId, @RequestParam(required = false) String accountingMonth) {
    return execute(() -> service.state(taskId, accountingMonth));
  }

  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:list','ingest:quote:cost-run:execute')")
  @GetMapping("/{taskId}/material-options")
  public CommonResult<ElectronicDrawingMaterialSearchResponse> search(
      @PathVariable Long taskId,
      @RequestParam Long sourceVersionId,
      @RequestParam String searchType,
      @RequestParam(required = false) String keyword,
      @RequestParam(required = false) Integer limit,
      @RequestParam(required = false) String accountingMonth) {
    return execute(
        () -> service.search(taskId, sourceVersionId, searchType, keyword, limit, accountingMonth));
  }

  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:cost-run:execute')")
  @PutMapping("/{taskId}/material-resolutions")
  public CommonResult<ElectronicDrawingMaterialResolutionResponse> apply(
      @PathVariable Long taskId,
      @RequestBody ElectronicDrawingMaterialResolutionRequest request,
      @RequestParam(required = false) String accountingMonth) {
    return execute(() -> afterSave(taskId, service.apply(taskId, request, accountingMonth)));
  }

  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:cost-run:execute')")
  @PutMapping("/{taskId}/bom-correction")
  public CommonResult<ElectronicDrawingMaterialResolutionResponse> correctBom(
      @PathVariable Long taskId,
      @RequestBody ElectronicDrawingBomCorrectionRequest request,
      @RequestParam(required = false) String accountingMonth) {
    return execute(() -> afterSave(taskId, corrections.save(taskId, request, accountingMonth)));
  }

  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:cost-run:execute')")
  @GetMapping("/{taskId}/recipe-history")
  public CommonResult<List<TechnicalRecipeHistory.Choice>> recipeHistory(
      @PathVariable Long taskId,
      @RequestParam Integer expectedTaskVersion,
      @RequestParam Long expectedSourceVersionId,
      @RequestParam List<Long> sourceNodeIds,
      @RequestParam List<String> materialNos,
      @RequestParam(required = false) String accountingMonth) {
    return execute(() -> {
      var context = contexts.loadForCurrentBusinessUnit(taskId, accountingMonth);
      var state = service.state(taskId, context.accountingMonth());
      if (!Objects.equals(state.taskVersion(), expectedTaskVersion)
          || !Objects.equals(state.sourceVersionId(), expectedSourceVersionId))
        throw new ElectronicDrawingMaterialResolutionException(
            ElectronicDrawingMaterialResolutionException.TASK_VERSION_CONFLICT, "BOM 来源已变化，请刷新后选择参考成品");
      if (sourceNodeIds.isEmpty() || sourceNodeIds.size() > 2
          || new HashSet<>(sourceNodeIds).size() != sourceNodeIds.size())
        throw new IllegalArgumentException("请选择一到两组不同的配方");
      var parts = sourceNodeIds.stream().flatMap(id ->
          ElectronicDrawingMaterialResolutionService.editableRecipe(state, id).recipeComponents().stream()).toList();
      var target = new TechnicalRecipeHistory.Target(context.businessUnitType(), context.priceOrgCode(),
          context.materialOrgCode(), context.accountingMonth(), parts);
      return history.find(target, materialNos);
    });
  }

  @PreAuthorize("@ss.hasAnyPermi('ingest:quote:cost-run:execute')")
  @PutMapping("/{taskId}/recipe-usage")
  public CommonResult<ElectronicDrawingMaterialResolutionResponse> saveRecipeUsage(
      @PathVariable Long taskId, @RequestBody ElectronicDrawingRecipeUsageRequest request,
      @RequestParam(required = false) String accountingMonth) {
    return execute(() -> afterSave(taskId, corrections.saveRecipeUsage(taskId, request, accountingMonth)));
  }

  private ElectronicDrawingMaterialResolutionResponse afterSave(
      Long taskId, ElectronicDrawingMaterialResolutionResponse response) {
    if (!response.complete()) return response;
    continuePreparation(taskId, response.accountingMonth());
    // 已保存的选择不能因下级 BOM 仍缺资料而显示成保存失败。
    return service.state(taskId, response.accountingMonth());
  }

  private void continuePreparation(Long taskId, String month) {
    var result = workflowOrchestrator.resumeAfterMaterialSelection(taskId, month);
    if (result.costingCanContinue()
        || ElectronicDrawingWorkflowStage.COMPOSED.equals(result.stage())) {
      // 只接续 BOM/价格/资料检查；不生成成本版本，也不提交 OA。
      var context = contexts.loadForCurrentBusinessUnit(taskId, month);
      pipeline.prepare(
          new ProductCostingRequest(context.oaNo(), taskId, month, "财务BOM修正检查", false));
    }
  }

  private static <T> CommonResult<T> execute(Supplier<T> supplier) {
    try {
      return CommonResult.success(supplier.get());
    } catch (ElectronicDrawingMaterialResolutionException exception) {
      int httpCode =
          switch (exception.code()) {
            case ElectronicDrawingMaterialResolutionException.TASK_NOT_FOUND ->
                GlobalErrorCodeConstants.NOT_FOUND.getCode();
            case ElectronicDrawingMaterialResolutionException.TASK_VERSION_CONFLICT -> 409;
            default -> GlobalErrorCodeConstants.BAD_REQUEST.getCode();
          };
      return CommonResult.error(httpCode, exception.code() + ": " + exception.getMessage());
    } catch (IllegalArgumentException | IllegalStateException exception) {
      return CommonResult.error(
          GlobalErrorCodeConstants.BAD_REQUEST.getCode(), exception.getMessage());
    }
  }

  @FunctionalInterface
  private interface Supplier<T> {
    T get();
  }
}
