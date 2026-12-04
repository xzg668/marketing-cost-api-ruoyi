package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService;
import java.math.BigDecimal;
import java.nio.file.*;
import java.util.List;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.SimpleTransactionStatus;

class FinanceReportExportTest {
  private final MonthlyCostComparisonService scopes=mock();
  private final FinanceReportReader reader=mock();
  private final PlatformTransactionManager tx=mock();
  private final Scope scope=new Scope("COMMERCIAL","2026-11","2026-12","FILTERED",null,null,false,0,100);
  private final MonthlyCostComparisonService.Request request=new MonthlyCostComparisonService.Request(
      scope.baseline(),scope.comparison(),List.of(),scope.oa(),null,null,1,100);

  @Test void pinsOnceWalksAllCategoriesInOneReadAndDeletesCompletedFile() throws Exception {
    var snapshot=new FinanceReportReader.Snapshot(null,null,null,null,false,false);
    when(scopes.financeScope(request)).thenReturn(scope);
    when(reader.pin(scope)).thenReturn(snapshot);
    when(tx.getTransaction(any())).thenAnswer(inv->{
      TransactionDefinition definition=inv.getArgument(0);
      assertThat(definition.isReadOnly()).isTrue();
      assertThat(definition.getIsolationLevel()).isEqualTo(TransactionDefinition.ISOLATION_REPEATABLE_READ);
      return new SimpleTransactionStatus();
    });
    when(reader.load(eq(scope),any(),same(snapshot),isNull(),anyInt())).thenAnswer(inv->{
      Category cat=inv.getArgument(1);
      if(cat!=Category.OUTSOURCE)return List.of();
      return List.of(FinanceReportWorkbookTest.sample(cat,"001",new BigDecimal("2.876106")));
    });
    Path path;
    try(var file=new FinanceReportExport(scopes,reader,tx).export(request,Category.MAKE,true)) {
      assertThat(file.filename()).contains("2026-11","2026-12");
      path=file.path();
      try(var bytes=Files.newInputStream(path);var workbook=new XSSFWorkbook(bytes)) {
        assertThat(workbook.getNumberOfSheets()).isEqualTo(3);
        assertThat(workbook.getSheetAt(2).getRow(2).getCell(1).getStringCellValue()).isEqualTo("001");
      }
    }
    assertThat(path).doesNotExist();
    verify(reader).pin(scope);
    for(var c:Category.values())verify(reader).load(eq(scope),eq(c),same(snapshot),isNull(),anyInt());
    verify(tx).commit(any());
  }
  @Test void pendingRevisionDoesNotReturnAnIncompleteWorkbook() {
    when(scopes.financeScope(request)).thenReturn(scope);
    when(reader.pin(scope)).thenReturn(new FinanceReportReader.Snapshot(null,null,null,null,true,false));
    assertThatThrownBy(()->new FinanceReportExport(scopes,reader,tx).export(request,Category.MAKE,false))
        .hasMessageContaining("正在更新");
    verify(reader,never()).load(any(),any(),any(),any(),anyInt());
  }
}
