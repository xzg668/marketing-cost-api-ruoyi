package com.sanhua.marketingcost.service.effectivebom;

import com.sanhua.marketingcost.dto.quotebom.QuoteEffectiveBomResponse;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import java.util.List;

/** In-memory result of the same effective-tree rules used by formal preparation. */
public record EffectiveBomPreview(QuoteEffectiveBomResponse response,
    EffectiveBomVariantInput variant, List<BomRawHierarchy> sourceRows) {
  public EffectiveBomPreview { sourceRows = List.copyOf(sourceRows); }
}
