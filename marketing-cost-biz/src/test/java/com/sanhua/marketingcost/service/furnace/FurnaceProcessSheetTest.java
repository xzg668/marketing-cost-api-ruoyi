package com.sanhua.marketingcost.service.furnace;

import static com.sanhua.marketingcost.dto.FurnaceType.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.FurnaceCostSheet.Part;
import com.sanhua.marketingcost.service.QuotePricingPeriod;
import com.sanhua.marketingcost.service.technicaldata.TechnicalFurnaceCatalog;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.Test;

class FurnaceProcessSheetTest {
  private final TechnicalFurnaceCatalog catalog = mock(TechnicalFurnaceCatalog.class);
  private final FurnaceQuotaStore store = mock(FurnaceQuotaStore.class);
  private final QuotePricingPeriod periods = mock(QuotePricingPeriod.class);
  private final FurnaceProcessSheet service = new FurnaceProcessSheet(catalog, store, periods);
  private final Part brass = new Part("管","A","炉焊","1",PART_BRASS);
  private final Part steel = new Part("阀体","B","退火","2",PART_STAINLESS);

  @Test void 财务按炉型筛选零件名称规格和工序并导出全部命中行() throws Exception {
    var anneal = new Part("管","A","退火","1",PART_BRASS);
    when(catalog.processes()).thenReturn(List.of(brass,steel,anneal));
    when(periods.currentMonth("COMMERCIAL")).thenReturn("2026-08");
    when(store.effective(PART_BRASS, YearMonth.of(2026,8),false))
        .thenReturn(FurnaceCostsTest.rate("2026", PART_BRASS, "161", "211"));
    var first = service.page(PART_BRASS,null,"a",1,1);
    assertThat(first.total()).isEqualTo(2);
    assertThat(first.sheet().parts()).containsExactly(brass);
    assertThat(first.sheet().total()).isEqualTo("0.0155");
    assertThat(service.page(PART_BRASS,null,"管",2,1).sheet().parts()).containsExactly(anneal);
    assertThat(service.page(PART_BRASS,null,"退火",1,10).sheet().parts()).containsExactly(anneal);
    assertThat(service.page(PART_BRASS,null,"阀体",1,10).sheet()).isNull();
    assertThat(service.page(VALVE_STAINLESS,null,"",1,10).hasProcesses()).isFalse();
    var file = service.export(PART_BRASS,"2026-08","管");
    try (var book = new org.apache.poi.xssf.usermodel.XSSFWorkbook(new java.io.ByteArrayInputStream(file))) {
      var sheet = book.getSheetAt(0);
      book.getCreationHelper().createFormulaEvaluator().evaluateAll();
      assertThat(sheet.getLastRowNum()).isEqualTo(6);
      assertThat(sheet.getRow(6).getCell(15).getNumericCellValue()).isEqualTo(0.031);
    }
  }

  @Test void 已有工艺但未维护新年度时不套用上年定额() {
    when(catalog.processes()).thenReturn(List.of(brass));
    var missing = service.page(PART_BRASS,"2027-01","",1,10);
    assertThat(missing.missingQuota()).isTrue();
    assertThat(missing.sheet()).isNull();
    assertThatThrownBy(() -> service.export(PART_BRASS,"2027-01","")).hasMessageContaining("未维护");
  }
}
