package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import com.sanhua.marketingcost.service.quotebom.QuoteBomReadContext;
import java.math.BigDecimal;
import java.time.*;
import java.util.*;
import org.junit.jupiter.api.Test;

class TechnicalBomValidationTest {
  final MaterialMasterRawMapper materials=mock(MaterialMasterRawMapper.class);
  final TechnicalBomValidation validation=new TechnicalBomValidation(materials);
  final TechnicalBomRows.Product product=new TechnicalBomRows.Product("TOP","成品",null,null);
  final QuoteBomReadContext context=new QuoteBomReadContext(1L,2L,"OA","2026-11","COMMERCIAL","TOP","成品",null,null,
      "210","COMMERCIAL",LocalDate.of(2026,11,1),LocalDateTime.of(2026,11,1,0,0));
  final Map<String,MaterialMasterRaw> masters = new HashMap<>();
  @org.junit.jupiter.api.BeforeEach void batchReads() {
    when(materials.selectByLatestBatchAndCodes(anyList(), isNull(), eq("COMMERCIAL"))).thenAnswer(call ->
        call.<List<String>>getArgument(0).stream().map(masters::get).filter(Objects::nonNull).toList());
  }
  void master(String code,String unit) {
    var row=new MaterialMasterRaw();row.setMaterialCode(code);row.setUnit(unit);row.setMainCategoryCode("30101");
    row.setMainCategoryName("原材料");row.setCostElement("No101");
    masters.put(code, row);
  }
  TechnicalBomRows.Row row(String path,String code,String qty,String unit,String attribute) {
    return new TechnicalBomRows.Row(path.length()+1,path,code,code,null,null,new BigDecimal(qty),unit,attribute,null,null,null);
  }
  @Test void unknownBranchRetainsConfirmedSiblingAndNeverTreatsChildAsNewRoot() {
    master("GOOD","kg");master("CHILD","kg");
    var result=validation.validate(context,product,product,List.of(row("1","GOOD","250","g","采购件"),
        row("2","UNKNOWN","1","只","制造件"),row("2.1","CHILD","2","kg","采购件")),Map.of());
    assertThat(result.nodes()).extracting(TechnicalBomContent.Node::resolvedMaterialCode).containsExactly("GOOD");
    assertThat(result.nodes().getFirst().quantityPerTop()).isEqualByComparingTo("0.25");
    assertThat(result.issues()).anyMatch(i->i.message().contains("唯一有效物料"))
        .anyMatch(i->i.message().contains("上级物料尚未确认"));
  }
  @Test void repeatedMaterialOccurrencesKeepIndependentPathsAndAmounts() {
    master("RAW","kg");master("MAKE","只");
    var result=validation.validate(context,product,product,List.of(row("1","MAKE","2","只","制造件"),
        row("1.1","RAW","250","g","采购件"),row("2","RAW","3","kg","采购件")),Map.of());
    assertThat(result.issues()).isEmpty();assertThat(result.nodes()).hasSize(3);
    verify(materials).selectByLatestBatchAndCodes(List.of("MAKE","RAW"), null, "COMMERCIAL");
    assertThat(result.nodes().get(1).quantityPerTop()).isEqualByComparingTo("0.5");
    assertThat(result.nodes().get(2).quantityPerTop()).isEqualByComparingTo("3");
  }
  @Test void incompatibleUnitIsSpecificAndDoesNotEraseOtherConfirmedRows() {
    master("RAW","kg");
    var result=validation.validate(context,product,product,List.of(row("1","RAW","2","m","采购件"),
        row("2","RAW","3","kg","采购件")),Map.of());
    assertThat(result.issues()).anyMatch(i->i.message().contains("不能直接换算"));
    assertThat(result.nodes()).hasSize(1);assertThat(result.nodes().getFirst().input().hierarchy()).isEqualTo("2");
  }
  @Test void missingManufacturingSubtreeRemainsExplicitEvenWhenIdentityIsKnown() {
    master("MAKE","只");
    var result=validation.validate(context,product,product,List.of(row("1","MAKE","2","只","制造件")),Map.of());
    assertThat(result.nodes()).hasSize(1);assertThat(result.issues()).anyMatch(i->i.message().contains("缺少下级材料"));
  }
}
