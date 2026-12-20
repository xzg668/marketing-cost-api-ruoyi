package com.sanhua.marketingcost.service.pricing.monthly;

import static com.sanhua.marketingcost.service.pricing.monthly.HouseholdModelMatchIntegrationTest.*;
import static com.sanhua.marketingcost.service.pricing.monthly.HouseholdMonthlyDifferenceIntegrationTest.finance;
import static com.sanhua.marketingcost.service.pricing.monthly.MonthlyCostVersionIntegrationTest.*;
import static org.assertj.core.api.Assertions.*;

import com.sanhua.marketingcost.service.pricing.CustomerMaterialPrices;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.*;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;

@Tag("integration")
class HouseholdReimportIntegrationTest {
  private static final String UNIT = "COMMERCIAL";
  private static VoidedSourceMonthlyPrices withdrawals;

  @BeforeAll static void setup() throws Exception {
    database();
    var withdrawal = new org.springframework.core.io.ClassPathResource("db/V399__individual_price_withdrawal.sql")
        .getContentAsString(java.nio.charset.StandardCharsets.UTF_8);
    for (String statement : withdrawal.split(java.util.regex.Pattern.quote("$$")))
      if (statement.strip().startsWith("DROP TRIGGER") || statement.strip().startsWith("CREATE TRIGGER"))
        jdbc.execute(statement.strip());
    withdrawals = new VoidedSourceMonthlyPrices(new NamedParameterJdbcTemplate(jdbc), codec);
    ReflectionTestUtils.setField(inquiries,"voidedMonthlyPrices",withdrawals);
  }

  @AfterAll static void close() { stop(); }

  @Test void replacementOnlyUpdatesThePreviouslyQuotedOrganization() throws Exception {
    String month = "2078-12", model = "MQ-NEW-001";
    finance(month,1,"90","22");
    long first = inquiry(model,model,month,"16");
    var request = new MonthlyPriceRequest(new MonthlyPriceFamilyKey(java.time.YearMonth.parse(month),
        UNIT,"",model,"件","CNY",TaxBasis.EXCLUDED,null,true),"210",NonCuConditions.empty(),BigDecimal.ONE);
    assertThat(operation.lookup(Set.of(request)).missing()).contains(request);
    adopt(request);
    inquiries.voidRow(UNIT,"test",first);
    long replacement = inquiry(model,model,month,"17.882");
    var locked = operation.lookup(Set.of(request)).values().get(request);
    assertThat(locked).as("失效后重传就能查到型号锁价").isNotNull();
    assertThat(locked.fact().price()).isEqualByComparingTo("17.882");
    var saved = priceStorage.readByIds(UNIT,List.of(locked.monthlyPriceId())).getFirst();
    assertThat(saved.householdSourceId()).isEqualTo(replacement);
    assertThat(saved.firstUseJson()).doesNotContain("oaFormItemId");
    var adopted = adopt(request).selections().get(request);
    assertThat(adopted.monthlyPriceId()).isEqualTo(locked.monthlyPriceId());
    var other = new MonthlyPriceRequest(request.family(), "220", NonCuConditions.empty(), BigDecimal.ONE);
    assertThat(operation.lookup(Set.of(other)).missing()).as("不能扩到没报过的220").contains(other);
    var selected = adopt(other).selections().get(other);
    assertThat(selected.monthlyPriceId()).isNotEqualTo(adopted.monthlyPriceId());
    assertThat(selected.fact().price()).isEqualByComparingTo("17.882");
    var customer = new CustomerMaterialPrices(new BigDecimal("120000"),new BigDecimal("28000"),null,null,null,null,"联动");
    var projected = MonthlyScenarioTestSupport.create(null).calculateMaterials(Map.of(request,adopted),customer,Map.of());
    assertThat(projected.get(adopted.monthlyPriceId()).financialPrice()).isEqualByComparingTo("17.882");
    assertThat(inquiry(model,model,month,"17.882")).isEqualTo(replacement);
    assertThat(operation.lookup(Set.of(request)).values().get(request)).isEqualTo(locked);
    inquiries.voidRow(UNIT,"test",replacement);
    assertThat(operation.lookup(Set.of(request)).missing()).contains(request);
    assertThat(operation.readByIds(UNIT,Set.of(adopted.monthlyPriceId()))).containsValue(locked);
  }

  @Test void restoresActualUnitAndOrganizationOfTheOriginalMonthOnly() throws Exception {
    String month = "2079-02", model = "MQ-NEW-002";
    finance(month,1,"90","22");
    long initial = inquiry(model,model,month,"15");
    var request = specificationRequest(month,model);
    var old = adopt(request).selections().get(request);
    inquiries.voidRow(UNIT,"test",initial);
    assertThat(operation.lookup(Set.of(request)).missing()).contains(request);
    inquiry(model,model,month,"19.982");
    var active = operation.lookup(Set.of(request)).values().get(request);
    assertThat(active).as("原先按支采用的家用价也要恢复").isNotNull();
    assertThat(active.monthlyPriceId()).isNotEqualTo(old.monthlyPriceId());
    assertThat(active.fact().price()).isEqualByComparingTo("19.982");
    assertThat(active.applicability()).isEqualTo(old.applicability());
    assertThat(operation.readByIds(UNIT,List.of(old.monthlyPriceId()))).containsValue(old);
    var nextMonth = specificationRequest("2079-03",model);
    assertThat(operation.lookup(Set.of(nextMonth)).missing()).contains(nextMonth);
  }

  @Test void withdrawnThenReimportedModelWithoutAPreviousQuoteRemainsUnlocked() throws Exception {
    String month = "2079-03", model = "MQ-NEW-UNUSED";
    finance(month,1,"90","22");
    long initial = inquiry(model,model,month,"15");
    inquiries.voidRow(UNIT,"test",initial);
    long replacement = inquiry(model,model,month,"17.882");
    assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM lp_material_monthly_price WHERE household_source_id=?",
        Integer.class, replacement)).isZero();
    var request = specificationRequest(month,model);
    assertThat(adopt(request).selections().get(request).fact().price()).isEqualByComparingTo("17.882");
  }

  @Test void realMaterialAddedToAWithdrawnModelIsSearchableWithoutChangingTheFormerIdentity() throws Exception {
    String month = "2079-04", model = "MQ-NEW-003";
    finance(month,1,"90","22");
    long initial = inquiry(model,model,month,"8");
    inquiries.voidRow(UNIT,"test",initial);
    long revision = inquiry("00109",model,month,"27.404");
    var request = requestFor("00109",month,"210",model);
    assertThat(operation.lookup(Set.of(request)).missing()).as("未报过的实际料号不能自动建月价").contains(request);
    var selected = adopt(request).selections().get(request);
    assertThat(selected.fact().price()).isEqualByComparingTo("27.404");
    assertThat(priceStorage.readByIds(UNIT,List.of(selected.monthlyPriceId())).getFirst().householdSourceId()).isEqualTo(revision);
    assertThat(inquiries.price(UNIT,initial).materialCode()).isNull();
    assertThat(inquiries.price(UNIT,initial).voided()).isTrue();
    assertThat(operation.lookup(Set.of(specificationRequest(month,model))).values()).isEmpty();
  }
}
