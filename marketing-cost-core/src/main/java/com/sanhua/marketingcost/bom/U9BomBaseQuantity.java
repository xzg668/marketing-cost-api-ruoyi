package com.sanhua.marketingcost.bom;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.BomU9Source;
import com.sanhua.marketingcost.mapper.BomU9SourceMapper;
import java.math.BigDecimal;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.util.StringUtils;

/** 沿层级行的原始批次及完整业务身份读取底数，不能只按包装料号跨版本取值。 */
public final class U9BomBaseQuantity {
  private static final int BATCH_SIZE = 128;
  private U9BomBaseQuantity() {}

  private record Source(String batch, U9BomLineKey line) {
    static Source of(BomRawHierarchy row) {
      return new Source(row.getSourceImportBatchId(), U9BomLineKey.from(row));
    }
  }

  private static boolean hasSource(BomRawHierarchy row) {
    return row != null && "U9".equals(row.getSourceType()) && StringUtils.hasText(row.getSourceImportBatchId());
  }

  public static BigDecimal read(BomU9SourceMapper mapper, BomRawHierarchy row) {
    if (!hasSource(row)) return null;
    var source = Source.of(row);
    var matches = select(mapper, List.of(source));
    if (matches == null || matches.isEmpty()) return null;
    if (matches.size() != 1) throw duplicate(source);
    return matches.getFirst().getParentBaseQty();
  }

  /** 同一 U9 行可以在多个路径出现。按完整来源去重查询，再还原到每个原始层级行。 */
  public static Map<Long, BigDecimal> readAll(BomU9SourceMapper mapper, Collection<BomRawHierarchy> rows) {
    var sources = new HashMap<Long, Source>();
    for (var row : rows) if (hasSource(row)) sources.put(row.getId(), Source.of(row));
    var keys = sources.values().stream().distinct().toList();
    var matches = new HashMap<Source, BomU9Source>();
    for (int i = 0; i < keys.size(); i += BATCH_SIZE) {
      for (var row : select(mapper, keys.subList(i, Math.min(i + BATCH_SIZE, keys.size())))) {
        var source = new Source(row.getImportBatchId(), U9BomLineKey.from(row));
        if (matches.putIfAbsent(source, row) != null) throw duplicate(source);
      }
    }
    var bases = new HashMap<Long, BigDecimal>();
    sources.forEach((id, source) -> {
      var match = matches.get(source);
      if (match != null) bases.put(id, match.getParentBaseQty());
    });
    return bases;
  }

  private static List<BomU9Source> select(BomU9SourceMapper mapper, List<Source> sources) {
    var query = Wrappers.<BomU9Source>lambdaQuery();
    for (var source : sources) {
      var key = source.line();
      query.or(q -> q.eq(BomU9Source::getImportBatchId, source.batch())
          .eq(BomU9Source::getPriceOrgCode, key.priceOrgCode())
          .eq(BomU9Source::getParentMaterialNo, key.parentMaterialNo())
          .eq(BomU9Source::getChildMaterialNo, key.childMaterialNo())
          .eq(BomU9Source::getBomPurpose, key.bomPurpose())
          .eq(BomU9Source::getChildSeq, key.childSeq())
          .eq(BomU9Source::getBomVersion, key.bomVersion())
          .eq(BomU9Source::getEffectiveFrom, key.effectiveFrom())
          .eq(BomU9Source::getEffectiveTo, key.effectiveTo()));
    }
    return mapper.selectList(query);
  }

  private static IllegalStateException duplicate(Source source) {
    return new IllegalStateException("U9 单层 BOM 业务行不唯一：" + source.line());
  }
}
