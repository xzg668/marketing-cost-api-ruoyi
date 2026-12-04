package com.sanhua.marketingcost.service.reprice.report;

import com.fasterxml.jackson.databind.annotation.JsonSerialize;
import com.fasterxml.jackson.databind.ser.std.ToStringSerializer;
import com.sanhua.marketingcost.service.reprice.MonthlyCostComparison.Metric;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.*;

/** One saved result per material. The origin belongs to the quotation, independently of calculation time. */
public final class FinanceReportRows {
  private FinanceReportRows() {}

  public enum Category { FINISHED, MAKE, PURCHASE, OUTSOURCE }
  public record CatalogSource(long rowId,String batch,LocalDateTime importedAt) {}
  public record Material(String code,String name,String model,String specification,String unit,CatalogSource catalog) {
    public Material(String code,String name,String model,String specification,String unit) {
      this(code,name,model,specification,unit,null);
    }
  }
  public record Child(String code,String model,CatalogSource catalog) {
    public Child(String code,String model) {this(code,model,null);}
  }
  public record Basis(@JsonSerialize(using=ToStringSerializer.class) BigDecimal pricePerKg,
                      long batchId,String cell,String scheme) {}
  public record Values(Basis basis,
      @JsonSerialize(contentUsing=ToStringSerializer.class) Map<String,BigDecimal> amounts,
      String productProperty,String unapproved,
      @JsonSerialize(using=ToStringSerializer.class) BigDecimal lossRate,String wageSource) {
    public Values {
      amounts=Collections.unmodifiableMap(new LinkedHashMap<>(amounts));
    }
    BigDecimal amount(String column) {
      return "BASIS".equals(column) ? basis==null ? null : basis.pricePerKg() : amounts.get(column);
    }
  }
  public record Fact(Category category, Material material, List<Child> children, long partId,
                     Values values,List<String> issues) {
    public Fact {
      Objects.requireNonNull(category); Objects.requireNonNull(material.code()); Objects.requireNonNull(values);
      children=List.copyOf(children); issues=List.copyOf(issues);
    }
  }
  public record Origin(long versionId,String oaNo,long itemId,LocalDateTime firstQuotedAt) {}
  public record Selected(Fact fact,Origin origin) {}
  public record Difference(@JsonSerialize(using=ToStringSerializer.class) BigDecimal amount,
      @JsonSerialize(using=ToStringSerializer.class) BigDecimal rate, String state) {}
  public record Row(Category category, Material material, List<Child> children, LocalDateTime firstQuotedAt,
      String firstOa,String change,Values baseline,Values comparison,String baselineState,String comparisonState,
      Map<String,Difference> differences,Origin baselineSource,Origin comparisonSource,List<String> issues) {}

  public static Fact component(Category category,Material material,List<Child> children,long partId,
                               BigDecimal unitPrice,Basis basis) {
    if(category==Category.FINISHED) throw new IllegalArgumentException("成品需要使用保存的成品分项");
    var amounts=new LinkedHashMap<String,BigDecimal>();
    var issues=new ArrayList<String>();
    if(category==Category.MAKE) {
      amounts.put("MATERIAL",unitPrice);
      if(basis==null) issues.add("缺少当月财务首档电解铜依据");
      if(children.isEmpty()) issues.add("历史成本缺少结构化子件依据");
      for(var child:children) if(child.model()==null || child.model().isBlank()) issues.add("子件 "+child.code()+" 缺少型号");
    }
    amounts.put("TOTAL",unitPrice);
    if(unitPrice==null) issues.add("保存的部品单价为空");
    return new Fact(category,material,children,partId,
        new Values(category==Category.MAKE?basis:null,amounts,null,null,null,null),issues);
  }

  /** SQL ranking uses the same order, including ties across forms and repeated paths on one form. */
  public static SortedMap<String,Selected> earliest(Collection<Selected> candidates) {
    var order=Comparator.comparing((Selected s)->s.origin().firstQuotedAt())
        .thenComparing(s->s.origin().oaNo()).thenComparingLong(s->s.origin().itemId())
        .thenComparingLong(s->s.origin().versionId()).thenComparingLong(s->s.fact().partId());
    var result=new TreeMap<String,Selected>();
    for(var selected:candidates) result.merge(selected.fact().material().code(),selected,
        (a,b)->order.compare(a,b)<=0?a:b);
    return Collections.unmodifiableSortedMap(result);
  }

  public static Row compare(Selected before,Selected after,String baseState,String targetState) {
    var first=Objects.requireNonNull(before==null?after:before);
    var fact=first.fact();
    if(after!=null && (fact.category()!=after.fact().category() || !fact.material().code().equals(after.fact().material().code())))
      throw new IllegalArgumentException("两侧物料身份不同");
    var a=before==null?null:before.fact().values();
    var b=after==null?null:after.fact().values();
    var differences=new LinkedHashMap<String,Difference>();
    for(String metric:columns(fact.category()))
      differences.put(metric,difference(a==null?null:a.amount(metric),b==null?null:b.amount(metric),a==null || b==null));
    String change;
    if(a==null) change=missing(baseState,"新增");
    else if(b==null) change=missing(targetState,"减少");
    else change=same(fact,after.fact())?"":"变化";
    var issues=new LinkedHashSet<>(fact.issues());
    if(after!=null) issues.addAll(after.fact().issues());
    return new Row(fact.category(),fact.material(),fact.children(),first.origin().firstQuotedAt(),
        first.origin().oaNo(),change,a,b,baseState,targetState,Collections.unmodifiableMap(differences),
        before==null?null:before.origin(),after==null?null:after.origin(),List.copyOf(issues));
  }

  public static Row finished(FinancialReportSources.Pair pair,Fact before,Fact after) {
    var a=bound(pair,before,pair.baselineVersionId());var b=bound(pair,after,pair.comparisonVersionId());
    String baseState=before==null && pair.baselineVersionId()!=null && !"DATA_ISSUE".equals(pair.baselineState())?"PREPARING":pair.baselineState();
    String targetState=after==null && pair.comparisonVersionId()!=null && !"DATA_ISSUE".equals(pair.comparisonState())?"PREPARING":pair.comparisonState();
    if(a!=null || b!=null) return compare(a,b,baseState,targetState);
    var differences=new LinkedHashMap<String,Difference>();
    COSTS.forEach(metric->differences.put(metric,new Difference(null,null,"MISSING_MONTH")));
    return new Row(Category.FINISHED,new Material(pair.productCode(),null,null,null,null),List.of(),
        pair.firstQuotedAt(),pair.oaNo(),missing(targetState,"该月未核算"),null,null,baseState,targetState,
        differences,null,null,List.of());
  }
  private static Selected bound(FinancialReportSources.Pair pair,Fact fact,Long version) {
    if(fact==null) return null;
    if(version==null || fact.category()!=Category.FINISHED || !pair.productCode().equals(fact.material().code()))
      throw new IllegalArgumentException("成品行与首报来源不符");
    return new Selected(fact,new Origin(version,pair.oaNo(),pair.itemId(),pair.firstQuotedAt()));
  }
  private static String missing(String state,String absent) {
    return switch(Objects.toString(state,"")) {
      case "ABSENT" -> absent;
      case "DATA_ISSUE" -> "资料缺项";
      case "SOURCE_MISMATCH" -> "缺少首报对应结果";
      case "UNPUBLISHED" -> "待确认";
      case "PREPARING" -> "报表准备中";
      default -> "该月未核算";
    };
  }

  private static final List<String> COSTS=Arrays.stream(Metric.values()).map(Enum::name).toList();
  private static List<String> columns(Category category) {
    return switch(category) {
      case FINISHED -> COSTS;
      case MAKE -> List.of("BASIS","MATERIAL","TOTAL");
      case PURCHASE,OUTSOURCE -> List.of("TOTAL");
    };
  }

  private static boolean same(Fact a,Fact b) {
    var av=a.values();var bv=b.values();
    var x=a.material();var y=b.material();
    return Objects.equals(x.name(),y.name()) && Objects.equals(x.model(),y.model())
        && Objects.equals(x.specification(),y.specification()) && Objects.equals(x.unit(),y.unit())
        && a.children().stream().map(c->new Child(c.code(),c.model())).toList()
            .equals(b.children().stream().map(c->new Child(c.code(),c.model())).toList())
        && equal(av.amount("BASIS"),bv.amount("BASIS")) && equal(av.lossRate(),bv.lossRate())
        && Objects.equals(av.productProperty(),bv.productProperty()) && Objects.equals(av.wageSource(),bv.wageSource())
        && Objects.equals(av.unapproved(),bv.unapproved())
        && columns(a.category()).stream().allMatch(k->equal(av.amount(k),bv.amount(k)));
  }
  private static boolean equal(BigDecimal a,BigDecimal b) {
    return a==null ? b==null : b!=null && a.compareTo(b)==0;
  }
  private static Difference difference(BigDecimal a,BigDecimal b,boolean missingMonth) {
    if(a==null || b==null) return new Difference(null,null,missingMonth?"MISSING_MONTH":"MISSING_VALUE");
    var delta=b.subtract(a);
    return a.signum()==0 ? new Difference(delta,null,"ZERO_BASE")
        : new Difference(delta,delta.divide(a,10,RoundingMode.HALF_UP),"OK");
  }
}
