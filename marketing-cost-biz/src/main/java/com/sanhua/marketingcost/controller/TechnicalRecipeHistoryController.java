package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomNodeOptions;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataManufacturingApplicationService;
import com.sanhua.marketingcost.service.technicaldata.TechnicalRecipeHistory;
import com.sanhua.marketingcost.service.technicaldata.TechnicalRecipeHistory.Choice;
import java.util.List;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

/** 引用仅返回可选用量。两种入口各自核对当前可编辑的原始行，保存仍走原有接口。 */
@RestController
@RequestMapping("/api/v2/technical-data/products/{productId}")
public class TechnicalRecipeHistoryController {
  private final TechnicalBomNodeOptions uploads;
  private final TechnicalDataManufacturingApplicationService drawings;
  private final TechnicalRecipeHistory history;
  private final TechnicalDataActorProvider actors;

  public TechnicalRecipeHistoryController(TechnicalBomNodeOptions uploads,
      TechnicalDataManufacturingApplicationService drawings, TechnicalRecipeHistory history,
      TechnicalDataActorProvider actors) {
    this.uploads = uploads;
    this.drawings = drawings;
    this.history = history;
    this.actors = actors;
  }

  @GetMapping("/bom/recipe-history")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<List<Choice>> upload(@PathVariable Long productId, @RequestParam Integer expectedVersion,
      @RequestParam String hierarchy, @RequestParam String firstMaterial, @RequestParam String secondMaterial) {
    return TechnicalBomHttp.execute(() -> history.find(
        uploads.recipeTarget(productId, hierarchy, expectedVersion, actors.current()), firstMaterial, secondMaterial));
  }

  @GetMapping("/manufacturing/recipe-history")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate')")
  public CommonResult<List<Choice>> drawing(@PathVariable Long productId, @RequestParam Integer expectedVersion,
      @RequestParam Long sourceVersionId, @RequestParam String sourceFingerprint, @RequestParam Long sourceNodeId,
      @RequestParam String firstMaterial, @RequestParam String secondMaterial) {
    return TechnicalBomHttp.execute(() -> history.find(
        drawings.recipeTarget(productId, expectedVersion, sourceVersionId, sourceFingerprint, sourceNodeId, actors.current()),
        firstMaterial, secondMaterial));
  }
}
