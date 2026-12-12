package com.sanhua.marketingcost.service;

import com.sanhua.marketingcost.entity.MaterialScrapRef;
import java.util.List;

public interface MakePartScrapMappingService {
  default List<MaterialScrapRef> listMappings(String material, String unit, String month) {
    return listMappings(material, unit);
  }

  List<MaterialScrapRef> listMappings(String childMaterialNo, String businessUnitType);
}
