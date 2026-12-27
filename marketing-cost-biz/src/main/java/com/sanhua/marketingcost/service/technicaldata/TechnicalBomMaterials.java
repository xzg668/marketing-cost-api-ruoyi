package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Collectors;

/** 一次展开或校验内按组织批读。只合并档案查询，同一料号在各个层级仍有独立的用量和问题。 */
final class TechnicalBomMaterials {
  private final Map<String, LinkedHashSet<String>> codes = new HashMap<>();
  private final Map<String, Map<String, List<MaterialMasterRaw>>> byOrg = new HashMap<>();

  void add(String org, String code) {
    codes.computeIfAbsent(org, key -> new LinkedHashSet<>()).add(code);
  }

  void load(MaterialMasterRawMapper mapper) {
    codes.forEach((org, requested) -> {
      var rows = mapper.selectByLatestBatchAndCodes(List.copyOf(requested), null, org);
      byOrg.put(org, rows.stream().collect(Collectors.groupingBy(MaterialMasterRaw::getMaterialCode,
          () -> new TreeMap<>(String.CASE_INSENSITIVE_ORDER), Collectors.toList())));
    });
  }

  List<MaterialMasterRaw> candidates(String org, String code) {
    return byOrg.get(org).getOrDefault(code, List.of());
  }
}
