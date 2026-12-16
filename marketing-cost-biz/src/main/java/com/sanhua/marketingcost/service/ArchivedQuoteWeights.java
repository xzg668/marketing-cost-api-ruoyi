package com.sanhua.marketingcost.service;

import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import com.sanhua.marketingcost.formula.workbook.OriginalQuoteWeightColumns;
import com.sanhua.marketingcost.mapper.FactorUploadBatchMapper;
import com.sanhua.marketingcost.mapper.PriceLinkedItemMapper;
import com.fasterxml.jackson.databind.JsonNode;
import java.math.BigDecimal;
import java.util.Set;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HexFormat;
import org.springframework.stereotype.Component;

/** Read named weight fields from the exact archived source. */
@Component
public final class ArchivedQuoteWeights {
  private final FactorUploadBatchMapper batches;
  private final PriceLinkedItemMapper linked;
  private final Cache<Long, OriginalQuoteWeightColumns.Index> archives = Caffeine.newBuilder()
      .maximumSize(16).expireAfterAccess(Duration.ofMinutes(20)).build();

  public ArchivedQuoteWeights(FactorUploadBatchMapper batches, PriceLinkedItemMapper linked) {
    this.batches = batches;
    this.linked = linked;
  }

  /** 已采用月价继续锁定原来的供应商和单价，只有该报价行的投料重量允许更正。 */
  public BigDecimal correctedNetWeight(String unit, JsonNode selected) {
    long id = selected.path("id").asLong();
    if (id <= 0) return null;
    for (var row : linked.correctedWeights(unit, Set.of(id))) {
      if (row.getId() == id && selected.path("materialCode").asText().equals(row.getMaterialCode())
          && selected.path("supplierCode").asText("").equals(java.util.Objects.toString(row.getSupplierCode(), ""))
          && selected.path("pricingMonth").asText().equals(row.getPricingMonth())
          && selected.path("orgCode").asText().equals(row.getOrgCode())) return row.getNetWeight();
    }
    return null;
  }

  public OriginalQuoteWeightColumns.Weight netWeight(long batch, String sheet, int row, String material, String supplier) {
    if (batch <= 0 || sheet.isBlank() || row <= 0) return null;
    var archive = archives.get(batch, this::load);
    return archive == null ? null : archive.get(sheet, row, material, supplier).net();
  }

  private OriginalQuoteWeightColumns.Index load(long id) {
    var batch = batches.findSourceWorkbook(id);
    if (batch == null || batch.getFileSha256() == null || batch.getSourceWorkbook() == null) return null;
    byte[] workbook = batch.getSourceWorkbook();
    try {
      String digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(workbook));
      if (!digest.equalsIgnoreCase(batch.getFileSha256())) return null;
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("无法核对报价原稿摘要", error);
    }
    return OriginalQuoteWeightColumns.index(workbook);
  }
}
