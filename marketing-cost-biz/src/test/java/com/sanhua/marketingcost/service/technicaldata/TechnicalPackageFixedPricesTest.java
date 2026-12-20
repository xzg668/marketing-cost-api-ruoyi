package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.PriceItem;
import com.sanhua.marketingcost.dto.technicaldata.TechnicalDataSupplementContent.Prices;
import com.sanhua.marketingcost.entity.QuoteTechPackageItem;
import java.math.BigDecimal;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

class TechnicalPackageFixedPricesTest {
  private static PriceItem price(String code, String amount) {
    return new PriceItem("key-" + code, code, "220", "只", "CNY", "FIXED",
        new BigDecimal(amount), null, null, "原补录", null, null, "备注");
  }

  private static QuoteTechPackageItem upload(String code, String amount) {
    var row = new QuoteTechPackageItem();
    row.setComponentMaterialNo(code);
    row.setOriginalUnit("只");
    row.setPriceBasisType(TechnicalDataPackageRules.UPLOAD_PREVIEW);
    row.setReferenceUnitPrice(new BigDecimal(amount));
    return row;
  }

  @Test void reorderedUploadRevisesOnlyOwnedPricesAndReadsSubsequentEditsFromOneDraft() {
    var original = new Prices(List.of(price("BOX", "1.2974"), price("BOARD", "2.9212"), price("OTHER", "12")));
    var box = upload("BOX", "2.9212");
    var board = upload("BOARD", "1.2974");
    var other = upload("OTHER", "10");
    var rows = List.of(board, other, box);
    var revised = TechnicalPackageFixedPrices.apply(original, Set.of("key-BOX", "key-BOARD"), rows);
    assertThat(revised.items()).containsExactly(price("BOX", "2.9212"), price("BOARD", "1.2974"), price("OTHER", "12"));
    assertThat(original.items().getFirst()).isEqualTo(price("BOX", "1.2974"));
    assertThat(box.getReferenceUnitPrice()).isNull();
    assertThat(TechnicalPackageFixedPrices.uploadedPrices(rows, () -> revised).apply(box)).isEqualByComparingTo("2.9212");
    var later = new Prices(List.of(price("BOX", "3.25")));
    var uploaded = TechnicalPackageFixedPrices.uploadedPrices(rows, () -> later);
    assertThat(uploaded.apply(box)).isEqualByComparingTo("3.25");
    assertThat(uploaded.apply(other)).isEqualByComparingTo("10");
  }

  @Test void independentUploadsDoNotReadAnotherModulesPriceContent() {
    var box = upload("BOX", "2.9212");
    var uploaded = TechnicalPackageFixedPrices.uploadedPrices(List.of(box),
        () -> { throw new AssertionError("未关联价格模块的包装应直接读取上传价"); });
    assertThat(uploaded.apply(box)).isEqualByComparingTo("2.9212");
  }

  @Test void otherUnitsAndFormulaPricesAreNotConvertedToFixedPrices() {
    var formula = new PriceItem("key-BOARD", "BOARD", "220", "只", "CNY", "MANUAL",
        null, "Cu*2", null, "联动", null, null, null);
    var draft = new Prices(List.of(price("BOX", "1"), formula));
    var box = upload("BOX", "2");
    box.setOriginalUnit("张");
    var lines = List.of(box, upload("BOARD", "3"));
    assertThat(TechnicalPackageFixedPrices.apply(draft, Set.of("key-BOX", "key-BOARD"), lines)).isEqualTo(draft);
    assertThat(TechnicalPackageFixedPrices.packageKeys(draft.items(), List.of(box))).isEmpty();
  }
}
