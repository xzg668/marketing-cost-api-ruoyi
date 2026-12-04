package com.sanhua.marketingcost.service.reprice.report;

import static com.sanhua.marketingcost.service.reprice.report.FinanceReportRows.*;
import static org.assertj.core.api.Assertions.assertThat;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sanhua.marketingcost.dto.jjb.JjbReadModel.Row;
import com.sanhua.marketingcost.entity.*;
import java.math.BigDecimal;
import java.util.*;
import org.junit.jupiter.api.Test;

class FinancePartProjectionTest {
  private final FinancePartProjection project=new FinancePartProjection(new ObjectMapper());
  private static CostRunPartItem part(long id,String code,String shape) {
    var part=new CostRunPartItem();part.setId(id);part.setPartCode(code);part.setShapeAttr(shape);
    part.setQty(new BigDecimal("4"));part.setAmount(new BigDecimal("28"));part.setUnitPrice(new BigDecimal("7"));
    part.setBomRowId(100+id);part.setMaterialOrganizationCode("COMMERCIAL");return part;
  }
  private static BomCostingRow bom(CostRunPartItem part,String type) {
    var b=new BomCostingRow();b.setId(part.getBomRowId());b.setMaterialCode(part.getPartCode());
    b.setSettlementRowType(type);b.setBuildBatchId("build");b.setUnit("只");return b;
  }
  private static Row row(CostRunPartItem part,String kind) {
    return Row.builder().key("PART:"+part.getId()).kind(kind).section("ORDINARY_PARTS").code(part.getPartCode())
        .name("零件").unitPrice("7.000000").amount("28.000000").quantity("4").shape(part.getShapeAttr())
        .partItemIds(List.of(part.getId())).build();
  }
  @Test void publishedRowsUsePerUnitPriceAndOnlyAnActualOutsourceFeeIsIncluded() {
    var purchase=part(1,"A","采购件");var fee=part(2,"B","委外加工件");var outsourcedMaterial=part(3,"C","委外加工件");
    var scrap=part(4,"D","副产品");
    var rows=List.of(row(purchase,"PART"),row(fee,"PART"),row(fee,"EXPLANATION"),row(outsourcedMaterial,"PART"),row(scrap,"PART"));
    var boms=Map.of(101L,bom(purchase,"DEFAULT_LEAF"),102L,bom(fee,"OUTSOURCED_PROCESS_FEE"),
        103L,bom(outsourcedMaterial,"DEFAULT_LEAF"),104L,bom(scrap,"BYPRODUCT_EXTRA"));
    var facts=project.project(rows,List.of(purchase,fee,outsourcedMaterial,scrap),boms,List.of(),
        (code,p,child)->new Material(code,"零件",null,null,"只"),null);
    assertThat(facts).extracting(Fact::category).containsExactly(Category.PURCHASE,Category.OUTSOURCE);
    assertThat(facts).allSatisfy(f->assertThat(f.values().amounts().get("TOTAL")).isEqualByComparingTo("7"));
  }
  @Test void structuredChildrenUseTheirOwnModelsAndKeepUnknownModelBlank() {
    var p=part(5,"201290416","制造件");
    var r=row(p,"PART").toBuilder().manufacturing(List.of(
        Map.of("childMaterialNo","301220018","childMaterialSpec","禁止当型号"),
        Map.of("childMaterialNo","301220019"),Map.of("childMaterialNo","301220018"))).build();
    var facts=project.project(List.of(r),List.of(p),Map.of(105L,bom(p,"SPECIAL_ROLLUP_PARENT")),List.of(),
        (code,b,child)->new Material(code,"名",code.endsWith("019")?"子型号":child?null:"父型号","规格","只"),null);
    assertThat(facts).hasSize(1);
    assertThat(facts.getFirst().material().model()).isEqualTo("父型号");
    assertThat(facts.getFirst().children()).containsExactly(new Child("301220018",null),new Child("301220019","子型号"));
  }
}
