package com.sanhua.marketingcost.service.reprice;

import com.sanhua.marketingcost.service.ingest.ResolvedCustomerKey;
import java.time.YearMonth;
import java.util.*;

/** Identified customers can span OAs. An OA-line pair is scoped to its exact saved source. */
public final class MonthlyCostComparisonScope {
  private MonthlyCostComparisonScope() {}
  private static final String OA_NUMBER_FALLBACK=ResolvedCustomerKey.Source.OA_NUMBER_FALLBACK.name();
  // The non-customer key identifies either an unpaired historical entry or an explicit OA-line scope.
  public record Identity(String businessUnitType,String productCode,String customerSource,String customerValue,String unmatchedKey) {
    public Identity {
      MonthlyRepriceContract.unit(businessUnitType);
      if(productCode==null || productCode.isBlank())throw new IllegalArgumentException("比较对象缺少料号");
      if(OA_NUMBER_FALLBACK.equals(customerSource)) {
        if(customerValue!=null || unmatchedKey==null || unmatchedKey.isBlank())
          throw new IllegalArgumentException("原 OA 产品行缺少比较范围");
      } else if(unmatchedKey==null) {
        if(!Set.of("VERIFIED_CUSTOMER_CODE","OA_HEADER_CUSTOMER").contains(Objects.toString(customerSource,""))
            || customerValue==null || customerValue.isBlank())throw new IllegalArgumentException("比较对象缺少可靠客户身份");
      } else if(unmatchedKey.isBlank() || customerSource!=null || customerValue!=null)
        throw new IllegalArgumentException("未识别客户不能猜测匹配身份");
    }
    boolean byOriginalOaLine(){return OA_NUMBER_FALLBACK.equals(customerSource);}
    public boolean matched(){return unmatchedKey==null || byOriginalOaLine();}
    public String key(){
      if(byOriginalOaLine())return MonthlyRepriceContract.hash(List.of(OA_NUMBER_FALLBACK,businessUnitType,productCode,unmatchedKey));
      return MonthlyRepriceContract.hash(matched()
          ?List.of("CUSTOMER",businessUnitType,productCode,customerSource,customerValue)
          :List.of("UNMATCHED",businessUnitType,productCode,unmatchedKey));
    }
  }
  public record Selected(String businessUnitType,String productCode,String customerSource,String customerValue,String unmatchedKey,
      String pricingMonth,String oaNo,long oaFormItemId,Long versionId,String repriceNo,Long resultId,Long sourceId,
      long sourceCostVersionId,int sourceCount,String status,String reason) {
    public Identity identity(){return new Identity(businessUnitType,productCode,customerSource,customerValue,unmatchedKey);}
    public YearMonth month(){return YearMonth.parse(pricingMonth);}
    public MonthlyRepriceContract.ObjectIdentity owner(){return new MonthlyRepriceContract.ObjectIdentity(businessUnitType,oaNo,oaFormItemId);}
  }
}
