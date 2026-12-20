package com.sanhua.marketingcost.service.technicaldata;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Prices;
import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import java.math.BigDecimal;
import java.util.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/** 同一退回稿内，包装上传和价格编辑共用本产品的固定价。 */
final class TechnicalPackageFixedPrices {
  private TechnicalPackageFixedPrices() {}

  // 产品、组织、币种和价格归属由补录任务及其价格项确定。包装用料按料号和单位匹配，不能按行号匹配。
  private record Material(String code, String unit) {
    Material(QuoteTechPackageItem row) { this(row.getComponentMaterialNo(), row.getOriginalUnit()); }
    Material(PriceItem item) { this(item.materialNo(), item.unit()); }
  }

  static Set<String> packageKeys(List<PriceItem> fixedPrices, List<QuoteTechPackageItem> lines) {
    var materials = lines.stream().map(Material::new).collect(Collectors.toSet());
    return fixedPrices.stream().filter(row -> materials.contains(new Material(row)))
        .map(PriceItem::itemKey).collect(Collectors.toSet());
  }

  static Prices apply(Prices draft, Set<String> owned, List<QuoteTechPackageItem> lines) {
    var uploads = lines.stream().filter(row -> TechnicalDataPackageRules.uploadedUnitPrice(row) != null)
        .collect(Collectors.groupingBy(Material::new));
    var updated = new ArrayList<PriceItem>();
    for (var item : draft.items()) {
      var matches = uploads.get(new Material(item));
      if (matches == null || !owned.contains(item.itemKey()) || !"FIXED".equals(item.entryMode())) {
        updated.add(item);
        continue;
      }
      BigDecimal amount = matches.getFirst().getReferenceUnitPrice();
      if (matches.stream().anyMatch(row -> amount.compareTo(row.getReferenceUnitPrice()) != 0))
        throw new TechnicalDataTaskException(TechnicalDataTaskErrorCode.INVALID_REQUEST,
            item.label() + " 的包装固定单价不一致，请核对后上传");
      updated.add(new PriceItem(item.itemKey(), item.materialNo(), item.organizationCode(), item.unit(),
          item.currency(), item.entryMode(), amount, item.formula(), item.referenceMaterialNo(),
          item.sourceReference(), item.parameters(), item.reference(), item.notes(), item.specification(), item.name()));
      for (var row : matches) {
        // 只保留上传来源。之后在价格页修改时，包装不会再取到一个独立的旧值。
        row.setPriceBasisType(TechnicalDataPackageRules.UPLOAD_FIXED);
        row.setReferenceUnitPrice(null);
      }
    }
    return new Prices(updated);
  }

  /** 关联价只从包装所属的同一版本读取。普通上传和旧快照无需加载价格模块。 */
  static Function<QuoteTechPackageItem, BigDecimal> uploadedPrices(
      List<QuoteTechPackageItem> lines, Supplier<Prices> packageVersionPrices) {
    if (lines.stream().noneMatch(TechnicalPackageFixedPrices::linked))
      return TechnicalDataPackageRules::uploadedUnitPrice;
    var fixed = new HashMap<Material, BigDecimal>();
    var prices = packageVersionPrices.get();
    if (prices != null) {
      for (var item : prices.items()) {
        if ("FIXED".equals(item.entryMode())) fixed.put(new Material(item), item.unitPrice());
      }
    }
    return row -> linked(row) ? fixed.get(new Material(row)) : TechnicalDataPackageRules.uploadedUnitPrice(row);
  }

  private static boolean linked(QuoteTechPackageItem line) {
    return TechnicalDataPackageRules.UPLOAD_FIXED.equals(line.getPriceBasisType());
  }
}
