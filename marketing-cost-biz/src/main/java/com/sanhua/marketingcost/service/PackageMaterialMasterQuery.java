package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.util.List;

/** 为自行组装的包装查料品资料。价格范围仍由报价决定。 */
public final class PackageMaterialMasterQuery {
  private PackageMaterialMasterQuery() {}

  public static List<MaterialMasterRaw> findExact(
      MaterialMasterRawMapper materials, String code, MaterialOrganization preferred) {
    var codes = List.of(code);
    var matches = materials.selectByLatestBatchAndCodes(codes, null, preferred.getCode());
    if (!matches.isEmpty()) return matches;
    return materials.selectByLatestBatchAndCodes(codes, null, otherOrganization(preferred).getCode());
  }

  public static MaterialOrganization otherOrganization(MaterialOrganization organization) {
    return organization == MaterialOrganization.COMMERCIAL
        ? MaterialOrganization.PLATE : MaterialOrganization.COMMERCIAL;
  }
}
