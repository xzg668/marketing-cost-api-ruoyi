package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.assertThat;

import com.sanhua.marketingcost.entity.QuoteTechModule;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalDataReturnedPriceCheckTest {
  @Test void rechecksMyPriceAfterOneInputIsSavedEvenIfOtherInputsStillSayReturned() {
    var solder = module("SOLDER", "READY");
    var manufacturing = module("MANUFACTURING", "RETURNED");
    var price = module("PRICE", "RETURNED");
    var all = List.of(solder, manufacturing, price);
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isTrue();
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, false)).isFalse();
    solder.setModuleStatus("RETURNED");
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isFalse();
    manufacturing.setModuleStatus("READY");
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isTrue();
    solder.setModuleStatus("EDITING");
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isFalse();
    solder.setModuleStatus("READY");
    price.setModuleStatus("SUBMITTED");
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isFalse();
    price.setModuleStatus("RETURNED");
    manufacturing.setCurrentVersionId(null);
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isFalse();
  }

  @Test void aSecondSaveChecksTheNewMaterialsEvenIfTheFirstCheckNeededNoPrice() {
    var raw = module("MANUFACTURING", "RETURNED");
    var packaging = module("PACKAGE", "READY");
    var price = module("PRICE", "READY");
    var all = List.of(raw, packaging, price);
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, true)).isTrue();
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, false)).isFalse();
    price.setRequiredFlag(0);
    price.setCurrentVersionId(null);
    for (String status : List.of("NOT_REQUIRED", "PENDING")) {
      price.setModuleStatus(status);
      assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, false)).isTrue();
    }
    raw.setModuleStatus("EDITING");
    assertThat(TechnicalDataBomPriceCheck.returnedPriceNeedsCheck(all, price, false)).isFalse();
  }

  private QuoteTechModule module(String type, String status) {
    var row = new QuoteTechModule();
    row.setModuleType(type);
    row.setModuleStatus(status);
    row.setRequiredFlag(1);
    row.setCurrentVersionId(15L);
    return row;
  }
}
