package com.sanhua.marketingcost.service.technicaldata;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput;
import com.sanhua.marketingcost.dto.EffectiveTechnicalDataInput.MaterialLine;
import com.sanhua.marketingcost.entity.BomRawHierarchy;
import com.sanhua.marketingcost.entity.MaterialMasterRaw;
import com.sanhua.marketingcost.mapper.MaterialMasterRawMapper;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;

class TechnicalBomContributionsTest {
  private final EffectiveTechnicalDataQueryServiceImpl inputs = mock(EffectiveTechnicalDataQueryServiceImpl.class);
  private final MaterialMasterRawMapper materials = mock(MaterialMasterRawMapper.class);
  private final TechnicalBomContributions service = new TechnicalBomContributions(inputs,materials);

  @Test void keepsOrdinaryTreeWhenThereAreNoApprovedMaterialContributions() {
    use(List.of());
    var tree = List.of(row("PRODUCT",0,"/PRODUCT/"));
    assertThat(service.merge(10L,"2026-09",tree)).isSameAs(tree);
    verifyNoInteractions(materials);
  }

  @Test void addsPerProductPackageQuantityOnlyOnceAndPreservesRepeatedMaterialOccurrences() {
    use(List.of(line("PACKAGE","box-1","BOX","6","pcs"),line("PACKAGE","box-2","BOX","0.0000000000000001","pcs")));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL")))
        .thenReturn(List.of(master("BOX","pcs","PACK")));
    var tree = List.of(row("PRODUCT",0,"/PRODUCT/"));
    var result = service.merge(10L,"2026-09",tree);
    assertThat(result).hasSize(3);
    assertThat(result.get(1).getQtyPerTop()).isEqualByComparingTo("6");
    assertThat(result.get(2).getQtyPerTop()).isEqualByComparingTo("0.0000000000000001");
    assertThat(result.subList(1,3)).extracting(BomRawHierarchy::getSourceType).containsOnly("TECH_PACKAGE");
    assertThat(result.subList(1,3)).extracting(BomRawHierarchy::getSourceLineKey).doesNotHaveDuplicates();
    assertThat(service.merge(10L,"2026-09",tree)).extracting(BomRawHierarchy::getPath)
        .containsExactlyElementsOf(result.stream().map(BomRawHierarchy::getPath).toList());
    assertThat(tree).hasSize(1);
  }

  @Test void codedPackageWithoutAnArchiveInTheQuoteOrganizationKeepsItsCodeAndSavedUnit() {
    use(List.of(line("PACKAGE", "board", "250030015", "0.02", "块")));
    var quote = row("PRODUCT", 0, "/PRODUCT/");
    quote.setPriceOrgCode("220");
    var result = service.merge(10L, "2026-09", List.of(quote));
    var board = result.getLast();
    assertThat(board.getMaterialCode()).isEqualTo("250030015");
    assertThat(board.getPriceOrgCode()).isEqualTo("220");
    assertThat(board.getFrozenPricingUnit()).isEqualTo("块");
    assertThat(board.getQtyPerTop()).isEqualByComparingTo("0.02");
  }

  @Test void replacesDrawingSolderAndConvertsKgToPurchaseGramsWithoutRoundingSmallQuantities() {
    use(List.of(line("SOLDER","weld-1","WELD","0.00000000001","kg")));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL")))
        .thenReturn(List.of(master("WELD","g","181810001"), master("CLEANER","kg","181811435")));
    var result = service.merge(10L,"2026-09", List.of(row("PRODUCT",0,"/PRODUCT/"),
        row("WELD",1,"/PRODUCT/WELD/"),row("CHILD",2,"/PRODUCT/WELD/CHILD/"),
        row("CLEANER",1,"/PRODUCT/CLEANER/")));
    assertThat(result).extracting(BomRawHierarchy::getMaterialCode).containsExactly("PRODUCT","CLEANER","WELD");
    assertThat(result.getLast().getQtyPerTop()).isEqualByComparingTo("0.00000001");
    assertThat(result.getLast().getSourceType()).isEqualTo("TECH_SOLDER");
  }

  @Test void rejectsChangedPurchaseUnitsInsteadOfApplyingTheWrongPrice() {
    use(List.of(line("PACKAGE","box","BOX","1","pcs")));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL")))
        .thenReturn(List.of(master("BOX","kg","PACK")));
    assertThatThrownBy(() -> service.merge(10L,"2026-09",List.of(row("PRODUCT",0,"/PRODUCT/"))))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("单位");
  }

  @org.junit.jupiter.params.ParameterizedTest
  @org.junit.jupiter.params.provider.ValueSource(strings={"0","2.375"})
  void directPackageTotalDoesNotGenerateAnyComponentPrices(String value) {
    var packaging = master("PK","pcs","PACK"); packaging.setMainCategoryName("包装组件");
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL"))).thenReturn(List.of(packaging));
    var child = row("BOX",2,"/PRODUCT/PK@1/BOX/"); child.setParentCode("PK");
    var original=List.of(row("PRODUCT",0,"/PRODUCT/"),row("PK",1,"/PRODUCT/PK@1/"),child,
        row("BODY",1,"/PRODUCT/BODY/"),row("PK",1,"/PRODUCT/PK@2/"));
    var data = new TechnicalBomContributions.Inputs(List.of(),new BigDecimal(value));
    when(inputs.preparationInputs(10L,"2026-09")).thenReturn(data);
    assertThat(service.merge(10L,"2026-09",original)).extracting(BomRawHierarchy::getMaterialCode).containsExactly("PRODUCT","BODY");
    assertThat(service.merge(original,data)).containsExactly(original.get(0),original.get(3));
    assertThat(original).hasSize(5);
    assertThat(service.merge(original,new TechnicalBomContributions.Inputs(List.of(),null))).isSameAs(original);
  }

  @Test void replacesOnlyIncompletePackageOccurrencesWhileKeepingCompletePackaging() {
    use(List.of(line("PACKAGE","replacement","BOX","0.5","pcs")));
    var packageMaster = master("PK","pcs","PACK"); packageMaster.setMainCategoryName("包装组件");
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL")))
        .thenReturn(List.of(packageMaster, master("BOX","pcs","PACK")));
    var complete = row("PK",1,"/PRODUCT/PK@1/");
    var child = row("CHILD",2,"/PRODUCT/PK@1/CHILD/"); child.setParentCode("PK");
    var empty = row("PK",2,"/PRODUCT/MAKE/PK@2/"); empty.setParentCode("MAKE");
    var result = service.merge(10L,"2026-09",List.of(row("PRODUCT",0,"/PRODUCT/"),complete,child,
        row("MAKE",1,"/PRODUCT/MAKE/"),empty));
    assertThat(result).extracting(BomRawHierarchy::getPath).contains(complete.getPath(),child.getPath())
        .doesNotContain(empty.getPath());
    assertThat(result.getLast().getQtyPerTop()).isEqualByComparingTo("0.5");
    assertThat(result.stream().filter(row -> "TECH_PACKAGE".equals(row.getSourceType()))).hasSize(1);
  }

  @Test void rejectsSolderWhoseCurrentMaterialClassificationChanged() {
    use(List.of(line("SOLDER","weld","WELD","1","kg")));
    when(materials.selectByLatestBatchAndCodes(anyList(),isNull(),eq("COMMERCIAL")))
        .thenReturn(List.of(master("WELD","kg","181811435")));
    assertThatThrownBy(() -> service.merge(10L,"2026-09",List.of(row("PRODUCT",0,"/PRODUCT/"))))
        .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("分类已变化");
  }

  @Test void unknownManualModelsCarryDifferentSpecificationsAndExplicitUnitsIntoTheOriginalBom() {
    use(List.of(new MaterialLine("PACKAGE", "a", "SAME-MODEL", "箱", new BigDecimal("0.01"), "只", 30L, "A", true),
        new MaterialLine("PACKAGE", "b", "SAME-MODEL", "箱", new BigDecimal("0.02"), "只", 30L, "B", true)));
    var result = service.merge(10L, "2026-09", List.of(row("PRODUCT", 0, "/PRODUCT/")));
    assertThat(result.subList(1, 3)).extracting(BomRawHierarchy::getMaterialCode).containsOnly("");
    assertThat(result.subList(1, 3)).extracting(BomRawHierarchy::getMaterialSpec).containsExactly("A", "B");
    assertThat(result.subList(1, 3)).extracting(BomRawHierarchy::getFrozenPricingUnit).containsOnly("只");
    assertThat(result).extracting(BomRawHierarchy::getPath).doesNotHaveDuplicates();
  }

  @Test void manualRealMaterialRetainsItsCodeAndUnknownModelWithoutSpecificationUsesTheModel() {
    when(materials.selectByLatestBatchAndCodes(anyList(), isNull(), eq("COMMERCIAL")))
        .thenReturn(List.of(master("BOX", "pcs", "PACK")));
    use(List.of(new MaterialLine("PACKAGE", "a", "BOX", "箱", BigDecimal.ONE, "pcs", 30L, null, true),
        new MaterialLine("PACKAGE", "b", "MODEL", "箱", BigDecimal.ONE, "pcs", 30L, null, true)));
    var result = service.merge(10L, "2026-09", List.of(row("PRODUCT", 0, "/PRODUCT/")));
    assertThat(result.get(1).getMaterialCode()).isEqualTo("BOX");
    assertThat(result.get(1).getFrozenPricingUnit()).isNull();
    assertThat(result.get(2).getMaterialCode()).isEmpty();
    assertThat(result.get(2).getMaterialSpec()).isEqualTo("MODEL");
  }

  private void use(List<MaterialLine> lines) {
    when(inputs.preparationInputs(10L,"2026-09")).thenReturn(new TechnicalBomContributions.Inputs(lines,null));

  }
  private MaterialLine line(String module,String key,String code,String qty,String unit) {
    return new MaterialLine(module,key,code,code,new BigDecimal(qty),unit,30L);
  }
  private BomRawHierarchy row(String code,int level,String path) {
    var row = new BomRawHierarchy(); row.setMaterialCode(code);row.setTopProductCode("PRODUCT");
    row.setLevel(level);row.setPath(path);row.setPriceOrgCode("210");row.setBusinessUnitType("COMMERCIAL");
    row.setQtyPerParent(BigDecimal.ONE);row.setQtyPerTop(BigDecimal.ONE);return row;
  }
  private MaterialMasterRaw master(String code,String unit,String category) {
    var row = new MaterialMasterRaw();row.setMaterialCode(code);row.setUnit(unit);row.setMainCategoryCode(category);return row;
  }
}
