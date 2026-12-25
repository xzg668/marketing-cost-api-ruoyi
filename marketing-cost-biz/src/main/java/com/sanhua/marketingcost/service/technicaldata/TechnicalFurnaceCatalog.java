package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.enums.MaterialOrganization;
import com.sanhua.marketingcost.service.furnace.FurnaceDivision;
import com.sanhua.marketingcost.service.furnace.FurnaceMaterialMaster;
import com.sanhua.marketingcost.service.furnace.FurnaceProcesses;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataCostingSources.Source;
import com.sanhua.marketingcost.service.technicaldata.TechnicalDataSharedModuleRepository.FurnaceRecord;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;
import org.springframework.stereotype.Service;

/** 炉焊随辅料提交，单独按报价成品复用。普通辅料引用其他成品时不能借用它的工艺。 */
@Service
public class TechnicalFurnaceCatalog {
  record Approved(Source source, List<Part> parts) {}
  private record ProductKey(String materialNo, String model) {
    static ProductKey of(FurnaceRecord row) {
      String number = Objects.toString(row.owner().materialNo(), "").strip();
      return number.isEmpty() ? new ProductKey(null, Objects.toString(row.model(), "").strip()) : new ProductKey(number, null);
    }
  }

  private final TechnicalDataSharedModuleRepository repository;
  private final TechnicalDataSharedModules shared;
  private final TechnicalDataVersionContentCodec codec;
  private final TechnicalDataCostingSources sources;
  private final FurnaceMaterialMaster materials;

  public TechnicalFurnaceCatalog(TechnicalDataSharedModuleRepository repository, TechnicalDataSharedModules shared,
      TechnicalDataVersionContentCodec codec, TechnicalDataCostingSources sources, FurnaceMaterialMaster materials) {
    this.repository = repository;
    this.shared = shared;
    this.codec = codec;
    this.sources = sources;
    this.materials = materials;
  }

  Approved forCost(QuoteBomReadContext context, Source auxiliary) {
    if (!"COMMERCIAL".equals(context.businessUnitType())
        || !MaterialOrganization.COMMERCIAL.getPriceOrgCode().equals(context.priceOrgCode())) return null;
    var rows = latest(context.oaFormItemId(), auxiliary);
    // 无料号而同型号对应多个工艺主体时，不能任意拿其中一个的成本。
    if (rows.size() != 1) return null;
    var row = rows.getFirst();
    var sheet = codec.readAuxiliaryEvidence(row.evidence()).furnace();
    if (sheet == null) return null;
    var source = selected(auxiliary, row) ? auxiliary : sources.requireSource(context, row.owner());
    var division = materials.division(context.businessUnitType(), row.owner().materialNo(), row.model());
    try {
      return new Approved(source, division.assign(sheet.parts()));
    } catch (IllegalArgumentException ex) {
      throw new com.sanhua.marketingcost.service.EffectiveTechnicalDataException("TECH_DATA_FURNACE_DIVISION",
          context.oaFormItemId(), context.accountingMonth(), List.of("AUXILIARY"), ex.getMessage());
    }
  }

  public List<Part> processes() {
    var parts = latest(null, null).stream().flatMap(row -> confirmedParts(row).stream()).toList();
    return FurnaceProcesses.distinct(parts);
  }

  private List<Part> confirmedParts(FurnaceRecord row) {
    var sheet = codec.readAuxiliaryEvidence(row.evidence()).furnace();
    if (sheet == null) return List.of();
    var parts = sheet.parts();
    if (parts.stream().allMatch(part -> part.furnaceType() != null)) return parts;
    // 旧表没有炉型。四通阀仅有一种炉，部品不能根据旧价格反推炉型。
    var division = materials.division(row.owner().businessUnit(), row.owner().materialNo(), row.model());
    return division == FurnaceDivision.VALVE ? division.assign(parts) : List.of();
  }

  private List<FurnaceRecord> latest(Long itemId, Source auxiliary) {
    var result = new LinkedHashMap<ProductKey,FurnaceRecord>();
    for (var row : repository.furnaces(MaterialOrganization.COMMERCIAL.getPriceOrgCode(), itemId)) {
      var key = ProductKey.of(row);
      if (result.containsKey(key)) continue;
      boolean own = itemId != null && row.owner().quoteItemId() == itemId && selected(auxiliary, row);
      if (own || shared.confirmed(row.owner())) result.put(key, row);
    }
    return List.copyOf(result.values());
  }

  private boolean selected(Source auxiliary, FurnaceRecord row) {
    return auxiliary != null && Objects.equals(auxiliary.product().getId(), row.owner().productId())
        && Objects.equals(auxiliary.moduleVersionId(), row.owner().versionId());
  }
}
