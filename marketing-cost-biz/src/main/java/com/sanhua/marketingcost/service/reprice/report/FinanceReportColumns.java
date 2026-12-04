package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;

/** The four finance layouts read the same Row used by the comparison API. */
final class FinanceReportColumns {
  enum Group { FIXED, BASELINE, COMPARISON, DIFFERENCE }
  enum Format { TEXT, DATE, MONEY, RATE }
  record Column(Group group,String label,int width,Format format,Function<Row,Object> read) {}
  private record Monthly(String key,String label,int width,Format format) {}
  private FinanceReportColumns() {}

  static String label(Category category) {
    return switch(category) {
      case FINISHED -> "成品";
      case MAKE -> "自制件";
      case PURCHASE -> "采购件";
      case OUTSOURCE -> "委外加工件";
    };
  }

  static List<Column> forSheet(Category category,boolean combined,List<Metric> metrics) {
    var columns=new ArrayList<Column>();
    if(combined) columns.add(fixed("分类",15,r->label(r.category())));
    String prefix=category==Category.FINISHED?"父件":"物料";
    columns.add(fixed(prefix+"编码",19,r->r.material().code()));
    columns.add(fixed(prefix+"名称",22,r->r.material().name()));
    columns.add(fixed(prefix+"型号",22,r->r.material().model()));
    columns.add(fixed(prefix+"规格",22,r->r.material().specification()));
    if(category==Category.MAKE) {
      columns.add(fixed("子件料号",18,r->children(r,Child::code)));
      columns.add(fixed("子件型号",22,r->children(r,Child::model)));
    }
    columns.add(fixed("计量单位",11,r->r.material().unit()));
    columns.add(new Column(Group.FIXED,"生效时间",23,Format.DATE,Row::firstQuotedAt));
    if(category==Category.FINISHED) columns.add(fixed("首次报价 OA 单号",28,Row::firstOa));
    columns.add(fixed("变化",18,Row::change));
    var fields=monthly(category);
    for(var group:List.of(Group.BASELINE,Group.COMPARISON)) {
      for(var f:fields) columns.add(new Column(group,f.label(),f.width(),f.format(),
          r->value(group==Group.BASELINE?r.baseline():r.comparison(),f.key())));
    }
    if(category==Category.FINISHED) {
      for(var metric:Metric.values()) if(metrics.contains(metric)) {
        columns.add(diff(metric.name(),metric.label+"差异金额",false));
        columns.add(diff(metric.name(),metric.label+"差异率",true));
      }
    } else {
      for(var f:fields) columns.add(diff(f.key(),("BASIS".equals(f.key())?"核算基价":f.label())+"差额",false));
    }
    return List.copyOf(columns);
  }

  private static Column fixed(String label,int width,Function<Row,Object> read) {
    return new Column(Group.FIXED,label,width,Format.TEXT,read);
  }
  private static String children(Row row,Function<Child,String> value) {
    return row.children().stream().map(c->Objects.toString(value.apply(c),"")).collect(Collectors.joining("\n"));
  }
  private static Monthly money(String key,String label) {return new Monthly(key,label,18,Format.MONEY);}
  private static List<Monthly> monthly(Category c) {
    if(c==Category.PURCHASE || c==Category.OUTSOURCE) return List.of(money("TOTAL","总价"));
    var basis=money("BASIS","核算基价（元/公斤）");
    if(c==Category.MAKE) return List.of(basis,money("MATERIAL","材料费"),money("DIRECT_LABOR","直接人工工资"),money("TOTAL","总价"));
    var columns=new ArrayList<Monthly>();
    columns.add(basis);
    for(var metric:Metric.values()) columns.add(money(metric.name(),metric.label));
    columns.add(new Monthly("property","产品属性",18,Format.TEXT));
    columns.add(new Monthly("unapproved","未审批项",20,Format.TEXT));
    columns.add(new Monthly("lossRate","净损失率",14,Format.RATE));
    columns.add(new Monthly("wage","直接人工工资来源",28,Format.TEXT));
    return List.copyOf(columns);
  }
  private static Object value(Values side,String key) {
    if(side==null) return null;
    return switch(key) {
      case "property" -> side.productProperty();
      case "unapproved" -> side.unapproved();
      case "lossRate" -> side.lossRate();
      case "wage" -> side.wageSource();
      default -> side.amount(key);
    };
  }
  private static Column diff(String key,String label,boolean rate) {
    return new Column(Group.DIFFERENCE,label,20,rate?Format.RATE:Format.MONEY,row->{
      var d=row.differences().get(key);
      if(d==null) return null;
      var amount=rate?d.rate():d.amount();
      return amount==null?"—":amount;
    });
  }
}
