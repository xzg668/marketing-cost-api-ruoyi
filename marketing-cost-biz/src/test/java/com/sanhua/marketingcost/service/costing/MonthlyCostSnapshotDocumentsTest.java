package com.sanhua.marketingcost.service.costing;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sanhua.marketingcost.service.pricing.monthly.*;
import com.sanhua.marketingcost.service.pricing.monthly.MonthlyAdoptionPlan.*;
import java.math.BigDecimal;
import java.time.YearMonth;
import java.util.*;
import org.junit.jupiter.api.Test;

class MonthlyCostSnapshotDocumentsTest {
  final MonthlyPriceDocumentCodec codec = new MonthlyPriceDocumentCodec(new ObjectMapper());
  final MonthlyMaterialPrices prices = mock(MonthlyMaterialPrices.class);
  final MonthlyCostSnapshotDocuments documents = new MonthlyCostSnapshotDocuments(codec, prices);
  final Selection selected = selection("12.123456789012345678", "historical original", Set.of(request("D1"), request("D2")));

  @Test void oldFullSnapshotsRemainIndependentOfPublicTablesAndRetainExactValues() {
    var original = snapshot(1);
    String stored = documents.write(original, false);
    assertThat(stored).isEqualTo(codec.unwrap(codec.encode(original)));
    assertThat(documents.read("COMMERCIAL", codec.wrap(stored))).isEqualTo(original);
    verifyNoInteractions(prices);
  }

  @Test void onePageRestoresPublicFactsOnceAndKeepsEveryCustomersOwnValues() {
    var encoded = new LinkedHashMap<Long, String>();
    for (long id = 1; id <= 100; id++) encoded.put(id, codec.wrap(documents.write(snapshot(id), true)));
    when(prices.readByIds("COMMERCIAL", List.of(17L))).thenReturn(Map.of(17L, selected));
    var result = documents.readBatch("COMMERCIAL", encoded);
    assertThat(result).hasSize(100);
    for (long id = 1; id <= 100; id++) {
      assertThat(result.get(id)).isEqualTo(snapshot(id));
      assertThat(result.get(id).calculation().adoptedPrices().getFirst().selection()).isSameAs(selected);
    }
    verify(prices).readByIds("COMMERCIAL", List.of(17L));
    verifyNoMoreInteractions(prices);
    var compact = codec.decode(encoded.get(1L), ObjectNode.class);
    assertThat(compact.path("calculation").path("adoptedPrices").get(0).path("selection").path("monthlyPriceId").asLong()).isEqualTo(17);
    assertThat(compact.toString().length()).isLessThan(codec.encode(snapshot(1)).length() / 2);
    assertThat(compact.toString()).doesNotContain("historical original");
  }

  @Test void changedPriceCoverageDependenciesOrEvidenceCannotSilentlyAlterHistoricalCosts() {
    String stored = codec.wrap(documents.write(snapshot(1), true));
    for (var changed : List.of(selection("12.123456789012345679", "historical original", selected.fact().dependencies()),
        selection("12.123456789012345678", "amended", selected.fact().dependencies()),
        selection("12.123456789012345678", "historical original", Set.of(request("D1"))),
        new Selection(17L, new MonthlyPriceCoverage(Set.of("220"), QuantityInterval.all(), ConditionDomain.any()), selected.fact()))) {
      when(prices.readByIds("COMMERCIAL", List.of(17L))).thenReturn(Map.of(17L, changed));
      assertThatThrownBy(() -> documents.read("COMMERCIAL", stored)).hasMessageContaining("已被修改");
    }
    when(prices.readByIds("COMMERCIAL", List.of(17L))).thenReturn(Map.of());
    assertThatThrownBy(() -> documents.read("COMMERCIAL", stored)).hasMessageContaining("缺失");
  }

  @Test void organizationAndDependencyOrderDoNotChangeTheSavedFingerprint() {
    var restored = selection("12.1234567890123456780", "historical original", new LinkedHashSet<>(List.of(request("D2"), request("D1"))));
    when(prices.readByIds("COMMERCIAL", List.of(17L))).thenReturn(Map.of(17L, restored));
    assertThat(documents.read("COMMERCIAL", codec.wrap(documents.write(snapshot(1), true)))).isEqualTo(snapshot(1));
  }

  @Test void crossBusinessUnitAndUnsupportedReferenceVersionFailBeforeReadingFacts() {
    var raw = documents.write(snapshot(1), true);
    assertThatThrownBy(() -> documents.read("HOUSEHOLD", codec.wrap(raw))).hasMessageContaining("业务单元");
    assertThatThrownBy(() -> documents.read("COMMERCIAL", codec.wrap(raw.replace("\"monthlyPriceReferences\":1", "\"monthlyPriceReferences\":4294967297"))))
        .hasMessageContaining("格式");
    verifyNoInteractions(prices);
  }

  @Test void inlineAndReferencedDocumentsKeepStrictFieldAndIntegerChecks() {
    for (boolean referenced : List.of(false, true)) {
      var stored=codec.wrap(documents.write(snapshot(8L),referenced));
      when(prices.readByIds("COMMERCIAL",List.of(17L))).thenReturn(Map.of(17L,selected));
      var unexpected=codec.decode(stored,ObjectNode.class);
      unexpected.put("unrecognisedSnapshotField","obsolete");
      assertThatThrownBy(()->documents.read("COMMERCIAL",codec.wrap(unexpected.toString())))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid monthly price document");
      var fractional=codec.decode(stored,ObjectNode.class);
      fractional.put("versionId",new BigDecimal("8.25"));
      assertThatThrownBy(()->documents.read("COMMERCIAL",codec.wrap(fractional.toString())))
          .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("Invalid monthly price document");
    }
  }

  @Test void oldTextualIntegerFormsKeepTheirExactMeaningInBothSnapshotFormats() {
    when(prices.readByIds("COMMERCIAL",List.of(17L))).thenReturn(Map.of(17L,selected));
    for(boolean referenced:List.of(false,true)) {
      String template=documents.write(snapshot(7),referenced);
      for(String literal:List.of("1.00","-0.0","1e0","1E+2","8.25","9223372036854775807","9223372036854775808")) {
        String raw=template.replace("\"versionId\":7","\"versionId\":"+literal);
        assertThat(raw).isNotEqualTo(template);
        String encoded=codec.wrap(raw);
        var legacy=codec.decode(encoded,ObjectNode.class);
        if(referenced) {
          var row=(ObjectNode)legacy.at("/calculation/adoptedPrices/0");
          row.set("selection",codec.decode(codec.encode(selected),ObjectNode.class));
          legacy.remove("monthlyPriceReferences");
        }
        MonthlyCostVersionService.Snapshot expected;
        try { expected=codec.decode(codec.wrap(legacy.toString()),MonthlyCostVersionService.Snapshot.class); }
        catch(IllegalArgumentException originalFailure) {
          assertThatThrownBy(()->documents.read("COMMERCIAL",encoded)).as(literal).isInstanceOf(IllegalArgumentException.class);
          assertThat(literal).isIn("8.25","1E+2","9223372036854775808");
          continue;
        }
        assertThat(documents.read("COMMERCIAL",encoded)).as(literal).isEqualTo(expected);
        if(literal.equals("-0.0"))assertThat(expected.versionId()).isZero();
        if(literal.equals("1.00"))assertThat(expected.versionId()).isOne();
      }
    }
  }

  @Test void requestApplicabilityAndReadLimitAreCheckedBeforeReturningAnySnapshot() {
    var stored=codec.decode(codec.wrap(documents.write(snapshot(3L),true)),ObjectNode.class);
    var family=(ObjectNode)stored.at("/calculation/adoptedPrices/0/request/family");
    family.put("month","2026-12");
    when(prices.readByIds("COMMERCIAL",List.of(17L))).thenReturn(Map.of(17L,selected));
    assertThatThrownBy(()->documents.read("COMMERCIAL",codec.wrap(stored.toString()))).hasMessageContaining("适用范围");
    var oversized=new HashMap<Long,String>();
    for(long id=0;id<1001;id++)oversized.put(id,"invalid");
    assertThatThrownBy(()->documents.readBatch("COMMERCIAL",oversized)).hasMessageContaining("每页上限");
    verify(prices,times(1)).readByIds("COMMERCIAL",List.of(17L));
  }

  @Test void concurrentReadsOfInlineAndReferencedVersionsKeepCustomerInputsIndependent() throws Exception {
    var inline=codec.compact(codec.wrap(documents.write(snapshot(11L),false)));
    var refs=codec.compact(codec.wrap(documents.write(snapshot(12L),true)));
    when(prices.readByIds("COMMERCIAL",List.of(17L))).thenReturn(Map.of(17L,selected));
    try(var pool=java.util.concurrent.Executors.newFixedThreadPool(4)) {
      var futures=new ArrayList<java.util.concurrent.Future<MonthlyCostVersionService.Snapshot>>();
      for(int i=0;i<8;i++) {
        var text=i%2==0 ? inline : refs;
        futures.add(pool.submit(()->documents.readBatch("COMMERCIAL",Map.of(1L,text)).get(1L)));
      }
      for(int i=0;i<futures.size();i++) {
        var actual=futures.get(i).get(5,java.util.concurrent.TimeUnit.SECONDS);
        assertThat(actual).isEqualTo(snapshot(i%2==0 ? 11L : 12L));
      }
    }
    verify(prices,times(4)).readByIds("COMMERCIAL",List.of(17L));
  }

  MonthlyCostVersionService.Snapshot snapshot(long id) {
    var value = new BigDecimal("12345678901.123456");
    var result = new MonthlyProductCost.Result("MONTHLY_PRODUCT_COST_V1", "policy", null, null,
        List.of(new MonthlyProductCost.AdoptedPrice(request("M"), selected)),
        List.of(new Use("own-" + id + "/M", request("M"), BigDecimal.valueOf(id))), Set.of(), List.of(), List.of(),
        value, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, value, BigDecimal.ZERO, value, null);
    return new MonthlyCostVersionService.Snapshot(1, "COMMERCIAL", id, "COST-" + id, "OA-" + id, id,
        "P", "2026-11", result, List.of(), Map.of("own-" + id + "/M", new MonthlyCostVersionService.PreparationBinding(id * 2, id * 2 + 1)));
  }

  Selection selection(String price, String source, Set<MonthlyPriceRequest> dependencies) {
    var fact = PriceFact.normal(new BigDecimal(price), SourceEvidence.ofJson("{\"source\":\"" + source.repeat(200) + "\"}"), dependencies);
    return new Selection(17L, new MonthlyPriceCoverage(Set.of("220", "210"), QuantityInterval.all(), ConditionDomain.any()), fact);
  }

  MonthlyPriceRequest request(String code) {
    return new MonthlyPriceRequest(new MonthlyPriceFamilyKey(YearMonth.of(2026, 11), "COMMERCIAL", code,
        null, "件", "CNY", TaxBasis.EXCLUDED, null), "210", NonCuConditions.empty(), BigDecimal.ONE);
  }
}
