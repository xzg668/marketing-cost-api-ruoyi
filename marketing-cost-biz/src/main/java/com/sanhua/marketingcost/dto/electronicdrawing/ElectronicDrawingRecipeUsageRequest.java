package com.sanhua.marketingcost.dto.electronicdrawing;

import com.sanhua.marketingcost.service.electronicdrawing.ElectronicDrawingRecipe.Entry;
import java.util.List;

/** 报价员在同一次修订中确认一组或多组配方，每条用量均相对图纸的一份。 */
public record ElectronicDrawingRecipeUsageRequest(
    Integer expectedTaskVersion, Long expectedSourceVersionId, List<Group> groups) {
  public record Group(Long sourceNodeId, List<Entry> components) {}
}
