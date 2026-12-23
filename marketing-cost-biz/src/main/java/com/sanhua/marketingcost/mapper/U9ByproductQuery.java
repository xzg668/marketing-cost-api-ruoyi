package com.sanhua.marketingcost.mapper;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.U9BomByproductMaster;
import java.time.LocalDate;

/** 制造反算和委外回收按同一层主制造 BOM、核准状态和计价日核对副产品。 */
public final class U9ByproductQuery {
  private U9ByproductQuery() {}

  public static LambdaQueryWrapper<U9BomByproductMaster> approvedMainBom(
      String org, String parent, String version, LocalDate date) {
    return Wrappers.lambdaQuery(U9BomByproductMaster.class)
        .eq(U9BomByproductMaster::getPriceOrgCode, org)
        .eq(U9BomByproductMaster::getParentMaterialNo, parent)
        .eq(U9BomByproductMaster::getBomPurpose, "主制造")
        .eq(U9BomByproductMaster::getStatus, "已核准")
        .eq(version != null && !version.isBlank(), U9BomByproductMaster::getVersionNo, version)
        .and(q -> q.le(U9BomByproductMaster::getEffectiveFrom, date)
            .or().isNull(U9BomByproductMaster::getEffectiveFrom))
        .and(q -> q.ge(U9BomByproductMaster::getEffectiveTo, date)
            .or().isNull(U9BomByproductMaster::getEffectiveTo));
  }
}
