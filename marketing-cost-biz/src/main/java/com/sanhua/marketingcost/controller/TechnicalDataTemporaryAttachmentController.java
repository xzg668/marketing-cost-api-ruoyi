package com.sanhua.marketingcost.controller;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.technicaldata.*;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/technical-data/products/{productId}/temporary-attachments")
@lombok.RequiredArgsConstructor
public class TechnicalDataTemporaryAttachmentController {
  private final TechnicalDataAttachmentLifecycle files;
  private final TechnicalDataActorProvider actors;
  @DeleteMapping("/{sha256}")
  @PreAuthorize("@ss.hasAnyPermi('technical:data:task:edit','technical:data:admin:operate','ingest:quote:cost-run:execute')")
  public CommonResult<Boolean> discard(@PathVariable Long productId,@PathVariable String sha256) {
    try {return CommonResult.success(files.discard(productId,sha256,actors.current()));}
    catch(TechnicalDataTaskException error) {return CommonResult.error(error.code()==TechnicalDataTaskErrorCode.FORBIDDEN?403:409,error.getMessage());}
    catch(IllegalArgumentException error) {return CommonResult.error(400,error.getMessage());}
  }
}
