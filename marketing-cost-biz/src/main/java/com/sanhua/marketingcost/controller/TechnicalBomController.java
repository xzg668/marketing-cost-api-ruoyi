package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalBomSaveRequest;
import com.sanhua.marketingcost.service.technicaldata.*;
import java.io.IOException;
import static com.sanhua.marketingcost.controller.TechnicalBomHttp.*;
import java.util.List;
import org.springframework.http.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v2/technical-data/products/{productId}/bom")
public class TechnicalBomController {
  private static final String READ="@ss.hasAnyPermi('technical:data:task:list','technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')";
  private static final String EDIT="@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')";
  private final TechnicalBomApplicationService service;
  private final TechnicalDataActorProvider actors;
  private final TechnicalDataBomPriceCheck prices;
  private final TechnicalBomNodeOptions options;

  public TechnicalBomController(TechnicalBomApplicationService service, TechnicalDataActorProvider actors,
      TechnicalDataBomPriceCheck prices, TechnicalBomNodeOptions options) {
    this.service = service;
    this.actors = actors;
    this.prices = prices;
    this.options = options;
  }

  @GetMapping("/candidates") @PreAuthorize(EDIT)
  public CommonResult<List<TechnicalBomReferenceQuery.Candidate>> candidates(@PathVariable Long productId,
      @RequestParam String hierarchy, @RequestParam Integer expectedVersion) {
    return execute(() -> options.candidates(productId, hierarchy, expectedVersion, actors.current()));
  }

  @GetMapping("/recipe") @PreAuthorize(EDIT)
  public CommonResult<TechnicalBomRecipes.Options> recipe(@PathVariable Long productId,
      @RequestParam String hierarchy, @RequestParam Integer expectedVersion) {
    return execute(() -> options.recipe(productId, hierarchy, expectedVersion, actors.current()));
  }

  @GetMapping("/material-scrap-options") @PreAuthorize(EDIT)
  public CommonResult<List<TechnicalDrawingScrapCandidates.Candidate>> scraps(@PathVariable Long productId,
      @RequestParam String hierarchy, @RequestParam Integer expectedVersion) {
    return execute(() -> options.scrap(productId, hierarchy, expectedVersion, actors.current()));
  }

  @GetMapping("/recovery-options") @PreAuthorize(EDIT)
  public CommonResult<List<TechnicalScrapCatalog.Option>> recoveryOptions(@PathVariable Long productId,
      @RequestParam String hierarchy, @RequestParam Integer expectedVersion, @RequestParam String keyword) {
    return execute(() -> options.recoveryOptions(productId, hierarchy, expectedVersion, keyword, actors.current()));
  }

  @PutMapping("/recovery") @PreAuthorize(EDIT)
  public CommonResult<TechnicalBomApplicationService.Response> selectRecovery(@PathVariable Long productId,
      @RequestBody TechnicalBomNodeOptions.RecoveryRequest request) {
    return execute(() -> {
      var actor = actors.current();
      options.selectRecovery(productId, request, actor);
      prices.afterSaved(productId, actor);
      return service.read(productId, null, actor);
    });
  }

  @GetMapping @PreAuthorize(READ)
  public CommonResult<TechnicalBomApplicationService.Response> read(@PathVariable Long productId,@RequestParam(required=false) Long versionId) {
    return execute(()->service.read(productId,versionId,actors.current()));
  }
  @GetMapping("/references") @PreAuthorize(READ)
  public CommonResult<List<TechnicalBomReferenceQuery.Candidate>> references(@PathVariable Long productId,@RequestParam String keyword) {
    return execute(()->service.search(productId,keyword,actors.current()));
  }
  @GetMapping("/reference") @PreAuthorize(EDIT)
  public CommonResult<TechnicalBomApplicationService.Preview> reference(@PathVariable Long productId,@RequestParam String code) {
    return execute(()->service.reference(productId,code,actors.current()));
  }
  @GetMapping("/replacement-options") @PreAuthorize(EDIT)
  public CommonResult<List<TechnicalBomReferenceQuery.Candidate>> replacementOptions(
      @PathVariable Long productId,@RequestParam String keyword) {
    return execute(()->service.searchReplacement(productId,keyword,actors.current()));
  }
  @PostMapping("/check-reference") @PreAuthorize(EDIT)
  public CommonResult<TechnicalBomApplicationService.Preview> checkReference(
      @PathVariable Long productId,@RequestBody TechnicalBomSaveRequest request) {
    return execute(()->service.checkReference(productId,request,actors.current()));
  }
  @GetMapping("/template") @PreAuthorize(READ)
  public ResponseEntity<?> template(@PathVariable Long productId,@RequestParam(required=false) String exampleCode) {
    return download(()->service.template(productId,exampleCode,actors.current()));
  }
  @PostMapping(value="/upload-preview",consumes=MediaType.MULTIPART_FORM_DATA_VALUE) @PreAuthorize(EDIT)
  public CommonResult<TechnicalBomApplicationService.Preview> preview(@PathVariable Long productId,@RequestParam MultipartFile file) {
    return execute(()->{
      if(file.isEmpty()||file.getSize()>TechnicalBomWorkbook.MAX_BYTES) throw new IllegalArgumentException("BOM文件不能为空且不能超过5MB");
      try { return service.preview(productId,file.getOriginalFilename(),file.getBytes(),actors.current()); }
      catch(IOException error) { throw new IllegalArgumentException("无法读取BOM文件",error); }
    });
  }
  @GetMapping("/file") @PreAuthorize(READ)
  public ResponseEntity<?> file(@PathVariable Long productId,@RequestParam(required=false) Long versionId) {
    return download(()->service.file(productId,versionId,actors.current()));
  }
  @PutMapping @PreAuthorize(EDIT)
  public CommonResult<TechnicalBomApplicationService.Response> save(@PathVariable Long productId,@RequestBody TechnicalBomSaveRequest request) {
    return execute(()-> {
      var actor=actors.current();
      service.saveDraft(productId,request,actor);
      prices.afterSaved(productId,actor);
      return service.read(productId,null,actor);
    });
  }
}
