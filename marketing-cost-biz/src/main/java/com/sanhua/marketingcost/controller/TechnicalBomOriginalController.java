package com.sanhua.marketingcost.controller;

import static com.sanhua.marketingcost.controller.TechnicalBomHttp.*;

import cn.iocoder.yudao.framework.common.pojo.CommonResult;
import com.sanhua.marketingcost.service.technicaldata.TechnicalBomOriginals;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataActorProvider;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v2/technical-data/bom-originals")
@PreAuthorize("@ss.hasRole('admin') or @ss.hasAnyPermi('ingest:quote:cost-run:execute')")
public class TechnicalBomOriginalController {
  private final TechnicalBomOriginals originals;
  private final TechnicalDataActorProvider actors;

  public TechnicalBomOriginalController(TechnicalBomOriginals originals, TechnicalDataActorProvider actors) {
    this.originals = originals;
    this.actors = actors;
  }

  @GetMapping
  public CommonResult<List<TechnicalBomOriginals.Original>> list(@RequestParam List<Long> itemIds) {
    return execute(() -> originals.list(itemIds, actors.current()));
  }

  @GetMapping("/{itemId}/{productId}/{sha256}")
  public ResponseEntity<?> file(@PathVariable Long itemId, @PathVariable long productId, @PathVariable String sha256) {
    return download(() -> originals.download(itemId, productId, sha256, actors.current()));
  }
}
