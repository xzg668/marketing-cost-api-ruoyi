package com.sanhua.marketingcost.service.reprice.report;

import com.sanhua.marketingcost.mapper.MonthlyCostComparisonMapper.Scope;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonExportService.Download;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparisonService;
import com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.Category;
import java.io.IOException;
import java.nio.file.*;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

@Service
public class FinanceReportExport {
  private static final int CHUNK=300;
  private final MonthlyCostComparisonService scopes;
  private final FinanceReportReader reader;
  private final TransactionTemplate read;

  public FinanceReportExport(MonthlyCostComparisonService scopes,FinanceReportReader reader,PlatformTransactionManager tx) {
    this.scopes=scopes;
    this.reader=reader;
    read=new TransactionTemplate(tx);
    read.setReadOnly(true);
    read.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
    read.setTimeout(600);
  }

  public Download export(MonthlyCostComparisonService.Request request,Category category,boolean all) throws IOException {
    var scope=scopes.financeScope(request);
    var metrics=request.metrics()==null?List.of(Metric.MATERIAL,Metric.MANUFACTURE_COST):request.metrics();
    var file=Files.createTempFile("monthly-finance-report-",".xlsx");
    boolean complete=false;
    try {
      try(var book=new FinanceReportWorkbook(scope.baseline(),scope.comparison(),metrics,FinanceReportWorkbook.MAX_ROWS)) {
        read.executeWithoutResult(status->{
          var snapshot=reader.pin(scope);
          if(!snapshot.ready()) throw new IllegalStateException("报表正在更新，请稍后重新导出");
          if(all) {
            for(var selected:Category.values()) {
              if(selected!=Category.OUTSOURCE) book.begin(selected,selected==Category.PURCHASE);
              append(book,scope,selected,snapshot);
            }
          } else {
            book.begin(category,false);
            append(book,scope,category,snapshot);
          }
        });
        // Release the database read view before compressing or sending the file.
        try(var output=Files.newOutputStream(file)) {book.write(output);}
      }
      String name=(all?"制造成本明细对比":FinanceReportColumns.label(category)+"成本对比")
          +"_"+scope.baseline()+"_"+scope.comparison()+".xlsx";
      complete=true;
      return new Download(file,name);
    } finally {
      if(!complete) Files.deleteIfExists(file);
    }
  }

  private void append(FinanceReportWorkbook book,Scope scope,Category category,FinanceReportReader.Snapshot snapshot) {
    String cursor=null;
    while(true) {
      var rows=reader.load(scope,category,snapshot,cursor,CHUNK);
      for(var row:rows) book.append(row);
      if(rows.size()<CHUNK) return;
      String last=rows.getLast().material().code();
      if(last.equals(cursor)) throw new IllegalStateException("报表读取未翻到下一页");
      cursor=last;
    }
  }
}
